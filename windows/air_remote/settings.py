"""Persistent host settings and Windows user-level autostart helpers for AirRemote."""

from __future__ import annotations

from dataclasses import asdict, dataclass, replace
import json
import os
from pathlib import Path
import sys
from typing import Any

AUTOSTART_REG_PATH = r"Software\Microsoft\Windows\CurrentVersion\Run"
AUTOSTART_VALUE_NAME = "AirRemote"


@dataclass(frozen=True)
class HostSettings:
    auto_check_updates: bool = True
    github_token: str = ""
    start_minimized: bool = False
    allow_hotkeys: bool = True
    allow_clipboard_pull: bool = True


def default_settings_path() -> Path:
    appdata = os.environ.get("APPDATA")
    if appdata:
        return Path(appdata) / "AirRemote" / "settings.json"
    return Path.home() / ".air_remote" / "settings.json"


def _as_bool(value: Any, default: bool) -> bool:
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)):
        return bool(value)
    if isinstance(value, str):
        low = value.strip().lower()
        if low in ("1", "true", "yes", "on"):
            return True
        if low in ("0", "false", "no", "off"):
            return False
    return default


class SettingsStore:
    """Loads and saves desktop host settings in %APPDATA%\\AirRemote\\settings.json."""

    def __init__(self, storage_path: Path | None = None) -> None:
        self._path = storage_path or default_settings_path()
        self._settings = self._load()

    @property
    def storage_path(self) -> Path:
        return self._path

    @property
    def settings(self) -> HostSettings:
        return self._settings

    def save(self, settings: HostSettings) -> HostSettings:
        cleaned = HostSettings(
            auto_check_updates=bool(settings.auto_check_updates),
            github_token=str(settings.github_token or "").strip(),
            start_minimized=bool(settings.start_minimized),
            allow_hotkeys=bool(settings.allow_hotkeys),
            allow_clipboard_pull=bool(settings.allow_clipboard_pull),
        )
        self._settings = cleaned
        try:
            self._path.parent.mkdir(parents=True, exist_ok=True)
            tmp_path = self._path.with_suffix(self._path.suffix + ".tmp")
            tmp_path.write_text(
                json.dumps(asdict(cleaned), ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
            tmp_path.replace(self._path)
        except OSError:
            pass
        return self._settings

    def update(self, **changes: Any) -> HostSettings:
        updated = replace(self._settings, **changes)
        return self.save(updated)

    def _load(self) -> HostSettings:
        if not self._path.exists():
            return HostSettings()
        try:
            raw = json.loads(self._path.read_text(encoding="utf-8"))
            if not isinstance(raw, dict):
                return HostSettings()
            defaults = HostSettings()
            return HostSettings(
                auto_check_updates=_as_bool(
                    raw.get("auto_check_updates"), defaults.auto_check_updates
                ),
                github_token=str(raw.get("github_token") or "").strip(),
                start_minimized=_as_bool(
                    raw.get("start_minimized"), defaults.start_minimized
                ),
                allow_hotkeys=_as_bool(raw.get("allow_hotkeys"), defaults.allow_hotkeys),
                allow_clipboard_pull=_as_bool(
                    raw.get("allow_clipboard_pull"), defaults.allow_clipboard_pull
                ),
            )
        except (OSError, ValueError, TypeError):
            return HostSettings()


def build_autostart_command(
    minimized: bool = True,
    frozen: bool | None = None,
    executable: str | None = None,
    entry_script: Path | None = None,
) -> str:
    """Build the Windows Run registry command line for frozen EXE or source-mode execution."""
    is_frozen = bool(getattr(sys, "frozen", False)) if frozen is None else bool(frozen)
    exe = executable or sys.executable
    suffix = " --minimized" if minimized else ""
    if is_frozen:
        return f'"{exe}"{suffix}'

    exe_path = Path(exe)
    pythonw = exe_path.with_name("pythonw.exe")
    launcher = str(pythonw) if pythonw.exists() else str(exe_path)
    script = entry_script or (Path(__file__).resolve().parents[1] / "main.py")
    return f'"{launcher}" "{script}"{suffix}'


def _load_winreg(winreg_mod: Any | None) -> Any | None:
    if winreg_mod is not None:
        return winreg_mod
    if sys.platform != "win32":
        return None
    try:
        import winreg

        return winreg
    except Exception:
        return None


def get_autostart_enabled(winreg_mod: Any | None = None) -> bool:
    """Return True if AirRemote is registered in HKCU Run."""
    wr = _load_winreg(winreg_mod)
    if wr is None:
        return False
    try:
        with wr.OpenKey(wr.HKEY_CURRENT_USER, AUTOSTART_REG_PATH, 0, wr.KEY_READ) as key:
            val, _reg_type = wr.QueryValueEx(key, AUTOSTART_VALUE_NAME)
            return bool(str(val or "").strip())
    except FileNotFoundError:
        return False
    except OSError:
        return False


def set_autostart_enabled(
    enabled: bool,
    minimized: bool = True,
    winreg_mod: Any | None = None,
    command: str | None = None,
) -> tuple[bool, str]:
    """Enable or disable AirRemote Windows user-level autostart in HKCU Run."""
    wr = _load_winreg(winreg_mod)
    if wr is None:
        return False, "当前系统不支持 Windows 开机自启配置。"
    try:
        with wr.OpenKey(wr.HKEY_CURRENT_USER, AUTOSTART_REG_PATH, 0, wr.KEY_SET_VALUE) as key:
            if enabled:
                cmd = command or build_autostart_command(minimized=minimized)
                wr.SetValueEx(key, AUTOSTART_VALUE_NAME, 0, wr.REG_SZ, cmd)
                return True, "已开启开机自动启动。"
            try:
                wr.DeleteValue(key, AUTOSTART_VALUE_NAME)
            except FileNotFoundError:
                pass
            return True, "已关闭开机自动启动。"
    except OSError as exc:
        return False, f"更新开机自启设置失败：{exc}"
