"""End-to-end async integration tests for WSS-only TLS, persistent certs, pairing, and UDP discovery."""

from __future__ import annotations

import asyncio
import json
import socket
import ssl
from pathlib import Path

import aiohttp
import pytest
from cryptography import x509

from air_remote.certs import ensure_host_tls_identity
from air_remote.protocol import (
    PROTOCOL_VERSION,
    PairingStore,
    PendingPairRequest,
    RemoteSessionController,
)
from air_remote.server import AirRemoteServer, DISCOVER_MAGIC, rank_lan_ips
from tests.test_protocol import FakeInputBackend


def _strict_ssl_context(ca_cert_path: Path) -> ssl.SSLContext:
    ctx = ssl.create_default_context(cafile=str(ca_cert_path))
    ctx.check_hostname = True
    ctx.verify_mode = ssl.CERT_REQUIRED
    return ctx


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


def test_tls_identity_persists_across_ip_changes(tmp_path: Path) -> None:
    cert_dir = tmp_path / "certs"
    id1 = ensure_host_tls_identity("host1234", ["192.168.1.100"], cert_dir=cert_dir)
    ca_bytes_before = id1.ca_cert_path.read_bytes()

    # IP changes -> leaf cert updates SANs, but persistent Host CA identity & fingerprint stay identical
    id2 = ensure_host_tls_identity("host1234", ["192.168.1.205"], cert_dir=cert_dir)
    assert id2.fingerprint_sha256 == id1.fingerprint_sha256
    assert id2.short_fingerprint == id1.short_fingerprint
    assert id2.ca_cert_path.read_bytes() == ca_bytes_before

    leaf = x509.load_pem_x509_certificate(id2.server_cert_path.read_bytes())
    san = leaf.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
    san_ips = {str(ip) for ip in san.get_values_for_type(x509.IPAddress)}
    assert "192.168.1.205" in san_ips
    assert "127.0.0.1" in san_ips


@pytest.mark.asyncio
async def test_plaintext_ws_rejected_and_protocol_mismatch_fails_safely(tmp_path: Path) -> None:
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    ctrl = RemoteSessionController(backend, store, watchdog_timeout_s=1.0)
    server = AirRemoteServer(
        controller=ctrl,
        pairing_store=store,
        ws_port=0,
        enable_udp=False,
    )
    await server.start()
    try:
        assert server.tls_identity is not None
        client_ssl = _strict_ssl_context(server.tls_identity.ca_cert_path)

        async with aiohttp.ClientSession() as session:
            # 1. Plaintext ws:// connection MUST fail (no plaintext fallback)
            with pytest.raises(aiohttp.ClientError):
                async with session.ws_connect(f"http://127.0.0.1:{server.ws_port}/ws"):
                    pass

            # 2. Untrusted/wrong CA MUST fail TLS verification
            other_id = ensure_host_tls_identity("otherhost", ["127.0.0.1"], cert_dir=tmp_path / "other")
            wrong_ssl = _strict_ssl_context(other_id.ca_cert_path)
            with pytest.raises(aiohttp.ClientError):
                async with session.ws_connect(
                    f"wss://127.0.0.1:{server.ws_port}/ws", ssl=wrong_ssl
                ):
                    pass

            # 3. Old protocolVersion (v2 or missing) rejected cleanly with upgrade hint
            async with session.ws_connect(
                f"wss://127.0.0.1:{server.ws_port}/ws", ssl=client_ssl
            ) as ws:
                await ws.send_json(
                    {"type": "pair_request", "protocolVersion": 2, "deviceName": "Old App"}
                )
                err = await ws.receive_json()
                assert err["type"] == "auth_error"
                assert err["code"] == "PROTOCOL_MISMATCH"
                assert err["protocolVersion"] == PROTOCOL_VERSION
    finally:
        await server.stop()


@pytest.mark.asyncio
async def test_interactive_pair_approve_reject_and_timeout_over_wss(tmp_path: Path) -> None:
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    ctrl = RemoteSessionController(backend, store, watchdog_timeout_s=1.0)
    seen_requests: list[PendingPairRequest | None] = []

    server = AirRemoteServer(
        controller=ctrl,
        pairing_store=store,
        ws_port=0,
        enable_udp=False,
        pair_request_timeout_s=0.4,
        on_pair_request=lambda req: seen_requests.append(req),
    )
    await server.start()
    try:
        assert server.tls_identity is not None
        client_ssl = _strict_ssl_context(server.tls_identity.ca_cert_path)

        async with aiohttp.ClientSession() as session:
            # 1. Interactive approve -> receives verify code + fingerprint, approves on host, gets token
            async with session.ws_connect(
                f"wss://127.0.0.1:{server.ws_port}/ws", ssl=client_ssl
            ) as ws:
                await ws.send_json(
                    {
                        "type": "pair_request",
                        "protocolVersion": PROTOCOL_VERSION,
                        "deviceName": "Xiaomi 14",
                        "deviceModel": "23127PN0CC",
                    }
                )
                pending = await ws.receive_json()
                assert pending["type"] == "pair_pending"
                assert len(pending["verifyCode"]) == 4
                assert pending["certFingerprint"] == server.tls_identity.fingerprint_sha256

                assert server.resolve_pair_request(pending["requestId"], approved=True) is True
                auth_ok = await ws.receive_json()
                assert auth_ok["type"] == "auth_ok"
                assert auth_ok["protocolVersion"] == PROTOCOL_VERSION
                assert auth_ok["hostId"] == store.host_id
                assert auth_ok["token"]

                await ws.send_json({"type": "move", "dx": 15, "dy": -6, "seq": 1})
                await asyncio.sleep(0.05)
                assert ("move", 15, -6) in backend.events

            # 2. Interactive reject -> receives PAIR_REJECTED
            async with session.ws_connect(
                f"wss://127.0.0.1:{server.ws_port}/ws", ssl=client_ssl
            ) as ws:
                await ws.send_json(
                    {
                        "type": "pair_request",
                        "protocolVersion": PROTOCOL_VERSION,
                        "deviceName": "Stranger Phone",
                    }
                )
                pending = await ws.receive_json()
                assert pending["type"] == "pair_pending"
                assert server.resolve_pair_request(pending["requestId"], approved=False) is True
                err = await ws.receive_json()
                assert err["type"] == "auth_error"
                assert err["code"] == "PAIR_REJECTED"

            # 3. Interactive timeout -> receives PAIR_TIMEOUT
            async with session.ws_connect(
                f"wss://127.0.0.1:{server.ws_port}/ws", ssl=client_ssl
            ) as ws:
                await ws.send_json(
                    {
                        "type": "pair_request",
                        "protocolVersion": PROTOCOL_VERSION,
                        "deviceName": "Ignored Phone",
                    }
                )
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
async def test_wss_pin_pairing_control_watchdog_target_lock_and_unpair(tmp_path: Path) -> None:
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    pin = store.generate_pin(ttl_seconds=120.0).pin
    ctrl = RemoteSessionController(backend, store, watchdog_timeout_s=0.45)

    server = AirRemoteServer(
        controller=ctrl,
        pairing_store=store,
        ws_port=0,
        enable_udp=False,
    )
    await server.start()
    try:
        assert server.tls_identity is not None
        client_ssl = _strict_ssl_context(server.tls_identity.ca_cert_path)
        initial_fp = server.tls_identity.fingerprint_sha256

        async with aiohttp.ClientSession() as session:
            # Info API over HTTPS includes hostId, protocolVersion=3, tls=True, certFingerprint
            async with session.get(
                f"https://127.0.0.1:{server.ws_port}/api/info", ssl=client_ssl
            ) as resp:
                assert resp.status == 200
                info = await resp.json()
                assert info["service"] == "air-remote"
                assert info["protocolVersion"] == PROTOCOL_VERSION
                assert info["tls"] is True
                assert info["certFingerprint"] == initial_fp
                assert info["hostId"] == store.host_id

            # Wrong PIN rejected
            async with session.ws_connect(
                f"wss://127.0.0.1:{server.ws_port}/ws", ssl=client_ssl
            ) as ws:
                await ws.send_json(
                    {
                        "type": "pair",
                        "protocolVersion": PROTOCOL_VERSION,
                        "pin": "9999" if pin != "9999" else "0000",
                    }
                )
                msg = await ws.receive_json()
                assert msg["type"] == "auth_error"
                assert msg["code"] == "INVALID_PIN"

            # Valid PIN pairs, holds left, then watchdog releases on silence
            async with session.ws_connect(
                f"wss://127.0.0.1:{server.ws_port}/ws", ssl=client_ssl
            ) as ws:
                await ws.send_json(
                    {
                        "type": "pair",
                        "protocolVersion": PROTOCOL_VERSION,
                        "pin": pin,
                        "deviceName": "Android Phone",
                    }
                )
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

            # Simulate LAN IP change -> persistent Host CA stays valid for strict TLS reconnect
            server.refresh_network_ips(["192.168.50.88"])
            assert server.tls_identity.fingerprint_sha256 == initial_fp

            # Reconnect using saved token & submit text with locked targetId
            async with session.ws_connect(
                f"wss://127.0.0.1:{server.ws_port}/ws", ssl=client_ssl
            ) as ws:
                await ws.send_json(
                    {"type": "auth", "protocolVersion": PROTOCOL_VERSION, "token": token}
                )
                auth_ok = await ws.receive_json()
                assert auth_ok["type"] == "auth_ok"

                await ws.send_json({"type": "draft_begin", "beginId": "bg_e2e", "seq": 1})
                target = await ws.receive_json()
                assert target["type"] == "draft_target"
                assert target["valid"] is True
                assert target["beginId"] == "bg_e2e"
                assert target["hwnd"] == 101

                await ws.send_json(
                    {
                        "type": "text_submit",
                        "requestId": "req_e2e_1",
                        "targetId": target["targetId"],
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
            async with session.ws_connect(
                f"wss://127.0.0.1:{server.ws_port}/ws", ssl=client_ssl
            ) as ws:
                await ws.send_json(
                    {"type": "auth", "protocolVersion": PROTOCOL_VERSION, "token": token}
                )
                err = await ws.receive_json()
                assert err["type"] == "auth_error"
                assert err["code"] == "INVALID_TOKEN"
    finally:
        await server.stop()


@pytest.mark.asyncio
async def test_udp_discovery_v3_response(tmp_path: Path) -> None:
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    ctrl = RemoteSessionController(backend, store)
    server = AirRemoteServer(
        controller=ctrl,
        pairing_store=store,
        ws_port=0,
        udp_port=0,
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
        assert payload["tls"] is True
        assert payload["hostId"] == store.host_id
        assert payload["wsPort"] == server.ws_port
    finally:
        await server.stop()


@pytest.mark.asyncio
async def test_wss_version_exchange_host_state_push_and_collab_commands(tmp_path: Path) -> None:
    from air_remote.settings import HostSettings

    state = {"settings": HostSettings(allow_hotkeys=True, allow_clipboard_pull=True)}
    backend = FakeInputBackend()
    backend.clipboard_pull_result = ("ok", "host error snippet", False)
    store = PairingStore(storage_path=tmp_path / "paired.json")
    pin = store.generate_pin(ttl_seconds=60.0).pin
    ctrl = RemoteSessionController(
        backend,
        store,
        settings_provider=lambda: state["settings"],
    )
    server = AirRemoteServer(
        controller=ctrl,
        pairing_store=store,
        ws_port=0,
        enable_udp=False,
    )
    await server.start()
    try:
        assert server.tls_identity is not None
        client_ssl = _strict_ssl_context(server.tls_identity.ca_cert_path)
        async with aiohttp.ClientSession() as session:
            async with session.ws_connect(
                f"wss://127.0.0.1:{server.ws_port}/ws", ssl=client_ssl
            ) as ws:
                await ws.send_json(
                    {
                        "type": "pair",
                        "protocolVersion": PROTOCOL_VERSION,
                        "clientVersion": "1.1.1",
                        "pin": pin,
                        "deviceName": "Pixel 9",
                    }
                )
                auth_ok = await ws.receive_json()
                assert auth_ok["type"] == "auth_ok"
                assert auth_ok["serverVersion"]
                assert set(auth_ok["capabilities"]) >= {"host_state_push", "hotkey", "clipboard_pull"}
                assert ctrl.connected_client_version == "1.1.1"

                # Hotkey over WSS
                await ws.send_json({"type": "hotkey", "action": "esc", "seq": 1})
                hk = await ws.receive_json()
                assert hk["type"] == "hotkey_result"
                assert hk["status"] == "ok"
                assert backend.hotkey_calls == ["esc"]

                # Clipboard pull over WSS
                await ws.send_json({"type": "clipboard_pull", "requestId": "clip_1", "seq": 2})
                cp = await ws.receive_json()
                assert cp["type"] == "clipboard_data"
                assert cp["requestId"] == "clip_1"
                assert cp["status"] == "ok"
                assert cp["text"] == "host error snippet"

                # Host state push immediately reflects pause + capability toggle
                state["settings"] = HostSettings(allow_hotkeys=False, allow_clipboard_pull=True)
                ctrl.set_paused(True)
                await server.broadcast_host_state()
                pushed = await ws.receive_json()
                assert pushed["type"] == "host_state"
                assert pushed["paused"] is True
                assert "hotkey" not in pushed["capabilities"]
                assert "clipboard_pull" in pushed["capabilities"]
    finally:
        await server.stop()
