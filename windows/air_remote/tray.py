"""System tray icon and menu for AirRemote Windows desktop app."""

from __future__ import annotations

import asyncio
from typing import Callable

from PIL import Image, ImageDraw
import pystray

from .protocol import PairingStore, RemoteSessionController
from .server import AirRemoteServer


def make_icon_image(state: str = "waiting", size: int = 64) -> Image.Image:
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    colors = {
        "connected": (34, 197, 94, 255),
        "paused": (245, 158, 11, 255),
        "waiting": (59, 130, 246, 255),
    }
    fill = colors.get(state, colors["waiting"])
    pad = max(2, size // 10)
    radius = max(4, size // 5)
    width = max(2, size // 16)
    draw.rounded_rectangle(
        [pad, pad, size - pad, size - pad],
        radius=radius,
        fill=(18, 22, 31, 255),
        outline=fill,
        width=width,
    )
    # Pointer triangle scaled proportionally
    pts = [
        (int(size * 0.34), int(size * 0.27)),
        (int(size * 0.34), int(size * 0.72)),
        (int(size * 0.49), int(size * 0.59)),
        (int(size * 0.67), int(size * 0.65)),
    ]
    draw.polygon(pts, fill=fill)
    return img


class TrayManager:
    """Bridges pystray background icon with main desktop GUI and asyncio server."""

    def __init__(
        self,
        loop: asyncio.AbstractEventLoop,
        server: AirRemoteServer,
        controller: RemoteSessionController,
        pairing_store: PairingStore,
        on_show_window: Callable[[], None],
        on_quit: Callable[[], None],
        on_open_settings: Callable[[bool], None] | None = None,
    ) -> None:
        self._loop = loop
        self._server = server
        self._controller = controller
        self._pairing = pairing_store
        self._on_show_window = on_show_window
        self._on_quit = on_quit
        self._on_open_settings = on_open_settings
        self._icon: pystray.Icon | None = None

    def _current_state(self) -> str:
        if self._controller.paused:
            return "paused"
        if self._controller.active_session_id:
            return "connected"
        return "waiting"

    def _status_line(self) -> str:
        if self._controller.paused:
            return "状态：已暂停遥控"
        if self._controller.active_session_id:
            dev = self._controller.connected_device_name or "安卓手机"
            cver = self._controller.connected_client_version
            ver_part = f" (v{cver.lstrip('vV')})" if cver else ""
            return f"已连接：{dev}{ver_part}"
        return "状态：等待手机连接"

    def _pin_line(self) -> str:
        pin = self._pairing.active_pin
        if pin:
            return f"备用配对码：{pin.pin}"
        if self._pairing.paired_device:
            return f"已记住：{self._pairing.paired_device.device_name}"
        return "未配对（打开主界面查看）"

    def refresh(self) -> None:
        if not self._icon:
            return
        self._icon.icon = make_icon_image(self._current_state())
        self._icon.title = f"AirRemote - {self._status_line()}"
        self._icon.update_menu()

    def _action_open_window(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        self._on_show_window()

    def _action_new_pin(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        self._pairing.generate_pin(120.0)
        self.refresh()
        self._on_show_window()

    def _action_toggle_pause(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        async def _do_toggle() -> None:
            self._controller.set_paused(not self._controller.paused)
            await self._server.broadcast_host_state()

        asyncio.run_coroutine_threadsafe(_do_toggle(), self._loop)

    def _action_open_settings(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        if self._on_open_settings is not None:
            self._on_open_settings(False)
        else:
            self._on_show_window()

    def _action_check_updates(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        if self._on_open_settings is not None:
            self._on_open_settings(True)
        else:
            self._on_show_window()

    def _action_unpair(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        async def _do_unpair() -> None:
            self._controller.unpair_and_disconnect()
            await self._server.disconnect_active_client()

        asyncio.run_coroutine_threadsafe(_do_unpair(), self._loop)

    def _action_quit(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        icon.stop()
        self._on_quit()

    def run_blocking(self) -> None:
        menu = pystray.Menu(
            pystray.MenuItem(lambda _: self._status_line(), None, enabled=False),
            pystray.MenuItem(lambda _: self._pin_line(), None, enabled=False),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("打开 AirRemote 主界面", self._action_open_window, default=True),
            pystray.MenuItem("软件设置", self._action_open_settings),
            pystray.MenuItem("检查版本更新", self._action_check_updates),
            pystray.MenuItem("生成新 4 位配对码", self._action_new_pin),
            pystray.MenuItem(
                lambda _: "恢复遥控" if self._controller.paused else "暂停遥控",
                self._action_toggle_pause,
            ),
            pystray.MenuItem("解除已配对手机", self._action_unpair),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("彻底退出", self._action_quit),
        )
        self._icon = pystray.Icon(
            "AirRemote",
            make_icon_image(self._current_state()),
            f"AirRemote - {self._status_line()}",
            menu,
        )
        self._icon.run()

    def stop(self) -> None:
        if self._icon:
            try:
                self._icon.stop()
            except Exception:
                pass
