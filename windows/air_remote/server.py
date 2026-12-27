"""Async WSS-only (TLS) WebSocket, interactive pairing approval, and UDP LAN discovery server."""

from __future__ import annotations

import asyncio
import json
import logging
import secrets
import socket
import ssl
from pathlib import Path
from typing import Any, Callable

from aiohttp import WSMsgType, web

from . import __version__
from .certs import HostTlsIdentity, ensure_host_tls_identity
from .protocol import (
    PROTOCOL_VERSION,
    PairingStore,
    PendingPairRequest,
    RemoteSessionController,
)

logger = logging.getLogger("air_remote.server")

DEFAULT_UDP_PORT = 27182
DEFAULT_WS_PORT = 27183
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
            a, b, _c, d = (int(p) for p in parts)
        except ValueError:
            return (9, ip)
        if a == 198 and b in (18, 19):
            return (8, ip)
        if a == 26 or (a == 100 and 64 <= b <= 127):
            return (7, ip)
        is_rfc1918 = (a == 192 and b == 168) or a == 10 or (a == 172 and 16 <= b <= 31)
        if is_rfc1918:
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
        # Refresh LAN IPs dynamically in case Wi-Fi changed (and keep leaf SANs synced)
        self._server.refresh_network_ips()
        payload = json.dumps(
            {
                "service": "air-remote",
                "protocolVersion": PROTOCOL_VERSION,
                "serverVersion": __version__,
                "hostId": self._server.pairing_store.host_id,
                "name": socket.gethostname(),
                "ips": self._server.lan_ips,
                "wsPort": self._server.ws_port,
                "tls": True,
            },
            ensure_ascii=False,
        ).encode("utf-8")
        try:
            self._transport.sendto(payload, addr)
        except OSError:
            pass


class AirRemoteServer:
    """Runs LAN WSS-only control, interactive pairing approval, UDP discovery, and watchdog."""

    def __init__(
        self,
        controller: RemoteSessionController,
        pairing_store: PairingStore,
        ws_port: int = DEFAULT_WS_PORT,
        udp_port: int = DEFAULT_UDP_PORT,
        enable_udp: bool = True,
        cert_dir: Path | None = None,
        pair_request_timeout_s: float = 60.0,
        on_pair_request: Callable[[PendingPairRequest | None], None] | None = None,
    ) -> None:
        self.controller = controller
        self.pairing_store = pairing_store
        self.ws_port = ws_port
        self.udp_port = udp_port
        self.enable_udp = enable_udp
        self.cert_dir = cert_dir or (pairing_store.storage_dir / "certs")
        self.pair_request_timeout_s = pair_request_timeout_s
        self._on_pair_request = on_pair_request
        self.lan_ips = get_lan_ips()
        self.tls_identity: HostTlsIdentity | None = None

        self._app = self._build_app()
        self._runner: web.AppRunner | None = None
        self._ws_site: web.TCPSite | None = None
        self._ssl_ctx: ssl.SSLContext | None = None
        self._udp_transport: asyncio.DatagramTransport | None = None
        self._watchdog_task: asyncio.Task[None] | None = None
        self._active_ws: web.WebSocketResponse | None = None
        self._active_ws_session: str | None = None

        self._pending_pair_id: str | None = None
        self._pending_pair_future: asyncio.Future[bool] | None = None

    def _build_app(self) -> web.Application:
        app = web.Application()
        app.router.add_get("/api/info", self._handle_info)
        app.router.add_get("/ws", self._handle_ws)
        return app

    def _ensure_tls_identity_and_context(self) -> ssl.SSLContext:
        identity = ensure_host_tls_identity(
            host_id=self.pairing_store.host_id,
            lan_ips=self.lan_ips,
            cert_dir=self.cert_dir,
        )
        self.tls_identity = identity
        if self._ssl_ctx is None:
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.minimum_version = ssl.TLSVersion.TLSv1_2
            self._ssl_ctx = ctx
        self._ssl_ctx.load_cert_chain(
            str(identity.fullchain_path),
            str(identity.server_key_path),
        )
        return self._ssl_ctx

    def refresh_network_ips(self, custom_ips: list[str] | None = None) -> list[str]:
        """Refresh LAN IP list and reissue leaf SANs (keeping persistent Host CA unchanged)."""
        new_ips = rank_lan_ips(custom_ips) if custom_ips is not None else get_lan_ips()
        ips_changed = set(new_ips) != set(self.lan_ips)
        self.lan_ips = new_ips
        if self._ssl_ctx is not None and (ips_changed or self.tls_identity is None):
            try:
                self._ensure_tls_identity_and_context()
            except Exception as exc:
                logger.warning("Failed to refresh leaf TLS cert for new LAN IPs: %s", exc)
        return self.lan_ips

    async def start(self) -> None:
        ssl_ctx = self._ensure_tls_identity_and_context()

        self._runner = web.AppRunner(self._app, access_log=None)
        await self._runner.setup()

        # WSS-only listener: plaintext ws:// control is strictly disabled with no fallback.
        self._ws_site = web.TCPSite(
            self._runner,
            host="0.0.0.0",
            port=self.ws_port,
            ssl_context=ssl_ctx,
        )
        await self._ws_site.start()
        if self.ws_port == 0 and self._ws_site._server and self._ws_site._server.sockets:
            self.ws_port = int(self._ws_site._server.sockets[0].getsockname()[1])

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
        self.resolve_pair_request(self._pending_pair_id or "", approved=False)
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

    def resolve_pair_request(self, request_id: str, approved: bool) -> bool:
        """Called by desktop GUI/tray when user clicks Allow or Reject on a pending pair prompt."""
        if (
            not request_id
            or self._pending_pair_id != request_id
            or self._pending_pair_future is None
            or self._pending_pair_future.done()
        ):
            return False
        self._pending_pair_future.set_result(bool(approved))
        return True

    def _notify_pair_ui(self, req: PendingPairRequest | None) -> None:
        if self._on_pair_request:
            self._on_pair_request(req)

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

    async def broadcast_host_state(self) -> None:
        """Immediately push pause state and capability changes to the connected phone."""
        ws = self._active_ws
        if ws is None or ws.closed:
            return
        try:
            await ws.send_json(
                {
                    "type": "host_state",
                    "paused": self.controller.paused,
                    "capabilities": self.controller.capabilities,
                }
            )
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

    async def _handle_info(self, request: web.Request) -> web.Response:
        return web.json_response(
            {
                "service": "air-remote",
                "protocolVersion": PROTOCOL_VERSION,
                "serverVersion": __version__,
                "hostId": self.pairing_store.host_id,
                "name": socket.gethostname(),
                "ips": self.lan_ips,
                "wsPort": self.ws_port,
                "tls": True,
                "certFingerprint": (
                    self.tls_identity.fingerprint_sha256 if self.tls_identity else ""
                ),
                "paired": self.pairing_store.paired_device is not None,
                "connected": self.controller.active_session_id is not None,
                "connectedClientVersion": self.controller.connected_client_version,
                "paused": self.controller.paused,
                "capabilities": self.controller.capabilities,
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

    async def _await_interactive_approval(
        self,
        ws: web.WebSocketResponse,
        req: PendingPairRequest,
    ) -> tuple[bool, str]:
        """Wait for desktop approval, client cancel/close, or timeout."""
        if self._pending_pair_future and not self._pending_pair_future.done():
            self._pending_pair_future.set_result(False)

        loop = asyncio.get_running_loop()
        decision_future: asyncio.Future[bool] = loop.create_future()
        self._pending_pair_id = req.request_id
        self._pending_pair_future = decision_future
        self._notify_pair_ui(req)

        approved = False
        recv_task = asyncio.create_task(ws.receive())
        try:
            done, pending = await asyncio.wait(
                {decision_future, recv_task},
                timeout=self.pair_request_timeout_s,
                return_when=asyncio.FIRST_COMPLETED,
            )
            for task in pending:
                task.cancel()
                try:
                    await task
                except (asyncio.CancelledError, Exception):
                    pass

            if decision_future in done:
                approved = bool(decision_future.result())
                return approved, ("OK" if approved else "PAIR_REJECTED")
            if recv_task in done:
                return False, "PAIR_CANCELLED"
            return False, "PAIR_TIMEOUT"
        finally:
            if self._pending_pair_id == req.request_id:
                self._pending_pair_id = None
                self._pending_pair_future = None
                if not approved:
                    self.pairing_store.reject_pending_request(req.request_id)
                self._notify_pair_ui(None)

    async def _handle_ws(self, request: web.Request) -> web.WebSocketResponse:
        # Defense-in-depth: never accept non-TLS WebSocket upgrades.
        if not request.secure:
            raise web.HTTPUpgradeRequired(text="TLS (WSS) is required.")

        self._enable_tcp_nodelay(request)
        ws = web.WebSocketResponse(max_msg_size=128 * 1024, autoping=True)
        await ws.prepare(request)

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

        if not isinstance(first_msg, dict):
            await ws.send_json({"type": "auth_error", "code": "BAD_JSON", "message": "无效消息格式。"})
            await ws.close()
            return ws

        client_proto = first_msg.get("protocolVersion")
        if client_proto != PROTOCOL_VERSION:
            await ws.send_json(
                {
                    "type": "auth_error",
                    "code": "PROTOCOL_MISMATCH",
                    "protocolVersion": PROTOCOL_VERSION,
                    "serverVersion": __version__,
                    "message": (
                        f"协议版本不兼容（电脑端需要协议 v{PROTOCOL_VERSION} / AirRemote v{__version__}），"
                        "请将电脑端和手机端都升级到最新版本后重新配对。"
                    ),
                }
            )
            await ws.close()
            return ws

        msg_type = first_msg.get("type")
        client_version = str(first_msg.get("clientVersion", "")).strip()[:32]
        issued_token: str | None = None
        device = None

        if msg_type == "pair_request":
            remote_ip = request.remote or ""
            req = self.pairing_store.create_pending_request(
                device_name=str(first_msg.get("deviceName", "Android Phone")),
                device_model=str(first_msg.get("deviceModel", "")),
                remote_ip=remote_ip,
                ttl_seconds=self.pair_request_timeout_s,
            )
            await ws.send_json(
                {
                    "type": "pair_pending",
                    "requestId": req.request_id,
                    "verifyCode": req.verify_code,
                    "hostName": socket.gethostname(),
                    "protocolVersion": PROTOCOL_VERSION,
                    "certFingerprint": (
                        self.tls_identity.fingerprint_sha256 if self.tls_identity else ""
                    ),
                    "expiresIn": int(self.pair_request_timeout_s),
                }
            )
            approved, code = await self._await_interactive_approval(ws, req)
            if not approved:
                if not ws.closed:
                    reason = {
                        "PAIR_REJECTED": "电脑端拒绝了连接请求。",
                        "PAIR_TIMEOUT": "电脑端未在 60 秒内确认，请重试。",
                        "PAIR_CANCELLED": "手机已取消配对。",
                    }.get(code, "配对未通过。")
                    await ws.send_json({"type": "auth_error", "code": code, "message": reason})
                    await ws.close()
                return ws

            device = self.pairing_store.approve_pending_request(req.request_id)
            if device is None:
                await ws.send_json(
                    {"type": "auth_error", "code": "PAIR_EXPIRED", "message": "配对请求已过期，请重试。"}
                )
                await ws.close()
                return ws
            issued_token = device.token

        elif msg_type == "pair":
            device = self.pairing_store.verify_and_consume_pin(
                pin=str(first_msg.get("pin", "")),
                device_name=str(first_msg.get("deviceName", "Android Phone")),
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
                        "message": "配对凭据已失效或协议已升级，请重新配对。",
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

        # Enforce single active controller
        if self._active_ws and not self._active_ws.closed:
            try:
                await self._active_ws.close(code=4002, message=b"Replaced by new connection")
            except Exception:
                pass

        session_id = secrets.token_hex(12)
        self._active_ws = ws
        self._active_ws_session = session_id
        self.controller.attach_session(
            session_id,
            device.device_name,
            client_version=client_version,
        )

        auth_ok: dict[str, Any] = {
            "type": "auth_ok",
            "sessionId": session_id,
            "protocolVersion": PROTOCOL_VERSION,
            "serverVersion": __version__,
            "hostId": self.pairing_store.host_id,
            "hostName": socket.gethostname(),
            "deviceName": device.device_name,
            "certFingerprint": (
                self.tls_identity.fingerprint_sha256 if self.tls_identity else ""
            ),
            "paused": self.controller.paused,
            "capabilities": self.controller.capabilities,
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
