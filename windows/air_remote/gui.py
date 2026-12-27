"""High-DPI aware, dark-themed Windows 10/11 desktop GUI for AirRemote.exe."""

from __future__ import annotations

import asyncio
import ctypes
import ctypes.wintypes as wt
import socket
import subprocess
import sys
import tkinter as tk
from tkinter import messagebox
import webbrowser
from typing import Any, Callable

from PIL import ImageTk

from . import GITHUB_RELEASES_URL, GITHUB_REPO, __version__
from .protocol import PairingStore, PendingPairRequest, RemoteSessionController
from .server import AirRemoteServer
from .settings import (
    SettingsStore,
    get_autostart_enabled,
    set_autostart_enabled,
)
from .tray import make_icon_image
from .updater import (
    ReleaseInfo,
    UpdateCheckError,
    fetch_latest_release,
    is_newer_version,
)

BG = "#0b0e14"
SURFACE = "#141923"
SURFACE_ALT = "#1f2636"
SURFACE_HOVER = "#2a3347"
BORDER = "#252e40"
TEXT = "#f1f5f9"
MUTED = "#94a3b8"
BLUE = "#3b82f6"
BLUE_HOVER = "#2563eb"
GREEN = "#22c55e"
GREEN_HOVER = "#16a34a"
AMBER = "#f59e0b"
RED = "#ef4444"
RED_HOVER = "#dc2626"

FONT_FAMILY = "Microsoft YaHei UI"

DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE = -3
DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = -4
PROCESS_PER_MONITOR_DPI_AWARE = 2
E_ACCESSDENIED = -2147024891  # 0x80070005 signed 32-bit HRESULT

GA_ROOT = 2
SPI_GETWORKAREA = 0x0030
SWP_NOSIZE = 0x0001
SWP_NOMOVE = 0x0002
SWP_NOZORDER = 0x0004
SWP_NOACTIVATE = 0x0010
SWP_FRAMECHANGED = 0x0020
DWMWA_USE_IMMERSIVE_DARK_MODE = 20
DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1 = 19
CREATE_NO_WINDOW = 0x08000000


def enable_high_dpi(user32: Any | None = None, shcore: Any | None = None) -> str:
    """Enable the best available DPI awareness mode across Windows 10 (1507+) and Windows 11."""
    if user32 is None and shcore is None and sys.platform != "win32":
        return "none"

    u32 = user32
    if u32 is None:
        try:
            u32 = ctypes.WinDLL("user32", use_last_error=True)
        except Exception:
            u32 = None

    if u32 is not None:
        fn_ctx = getattr(u32, "SetProcessDpiAwarenessContext", None)
        if fn_ctx is not None:
            try:
                if isinstance(u32, ctypes.CDLL):
                    fn_ctx.argtypes = [ctypes.c_void_p]
                    fn_ctx.restype = wt.BOOL
                if fn_ctx(ctypes.c_void_p(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2)):
                    return "per_monitor_v2"
            except Exception:
                pass
            try:
                if fn_ctx(ctypes.c_void_p(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE)):
                    return "per_monitor"
            except Exception:
                pass

    sh = shcore
    if sh is None:
        try:
            sh = ctypes.WinDLL("shcore", use_last_error=True)
        except Exception:
            sh = None

    if sh is not None:
        fn_shcore = getattr(sh, "SetProcessDpiAwareness", None)
        if fn_shcore is not None:
            try:
                if isinstance(sh, ctypes.CDLL):
                    fn_shcore.argtypes = [ctypes.c_int]
                    fn_shcore.restype = ctypes.c_long
                hr = int(fn_shcore(PROCESS_PER_MONITOR_DPI_AWARE))
                if hr in (0, E_ACCESSDENIED):
                    return "shcore_per_monitor"
            except Exception:
                pass

    if u32 is not None:
        fn_legacy = getattr(u32, "SetProcessDPIAware", None)
        if fn_legacy is not None:
            try:
                if isinstance(u32, ctypes.CDLL):
                    fn_legacy.argtypes = []
                    fn_legacy.restype = wt.BOOL
                if fn_legacy():
                    return "system_dpi"
            except Exception:
                pass

    return "none"


def apply_windows_dark_titlebar(
    root: Any,
    user32: Any | None = None,
    dwmapi: Any | None = None,
) -> bool:
    """Enable native Windows 10 (1903+) / Windows 11 dark titlebar via DWM and force frame repaint."""
    if user32 is None and dwmapi is None and sys.platform != "win32":
        return False
    try:
        root.update_idletasks()
        u32 = user32 if user32 is not None else ctypes.WinDLL("user32", use_last_error=True)
        dwm = dwmapi if dwmapi is not None else ctypes.WinDLL("dwmapi", use_last_error=True)

        if isinstance(u32, ctypes.CDLL):
            u32.GetAncestor.argtypes = [wt.HWND, wt.UINT]
            u32.GetAncestor.restype = wt.HWND
            u32.GetParent.argtypes = [wt.HWND]
            u32.GetParent.restype = wt.HWND
            u32.SetWindowPos.argtypes = [
                wt.HWND,
                wt.HWND,
                ctypes.c_int,
                ctypes.c_int,
                ctypes.c_int,
                ctypes.c_int,
                wt.UINT,
            ]
            u32.SetWindowPos.restype = wt.BOOL

        if isinstance(dwm, ctypes.CDLL):
            dwm.DwmSetWindowAttribute.argtypes = [wt.HWND, wt.DWORD, ctypes.c_void_p, wt.DWORD]
            dwm.DwmSetWindowAttribute.restype = ctypes.c_long

        raw_hwnd = int(root.winfo_id())
        hwnd = 0
        if hasattr(u32, "GetAncestor"):
            hwnd = int(u32.GetAncestor(wt.HWND(raw_hwnd), GA_ROOT) or 0)
        if not hwnd and hasattr(u32, "GetParent"):
            hwnd = int(u32.GetParent(wt.HWND(raw_hwnd)) or 0)
        if not hwnd:
            hwnd = raw_hwnd

        value = ctypes.c_int(1)
        res = int(
            dwm.DwmSetWindowAttribute(
                wt.HWND(hwnd),
                DWMWA_USE_IMMERSIVE_DARK_MODE,
                ctypes.byref(value),
                ctypes.sizeof(value),
            )
        )
        if res != 0:
            res = int(
                dwm.DwmSetWindowAttribute(
                    wt.HWND(hwnd),
                    DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1,
                    ctypes.byref(value),
                    ctypes.sizeof(value),
                )
            )
        if res != 0:
            return False

        # Windows 10 (1903-22H2) does not repaint the titlebar immediately unless frame change is forced.
        if hasattr(u32, "SetWindowPos"):
            u32.SetWindowPos(
                wt.HWND(hwnd),
                None,
                0,
                0,
                0,
                0,
                SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED,
            )
        return True
    except Exception:
        return False


def get_desktop_work_area(
    fallback_w: int,
    fallback_h: int,
    user32: Any | None = None,
) -> tuple[int, int, int, int]:
    """Return primary desktop work area (left, top, right, bottom) excluding the taskbar."""
    if user32 is None and sys.platform != "win32":
        return (0, 0, fallback_w, fallback_h)
    try:
        u32 = user32 if user32 is not None else ctypes.WinDLL("user32", use_last_error=True)
        if isinstance(u32, ctypes.CDLL):
            u32.SystemParametersInfoW.argtypes = [wt.UINT, wt.UINT, ctypes.c_void_p, wt.UINT]
            u32.SystemParametersInfoW.restype = wt.BOOL
        rect = wt.RECT()
        ok = u32.SystemParametersInfoW(SPI_GETWORKAREA, 0, ctypes.byref(rect), 0)
        if ok and rect.right > rect.left and rect.bottom > rect.top:
            return (int(rect.left), int(rect.top), int(rect.right), int(rect.bottom))
    except Exception:
        pass
    return (0, 0, fallback_w, fallback_h)


def compute_fitted_geometry(
    req_w: int,
    req_h: int,
    min_base_w: int,
    min_base_h: int,
    margin: int,
    work_area: tuple[int, int, int, int],
    center: bool,
    cur_x: int,
    cur_y: int,
) -> tuple[int, int, int, int]:
    """Compute window (w, h, x, y) clamped safely inside the desktop work area."""
    wa_l, wa_t, wa_r, wa_b = work_area
    wa_w = max(320, wa_r - wa_l)
    wa_h = max(320, wa_b - wa_t)

    max_w = max(320, wa_w - margin * 2)
    max_h = max(320, wa_h - margin * 2)

    w = min(max(min_base_w, req_w + margin), max_w)
    h = min(max(min_base_h, req_h + margin), max_h)

    min_x = wa_l
    max_x = max(wa_l, wa_r - w)
    min_y = wa_t
    max_y = max(wa_t, wa_b - h)

    if center:
        x = wa_l + (wa_w - w) // 2
        y = wa_t + (wa_h - h) // 2 - margin
    else:
        x = cur_x
        y = cur_y

    x = max(min_x, min(x, max_x))
    y = max(min_y, min(y, max_y))
    return (w, h, x, y)


def detect_active_network_categories() -> list[str]:
    """Best-effort query of active Windows network categories (e.g., Public, Private, DomainAuthenticated)."""
    if sys.platform != "win32":
        return []
    try:
        completed = subprocess.run(
            [
                "powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                "Get-NetConnectionProfile -ErrorAction SilentlyContinue | Select-Object -ExpandProperty NetworkCategory",
            ],
            capture_output=True,
            text=True,
            timeout=2.5,
            creationflags=CREATE_NO_WINDOW,
        )
        if completed.returncode != 0:
            return []
        return [line.strip() for line in completed.stdout.splitlines() if line.strip()]
    except Exception:
        return []


def build_firewall_command(ws_port: int, udp_port: int, include_public: bool = False) -> str:
    """Build an elevated PowerShell firewall command with automatic netsh fallback for older/LTSC Win10."""
    ps_profiles = "Private,Domain,Public" if include_public else "Private,Domain"
    netsh_profiles = "private,domain,public" if include_public else "private,domain"
    return (
        "$ErrorActionPreference='Stop'; "
        "try { "
        "Remove-NetFirewallRule -DisplayName 'AirRemote*' -ErrorAction SilentlyContinue; "
        f"New-NetFirewallRule -DisplayName 'AirRemote TCP' -Direction Inbound -Protocol TCP "
        f"-LocalPort {int(ws_port)} -Action Allow -Profile {ps_profiles}; "
        f"New-NetFirewallRule -DisplayName 'AirRemote UDP' -Direction Inbound -Protocol UDP "
        f"-LocalPort {int(udp_port)} -Action Allow -Profile {ps_profiles} "
        "} catch { "
        "netsh advfirewall firewall delete rule name='AirRemote TCP' | Out-Null; "
        "netsh advfirewall firewall delete rule name='AirRemote UDP' | Out-Null; "
        f"netsh advfirewall firewall add rule name='AirRemote TCP' dir=in action=allow protocol=TCP "
        f"localport={int(ws_port)} profile={netsh_profiles} | Out-Null; "
        f"netsh advfirewall firewall add rule name='AirRemote UDP' dir=in action=allow protocol=UDP "
        f"localport={int(udp_port)} profile={netsh_profiles} | Out-Null "
        "}"
    )


def configure_windows_firewall(
    ws_port: int,
    udp_port: int,
    include_public: bool = False,
    shell32: Any | None = None,
) -> bool:
    """Trigger UAC-elevated firewall rule creation; returns True only if elevation launched."""
    if shell32 is None and sys.platform != "win32":
        return False
    ps_cmd = build_firewall_command(ws_port, udp_port, include_public=include_public)
    try:
        s32 = shell32 if shell32 is not None else ctypes.WinDLL("shell32", use_last_error=True)
        if isinstance(s32, ctypes.CDLL):
            s32.ShellExecuteW.argtypes = [
                wt.HWND,
                wt.LPCWSTR,
                wt.LPCWSTR,
                wt.LPCWSTR,
                wt.LPCWSTR,
                ctypes.c_int,
            ]
            s32.ShellExecuteW.restype = ctypes.c_void_p
        ret = s32.ShellExecuteW(
            None,
            "runas",
            "powershell.exe",
            f'-NoProfile -ExecutionPolicy Bypass -Command "{ps_cmd}"',
            None,
            0,
        )
        return int(ret or 0) > 32
    except Exception:
        return False


class AirRemoteWindow:
    """High-DPI responsive desktop window with live pairing approval card and tray minimize."""

    def __init__(
        self,
        loop: asyncio.AbstractEventLoop,
        server: AirRemoteServer,
        controller: RemoteSessionController,
        pairing_store: PairingStore,
        on_quit: Callable[[], None],
        start_minimized: bool = False,
        settings_store: SettingsStore | None = None,
    ) -> None:
        self._loop = loop
        self._server = server
        self._controller = controller
        self._pairing = pairing_store
        self._settings = settings_store or SettingsStore()
        self._on_quit = on_quit
        self._pending_req: PendingPairRequest | None = None
        self._closing = False
        self._centered_once = False
        self._latest_release: ReleaseInfo | None = None
        self._update_check_busy = False
        self._dismissed_update_tag: str = ""
        self._settings_win: tk.Toplevel | None = None
        self._settings_widgets: dict[str, Any] = {}

        enable_high_dpi()
        self.root = tk.Tk()
        # Withdraw during initial construction so Win10 dark titlebar applies before first paint
        self.root.withdraw()
        self.root.title(f"AirRemote v{__version__}")
        self.root.configure(bg=BG)
        self.root.protocol("WM_DELETE_WINDOW", self.hide_to_tray)

        # Compute real Windows DPI scale factor so every dimension scales cleanly at 100%~250%
        self._scale = max(1.0, float(self.root.winfo_fpixels("1i")) / 96.0)

        # Custom crisp window icon (replaces default Tcl/Tk feather)
        try:
            icon_px = self.dp(64)
            self._tk_icon = ImageTk.PhotoImage(make_icon_image("waiting", size=icon_px))
            self.root.iconphoto(True, self._tk_icon)
        except Exception:
            self._tk_icon = None

        self._build_ui()
        self._refresh_ui()
        self._fit_window(center=True)
        apply_windows_dark_titlebar(self.root)
        if not start_minimized:
            self.root.deiconify()
            apply_windows_dark_titlebar(self.root)
        self._tick_ui()
        if self._settings.settings.auto_check_updates:
            self.root.after(3000, lambda: self.trigger_update_check(silent=True))

    def dp(self, px: int) -> int:
        return max(1, int(round(px * self._scale)))

    def _fit_window(self, center: bool = False) -> None:
        self.root.update_idletasks()
        req_w = self.root.winfo_reqwidth()
        req_h = self.root.winfo_reqheight()

        sw = self.root.winfo_screenwidth()
        sh = self.root.winfo_screenheight()
        work_area = get_desktop_work_area(sw, sh)

        w, h, x, y = compute_fitted_geometry(
            req_w=req_w,
            req_h=req_h,
            min_base_w=self.dp(500),
            min_base_h=self.dp(460),
            margin=self.dp(8),
            work_area=work_area,
            center=(center or not self._centered_once),
            cur_x=self.root.winfo_x(),
            cur_y=self.root.winfo_y(),
        )

        self.root.minsize(w, h)
        self.root.geometry(f"{w}x{h}+{x}+{y}")
        if center or not self._centered_once:
            self._centered_once = True

    def _make_card(
        self,
        parent: tk.Widget,
        bg: str = SURFACE,
        border: str = BORDER,
        thickness: int = 1,
    ) -> tk.Frame:
        return tk.Frame(
            parent,
            bg=bg,
            highlightbackground=border,
            highlightthickness=thickness,
            padx=self.dp(18),
            pady=self.dp(14),
        )

    def _make_button(
        self,
        parent: tk.Widget,
        text: str,
        command: Callable[[], None],
        bg: str = SURFACE_ALT,
        hover_bg: str = SURFACE_HOVER,
        fg: str = TEXT,
        font_size: int = 10,
        bold: bool = False,
        padx: int = 14,
        pady: int = 8,
    ) -> tk.Button:
        weight = "bold" if bold else "normal"
        btn = tk.Button(
            parent,
            text=text,
            command=command,
            bg=bg,
            fg=fg,
            activebackground=hover_bg,
            activeforeground=fg,
            relief="flat",
            bd=0,
            cursor="hand2",
            font=(FONT_FAMILY, font_size, weight),
            padx=self.dp(padx),
            pady=self.dp(pady),
        )
        btn._base_bg = bg  # type: ignore[attr-defined]
        btn._hover_bg = hover_bg  # type: ignore[attr-defined]
        btn.bind("<Enter>", lambda _e, b=btn: b.configure(bg=b._hover_bg))
        btn.bind("<Leave>", lambda _e, b=btn: b.configure(bg=b._base_bg))
        return btn

    def _build_ui(self) -> None:
        pad_x = self.dp(20)
        pad_y = self.dp(16)
        gap = self.dp(12)
        wrap_w = self.dp(440)

        self._container = tk.Frame(self.root, bg=BG, padx=pad_x, pady=pad_y)
        self._container.pack(fill="both", expand=True)

        # Header Row
        header = tk.Frame(self._container, bg=BG)
        header.pack(fill="x", pady=(0, gap))

        title_wrap = tk.Frame(header, bg=BG)
        title_wrap.pack(side="left")

        tk.Label(
            title_wrap,
            text="AirRemote",
            bg=BG,
            fg=TEXT,
            font=(FONT_FAMILY, 16, "bold"),
        ).pack(side="left")

        tk.Label(
            title_wrap,
            text=f"v{__version__}",
            bg=SURFACE_ALT,
            fg=MUTED,
            font=("Consolas", 9),
            padx=self.dp(7),
            pady=self.dp(2),
        ).pack(side="left", padx=(self.dp(8), 0))

        self._badge_lbl = tk.Label(
            header,
            text="● 等待手机连接",
            bg="#172554",
            fg="#93c5fd",
            font=(FONT_FAMILY, 9, "bold"),
            padx=self.dp(12),
            pady=self.dp(5),
        )
        self._badge_lbl.pack(side="right")

        # Dynamic Update Available Banner (only shown when a newer release is detected)
        self._update_banner = self._make_card(
            self._container,
            bg="#172554",
            border=BLUE,
            thickness=1,
        )
        upd_row = tk.Frame(self._update_banner, bg="#172554")
        upd_row.pack(fill="x")
        self._update_banner_lbl = tk.Label(
            upd_row,
            text="",
            bg="#172554",
            fg="#dbeafe",
            font=(FONT_FAMILY, 9, "bold"),
            justify="left",
            wraplength=self.dp(290),
        )
        self._update_banner_lbl.pack(side="left")

        self._make_button(
            upd_row,
            "忽略",
            self._dismiss_update_banner,
            bg="#1e3a8a",
            hover_bg="#1d4ed8",
            fg="#bfdbfe",
            font_size=8,
            padx=8,
            pady=4,
        ).pack(side="right", padx=(self.dp(6), 0))

        self._make_button(
            upd_row,
            "查看更新",
            lambda: self.open_settings_dialog(auto_check=False),
            bg=BLUE,
            hover_bg=BLUE_HOVER,
            fg="#ffffff",
            bold=True,
            font_size=8,
            padx=10,
            pady=4,
        ).pack(side="right")

        # Card 1: Host & Network Info
        self._info_card = self._make_card(self._container)
        info_card = self._info_card
        info_card.pack(fill="x", pady=(0, gap))

        tk.Label(
            info_card,
            text="本机局域网信息（手机连同一 Wi-Fi 打开 App 将自动发现）",
            bg=SURFACE,
            fg=MUTED,
            font=(FONT_FAMILY, 9),
            wraplength=wrap_w,
            justify="left",
        ).pack(anchor="w")

        host_line = tk.Frame(info_card, bg=SURFACE)
        host_line.pack(fill="x", pady=(self.dp(10), self.dp(4)))

        tk.Label(
            host_line,
            text=socket.gethostname(),
            bg=SURFACE,
            fg=TEXT,
            font=(FONT_FAMILY, 12, "bold"),
        ).pack(side="left")

        self._ip_lbl = tk.Label(
            host_line,
            text="检测中...",
            bg=SURFACE,
            fg="#60a5fa",
            font=("Consolas", 12, "bold"),
        )
        self._ip_lbl.pack(side="right")

        net_btns = tk.Frame(info_card, bg=SURFACE)
        net_btns.pack(fill="x", pady=(self.dp(6), self.dp(8)))

        self._make_button(
            net_btns,
            "复制 IP 地址",
            self._copy_ip,
            font_size=9,
            padx=12,
            pady=5,
        ).pack(side="left")

        self._make_button(
            net_btns,
            "刷新网络",
            self._refresh_network,
            font_size=9,
            padx=12,
            pady=5,
        ).pack(side="left", padx=(self.dp(8), 0))

        self._make_button(
            net_btns,
            "复制指纹",
            self._copy_fingerprint,
            font_size=9,
            padx=12,
            pady=5,
        ).pack(side="left", padx=(self.dp(8), 0))

        self._paired_lbl = tk.Label(
            info_card,
            text="当前未配对任何手机",
            bg=SURFACE,
            fg=MUTED,
            font=(FONT_FAMILY, 9),
            wraplength=wrap_w,
            justify="left",
        )
        self._paired_lbl.pack(anchor="w")

        self._draft_lock_lbl = tk.Label(
            info_card,
            text="",
            bg="#12241a",
            fg="#86efac",
            font=(FONT_FAMILY, 8, "bold"),
            padx=self.dp(8),
            pady=self.dp(4),
            wraplength=wrap_w,
            justify="left",
        )

        # Persistent TLS Identity Fingerprint Box (for out-of-band verification on first pairing)
        fp_box = tk.Frame(info_card, bg=BG, padx=self.dp(10), pady=self.dp(8))
        fp_box.pack(fill="x", pady=(self.dp(8), 0))

        tk.Label(
            fp_box,
            text="本机加密证书指纹 (WSS / 首次配对请在手机核对一致)",
            bg=BG,
            fg=MUTED,
            font=(FONT_FAMILY, 8),
        ).pack(anchor="w")

        self._fp_short_lbl = tk.Label(
            fp_box,
            text="加载中...",
            bg=BG,
            fg="#fde047",
            font=("Consolas", 11, "bold"),
        )
        self._fp_short_lbl.pack(anchor="w", pady=(self.dp(2), 0))

        self._fp_full_lbl = tk.Label(
            fp_box,
            text="",
            bg=BG,
            fg=MUTED,
            font=("Consolas", 8),
            justify="left",
        )
        self._fp_full_lbl.pack(anchor="w", pady=(self.dp(2), 0))

        # Card 2 (Dynamic): Interactive Pair Approval Card
        self._approval_card = self._make_card(
            self._container,
            bg="#12241a",
            border=GREEN,
            thickness=2,
        )
        tk.Label(
            self._approval_card,
            text="收到新手机连接请求",
            bg="#12241a",
            fg="#86efac",
            font=(FONT_FAMILY, 11, "bold"),
        ).pack(anchor="w")

        self._approval_desc = tk.Label(
            self._approval_card,
            text="",
            bg="#12241a",
            fg=TEXT,
            font=(FONT_FAMILY, 9),
            wraplength=wrap_w,
            justify="left",
        )
        self._approval_desc.pack(anchor="w", pady=(self.dp(4), self.dp(8)))

        self._approval_code = tk.Label(
            self._approval_card,
            text="核对码：----",
            bg="#0b1811",
            fg="#fde047",
            font=("Consolas", 17, "bold"),
            padx=self.dp(14),
            pady=self.dp(8),
        )
        self._approval_code.pack(fill="x", pady=(0, self.dp(10)))

        approve_btns = tk.Frame(self._approval_card, bg="#12241a")
        approve_btns.pack(fill="x")
        approve_btns.columnconfigure(0, weight=1, uniform="appr")
        approve_btns.columnconfigure(1, weight=1, uniform="appr")

        self._make_button(
            approve_btns,
            "允许并记住",
            self._approve_pending,
            bg=GREEN,
            hover_bg=GREEN_HOVER,
            fg="#052e16",
            bold=True,
            font_size=10,
        ).grid(row=0, column=0, sticky="ew", padx=(0, self.dp(6)))

        self._make_button(
            approve_btns,
            "拒绝",
            self._reject_pending,
            bg=RED,
            hover_bg=RED_HOVER,
            fg="#ffffff",
            bold=True,
            font_size=10,
        ).grid(row=0, column=1, sticky="ew", padx=(self.dp(6), 0))

        # Card 3: Backup 4-digit PIN
        self._pin_card = self._make_card(self._container)
        self._pin_card.pack(fill="x", pady=(0, gap))

        pin_head = tk.Frame(self._pin_card, bg=SURFACE)
        pin_head.pack(fill="x")

        tk.Label(
            pin_head,
            text="备用 4 位配对码（远离电脑时直接输入）",
            bg=SURFACE,
            fg=MUTED,
            font=(FONT_FAMILY, 9),
        ).pack(side="left")

        self._pin_ttl_lbl = tk.Label(
            pin_head,
            text="",
            bg=SURFACE,
            fg=MUTED,
            font=(FONT_FAMILY, 9),
        )
        self._pin_ttl_lbl.pack(side="right")

        pin_body = tk.Frame(self._pin_card, bg=SURFACE)
        pin_body.pack(fill="x", pady=(self.dp(10), 0))

        self._pin_lbl = tk.Label(
            pin_body,
            text="- - - -",
            bg=BG,
            fg=TEXT,
            font=("Consolas", 20, "bold"),
            padx=self.dp(20),
            pady=self.dp(7),
        )
        self._pin_lbl.pack(side="left")

        self._make_button(
            pin_body,
            "刷新配对码",
            self._generate_new_pin,
            bg=BLUE,
            hover_bg=BLUE_HOVER,
            fg="#ffffff",
            bold=True,
            font_size=10,
            padx=16,
            pady=9,
        ).pack(side="right")

        # Card 4: Controls (2x2 clean uniform grid - never clips!)
        ctrl_card = self._make_card(self._container)
        ctrl_card.pack(fill="x", pady=(0, gap))

        grid_box = tk.Frame(ctrl_card, bg=SURFACE)
        grid_box.pack(fill="x")
        grid_box.columnconfigure(0, weight=1, uniform="ctrl")
        grid_box.columnconfigure(1, weight=1, uniform="ctrl")

        self._pause_btn = self._make_button(
            grid_box,
            "暂停遥控",
            self._toggle_pause,
            bg=SURFACE_ALT,
            hover_bg=SURFACE_HOVER,
            fg=TEXT,
            bold=True,
            font_size=10,
            pady=9,
        )
        self._pause_btn.grid(row=0, column=0, sticky="ew", padx=(0, self.dp(6)), pady=(0, self.dp(8)))

        self._unpair_btn = self._make_button(
            grid_box,
            "解除已配对手机",
            self._unpair_phone,
            bg=SURFACE_ALT,
            hover_bg=SURFACE_HOVER,
            fg="#fca5a5",
            bold=True,
            font_size=10,
            pady=9,
        )
        self._unpair_btn.grid(row=0, column=1, sticky="ew", padx=(self.dp(6), 0), pady=(0, self.dp(8)))

        self._make_button(
            grid_box,
            "一键放行防火墙",
            self._allow_firewall,
            bg=SURFACE_ALT,
            hover_bg=SURFACE_HOVER,
            fg="#93c5fd",
            font_size=9,
            pady=8,
        ).grid(row=1, column=0, sticky="ew", padx=(0, self.dp(6)))

        self._make_button(
            grid_box,
            "最小化到托盘",
            self.hide_to_tray,
            bg=SURFACE_ALT,
            hover_bg=SURFACE_HOVER,
            fg=MUTED,
            font_size=9,
            pady=8,
        ).grid(row=1, column=1, sticky="ew", padx=(self.dp(6), 0))

        # Footer Row: Status Toast + GitHub Releases Link
        footer = tk.Frame(self._container, bg=BG)
        footer.pack(fill="x", pady=(self.dp(2), 0))

        self._toast_lbl = tk.Label(
            footer,
            text=(
                "已升级至 v1.1.1 加密传输协议，旧版配对凭据已失效，请升级手机端并重新配对"
                if self._pairing.legacy_credentials_cleared
                else "仅允许 WSS 加密连接；关闭窗口将最小化到右下角托盘，右键托盘可彻底退出"
            ),
            bg=BG,
            fg="#fcd34d" if self._pairing.legacy_credentials_cleared else MUTED,
            font=(FONT_FAMILY, 8),
            justify="left",
            wraplength=self.dp(295),
        )
        self._toast_lbl.pack(side="left")

        footer_actions = tk.Frame(footer, bg=BG)
        footer_actions.pack(side="right")

        settings_link = tk.Label(
            footer_actions,
            text="软件设置",
            bg=SURFACE_ALT,
            fg=TEXT,
            cursor="hand2",
            font=(FONT_FAMILY, 8, "bold"),
            padx=self.dp(8),
            pady=self.dp(3),
        )
        settings_link.pack(side="right", padx=(self.dp(6), 0))
        settings_link.bind("<Button-1>", lambda _e: self.open_settings_dialog(auto_check=False))

        link_lbl = tk.Label(
            footer_actions,
            text="检查更新",
            bg=BG,
            fg="#60a5fa",
            cursor="hand2",
            font=(FONT_FAMILY, 8, "bold"),
            padx=self.dp(4),
            pady=self.dp(3),
        )
        link_lbl.pack(side="right")
        link_lbl.bind("<Button-1>", lambda _e: self.open_settings_dialog(auto_check=True))

    # Thread-safe UI hooks called from asyncio / tray threads
    def notify_state_changed(self) -> None:
        if not self._closing:
            try:
                self.root.after(0, self._refresh_ui)
            except Exception:
                pass

    def notify_pair_request(self, req: PendingPairRequest | None) -> None:
        if not self._closing:
            try:
                self.root.after(0, lambda: self._set_pending_request(req))
            except Exception:
                pass

    def show_window(self) -> None:
        if self._closing:
            return

        def _do() -> None:
            self.root.deiconify()
            self.root.state("normal")
            self.root.lift()
            self.root.attributes("-topmost", True)
            self.root.after(250, lambda: self.root.attributes("-topmost", False))
            self._refresh_ui()
            self._fit_window(center=False)
            apply_windows_dark_titlebar(self.root)

        try:
            self.root.after(0, _do)
        except Exception:
            pass

    def hide_to_tray(self) -> None:
        if not self._closing:
            self.root.withdraw()

    def shutdown(self) -> None:
        self._closing = True
        try:
            self.root.after(0, self.root.quit)
        except Exception:
            pass

    def _set_pending_request(self, req: PendingPairRequest | None) -> None:
        self._pending_req = req
        if req is not None:
            model_part = f" ({req.device_model})" if req.device_model else ""
            ip_part = f" · 来源 IP：{req.remote_ip}" if req.remote_ip else ""
            fp_part = (
                f"\n本机指纹：{self._server.tls_identity.short_fingerprint}"
                if self._server.tls_identity is not None
                else ""
            )
            self._approval_desc.config(text=f"设备：{req.device_name}{model_part}{ip_part}{fp_part}")
            self._approval_code.config(text=f"请核对手机数字：{req.verify_code}")
            if not self._approval_card.winfo_ismapped():
                self._approval_card.pack(fill="x", pady=(0, self.dp(12)), before=self._pin_card)
            self.show_window()
        else:
            if self._approval_card.winfo_ismapped():
                self._approval_card.pack_forget()
                self._fit_window(center=False)
        self._refresh_ui()

    def _tick_ui(self) -> None:
        if self._closing:
            return
        self._refresh_ui()
        self.root.after(1000, self._tick_ui)

    def _short_name(self, name: str, max_len: int = 18) -> str:
        return name if len(name) <= max_len else name[: max_len - 1] + "…"

    def _refresh_ui(self) -> None:
        if self._closing:
            return

        primary_ip = self._server.lan_ips[0] if self._server.lan_ips else "127.0.0.1"
        self._ip_lbl.config(text=f"wss://{primary_ip}:{self._server.ws_port}")

        tls_id = self._server.tls_identity
        if tls_id is not None:
            self._fp_short_lbl.config(text=tls_id.short_fingerprint)
            self._fp_full_lbl.config(text=tls_id.formatted_fingerprint)
        else:
            self._fp_short_lbl.config(text="正在初始化 TLS 身份...")
            self._fp_full_lbl.config(text="")

        if self._controller.paused:
            self._badge_lbl.config(text="● 已暂停遥控", bg="#451a03", fg="#fcd34d")
            self._pause_btn._base_bg = AMBER  # type: ignore[attr-defined]
            self._pause_btn._hover_bg = "#d97706"  # type: ignore[attr-defined]
            self._pause_btn.config(text="恢复遥控", bg=AMBER, fg="#1c1917")
        elif self._controller.active_session_id:
            dev = self._short_name(self._controller.connected_device_name or "安卓手机", max_len=14)
            client_ver = self._controller.connected_client_version
            ver_part = f" v{client_ver.lstrip('vV')}" if client_ver else ""
            self._badge_lbl.config(text=f"● 已连接：{dev}{ver_part}", bg="#14532d", fg="#86efac")
            self._pause_btn._base_bg = SURFACE_ALT  # type: ignore[attr-defined]
            self._pause_btn._hover_bg = SURFACE_HOVER  # type: ignore[attr-defined]
            self._pause_btn.config(text="暂停遥控", bg=SURFACE_ALT, fg=TEXT)
        else:
            self._badge_lbl.config(text="● 等待手机连接", bg="#172554", fg="#93c5fd")
            self._pause_btn._base_bg = SURFACE_ALT  # type: ignore[attr-defined]
            self._pause_btn._hover_bg = SURFACE_HOVER  # type: ignore[attr-defined]
            self._pause_btn.config(text="暂停遥控", bg=SURFACE_ALT, fg=TEXT)

        paired = self._pairing.paired_device
        client_ver = self._controller.connected_client_version
        version_note = ""
        if client_ver:
            if is_newer_version(__version__, client_ver):
                version_note = f" · 手机端 v{client_ver.lstrip('vV')} 较旧，建议同步更新"
            elif is_newer_version(client_ver, __version__):
                version_note = f" · 手机端 v{client_ver.lstrip('vV')} 较新，建议检查电脑端更新"

        if paired:
            self._paired_lbl.config(
                text=f"已记住设备：{paired.device_name}（已绑定 TLS 加密身份，下次自动秒连）{version_note}"
            )
        elif self._pairing.legacy_credentials_cleared:
            self._paired_lbl.config(
                text="旧版明文配对凭据已失效：请将手机升级至 v1.1.1 并核对下方证书指纹重新配对"
            )
        else:
            self._paired_lbl.config(text="尚未配对手机：在安卓 App 点选本电脑并核对证书指纹后即可配对")

        locked_display = self._controller.draft_locked_display
        was_mapped = self._draft_lock_lbl.winfo_ismapped()
        if locked_display:
            self._draft_lock_lbl.config(
                text=f"✍ 手机语音草稿已锁定：{locked_display}（请勿切换电脑窗口）"
            )
            if not was_mapped:
                self._draft_lock_lbl.pack(fill="x", pady=(self.dp(6), 0), after=self._paired_lbl)
                self._fit_window(center=False)
        elif was_mapped:
            self._draft_lock_lbl.pack_forget()
            self._fit_window(center=False)

        self._refresh_settings_dialog_runtime_labels()

        pin = self._pairing.active_pin
        if pin:
            rem = self._pairing.pin_remaining_seconds()
            spaced = " ".join(pin.pin)
            self._pin_lbl.config(text=spaced, fg=TEXT)
            self._pin_ttl_lbl.config(text=f"剩余 {rem} 秒")
        else:
            self._pin_lbl.config(text="- - - -", fg=MUTED)
            self._pin_ttl_lbl.config(text="已过期，点击刷新")

    def _set_toast(self, msg: str) -> None:
        self._toast_lbl.config(text=msg)

    def _copy_ip(self) -> None:
        ip = self._server.lan_ips[0] if self._server.lan_ips else "127.0.0.1"
        self.root.clipboard_clear()
        self.root.clipboard_append(ip)
        self._set_toast(f"已复制局域网 IP：{ip}")

    def _copy_fingerprint(self) -> None:
        tls_id = self._server.tls_identity
        if tls_id is None:
            self._set_toast("TLS 证书尚未初始化完成。")
            return
        self.root.clipboard_clear()
        self.root.clipboard_append(tls_id.short_fingerprint)
        self._set_toast(f"已复制证书指纹：{tls_id.short_fingerprint}")

    def _dismiss_update_banner(self) -> None:
        if self._latest_release is not None:
            self._dismissed_update_tag = self._latest_release.tag_name
        if self._update_banner.winfo_ismapped():
            self._update_banner.pack_forget()
            self._fit_window(center=False)

    def _show_update_banner(self, rel: ReleaseInfo) -> None:
        if self._dismissed_update_tag == rel.tag_name:
            return
        self._update_banner_lbl.config(
            text=f"发现新版本 {rel.tag_name}（当前 v{__version__}），点击查看更新详情与下载"
        )
        if not self._update_banner.winfo_ismapped():
            self._update_banner.pack(fill="x", pady=(0, self.dp(12)), before=self._info_card)
            self._fit_window(center=False)

    def _broadcast_host_state_async(self) -> None:
        try:
            asyncio.run_coroutine_threadsafe(self._server.broadcast_host_state(), self._loop)
        except Exception:
            pass

    def _refresh_settings_dialog_runtime_labels(self) -> None:
        win = self._settings_win
        if win is None or not win.winfo_exists():
            return
        peer_lbl = self._settings_widgets.get("peer_ver_lbl")
        if peer_lbl is not None:
            if self._controller.active_session_id:
                dev = self._controller.connected_device_name or "安卓手机"
                cver = self._controller.connected_client_version
                ver_txt = f"v{cver.lstrip('vV')}" if cver else "未知版本（旧版客户端）"
                peer_lbl.config(text=f"已连接手机：{dev} · {ver_txt}")
            else:
                peer_lbl.config(text="已连接手机：当前未连接")

    def trigger_update_check(self, silent: bool = False, token_override: str | None = None) -> None:
        if self._closing or self._update_check_busy:
            return
        self._update_check_busy = True
        token = (
            token_override
            if token_override is not None
            else self._settings.settings.github_token
        )
        self._set_settings_update_ui(
            checking=True,
            text="正在连接 GitHub 查询最新版本...",
            color=MUTED,
            release=None,
        )

        async def _check() -> None:
            try:
                rel = await fetch_latest_release(
                    repo=GITHUB_REPO,
                    github_token=token or None,
                )
            except UpdateCheckError as exc:
                err_msg = str(exc)
                if not self._closing:
                    self.root.after(0, lambda: self._on_update_check_error(err_msg, silent=silent))
            except Exception as exc:
                err_msg = f"检查更新失败：{exc}"
                if not self._closing:
                    self.root.after(0, lambda: self._on_update_check_error(err_msg, silent=silent))
            else:
                if not self._closing:
                    self.root.after(0, lambda: self._on_update_check_success(rel, silent=silent))

        try:
            asyncio.run_coroutine_threadsafe(_check(), self._loop)
        except Exception:
            self._update_check_busy = False

    def _on_update_check_success(self, rel: ReleaseInfo, silent: bool) -> None:
        self._update_check_busy = False
        self._latest_release = rel
        newer = is_newer_version(rel.version, __version__)
        if newer:
            self._show_update_banner(rel)
            summary = (rel.notes[:180] + ("…" if len(rel.notes) > 180 else "")) if rel.notes else "包含最新优化与修复。"
            apk_hint = "\n（本版本同时包含手机端 APK，可在手机 App 设置中同步更新）" if rel.apk_download_url else ""
            self._set_settings_update_ui(
                checking=False,
                text=f"发现新版本 {rel.tag_name}（当前 v{__version__}）\n{summary}{apk_hint}",
                color="#86efac",
                release=rel,
            )
            if not silent:
                self._set_toast(f"发现新版本 {rel.tag_name}，可在设置窗口直接下载。")
        else:
            if self._update_banner.winfo_ismapped():
                self._update_banner.pack_forget()
                self._fit_window(center=False)
            self._set_settings_update_ui(
                checking=False,
                text=f"当前已是最新版本（v{__version__}，GitHub 最新：{rel.tag_name}）。",
                color="#93c5fd",
                release=None,
            )
            if not silent:
                self._set_toast(f"当前已是最新版本 v{__version__}。")

    def _on_update_check_error(self, err_msg: str, silent: bool) -> None:
        self._update_check_busy = False
        self._set_settings_update_ui(
            checking=False,
            text=err_msg,
            color="#fca5a5",
            release=None,
        )
        if not silent:
            self._set_toast(err_msg)

    def _set_settings_update_ui(
        self,
        checking: bool,
        text: str,
        color: str,
        release: ReleaseInfo | None,
    ) -> None:
        win = self._settings_win
        if win is None or not win.winfo_exists():
            return
        status_lbl = self._settings_widgets.get("status_lbl")
        check_btn = self._settings_widgets.get("check_btn")
        dl_btn = self._settings_widgets.get("dl_btn")
        if status_lbl is not None:
            status_lbl.config(text=text, fg=color)
        if check_btn is not None:
            check_btn.config(
                text="检查中..." if checking else "检查版本更新",
                state="disabled" if checking else "normal",
            )
        if dl_btn is not None:
            if release is not None and is_newer_version(release.version, __version__):
                target_url = release.exe_download_url or release.html_url or GITHUB_RELEASES_URL
                dl_btn.config(
                    text=f"下载最新 Windows 版 {release.tag_name} (EXE)",
                    command=lambda u=target_url: webbrowser.open(u),
                )
                if not dl_btn.winfo_ismapped():
                    dl_btn.pack(fill="x", pady=(self.dp(8), 0))
                    self._fit_settings_window(win)
            elif dl_btn.winfo_ismapped():
                dl_btn.pack_forget()
                self._fit_settings_window(win)

    def _fit_settings_window(self, win: tk.Toplevel) -> None:
        win.update_idletasks()
        sw = self.root.winfo_screenwidth()
        sh = self.root.winfo_screenheight()
        work_area = get_desktop_work_area(sw, sh)
        w, h, x, y = compute_fitted_geometry(
            req_w=win.winfo_reqwidth(),
            req_h=win.winfo_reqheight(),
            min_base_w=self.dp(460),
            min_base_h=self.dp(420),
            margin=self.dp(12),
            work_area=work_area,
            center=True,
            cur_x=win.winfo_x(),
            cur_y=win.winfo_y(),
        )
        win.geometry(f"{w}x{h}+{x}+{y}")

    def open_settings_dialog(self, auto_check: bool = False) -> None:
        """Thread-safe entry point to open the desktop Settings & Update dialog."""
        if self._closing:
            return
        try:
            self.root.after(0, lambda: self._open_settings_dialog_on_ui(auto_check=auto_check))
        except Exception:
            pass

    def _open_settings_dialog_on_ui(self, auto_check: bool = False) -> None:
        if self._closing:
            return
        if self._settings_win is not None and self._settings_win.winfo_exists():
            self._settings_win.deiconify()
            self._settings_win.lift()
            self._settings_win.focus_force()
            apply_windows_dark_titlebar(self._settings_win)
            self._refresh_settings_dialog_runtime_labels()
            if auto_check:
                token_entry = self._settings_widgets.get("token_entry")
                tok = token_entry.get().strip() if token_entry is not None else self._settings.settings.github_token
                self._settings.update(github_token=tok)
                self.trigger_update_check(silent=False, token_override=tok)
            return

        win = tk.Toplevel(self.root)
        win.withdraw()
        win.title("AirRemote 软件设置与更新")
        win.configure(bg=BG)
        if self._tk_icon is not None:
            try:
                win.iconphoto(False, self._tk_icon)
            except Exception:
                pass

        self._settings_win = win
        self._settings_widgets = {}

        pad_x = self.dp(18)
        pad_y = self.dp(14)
        gap = self.dp(10)
        wrap_w = self.dp(410)

        outer = tk.Frame(win, bg=BG, padx=pad_x, pady=pad_y)
        outer.pack(fill="both", expand=True)

        # Section 1: Version & Online Update
        upd_card = self._make_card(outer)
        upd_card.pack(fill="x", pady=(0, gap))

        tk.Label(
            upd_card,
            text="版本与在线更新",
            bg=SURFACE,
            fg=TEXT,
            font=(FONT_FAMILY, 11, "bold"),
        ).pack(anchor="w")

        tk.Label(
            upd_card,
            text=f"当前电脑端版本：v{__version__} · {GITHUB_REPO}",
            bg=SURFACE,
            fg=MUTED,
            font=(FONT_FAMILY, 9),
        ).pack(anchor="w", pady=(self.dp(4), 0))

        peer_ver_lbl = tk.Label(
            upd_card,
            text="已连接手机：当前未连接",
            bg=SURFACE,
            fg="#93c5fd",
            font=(FONT_FAMILY, 9),
        )
        peer_ver_lbl.pack(anchor="w", pady=(self.dp(2), 0))
        self._settings_widgets["peer_ver_lbl"] = peer_ver_lbl

        status_lbl = tk.Label(
            upd_card,
            text="点击下方按钮从 GitHub 检查最新版本。",
            bg=BG,
            fg=MUTED,
            font=(FONT_FAMILY, 8),
            justify="left",
            wraplength=wrap_w,
            padx=self.dp(10),
            pady=self.dp(8),
        )
        status_lbl.pack(fill="x", pady=(self.dp(8), 0))
        self._settings_widgets["status_lbl"] = status_lbl

        upd_btns = tk.Frame(upd_card, bg=SURFACE)
        upd_btns.pack(fill="x", pady=(self.dp(8), 0))
        upd_btns.columnconfigure(0, weight=1, uniform="upd")
        upd_btns.columnconfigure(1, weight=1, uniform="upd")

        token_var = tk.StringVar(value=self._settings.settings.github_token)

        def _on_click_check() -> None:
            tok = token_var.get().strip()
            self._settings.update(github_token=tok)
            self.trigger_update_check(silent=False, token_override=tok)

        check_btn = self._make_button(
            upd_btns,
            "检查版本更新",
            _on_click_check,
            bg=BLUE,
            hover_bg=BLUE_HOVER,
            fg="#ffffff",
            bold=True,
            font_size=9,
            pady=7,
        )
        check_btn.grid(row=0, column=0, sticky="ew", padx=(0, self.dp(5)))
        self._settings_widgets["check_btn"] = check_btn

        self._make_button(
            upd_btns,
            "GitHub 发布页 ↗",
            lambda: webbrowser.open(GITHUB_RELEASES_URL),
            bg=SURFACE_ALT,
            hover_bg=SURFACE_HOVER,
            fg=TEXT,
            font_size=9,
            pady=7,
        ).grid(row=0, column=1, sticky="ew", padx=(self.dp(5), 0))

        dl_btn = self._make_button(
            upd_card,
            "下载最新 Windows 版 (EXE)",
            lambda: webbrowser.open(GITHUB_RELEASES_URL),
            bg=GREEN,
            hover_bg=GREEN_HOVER,
            fg="#052e16",
            bold=True,
            font_size=9,
            pady=8,
        )
        self._settings_widgets["dl_btn"] = dl_btn

        auto_upd_var = tk.BooleanVar(value=self._settings.settings.auto_check_updates)

        def _toggle_auto_upd() -> None:
            self._settings.update(auto_check_updates=bool(auto_upd_var.get()))

        tk.Checkbutton(
            upd_card,
            text="启动时自动检查 GitHub 新版本",
            variable=auto_upd_var,
            command=_toggle_auto_upd,
            bg=SURFACE,
            fg=TEXT,
            selectcolor=BG,
            activebackground=SURFACE,
            activeforeground=TEXT,
            font=(FONT_FAMILY, 9),
        ).pack(anchor="w", pady=(self.dp(8), 0))

        tk.Label(
            upd_card,
            text="可选：私有仓库 GitHub Token（公开仓库留空）",
            bg=SURFACE,
            fg=MUTED,
            font=(FONT_FAMILY, 8),
        ).pack(anchor="w", pady=(self.dp(4), self.dp(2)))

        token_entry = tk.Entry(
            upd_card,
            textvariable=token_var,
            show="*",
            bg=BG,
            fg=TEXT,
            insertbackground=TEXT,
            relief="flat",
            highlightthickness=1,
            highlightbackground=BORDER,
            highlightcolor=BLUE,
            font=("Consolas", 9),
        )
        token_entry.pack(fill="x", ipady=self.dp(5))
        self._settings_widgets["token_entry"] = token_entry

        # Section 2: Startup & Tray
        run_card = self._make_card(outer)
        run_card.pack(fill="x", pady=(0, gap))

        tk.Label(
            run_card,
            text="启动与托盘偏好",
            bg=SURFACE,
            fg=TEXT,
            font=(FONT_FAMILY, 11, "bold"),
        ).pack(anchor="w")

        autostart_var = tk.BooleanVar(value=get_autostart_enabled())
        autostart_note = tk.Label(
            run_card,
            text="",
            bg=SURFACE,
            fg=MUTED,
            font=(FONT_FAMILY, 8),
        )

        def _toggle_autostart() -> None:
            want = bool(autostart_var.get())
            ok, msg = set_autostart_enabled(want, minimized=True)
            if not ok:
                autostart_var.set(get_autostart_enabled())
            autostart_note.config(text=msg, fg="#86efac" if ok else "#fca5a5")
            if not autostart_note.winfo_ismapped():
                autostart_note.pack(anchor="w", pady=(self.dp(2), 0))
            self._set_toast(msg)

        tk.Checkbutton(
            run_card,
            text="开机自动启动 AirRemote（启动后最小化到右下角托盘）",
            variable=autostart_var,
            command=_toggle_autostart,
            bg=SURFACE,
            fg=TEXT,
            selectcolor=BG,
            activebackground=SURFACE,
            activeforeground=TEXT,
            font=(FONT_FAMILY, 9),
        ).pack(anchor="w", pady=(self.dp(6), 0))

        start_min_var = tk.BooleanVar(value=self._settings.settings.start_minimized)

        def _toggle_start_min() -> None:
            self._settings.update(start_minimized=bool(start_min_var.get()))

        tk.Checkbutton(
            run_card,
            text="每次手动启动时也直接最小化到托盘",
            variable=start_min_var,
            command=_toggle_start_min,
            bg=SURFACE,
            fg=TEXT,
            selectcolor=BG,
            activebackground=SURFACE,
            activeforeground=TEXT,
            font=(FONT_FAMILY, 9),
        ).pack(anchor="w", pady=(self.dp(4), 0))

        # Section 3: PC <-> Phone Collaboration
        coop_card = self._make_card(outer)
        coop_card.pack(fill="x", pady=(0, gap))

        tk.Label(
            coop_card,
            text="与手机端协同功能（即时生效）",
            bg=SURFACE,
            fg=TEXT,
            font=(FONT_FAMILY, 11, "bold"),
        ).pack(anchor="w")

        hotkeys_var = tk.BooleanVar(value=self._settings.settings.allow_hotkeys)
        clip_pull_var = tk.BooleanVar(value=self._settings.settings.allow_clipboard_pull)

        def _toggle_coop() -> None:
            self._settings.update(
                allow_hotkeys=bool(hotkeys_var.get()),
                allow_clipboard_pull=bool(clip_pull_var.get()),
            )
            self._broadcast_host_state_async()
            self._set_toast("已更新手机协同开关并即时同步至已连接手机。")

        tk.Checkbutton(
            coop_card,
            text="允许手机发送快捷按键（Tab / Enter / Esc / 退格 / 撤销 / 媒体音量）",
            variable=hotkeys_var,
            command=_toggle_coop,
            bg=SURFACE,
            fg=TEXT,
            selectcolor=BG,
            activebackground=SURFACE,
            activeforeground=TEXT,
            font=(FONT_FAMILY, 9),
        ).pack(anchor="w", pady=(self.dp(6), 0))

        tk.Checkbutton(
            coop_card,
            text="允许手机草稿页手动拉取电脑纯文本剪贴板（绝不后台静默同步）",
            variable=clip_pull_var,
            command=_toggle_coop,
            bg=SURFACE,
            fg=TEXT,
            selectcolor=BG,
            activebackground=SURFACE,
            activeforeground=TEXT,
            font=(FONT_FAMILY, 9),
        ).pack(anchor="w", pady=(self.dp(4), 0))

        def _close_settings() -> None:
            self._settings.update(github_token=token_var.get().strip())
            self._settings_win = None
            self._settings_widgets = {}
            win.destroy()

        win.protocol("WM_DELETE_WINDOW", _close_settings)

        self._make_button(
            outer,
            "完成",
            _close_settings,
            bg=SURFACE_ALT,
            hover_bg=SURFACE_HOVER,
            fg=TEXT,
            bold=True,
            font_size=10,
            pady=8,
        ).pack(fill="x")

        self._refresh_settings_dialog_runtime_labels()
        if self._latest_release is not None:
            rel = self._latest_release
            if is_newer_version(rel.version, __version__):
                summary = (rel.notes[:180] + ("…" if len(rel.notes) > 180 else "")) if rel.notes else "包含最新优化与修复。"
                apk_hint = "\n（本版本同时包含手机端 APK，可在手机 App 设置中同步更新）" if rel.apk_download_url else ""
                self._set_settings_update_ui(
                    checking=False,
                    text=f"发现新版本 {rel.tag_name}（当前 v{__version__}）\n{summary}{apk_hint}",
                    color="#86efac",
                    release=rel,
                )
            else:
                self._set_settings_update_ui(
                    checking=False,
                    text=f"当前已是最新版本（v{__version__}，GitHub 最新：{rel.tag_name}）。",
                    color="#93c5fd",
                    release=None,
                )

        self._fit_settings_window(win)
        apply_windows_dark_titlebar(win)
        win.deiconify()
        apply_windows_dark_titlebar(win)
        win.lift()
        win.focus_force()

        if auto_check:
            _on_click_check()

    def _refresh_network(self) -> None:
        def _do() -> None:
            ips = self._server.refresh_network_ips()
            self.notify_state_changed()
            if not self._closing:
                try:
                    self.root.after(0, lambda: self._set_toast(f"已刷新网络与证书地址：{ips[0]}"))
                except Exception:
                    pass

        self._loop.call_soon_threadsafe(_do)

    def _generate_new_pin(self) -> None:
        pin = self._pairing.generate_pin(ttl_seconds=120.0)
        self._refresh_ui()
        self._set_toast(f"已刷新配对码：{pin.pin}（120 秒有效）")

    def _approve_pending(self) -> None:
        req = self._pending_req
        if not req:
            return
        self._loop.call_soon_threadsafe(self._server.resolve_pair_request, req.request_id, True)
        self._set_toast(f"已允许 {req.device_name} 连接并记住设备。")

    def _reject_pending(self) -> None:
        req = self._pending_req
        if not req:
            return
        self._loop.call_soon_threadsafe(self._server.resolve_pair_request, req.request_id, False)
        self._set_toast(f"已拒绝 {req.device_name} 的配对请求。")

    def _toggle_pause(self) -> None:
        async def _do() -> None:
            self._controller.set_paused(not self._controller.paused)
            await self._server.broadcast_host_state()

        asyncio.run_coroutine_threadsafe(_do(), self._loop)

    def _unpair_phone(self) -> None:
        if not self._pairing.paired_device and not self._controller.active_session_id:
            self._set_toast("当前没有已配对的手机。")
            return

        async def _do() -> None:
            self._controller.unpair_and_disconnect()
            await self._server.disconnect_active_client()

        asyncio.run_coroutine_threadsafe(_do(), self._loop)
        self._set_toast("已解除手机配对，旧凭据立即失效。")

    def _allow_firewall(self) -> None:
        categories = detect_active_network_categories()
        has_public = any(cat.lower() == "public" for cat in categories)

        include_public = False
        if has_public:
            choice = messagebox.askyesnocancel(
                "检测到当前网络为「公用网络」",
                f"Windows 当前将你的活动网络归类为「公用网络（Public）」。\n"
                f"如果仅放行专用网络，手机可能仍然无法自动发现本电脑。\n\n"
                f"将为以下端口添加入站规则：\n"
                f"- TCP {self._server.ws_port}（WSS 加密遥控连接）\n"
                f"- UDP {self._server.udp_port}（局域网自动发现）\n\n"
                f"• 点「是」：仅放行专用/域网络（更安全；请随后在 Windows 设置中将此 Wi-Fi 改为“专用网络”）\n"
                f"• 点「否」：同时放行公用网络（适合家庭/宿舍可信 Wi-Fi，连接仍受 WSS 与指纹配对保护）\n"
                f"• 点「取消」：暂不修改防火墙",
            )
            if choice is None:
                return
            include_public = not choice
        else:
            ok = messagebox.askyesno(
                "放行局域网防火墙",
                f"将请求管理员权限为 Windows 专用网络添加入站规则：\n"
                f"- TCP {self._server.ws_port}（WSS 加密遥控连接）\n"
                f"- UDP {self._server.udp_port}（局域网自动发现）\n\n"
                "放行后手机即可自动发现本电脑。是否继续？",
            )
            if not ok:
                return

        launched = configure_windows_firewall(
            self._server.ws_port,
            self._server.udp_port,
            include_public=include_public,
        )
        if launched:
            scope = "专用与公用网络" if include_public else "专用/域网络"
            self._set_toast(f"已提交防火墙放行请求（{scope}），请在系统弹窗点“是”。")
        else:
            self._set_toast("已取消或未能获取管理员权限，未修改防火墙规则。")

    def run_mainloop(self) -> None:
        self.root.mainloop()
