"""End-to-end async integration tests for WebSocket, HTTPS prototype, and UDP discovery."""

from __future__ import annotations

import asyncio
import json
import socket
import ssl
from pathlib import Path

import aiohttp
import pytest

from air_remote.protocol import PairingStore, RemoteSessionController
from air_remote.server import AirRemoteServer, DISCOVER_MAGIC, rank_lan_ips
from tests.test_protocol import FakeInputBackend


def test_rank_lan_ips_prefers_real_lan_over_tun_and_wsl() -> None:
    ranked = rank_lan_ips(["198.18.0.1", "26.60.163.194", "172.25.96.1", "10.39.145.17", "127.0.0.1"])
    assert ranked[0] == "10.39.145.17"
    assert ranked[-1] == "198.18.0.1"
    assert "127.0.0.1" not in ranked


@pytest.mark.asyncio
async def test_ws_pairing_control_watchdog_and_https_static(tmp_path: Path) -> None:
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    pin = store.generate_pin(ttl_seconds=120.0).pin
    ctrl = RemoteSessionController(backend, store, watchdog_timeout_s=0.45)

    web_dir = Path(__file__).resolve().parent.parent.parent / "web_prototype"
    server = AirRemoteServer(
        controller=ctrl,
        pairing_store=store,
        web_dir=web_dir,
        ws_port=0,
        https_port=0,
        udp_port=0,
        enable_https=True,
        enable_udp=False,
        cert_dir=tmp_path / "certs",
    )
    await server.start()
    try:
        ssl_no_verify = ssl.create_default_context()
        ssl_no_verify.check_hostname = False
        ssl_no_verify.verify_mode = ssl.CERT_NONE

        async with aiohttp.ClientSession() as session:
            # 1. HTTPS serves mobile web prototype index.html
            async with session.get(
                f"https://127.0.0.1:{server.https_port}/",
                ssl=ssl_no_verify,
            ) as resp:
                assert resp.status == 200
                html = await resp.text()
                assert "AirRemote" in html

            # 2. Info API
            async with session.get(f"http://127.0.0.1:{server.ws_port}/api/info") as resp:
                assert resp.status == 200
                info = await resp.json()
                assert info["service"] == "air-remote"
                assert info["paired"] is False

            # 3. Unpaired/wrong PIN rejected
            async with session.ws_connect(f"http://127.0.0.1:{server.ws_port}/ws") as ws:
                await ws.send_json({"type": "pair", "pin": "9999" if pin != "9999" else "0000"})
                msg = await ws.receive_json()
                assert msg["type"] == "auth_error"
                assert msg["code"] == "INVALID_PIN"

            # 4. Valid PIN pairs, moves cursor, holds left, then watchdog releases on silence
            async with session.ws_connect(f"http://127.0.0.1:{server.ws_port}/ws") as ws:
                await ws.send_json({"type": "pair", "pin": pin, "deviceName": "Huawei P50 Pro"})
                auth_ok = await ws.receive_json()
                assert auth_ok["type"] == "auth_ok"
                token = auth_ok["token"]

                await ws.send_json({"type": "move", "dx": 12, "dy": -8, "seq": 1})
                await ws.send_json({"type": "btn", "button": "left", "action": "down", "seq": 2})
                await ws.send_json({"type": "scroll", "delta": -120, "seq": 3})

                # Wait longer than watchdog timeout (0.45s + 0.2s tick)
                await asyncio.sleep(0.85)
                assert ("move", 12, -8) in backend.events
                assert ("btn", "left", True) in backend.events
                assert ("wheel", -120) in backend.events
                assert ("btn", "left", False) in backend.events

            # 5. Reconnect using saved token & submit text
            async with session.ws_connect(f"http://127.0.0.1:{server.ws_port}/ws") as ws:
                await ws.send_json({"type": "auth", "token": token})
                auth_ok = await ws.receive_json()
                assert auth_ok["type"] == "auth_ok"

                await ws.send_json({"type": "draft_begin", "seq": 1})
                target = await ws.receive_json()
                assert target["type"] == "draft_target"
                assert target["hwnd"] == 101

                await ws.send_json(
                    {
                        "type": "text_submit",
                        "requestId": "req_e2e_1",
                        "text": "仅回复收到，不调用工具",
                        "submitMode": "enter",
                        "seq": 2,
                    }
                )
                res = await ws.receive_json()
                assert res["type"] == "text_result"
                assert res["status"] == "sent"
                assert backend.submit_calls == [("仅回复收到，不调用工具", 101, "enter")]

            # 6. Unpair revokes token immediately
            ctrl.unpair_and_disconnect()
            async with session.ws_connect(f"http://127.0.0.1:{server.ws_port}/ws") as ws:
                await ws.send_json({"type": "auth", "token": token})
                err = await ws.receive_json()
                assert err["type"] == "auth_error"
                assert err["code"] == "INVALID_TOKEN"
    finally:
        await server.stop()


@pytest.mark.asyncio
async def test_udp_discovery_response(tmp_path: Path) -> None:
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    ctrl = RemoteSessionController(backend, store)
    server = AirRemoteServer(
        controller=ctrl,
        pairing_store=store,
        ws_port=0,
        https_port=0,
        udp_port=0,
        enable_https=False,
        enable_udp=True,
    )
    await server.start()
    try:
        assert server._udp_transport is not None
        actual_udp_port = server._udp_transport.get_extra_info("sockname")[1]

        def _probe_udp() -> bytes:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as cli:
                cli.settimeout(2.0)
                cli.sendto(DISCOVER_MAGIC, ("127.0.0.1", actual_udp_port))
                data, _ = cli.recvfrom(4096)
                return data

        data = await asyncio.to_thread(_probe_udp)
        payload = json.loads(data.decode("utf-8"))
        assert payload["service"] == "air-remote"
        assert payload["wsPort"] == server.ws_port
    finally:
        await server.stop()
