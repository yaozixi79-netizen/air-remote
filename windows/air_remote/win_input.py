"""Win32 mouse, wheel, foreground-window inspection, and safe atomic clipboard text injection."""

from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
import os
import sys
import threading
import time
from dataclasses import dataclass
from typing import Callable, Protocol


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

VK_BACK = 0x08
VK_TAB = 0x09
VK_RETURN = 0x0D
VK_SHIFT = 0x10
VK_CONTROL = 0x11
VK_ESCAPE = 0x1B
VK_C = 0x43
VK_V = 0x56
VK_Z = 0x5A
VK_VOLUME_DOWN = 0xAE
VK_VOLUME_UP = 0xAF
VK_MEDIA_PLAY_PAUSE = 0xB3

HOTKEY_SEQUENCES: dict[str, tuple[int, ...]] = {
    "tab": (VK_TAB,),
    "shift_tab": (VK_SHIFT, VK_TAB),
    "esc": (VK_ESCAPE,),
    "enter": (VK_RETURN,),
    "backspace": (VK_BACK,),
    "undo": (VK_CONTROL, VK_Z),
    "copy": (VK_CONTROL, VK_C),
    "paste": (VK_CONTROL, VK_V),
    "play_pause": (VK_MEDIA_PLAY_PAUSE,),
    "vol_down": (VK_VOLUME_DOWN,),
    "vol_up": (VK_VOLUME_UP,),
}
ALLOWED_HOTKEYS = frozenset(HOTKEY_SEQUENCES.keys())

# Standard clipboard formats
CF_TEXT = 1
CF_BITMAP = 2
CF_METAFILEPICT = 3
CF_OEMTEXT = 7
CF_DIB = 8
CF_PALETTE = 9
CF_UNICODETEXT = 13
CF_ENHMETAFILE = 14
CF_HDROP = 15
CF_LOCALE = 16
CF_DIBV5 = 17

PLAIN_TEXT_CLIPBOARD_FORMATS = frozenset({CF_TEXT, CF_OEMTEXT, CF_UNICODETEXT, CF_LOCALE})
IMAGE_CLIPBOARD_FORMATS = frozenset(
    {CF_BITMAP, CF_METAFILEPICT, CF_DIB, CF_PALETTE, CF_ENHMETAFILE, CF_DIBV5}
)
FILE_CLIPBOARD_FORMATS = frozenset({CF_HDROP})

GMEM_MOVEABLE = 0x0002
HWND_MESSAGE = wt.HWND(-3)

# Windows 10 (1809+) / Windows 11 clipboard history & cloud sync exclusion formats
CLIPBOARD_EXCLUDE_MONITOR_FORMAT = "ExcludeClipboardContentFromMonitorProcessing"
CLIPBOARD_HISTORY_FORMAT = "CanIncludeInClipboardHistory"
CLIPBOARD_CLOUD_FORMAT = "CanUploadToCloudClipboard"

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
    status: str
    # Status values:
    # "sent" | "no_target" | "target_mismatch" | "window_changed" | "window_changed_after_paste"
    # | "password_field" | "clipboard_protected" | "clipboard_error"
    # | "input_failed" | "input_partial" | "submit_failed" | "submit_partial" | "paused"
    message: str


@dataclass(frozen=True)
class ClipboardBackup:
    kind: str  # "empty" | "text"
    text: str | None = None


@dataclass(frozen=True)
class ClipboardBorrow:
    backup: ClipboardBackup
    borrowed_text: str
    borrowed_seq: int
    owner_hwnd: int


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
    def send_hotkey(self, action: str) -> SubmitOutcome: ...
    def read_clipboard_plain_text(self, max_length: int = 20_000) -> tuple[str, str, bool]: ...


def classify_clipboard_formats(
    formats: list[int],
    format_names: dict[int, str],
) -> tuple[str, str]:
    """Classify clipboard formats as 'empty', 'text', or 'protected' with human description."""
    if not formats:
        return "empty", ""

    fmt_set = set(formats)
    if fmt_set.issubset(PLAIN_TEXT_CLIPBOARD_FORMATS) and bool(
        fmt_set & {CF_TEXT, CF_OEMTEXT, CF_UNICODETEXT}
    ):
        return "text", ""

    names_upper = {name.upper() for name in format_names.values() if name}
    if (fmt_set & IMAGE_CLIPBOARD_FORMATS) or any(
        token in name
        for name in names_upper
        for token in ("PNG", "GIF", "JFIF", "BITMAP", "IMAGE/")
    ):
        return "protected", "图片内容"

    if (fmt_set & FILE_CLIPBOARD_FORMATS) or any(
        name in names_upper
        for name in (
            "FILENAME",
            "FILENAMEW",
            "SHELL IDLIST ARRAY",
            "FILEGROUPDESCRIPTOR",
            "FILEGROUPDESCRIPTORW",
            "FILECONTENTS",
            "PREFERRED DROPEFFECT",
        )
    ):
        return "protected", "文件或路径对象"

    if any(
        token in name
        for name in names_upper
        for token in ("HTML", "RICH TEXT", "RTF", "UNIFORMRESOURCELOCATOR")
    ):
        return "protected", "富文本/HTML 内容"

    return "protected", "图片、文件或富文本等非纯文本内容"


class Win32ClipboardOps(Protocol):
    """Low-level OS primitives for clipboard & SendInput, injectable for pure-mock unit tests."""

    def ensure_clipboard_owner_hwnd(self) -> int: ...
    def open_clipboard(self, owner_hwnd: int) -> bool: ...
    def close_clipboard(self) -> bool: ...
    def empty_clipboard(self) -> bool: ...
    def enum_clipboard_formats(self) -> list[int]: ...
    def get_clipboard_format_name(self, fmt: int) -> str: ...
    def get_clipboard_sequence_number(self) -> int: ...
    def get_clipboard_text_unlocked(self) -> str | None: ...
    def set_clipboard_text_unlocked(self, text: str) -> bool: ...
    def send_inputs(self, items: list[INPUT]) -> int: ...
    def map_virtual_key(self, vk: int) -> int: ...
    def get_foreground_target(self) -> WindowTarget: ...


class _RealWin32Ops:
    """Real Win32 user32/kernel32 implementation."""

    def __init__(self) -> None:
        if sys.platform != "win32":
            raise RuntimeError("Win32InputBackend only runs on Windows")

        self._user32 = ctypes.WinDLL("user32", use_last_error=True)
        self._kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        self._thread_local = threading.local()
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

        u32.CreateWindowExW.argtypes = [
            wt.DWORD,
            wt.LPCWSTR,
            wt.LPCWSTR,
            wt.DWORD,
            ctypes.c_int,
            ctypes.c_int,
            ctypes.c_int,
            ctypes.c_int,
            wt.HWND,
            wt.HMENU,
            wt.HINSTANCE,
            wt.LPVOID,
        ]
        u32.CreateWindowExW.restype = wt.HWND

        u32.IsWindow.argtypes = [wt.HWND]
        u32.IsWindow.restype = wt.BOOL

        u32.OpenClipboard.argtypes = [wt.HWND]
        u32.OpenClipboard.restype = wt.BOOL
        u32.CloseClipboard.argtypes = []
        u32.CloseClipboard.restype = wt.BOOL
        u32.EmptyClipboard.argtypes = []
        u32.EmptyClipboard.restype = wt.BOOL
        u32.EnumClipboardFormats.argtypes = [wt.UINT]
        u32.EnumClipboardFormats.restype = wt.UINT
        u32.GetClipboardFormatNameW.argtypes = [wt.UINT, wt.LPWSTR, ctypes.c_int]
        u32.GetClipboardFormatNameW.restype = ctypes.c_int
        u32.RegisterClipboardFormatW.argtypes = [wt.LPCWSTR]
        u32.RegisterClipboardFormatW.restype = wt.UINT
        u32.GetClipboardSequenceNumber.argtypes = []
        u32.GetClipboardSequenceNumber.restype = wt.DWORD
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

    def ensure_clipboard_owner_hwnd(self) -> int:
        existing = int(getattr(self._thread_local, "clip_hwnd", 0) or 0)
        if existing and self._user32.IsWindow(existing):
            return existing
        hwnd = int(
            self._user32.CreateWindowExW(
                0,
                "STATIC",
                "AirRemoteClipboardOwner",
                0,
                0,
                0,
                0,
                0,
                HWND_MESSAGE,
                None,
                None,
                None,
            )
            or 0
        )
        if hwnd and self._user32.IsWindow(hwnd):
            self._thread_local.clip_hwnd = hwnd
            return hwnd
        return 0

    def open_clipboard(self, owner_hwnd: int) -> bool:
        if not owner_hwnd:
            return False
        return bool(self._user32.OpenClipboard(owner_hwnd))

    def close_clipboard(self) -> bool:
        return bool(self._user32.CloseClipboard())

    def empty_clipboard(self) -> bool:
        return bool(self._user32.EmptyClipboard())

    def enum_clipboard_formats(self) -> list[int]:
        formats: list[int] = []
        fmt = 0
        while True:
            fmt = int(self._user32.EnumClipboardFormats(fmt))
            if fmt == 0:
                break
            formats.append(fmt)
            if len(formats) >= 256:
                break
        return formats

    def get_clipboard_format_name(self, fmt: int) -> str:
        if fmt < 0xC000:
            return ""
        buf = ctypes.create_unicode_buffer(256)
        n = int(self._user32.GetClipboardFormatNameW(fmt, buf, 256))
        return buf.value if n > 0 else ""

    def get_clipboard_sequence_number(self) -> int:
        return int(self._user32.GetClipboardSequenceNumber())

    def get_clipboard_text_unlocked(self) -> str | None:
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

    def set_clipboard_text_unlocked(self, text: str) -> bool:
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

    def _set_clipboard_raw_format_unlocked(self, fmt: int, raw: bytes) -> bool:
        if not fmt or not raw:
            return False
        hmem = self._kernel32.GlobalAlloc(GMEM_MOVEABLE, len(raw))
        if not hmem:
            return False
        ptr = self._kernel32.GlobalLock(hmem)
        if not ptr:
            self._kernel32.GlobalFree(hmem)
            return False
        try:
            ctypes.memmove(ptr, raw, len(raw))
        finally:
            self._kernel32.GlobalUnlock(hmem)
        if not self._user32.SetClipboardData(fmt, hmem):
            self._kernel32.GlobalFree(hmem)
            return False
        return True

    def mark_clipboard_transient_unlocked(self) -> None:
        """Prevent Win10 (1809+)/Win11 Win+V history and cloud sync from recording borrowed text."""
        zero_dword = b"\x00\x00\x00\x00"
        for fmt_name in (
            CLIPBOARD_HISTORY_FORMAT,
            CLIPBOARD_CLOUD_FORMAT,
            CLIPBOARD_EXCLUDE_MONITOR_FORMAT,
        ):
            try:
                fmt = int(self._user32.RegisterClipboardFormatW(fmt_name))
                if fmt:
                    self._set_clipboard_raw_format_unlocked(fmt, zero_dword)
            except Exception:
                continue

    def send_inputs(self, items: list[INPUT]) -> int:
        if not items:
            return 0
        arr = (INPUT * len(items))(*items)
        return int(self._user32.SendInput(len(items), arr, ctypes.sizeof(INPUT)))

    def map_virtual_key(self, vk: int) -> int:
        return int(self._user32.MapVirtualKeyW(vk, 0))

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


class Win32InputBackend:
    """Windows SendInput + protected atomic Clipboard backend."""

    def __init__(
        self,
        ops: Win32ClipboardOps | None = None,
        sleeper: Callable[[float], None] = time.sleep,
    ) -> None:
        self._ops: Win32ClipboardOps = ops if ops is not None else _RealWin32Ops()
        self._sleep = sleeper

    def _send_inputs(self, items: list[INPUT]) -> int:
        if not items:
            return 0
        return int(self._ops.send_inputs(items))

    def _make_key_input(self, vk: int, up: bool = False) -> INPUT:
        scan = int(self._ops.map_virtual_key(vk))
        flags = KEYEVENTF_KEYUP if up else 0
        return INPUT(
            type=INPUT_KEYBOARD,
            ki=KEYBDINPUT(wVk=vk, wScan=scan, dwFlags=flags, time=0, dwExtraInfo=0),
        )

    def _release_unpaired_keys(self, sent_items: list[INPUT], sent_count: int) -> None:
        """Release any keys whose KEYDOWN was inserted before a partial SendInput failure."""
        if sent_count <= 0:
            return
        pressed_stack: list[int] = []
        for item in sent_items[:sent_count]:
            if item.type != INPUT_KEYBOARD:
                continue
            vk = int(item.ki.wVk)
            is_up = bool(item.ki.dwFlags & KEYEVENTF_KEYUP)
            if not is_up:
                pressed_stack.append(vk)
            elif vk in pressed_stack:
                # Remove last matching press
                for idx in range(len(pressed_stack) - 1, -1, -1):
                    if pressed_stack[idx] == vk:
                        pressed_stack.pop(idx)
                        break
        if pressed_stack:
            release_inputs = [
                self._make_key_input(vk, up=True) for vk in reversed(pressed_stack)
            ]
            self._send_inputs(release_inputs)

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

    def get_foreground_target(self) -> WindowTarget:
        return self._ops.get_foreground_target()

    def _open_clipboard_with_retry(
        self,
        owner_hwnd: int,
        retries: int = 8,
        delay_s: float = 0.015,
    ) -> bool:
        if not owner_hwnd:
            return False
        for _ in range(retries):
            if self._ops.open_clipboard(owner_hwnd):
                return True
            self._sleep(delay_s)
        return False

    def _restore_backup_unlocked(self, backup: ClipboardBackup) -> bool:
        if backup.kind == "empty":
            return self._ops.empty_clipboard()
        if backup.kind == "text" and backup.text is not None:
            return self._ops.set_clipboard_text_unlocked(backup.text)
        return False

    def _borrow_clipboard(self, text: str) -> tuple[ClipboardBorrow | None, SubmitOutcome | None]:
        owner_hwnd = self._ops.ensure_clipboard_owner_hwnd()
        if owner_hwnd <= 0:
            return None, SubmitOutcome(
                "clipboard_error",
                "无法获取有效的剪贴板拥有者句柄，已中止发送并保留草稿。",
            )

        if not self._open_clipboard_with_retry(owner_hwnd):
            return None, SubmitOutcome("clipboard_error", "无法访问系统剪贴板，请重试。")

        try:
            formats = self._ops.enum_clipboard_formats()
            format_names = {
                fmt: self._ops.get_clipboard_format_name(fmt)
                for fmt in formats
                if fmt >= 0xC000
            }
            kind, desc = classify_clipboard_formats(formats, format_names)
            if kind == "protected":
                return None, SubmitOutcome(
                    "clipboard_protected",
                    f"系统剪贴板当前包含{desc}，无法无损备份与还原，已拒绝修改以避免覆盖原内容。请清空剪贴板或复制纯文本后再发送。",
                )

            if kind == "empty":
                backup = ClipboardBackup(kind="empty", text=None)
            else:
                original = self._ops.get_clipboard_text_unlocked()
                if original is None:
                    return None, SubmitOutcome(
                        "clipboard_error",
                        "无法读取原有纯文本剪贴板，已中止发送以保护剪贴板内容。",
                    )
                backup = ClipboardBackup(kind="text", text=original)

            if not self._ops.set_clipboard_text_unlocked(text):
                try:
                    self._restore_backup_unlocked(backup)
                except Exception:
                    pass
                return None, SubmitOutcome(
                    "clipboard_error",
                    "写入系统剪贴板失败，已中止发送并保留草稿。",
                )

            verified = self._ops.get_clipboard_text_unlocked()
            if verified != text:
                try:
                    self._restore_backup_unlocked(backup)
                except Exception:
                    pass
                return None, SubmitOutcome(
                    "clipboard_error",
                    "剪贴板写入校验失败，已中止发送并保留草稿。",
                )

            mark_transient = getattr(self._ops, "mark_clipboard_transient_unlocked", None)
            if callable(mark_transient):
                try:
                    mark_transient()
                except Exception:
                    pass

            borrowed_seq = self._ops.get_clipboard_sequence_number()
            return (
                ClipboardBorrow(
                    backup=backup,
                    borrowed_text=text,
                    borrowed_seq=borrowed_seq,
                    owner_hwnd=owner_hwnd,
                ),
                None,
            )
        finally:
            self._ops.close_clipboard()

    def _restore_clipboard(self, borrow: ClipboardBorrow) -> None:
        # Fast-path check: if user/another app updated the clipboard mid-operation, do NOT overwrite it
        if self._ops.get_clipboard_sequence_number() != borrow.borrowed_seq:
            return
        owner_hwnd = self._ops.ensure_clipboard_owner_hwnd() or borrow.owner_hwnd
        if not self._open_clipboard_with_retry(owner_hwnd):
            return
        try:
            # Re-verify inside the clipboard lock to avoid TOCTOU races
            if self._ops.get_clipboard_sequence_number() != borrow.borrowed_seq:
                return
            current_text = self._ops.get_clipboard_text_unlocked()
            if current_text != borrow.borrowed_text:
                return
            self._restore_backup_unlocked(borrow.backup)
        except Exception:
            pass
        finally:
            self._ops.close_clipboard()

    def paste_and_submit(
        self,
        text: str,
        expected_hwnd: int | None,
        submit_mode: str = "enter",
    ) -> SubmitOutcome:
        if expected_hwnd is None or expected_hwnd <= 0:
            return SubmitOutcome("no_target", "未锁定有效目标窗口，已禁止粘贴并保留手机草稿。")

        current = self.get_foreground_target()
        if current.hwnd <= 0:
            return SubmitOutcome("no_target", "当前无有效前台目标窗口，已禁止粘贴并保留手机草稿。")
        if current.is_password:
            return SubmitOutcome("password_field", "当前焦点为密码输入框，已拒绝写入。")
        if current.hwnd != expected_hwnd:
            return SubmitOutcome(
                "window_changed",
                f"电脑前台窗口已切换为 {current.display_label()}，已中止发送并保留手机草稿。",
            )

        borrow, err = self._borrow_clipboard(text)
        if err is not None or borrow is None:
            return err or SubmitOutcome("clipboard_error", "无法访问系统剪贴板，请重试。")

        try:
            # Re-verify foreground and clipboard sequence right before injecting Ctrl+V
            before_paste = self.get_foreground_target()
            if before_paste.is_password:
                return SubmitOutcome("password_field", "当前焦点为密码输入框，已拒绝写入。")
            if before_paste.hwnd != expected_hwnd:
                return SubmitOutcome(
                    "window_changed",
                    f"电脑前台窗口已切换为 {before_paste.display_label()}，已中止粘贴并保留手机草稿。",
                )
            if self._ops.get_clipboard_sequence_number() != borrow.borrowed_seq:
                return SubmitOutcome(
                    "clipboard_error",
                    "剪贴板在粘贴前已发生变化，已中止粘贴并保留新剪贴板内容与手机草稿。",
                )

            paste_inputs = [
                self._make_key_input(VK_CONTROL, up=False),
                self._make_key_input(VK_V, up=False),
                self._make_key_input(VK_V, up=True),
                self._make_key_input(VK_CONTROL, up=True),
            ]
            paste_sent = self._send_inputs(paste_inputs)
            if paste_sent == 0:
                return SubmitOutcome(
                    "input_failed",
                    "粘贴快捷键注入失败（目标可能是管理员权限窗口，请以管理员身份运行 AirRemote），已中止提交并保留草稿。",
                )
            if paste_sent < len(paste_inputs):
                self._release_unpaired_keys(paste_inputs, paste_sent)
                return SubmitOutcome(
                    "input_partial",
                    "粘贴快捷键仅部分注入，已释放修饰键并中止后续提交，请检查电脑窗口内容，草稿已保留。",
                )

            self._sleep(0.07)

            if submit_mode in ("enter", "ctrl_enter"):
                after = self.get_foreground_target()
                if after.is_password:
                    return SubmitOutcome(
                        "window_changed_after_paste",
                        "粘贴后焦点变化为密码框，已中止提交回车，请查看电脑。",
                    )
                if after.hwnd != expected_hwnd:
                    return SubmitOutcome(
                        "window_changed_after_paste",
                        "文字可能已填入但前台窗口已切换，未触发回车，请查看电脑。",
                    )
                if self._ops.get_clipboard_sequence_number() != borrow.borrowed_seq:
                    return SubmitOutcome(
                        "clipboard_error",
                        "粘贴期间剪贴板已发生变化，无法确认已粘贴内容，已中止提交回车并保留新剪贴板内容，请查看电脑。",
                    )

                if submit_mode == "enter":
                    submit_inputs = [
                        self._make_key_input(VK_RETURN, up=False),
                        self._make_key_input(VK_RETURN, up=True),
                    ]
                else:
                    submit_inputs = [
                        self._make_key_input(VK_CONTROL, up=False),
                        self._make_key_input(VK_RETURN, up=False),
                        self._make_key_input(VK_RETURN, up=True),
                        self._make_key_input(VK_CONTROL, up=True),
                    ]

                submit_sent = self._send_inputs(submit_inputs)
                if submit_sent == 0:
                    return SubmitOutcome(
                        "submit_failed",
                        "文本已尝试粘贴，但提交快捷键未注入生效，请查看电脑，草稿已保留。",
                    )
                if submit_sent < len(submit_inputs):
                    self._release_unpaired_keys(submit_inputs, submit_sent)
                    return SubmitOutcome(
                        "submit_partial",
                        "提交快捷键仅部分注入，已释放修饰键，请查看电脑，草稿已保留。",
                    )

            self._sleep(0.12)
            return SubmitOutcome("sent", "已执行输入，请查看电脑。")
        finally:
            self._restore_clipboard(borrow)

    def send_hotkey(self, action: str) -> SubmitOutcome:
        seq = HOTKEY_SEQUENCES.get(action)
        if not seq:
            return SubmitOutcome("unsupported", f"不支持的快捷按键：{action}")

        items = [self._make_key_input(vk, up=False) for vk in seq]
        items.extend(self._make_key_input(vk, up=True) for vk in reversed(seq))
        sent = self._send_inputs(items)
        if sent == 0:
            return SubmitOutcome(
                "input_failed",
                "快捷按键注入失败（目标可能是管理员权限窗口，请以管理员身份运行 AirRemote）。",
            )
        if sent < len(items):
            self._release_unpaired_keys(items, sent)
            return SubmitOutcome(
                "input_partial",
                "快捷按键仅部分注入，已自动释放修饰键。",
            )
        return SubmitOutcome("ok", "已执行快捷按键。")

    def read_clipboard_plain_text(self, max_length: int = 20_000) -> tuple[str, str, bool]:
        owner_hwnd = self._ops.ensure_clipboard_owner_hwnd()
        if owner_hwnd <= 0:
            return ("clipboard_error", "无法获取有效的剪贴板拥有者句柄。", False)
        if not self._open_clipboard_with_retry(owner_hwnd):
            return ("clipboard_error", "无法访问电脑剪贴板，请稍后重试。", False)
        try:
            formats = self._ops.enum_clipboard_formats()
            format_names = {
                fmt: self._ops.get_clipboard_format_name(fmt)
                for fmt in formats
                if fmt >= 0xC000
            }
            kind, desc = classify_clipboard_formats(formats, format_names)
            if kind == "empty":
                return ("empty", "电脑剪贴板当前为空。", False)
            if kind == "protected":
                return ("protected", f"电脑剪贴板当前包含{desc}，仅支持拉取纯文本。", False)
            text = self._ops.get_clipboard_text_unlocked()
            if text is None:
                return ("clipboard_error", "无法读取电脑剪贴板纯文本。", False)
            if not text:
                return ("empty", "电脑剪贴板当前为空。", False)
            truncated = len(text) > max_length
            clipped = text[:max_length] if truncated else text
            return ("ok", clipped, truncated)
        finally:
            self._ops.close_clipboard()
