"""One VERSION at the root is the version of the Hub and of the Android app (#286 decision 12).

Each side is asked through its own build, on a copy of the sources: the Hub for the wheel uv builds, the app for the
manifest Gradle merges. The tests marked gradle need the Gradle of apps/android/gradle/libs.versions.toml and an Android
SDK, so they run only with CAMPUSLIFE_GRADLE=1, as CI's android job sets it: a runner's own Gradle is another one.
"""

import email
import os
import shutil
import subprocess
import tomllib
import xml.etree.ElementTree as ElementTree
import zipfile
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[3]
HUB = "services/agent"
APP = "apps/android"

VERSIONS = [
    (b"0.1.0\n", "0.1.0", 1_000),
    (b"0.0.1", "0.0.1", 1),
    (b"1.2.3\r\n", "1.2.3", 1_002_003),
    (b"12.999.999\n", "12.999.999", 12_999_999),
    (b"2100.0.0\n", "2100.0.0", 2_100_000_000),
]
NOT_VERSIONS = [
    b"", b"0.0.0\n", b"1.2\n", b"1.2.3.4\n", b"1.1000.0\n", b"1.0.1000\n", b"2100.0.1\n", b"9999.0.0\n", b"01.2.3\n",
    b"v1.2.3\n", b"1.2.3-rc1\n", b"1.2.3\n\n", b" 1.2.3\n", "１.2.3\n".encode(), b"\xff\xfe1\x00", None,
]

needs_uv = pytest.mark.skipif(shutil.which("uv") is None, reason="needs uv to build the wheel")


def copy_of(sources: str, to: Path) -> Path:
    """The repository's sources folder and VERSION, at their places below to."""
    left = shutil.ignore_patterns(".venv", "build", ".gradle", ".kotlin", "tests", "__pycache__", ".pytest_cache")
    shutil.copytree(ROOT / sources, to / sources, ignore=left)
    shutil.copy(ROOT / "VERSION", to / "VERSION")
    return to


def put(content: bytes | None, tree: Path) -> None:
    (tree / "VERSION").unlink(missing_ok=True)
    if content is not None:
        (tree / "VERSION").write_bytes(content)


def said(run: subprocess.CompletedProcess) -> str:
    return run.stdout + run.stderr


def run(*command: str | Path) -> subprocess.CompletedProcess:
    return subprocess.run([str(part) for part in command], capture_output=True, text=True, encoding="utf-8", errors="replace")


def wheel_of(tree: Path, *how: str) -> subprocess.CompletedProcess:
    shutil.rmtree(tree / "out", ignore_errors=True)
    return run("uv", "build", *how, "--out-dir", tree / "out", tree / HUB)


def version_in_wheel(tree: Path) -> str:
    (wheel,) = (tree / "out").glob("*.whl")
    with zipfile.ZipFile(wheel) as opened:
        (metadata,) = [name for name in opened.namelist() if name.endswith(".dist-info/METADATA")]
        return email.message_from_bytes(opened.read(metadata))["Version"]


@pytest.fixture(scope="module")
def hub_tree(tmp_path_factory) -> Path:
    return copy_of(HUB, tmp_path_factory.mktemp("hub"))


@needs_uv
@pytest.mark.parametrize(("content", "version"), [(content, version) for content, version, _ in VERSIONS])
def test_the_hubs_wheel_has_the_version_of_the_file(hub_tree, content, version):
    put(content, hub_tree)
    built = wheel_of(hub_tree, "--wheel")
    assert built.returncode == 0, said(built)
    assert version_in_wheel(hub_tree) == version


@needs_uv
@pytest.mark.parametrize("content", NOT_VERSIONS)
def test_the_hubs_build_stops_at_what_is_no_version_and_names_the_file(hub_tree, content):
    put(content, hub_tree)
    built = wheel_of(hub_tree, "--wheel")
    assert built.returncode != 0
    assert str(hub_tree / "VERSION") in said(built)


@needs_uv
def test_the_wheel_built_through_an_sdist_has_the_version_although_the_file_stays_outside(hub_tree):
    put(b"1.2.3\n", hub_tree)
    built = wheel_of(hub_tree)
    assert built.returncode == 0, said(built)
    assert version_in_wheel(hub_tree) == "1.2.3"


@needs_uv
def test_a_new_version_asks_for_no_edit_of_the_lock_file_and_reaches_an_environment_that_is_there(tmp_path):
    tree = copy_of("packages/api-contracts", copy_of(HUB, tmp_path))
    asked = "from importlib.metadata import version; print(version('campuslife-hub'))"
    for content in (b"1.2.3\n", b"1.2.4\n"):
        put(content, tree)
        told = run("uv", "run", "--frozen", "--no-dev", "--project", tree / HUB, "python", "-c", asked)
        assert told.stdout.split() == [content.decode().strip()], said(told)
    lock = tomllib.loads((tree / HUB / "uv.lock").read_text(encoding="utf-8"))
    (hub,) = [package for package in lock["package"] if package["name"] == "campuslife-hub"]
    assert "version" not in hub, "uv.lock records the Hub's version, so VERSION is not the only place it is written"


@pytest.fixture(scope="module")
def both_trees(tmp_path_factory) -> Path:
    if not os.environ.get("CAMPUSLIFE_GRADLE"):
        pytest.skip("CAMPUSLIFE_GRADLE is not set")
    return copy_of(APP, copy_of(HUB, tmp_path_factory.mktemp("both")))


def merged_manifest(tree: Path) -> subprocess.CompletedProcess:
    shutil.rmtree(tree / APP / "app/build/intermediates", ignore_errors=True)
    return run("gradle", "-p", tree / APP, ":app:processReleaseMainManifest")


def version_in_manifest(tree: Path) -> tuple[str, int]:
    (path,) = (tree / APP / "app/build/intermediates/merged_manifest/release").rglob("AndroidManifest.xml")
    manifest, android = ElementTree.parse(path).getroot(), "{http://schemas.android.com/apk/res/android}"
    return manifest.attrib[f"{android}versionName"], int(manifest.attrib[f"{android}versionCode"])


@pytest.mark.gradle
@pytest.mark.parametrize(("content", "version", "code"), VERSIONS)
def test_the_app_and_the_hub_have_the_one_version_and_android_its_code(both_trees, content, version, code):
    put(content, both_trees)
    app, hub = merged_manifest(both_trees), wheel_of(both_trees, "--wheel")
    assert app.returncode == 0, said(app)
    assert hub.returncode == 0, said(hub)
    assert version_in_manifest(both_trees) == (version, code)
    assert version_in_wheel(both_trees) == version


@pytest.mark.gradle
@pytest.mark.parametrize("content", NOT_VERSIONS)
def test_the_apps_build_stops_at_what_is_no_version_and_names_the_file(both_trees, content):
    put(content, both_trees)
    built = merged_manifest(both_trees)
    assert built.returncode != 0
    assert str(both_trees / "VERSION") in said(built)
