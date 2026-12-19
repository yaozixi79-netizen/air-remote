"""Async WebSocket, HTTPS Web prototype, and UDP LAN discovery server."""

from __future__ import annotations

import asyncio
import json
import logging
import secrets
import socket
import ssl
from pathlib import Path
from typing import Any

from aiohttp import WSMsgType, web

from .certs import ensure_local_https_cert
from .protocol import PairingStore, RemoteSessionController

logger = logging.getLogger("air_remote.server")

DEFAULT_UDP_PORT = 27182
DEFAULT_WS_PORT = 27183
DEFAULT_HTTPS_PORT = 27184
DISCOVER_MAGIC = b"AIR_REMOTE_DISCOVER"


def rank_lan_ips(candidates: list[str]) -> list[str]:
    """Order IPv4 candidates so physical LAN Wi-Fi/Ethernet IPs appear before virtual/TUN adapters."""
    seen: set[str] = set()
    unique: list[str] = []
    for ip in candidates:
        if not ip or ip.startswith("127.") or ip.startswith("169.254.") or ip in seen:
            continue
        seen.add(ip)
        unique.append(ip)

    def _priority(ip: str) -> tuple[int, str]:
        parts = ip.split(".")
        if len(parts) != 4:
            return (9, ip)
        try:
            a, b, c, d = (int(p) for p in parts)
        except ValueError:
            return (9, ip)
        # Deprioritize TUN/Fake-IP (198.18.0.0/15), CGNAT/VPN (100.64.0.0/10), Radmin (26.x)
        if a == 198 and b in (18, 19):
            return (8, ip)
        if a == 26 or (a == 100 and 64 <= b <= 127):
            return (7, ip)
        # Typical private LAN subnets
        is_rfc1918 = (a == 192 and b == 168) or a == 10 or (a == 172 and 16 <= b <= 31)
        if is_rfc1918:
            # Host-side virtual bridges (WSL/Hyper-V/VMware) very commonly end in .1
            if d == 1:
                return (4, ip)
            if a == 192 and b == 168:
                return (0, ip)
            if a == 10:
                return (1, ip)
            return (2, ip)
        return (5, ip)

    ranked = sorted(unique, key=_priority)
    return ranked or ["127.0.0.1"]


def get_lan_ips() -> list[str]:
    """Return likely LAN IPv4 addresses, prioritizing real Wi-Fi/Ethernet adapters."""
    ips: list[str] = []
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.0.2.1", 80))
            primary = s.getsockname()[0]
            if primary:
                ips.append(primary)
    except OSError:
        pass

    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = str(info[4][0])
            if ip:
                ips.append(ip)
    except OSError:
        pass

    return rank_lan_ips(ips)


class _UdpDiscoveryProtocol(asyncio.DatagramProtocol):
    def __init__(self, server: AirRemoteServer) -> None:
        self._server = server
        self._transport: asyncio.DatagramTransport | None = None

    def connection_made(self, transport: asyncio.BaseTransport) -> None:
        self._transport = transport  # type: ignore[assignment]

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        if not self._transport:
            return
        if data.strip() != DISCOVER_MAGIC:
            return
        payload = json.dumps(
            {
                "service": "air-remote",
                "name": socket.gethostname(),
                "ips": self._server.lan_ips,
                "wsPort": self._server.ws_port,
                "httpsPort": self._server.https_port,
            },
            ensure_ascii=False,
        ).encode("utf-8")
        try:
            self._transport.sendto(payload, addr)
        except OSError:
            pass


class AirRemoteServer:
    """Runs LAN WebSocket control, HTTPS web prototype, UDP discovery, and watchdog."""

    def __init__(
        self,
        controller: RemoteSessionController,
        pairing_store: PairingStore,
        web_dir: Path | None = None,
        ws_port: int = DEFAULT_WS_PORT,
        https_port: int = DEFAULT_HTTPS_PORT,
        udp_port: int = DEFAULT_UDP_PORT,
        enable_https: bool = True,
        enable_udp: bool = True,
        cert_dir: Path | None = None,
    ) -> None:
        self.controller = controller
        self.pairing_store = pairing_store
        self.web_dir = web_dir
        self.ws_port = ws_port
        self.https_port = https_port
        self.udp_port = udp_port
        self.enable_https = enable_https
        self.enable_udp = enable_udp
        self.cert_dir = cert_dir
        self.lan_ips = get_lan_ips()

        self._app = self._build_app()
        self._runner: web.AppRunner | None = None
        self._ws_site: web.TCPSite | None = None
        self._https_site: web.TCPSite | None = None
        self._udp_transport: asyncio.DatagramTransport | None = None
        self._watchdog_task: asyncio.Task[None] | None = None
        self._active_ws: web.WebSocketResponse | None = None
        self._active_ws_session: str | None = None

    def _build_app(self) -> web.Application:
        app = web.Application()
        app.router.add_get("/api/info", self._handle_info)
        app.router.add_get("/ws", self._handle_ws)
        if self.web_dir and self.web_dir.exists():
            app.router.add_get("/", self._handle_index)
            app.router.add_static("/static", self.web_dir, show_index=False)
        return app

    async def start(self) -> None:
        self._runner = web.AppRunner(self._app, access_log=None)
        await self._runner.setup()

        self._ws_site = web.TCPSite(self._runner, host="0.0.0.0", port=self.ws_port)
        await self._ws_site.start()
        if self.ws_port == 0 and self._ws_site._server and self._ws_site._server.sockets:
            self.ws_port = int(self._ws_site._server.sockets[0].getsockname()[1])

        if self.enable_https:
            cert_path, key_path = ensure_local_https_cert(self.lan_ips, cert_dir=self.cert_dir)
            ssl_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ssl_ctx.load_cert_chain(str(cert_path), str(key_path))
            self._https_site = web.TCPSite(
                self._runner,
                host="0.0.0.0",
                port=self.https_port,
                ssl_context=ssl_ctx,
            )
            await self._https_site.start()
            if (
                self.https_port == 0
                and self._https_site._server
                and self._https_site._server.sockets
            ):
                self.https_port = int(self._https_site._server.sockets[0].getsockname()[1])

        if self.enable_udp:
            loop = asyncio.get_running_loop()
            try:
                transport, _ = await loop.create_datagram_endpoint(
                    lambda: _UdpDiscoveryProtocol(self),
                    local_addr=("0.0.0.0", self.udp_port),
                    allow_broadcast=True,
                )
                self._udp_transport = transport  # type: ignore[assignment]
            except OSError as exc:
                logger.warning("UDP discovery bind failed on port %s: %s", self.udp_port, exc)

        self._watchdog_task = asyncio.create_task(self._watchdog_loop())

    async def stop(self) -> None:
        if self._watchdog_task:
            self._watchdog_task.cancel()
            try:
                await self._watchdog_task
            except asyncio.CancelledError:
                pass
            self._watchdog_task = None

        await self.disconnect_active_client()
        self.controller.release_all_buttons()

        if self._udp_transport:
            self._udp_transport.close()
            self._udp_transport = None

        if self._runner:
            await self._runner.cleanup()
            self._runner = None

    async def disconnect_active_client(self) -> None:
        ws = self._active_ws
        session_id = self._active_ws_session
        self._active_ws = None
        self._active_ws_session = None
        if session_id:
            self.controller.detach_session(session_id)
        if ws and not ws.closed:
            try:
                await ws.close(code=4000, message=b"Disconnected by host")
            except Exception:
                pass

    async def _watchdog_loop(self) -> None:
        while True:
            await asyncio.sleep(0.2)
            if self.controller.check_watchdog():
                logger.warning("Active session timed out; buttons released.")
                ws = self._active_ws
                self._active_ws = None
                self._active_ws_session = None
                if ws and not ws.closed:
                    try:
                        await ws.close(code=4001, message=b"Heartbeat timeout")
                    except Exception:
                        pass

    async def _handle_index(self, request: web.Request) -> web.StreamResponse:
        assert self.web_dir is not None
        return web.FileResponse(self.web_dir / "index.html")

    async def _handle_info(self, request: web.Request) -> web.Response:
        return web.json_response(
            {
                "service": "air-remote",
                "name": socket.gethostname(),
                "wsPort": self.ws_port,
                "httpsPort": self.https_port,
                "paired": self.pairing_store.paired_device is not None,
                "connected": self.controller.active_session_id is not None,
                "paused": self.controller.paused,
            }
        )

    def _enable_tcp_nodelay(self, request: web.Request) -> None:
        transport = request.transport
        if transport is None:
            return
        sock = transport.get_extra_info("socket")
        if sock is not None:
            try:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass

    async def _handle_ws(self, request: web.Request) -> web.WebSocketResponse:
        self._enable_tcp_nodelay(request)
        ws = web.WebSocketResponse(max_msg_size=128 * 1024, autoping=True)
        await ws.prepare(request)

        # Require first frame to be pair or auth within 10s
        try:
            first_raw = await asyncio.wait_for(ws.receive(), timeout=10.0)
        except asyncio.TimeoutError:
            await ws.send_json({"type": "auth_error", "code": "AUTH_TIMEOUT", "message": "认证超时。"})
            await ws.close()
            return ws

        if first_raw.type != WSMsgType.TEXT:
            await ws.close()
            return ws

        try:
            first_msg: dict[str, Any] = json.loads(first_raw.data)
        except ValueError:
            await ws.send_json({"type": "auth_error", "code": "BAD_JSON", "message": "无效 JSON。"})
            await ws.close()
            return ws

        msg_type = first_msg.get("type")
        issued_token: str | None = None
        if msg_type == "pair":
            device = self.pairing_store.verify_and_consume_pin(
                pin=str(first_msg.get("pin", "")),
                device_name=str(first_msg.get("deviceName", "Mobile Browser")),
            )
            if device is None:
                await ws.send_json(
                    {
                        "type": "auth_error",
                        "code": "INVALID_PIN",
                        "message": "配对码错误、已过期或已使用，请在电脑端查看最新配对码。",
                    }
                )
                await ws.close()
                return ws
            issued_token = device.token
        elif msg_type == "auth":
            device = self.pairing_store.verify_token(str(first_msg.get("token", "")))
            if device is None:
                await ws.send_json(
                    {
                        "type": "auth_error",
                        "code": "INVALID_TOKEN",
                        "message": "配对凭据已失效，请重新输入配对码。",
                    }
                )
                await ws.close()
                return ws
        else:
            await ws.send_json(
                {"type": "auth_error", "code": "AUTH_REQUIRED", "message": "请先配对或认证。"}
            )
            await ws.close()
            return ws

        # Enforce single active controller in v1
        if self._active_ws and not self._active_ws.closed:
            try:
                await self._active_ws.close(code=4002, message=b"Replaced by new connection")
            except Exception:
                pass

        session_id = secrets.token_hex(12)
        self._active_ws = ws
        self._active_ws_session = session_id
        self.controller.attach_session(session_id, device.device_name)

        auth_ok: dict[str, Any] = {
            "type": "auth_ok",
            "sessionId": session_id,
            "hostName": socket.gethostname(),
            "deviceName": device.device_name,
            "paused": self.controller.paused,
        }
        if issued_token is not None:
            auth_ok["token"] = issued_token
        await ws.send_json(auth_ok)

        try:
            async for frame in ws:
                if frame.type == WSMsgType.TEXT:
                    try:
                        payload = json.loads(frame.data)
                    except ValueError:
                        continue
                    if not isinstance(payload, dict):
                        continue
                    resp = self.controller.handle_message(session_id, payload)
                    if resp is not None:
                        await ws.send_json(resp)
                elif frame.type in (WSMsgType.CLOSE, WSMsgType.ERROR):
                    break
        finally:
            if self._active_ws is ws:
                self._active_ws = None
                self._active_ws_session = None
            self.controller.detach_session(session_id)

        return ws
