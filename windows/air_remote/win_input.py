"""Win32 mouse, wheel, foreground-window inspection, and atomic clipboard text injection."""

from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
import os
import sys
import time
from dataclasses import dataclass
from typing import Protocol


# Win32 constants
INPUT_MOUSE = 0
INPUT_KEYBOARD = 1

MOUSEEVENTF_MOVE = 0x0001
MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004
MOUSEEVENTF_RIGHTDOWN = 0x0008
MOUSEEVENTF_RIGHTUP = 0x0010
MOUSEEVENTF_MIDDLEDOWN = 0x0020
MOUSEEVENTF_MIDDLEUP = 0x0040
MOUSEEVENTF_WHEEL = 0x0800

KEYEVENTF_KEYUP = 0x0002

VK_RETURN = 0x0D
VK_CONTROL = 0x11
VK_V = 0x56

CF_UNICODETEXT = 13
GMEM_MOVEABLE = 0x0002

PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
GWL_STYLE = -16
ES_PASSWORD = 0x0020
EM_GETPASSWORDCHAR = 0x00D2
SMTO_ABORTIFHUNG = 0x0002

ULONG_PTR = ctypes.c_uint64 if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_uint32


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", wt.LONG),
        ("dy", wt.LONG),
        ("mouseData", wt.DWORD),
        ("dwFlags", wt.DWORD),
        ("time", wt.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", wt.WORD),
        ("wScan", wt.WORD),
        ("dwFlags", wt.DWORD),
        ("time", wt.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [
        ("uMsg", wt.DWORD),
        ("wParamL", wt.WORD),
        ("wParamH", wt.WORD),
    ]


class _INPUT_UNION(ctypes.Union):
    _fields_ = [
        ("mi", MOUSEINPUT),
        ("ki", KEYBDINPUT),
        ("hi", HARDWAREINPUT),
    ]


class INPUT(ctypes.Structure):
    _anonymous_ = ("union",)
    _fields_ = [
        ("type", wt.DWORD),
        ("union", _INPUT_UNION),
    ]


class GUITHREADINFO(ctypes.Structure):
    _fields_ = [
        ("cbSize", wt.DWORD),
        ("flags", wt.DWORD),
        ("hwndActive", wt.HWND),
        ("hwndFocus", wt.HWND),
        ("hwndCapture", wt.HWND),
        ("hwndMenuOwner", wt.HWND),
        ("hwndMoveSize", wt.HWND),
        ("hwndCaret", wt.HWND),
        ("rcCaret", wt.RECT),
    ]


@dataclass(frozen=True)
class WindowTarget:
    hwnd: int
    title: str
    process_name: str
    is_password: bool = False

    def display_label(self) -> str:
        if self.title and self.process_name:
            return f"{self.title} ({self.process_name})"
        return self.title or self.process_name or f"Window #{self.hwnd}"


@dataclass(frozen=True)
class SubmitOutcome:
    status: str  # "sent" | "window_changed" | "window_changed_after_paste" | "password_field" | "clipboard_error"
    message: str


class InputBackend(Protocol):
    def move_mouse_relative(self, dx: int, dy: int) -> None: ...
    def mouse_button(self, button: str, down: bool) -> None: ...
    def mouse_wheel(self, delta: int) -> None: ...
    def get_foreground_target(self) -> WindowTarget: ...
    def paste_and_submit(
        self,
        text: str,
        expected_hwnd: int | None,
        submit_mode: str = "enter",
    ) -> SubmitOutcome: ...


class Win32InputBackend:
    """Real Windows SendInput + Clipboard backend."""

    def __init__(self) -> None:
        if sys.platform != "win32":
            raise RuntimeError("Win32InputBackend only runs on Windows")

        self._user32 = ctypes.WinDLL("user32", use_last_error=True)
        self._kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        self._configure_signatures()

    def _configure_signatures(self) -> None:
        u32 = self._user32
        k32 = self._kernel32

        u32.SendInput.argtypes = [wt.UINT, ctypes.POINTER(INPUT), ctypes.c_int]
        u32.SendInput.restype = wt.UINT

        u32.MapVirtualKeyW.argtypes = [wt.UINT, wt.UINT]
        u32.MapVirtualKeyW.restype = wt.UINT

        u32.GetForegroundWindow.argtypes = []
        u32.GetForegroundWindow.restype = wt.HWND

        u32.GetWindowTextLengthW.argtypes = [wt.HWND]
        u32.GetWindowTextLengthW.restype = ctypes.c_int

        u32.GetWindowTextW.argtypes = [wt.HWND, wt.LPWSTR, ctypes.c_int]
        u32.GetWindowTextW.restype = ctypes.c_int

        u32.GetWindowThreadProcessId.argtypes = [wt.HWND, ctypes.POINTER(wt.DWORD)]
        u32.GetWindowThreadProcessId.restype = wt.DWORD

        u32.GetGUIThreadInfo.argtypes = [wt.DWORD, ctypes.POINTER(GUITHREADINFO)]
        u32.GetGUIThreadInfo.restype = wt.BOOL

        u32.GetWindowLongW.argtypes = [wt.HWND, ctypes.c_int]
        u32.GetWindowLongW.restype = wt.LONG

        u32.SendMessageTimeoutW.argtypes = [
            wt.HWND,
            wt.UINT,
            wt.WPARAM,
            wt.LPARAM,
            wt.UINT,
            wt.UINT,
            ctypes.POINTER(ULONG_PTR),
        ]
        u32.SendMessageTimeoutW.restype = ctypes.c_ssize_t

        u32.OpenClipboard.argtypes = [wt.HWND]
        u32.OpenClipboard.restype = wt.BOOL
        u32.CloseClipboard.argtypes = []
        u32.CloseClipboard.restype = wt.BOOL
        u32.EmptyClipboard.argtypes = []
        u32.EmptyClipboard.restype = wt.BOOL
        u32.IsClipboardFormatAvailable.argtypes = [wt.UINT]
        u32.IsClipboardFormatAvailable.restype = wt.BOOL
        u32.GetClipboardData.argtypes = [wt.UINT]
        u32.GetClipboardData.restype = wt.HANDLE
        u32.SetClipboardData.argtypes = [wt.UINT, wt.HANDLE]
        u32.SetClipboardData.restype = wt.HANDLE

        k32.GlobalAlloc.argtypes = [wt.UINT, ctypes.c_size_t]
        k32.GlobalAlloc.restype = wt.HGLOBAL
        k32.GlobalFree.argtypes = [wt.HGLOBAL]
        k32.GlobalFree.restype = wt.HGLOBAL
        k32.GlobalLock.argtypes = [wt.HGLOBAL]
        k32.GlobalLock.restype = ctypes.c_void_p
        k32.GlobalUnlock.argtypes = [wt.HGLOBAL]
        k32.GlobalUnlock.restype = wt.BOOL

        k32.OpenProcess.argtypes = [wt.DWORD, wt.BOOL, wt.DWORD]
        k32.OpenProcess.restype = wt.HANDLE
        k32.CloseHandle.argtypes = [wt.HANDLE]
        k32.CloseHandle.restype = wt.BOOL
        k32.QueryFullProcessImageNameW.argtypes = [
            wt.HANDLE,
            wt.DWORD,
            wt.LPWSTR,
            ctypes.POINTER(wt.DWORD),
        ]
        k32.QueryFullProcessImageNameW.restype = wt.BOOL

    def _send_inputs(self, items: list[INPUT]) -> int:
        if not items:
            return 0
        arr = (INPUT * len(items))(*items)
        return int(self._user32.SendInput(len(items), arr, ctypes.sizeof(INPUT)))

    def _make_key_input(self, vk: int, up: bool = False) -> INPUT:
        scan = int(self._user32.MapVirtualKeyW(vk, 0))
        flags = KEYEVENTF_KEYUP if up else 0
        return INPUT(
            type=INPUT_KEYBOARD,
            ki=KEYBDINPUT(wVk=vk, wScan=scan, dwFlags=flags, time=0, dwExtraInfo=0),
        )

    def move_mouse_relative(self, dx: int, dy: int) -> None:
        if dx == 0 and dy == 0:
            return
        item = INPUT(
            type=INPUT_MOUSE,
            mi=MOUSEINPUT(
                dx=int(dx),
                dy=int(dy),
                mouseData=0,
                dwFlags=MOUSEEVENTF_MOVE,
                time=0,
                dwExtraInfo=0,
            ),
        )
        self._send_inputs([item])

    def mouse_button(self, button: str, down: bool) -> None:
        flag_map = {
            ("left", True): MOUSEEVENTF_LEFTDOWN,
            ("left", False): MOUSEEVENTF_LEFTUP,
            ("right", True): MOUSEEVENTF_RIGHTDOWN,
            ("right", False): MOUSEEVENTF_RIGHTUP,
            ("middle", True): MOUSEEVENTF_MIDDLEDOWN,
            ("middle", False): MOUSEEVENTF_MIDDLEUP,
        }
        flag = flag_map.get((button, down))
        if flag is None:
            return
        item = INPUT(
            type=INPUT_MOUSE,
            mi=MOUSEINPUT(dx=0, dy=0, mouseData=0, dwFlags=flag, time=0, dwExtraInfo=0),
        )
        self._send_inputs([item])

    def mouse_wheel(self, delta: int) -> None:
        if delta == 0:
            return
        item = INPUT(
            type=INPUT_MOUSE,
            mi=MOUSEINPUT(
                dx=0,
                dy=0,
                mouseData=ctypes.c_ulong(int(delta) & 0xFFFFFFFF).value,
                dwFlags=MOUSEEVENTF_WHEEL,
                time=0,
                dwExtraInfo=0,
            ),
        )
        self._send_inputs([item])

    def _get_process_name(self, pid: int) -> str:
        if not pid:
            return ""
        handle = self._kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
        if not handle:
            return ""
        try:
            buf_size = wt.DWORD(512)
            buf = ctypes.create_unicode_buffer(buf_size.value)
            ok = self._kernel32.QueryFullProcessImageNameW(handle, 0, buf, ctypes.byref(buf_size))
            if ok and buf.value:
                return os.path.basename(buf.value)
            return ""
        finally:
            self._kernel32.CloseHandle(handle)

    def _is_focus_password_control(self, thread_id: int) -> bool:
        if not thread_id:
            return False
        info = GUITHREADINFO()
        info.cbSize = ctypes.sizeof(GUITHREADINFO)
        if not self._user32.GetGUIThreadInfo(thread_id, ctypes.byref(info)):
            return False
        focus_hwnd = info.hwndFocus
        if not focus_hwnd:
            return False
        style = int(self._user32.GetWindowLongW(focus_hwnd, GWL_STYLE))
        if style & ES_PASSWORD:
            return True
        result = ULONG_PTR(0)
        ok = self._user32.SendMessageTimeoutW(
            focus_hwnd,
            EM_GETPASSWORDCHAR,
            0,
            0,
            SMTO_ABORTIFHUNG,
            80,
            ctypes.byref(result),
        )
        return bool(ok and result.value != 0)

    def get_foreground_target(self) -> WindowTarget:
        hwnd = int(self._user32.GetForegroundWindow() or 0)
        if not hwnd:
            return WindowTarget(hwnd=0, title="", process_name="", is_password=False)

        length = int(self._user32.GetWindowTextLengthW(hwnd))
        title = ""
        if length > 0:
            buf = ctypes.create_unicode_buffer(length + 1)
            self._user32.GetWindowTextW(hwnd, buf, length + 1)
            title = buf.value

        pid = wt.DWORD(0)
        thread_id = int(self._user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid)))
        process_name = self._get_process_name(int(pid.value))
        is_password = self._is_focus_password_control(thread_id)
        return WindowTarget(
            hwnd=hwnd,
            title=title,
            process_name=process_name,
            is_password=is_password,
        )

    def _open_clipboard_with_retry(self, retries: int = 8, delay_s: float = 0.015) -> bool:
        for _ in range(retries):
            if self._user32.OpenClipboard(None):
                return True
            time.sleep(delay_s)
        return False

    def _get_clipboard_text_unlocked(self) -> str | None:
        if not self._user32.IsClipboardFormatAvailable(CF_UNICODETEXT):
            return None
        handle = self._user32.GetClipboardData(CF_UNICODETEXT)
        if not handle:
            return None
        ptr = self._kernel32.GlobalLock(handle)
        if not ptr:
            return None
        try:
            return ctypes.wstring_at(ptr)
        finally:
            self._kernel32.GlobalUnlock(handle)

    def _set_clipboard_text_unlocked(self, text: str) -> bool:
        data = text.encode("utf-16-le") + b"\x00\x00"
        hmem = self._kernel32.GlobalAlloc(GMEM_MOVEABLE, len(data))
        if not hmem:
            return False
        ptr = self._kernel32.GlobalLock(hmem)
        if not ptr:
            self._kernel32.GlobalFree(hmem)
            return False
        try:
            ctypes.memmove(ptr, data, len(data))
        finally:
            self._kernel32.GlobalUnlock(hmem)

        if not self._user32.EmptyClipboard():
            self._kernel32.GlobalFree(hmem)
            return False
        if not self._user32.SetClipboardData(CF_UNICODETEXT, hmem):
            self._kernel32.GlobalFree(hmem)
            return False
        return True

    def _set_clipboard_text(self, text: str) -> tuple[bool, str | None]:
        if not self._open_clipboard_with_retry():
            return False, None
        try:
            original = self._get_clipboard_text_unlocked()
            ok = self._set_clipboard_text_unlocked(text)
            return ok, original
        finally:
            self._user32.CloseClipboard()

    def _restore_clipboard_text(self, original: str | None) -> None:
        if original is None:
            return
        if not self._open_clipboard_with_retry():
            return
        try:
            self._set_clipboard_text_unlocked(original)
        finally:
            self._user32.CloseClipboard()

    def paste_and_submit(
        self,
        text: str,
        expected_hwnd: int | None,
        submit_mode: str = "enter",
    ) -> SubmitOutcome:
        current = self.get_foreground_target()
        if current.is_password:
            return SubmitOutcome("password_field", "当前焦点为密码输入框，已拒绝写入。")
        if expected_hwnd is not None and current.hwnd != expected_hwnd:
            return SubmitOutcome(
                "window_changed",
                f"电脑前台窗口已切换为 {current.display_label()}，已中止发送并保留手机草稿。",
            )

        ok, original_clip = self._set_clipboard_text(text)
        if not ok:
            return SubmitOutcome("clipboard_error", "无法访问系统剪贴板，请重试。")

        try:
            # Ctrl + V
            self._send_inputs(
                [
                    self._make_key_input(VK_CONTROL, up=False),
                    self._make_key_input(VK_V, up=False),
                    self._make_key_input(VK_V, up=True),
                    self._make_key_input(VK_CONTROL, up=True),
                ]
            )
            time.sleep(0.07)

            if submit_mode in ("enter", "ctrl_enter"):
                after = self.get_foreground_target()
                if after.is_password:
                    return SubmitOutcome(
                        "window_changed_after_paste",
                        "粘贴后焦点变化为密码框，已中止提交回车，请查看电脑。",
                    )
                if expected_hwnd is not None and after.hwnd != expected_hwnd:
                    return SubmitOutcome(
                        "window_changed_after_paste",
                        "文字可能已填入但前台窗口已切换，未触发回车，请查看电脑。",
                    )

                if submit_mode == "enter":
                    self._send_inputs(
                        [
                            self._make_key_input(VK_RETURN, up=False),
                            self._make_key_input(VK_RETURN, up=True),
                        ]
                    )
                else:
                    self._send_inputs(
                        [
                            self._make_key_input(VK_CONTROL, up=False),
                            self._make_key_input(VK_RETURN, up=False),
                            self._make_key_input(VK_RETURN, up=True),
                            self._make_key_input(VK_CONTROL, up=True),
                        ]
                    )

            time.sleep(0.12)
            return SubmitOutcome("sent", "已执行输入，请查看电脑。")
        finally:
            self._restore_clipboard_text(original_clip)
