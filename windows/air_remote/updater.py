"""Async GitHub Releases update checker for AirRemote Windows desktop client."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
import json

import aiohttp

from . import GITHUB_REPO, __version__


class UpdateCheckError(RuntimeError):
    """User-facing error raised when checking GitHub Releases fails."""


@dataclass(frozen=True)
class ReleaseInfo:
    tag_name: str
    version: str
    notes: str
    exe_download_url: str | None
    apk_download_url: str | None
    html_url: str


def normalize_version(raw: str) -> str:
    text = (raw or "").strip()
    if text.startswith(("v", "V")):
        text = text[1:]
    return text.split("-", 1)[0].strip()


def _parse_version_parts(raw: str) -> list[int]:
    norm = normalize_version(raw)
    if not norm:
        return [0]
    parts: list[int] = []
    for seg in norm.split("."):
        try:
            parts.append(int(seg))
        except ValueError:
            digits = "".join(ch for ch in seg if ch.isdigit())
            parts.append(int(digits) if digits else 0)
    return parts or [0]


def is_newer_version(remote_raw: str, current_raw: str) -> bool:
    remote_parts = _parse_version_parts(remote_raw)
    current_parts = _parse_version_parts(current_raw)
    max_len = max(len(remote_parts), len(current_parts))
    for i in range(max_len):
        r = remote_parts[i] if i < len(remote_parts) else 0
        c = current_parts[i] if i < len(current_parts) else 0
        if r != c:
            return r > c
    return False


def parse_latest_release_json(raw_json: str) -> ReleaseInfo | None:
    try:
        obj = json.loads(raw_json)
    except (ValueError, TypeError):
        return None
    if not isinstance(obj, dict):
        return None

    tag = str(obj.get("tag_name") or "").strip()
    if not tag:
        return None

    html_url = str(obj.get("html_url") or "").strip()
    notes = str(obj.get("body") or "").strip()

    exe_url: str | None = None
    apk_url: str | None = None
    assets = obj.get("assets")
    if isinstance(assets, list):
        for asset in assets:
            if not isinstance(asset, dict):
                continue
            name = str(asset.get("name") or "").strip().lower()
            dl_url = str(asset.get("browser_download_url") or "").strip()
            if not dl_url:
                continue
            if name.endswith(".exe") and exe_url is None:
                exe_url = dl_url
            elif name.endswith(".apk") and apk_url is None:
                apk_url = dl_url

    return ReleaseInfo(
        tag_name=tag,
        version=normalize_version(tag),
        notes=notes,
        exe_download_url=exe_url,
        apk_download_url=apk_url,
        html_url=html_url,
    )


async def fetch_latest_release(
    repo: str = GITHUB_REPO,
    github_token: str | None = None,
    api_base_url: str = "https://api.github.com",
    timeout_s: float = 10.0,
) -> ReleaseInfo:
    base = api_base_url.rstrip("/")
    url = f"{base}/repos/{repo}/releases/latest"
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": f"AirRemote-Windows/{__version__}",
    }
    token_clean = (github_token or "").strip()
    if token_clean:
        headers["Authorization"] = f"Bearer {token_clean}"

    timeout = aiohttp.ClientTimeout(total=timeout_s)
    try:
        async with aiohttp.ClientSession(timeout=timeout) as session:
            async with session.get(url, headers=headers) as resp:
                if resp.status == 404:
                    raise UpdateCheckError(
                        "未找到可访问的 Release（若仓库为 Private，请设为 Public 或填写下方 GitHub Token）"
                    )
                if resp.status in (401, 403):
                    raise UpdateCheckError(
                        f"GitHub 访问受限（HTTP {resp.status}），请稍后重试或检查 Token"
                    )
                if resp.status < 200 or resp.status >= 300:
                    raise UpdateCheckError(f"检查更新失败（HTTP {resp.status}）")
                body = await resp.text()
    except UpdateCheckError:
        raise
    except (aiohttp.ClientError, asyncio.TimeoutError, OSError) as exc:
        detail = str(exc).strip() or "网络超时"
        raise UpdateCheckError(f"无法连接 GitHub，请检查网络：{detail}") from exc

    info = parse_latest_release_json(body)
    if info is None:
        raise UpdateCheckError("版本信息解析失败")
    return info
