"""AirRemote Windows desktop application entry point (EXE & CLI)."""

from __future__ import annotations

import argparse
import asyncio
import ctypes
import logging
import signal
import sys
import threading

from air_remote.protocol import PairingStore, PendingPairRequest, RemoteSessionController
from air_remote.server import (
    DEFAULT_UDP_PORT,
    DEFAULT_WS_PORT,
    AirRemoteServer,
)
from air_remote.win_input import Win32InputBackend

MUTEX_NAME = "Global\\AirRemoteWindowsReceiverSingleInstance"


def acquire_single_instance_mutex() -> int | None:
    """Prevent accidental double launch of AirRemote.exe."""
    if sys.platform != "win32":
        return 1
    k32 = ctypes.windll.kernel32
    handle = k32.CreateMutexW(None, False, MUTEX_NAME)
    if not handle:
        return None
    if k32.GetLastError() == 183:  # ERROR_ALREADY_EXISTS
        k32.CloseHandle(handle)
        return None
    return int(handle)


def main() -> None:
    parser = argparse.ArgumentParser(description="AirRemote Windows 11 Desktop Receiver")
    parser.add_argument("--ws-port", type=int, default=DEFAULT_WS_PORT)
    parser.add_argument("--udp-port", type=int, default=DEFAULT_UDP_PORT)
    parser.add_argument("--headless", action="store_true", help="Run without desktop GUI or tray")
    parser.add_argument("--minimized", action="store_true", help="Start minimized in system tray")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    )

    mutex_handle = None
    if not args.headless:
        mutex_handle = acquire_single_instance_mutex()
        if mutex_handle is None:
            if sys.platform == "win32":
                ctypes.windll.user32.MessageBoxW(
                    0,
                    "AirRemote 已在后台运行，请点击任务栏右下角托盘图标打开主界面。",
                    "AirRemote 已运行",
                    0x40,
                )
            return

    backend = Win32InputBackend()
    pairing = PairingStore()
    pairing.generate_pin(ttl_seconds=120.0)

    gui_ref: list[object] = []
    tray_ref: list[object] = []

    def on_state_change() -> None:
        if gui_ref:
            gui_ref[0].notify_state_changed()  # type: ignore[attr-defined]
        if tray_ref:
            tray_ref[0].refresh()  # type: ignore[attr-defined]

    def on_pair_request(req: PendingPairRequest | None) -> None:
        if gui_ref:
            gui_ref[0].notify_pair_request(req)  # type: ignore[attr-defined]

    controller = RemoteSessionController(
        backend=backend,
        pairing_store=pairing,
        watchdog_timeout_s=1.0,
        on_state_change=on_state_change,
    )
    server = AirRemoteServer(
        controller=controller,
        pairing_store=pairing,
        ws_port=args.ws_port,
        udp_port=args.udp_port,
        enable_udp=True,
        on_pair_request=on_pair_request,
    )

    loop = asyncio.new_event_loop()
    stop_event = asyncio.Event()
    ready_event = threading.Event()
    startup_error: list[BaseException] = []

    def request_shutdown() -> None:
        loop.call_soon_threadsafe(stop_event.set)
        if gui_ref:
            gui_ref[0].shutdown()  # type: ignore[attr-defined]
        if tray_ref:
            tray_ref[0].stop()  # type: ignore[attr-defined]

    async def server_main() -> None:
        try:
            await server.start()
        except BaseException as exc:
            startup_error.append(exc)
            ready_event.set()
            return
        ready_event.set()
        try:
            await stop_event.wait()
        finally:
            await server.stop()

    def run_asyncio_thread() -> None:
        asyncio.set_event_loop(loop)
        loop.run_until_complete(server_main())
        loop.close()

    server_thread = threading.Thread(target=run_asyncio_thread, daemon=True)
    server_thread.start()
    ready_event.wait(timeout=10.0)

    if startup_error:
        err = startup_error[0]
        if args.headless:
            raise err
        if sys.platform == "win32":
            ctypes.windll.user32.MessageBoxW(
                0,
                f"AirRemote 服务启动失败（端口 {args.ws_port} 可能被占用）：\n{err}",
                "AirRemote 启动失败",
                0x10,
            )
        return

    try:
        if args.headless:
            fp_short = (
                server.tls_identity.short_fingerprint
                if server.tls_identity is not None
                else "unavailable"
            )
            print(
                f"AirRemote headless WSS running on wss://{server.lan_ips[0]}:{server.ws_port}/ws "
                f"(UDP {server.udp_port}), TLS_FP={fp_short}, "
                f"PIN={pairing.active_pin.pin if pairing.active_pin else 'none'}",
                flush=True,
            )
            try:
                signal.signal(signal.SIGINT, lambda *_: request_shutdown())
            except Exception:
                pass
            server_thread.join()
        else:
            from air_remote.gui import AirRemoteWindow
            from air_remote.tray import TrayManager

            gui = AirRemoteWindow(
                loop=loop,
                server=server,
                controller=controller,
                pairing_store=pairing,
                on_quit=request_shutdown,
            )
            gui_ref.append(gui)

            tray = TrayManager(
                loop=loop,
                server=server,
                controller=controller,
                pairing_store=pairing,
                on_show_window=gui.show_window,
                on_quit=request_shutdown,
            )
            tray_ref.append(tray)
            tray_thread = threading.Thread(target=tray.run_blocking, daemon=True)
            tray_thread.start()

            if args.minimized:
                gui.hide_to_tray()

            gui.run_mainloop()
            request_shutdown()
            server_thread.join(timeout=3.0)
    finally:
        if mutex_handle and sys.platform == "win32":
            try:
                ctypes.windll.kernel32.CloseHandle(mutex_handle)
            except Exception:
                pass


if __name__ == "__main__":
    main()
