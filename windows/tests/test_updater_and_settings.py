"""Unit tests for Windows SettingsStore, autostart registry helpers, and GitHub Release updater."""

from __future__ import annotations

import json
from pathlib import Path

from aiohttp import web
import pytest

from air_remote.settings import (
    AUTOSTART_REG_PATH,
    AUTOSTART_VALUE_NAME,
    HostSettings,
    SettingsStore,
    build_autostart_command,
    get_autostart_enabled,
    set_autostart_enabled,
)
from air_remote.updater import (
    UpdateCheckError,
    fetch_latest_release,
    is_newer_version,
    normalize_version,
    parse_latest_release_json,
)


def test_settings_store_persists_and_recovers_from_corrupt_json(tmp_path: Path) -> None:
    path = tmp_path / "settings.json"
    store = SettingsStore(storage_path=path)
    assert store.settings == HostSettings()

    updated = store.update(
        auto_check_updates=False,
        github_token="  ghp_secret_123  ",
        start_minimized=True,
        allow_hotkeys=False,
        allow_clipboard_pull=False,
    )
    assert updated.auto_check_updates is False
    assert updated.github_token == "ghp_secret_123"
    assert updated.start_minimized is True
    assert updated.allow_hotkeys is False
    assert updated.allow_clipboard_pull is False

    reloaded = SettingsStore(storage_path=path)
    assert reloaded.settings == updated

    # Corrupt file falls back cleanly to defaults
    path.write_text("{not valid json", encoding="utf-8")
    recovered = SettingsStore(storage_path=path)
    assert recovered.settings == HostSettings()


def test_autostart_command_and_winreg_toggle(tmp_path: Path) -> None:
    cmd_frozen = build_autostart_command(
        minimized=True,
        frozen=True,
        executable=r"C:\Apps\AirRemote.exe",
    )
    assert cmd_frozen == '"C:\\Apps\\AirRemote.exe" --minimized'

    cmd_dev = build_autostart_command(
        minimized=False,
        frozen=False,
        executable=str(tmp_path / "python.exe"),
        entry_script=tmp_path / "main.py",
    )
    assert str(tmp_path / "main.py") in cmd_dev
    assert "--minimized" not in cmd_dev

    reg_data: dict[tuple[str, str], str] = {}

    class FakeKey:
        def __init__(self, subkey: str) -> None:
            self.subkey = subkey

        def __enter__(self) -> FakeKey:
            return self

        def __exit__(self, *args) -> None:
            pass

    class FakeWinReg:
        HKEY_CURRENT_USER = 1
        KEY_READ = 2
        KEY_SET_VALUE = 4
        REG_SZ = 1

        def OpenKey(self, root, subkey, reserved, access) -> FakeKey:
            assert root == self.HKEY_CURRENT_USER
            assert subkey == AUTOSTART_REG_PATH
            return FakeKey(subkey)

        def QueryValueEx(self, key: FakeKey, name: str):
            k = (key.subkey, name)
            if k not in reg_data:
                raise FileNotFoundError(name)
            return reg_data[k], self.REG_SZ

        def SetValueEx(self, key: FakeKey, name: str, reserved: int, reg_type: int, value: str):
            reg_data[(key.subkey, name)] = value

        def DeleteValue(self, key: FakeKey, name: str):
            k = (key.subkey, name)
            if k not in reg_data:
                raise FileNotFoundError(name)
            del reg_data[k]

    fake_reg = FakeWinReg()
    assert get_autostart_enabled(winreg_mod=fake_reg) is False

    ok, _msg = set_autostart_enabled(
        True,
        minimized=True,
        winreg_mod=fake_reg,
        command='"C:\\AirRemote.exe" --minimized',
    )
    assert ok is True
    assert get_autostart_enabled(winreg_mod=fake_reg) is True
    assert reg_data[(AUTOSTART_REG_PATH, AUTOSTART_VALUE_NAME)] == '"C:\\AirRemote.exe" --minimized'

    ok2, _msg2 = set_autostart_enabled(False, winreg_mod=fake_reg)
    assert ok2 is True
    assert get_autostart_enabled(winreg_mod=fake_reg) is False


def test_version_comparison_and_release_json_parsing() -> None:
    assert normalize_version(" v1.2.0-beta.1 ") == "1.2.0"
    assert is_newer_version("v1.2.0", "1.1.1") is True
    assert is_newer_version("v1.10.0", "1.2.9") is True
    assert is_newer_version("v1.1.1", "1.1.1") is False
    assert is_newer_version("v1.0.9", "1.1.1") is False

    raw = json.dumps(
        {
            "tag_name": "v1.2.0",
            "html_url": "https://github.com/yaozixi79-netizen/air-remote/releases/tag/v1.2.0",
            "body": "Desktop updater and cross-device shortcuts",
            "assets": [
                {
                    "name": "AirRemote.exe",
                    "browser_download_url": "https://example.com/AirRemote.exe",
                },
                {
                    "name": "AirRemote-android.apk",
                    "browser_download_url": "https://example.com/AirRemote-android.apk",
                },
            ],
        }
    )
    rel = parse_latest_release_json(raw)
    assert rel is not None
    assert rel.tag_name == "v1.2.0"
    assert rel.version == "1.2.0"
    assert rel.exe_download_url == "https://example.com/AirRemote.exe"
    assert rel.apk_download_url == "https://example.com/AirRemote-android.apk"
    assert parse_latest_release_json("not json") is None


@pytest.mark.asyncio
async def test_fetch_latest_release_handles_success_token_and_http_errors() -> None:
    seen_auth: list[str] = []
    mode = {"status": 200}

    async def handle_latest(request: web.Request) -> web.Response:
        seen_auth.append(request.headers.get("Authorization", ""))
        if mode["status"] == 404:
            return web.Response(status=404, text="Not Found")
        if mode["status"] == 403:
            return web.Response(status=403, text="Rate limit")
        return web.json_response(
            {
                "tag_name": "v1.2.0",
                "html_url": "https://github.com/example/repo/releases/tag/v1.2.0",
                "body": "Release notes",
                "assets": [
                    {
                        "name": "AirRemote.exe",
                        "browser_download_url": "https://example.com/AirRemote.exe",
                    }
                ],
            }
        )

    app = web.Application()
    app.router.add_get("/repos/example/repo/releases/latest", handle_latest)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    assert site._server and site._server.sockets
    port = int(site._server.sockets[0].getsockname()[1])
    base_url = f"http://127.0.0.1:{port}"

    try:
        rel = await fetch_latest_release(
            repo="example/repo",
            github_token="tok_abc",
            api_base_url=base_url,
        )
        assert rel.tag_name == "v1.2.0"
        assert rel.exe_download_url == "https://example.com/AirRemote.exe"
        assert seen_auth[-1] == "Bearer tok_abc"

        mode["status"] = 404
        with pytest.raises(UpdateCheckError, match="未找到可访问的 Release"):
            await fetch_latest_release(repo="example/repo", api_base_url=base_url)

        mode["status"] = 403
        with pytest.raises(UpdateCheckError, match="访问受限"):
            await fetch_latest_release(repo="example/repo", api_base_url=base_url)
    finally:
        await runner.cleanup()
