"""Unit tests for Win32InputBackend SendInput verification, modifier release, and clipboard protection."""

from __future__ import annotations

from typing import Callable

import pytest

from air_remote.win_input import (
    CF_BITMAP,
    CF_DIB,
    CF_HDROP,
    CF_LOCALE,
    CF_TEXT,
    CF_UNICODETEXT,
    INPUT,
    INPUT_KEYBOARD,
    KEYEVENTF_KEYUP,
    VK_CONTROL,
    VK_ESCAPE,
    VK_RETURN,
    VK_SHIFT,
    VK_TAB,
    VK_V,
    VK_Z,
    Win32InputBackend,
    WindowTarget,
)


class FakeWin32Ops:
    """In-memory simulation of Win32 clipboard + SendInput primitives (zero OS interaction)."""

    def __init__(self) -> None:
        self.owner_hwnd: int = 9001
        self.opened_with_hwnds: list[int] = []
        self.clipboard_open: bool = False
        self.empty_calls: int = 0
        self.formats: list[int] = []
        self.format_names: dict[int, str] = {}
        self.clip_text: str | None = None
        self.transient_mark_calls: int = 0
        self.transient_marked_during_texts: list[str | None] = []
        self.seq: int = 10
        self.foreground = WindowTarget(hwnd=101, title="Codex", process_name="Code.exe")

        self.fail_set_text: bool = False
        self.fail_read_text: bool = False
        self.corrupt_readback: bool = False
        self._set_text_calls: int = 0
        self.send_batches: list[list[tuple[int, bool]]] = []
        self.send_return_overrides: list[int | Exception] = []
        self.on_send_hook: Callable[[int, list[INPUT]], None] | None = None
        self.on_after_borrow_hook: Callable[[], None] | None = None
        self._send_call_idx: int = 0

    def set_plain_text(self, text: str) -> None:
        self.formats = [CF_UNICODETEXT, CF_LOCALE, CF_TEXT]
        self.format_names = {}
        self.clip_text = text
        self.seq += 1

    def set_empty(self) -> None:
        self.formats = []
        self.format_names = {}
        self.clip_text = None
        self.seq += 1

    def ensure_clipboard_owner_hwnd(self) -> int:
        return self.owner_hwnd

    def open_clipboard(self, owner_hwnd: int) -> bool:
        self.opened_with_hwnds.append(owner_hwnd)
        if owner_hwnd <= 0 or self.clipboard_open:
            return False
        self.clipboard_open = True
        return True

    def close_clipboard(self) -> bool:
        self.clipboard_open = False
        if self.on_after_borrow_hook is not None:
            hook = self.on_after_borrow_hook
            self.on_after_borrow_hook = None
            hook()
        return True

    def empty_clipboard(self) -> bool:
        assert self.clipboard_open
        self.empty_calls += 1
        self.formats = []
        self.format_names = {}
        self.clip_text = None
        self.seq += 1
        return True

    def enum_clipboard_formats(self) -> list[int]:
        assert self.clipboard_open
        return list(self.formats)

    def get_clipboard_format_name(self, fmt: int) -> str:
        return self.format_names.get(fmt, "")

    def get_clipboard_sequence_number(self) -> int:
        return self.seq

    def get_clipboard_text_unlocked(self) -> str | None:
        assert self.clipboard_open
        if self.fail_read_text or CF_UNICODETEXT not in self.formats:
            return None
        if self.corrupt_readback and self._set_text_calls == 1:
            return "CORRUPTED"
        return self.clip_text

    def set_clipboard_text_unlocked(self, text: str) -> bool:
        assert self.clipboard_open
        self.empty_calls += 1
        self.formats = []
        self.format_names = {}
        self.clip_text = None
        self.seq += 1
        if self.fail_set_text:
            self.fail_set_text = False
            return False
        self._set_text_calls += 1
        self.formats = [CF_UNICODETEXT, CF_LOCALE, CF_TEXT]
        self.clip_text = text
        self.seq += 1
        return True

    def mark_clipboard_transient_unlocked(self) -> None:
        assert self.clipboard_open
        self.transient_mark_calls += 1
        self.transient_marked_during_texts.append(self.clip_text)
        self.seq += 1

    def map_virtual_key(self, vk: int) -> int:
        return vk

    def send_inputs(self, items: list[INPUT]) -> int:
        batch = [
            (int(it.ki.wVk), bool(it.ki.dwFlags & KEYEVENTF_KEYUP))
            for it in items
            if it.type == INPUT_KEYBOARD
        ]
        self.send_batches.append(batch)
        idx = self._send_call_idx
        self._send_call_idx += 1
        if self.on_send_hook is not None:
            self.on_send_hook(idx, items)
        if idx < len(self.send_return_overrides):
            override = self.send_return_overrides[idx]
            if isinstance(override, Exception):
                raise override
            return override
        return len(items)

    def get_foreground_target(self) -> WindowTarget:
        return self.foreground


def _make_backend(ops: FakeWin32Ops) -> Win32InputBackend:
    return Win32InputBackend(ops=ops, sleeper=lambda _: None)


def test_clipboard_restores_empty_and_plain_text_with_valid_owner() -> None:
    # 1. Empty clipboard must return to empty after paste
    ops = FakeWin32Ops()
    ops.set_empty()
    backend = _make_backend(ops)

    outcome = backend.paste_and_submit("hello world", expected_hwnd=101, submit_mode="enter")
    assert outcome.status == "sent"
    assert ops.formats == []
    assert ops.clip_text is None
    assert ops.opened_with_hwnds and all(h == 9001 for h in ops.opened_with_hwnds)

    # 2. Plain text clipboard restored losslessly
    ops2 = FakeWin32Ops()
    ops2.set_plain_text("keep my original text")
    backend2 = _make_backend(ops2)

    outcome2 = backend2.paste_and_submit("pasted text", expected_hwnd=101, submit_mode="paste_only")
    assert outcome2.status == "sent"
    assert ops2.clip_text == "keep my original text"
    assert all(h == 9001 for h in ops2.opened_with_hwnds)


def test_clipboard_refuses_image_file_and_rich_text_without_modifying() -> None:
    cases = [
        ([CF_DIB, CF_BITMAP], {}, "图片"),
        ([CF_UNICODETEXT, 0xC100], {0xC100: "PNG"}, "图片"),
        ([CF_HDROP], {}, "文件"),
        ([CF_UNICODETEXT, 0xC200], {0xC200: "HTML Format"}, "富文本"),
        ([CF_UNICODETEXT, 0xC201], {0xC201: "Rich Text Format"}, "富文本"),
    ]
    for fmts, names, expected_word in cases:
        ops = FakeWin32Ops()
        ops.formats = list(fmts)
        ops.format_names = dict(names)
        ops.clip_text = "rich"
        backend = _make_backend(ops)

        outcome = backend.paste_and_submit("new text", expected_hwnd=101, submit_mode="enter")
        assert outcome.status == "clipboard_protected"
        assert expected_word in outcome.message
        assert ops.empty_calls == 0
        assert ops.formats == fmts
        assert ops.send_batches == []


def test_clipboard_rejects_invalid_owner_hwnd() -> None:
    ops = FakeWin32Ops()
    ops.owner_hwnd = 0
    ops.set_plain_text("safe")
    backend = _make_backend(ops)

    outcome = backend.paste_and_submit("text", expected_hwnd=101, submit_mode="enter")
    assert outcome.status == "clipboard_error"
    assert ops.opened_with_hwnds == []
    assert ops.clip_text == "safe"


def test_clipboard_does_not_overwrite_user_copy_during_borrow() -> None:
    ops = FakeWin32Ops()
    ops.set_plain_text("old clip")
    backend = _make_backend(ops)

    # Simulate user copying brand-new text right after Ctrl+V is injected
    def _simulate_user_copy(call_idx: int, _items: list[INPUT]) -> None:
        if call_idx == 0:
            ops.set_plain_text("USER NEW COPY")

    ops.on_send_hook = _simulate_user_copy
    outcome = backend.paste_and_submit("pasted draft", expected_hwnd=101, submit_mode="enter")
    assert outcome.status == "clipboard_error"
    assert len(ops.send_batches) == 1
    assert all(vk != VK_RETURN for batch in ops.send_batches for vk, _ in batch)
    assert ops.clip_text == "USER NEW COPY"


def test_clipboard_change_before_paste_aborts_without_sending_keys() -> None:
    ops = FakeWin32Ops()
    ops.set_plain_text("orig")
    backend = _make_backend(ops)

    # Simulate user copying new text after clipboard borrow completes, before Ctrl+V
    def _copy_new_text() -> None:
        ops.set_plain_text("USER NEW COPY BEFORE PASTE")

    ops.on_after_borrow_hook = _copy_new_text
    outcome = backend.paste_and_submit("draft", expected_hwnd=101, submit_mode="enter")
    assert outcome.status == "clipboard_error"
    assert ops.send_batches == []
    assert ops.clip_text == "USER NEW COPY BEFORE PASTE"
    assert len(ops.opened_with_hwnds) == 1


def test_clipboard_write_failure_and_exception_recovery() -> None:
    # 1. SetClipboardData failure recovers original text and never sends keys
    ops = FakeWin32Ops()
    ops.set_plain_text("original before fail")
    ops.fail_set_text = True
    backend = _make_backend(ops)

    outcome = backend.paste_and_submit("draft", expected_hwnd=101, submit_mode="enter")
    assert outcome.status == "clipboard_error"
    assert ops.clip_text == "original before fail"
    assert ops.send_batches == []

    # 2. Read-back verification failure recovers original text
    ops2 = FakeWin32Ops()
    ops2.set_plain_text("original before corrupt")
    ops2.corrupt_readback = True
    backend2 = _make_backend(ops2)

    outcome2 = backend2.paste_and_submit("draft", expected_hwnd=101, submit_mode="enter")
    assert outcome2.status == "clipboard_error"
    ops2.corrupt_readback = False
    assert ops2.clip_text == "original before corrupt"
    assert ops2.send_batches == []

    # 3. Unexpected exception during SendInput still restores original clipboard
    ops3 = FakeWin32Ops()
    ops3.set_plain_text("original before crash")
    ops3.send_return_overrides = [RuntimeError("boom")]
    backend3 = _make_backend(ops3)

    with pytest.raises(RuntimeError, match="boom"):
        backend3.paste_and_submit("draft", expected_hwnd=101, submit_mode="enter")
    assert ops3.clip_text == "original before crash"


def test_clipboard_unreadable_original_backup_aborts_without_modifying() -> None:
    ops = FakeWin32Ops()
    ops.set_plain_text("original unreadable")
    seq_before = ops.seq
    ops.fail_read_text = True
    backend = _make_backend(ops)

    outcome = backend.paste_and_submit("draft", expected_hwnd=101, submit_mode="enter")
    assert outcome.status == "clipboard_error"
    assert ops.empty_calls == 0
    assert ops.seq == seq_before
    assert ops.clip_text == "original unreadable"
    assert ops.formats == [CF_UNICODETEXT, CF_LOCALE, CF_TEXT]
    assert ops.send_batches == []


def test_window_switch_before_paste_aborts_without_sending_ctrl_v() -> None:
    ops = FakeWin32Ops()
    ops.set_plain_text("orig")
    backend = _make_backend(ops)

    # Window changes right after clipboard borrow completes, before Ctrl+V
    def _switch_window() -> None:
        ops.foreground = WindowTarget(hwnd=202, title="Other", process_name="other.exe")

    ops.on_after_borrow_hook = _switch_window
    outcome = backend.paste_and_submit("draft", expected_hwnd=101, submit_mode="enter")
    assert outcome.status == "window_changed"
    assert ops.send_batches == []
    assert ops.clip_text == "orig"

    # Also missing/non-positive expected_hwnd never pastes
    ops2 = FakeWin32Ops()
    ops2.set_plain_text("orig")
    backend2 = _make_backend(ops2)
    assert backend2.paste_and_submit("draft", expected_hwnd=None).status == "no_target"
    assert backend2.paste_and_submit("draft", expected_hwnd=0).status == "no_target"
    assert ops2.send_batches == []


def test_send_input_zero_and_partial_ctrl_v_aborts_submit_and_releases_modifiers() -> None:
    # 1. Zero insertion on Ctrl+V -> input_failed, no Enter sent
    ops0 = FakeWin32Ops()
    ops0.set_plain_text("orig")
    ops0.send_return_overrides = [0]
    res0 = _make_backend(ops0).paste_and_submit("draft", expected_hwnd=101, submit_mode="enter")
    assert res0.status == "input_failed"
    assert len(ops0.send_batches) == 1
    assert ops0.clip_text == "orig"

    # 2. Partial insertion (2 of 4: Ctrl down + V down) -> releases V up + Ctrl up, no Enter sent
    ops2 = FakeWin32Ops()
    ops2.set_plain_text("orig")
    ops2.send_return_overrides = [2, 2]
    res2 = _make_backend(ops2).paste_and_submit("draft", expected_hwnd=101, submit_mode="ctrl_enter")
    assert res2.status == "input_partial"
    assert len(ops2.send_batches) == 2
    assert ops2.send_batches[1] == [(VK_V, True), (VK_CONTROL, True)]
    assert ops2.clip_text == "orig"

    # 3. Partial insertion (1 of 4: Ctrl down only) -> releases Ctrl up only
    ops1 = FakeWin32Ops()
    ops1.set_empty()
    ops1.send_return_overrides = [1, 1]
    res1 = _make_backend(ops1).paste_and_submit("draft", expected_hwnd=101, submit_mode="enter")
    assert res1.status == "input_partial"
    assert ops1.send_batches[1] == [(VK_CONTROL, True)]
    assert ops1.formats == []


def test_send_input_zero_and_partial_enter_and_ctrl_enter() -> None:
    # 1. Enter zero insertion
    ops_e0 = FakeWin32Ops()
    ops_e0.set_empty()
    ops_e0.send_return_overrides = [4, 0]
    res_e0 = _make_backend(ops_e0).paste_and_submit("draft", expected_hwnd=101, submit_mode="enter")
    assert res_e0.status == "submit_failed"
    assert len(ops_e0.send_batches) == 2

    # 2. Enter partial insertion (1 of 2: Return down) -> releases Return up
    ops_e1 = FakeWin32Ops()
    ops_e1.set_empty()
    ops_e1.send_return_overrides = [4, 1, 1]
    res_e1 = _make_backend(ops_e1).paste_and_submit("draft", expected_hwnd=101, submit_mode="enter")
    assert res_e1.status == "submit_partial"
    assert ops_e1.send_batches[2] == [(VK_RETURN, True)]

    # 3. Ctrl+Enter partial insertion (2 of 4: Ctrl down + Return down) -> releases Return up + Ctrl up
    ops_ce = FakeWin32Ops()
    ops_ce.set_plain_text("keep")
    ops_ce.send_return_overrides = [4, 2, 2]
    res_ce = _make_backend(ops_ce).paste_and_submit("draft", expected_hwnd=101, submit_mode="ctrl_enter")
    assert res_ce.status == "submit_partial"
    assert ops_ce.send_batches[2] == [(VK_RETURN, True), (VK_CONTROL, True)]
    assert ops_ce.clip_text == "keep"


def test_clipboard_marks_transient_only_during_borrow_not_restore() -> None:
    ops = FakeWin32Ops()
    ops.set_plain_text("original plain text")
    backend = _make_backend(ops)

    res = backend.paste_and_submit("temporary draft", expected_hwnd=101, submit_mode="paste_only")
    assert res.status == "sent"
    assert ops.transient_mark_calls == 1
    assert ops.transient_marked_during_texts == ["temporary draft"]
    assert ops.clip_text == "original plain text"


def test_send_hotkey_whitelist_and_partial_modifier_release() -> None:
    ops = FakeWin32Ops()
    backend = _make_backend(ops)

    # Single key Esc
    res_esc = backend.send_hotkey("esc")
    assert res_esc.status == "ok"
    assert ops.send_batches[-1] == [(VK_ESCAPE, False), (VK_ESCAPE, True)]

    # Combo Ctrl+Z partial insertion (2 of 4: Ctrl down + Z down) -> releases Z up + Ctrl up
    ops_partial = FakeWin32Ops()
    ops_partial.send_return_overrides = [2, 2]
    res_undo = _make_backend(ops_partial).send_hotkey("undo")
    assert res_undo.status == "input_partial"
    assert ops_partial.send_batches[1] == [(VK_Z, True), (VK_CONTROL, True)]

    # Single key Tab & Combo Shift+Tab (including partial modifier release of Shift)
    res_tab = backend.send_hotkey("tab")
    assert res_tab.status == "ok"
    assert ops.send_batches[-1] == [(VK_TAB, False), (VK_TAB, True)]

    ops_st = FakeWin32Ops()
    ops_st.send_return_overrides = [2, 2]
    res_st = _make_backend(ops_st).send_hotkey("shift_tab")
    assert res_st.status == "input_partial"
    assert ops_st.send_batches[1] == [(VK_TAB, True), (VK_SHIFT, True)]

    # Unsupported action rejected without calling SendInput
    ops_bad = FakeWin32Ops()
    res_bad = _make_backend(ops_bad).send_hotkey("win_r")
    assert res_bad.status == "unsupported"
    assert ops_bad.send_batches == []


def test_read_clipboard_plain_text_protects_non_text_and_truncates() -> None:
    ops = FakeWin32Ops()
    backend = _make_backend(ops)

    # Empty
    ops.set_empty()
    assert backend.read_clipboard_plain_text()[0] == "empty"

    # Protected image content -> rejected without modifying clipboard
    ops.formats = [CF_BITMAP, CF_DIB]
    ops.clip_text = None
    seq_before = ops.seq
    st, msg, trunc = backend.read_clipboard_plain_text()
    assert st == "protected"
    assert "图片" in msg
    assert trunc is False
    assert ops.seq == seq_before

    # Plain text + truncation
    ops.set_plain_text("abcdef123456")
    st2, text2, trunc2 = backend.read_clipboard_plain_text(max_length=6)
    assert st2 == "ok"
    assert text2 == "abcdef"
    assert trunc2 is True
    assert ops.clip_text == "abcdef123456"
