"""The Hub's version for hatchling: the root's VERSION, which the Android app reads too (apps/android/app/build.gradle.kts).

Both refuse the same: what has no versionCode (M * 1_000_000 + m * 1_000 + p) that orders versions and that Android takes.
"""

import re
from pathlib import Path

VERSION_FILE = Path(__file__).resolve().parents[2] / "VERSION"
MAX_VERSION_CODE = 2_100_000_000


def version() -> str:
    try:
        text = VERSION_FILE.read_bytes().decode("utf-8", errors="replace")
    except FileNotFoundError:
        raise SystemExit(f"{VERSION_FILE} is missing: it holds the version of the Hub and of the Android app") from None
    parts = re.fullmatch(r"(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})(?:\r?\n)?", text)
    if parts:
        major, minor, patch = map(int, parts.groups())
        if 0 < major * 1_000_000 + minor * 1_000 + patch <= MAX_VERSION_CODE:
            return f"{major}.{minor}.{patch}"
    raise SystemExit(
        f"{VERSION_FILE} holds {text[:40]!r}, which is no version: it must be one line M.m.p of plain numbers,"
        " with m and p at most 999, from 0.0.1 to 2100.0.0"
    )
