"""Unit tests for Windows 10/11 compatibility helpers (DPI, DWM, work area, firewall, mutex, manifest)."""

from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
from pathlib import Path
import xml.etree.ElementTree as ET

import main as app_main
from air_remote.gui import (
    DWMWA_USE_IMMERSIVE_DARK_MODE,
    DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1,
    E_ACCESSDENIED,
    SWP_FRAMECHANGED,
    apply_windows_dark_titlebar,
    build_firewall_command,
    compute_fitted_geometry,
    configure_windows_firewall,
    enable_high_dpi,
    get_desktop_work_area,
)


def test_enable_high_dpi_falls_back_on_win10_1607_false_return() -> None:
    calls: list[tuple[str, int]] = []

    class FakeUser32:
        def SetProcessDpiAwarenessContext(self, ctx: ctypes.c_void_p) -> int:
            val = ctypes.c_ssize_t(ctx.value or 0).value
            calls.append(("ctx", val))
            # Simulate Win10 1607: -4 (PMv2) returns FALSE, -3 (PMv1) returns TRUE
            return 1 if val == -3 else 0

    mode = enable_high_dpi(user32=FakeUser32(), shcore=object())
    assert mode == "per_monitor"
    assert calls == [("ctx", -4), ("ctx", -3)]


def test_enable_high_dpi_falls_back_to_shcore_and_accepts_manifest_access_denied() -> None:
    class FakeUser32NoCtx:
        def SetProcessDPIAware(self) -> int:
            return 1

    class FakeShcoreAlreadySet:
        def SetProcessDpiAwareness(self, val: int) -> int:
            assert val == 2
            return E_ACCESSDENIED

    assert enable_high_dpi(user32=FakeUser32NoCtx(), shcore=FakeShcoreAlreadySet()) == "shcore_per_monitor"

    class FakeShcoreFail:
        def SetProcessDpiAwareness(self, val: int) -> int:
            return -1

    assert enable_high_dpi(user32=FakeUser32NoCtx(), shcore=FakeShcoreFail()) == "system_dpi"


def test_apply_windows_dark_titlebar_win10_fallback_19_and_frame_repaint() -> None:
    dwm_attrs: list[int] = []
    swp_calls: list[tuple[int, int]] = []

    class FakeRoot:
        def update_idletasks(self) -> None:
            pass

        def winfo_id(self) -> int:
            return 0x1000

    class FakeUser32:
        def GetAncestor(self, hwnd: wt.HWND, flags: int) -> int:
            return 0x2000

        def SetWindowPos(self, hwnd, insert_after, x, y, cx, cy, flags) -> int:
            swp_calls.append((int(hwnd.value), int(flags)))
            return 1

    class FakeDwm1903:
        def DwmSetWindowAttribute(self, hwnd, attr, val_ptr, size) -> int:
            dwm_attrs.append(int(attr))
            return 0 if attr == DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1 else -2147024809

    ok = apply_windows_dark_titlebar(FakeRoot(), user32=FakeUser32(), dwmapi=FakeDwm1903())
    assert ok is True
    assert dwm_attrs == [DWMWA_USE_IMMERSIVE_DARK_MODE, DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1]
    assert len(swp_calls) == 1
    assert swp_calls[0][0] == 0x2000
    assert (swp_calls[0][1] & SWP_FRAMECHANGED) != 0

    # Win10 1809 / LTSC 2019: neither 20 nor 19 is supported -> graceful False, no frame repaint
    swp_calls.clear()

    class FakeDwm1809:
        def DwmSetWindowAttribute(self, hwnd, attr, val_ptr, size) -> int:
            return -2147024809

    ok_old = apply_windows_dark_titlebar(FakeRoot(), user32=FakeUser32(), dwmapi=FakeDwm1809())
    assert ok_old is False
    assert swp_calls == []


def test_work_area_and_geometry_clamping_for_win10_768p_and_left_taskbar() -> None:
    # 1. Bottom taskbar on 1366x768 Win10 laptop (work area 0, 0, 1366, 728)
    w, h, x, y = compute_fitted_geometry(
        req_w=540,
        req_h=760,
        min_base_w=500,
        min_base_h=460,
        margin=8,
        work_area=(0, 0, 1366, 728),
        center=False,
        cur_x=900,
        cur_y=400,
    )
    assert h <= 728 - 16
    assert x + w <= 1366
    assert y + h <= 728
    assert x >= 0 and y >= 0

    # 2. Left-docked Win10 taskbar (work area 64, 0, 1920, 1080)
    w2, h2, x2, y2 = compute_fitted_geometry(
        req_w=520,
        req_h=500,
        min_base_w=500,
        min_base_h=460,
        margin=8,
        work_area=(64, 0, 1920, 1080),
        center=False,
        cur_x=10,  # would overlap left taskbar if unclamped
        cur_y=800,  # would push past bottom if unclamped
    )
    assert x2 >= 64
    assert y2 + h2 <= 1080

    # 3. Real SystemParametersInfoW mock
    class FakeUser32WorkArea:
        def SystemParametersInfoW(self, action, param, rect_ptr, winini) -> int:
            rect = ctypes.cast(rect_ptr, ctypes.POINTER(wt.RECT)).contents
            rect.left = 64
            rect.top = 0
            rect.right = 1920
            rect.bottom = 1040
            return 1

    assert get_desktop_work_area(1920, 1080, user32=FakeUser32WorkArea()) == (64, 0, 1920, 1040)


def test_firewall_command_and_uac_return_status() -> None:
    cmd_private = build_firewall_command(27183, 27182, include_public=False)
    assert "-Profile Private,Domain" in cmd_private
    assert "Public" not in cmd_private
    assert "netsh advfirewall firewall add rule" in cmd_private
    assert "profile=private,domain" in cmd_private

    cmd_public = build_firewall_command(27183, 27182, include_public=True)
    assert "-Profile Private,Domain,Public" in cmd_public
    assert "profile=private,domain,public" in cmd_public

    class FakeShellOk:
        def ShellExecuteW(self, *args) -> int:
            return 42

    class FakeShellCancelled:
        def ShellExecuteW(self, *args) -> int:
            return 5  # SE_ERR_ACCESSDENIED / UAC cancelled

    assert configure_windows_firewall(27183, 27182, shell32=FakeShellOk()) is True
    assert configure_windows_firewall(27183, 27182, shell32=FakeShellCancelled()) is False


def test_single_instance_mutex_uses_local_namespace_and_closes_on_duplicate() -> None:
    assert app_main.MUTEX_NAME.startswith("Local\\")
    closed: list[int] = []
    seen_names: list[str] = []

    class FakeKernel32:
        def CreateMutexW(self, sec, initial, name) -> int:
            seen_names.append(str(name))
            return 0x1_0000_1234  # 64-bit handle > 32-bit int

        def CloseHandle(self, handle) -> int:
            closed.append(int(getattr(handle, "value", handle)))
            return 1

    handle = app_main.acquire_single_instance_mutex(kernel32=FakeKernel32(), get_last_error=lambda: 0)
    assert handle == 0x1_0000_1234
    assert seen_names == [app_main.MUTEX_NAME]
    assert closed == []

    dup = app_main.acquire_single_instance_mutex(kernel32=FakeKernel32(), get_last_error=lambda: 183)
    assert dup is None
    assert closed == [0x1_0000_1234]


def test_windows_manifest_declares_win10_compatibility_and_per_monitor_dpi() -> None:
    manifest_path = Path(__file__).resolve().parents[1] / "airremote.manifest"
    assert manifest_path.is_file()
    text = manifest_path.read_text(encoding="utf-8")
    root = ET.fromstring(text)
    assert root.tag.endswith("assembly")
    assert "{8e0f7a12-bfb3-4fe8-b9a5-48fd50a15a9a}" in text
    assert "PerMonitorV2" in text
    assert "asInvoker" in text
