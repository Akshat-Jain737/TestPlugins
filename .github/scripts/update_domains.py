#!/usr/bin/env python3
"""Resolve current Vegamovies/Rogmovies domains from vglist.pics and update README.md."""

from __future__ import annotations

import pathlib
import re
import sys
import urllib.error
import urllib.parse
import urllib.request

VGLIST_BASE = "https://vglist.pics/?re="
KEYS = ("vegamovies", "rogmovies")
USER_AGENT = (
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
)

META_REFRESH_RE = re.compile(
    r"""http-equiv=["']refresh["'][^>]*url=([^"'>\s]+)""", re.IGNORECASE
)
MANUAL_LINK_RE = re.compile(
    r"""href=["']([^"']+)["'][^>]*class=["'][^"']*manual-link""", re.IGNORECASE
)
BARE_URL_RE = re.compile(
    r"""https?://[a-z0-9.-]+\.[a-z]{2,}[^"'\s<>]*""", re.IGNORECASE
)
NOISE_RE = re.compile(
    r"""google|gstatic|cloudflare|jsdelivr|w3\.org|schema\.org|jquery|fontawesome""",
    re.IGNORECASE,
)
FULL_SITE_RE = re.compile(
    r"""t\.href\s*=\s*["']([^"']*\?re=[^"']+)["']""",
    re.IGNORECASE,
)


def fetch(url: str, timeout: int = 20) -> tuple[int, str, str]:
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        final_url = resp.geturl()
        status = resp.status
        body = resp.read().decode("utf-8", errors="replace")
        return status, final_url, body


def base_url(url: str) -> str | None:
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme in ("http", "https") and parsed.netloc:
        return f"{parsed.scheme}://{parsed.netloc}"
    return None


def resolve_site_url(key: str) -> str | None:
    try:
        _, _, page = fetch(f"{VGLIST_BASE}{key}", timeout=15)
    except Exception as exc:
        print(f"[{key}] vglist fetch failed: {exc}", file=sys.stderr)
        return None

    target = None
    if m := META_REFRESH_RE.search(page):
        target = m.group(1)
    elif m := MANUAL_LINK_RE.search(page):
        target = m.group(1)
    else:
        for m in BARE_URL_RE.finditer(page):
            if not NOISE_RE.search(m.group(0)):
                target = m.group(0)
                break

    if not target:
        print(f"[{key}] no target URL found on vglist page", file=sys.stderr)
        return None

    try:
        status, final_url, body = fetch(target, timeout=20)
        if status < 400 and (m := FULL_SITE_RE.search(body)):
            next_url = urllib.parse.urljoin(final_url, m.group(1))
            status, final_url, _ = fetch(next_url, timeout=20)
    except urllib.error.HTTPError as exc:
        print(f"[{key}] target HTTP error {exc.code}: {exc.url}", file=sys.stderr)
        return None
    except Exception as exc:
        print(f"[{key}] target fetch failed: {exc}", file=sys.stderr)
        return None

    if status >= 400:
        print(f"[{key}] target returned status {status}", file=sys.stderr)
        return None

    resolved = base_url(final_url)
    if resolved:
        print(f"[{key}] resolved -> {resolved}")
    return resolved


def parse_existing(block: str) -> dict[str, str]:
    existing: dict[str, str] = {}
    for key in KEYS:
        m = re.search(
            rf"\*\*{key}:\*\*\s*(https?://[^\s<>]+)", block, re.IGNORECASE
        )
        if m:
            existing[key] = m.group(1).rstrip("/")
    return existing


def main() -> int:
    readme_path = pathlib.Path(__file__).resolve().parents[2] / "README.md"
    content = readme_path.read_text(encoding="utf-8")

    current = parse_existing(content)
    updated = dict(current)
    for key in KEYS:
        if resolved := resolve_site_url(key):
            updated[key] = resolved

    new_content = content
    for key in KEYS:
        if key not in updated:
            continue
        pattern = re.compile(
            rf"(^[ \t]*-\s*\*\*{key}:\*\*\s*)(https?://[^\s<>]+)",
            re.IGNORECASE | re.MULTILINE,
        )
        if pattern.search(new_content):
            new_content = pattern.sub(rf"\g<1>{updated[key]}", new_content, count=1)
        else:
            if new_content and not new_content.endswith("\n"):
                new_content += "\n"
            new_content += f"- **{key}:** {updated[key]}\n"

    if new_content == content:
        print("No domain changes.")
        return 0

    readme_path.write_text(new_content, encoding="utf-8")
    print("Updated README.md")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

