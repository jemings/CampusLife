"""Builds CampusLife-Setup.exe, the Windows installer of the Hub (#286 decision 1), from this checkout:

  uv run --project packaging/windows --frozen python packaging/windows/build.py

Needs Windows (x64) and uv. The setup is packaging/windows/dist/CampusLife-Setup.exe, for the version VERSION names;
everything else is made in packaging/windows/build. What is downloaded is pinned here (Python, Inno Setup) or in a uv.lock
(the Hub's packages, and what builds its wheel), each with its sha256, and refused when it differs.

What the setup installs is one folder, made here whole (assemble), so an update can put it in the place of the old one:
  python    a python-build-standalone Python with the Hub and its packages in it, less what the Hub does not use. Every
            module is compiled, and python does not look at the source again, so nothing is written there in use.
  licenses  the licence of Python, of what it bundles, of Inno Setup and of every package
"""

from __future__ import annotations

import argparse
import compileall
import hashlib
import importlib.util
import json
import py_compile
import re
import shutil
import subprocess
import sys
import tarfile
import urllib.parse
import urllib.request
from collections.abc import Iterator
from dataclasses import dataclass
from email.parser import BytesParser
from pathlib import Path, PurePosixPath

import zstandard

import icon

HERE = Path(__file__).resolve().parent
REPOSITORY = HERE.parents[1]
HUB, CONTRACTS = REPOSITORY / "services" / "agent", REPOSITORY / "packages" / "api-contracts"
OURS = ("campuslife-hub", "campuslife-contracts")
SETUP = "CampusLife-Setup"


@dataclass(frozen=True)
class Download:
    url: str
    sha256: str


PYTHON = Download(
    "https://github.com/astral-sh/python-build-standalone/releases/download/20261215/"
    "cpython-3.12.16%2B20261215-x86_64-pc-windows-msvc-pgo-full.tar.zst",
    "87475d9bc1e8ede9fb01ccca6682302bc57ef2a8ea8e63cc489303a36b8f0e58",
)
"""The full archive, as only it holds the licences of what Python bundles."""
INNO_SETUP = Download(
    "https://github.com/jrsoftware/issrc/releases/download/is-6_7_4/innosetup-6.7.4.exe",
    "a549929319f9120716677c685535ca4671e4b937b5fdc87e2585f32d8eb30e8c",
)

NOT_USED = (
    # Tk, and what needs it
    "tcl", "Lib/tkinter", "Lib/idlelib", "Lib/turtledemo", "Lib/turtle.py", "DLLs/_tkinter.pyd", "DLLs/tcl86t.dll", "DLLs/tk86t.dll", "DLLs/zlib1.dll",
    # building and installing packages
    "include", "libs", "Scripts", "Lib/ensurepip", "Lib/venv", "Lib/site-packages", "Lib/lib2to3",
    "Lib/test", "DLLs/_ctypes_test.pyd", "DLLs/_testbuffer.pyd", "DLLs/_testcapi.pyd", "DLLs/_testclinic.pyd", "DLLs/_testconsole.pyd",
    "DLLs/_testimportmultiple.pyd", "DLLs/_testinternalcapi.pyd", "DLLs/_testmultiphase.pyd", "DLLs/_testsinglephase.pyd",
)
BUNDLED = ("cpython", "bzip2", "expat", "libffi", "liblzma", "mpdecimal", "openssl-3", "sqlite", "zlib")
"""What the Python for Windows is made of, by the name of its licence."""
PATHS = "DLLs\nLib\nLib\\site-packages\n"
"""python312._pth: the whole of sys.path, whatever Python the registry or the environment of the PC names."""


class BuildFailed(Exception):
    pass


def fetch(download: Download, into: Path) -> Path:
    """The file, downloaded into the folder unless it is there already. BuildFailed, keeping nothing, when it is not the one
    pinned."""
    path = into / PurePosixPath(urllib.parse.unquote(urllib.parse.urlsplit(download.url).path)).name
    if path.is_file() and _sha256(path) == download.sha256:
        return path
    into.mkdir(parents=True, exist_ok=True)
    part = path.with_name(f"{path.name}.part")
    with urllib.request.urlopen(download.url, timeout=120) as answer, part.open("wb") as file:
        shutil.copyfileobj(answer, file)
    found = _sha256(part)
    if found != download.sha256:
        part.unlink()
        raise BuildFailed(f"{download.url} has the sha256 {found}, and {download.sha256} is pinned: it is not what was reviewed")
    part.replace(path)
    return path


def _sha256(path: Path) -> str:
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def _run(*command: str | Path, cwd: Path = REPOSITORY) -> str:
    finished = subprocess.run([str(part) for part in command], cwd=cwd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if finished.returncode != 0:
        raise BuildFailed(f"{' '.join(map(str, command))} exited {finished.returncode}:\n{finished.stdout}{finished.stderr}")
    return finished.stdout


def version() -> str:
    spec = importlib.util.spec_from_file_location("hatch_version", HUB / "hatch_version.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module.version()


def _members(archive: Path) -> Iterator[tuple[tarfile.TarFile, tarfile.TarInfo]]:
    with archive.open("rb") as file, zstandard.ZstdDecompressor().stream_reader(file) as stream, tarfile.open(fileobj=stream, mode="r|") as tar:
        for member in tar:
            yield tar, member


def _unpack_python(archive: Path, program: Path) -> None:
    """The archive's Python to program/python and the licences beside it to program/licenses/python."""
    description = None
    for tar, member in _members(archive):
        within = PurePosixPath(member.name).relative_to("python")
        if within == PurePosixPath("PYTHON.json"):
            description = json.load(tar.extractfile(member))
        elif within.parts[:1] == ("licenses",) and member.isfile():
            member.name = f"licenses/python/{within.name}"
            tar.extract(member, program, filter="data")
        elif within.parts[:1] == ("install",):
            place = PurePosixPath(*within.parts[1:])
            if not (within.suffix == ".pdb" or "__pycache__" in within.parts or any(place.is_relative_to(left) for left in NOT_USED)):
                member.name = str(PurePosixPath("python") / place)
                tar.extract(member, program, filter="data")
    if description is None or bytes.fromhex(description["python_bytecode_magic_number"]) != importlib.util.MAGIC_NUMBER:
        raise BuildFailed(f"this runs on {sys.version.split()[0]}, which does not compile for the Python of {archive.name}")
    if missing := [name for name in BUNDLED if not (program / "licenses" / "python" / f"LICENSE.{name}.txt").is_file()]:
        raise BuildFailed(f"{archive.name} has no licence of {', '.join(missing)}")
    (program / "python" / "python312._pth").write_text(PATHS, encoding="ascii")


def _requirements(work: Path) -> Path:
    """The packages uv.lock names for the Hub, without those for development, and the wheels of the Hub and the contracts
    built here, each with its hash."""
    named = _run(
        "uv", "export", "--project", HUB, "--frozen", "--no-dev", "--no-emit-project", "--no-emit-package", "campuslife-contracts",
        "--format", "requirements-txt", "--no-header", "--no-annotate", "--quiet",
    )
    wheels = work / "wheels"
    shutil.rmtree(wheels, ignore_errors=True)
    for project in (CONTRACTS, HUB):
        _run(sys.executable, "-m", "hatchling", "build", "-t", "wheel", "-d", wheels, cwd=project)
    built = [f"{wheel.name.split('-')[0]} @ {wheel.as_uri()} --hash=sha256:{_sha256(wheel)}\n" for wheel in sorted(wheels.glob("*.whl"))]
    if len(built) != len(OURS):
        raise BuildFailed(f"expected the wheels of {' and '.join(OURS)}, and found {built}")
    path = work / "requirements.txt"
    path.write_text(named + "".join(built), encoding="utf-8")
    return path


def _install_packages(requirements: Path, site: Path) -> None:
    _run(
        "uv", "pip", "install", "--target", site, "--python", sys.executable, "--python-platform", "x86_64-pc-windows-msvc", "--python-version", "3.12",
        "--only-binary", ":all:", "--require-hashes", "--no-deps", "--link-mode", "copy", "--requirement", requirements,
    )
    # The scripts hold the path of the python they were installed with, share holds manual pages, and olefile2 is for Python 2.
    for left in ("bin", "Scripts", "share", ".lock", "olefile/olefile2.py"):
        path = site / left
        shutil.rmtree(path) if path.is_dir() else path.unlink(missing_ok=True)
    for origin in site.glob("*.dist-info/direct_url.json"):
        origin.unlink()


def _collect_licences(site: Path, licenses: Path) -> None:
    without = []
    for info in sorted(site.glob("*.dist-info")):
        metadata = BytesParser().parsebytes((info / "METADATA").read_bytes(), headersonly=True)
        name = re.sub(r"[-_.]+", "-", metadata["Name"]).lower()
        if name in OURS:
            continue
        texts = [path for path in info.rglob("*") if path.is_file() and ("licenses" in path.parent.relative_to(info).parts or _names_a_licence(path))]
        for text in texts:
            place = licenses / f"{name}-{metadata['Version']}" / text.relative_to(info)
            place.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(text, place)
        if not texts:
            without.append(name)
    if without:
        raise BuildFailed(f"no licence text was found for {', '.join(without)}: whoever gets the setup must get it too")


def _names_a_licence(path: Path) -> bool:
    return re.match(r"(licen[cs]e|copying|notice)", path.name, re.IGNORECASE) is not None


def _compile(python: Path) -> None:
    """Every module, so that python writes none: it takes an unchecked .pyc whatever the time of the source, which a setup
    rounds."""
    if not compileall.compile_dir(
        python / "Lib", maxlevels=99, quiet=1, force=True, stripdir=str(python), invalidation_mode=py_compile.PycInvalidationMode.UNCHECKED_HASH, workers=0,
    ):
        raise BuildFailed("a module does not compile (said above)")


def assemble(program: Path, work: Path) -> None:
    """The folder the setup installs, made anew at program."""
    shutil.rmtree(program, ignore_errors=True)
    program.mkdir(parents=True)
    _unpack_python(fetch(PYTHON, work / "downloads"), program)
    site = program / "python" / "Lib" / "site-packages"
    _install_packages(_requirements(work), site)
    _collect_licences(site, program / "licenses")
    _compile(program / "python")
    (program / "campuslife.ico").write_bytes(icon.ico())


def _inno_setup(work: Path) -> Path:
    """Its portable form in a folder of ours, which leaves nothing else on this PC."""
    folder = work / "tools" / f"inno-setup-{INNO_SETUP.sha256[:12]}"
    compiler = folder / "ISCC.exe"
    if not compiler.is_file():
        _run(
            fetch(INNO_SETUP, work / "downloads"), "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART", "/CURRENTUSER", "/PORTABLE=1", f"/DIR={folder}",
        )
        if not compiler.is_file():
            raise BuildFailed(f"Inno Setup was installed without {compiler}")
    return folder


def build(work: Path, dist: Path) -> Path:
    if sys.platform != "win32":
        raise BuildFailed("Inno Setup runs on Windows only; --only-program makes the folder it packs, on any system")
    program, pictures = work / "program", work / "pictures"
    assemble(program, work)
    inno = _inno_setup(work)
    shutil.copyfile(inno / "license.txt", program / "licenses" / "inno-setup.txt")
    pictures.mkdir(exist_ok=True)
    (pictures / "small.png").write_bytes(icon.png(icon.draw(116)))
    (pictures / "panel.png").write_bytes(icon.png(icon.panel(328, 628)))
    _run(inno / "ISCC.exe", "/Qp", f"/DVersion={version()}", f"/DProgram={program}", f"/DPictures={pictures}", f"/O{dist}", f"/F{SETUP}", HERE / "campuslife.iss")
    return dist / f"{SETUP}.exe"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--work", type=Path, default=HERE / "build", help="where it is made; downloads there are used again")
    parser.add_argument("--dist", type=Path, default=HERE / "dist", help="where the setup is put")
    parser.add_argument("--only-program", action="store_true", help="make the folder the setup installs, WORK/program, and no setup")
    arguments = parser.parse_args(argv)
    work = arguments.work.resolve()
    try:
        if arguments.only_program:
            assemble(work / "program", work)
            print(work / "program")
        else:
            setup = build(work, arguments.dist.resolve())
            print(f"{setup} {version()} {setup.stat().st_size} bytes sha256:{_sha256(setup)}")
    except (BuildFailed, OSError) as error:
        print(f"build: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
