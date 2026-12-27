"""Session state machine, host identity, pairing store, event coalescing, and watchdog."""

from __future__ import annotations

import json
import os
import secrets
import time
from collections import OrderedDict
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable

from .settings import HostSettings
from .win_input import ALLOWED_HOTKEYS, InputBackend, WindowTarget

PROTOCOL_VERSION = 3
ALLOWED_BUTTONS = frozenset({"left", "right", "middle"})
ALLOWED_SUBMIT_MODES = frozenset({"enter", "ctrl_enter", "paste_only"})
MAX_TEXT_LENGTH = 20_000
MAX_IDEMPOTENCY_CACHE = 256


@dataclass(frozen=True)
class PairedDevice:
    device_id: str
    device_name: str
    token: str
    paired_at: float
    protocol_version: int = PROTOCOL_VERSION


@dataclass
class ActivePin:
    pin: str
    expires_at: float


@dataclass(frozen=True)
class PendingPairRequest:
    request_id: str
    device_name: str
    device_model: str
    remote_ip: str
    verify_code: str
    expires_at: float


@dataclass(frozen=True)
class LatchedDraftTarget:
    target_id: str
    session_id: str
    target: WindowTarget


def default_storage_path() -> Path:
    appdata = os.environ.get("APPDATA")
    if appdata:
        return Path(appdata) / "AirRemote" / "paired.json"
    return Path.home() / ".air_remote" / "paired.json"


class PairingStore:
    """Manages stable host ID, interactive approval requests, one-time PINs, and paired token."""

    def __init__(
        self,
        storage_path: Path | None = None,
        clock: Callable[[], float] = time.time,
    ) -> None:
        self._path = storage_path or default_storage_path()
        self._host_path = self._path.parent / "host.json"
        self._clock = clock
        self._active_pin: ActivePin | None = None
        self._pending_request: PendingPairRequest | None = None
        self._paired: PairedDevice | None = None
        self._legacy_credentials_cleared: bool = False
        self._host_id: str = self._load_or_create_host_id()
        self._load()

    @property
    def storage_dir(self) -> Path:
        return self._path.parent

    @property
    def host_id(self) -> str:
        return self._host_id

    @property
    def paired_device(self) -> PairedDevice | None:
        return self._paired

    @property
    def legacy_credentials_cleared(self) -> bool:
        return self._legacy_credentials_cleared

    @property
    def active_pin(self) -> ActivePin | None:
        if self._active_pin and self._clock() > self._active_pin.expires_at:
            self._active_pin = None
        return self._active_pin

    @property
    def pending_request(self) -> PendingPairRequest | None:
        if self._pending_request and self._clock() > self._pending_request.expires_at:
            self._pending_request = None
        return self._pending_request

    def pin_remaining_seconds(self) -> int:
        pin = self.active_pin
        if not pin:
            return 0
        return max(0, int(round(pin.expires_at - self._clock())))

    def generate_pin(self, ttl_seconds: float = 120.0) -> ActivePin:
        pin = f"{secrets.randbelow(10000):04d}"
        self._active_pin = ActivePin(pin=pin, expires_at=self._clock() + ttl_seconds)
        return self._active_pin

    def create_pending_request(
        self,
        device_name: str,
        device_model: str = "",
        remote_ip: str = "",
        ttl_seconds: float = 60.0,
    ) -> PendingPairRequest:
        safe_name = (device_name or "Android Phone").strip()[:64] or "Android Phone"
        safe_model = (device_model or "").strip()[:64]
        req = PendingPairRequest(
            request_id=secrets.token_hex(8),
            device_name=safe_name,
            device_model=safe_model,
            remote_ip=(remote_ip or "").strip()[:64],
            verify_code=f"{secrets.randbelow(10000):04d}",
            expires_at=self._clock() + ttl_seconds,
        )
        self._pending_request = req
        return req

    def approve_pending_request(self, request_id: str) -> PairedDevice | None:
        current = self.pending_request
        if current is None or not secrets.compare_digest(current.request_id, request_id):
            return None
        self._pending_request = None
        self._active_pin = None
        label = current.device_name
        if current.device_model and current.device_model.lower() not in label.lower():
            label = f"{label} ({current.device_model})"
        device = PairedDevice(
            device_id=secrets.token_hex(8),
            device_name=label[:64],
            token=secrets.token_urlsafe(32),
            paired_at=self._clock(),
            protocol_version=PROTOCOL_VERSION,
        )
        self._paired = device
        self._legacy_credentials_cleared = False
        self._save()
        return device

    def reject_pending_request(self, request_id: str) -> bool:
        current = self._pending_request
        if current is None:
            return False
        if not secrets.compare_digest(current.request_id, request_id):
            return False
        self._pending_request = None
        return True

    def verify_and_consume_pin(self, pin: str, device_name: str) -> PairedDevice | None:
        current = self.active_pin
        if current is None:
            return None
        pin_clean = str(pin).strip()
        if not secrets.compare_digest(pin_clean, current.pin):
            return None

        self._active_pin = None
        self._pending_request = None
        safe_name = (device_name or "Android Phone").strip()[:64] or "Android Phone"
        device = PairedDevice(
            device_id=secrets.token_hex(8),
            device_name=safe_name,
            token=secrets.token_urlsafe(32),
            paired_at=self._clock(),
            protocol_version=PROTOCOL_VERSION,
        )
        self._paired = device
        self._legacy_credentials_cleared = False
        self._save()
        return device

    def verify_token(self, token: str) -> PairedDevice | None:
        if not self._paired or not token:
            return None
        if self._paired.protocol_version != PROTOCOL_VERSION:
            return None
        if secrets.compare_digest(str(token), self._paired.token):
            return self._paired
        return None

    def unpair(self) -> None:
        self._paired = None
        self._active_pin = None
        self._pending_request = None
        try:
            if self._path.exists():
                self._path.unlink()
        except OSError:
            pass

    def _load_or_create_host_id(self) -> str:
        try:
            if self._host_path.exists():
                raw = json.loads(self._host_path.read_text(encoding="utf-8"))
                if isinstance(raw, dict) and raw.get("host_id"):
                    return str(raw["host_id"])
        except (OSError, ValueError, TypeError):
            pass

        new_id = secrets.token_hex(8)
        try:
            self._host_path.parent.mkdir(parents=True, exist_ok=True)
            self._host_path.write_text(
                json.dumps({"host_id": new_id}, indent=2),
                encoding="utf-8",
            )
        except OSError:
            pass
        return new_id

    def _load(self) -> None:
        if not self._path.exists():
            return
        try:
            raw = json.loads(self._path.read_text(encoding="utf-8"))
            if isinstance(raw, dict) and raw.get("token") and raw.get("device_id"):
                stored_proto = int(raw.get("protocol_version", 0))
                if stored_proto != PROTOCOL_VERSION:
                    # Invalidate legacy pre-v1.1.1 credentials so clients must re-pair over pinned WSS.
                    self._paired = None
                    self._legacy_credentials_cleared = True
                    try:
                        self._path.unlink()
                    except OSError:
                        pass
                    return
                self._paired = PairedDevice(
                    device_id=str(raw["device_id"]),
                    device_name=str(raw.get("device_name", "Android Phone")),
                    token=str(raw["token"]),
                    paired_at=float(raw.get("paired_at", 0.0)),
                    protocol_version=stored_proto,
                )
        except (OSError, ValueError, TypeError):
            self._paired = None

    def _save(self) -> None:
        if not self._paired:
            return
        try:
            self._path.parent.mkdir(parents=True, exist_ok=True)
            payload = {
                "protocol_version": self._paired.protocol_version,
                "device_id": self._paired.device_id,
                "device_name": self._paired.device_name,
                "token": self._paired.token,
                "paired_at": self._paired.paired_at,
            }
            self._path.write_text(
                json.dumps(payload, ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
        except OSError:
            pass


def coalesce_events(events: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Coalesce only adjacent 'move' events without ever reordering across buttons/submits."""
    result: list[dict[str, Any]] = []
    for ev in events:
        if (
            ev.get("type") == "move"
            and result
            and result[-1].get("type") == "move"
        ):
            prev = result[-1]
            result[-1] = {
                "type": "move",
                "dx": _clamp_int(int(prev.get("dx", 0)) + int(ev.get("dx", 0)), -800, 800),
                "dy": _clamp_int(int(prev.get("dy", 0)) + int(ev.get("dy", 0)), -800, 800),
            }
        else:
            result.append(ev)
    return result


def _clamp_int(value: int, low: int, high: int) -> int:
    return max(low, min(high, value))


class RemoteSessionController:
    """Handles authenticated remote-control commands with safety invariants."""

    def __init__(
        self,
        backend: InputBackend,
        pairing_store: PairingStore,
        mono_clock: Callable[[], float] = time.monotonic,
        watchdog_timeout_s: float = 1.0,
        on_state_change: Callable[[], None] | None = None,
        settings_provider: Callable[[], HostSettings] | None = None,
    ) -> None:
        self._backend = backend
        self._pairing = pairing_store
        self._mono = mono_clock
        self._watchdog_timeout_s = watchdog_timeout_s
        self._on_state_change = on_state_change
        self._settings_provider = settings_provider

        self.paused: bool = False
        self.active_session_id: str | None = None
        self.connected_device_name: str | None = None
        self.connected_client_version: str = ""
        self._last_seq: int = -1
        self._last_activity_mono: float = 0.0
        self._pressed_buttons: set[str] = set()
        self._latched_target: LatchedDraftTarget | None = None
        self._latched_invalid_reason: str | None = None
        self._processed_requests: OrderedDict[str, dict[str, Any]] = OrderedDict()

    def _get_settings(self) -> HostSettings:
        if self._settings_provider is not None:
            return self._settings_provider()
        return HostSettings()

    @property
    def capabilities(self) -> list[str]:
        settings = self._get_settings()
        caps = ["host_state_push"]
        if settings.allow_hotkeys:
            caps.append("hotkey")
        if settings.allow_clipboard_pull:
            caps.append("clipboard_pull")
        return caps

    @property
    def draft_locked_display(self) -> str | None:
        if self._latched_target is None:
            return None
        return self._latched_target.target.display_label()

    @property
    def pressed_buttons(self) -> frozenset[str]:
        return frozenset(self._pressed_buttons)

    @property
    def latched_target(self) -> WindowTarget | None:
        return self._latched_target.target if self._latched_target is not None else None

    @property
    def latched_target_id(self) -> str | None:
        return self._latched_target.target_id if self._latched_target is not None else None

    def _clear_latched_target(self, reason: str | None = None) -> None:
        self._latched_target = None
        self._latched_invalid_reason = reason

    def _notify(self) -> None:
        if self._on_state_change:
            self._on_state_change()

    def attach_session(
        self,
        session_id: str,
        device_name: str,
        client_version: str = "",
    ) -> None:
        self.release_all_buttons()
        self.active_session_id = session_id
        self.connected_device_name = device_name
        self.connected_client_version = (client_version or "").strip()[:32]
        self._last_seq = -1
        self._clear_latched_target()
        self._last_activity_mono = self._mono()
        self._notify()

    def detach_session(self, session_id: str) -> None:
        if self.active_session_id != session_id:
            return
        self.release_all_buttons()
        self.active_session_id = None
        self.connected_device_name = None
        self.connected_client_version = ""
        self._clear_latched_target()
        self._notify()

    def unpair_and_disconnect(self) -> None:
        self._pairing.unpair()
        self.release_all_buttons()
        self.active_session_id = None
        self.connected_device_name = None
        self.connected_client_version = ""
        self._clear_latched_target()
        self._notify()

    def set_paused(self, paused: bool) -> None:
        self.paused = paused
        if paused:
            self.release_all_buttons()
            self._clear_latched_target()
        self._notify()

    def release_all_buttons(self) -> None:
        for btn in list(self._pressed_buttons):
            self._backend.mouse_button(btn, False)
        self._pressed_buttons.clear()

    def check_watchdog(self) -> bool:
        """Return True if active session timed out and was forcibly detached."""
        if self.active_session_id is None:
            return False
        if (self._mono() - self._last_activity_mono) > self._watchdog_timeout_s:
            self.release_all_buttons()
            self.active_session_id = None
            self.connected_device_name = None
            self.connected_client_version = ""
            self._clear_latched_target()
            self._notify()
            return True
        return False

    def handle_message(self, session_id: str, msg: dict[str, Any]) -> dict[str, Any] | None:
        if self.active_session_id is None or session_id != self.active_session_id:
            return {"type": "error", "code": "SESSION_INACTIVE", "message": "会话已失效，请重新连接。"}

        msg_type = msg.get("type")
        if not isinstance(msg_type, str):
            return {"type": "error", "code": "INVALID_MESSAGE", "message": "消息格式无效。"}

        if "seq" in msg:
            try:
                seq = int(msg["seq"])
            except (TypeError, ValueError):
                return {"type": "error", "code": "INVALID_SEQ", "message": "序号无效。"}
            if seq <= self._last_seq:
                return None
            self._last_seq = seq

        self._last_activity_mono = self._mono()

        if msg_type == "ping":
            return {
                "type": "pong",
                "paused": self.paused,
                "ts": msg.get("ts"),
            }

        if msg_type == "release_all":
            self.release_all_buttons()
            return None

        if self.paused:
            if msg_type == "draft_begin":
                self._clear_latched_target()
                return {
                    "type": "error",
                    "code": "PAUSED",
                    "beginId": str(msg.get("beginId", "")),
                    "message": "电脑端已暂停遥控，请在桌面软件恢复后再试。",
                }
            if msg_type == "text_submit":
                req_id = str(msg.get("requestId", "")).strip()
                if req_id and req_id in self._processed_requests:
                    return self._processed_requests[req_id]
                return {
                    "type": "text_result",
                    "requestId": req_id,
                    "status": "paused",
                    "message": "电脑端已暂停遥控，请在桌面软件恢复后再试。",
                }
            if msg_type == "hotkey":
                return {
                    "type": "hotkey_result",
                    "action": str(msg.get("action", "")).strip().lower(),
                    "status": "paused",
                    "message": "电脑端已暂停遥控，请在桌面软件恢复后再试。",
                }
            if msg_type == "clipboard_pull":
                return {
                    "type": "clipboard_data",
                    "requestId": str(msg.get("requestId", "")).strip(),
                    "status": "paused",
                    "text": "",
                    "truncated": False,
                    "message": "电脑端已暂停遥控，请在桌面软件恢复后再试。",
                }
            return None

        if msg_type == "move":
            self._apply_move(msg)
            return None

        if msg_type == "btn":
            self._apply_btn(msg)
            return None

        if msg_type == "scroll":
            self._apply_scroll(msg)
            return None

        if msg_type == "batch":
            events = msg.get("events")
            if isinstance(events, list):
                for ev in coalesce_events([e for e in events if isinstance(e, dict)]):
                    ev_type = ev.get("type")
                    if ev_type == "move":
                        self._apply_move(ev)
                    elif ev_type == "btn":
                        self._apply_btn(ev)
                    elif ev_type == "scroll":
                        self._apply_scroll(ev)
            return None

        if msg_type == "draft_begin":
            self.release_all_buttons()
            begin_id = str(msg.get("beginId", "")).strip()
            target = self._backend.get_foreground_target()
            if target.hwnd <= 0:
                self._clear_latched_target(reason="no_target")
                self._notify()
                return {
                    "type": "draft_target",
                    "targetId": "",
                    "beginId": begin_id,
                    "sessionId": session_id,
                    "hwnd": target.hwnd,
                    "title": target.title,
                    "processName": target.process_name,
                    "display": "未检测到有效前台窗口",
                    "isPassword": False,
                    "valid": False,
                }
            if target.is_password:
                self._clear_latched_target(reason="password_field")
                self._notify()
                return {
                    "type": "draft_target",
                    "targetId": "",
                    "beginId": begin_id,
                    "sessionId": session_id,
                    "hwnd": target.hwnd,
                    "title": target.title,
                    "processName": target.process_name,
                    "display": target.display_label(),
                    "isPassword": True,
                    "valid": False,
                }

            target_id = f"tgt_{secrets.token_hex(8)}"
            self._latched_target = LatchedDraftTarget(
                target_id=target_id,
                session_id=session_id,
                target=target,
            )
            self._latched_invalid_reason = None
            self._notify()
            return {
                "type": "draft_target",
                "targetId": target_id,
                "beginId": begin_id,
                "sessionId": session_id,
                "hwnd": target.hwnd,
                "title": target.title,
                "processName": target.process_name,
                "display": target.display_label(),
                "isPassword": False,
                "valid": True,
            }

        if msg_type == "draft_cancel":
            self._clear_latched_target()
            self._notify()
            return {"type": "draft_cancelled"}

        if msg_type == "hotkey":
            action = str(msg.get("action", "")).strip().lower()
            if not self._get_settings().allow_hotkeys:
                return {
                    "type": "hotkey_result",
                    "action": action,
                    "status": "disabled",
                    "message": "电脑端设置已关闭快捷按键功能。",
                }
            if action not in ALLOWED_HOTKEYS:
                return {
                    "type": "hotkey_result",
                    "action": action,
                    "status": "unsupported",
                    "message": f"不支持的快捷按键：{action}",
                }
            self.release_all_buttons()
            outcome = self._backend.send_hotkey(action)
            return {
                "type": "hotkey_result",
                "action": action,
                "status": outcome.status,
                "message": outcome.message,
            }

        if msg_type == "clipboard_pull":
            req_id = str(msg.get("requestId", "")).strip()
            if not self._get_settings().allow_clipboard_pull:
                return {
                    "type": "clipboard_data",
                    "requestId": req_id,
                    "status": "disabled",
                    "text": "",
                    "truncated": False,
                    "message": "电脑端设置已关闭剪贴板拉取功能。",
                }
            status, payload, truncated = self._backend.read_clipboard_plain_text(MAX_TEXT_LENGTH)
            if status == "ok":
                msg_text = (
                    f"已拉取电脑剪贴板（内容较长，已截取前 {MAX_TEXT_LENGTH} 字符）。"
                    if truncated
                    else "已拉取电脑剪贴板纯文本。"
                )
                return {
                    "type": "clipboard_data",
                    "requestId": req_id,
                    "status": "ok",
                    "text": payload,
                    "truncated": truncated,
                    "message": msg_text,
                }
            return {
                "type": "clipboard_data",
                "requestId": req_id,
                "status": status,
                "text": "",
                "truncated": False,
                "message": payload,
            }

        if msg_type == "text_submit":
            return self._handle_text_submit(session_id, msg)

        return {"type": "error", "code": "UNKNOWN_TYPE", "message": f"不支持的消息类型: {msg_type}"}

    def _apply_move(self, msg: dict[str, Any]) -> None:
        try:
            dx = _clamp_int(int(round(float(msg.get("dx", 0)))), -800, 800)
            dy = _clamp_int(int(round(float(msg.get("dy", 0)))), -800, 800)
        except (TypeError, ValueError):
            return
        if dx != 0 or dy != 0:
            self._backend.move_mouse_relative(dx, dy)

    def _apply_btn(self, msg: dict[str, Any]) -> None:
        button = msg.get("button")
        action = msg.get("action")
        if button not in ALLOWED_BUTTONS or action not in ("down", "up"):
            return
        if action == "down":
            if button in self._pressed_buttons:
                return
            self._pressed_buttons.add(button)
            self._backend.mouse_button(button, True)
        else:
            if button not in self._pressed_buttons:
                return
            self._pressed_buttons.remove(button)
            self._backend.mouse_button(button, False)

    def _apply_scroll(self, msg: dict[str, Any]) -> None:
        try:
            delta = _clamp_int(int(round(float(msg.get("delta", 0)))), -1200, 1200)
        except (TypeError, ValueError):
            return
        if delta != 0:
            self._backend.mouse_wheel(delta)

    def _handle_text_submit(self, session_id: str, msg: dict[str, Any]) -> dict[str, Any]:
        request_id = str(msg.get("requestId", "")).strip()
        if not request_id:
            return {
                "type": "text_result",
                "requestId": "",
                "status": "invalid_request",
                "message": "缺少请求编号。",
            }

        # Idempotency check runs before target-lock checks so replayed requestIds
        # always return the original outcome without executing a second paste.
        if request_id in self._processed_requests:
            return self._processed_requests[request_id]

        text = msg.get("text")
        if not isinstance(text, str) or not text.strip():
            return {
                "type": "text_result",
                "requestId": request_id,
                "status": "empty_text",
                "message": "草稿为空，未发送。",
            }
        if len(text) > MAX_TEXT_LENGTH:
            return {
                "type": "text_result",
                "requestId": request_id,
                "status": "too_long",
                "message": f"文本长度超过上限 ({MAX_TEXT_LENGTH} 字符)。",
            }

        latched = self._latched_target
        if latched is None:
            if self._latched_invalid_reason == "password_field":
                resp = {
                    "type": "text_result",
                    "requestId": request_id,
                    "status": "password_field",
                    "message": "目标窗口为密码输入框，已禁止发送，请切换普通输入框后刷新目标。",
                }
            else:
                resp = {
                    "type": "text_result",
                    "requestId": request_id,
                    "status": "no_target",
                    "message": "未锁定有效目标窗口，请先刷新目标窗口后再发送。",
                }
            self._remember_request(request_id, resp)
            return resp

        if latched.session_id != session_id or latched.target.hwnd <= 0 or latched.target.is_password:
            self._clear_latched_target()
            resp = {
                "type": "text_result",
                "requestId": request_id,
                "status": "no_target",
                "message": "目标锁定已失效，请重新刷新目标窗口。",
            }
            self._remember_request(request_id, resp)
            return resp

        req_target_id = str(msg.get("targetId", "")).strip()
        if not req_target_id or not secrets.compare_digest(req_target_id, latched.target_id):
            resp = {
                "type": "text_result",
                "requestId": request_id,
                "status": "target_mismatch",
                "message": "目标窗口锁定已过期或不匹配，请点击刷新目标后重试。",
            }
            self._remember_request(request_id, resp)
            return resp

        submit_mode = str(msg.get("submitMode", "enter"))
        if submit_mode not in ALLOWED_SUBMIT_MODES:
            submit_mode = "enter"

        self.release_all_buttons()
        outcome = self._backend.paste_and_submit(
            text=text,
            expected_hwnd=latched.target.hwnd,
            submit_mode=submit_mode,
        )

        resp = {
            "type": "text_result",
            "requestId": request_id,
            "status": outcome.status,
            "message": outcome.message,
        }
        self._remember_request(request_id, resp)
        if outcome.status in (
            "sent",
            "window_changed",
            "window_changed_after_paste",
            "password_field",
            "no_target",
        ):
            self._clear_latched_target()
            self._notify()
        return resp

    def _remember_request(self, request_id: str, resp: dict[str, Any]) -> None:
        self._processed_requests[request_id] = resp
        self._processed_requests.move_to_end(request_id)
        while len(self._processed_requests) > MAX_IDEMPOTENCY_CACHE:
            self._processed_requests.popitem(last=False)
