"""A stand-in for soffice (#59 decision 13): `python -I fake_soffice.py <record> <behavior> <soffice arguments>`, and
for unopkg when its arguments start with `list`.

The converter runs it as its tool, so the tool's argv prefix carries the record path and the behavior. It writes what
it was handed (its arguments, working directory, env, the profile's registrymodifications.xcu and the input's bytes)
to the record as JSON, then behaves as soffice would in one of the BEHAVIORS. Synthetic only: it reads no document.
"""

import json
import os
import sys
import time
from pathlib import Path
from urllib.parse import urlparse
from urllib.request import url2pathname

PROFILE = "-env:UserInstallation="
XCU = Path("user", "registrymodifications.xcu")
VERSION_LINE = "LibreOffice 7.6.4.1 60(Build:1)"
HOG_BYTES = 512 << 20
"""What --version takes in the hog behavior: more than a test's 256 MiB bound."""
STDOUT_NOISE = 400
"""soffice prints a line per file to stdout, with both paths; the fake prints more than a failure keeps, after its
stderr."""


def received_env() -> dict[str, str]:
    """The env the process was started with: Python's own locale coercion (PEP 538) adds LC_CTYPE to os.environ."""
    try:
        raw = Path("/proc/self/environ").read_bytes()
    except OSError:
        return dict(os.environ)
    return dict(entry.decode().split("=", 1) for entry in raw.split(b"\0") if entry)


def after(arguments: list[str], flag: str) -> str:
    return arguments[arguments.index(flag) + 1]


def main() -> int:
    record, behavior, arguments = Path(sys.argv[1]), sys.argv[2], sys.argv[3:]
    profile = [argument for argument in arguments if argument.startswith(PROFILE)]
    profile_dir = Path(url2pathname(urlparse(profile[0][len(PROFILE):]).path)) if profile else None
    xcu = profile_dir / XCU if profile_dir else None
    source = Path(arguments[-1])
    record.write_text(json.dumps({
        "argv": arguments,
        "cwd": os.getcwd(),
        "env": received_env(),
        "xcu": xcu.read_text(encoding="utf-8") if xcu and xcu.is_file() else None,
        "input": source.read_bytes().hex() if source.is_file() else None,
    }), encoding="utf-8")
    if arguments[:1] == ["list"]:
        return extensions(behavior)
    if "--version" in arguments:
        return version(behavior)
    pdf = Path(after(arguments, "--outdir")) / (source.stem + ".pdf")
    print(f"fake soffice: {behavior}", file=sys.stderr, flush=True)
    try:
        return act(behavior, source, pdf)
    finally:
        print(f"convert {source} -> {pdf} using filter : (fake)\n" + "." * STDOUT_NOISE, flush=True)


def version(behavior: str) -> int:
    """soffice --version, as the Hub probes it at start."""
    if behavior == "pdf":
        print(VERSION_LINE)
    elif behavior == "fail":
        print(VERSION_LINE)
        print("soffice.bin: fatal error", file=sys.stderr)
        return 3
    elif behavior == "hog":
        held = bytearray(HOG_BYTES)
        held[-1] = 1
        print(VERSION_LINE)
    elif behavior == "no_version":
        print("Usage: soffice [argument...]")
    elif behavior == "hang":
        while True:
            time.sleep(1)
    else:
        raise ValueError(f"no behavior {behavior!r} for --version")
    return 0


def bundled(*registered: str) -> str:
    """The items of a bundle, as unopkg prints them two levels under it, each with its own registered line."""
    items = "".join(
        f"""    URL: vnd.sun.star.expand:$UNO_SHARED_PACKAGES_CACHE/uno_packages/b.tmp_/H2Orestart.oxt/item{at}
    is registered: {state}
    Media-Type: application/vnd.sun.star.configuration-data
    Description:

""" for at, state in enumerate(registered))
    return "  bundled Packages: {\n" + items + "  }\n"


def extension(identifier: str, registered: str, version: str | None = "0.8.1", items: tuple[str, ...] = ("yes", "yes")) -> str:
    """An extension as unopkg list prints it (printf_package in LibreOffice's unopkg_misc.cxx): its identifier, then
    one level under it its version, URL, registered state, media type and description, then its bundled items."""
    version_line = "" if version is None else f"  Version: {version}\n"
    return (
        f"Identifier: {identifier}\n{version_line}"
        f"  URL: vnd.sun.star.expand:$UNO_SHARED_PACKAGES_CACHE/uno_packages/b.tmp_/{identifier}.oxt\n"
        f"  is registered: {registered}\n"
        "  Media-Type: application/vnd.sun.star.package-bundle\n"
        "  Description: an extension\n"
        + bundled(*items) + "\n"
    )


H2ORESTART = "ebandal.libreoffice.H2Orestart"
OTHER = extension("org.example.dictionary", "no", "2.1", ("no",))
"""Listed after H2Orestart, unregistered: its lines are not H2Orestart's."""

LISTINGS = {
    "h2orestart": [extension(H2ORESTART, "yes"), OTHER],
    "none": ["<none>\n"],
    "other": [OTHER],
    "unregistered": [extension(H2ORESTART, "no", items=("no", "no"))],
    "partly": [extension(H2ORESTART, "unknown", items=("no", "yes"))],
    "items_disagree": [extension(H2ORESTART, "yes", items=("yes", "n/a"))],
    "no_version": [extension(H2ORESTART, "yes", version=None)],
    "bad_version": [extension(H2ORESTART, "yes", version="0.8.1 beta")],
}


def extensions(behavior: str) -> int:
    """unopkg list --shared, as the Hub asks it at start which extensions every user of LibreOffice has."""
    if behavior in LISTINGS:
        print("All deployed shared extensions:\n\n" + "".join(LISTINGS[behavior]))
    elif behavior == "fail":
        print("ERROR: unopkg failed", file=sys.stderr)
        return 1
    elif behavior == "hog":
        held = bytearray(HOG_BYTES)
        held[-1] = 1
        print("All deployed shared extensions:\n\n" + extension(H2ORESTART, "yes"))
    elif behavior == "hang":
        while True:
            time.sleep(1)
    else:
        raise ValueError(f"no behavior {behavior!r} for unopkg list")
    return 0


def act(behavior: str, source: Path, pdf: Path) -> int:
    if behavior == "pdf":
        pdf.write_bytes(b"%PDF-1.7\n%" + source.read_bytes() + b"\n%%EOF\n")
    elif behavior == "no_eof":
        pdf.write_bytes(b"%PDF-1.7\n%" + source.read_bytes() + b"\n")
    elif behavior == "not_pdf":
        pdf.write_bytes(b"<html>not a PDF</html>\n%%EOF\n")
    elif behavior == "empty":
        pdf.write_bytes(b"")
    elif behavior == "early_eof":
        pdf.write_bytes(b"%PDF-1.7\n%%EOF\n" + b"0" * 2048)
    elif behavior == "link":
        elsewhere = pdf.with_name("elsewhere.pdf")
        elsewhere.write_bytes(b"%PDF-1.7\n%" + source.read_bytes() + b"\n%%EOF\n")
        pdf.symlink_to(elsewhere)
    elif behavior == "no_pdf":
        print("Error: source file could not be loaded", file=sys.stderr)
    elif behavior == "long_stderr":
        print("w" * 500 + "\nError: source file could not be loaded", file=sys.stderr)
    elif behavior == "hog":
        held = bytearray(1 << 33)
        held[-1] = 1
    elif behavior == "fail":
        print("soffice.bin: fatal error", file=sys.stderr)
        return 3
    elif behavior == "hang":
        while True:
            time.sleep(1)
    else:
        raise ValueError(f"no behavior {behavior!r}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
