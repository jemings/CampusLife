"""Fail unless an APK is the unsigned release build of a version (#286 decision 11).

Usage: python3 tools/apk_check.py APK VERSION
Needs ANDROID_HOME, for the aapt2 of its newest build-tools.
"""

from __future__ import annotations

import os
import re
import subprocess
import sys
import zipfile
from pathlib import Path

APPLICATION_ID = "campuslife.android"
SIGNING_BLOCK_MAGIC = b"APK Sig Block 42"
JAR_SIGNATURE = re.compile(r"META-INF/[^/]+\.(SF|RSA|DSA|EC)", re.IGNORECASE)


def version_code(version: str) -> int:
    major, minor, patch = map(int, version.split("."))
    return major * 1_000_000 + minor * 1_000 + patch


def is_signed(apk: Path) -> bool:
    with zipfile.ZipFile(apk) as opened, apk.open("rb") as raw:
        if any(JAR_SIGNATURE.fullmatch(name) for name in opened.namelist()):
            return True
        raw.seek(max(0, opened.start_dir - len(SIGNING_BLOCK_MAGIC)))
        return raw.read(len(SIGNING_BLOCK_MAGIC)) == SIGNING_BLOCK_MAGIC


def problems(badging: str, signed: bool, version: str) -> list[str]:
    """What is wrong with an APK, by what `aapt2 dump badging` prints of it."""
    lines = badging.splitlines()

    def attribute(line_start: str, name: str) -> str | None:
        line = next((line for line in lines if line.startswith(line_start)), "")
        found = re.search(rf" {name}='([^']*)'", line)
        return found.group(1) if found else None

    wanted = {"applicationId": ("name", APPLICATION_ID), "versionName": ("versionName", version),
              "versionCode": ("versionCode", str(version_code(version)))}
    wrong = [
        f"{what} is {got!r}, not {want!r}"
        for what, (name, want) in wanted.items()
        if (got := attribute("package:", name)) != want
    ]
    if "application-debuggable" in lines:
        wrong.append("it is debuggable")
    if not attribute("application:", "icon"):
        wrong.append("it has no icon")
    if signed:
        wrong.append("it is signed: Gradle builds without a key")
    return wrong


def newest_aapt2() -> Path:
    found = Path(os.environ["ANDROID_HOME"], "build-tools").glob("*/aapt2")
    return max(found, key=lambda path: [int(part) for part in re.findall(r"\d+", path.parent.name)])


def main(argv: list[str]) -> int:
    apk, version = Path(argv[0]), argv[1]
    badging = subprocess.run([newest_aapt2(), "dump", "badging", apk], check=True, capture_output=True, text=True).stdout
    print("\n".join(line for line in badging.splitlines() if line.startswith(("package:", "application:", "application-debuggable"))))
    wrong = problems(badging, is_signed(apk), version)
    for problem in wrong:
        print(f"{apk.name}: {problem}", file=sys.stderr)
    return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
