"""The build: its downloads are the ones pinned, and what it makes is a whole folder. The setup is tried in test_setup.py."""

import importlib.util
import struct
import subprocess
import sys
from pathlib import Path

import build
import icon
import pytest


@pytest.fixture(scope="session")
def program(request, tmp_path_factory):
    """The folder the setup installs, made as the build makes it: downloads Python and the packages once."""
    work = request.config.cache.mkdir("campuslife-build")
    made = tmp_path_factory.mktemp("만든 것") / "program"
    build.assemble(made, work)
    return made


def pinned(path, sha256):
    return build.Download(path.as_uri(), sha256)


GREETING = "185f8db32271fe25f561a6fc938b2e264306ec304eda518007d1764826381969"
"""The sha256 of b"Hello"."""


def test_a_download_that_differs_from_the_pinned_one_is_refused_and_not_kept(tmp_path):
    (tmp_path / "python.tar.zst").write_bytes(b"Hello!")

    with pytest.raises(build.BuildFailed, match="it is not what was reviewed"):
        build.fetch(pinned(tmp_path / "python.tar.zst", GREETING), tmp_path / "downloads")

    assert list((tmp_path / "downloads").iterdir()) == []


def test_a_kept_download_is_used_again_only_while_it_is_the_pinned_one(tmp_path):
    source = tmp_path / "python.tar.zst"
    source.write_bytes(b"Hello")
    kept = build.fetch(pinned(source, GREETING), tmp_path / "downloads")
    assert kept.read_bytes() == b"Hello"

    kept.write_bytes(b"changed")
    assert build.fetch(pinned(source, GREETING), tmp_path / "downloads").read_bytes() == b"Hello"

    source.unlink()
    assert build.fetch(pinned(source, GREETING), tmp_path / "downloads") == kept


def test_a_package_without_a_licence_stops_the_build(tmp_path):
    info = tmp_path / "site" / "nameless-1.0.dist-info"
    info.mkdir(parents=True)
    (info / "METADATA").write_text("Metadata-Version: 2.4\nName: nameless\nVersion: 1.0\nLicense: MIT\n", encoding="utf-8")

    with pytest.raises(build.BuildFailed, match="nameless"):
        build._collect_licences(tmp_path / "site", tmp_path / "licenses")


def test_every_package_comes_with_the_hash_uv_lock_has_and_none_is_for_development(tmp_path):
    named = build._requirements(tmp_path).read_text(encoding="utf-8")

    requirements = [line for line in named.replace("\\\n", " ").splitlines() if line.strip()]
    assert all("--hash=sha256:" in line for line in requirements)
    names = {line.split()[0].split("==")[0] for line in requirements}
    assert {"fastapi", "pypdfium2", "tzdata", "campuslife_hub", "campuslife_contracts"} <= names and not {"pytest", "httpx", "pyyaml"} & names


def test_the_folder_holds_the_hub_of_this_version_and_nothing_the_hub_does_not_use(program):
    site = program / "python" / "Lib" / "site-packages"

    assert (site / f"campuslife_hub-{build.version()}.dist-info").is_dir()
    assert (site / "campuslife_contracts" / "contract" / "schemas").is_dir()
    assert {path.name for path in program.iterdir()} == {"python", "licenses", "campuslife.ico"}
    for name in ("python.exe", "pythonw.exe", "python312.dll", "vcruntime140.dll", "python312._pth", "DLLs/_sqlite3.pyd", "DLLs/sqlite3.dll"):
        assert (program / "python" / name).is_file(), name
    names = {path.name for path in site.iterdir()}
    assert not names & {"pip", "pytest", "bin", "Scripts", "share"} and not list(program.rglob("*.pdb"))
    assert not [path for path in program.rglob("*.exe") if path.name not in ("python.exe", "pythonw.exe")]
    assert not [path for path in program.rglob("*") if path.is_file() and path.suffix != ".pyc" and str(build.REPOSITORY).encode() in path.read_bytes()]


def test_every_module_is_compiled_so_that_python_writes_none(program):
    unchecked = 0b01
    sources = list((program / "python" / "Lib").rglob("*.py"))
    assert len(sources) > 1000
    for source in sources:
        compiled = Path(importlib.util.cache_from_source(str(source))).read_bytes()
        assert compiled[:4] == importlib.util.MAGIC_NUMBER and struct.unpack("<I", compiled[4:8]) == (unchecked,), source


def test_the_licences_of_python_of_what_it_bundles_and_of_every_package_are_there(program):
    licenses = program / "licenses"
    assert "PYTHON SOFTWARE FOUNDATION LICENSE" in (licenses / "python" / "LICENSE.cpython.txt").read_text(encoding="utf-8", errors="replace")
    packages = {path.name.removesuffix(".dist-info").replace("_", "-") for path in (program / "python" / "Lib" / "site-packages").glob("*.dist-info")}
    packages = {name for name in packages if not name.startswith("campuslife-")}
    assert len(packages) > 20 and packages <= {path.name for path in licenses.iterdir()}
    assert all(any(path.stat().st_size > 100 for path in (licenses / name).rglob("*") if path.is_file()) for name in packages)


def test_the_icon_has_the_app_icons_colours_in_every_size():
    held = icon.ico()
    _, kind, count = struct.unpack_from("<HHH", held)
    widths = [held[6 + 16 * index] or 256 for index in range(count)]

    assert kind == 1 and widths == [16, 20, 24, 32, 40, 48, 64, 128, 256]
    rows = icon.draw(48)
    assert rows[0][0][3] == 0 and rows[4][24] == (0x67, 0x50, 0xA4, 255)
    assert rows[18][24] == (0xFF, 0xFF, 0xFF, 255) and rows[31][16] == (0xEA, 0xDD, 0xFF, 255)


@pytest.mark.skipif(sys.platform == "win32", reason="Windows makes the setup")
def test_elsewhere_the_build_says_it_needs_windows():
    finished = subprocess.run([sys.executable, str(build.HERE / "build.py")], capture_output=True, text=True, timeout=60)

    assert finished.returncode == 1 and "--only-program" in finished.stderr
