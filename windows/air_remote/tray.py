"""System tray icon and menu for AirRemote Windows receiver."""

from __future__ import annotations

import asyncio
import ctypes
from typing import Callable

from PIL import Image, ImageDraw
import pystray

from .protocol import PairingStore, RemoteSessionController
from .server import AirRemoteServer


def _make_icon_image(state: str) -> Image.Image:
    size = 64
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    colors = {
        "connected": (34, 197, 94, 255),   # green
        "paused": (245, 158, 11, 255),     # amber
        "waiting": (59, 130, 246, 255),    # blue
    }
    fill = colors.get(state, colors["waiting"])
    draw.rounded_rectangle([6, 6, 58, 58], radius=14, fill=(24, 24, 27, 255), outline=fill, width=4)
    # Minimal pointer triangle inside
    draw.polygon([(22, 18), (22, 46), (31, 38), (42, 42)], fill=fill)
    return img


def _copy_to_clipboard(text: str) -> None:
    try:
        import tkinter as tk

        root = tk.Tk()
        root.withdraw()
        root.clipboard_clear()
        root.clipboard_append(text)
        root.update()
        root.destroy()
    except Exception:
        pass


def _show_info_box(title: str, body: str) -> None:
    try:
        ctypes.windll.user32.MessageBoxW(0, body, title, 0x40)
    except Exception:
        pass


class TrayManager:
    """Bridges pystray UI thread with the asyncio AirRemoteServer loop."""

    def __init__(
        self,
        loop: asyncio.AbstractEventLoop,
        server: AirRemoteServer,
        controller: RemoteSessionController,
        pairing_store: PairingStore,
        on_quit: Callable[[], None],
    ) -> None:
        self._loop = loop
        self._server = server
        self._controller = controller
        self._pairing = pairing_store
        self._on_quit = on_quit
        self._icon: pystray.Icon | None = None

    def _current_state(self) -> str:
        if self._controller.paused:
            return "paused"
        if self._controller.active_session_id:
            return "connected"
        return "waiting"

    def _status_line(self) -> str:
        if self._controller.paused:
            return "状态：已暂停控制"
        if self._controller.active_session_id:
            return f"已连接：{self._controller.connected_device_name or '手机'}"
        return "状态：等待手机连接"

    def _pin_line(self) -> str:
        pin = self._pairing.active_pin
        if pin:
            return f"当前配对码：{pin.pin}"
        if self._pairing.paired_device:
            return f"已配对：{self._pairing.paired_device.device_name}"
        return "无有效配对码（点击生成）"

    def _web_url(self) -> str:
        ip = self._server.lan_ips[0] if self._server.lan_ips else "127.0.0.1"
        return f"https://{ip}:{self._server.https_port}"

    def refresh(self) -> None:
        if not self._icon:
            return
        self._icon.icon = _make_icon_image(self._current_state())
        self._icon.title = f"AirRemote - {self._status_line()}"
        self._icon.update_menu()

    def _action_show_connection(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        pin = self._pairing.active_pin or self._pairing.generate_pin(120.0)
        self.refresh()
        url = self._web_url()
        _copy_to_clipboard(url)
        ips = "\n".join(f"  https://{ip}:{self._server.https_port}" for ip in self._server.lan_ips)
        msg = (
            f"手机浏览器访问地址（已自动复制主地址）：\n{ips}\n\n"
            f"一次性配对码（120 秒有效）：{pin.pin}\n"
            f"原生 APK WebSocket 端口：{self._server.ws_port}\n\n"
            "首次打开网页如提示证书不受信任，点“高级 → 继续前往”即可开启陀螺仪。"
        )
        _show_info_box("AirRemote 连接与配对信息", msg)

    def _action_new_pin(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        pin = self._pairing.generate_pin(120.0)
        self.refresh()
        print(f"\n[AirRemote] 新配对码已生成（120 秒有效）：{pin.pin}\n", flush=True)
        _show_info_box("AirRemote 新配对码", f"新的一次性配对码：{pin.pin}\n有效期：120 秒")

    def _action_toggle_pause(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        self._loop.call_soon_threadsafe(
            self._controller.set_paused, not self._controller.paused
        )

    def _action_unpair(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        async def _do_unpair() -> None:
            self._controller.unpair_and_disconnect()
            await self._server.disconnect_active_client()

        asyncio.run_coroutine_threadsafe(_do_unpair(), self._loop)
        print("[AirRemote] 已解除配对，旧手机凭据已失效。", flush=True)

    def _action_quit(self, icon: pystray.Icon, item: pystray.MenuItem) -> None:
        icon.stop()
        self._on_quit()

    def run_blocking(self) -> None:
        menu = pystray.Menu(
            pystray.MenuItem(lambda _: self._status_line(), None, enabled=False),
            pystray.MenuItem(lambda _: self._pin_line(), None, enabled=False),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("查看连接地址与配对码", self._action_show_connection, default=True),
            pystray.MenuItem("生成新配对码", self._action_new_pin),
            pystray.MenuItem(
                lambda _: "恢复遥控" if self._controller.paused else "暂停遥控",
                self._action_toggle_pause,
            ),
            pystray.MenuItem("解除已配对手机", self._action_unpair),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("退出 AirRemote", self._action_quit),
        )
        self._icon = pystray.Icon(
            "AirRemote",
            _make_icon_image(self._current_state()),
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
