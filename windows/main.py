"""AirRemote Windows receiver entry point."""

from __future__ import annotations

import argparse
import asyncio
import logging
import signal
import sys
import threading
from pathlib import Path

from air_remote.protocol import PairingStore, RemoteSessionController
from air_remote.server import (
    DEFAULT_HTTPS_PORT,
    DEFAULT_UDP_PORT,
    DEFAULT_WS_PORT,
    AirRemoteServer,
)
from air_remote.win_input import Win32InputBackend


def resolve_web_dir() -> Path:
    # Support both source layout and PyInstaller frozen bundle
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return Path(sys._MEIPASS) / "web_prototype"  # type: ignore[attr-defined]
    return Path(__file__).resolve().parent.parent / "web_prototype"


def print_banner(server: AirRemoteServer, pin: str) -> None:
    print("=" * 62)
    print("  AirRemote Windows 接收端已启动")
    print("=" * 62)
    print("  1. 确保华为 P50 Pro 与电脑连接在同一局域网（同一 Wi-Fi）")
    print("  2. 手机浏览器打开以下地址（阶段 1 极速手感验证页）：")
    for ip in server.lan_ips:
        print(f"       https://{ip}:{server.https_port}")
    print(f"  3. 一次性配对码（120 秒有效）：{pin}")
    print(f"     原生 APK WebSocket 端口：{server.ws_port} | UDP 发现端口：{server.udp_port}")
    print("-" * 62)
    print("  提示：")
    print("  - 手机首次访问本地 HTTPS 证书页面时，点“高级 -> 继续前往”即可开启陀螺仪。")
    print("  - 若手机打不开，请检查 Windows 防火墙是否放行专用网络端口 27183/27184。")
    print("  - 若目标 IDE 以管理员身份运行，请以同样权限启动本程序。")
    print("=" * 62, flush=True)


def main() -> None:
    parser = argparse.ArgumentParser(description="AirRemote Windows 11 receiver")
    parser.add_argument("--ws-port", type=int, default=DEFAULT_WS_PORT)
    parser.add_argument("--https-port", type=int, default=DEFAULT_HTTPS_PORT)
    parser.add_argument("--udp-port", type=int, default=DEFAULT_UDP_PORT)
    parser.add_argument("--no-tray", action="store_true", help="Run without system tray icon")
    parser.add_argument("--no-https", action="store_true", help="Disable HTTPS web prototype")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    )

    backend = Win32InputBackend()
    pairing = PairingStore()
    initial_pin = pairing.generate_pin(ttl_seconds=120.0)

    tray_ref: list[object] = []

    def on_state_change() -> None:
        if tray_ref:
            tray_ref[0].refresh()  # type: ignore[attr-defined]

    controller = RemoteSessionController(
        backend=backend,
        pairing_store=pairing,
        watchdog_timeout_s=1.0,
        on_state_change=on_state_change,
    )
    server = AirRemoteServer(
        controller=controller,
        pairing_store=pairing,
        web_dir=resolve_web_dir(),
        ws_port=args.ws_port,
        https_port=args.https_port,
        udp_port=args.udp_port,
        enable_https=not args.no_https,
    )

    loop = asyncio.new_event_loop()
    stop_event = asyncio.Event()

    def request_shutdown() -> None:
        loop.call_soon_threadsafe(stop_event.set)

    async def runner() -> None:
        await server.start()
        print_banner(server, initial_pin.pin)
        if not args.no_tray:
            from air_remote.tray import TrayManager

            tray = TrayManager(
                loop=loop,
                server=server,
                controller=controller,
                pairing_store=pairing,
                on_quit=request_shutdown,
            )
            tray_ref.append(tray)
            t = threading.Thread(target=tray.run_blocking, daemon=True)
            t.start()
        try:
            await stop_event.wait()
        finally:
            if tray_ref:
                tray_ref[0].stop()  # type: ignore[attr-defined]
            await server.stop()

    asyncio.set_event_loop(loop)
    try:
        signal.signal(signal.SIGINT, lambda *_: request_shutdown())
    except Exception:
        pass

    try:
        loop.run_until_complete(runner())
    except KeyboardInterrupt:
        request_shutdown()
    finally:
        loop.close()


if __name__ == "__main__":
    main()
