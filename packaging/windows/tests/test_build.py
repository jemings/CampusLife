"""The build: its downloads are the ones pinned, and what it makes is a whole folder. The setup is tried in test_setup.py."""

import hashlib
import importlib.util
import io
import json
import re
import struct
import subprocess
import sys
import tarfile
from pathlib import Path

import build
import icon
import pytest
import zstandard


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


def packed(path, files, compress=lambda data: data, mode="w"):
    held = io.BytesIO()
    with tarfile.open(fileobj=held, mode=mode) as tar:
        for name, text in files.items():
            member = tarfile.TarInfo(name)
            member.size = len(text.encode())
            tar.addfile(member, io.BytesIO(text.encode()))
    path.write_bytes(compress(held.getvalue()))
    return path


def python_archive(path, magic=importlib.util.MAGIC_NUMBER, without=None):
    """As much of a Python as the build looks at."""
    licences = {f"python/licenses/LICENSE.{name}.txt": "its licence" for name in build.BUNDLED if name != without}
    description = json.dumps({"python_bytecode_magic_number": magic.hex()})
    return packed(path, {"python/PYTHON.json": description, "python/install/python.exe": "", **licences}, zstandard.ZstdCompressor().compress)


def test_a_python_with_the_licence_of_all_it_bundles_is_unpacked(tmp_path):
    build._unpack_python(python_archive(tmp_path / "python.tar.zst"), tmp_path / "program")

    assert (tmp_path / "program" / "python" / "python.exe").is_file()


def test_a_python_without_the_licence_of_what_it_bundles_stops_the_build(tmp_path):
    with pytest.raises(build.BuildFailed, match="no licence of openssl-3"):
        build._unpack_python(python_archive(tmp_path / "python.tar.zst", without="openssl-3"), tmp_path / "program")


def test_a_python_of_another_version_than_the_one_that_compiles_stops_the_build(tmp_path):
    with pytest.raises(build.BuildFailed, match="does not compile for the Python of"):
        build._unpack_python(python_archive(tmp_path / "python.tar.zst", magic=b"\0\0\r\n"), tmp_path / "program")


def test_a_package_that_comes_only_as_source_runs_nothing_and_stops_the_build(tmp_path):
    """Building it would run its own code. This one needs no download for that."""
    ran = tmp_path / "ran"
    source = packed(
        tmp_path / "sourceonly-1.0.tar.gz",
        {
            "sourceonly-1.0/PKG-INFO": "Metadata-Version: 2.1\nName: sourceonly\nVersion: 1.0\n",
            "sourceonly-1.0/pyproject.toml": '[build-system]\nrequires = []\nbuild-backend = "backend"\nbackend-path = ["."]\n\n[project]\nname = "sourceonly"\nversion = "1.0"\n',
            "sourceonly-1.0/backend.py": f"open({str(ran)!r}, 'w').close()\n",
        },
        mode="w:gz",
    )
    requirements = tmp_path / "requirements.txt"
    digest = hashlib.sha256(source.read_bytes()).hexdigest()
    requirements.write_text(f"sourceonly @ {source.as_uri()} --hash=sha256:{digest}\n", encoding="utf-8")

    with pytest.raises(build.BuildFailed):
        build._install_packages(requirements, tmp_path / "site")

    assert not ran.exists()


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


def names_in_the_setup(constant):
    script = (build.HERE / "campuslife.iss").read_text(encoding="utf-8-sig")
    [names] = re.findall(rf"^  {constant} = '([^']+)';$", script, re.MULTILINE)
    return set(names.split(","))


def test_the_setup_knows_the_users_data_by_the_names_the_hub_gives_it():
    source = build.HUB / "src" / "campuslife_hub"
    spec = importlib.util.spec_from_file_location("data_root", source / "data_root.py")
    data_root = sys.modules["data_root"] = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(data_root)
    root = Path("root")
    layout = data_root.Layout(root)
    in_a_root = {getattr(layout, name).relative_to(root).parts[0] for name, held in vars(data_root.Layout).items() if isinstance(held, property)}
    backup = dict(re.findall(r'^(MARKER|GENERATIONS|BLOBS|SNAPSHOT) = "([^"]+)"$', (source / "backup.py").read_text(encoding="utf-8"), re.MULTILINE))

    assert names_in_the_setup("PutThereByTheHub") == in_a_root | {backup["MARKER"], backup["GENERATIONS"], backup["BLOBS"]}
    assert names_in_the_setup("DataFolders") == {layout.database.parent.name, layout.blobs.name, backup["GENERATIONS"], backup["BLOBS"]}
    assert names_in_the_setup("BackupMarker") == {backup["MARKER"]}
    assert layout.database.name == backup["SNAPSHOT"] == "campuslife.sqlite3"
    assert 'f"campuslife-schema-{schema}.sqlite3"' in (source / "migration_copy.py").read_text(encoding="utf-8")


def test_the_folder_holds_nothing_that_the_setup_takes_for_the_users_data(program):
    """It would refuse every update and removal (NoDataInTheFolder in campuslife.iss)."""
    folders, marker = names_in_the_setup("DataFolders"), names_in_the_setup("BackupMarker")
    for path in program.rglob("*"):
        name = path.name.lower()
        assert name not in (folders if path.is_dir() else marker), path
        assert not (name.startswith("campuslife") and name.endswith(".sqlite3")), path
    at_the_top = {path.name.lower() for folder in (program, program / "python") for path in folder.iterdir()}
    assert not at_the_top & names_in_the_setup("PutThereByTheHub")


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
