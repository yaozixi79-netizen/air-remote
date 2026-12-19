"""End-to-end async integration tests for WebSocket, interactive pairing, and UDP discovery."""

from __future__ import annotations

import asyncio
import json
import socket
from pathlib import Path

import aiohttp
import pytest

from air_remote.protocol import PairingStore, PendingPairRequest, RemoteSessionController
from air_remote.server import AirRemoteServer, DISCOVER_MAGIC, PROTOCOL_VERSION, rank_lan_ips
from tests.test_protocol import FakeInputBackend


def test_rank_lan_ips_prefers_real_lan_over_tun_and_wsl() -> None:
    ranked = rank_lan_ips(["198.18.0.1", "26.60.163.194", "172.25.96.1", "192.168.1.100", "127.0.0.1"])
    assert ranked[0] == "192.168.1.100"
    assert ranked[-1] == "198.18.0.1"
    assert "127.0.0.1" not in ranked


def test_host_id_persists_across_restarts(tmp_path: Path) -> None:
    store1 = PairingStore(storage_path=tmp_path / "paired.json")
    store2 = PairingStore(storage_path=tmp_path / "paired.json")
    assert len(store1.host_id) == 16
    assert store1.host_id == store2.host_id


@pytest.mark.asyncio
async def test_interactive_pair_approve_reject_and_timeout(tmp_path: Path) -> None:
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    ctrl = RemoteSessionController(backend, store, watchdog_timeout_s=1.0)
    seen_requests: list[PendingPairRequest | None] = []

    server = AirRemoteServer(
        controller=ctrl,
        pairing_store=store,
        ws_port=0,
        enable_https=False,
        enable_udp=False,
        pair_request_timeout_s=0.4,
        on_pair_request=lambda req: seen_requests.append(req),
    )
    await server.start()
    try:
        async with aiohttp.ClientSession() as session:
            # 1. Interactive approve -> receives verify code, approves on host, gets token & controls PC
            async with session.ws_connect(f"http://127.0.0.1:{server.ws_port}/ws") as ws:
                await ws.send_json(
                    {
                        "type": "pair_request",
                        "deviceName": "Xiaomi 14",
                        "deviceModel": "23127PN0CC",
                    }
                )
                pending = await ws.receive_json()
                assert pending["type"] == "pair_pending"
                assert len(pending["verifyCode"]) == 4

                # Host user clicks "Allow & Remember"
                assert server.resolve_pair_request(pending["requestId"], approved=True) is True
                auth_ok = await ws.receive_json()
                assert auth_ok["type"] == "auth_ok"
                assert auth_ok["hostId"] == store.host_id
                assert auth_ok["token"]

                await ws.send_json({"type": "move", "dx": 15, "dy": -6, "seq": 1})
                await asyncio.sleep(0.05)
                assert ("move", 15, -6) in backend.events

            # 2. Interactive reject -> receives PAIR_REJECTED
            async with session.ws_connect(f"http://127.0.0.1:{server.ws_port}/ws") as ws:
                await ws.send_json({"type": "pair_request", "deviceName": "Stranger Phone"})
                pending = await ws.receive_json()
                assert pending["type"] == "pair_pending"
                assert server.resolve_pair_request(pending["requestId"], approved=False) is True
                err = await ws.receive_json()
                assert err["type"] == "auth_error"
                assert err["code"] == "PAIR_REJECTED"

            # 3. Interactive timeout -> receives PAIR_TIMEOUT
            async with session.ws_connect(f"http://127.0.0.1:{server.ws_port}/ws") as ws:
                await ws.send_json({"type": "pair_request", "deviceName": "Ignored Phone"})
                pending = await ws.receive_json()
                assert pending["type"] == "pair_pending"
                err = await ws.receive_json()
                assert err["type"] == "auth_error"
                assert err["code"] == "PAIR_TIMEOUT"

        assert any(r is not None for r in seen_requests)
        assert seen_requests[-1] is None
    finally:
        await server.stop()


@pytest.mark.asyncio
async def test_ws_pin_pairing_control_watchdog_and_unpair(tmp_path: Path) -> None:
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    pin = store.generate_pin(ttl_seconds=120.0).pin
    ctrl = RemoteSessionController(backend, store, watchdog_timeout_s=0.45)

    server = AirRemoteServer(
        controller=ctrl,
        pairing_store=store,
        ws_port=0,
        enable_https=False,
        enable_udp=False,
    )
    await server.start()
    try:
        async with aiohttp.ClientSession() as session:
            # Info API includes hostId and protocolVersion
            async with session.get(f"http://127.0.0.1:{server.ws_port}/api/info") as resp:
                assert resp.status == 200
                info = await resp.json()
                assert info["service"] == "air-remote"
                assert info["protocolVersion"] == PROTOCOL_VERSION
                assert info["hostId"] == store.host_id

            # Wrong PIN rejected
            async with session.ws_connect(f"http://127.0.0.1:{server.ws_port}/ws") as ws:
                await ws.send_json({"type": "pair", "pin": "9999" if pin != "9999" else "0000"})
                msg = await ws.receive_json()
                assert msg["type"] == "auth_error"
                assert msg["code"] == "INVALID_PIN"

            # Valid PIN pairs, holds left, then watchdog releases on silence
            async with session.ws_connect(f"http://127.0.0.1:{server.ws_port}/ws") as ws:
                await ws.send_json({"type": "pair", "pin": pin, "deviceName": "Android Phone"})
                auth_ok = await ws.receive_json()
                assert auth_ok["type"] == "auth_ok"
                token = auth_ok["token"]

                await ws.send_json({"type": "move", "dx": 12, "dy": -8, "seq": 1})
                await ws.send_json({"type": "btn", "button": "left", "action": "down", "seq": 2})
                await ws.send_json({"type": "scroll", "delta": -120, "seq": 3})

                await asyncio.sleep(0.85)
                assert ("move", 12, -8) in backend.events
                assert ("btn", "left", True) in backend.events
                assert ("wheel", -120) in backend.events
                assert ("btn", "left", False) in backend.events

            # Reconnect using saved token & submit text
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

            # Unpair revokes token immediately
            ctrl.unpair_and_disconnect()
            async with session.ws_connect(f"http://127.0.0.1:{server.ws_port}/ws") as ws:
                await ws.send_json({"type": "auth", "token": token})
                err = await ws.receive_json()
                assert err["type"] == "auth_error"
                assert err["code"] == "INVALID_TOKEN"
    finally:
        await server.stop()


@pytest.mark.asyncio
async def test_udp_discovery_v2_response(tmp_path: Path) -> None:
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    ctrl = RemoteSessionController(backend, store)
    server = AirRemoteServer(
        controller=ctrl,
        pairing_store=store,
        ws_port=0,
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
        assert payload["protocolVersion"] == PROTOCOL_VERSION
        assert payload["hostId"] == store.host_id
        assert payload["wsPort"] == server.ws_port
    finally:
        await server.stop()
