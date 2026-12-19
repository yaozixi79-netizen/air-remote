"""Unit tests for Win32 structs, pairing store, event coalescing, and session invariants."""

from __future__ import annotations

import ctypes
import sys
from pathlib import Path

from air_remote.protocol import (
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
        if self.foreground.is_password:
            return SubmitOutcome("password_field", "密码框拒绝写入")
        if expected_hwnd is not None and self.foreground.hwnd != expected_hwnd:
            return SubmitOutcome("window_changed", "窗口已切换")
        self.submit_calls.append((text, expected_hwnd, submit_mode))
        return SubmitOutcome("sent", "已发送")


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


def test_pairing_pin_one_time_expiry_and_unpair(tmp_path: Path) -> None:
    clock = FakeClock(500.0)
    store = PairingStore(storage_path=tmp_path / "paired.json", clock=clock)

    pin_obj = store.generate_pin(ttl_seconds=60.0)
    assert len(pin_obj.pin) == 4

    # Wrong PIN rejected
    assert store.verify_and_consume_pin("9999" if pin_obj.pin != "9999" else "0000", "P50") is None

    # Valid PIN succeeds and is consumed immediately
    paired = store.verify_and_consume_pin(pin_obj.pin, "Huawei P50 Pro")
    assert paired is not None
    assert store.verify_token(paired.token) == paired
    assert store.verify_and_consume_pin(pin_obj.pin, "Replay") is None

    # Reload from disk preserves token
    reloaded = PairingStore(storage_path=tmp_path / "paired.json", clock=clock)
    assert reloaded.verify_token(paired.token) is not None

    # Expired PIN rejected
    pin2 = store.generate_pin(ttl_seconds=30.0)
    clock.advance(31.0)
    assert store.verify_and_consume_pin(pin2.pin, "Late") is None

    # Unpair invalidates token
    store.unpair()
    assert store.verify_token(paired.token) is None


def test_watchdog_releases_held_buttons_and_drops_old_session(tmp_path: Path) -> None:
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

    # Pausing releases drag and ignores moves
    ctrl.handle_message("s1", {"type": "btn", "button": "left", "action": "down", "seq": 11})
    ctrl.set_paused(True)
    assert backend.events[-1] == ("btn", "left", False)
    ctrl.handle_message("s1", {"type": "move", "dx": 20, "dy": 20, "seq": 12})
    assert backend.events[-1] == ("btn", "left", False)


def test_draft_submit_idempotency_window_change_and_password_guard(tmp_path: Path) -> None:
    clock = FakeClock(1.0)
    backend = FakeInputBackend()
    store = PairingStore(storage_path=tmp_path / "paired.json")
    ctrl = RemoteSessionController(backend, store, mono_clock=clock)
    ctrl.attach_session("s1", "P50")

    # Holding left button when opening draft should auto-release it
    ctrl.handle_message("s1", {"type": "btn", "button": "left", "action": "down", "seq": 1})
    target_resp = ctrl.handle_message("s1", {"type": "draft_begin", "seq": 2})
    assert backend.events[-1] == ("btn", "left", False)
    assert target_resp is not None and target_resp["hwnd"] == 101

    # Switch to Notepad before confirming -> blocked!
    backend.foreground = WindowTarget(hwnd=202, title="记事本", process_name="notepad.exe")
    r_changed = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_1",
            "text": "先跑测试，暂时别改代码",
            "submitMode": "enter",
            "seq": 3,
        },
    )
    assert r_changed is not None and r_changed["status"] == "window_changed"
    assert len(backend.submit_calls) == 0

    # Switch back to Codex and confirm with new requestId -> succeeds once
    backend.foreground = WindowTarget(hwnd=101, title="Codex - VS Code", process_name="Code.exe")
    multiline = "第一行中文，English & emoji 🚀\n第二行不提前提交"
    r_ok = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_2",
            "text": multiline,
            "submitMode": "enter",
            "seq": 4,
        },
    )
    assert r_ok is not None and r_ok["status"] == "sent"
    assert backend.submit_calls == [(multiline, 101, "enter")]

    # Replay same requestId -> idempotent, does NOT submit twice
    r_dup = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_2",
            "text": multiline,
            "submitMode": "enter",
            "seq": 5,
        },
    )
    assert r_dup is not None and r_dup["status"] == "sent"
    assert len(backend.submit_calls) == 1

    # Password field blocked
    backend.foreground = WindowTarget(
        hwnd=303, title="登录", process_name="chrome.exe", is_password=True
    )
    ctrl.handle_message("s1", {"type": "draft_begin", "seq": 6})
    r_pw = ctrl.handle_message(
        "s1",
        {
            "type": "text_submit",
            "requestId": "req_3",
            "text": "secret",
            "submitMode": "enter",
            "seq": 7,
        },
    )
    assert r_pw is not None and r_pw["status"] == "password_field"
    assert len(backend.submit_calls) == 1
