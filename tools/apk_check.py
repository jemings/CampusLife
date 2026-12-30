"""Fail unless an APK is the unsigned release build of a version, with the licences of its libraries (#286 decision 11).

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

# Texts that the libraries' own packages leave out, by where the APK holds them; each with how it starts and ends.
NOTICE = "=" * 73
LICENCES = {
    "META-INF/licenses/public-suffix-list.txt": ("Note that public_suffix_list.dat is compiled from", "in MPL-2.0.txt."),
    "META-INF/licenses/MPL-2.0.txt": ("Mozilla Public License Version 2.0", "defined by the Mozilla Public License, v. 2.0."),
    "META-INF/licenses/libyuv.txt": ("Copyright 2011 The LibYuv Project Authors.", "OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE."),
    "META-INF/licenses/threetenbp.txt": (
        "Copyright (c) 2007-present, Stephen Colebourne & Michael Nascimento Santos.", "SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE."),
    "META-INF/licenses/boost.txt": ("Boost Software License - Version 1.0", "DEALINGS IN THE SOFTWARE."),
    "META-INF/licenses/zxing-notice.txt": ("-" * 80 + "\nNOTICES FOR BARCODE4J", "Copyright 2010 Cedric Beust cedric@beust.com"),
    "META-INF/licenses/unicode-idna.txt": ("# IdnaMappingTable.txt", "authorization of the copyright holder."),
    "META-INF/licenses/kotlin-notice.txt": (NOTICE, "Copyright 2010-2024 JetBrains s.r.o and respective authors and developers"),
    "META-INF/licenses/kotlinx-coroutines-notice.txt": (NOTICE, "Copyright 2016-2025 JetBrains s.r.o and contributors"),
    "META-INF/licenses/kotlinx-serialization-notice.txt": (NOTICE, "Copyright 2017-2019 JetBrains s.r.o and respective authors and developers"),
    "META-INF/licenses/atomicfu-notice.txt": (NOTICE, "Copyright 2017 JetBrains s.r.o and respective authors and developers"),
}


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


def licence_problems(apk: Path) -> list[str]:
    """Whoever gets the APK must get the licences of what is in it."""
    with zipfile.ZipFile(apk) as opened:
        names = opened.namelist()
        apache = [opened.read(name) for name in names if re.fullmatch(r"META-INF/(.+/)?LICENSE(\.txt)?", name)]
        texts = {name: opened.read(name).decode("utf-8", "replace").strip() for name in LICENCES if name in names}
    wrong = [] if any(b"Apache License" in text and b"END OF TERMS AND CONDITIONS" in text for text in apache) else ["it lacks the text of the Apache License 2.0"]
    return wrong + [f"it lacks the whole of {name}" for name, (start, end) in LICENCES.items()
                    if not texts.get(name, "").startswith(start) or not texts[name].endswith(end)]


def newest_aapt2() -> Path:
    found = Path(os.environ["ANDROID_HOME"], "build-tools").glob("*/aapt2")
    return max(found, key=lambda path: [int(part) for part in re.findall(r"\d+", path.parent.name)])


def main(argv: list[str]) -> int:
    apk, version = Path(argv[0]), argv[1]
    badging = subprocess.run([newest_aapt2(), "dump", "badging", apk], check=True, capture_output=True, text=True).stdout
    print("\n".join(line for line in badging.splitlines() if line.startswith(("package:", "application:", "application-debuggable"))))
    wrong = problems(badging, is_signed(apk), version) + licence_problems(apk)
    for problem in wrong:
        print(f"{apk.name}: {problem}", file=sys.stderr)
    return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
