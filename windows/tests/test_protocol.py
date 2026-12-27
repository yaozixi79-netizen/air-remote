"""Unit tests for Win32 structs, pairing store, event coalescing, target locking, and session invariants."""

from __future__ import annotations

import ctypes
import json
import sys
from pathlib import Path

from air_remote.protocol import (
    PROTOCOL_VERSION,
    PairingStore,
    RemoteSessionController,
    coalesce_events,
)
from air_remote.win_input import INPUT, SubmitOutcome, WindowTarget


class FakeClock:
    def __init__(self, start: float = 1000.0) -> None:
        self.now = start

    def __call__(self) -> float:
        return self.now

    def advance(self, seconds: float) -> None:
        self.now += seconds


class FakeInputBackend:
    def __init__(self) -> None:
        self.events: list[tuple] = []
        self.foreground = WindowTarget(hwnd=101, title="Codex - VS Code", process_name="Code.exe")
        self.submit_calls: list[tuple[str, int | None, str]] = []
        self.hotkey_calls: list[str] = []
        self.clipboard_pull_result: tuple[str, str, bool] = ("ok", "sample clip", False)

    def move_mouse_relative(self, dx: int, dy: int) -> None:
        self.events.append(("move", dx, dy))

    def mouse_button(self, button: str, down: bool) -> None:
        self.events.append(("btn", button, down))

    def mouse_wheel(self, delta: int) -> None:
        self.events.append(("wheel", delta))

    def get_foreground_target(self) -> WindowTarget:
        return self.foreground

    def paste_and_submit(
        self,
        text: str,
        expected_hwnd: int | None,
        submit_mode: str = "enter",
    ) -> SubmitOutcome:
        if expected_hwnd is None or expected_hwnd <= 0:
            return SubmitOutcome("no_target", "未锁定有效目标")
        if self.foreground.is_password:
            return SubmitOutcome("password_field", "密码框拒绝写入")
        if self.foreground.hwnd != expected_hwnd:
            return SubmitOutcome("window_changed", "窗口已切换")
        self.submit_calls.append((text, expected_hwnd, submit_mode))
        return SubmitOutcome("sent", "已发送")

    def send_hotkey(self, action: str) -> SubmitOutcome:
        self.hotkey_calls.append(action)
        return SubmitOutcome("ok", "已执行快捷按键。")

    def read_clipboard_plain_text(self, max_length: int = 20_000) -> tuple[str, str, bool]:
        status, payload, truncated = self.clipboard_pull_result
        if status == "ok" and len(payload) > max_length:
            return ("ok", payload[:max_length], True)
        return (status, payload, truncated)


def test_win32_input_struct_size_on_x64() -> None:
    if sys.platform == "win32" and ctypes.sizeof(ctypes.c_void_p) == 8:
        assert ctypes.sizeof(INPUT) == 40


def test_coalesce_events_preserves_button_ordering() -> None:
    events = [
        {"type": "move", "dx": 3, "dy": -2},
        {"type": "move", "dx": 4, "dy": 5},
        {"type": "btn", "button": "left", "action": "down"},
        {"type": "move", "dx": 10, "dy": 0},
        {"type": "move", "dx": -2, "dy": 6},
        {"type": "btn", "button": "left", "action": "up"},
        {"type": "move", "dx": 1, "dy": 1},
    ]
    merged = coalesce_events(events)
    assert merged == [
        {"type": "move", "dx": 7, "dy": 3},
        {"type": "btn", "button": "left", "action": "down"},
        {"type": "move", "dx": 8, "dy": 6},
        {"type": "btn", "button": "left", "action": "up"},
        {"type": "move", "dx": 1, "dy": 1},
    ]


def test_pairing_pin_one_time_expiry_unpair_and_legacy_invalidation(tmp_path: Path) -> None:
    clock = FakeClock(500.0)
    paired_path = tmp_path / "paired.json"

    # Legacy v1.1.0 paired.json without protocol_version=3 must be invalidated on load
    paired_path.write_text(
        json.dumps(
            {
                "device_id": "legacy123",
                "device_name": "Old Phone",
                "token": "old_plaintext_token",
                "paired_at": 100.0,
            }
        ),
        encoding="utf-8",
    )
    store = PairingStore(storage_path=paired_path, clock=clock)
    assert store.paired_device is None
    assert store.legacy_credentials_cleared is True
    assert store.verify_token("old_plaintext_token") is None

    pin_obj = store.generate_pin(ttl_seconds=60.0)
    assert len(pin_obj.pin) == 4

    # Wrong PIN rejected
    assert store.verify_and_consume_pin("9999" if pin_obj.pin != "9999" else "0000", "P50") is None

    # Valid PIN succeeds and is consumed immediately
    paired = store.verify_and_consume_pin(pin_obj.pin, "Huawei P50 Pro")
    assert paired is not None
    assert paired.protocol_version == PROTOCOL_VERSION
    assert store.verify_token(paired.token) == paired
    assert store.verify_and_consume_pin(pin_obj.pin, "Replay") is None

    # Reload from disk preserves v3 token
    reloaded = PairingStore(storage_path=paired_path, clock=clock)
    assert reloaded.verify_token(paired.token) is not None

    # Expired PIN rejected
    pin2 = store.generate_pin(ttl_seconds=30.0)
    clock.advance(31.0)
    assert store.verify_and_consume_pin(pin2.pin, "Late") is None

    # Unpair invalidates token
    store.unpair()
    assert store.verify_token(paired.token) is None


def test_watchdog_releases_held_left_and_right_buttons_and_drops_old_session(tmp_path: Path) -> None:
    clock = FakeClock(10.0)
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    ctrl = RemoteSessionController(backend, store, mono_clock=clock, watchdog_timeout_s=1.0)

    ctrl.attach_session("sess_1", "P50 Pro")
    ctrl.handle_message("sess_1", {"type": "btn", "button": "left", "action": "down", "seq": 1})
    # Duplicate down ignored
    ctrl.handle_message("sess_1", {"type": "btn", "button": "left", "action": "down", "seq": 2})
    assert backend.events == [("btn", "left", True)]

    # Still within timeout
    clock.advance(0.8)
    assert ctrl.check_watchdog() is False
    assert "left" in ctrl.pressed_buttons

    # Exceed 1.0s without heartbeat -> forced button up + session detached
    clock.advance(0.4)
    assert ctrl.check_watchdog() is True
    assert backend.events == [("btn", "left", True), ("btn", "left", False)]
    assert ctrl.active_session_id is None

    # Old session messages rejected
    resp = ctrl.handle_message("sess_1", {"type": "move", "dx": 5, "dy": 5, "seq": 3})
    assert resp is not None and resp["code"] == "SESSION_INACTIVE"

    # Right-only button held also released by watchdog
    backend.events.clear()
    ctrl.attach_session("sess_2", "P50 Pro")
    ctrl.handle_message("sess_2", {"type": "btn", "button": "right", "action": "down", "seq": 1})
    clock.advance(1.2)
    assert ctrl.check_watchdog() is True
    assert backend.events == [("btn", "right", True), ("btn", "right", False)]


def test_right_only_button_released_on_pause_draft_and_release_all(tmp_path: Path) -> None:
    clock = FakeClock(1.0)
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    ctrl = RemoteSessionController(backend, store, mono_clock=clock)
    ctrl.attach_session("s1", "P50")

    # Right-only released on release_all
    ctrl.handle_message("s1", {"type": "btn", "button": "right", "action": "down", "seq": 1})
    ctrl.handle_message("s1", {"type": "release_all", "seq": 2})
    assert backend.events[-1] == ("btn", "right", False)
    assert not ctrl.pressed_buttons

    # Right-only released on draft_begin
    ctrl.handle_message("s1", {"type": "btn", "button": "right", "action": "down", "seq": 3})
    ctrl.handle_message("s1", {"type": "draft_begin", "beginId": "bg_1", "seq": 4})
    assert backend.events[-1] == ("btn", "right", False)
    assert not ctrl.pressed_buttons

    # Right-only released on host pause
    ctrl.handle_message("s1", {"type": "btn", "button": "right", "action": "down", "seq": 5})
    ctrl.set_paused(True)
    assert backend.events[-1] == ("btn", "right", False)
    assert not ctrl.pressed_buttons


def test_sequence_monotonic_and_pause_releases_drag(tmp_path: Path) -> None:
    clock = FakeClock(1.0)
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    ctrl = RemoteSessionController(backend, store, mono_clock=clock)

    ctrl.attach_session("s1", "P50")
    ctrl.handle_message("s1", {"type": "move", "dx": 5, "dy": 0, "seq": 10})
    # Stale seq dropped
    ctrl.handle_message("s1", {"type": "move", "dx": 99, "dy": 0, "seq": 9})
    ctrl.handle_message("s1", {"type": "move", "dx": 99, "dy": 0, "seq": 10})
    assert backend.events == [("move", 5, 0)]

    # Pausing releases drag, invalidates draft target, and preserves requestId on text_submit
    ctrl.handle_message("s1", {"type": "btn", "button": "left", "action": "down", "seq": 11})
    ctrl.set_paused(True)
    assert backend.events[-1] == ("btn", "left", False)
    ctrl.handle_message("s1", {"type": "move", "dx": 20, "dy": 20, "seq": 12})
    assert backend.events[-1] == ("btn", "left", False)

    paused_res = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_paused",
            "targetId": "tgt_any",
            "text": "hello",
            "submitMode": "enter",
            "seq": 13,
        },
    )
    assert paused_res is not None
    assert paused_res["type"] == "text_result"
    assert paused_res["requestId"] == "req_paused"
    assert paused_res["status"] == "paused"


def test_dual_end_target_locking_idempotency_and_guards(tmp_path: Path) -> None:
    clock = FakeClock(1.0)
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    ctrl = RemoteSessionController(backend, store, mono_clock=clock)
    ctrl.attach_session("s1", "P50")

    # 1. Submitting before any draft_begin is blocked
    r_before = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_before",
            "targetId": "tgt_fake",
            "text": "too early",
            "submitMode": "enter",
            "seq": 1,
        },
    )
    assert r_before is not None and r_before["status"] == "no_target"
    assert len(backend.submit_calls) == 0

    # 2. hwnd <= 0 produces invalid target and blocks submit
    backend.foreground = WindowTarget(hwnd=0, title="", process_name="")
    t_zero = ctrl.handle_message("s1", {"type": "draft_begin", "beginId": "bg_zero", "seq": 2})
    assert t_zero is not None and t_zero["valid"] is False and t_zero["targetId"] == ""
    r_zero = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_zero",
            "targetId": "",
            "text": "should block",
            "submitMode": "enter",
            "seq": 3,
        },
    )
    assert r_zero is not None and r_zero["status"] == "no_target"

    # 3. Valid draft_begin releases left button and returns unique targetId bound to session
    backend.foreground = WindowTarget(hwnd=101, title="Codex - VS Code", process_name="Code.exe")
    ctrl.handle_message("s1", {"type": "btn", "button": "left", "action": "down", "seq": 4})
    t1 = ctrl.handle_message("s1", {"type": "draft_begin", "beginId": "bg_1", "seq": 5})
    assert backend.events[-1] == ("btn", "left", False)
    assert t1 is not None
    assert t1["valid"] is True
    assert t1["beginId"] == "bg_1"
    assert t1["sessionId"] == "s1"
    assert t1["hwnd"] == 101
    target_id_1 = t1["targetId"]
    assert target_id_1

    # 4. Stale/mismatched targetId is rejected
    r_mismatch = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_mismatch",
            "targetId": "tgt_stale_old",
            "text": "wrong target id",
            "submitMode": "enter",
            "seq": 6,
        },
    )
    assert r_mismatch is not None and r_mismatch["status"] == "target_mismatch"
    assert len(backend.submit_calls) == 0

    # 5. Switch to Notepad before confirming -> blocked AND invalidates target lock
    backend.foreground = WindowTarget(hwnd=202, title="记事本", process_name="notepad.exe")
    r_changed = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_changed",
            "targetId": target_id_1,
            "text": "先跑测试，暂时别改代码",
            "submitMode": "enter",
            "seq": 7,
        },
    )
    assert r_changed is not None and r_changed["status"] == "window_changed"
    assert len(backend.submit_calls) == 0

    # Even if user switches back to hwnd 101 without a new draft_begin, old targetId is now invalid
    backend.foreground = WindowTarget(hwnd=101, title="Codex - VS Code", process_name="Code.exe")
    r_stale_after_switch = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_after_switch",
            "targetId": target_id_1,
            "text": "must re-lock",
            "submitMode": "enter",
            "seq": 8,
        },
    )
    assert r_stale_after_switch is not None and r_stale_after_switch["status"] == "no_target"

    # 6. Fresh draft_begin yields new unique targetId -> submit succeeds once
    t2 = ctrl.handle_message("s1", {"type": "draft_begin", "beginId": "bg_2", "seq": 9})
    assert t2 is not None and t2["valid"] is True
    target_id_2 = t2["targetId"]
    assert target_id_2 != target_id_1

    multiline = "第一行中文，English & emoji 🚀\n第二行不提前提交"
    r_ok = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_ok",
            "targetId": target_id_2,
            "text": multiline,
            "submitMode": "enter",
            "seq": 10,
        },
    )
    assert r_ok is not None and r_ok["status"] == "sent"
    assert backend.submit_calls == [(multiline, 101, "enter")]

    # 7. Replay same requestId -> idempotent, returns cached 'sent' and does NOT paste twice
    r_dup = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_ok",
            "targetId": target_id_2,
            "text": multiline,
            "submitMode": "enter",
            "seq": 11,
        },
    )
    assert r_dup is not None and r_dup["status"] == "sent"
    assert len(backend.submit_calls) == 1

    # 8. New requestId after already submitted without fresh draft_begin -> blocked!
    r_second = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_second",
            "targetId": target_id_2,
            "text": "second send",
            "submitMode": "enter",
            "seq": 12,
        },
    )
    assert r_second is not None and r_second["status"] == "no_target"
    assert len(backend.submit_calls) == 1

    # 9. draft_cancel invalidates locked target
    t3 = ctrl.handle_message("s1", {"type": "draft_begin", "beginId": "bg_3", "seq": 13})
    assert t3 is not None and t3["valid"] is True
    ctrl.handle_message("s1", {"type": "draft_cancel", "seq": 14})
    r_cancelled = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_after_cancel",
            "targetId": t3["targetId"],
            "text": "after cancel",
            "submitMode": "enter",
            "seq": 15,
        },
    )
    assert r_cancelled is not None and r_cancelled["status"] == "no_target"

    # 10. Password field blocked even if foreground changes afterward without fresh draft_begin
    backend.foreground = WindowTarget(
        hwnd=303, title="登录", process_name="chrome.exe", is_password=True
    )
    t_pw = ctrl.handle_message("s1", {"type": "draft_begin", "beginId": "bg_pw", "seq": 16})
    assert t_pw is not None and t_pw["valid"] is False and t_pw["isPassword"] is True
    backend.foreground = WindowTarget(hwnd=101, title="Codex - VS Code", process_name="Code.exe")
    r_pw = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_pw",
            "targetId": t_pw["targetId"],
            "text": "secret",
            "submitMode": "enter",
            "seq": 17,
        },
    )
    assert r_pw is not None and r_pw["status"] == "password_field"
    assert len(backend.submit_calls) == 1

    # 11. Disconnect & new session invalidates previous session's target
    t4 = ctrl.handle_message("s1", {"type": "draft_begin", "beginId": "bg_4", "seq": 18})
    assert t4 is not None and t4["valid"] is True
    ctrl.detach_session("s1")
    ctrl.attach_session("s2", "P50")
    r_cross_session = ctrl.handle_message(
        "s2",
        {
            "type": "text_submit",
            "requestId": "req_cross",
            "targetId": t4["targetId"],
            "text": "cross session",
            "submitMode": "enter",
            "seq": 1,
        },
    )
    assert r_cross_session is not None and r_cross_session["status"] == "no_target"


def test_collaborative_hotkeys_clipboard_pull_and_draft_display(tmp_path: Path) -> None:
    from air_remote.settings import HostSettings

    state = {"settings": HostSettings(allow_hotkeys=True, allow_clipboard_pull=True)}
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    ctrl = RemoteSessionController(
        backend,
        store,
        settings_provider=lambda: state["settings"],
    )
    ctrl.attach_session("s1", "Xiaomi 14", client_version="1.1.1")
    assert ctrl.connected_client_version == "1.1.1"
    assert "hotkey" in ctrl.capabilities
    assert "clipboard_pull" in ctrl.capabilities

    # Draft lock display reflects current locked foreground window
    assert ctrl.draft_locked_display is None
    ctrl.handle_message("s1", {"type": "draft_begin", "beginId": "b1", "seq": 1})
    assert ctrl.draft_locked_display == "Codex - VS Code (Code.exe)"
    ctrl.handle_message("s1", {"type": "draft_cancel", "seq": 2})
    assert ctrl.draft_locked_display is None

    # Whitelisted hotkey succeeds (including Tab & Shift+Tab); unknown hotkey rejected
    hk_ok = ctrl.handle_message("s1", {"type": "hotkey", "action": "undo", "seq": 3})
    assert hk_ok is not None and hk_ok["status"] == "ok"
    hk_tab = ctrl.handle_message("s1", {"type": "hotkey", "action": "tab", "seq": 4})
    assert hk_tab is not None and hk_tab["status"] == "ok"
    hk_stab = ctrl.handle_message("s1", {"type": "hotkey", "action": "shift_tab", "seq": 5})
    assert hk_stab is not None and hk_stab["status"] == "ok"
    assert backend.hotkey_calls == ["undo", "tab", "shift_tab"]

    hk_bad = ctrl.handle_message("s1", {"type": "hotkey", "action": "alt_f4", "seq": 6})
    assert hk_bad is not None and hk_bad["status"] == "unsupported"
    assert backend.hotkey_calls == ["undo", "tab", "shift_tab"]

    # Clipboard pull returns plain text
    backend.clipboard_pull_result = ("ok", "Traceback: ValueError", False)
    cp_ok = ctrl.handle_message("s1", {"type": "clipboard_pull", "requestId": "c1", "seq": 7})
    assert cp_ok is not None and cp_ok["status"] == "ok"
    assert cp_ok["text"] == "Traceback: ValueError"

    # Disabling host capabilities immediately blocks both
    state["settings"] = HostSettings(allow_hotkeys=False, allow_clipboard_pull=False)
    assert "hotkey" not in ctrl.capabilities
    assert "clipboard_pull" not in ctrl.capabilities
    hk_off = ctrl.handle_message("s1", {"type": "hotkey", "action": "esc", "seq": 8})
    assert hk_off is not None and hk_off["status"] == "disabled"
    cp_off = ctrl.handle_message("s1", {"type": "clipboard_pull", "requestId": "c2", "seq": 9})
    assert cp_off is not None and cp_off["status"] == "disabled"

    # Pausing host also blocks both
    state["settings"] = HostSettings(allow_hotkeys=True, allow_clipboard_pull=True)
    ctrl.set_paused(True)
    hk_paused = ctrl.handle_message("s1", {"type": "hotkey", "action": "esc", "seq": 10})
    assert hk_paused is not None and hk_paused["status"] == "paused"
    cp_paused = ctrl.handle_message("s1", {"type": "clipboard_pull", "requestId": "c3", "seq": 11})
    assert cp_paused is not None and cp_paused["status"] == "paused"
