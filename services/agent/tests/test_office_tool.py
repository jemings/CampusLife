"""Finding the LibreOffice to convert with (#59 decision 2): serve --libreoffice names soffice, the Hub asks it its
version once at start, and registers the converter only when it answers. A fake tool stands in for soffice."""

import json
import sys
from dataclasses import replace
from pathlib import Path

import pytest
from extract_harness import hub_with
from test_capture_commit import blob_store, device
from test_office_converter import FAKE, deck, expected_env, hwp, seen, tool

from campuslife_hub import ffmpeg_tool, office_tool, pipelines
from campuslife_hub.extract import office
from campuslife_hub.extract.extractors import ALL
from campuslife_hub.extract.limits import MiB
from campuslife_hub.job_runner import ToolStatus
from campuslife_hub.jobs import JobState
from campuslife_hub.office_tool import NOT_SET, OfficeTool, Probed

__all__ = ["blob_store", "device"]

def extensions(tmp_path, behavior="none"):
    """A fake unopkg: the fake soffice answers `list` as unopkg does, and records what it was handed in unopkg.json."""
    return (sys.executable, "-I", str(FAKE), str(tmp_path / "unopkg.json"), behavior)


def unopkg_saw(tmp_path):
    return json.loads((tmp_path / "unopkg.json").read_text(encoding="utf-8"))


LAUNCHER_LOCALE = "LC_CTYPE"
"""isolate starts a program on POSIX through a Python launcher, whose locale coercion (PEP 538) sets LC_CTYPE."""


async def test_a_soffice_that_says_its_version_is_the_tool_the_hub_converts_with(tmp_path):
    probed = await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path))

    assert probed.tool == OfficeTool(tool(tmp_path, "pdf"), "7.6.4.1")
    assert probed.ready
    assert "LibreOffice 7.6.4.1" in probed.said


async def test_the_probe_runs_soffice_in_a_profile_of_its_own_with_no_env_of_the_hub_and_removes_it(tmp_path, monkeypatch):
    monkeypatch.setenv("CAMPUSLIFE_SECRET", "hub only")

    await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path))

    run = seen(tmp_path)
    work = Path(run["cwd"])
    assert run["argv"] == [
        "--headless", "--norestore", "--nolockcheck", f"-env:UserInstallation={(work / 'profile').as_uri()}", "--version",
    ]
    assert {name: value for name, value in run["env"].items() if name != LAUNCHER_LOCALE} == expected_env(work)
    assert not work.exists()


def printing(tmp_path, text):
    """A tool that prints text and exits 0."""
    script = tmp_path / "prints.py"
    script.write_text(f"print({text!r})\n", encoding="utf-8")
    return (sys.executable, "-I", str(script))


@pytest.mark.parametrize(("make", "said"), [
    (lambda tmp_path: (str(tmp_path / "no-soffice"),), "cannot be started"),
    (lambda tmp_path: tool(tmp_path, "fail"), "--version exited 3: soffice.bin: fatal error"),
    (lambda tmp_path: tool(tmp_path, "no_version"), "no LibreOffice version"),
    (lambda tmp_path: printing(tmp_path, "LibreOffice " + "1." * 40 + "1 60(Build:1)"), "printed a version this Hub cannot use"),
])
async def test_a_soffice_that_does_not_say_its_version_is_not_used(tmp_path, make, said):
    probed = await office_tool.probe(make(tmp_path), extensions(tmp_path))

    assert (probed.tool, probed.ready) == (None, False)
    assert said in probed.said


async def test_a_soffice_that_does_not_answer_in_time_is_not_used(tmp_path, monkeypatch):
    monkeypatch.setattr(office_tool, "PROBE_TIMEOUT_S", 2.0)

    probed = await office_tool.probe(tool(tmp_path, "hang"), extensions(tmp_path))

    assert probed.tool is None
    assert "2.0s" in probed.said


async def test_a_soffice_that_needs_more_memory_than_a_conversion_may_have_is_not_used(tmp_path, monkeypatch):
    """The probe runs under the converter's memory bound, as a conversion does."""
    monkeypatch.setattr(office, "LIMITS", replace(office.LIMITS, mem_bytes=256 * MiB))

    probed = await office_tool.probe(tool(tmp_path, "hog"), extensions(tmp_path))

    assert not probed.ready, probed.said


async def test_the_version_is_the_numbers_after_libreoffice(tmp_path):
    probed = await office_tool.probe(printing(tmp_path, "LibreOffice 7.6.4.1-rc2 60(Build:1)"), extensions(tmp_path))

    assert probed.tool == OfficeTool(printing(tmp_path, ""), "7.6.4.1")


async def test_a_probe_that_breaks_leaves_the_hub_without_the_converter_rather_than_unable_to_start(tmp_path, monkeypatch):
    async def breaking(*arguments, **options):
        raise RuntimeError("the killed program did not end")

    monkeypatch.setattr(office_tool.isolate, "run", breaking)

    probed = await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path))

    assert not probed.ready
    assert "RuntimeError: the killed program did not end" in probed.said


async def test_a_hub_that_gains_libreoffice_renders_the_decks_it_already_holds(db, device, blob_store, tmp_path):
    """#6 PR2's catch-up: the files a Hub holds get the renditions it can make once soffice is set."""
    before = hub_with(db, blob_store, device, tmp_path, base=ALL, registry=pipelines.default_registry(web_snapshots=False))
    await before.capture(("deck.pptx", deck(tmp_path)))
    await before.settle()
    assert await before.artifacts("rendition") == []

    probed = await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path))
    after = hub_with(db, blob_store, device, tmp_path, base=ALL, registry=pipelines.default_registry(web_snapshots=False, office=probed))

    assert await after.runner.catch_up() == 1
    await after.settle()

    [job] = await after.jobs("render.libreoffice")
    assert job.state is JobState.SUCCEEDED
    assert len(await after.artifacts("rendition")) == 1


async def test_no_libreoffice_given_is_said_once_and_probes_nothing():
    probed = await office_tool.probe(None, ())

    assert probed == NOT_SET
    assert "--libreoffice" in probed.said
    assert not probed.hwp_ready
    assert "HWP and HWPX files get no PDF rendition" in probed.hwp_said


def test_the_registry_converts_with_a_libreoffice_that_answered_and_says_so():
    found = office_tool.Probed(OfficeTool(("/opt/soffice",), "7.6.4.1"), "LibreOffice 7.6.4.1 at /opt/soffice")

    registry = pipelines.default_registry(web_snapshots=False, office=found)

    assert "render.libreoffice" in registry.job_types
    assert registry.pipeline("render.libreoffice").version.startswith("libreoffice-1_7.6.4.1+L")
    assert registry.tools == {
        "libreoffice": ToolStatus(True, "LibreOffice 7.6.4.1 at /opt/soffice"), "h2orestart": found.hwp_status(), "ffmpeg": ffmpeg_tool.NOT_SET.status(),
    }
    assert not registry.tools["h2orestart"].ready
    assert "render.libreoffice_hwp" not in registry.job_types


@pytest.mark.parametrize("probed", [NOT_SET, office_tool.Probed(None, "LibreOffice at /opt/soffice is not used: --version exited 3")])
def test_without_a_libreoffice_that_answered_no_converter_is_registered_and_the_registry_says_why(probed):
    registry = pipelines.default_registry(web_snapshots=False, office=probed)

    assert not any(job_type.startswith("render.") for job_type in registry.job_types)
    assert registry.job_types == pipelines.default_registry(web_snapshots=False).job_types
    assert registry.tools == {
        "libreoffice": ToolStatus(False, probed.said), "h2orestart": ToolStatus(False, probed.hwp_said), "ffmpeg": ffmpeg_tool.NOT_SET.status(),
    }


async def test_a_deck_gets_no_render_job_when_the_probe_failed(db, device, blob_store, tmp_path):
    registry = pipelines.default_registry(web_snapshots=False, office=await office_tool.probe(tool(tmp_path, "fail"), extensions(tmp_path)))
    hub = hub_with(db, blob_store, device, tmp_path, base=ALL, registry=registry)
    await hub.capture(("deck.pptx", deck(tmp_path)))

    await hub.settle()

    assert [job.job_type for job in await hub.jobs()] == ["capture.ingest", "identify", "extract.pptx"]
    assert await hub.artifacts("rendition") == []


async def test_a_deck_gets_a_rendition_when_the_probe_found_libreoffice(db, device, blob_store, tmp_path):
    registry = pipelines.default_registry(web_snapshots=False, office=await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path)))
    hub = hub_with(db, blob_store, device, tmp_path, base=ALL, registry=registry)
    await hub.capture(("deck.pptx", deck(tmp_path)))

    await hub.settle()

    assert len(await hub.artifacts("rendition")) == 1


async def test_h2orestart_installed_for_every_user_adds_its_version_to_the_tool(tmp_path):
    probed = await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path, "h2orestart"))

    assert probed.tool == OfficeTool(tool(tmp_path, "pdf"), "7.6.4.1", "0.8.1")
    assert probed.ready and probed.hwp_ready
    assert "H2Orestart 0.8.1" in probed.hwp_said


async def test_unopkg_lists_the_shared_extensions_in_a_profile_of_its_own_with_no_env_of_the_hub_and_removes_it(tmp_path, monkeypatch):
    monkeypatch.setenv("CAMPUSLIFE_SECRET", "hub only")

    await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path, "h2orestart"))

    run = unopkg_saw(tmp_path)
    work = Path(run["cwd"])
    assert run["argv"] == ["list", "--shared", f"-env:UserInstallation={(work / 'profile').as_uri()}"]
    assert {name: value for name, value in run["env"].items() if name != LAUNCHER_LOCALE} == expected_env(work)
    assert not work.exists()


@pytest.mark.parametrize(("behavior", "said"), [
    ("none", "unopkg list --shared does not list ebandal.libreoffice.H2Orestart"),
    ("other", "unopkg list --shared does not list ebandal.libreoffice.H2Orestart"),
    ("unregistered", "is registered: no"),
    ("partly", "is registered: unknown"),
    ("no_version", "printed no version of H2Orestart"),
    ("bad_version", "printed a version of H2Orestart this Hub cannot use"),
    ("fail", "unopkg list --shared exited 1: ERROR: unopkg failed"),
])
async def test_without_a_registered_h2orestart_hwp_gets_no_converter_and_office_files_still_do(tmp_path, behavior, said):
    probed = await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path, behavior))

    assert probed.tool == OfficeTool(tool(tmp_path, "pdf"), "7.6.4.1")
    assert probed.ready and not probed.hwp_ready
    assert said in probed.hwp_said
    assert "HWP and HWPX files get no PDF rendition" in probed.hwp_said


async def test_an_unopkg_that_cannot_be_started_leaves_hwp_without_a_converter(tmp_path):
    probed = await office_tool.probe(tool(tmp_path, "pdf"), (str(tmp_path / "no-unopkg"),))

    assert probed.ready and not probed.hwp_ready
    assert "no-unopkg" in probed.hwp_said and "cannot be started" in probed.hwp_said


async def test_an_unopkg_that_does_not_answer_in_time_leaves_hwp_without_a_converter(tmp_path, monkeypatch):
    monkeypatch.setattr(office_tool, "PROBE_TIMEOUT_S", 2.0)

    probed = await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path, "hang"))

    assert probed.ready and not probed.hwp_ready
    assert "2.0s" in probed.hwp_said


async def test_an_unopkg_that_needs_more_memory_than_a_conversion_may_have_leaves_hwp_without_a_converter(tmp_path, monkeypatch):
    monkeypatch.setattr(office, "LIMITS", replace(office.LIMITS, mem_bytes=256 * MiB))

    probed = await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path, "hog"))

    assert not probed.hwp_ready, probed.hwp_said


async def test_unopkg_is_not_asked_when_soffice_did_not_answer(tmp_path):
    probed = await office_tool.probe(tool(tmp_path, "fail"), extensions(tmp_path, "h2orestart"))

    assert not probed.ready and not probed.hwp_ready
    assert not (tmp_path / "unopkg.json").exists()
    assert "HWP and HWPX files get no PDF rendition" in probed.hwp_said


def test_unopkg_is_the_one_in_the_folder_of_soffice():
    assert office_tool.unopkg_beside(Path("/usr/bin/soffice")) == Path("/usr/bin/unopkg")
    assert office_tool.unopkg_beside(Path("C:/LibreOffice/program/soffice.exe")) == Path("C:/LibreOffice/program/unopkg.exe")
    assert office_tool.unopkg_beside(Path("C:/LibreOffice/program/soffice.com")) == Path("C:/LibreOffice/program/unopkg.com")


def test_the_registry_converts_hwp_with_the_h2orestart_the_probe_found_and_says_so():
    found = Probed(OfficeTool(("/opt/soffice",), "7.6.4.1", "0.8.1"), "LibreOffice 7.6.4.1 at /opt/soffice", "H2Orestart 0.8.1")

    registry = pipelines.default_registry(web_snapshots=False, office=found)

    assert {"render.libreoffice", "render.libreoffice_hwp"} <= set(registry.job_types)
    assert registry.pipeline("render.libreoffice_hwp").version.startswith("libreoffice_hwp-1_7.6.4.1_h2orestart_0.8.1+L")
    assert registry.tools["h2orestart"] == ToolStatus(True, "H2Orestart 0.8.1")


@pytest.mark.parametrize(("behavior", "renditions"), [("none", 0), ("h2orestart", 1)])
async def test_an_hwp_gets_a_rendition_when_the_probe_found_h2orestart_and_none_without_it(db, device, blob_store, tmp_path, behavior, renditions):
    probed = await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path, behavior))
    hub = hub_with(db, blob_store, device, tmp_path, base=ALL, registry=pipelines.default_registry(web_snapshots=False, office=probed))
    await hub.capture(("report.hwp", hwp(tmp_path)))

    await hub.settle()

    assert len(await hub.artifacts("rendition")) == renditions


PARTLY_REGISTERED = """All deployed shared extensions:

Identifier: ebandal.libreoffice.H2Orestart
  Version: 0.8.1
  URL: vnd.sun.star.expand:$UNO_SHARED_PACKAGES_CACHE/uno_packages/b.tmp_/H2Orestart.oxt
  is registered: unknown
  Media-Type: application/vnd.sun.star.package-bundle
  Description: HWP and HWPX import
  bundled Packages: {
    URL: vnd.sun.star.expand:$UNO_SHARED_PACKAGES_CACHE/uno_packages/b.tmp_/H2Orestart.oxt/H2Orestart.jar
    is registered: no
    Media-Type: application/vnd.sun.star.uno-component;type=Java
    Description:

    URL: vnd.sun.star.expand:$UNO_SHARED_PACKAGES_CACHE/uno_packages/b.tmp_/H2Orestart.oxt/registry/H2Orestart_filters.xcu
    is registered: yes
    Media-Type: application/vnd.sun.star.configuration-data
    Description:

  }

"""
"""A bundle whose items disagree is "unknown" (its Java component unregistered, its filters registered); each item
prints its own registered line two levels under it, the last one "yes"."""


def test_the_fields_of_an_extension_are_its_own_and_not_its_bundled_items():
    fields = office.listed(PARTLY_REGISTERED.encode(), office.H2ORESTART)

    assert (fields["is registered"], fields["Version"]) == ("unknown", "0.8.1")


async def test_a_partly_registered_h2orestart_is_not_ready(tmp_path):
    probed = await office_tool.probe(tool(tmp_path, "pdf"), printing(tmp_path, PARTLY_REGISTERED))

    assert probed.ready
    assert not probed.hwp_ready, probed.hwp_said
    assert "is registered: unknown" in probed.hwp_said


async def test_an_h2orestart_registered_itself_is_ready_whatever_its_last_item_says(tmp_path):
    probed = await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path, "items_disagree"))

    assert probed.hwp_ready, probed.hwp_said
    assert probed.tool.h2orestart == "0.8.1"


async def test_an_unopkg_run_that_breaks_leaves_hwp_without_a_converter_and_the_hub_starting(tmp_path, monkeypatch):
    """The probe's rule for soffice (PR2) holds for unopkg: whatever goes wrong costs HWP only."""
    run = office_tool.isolate.run
    calls = []

    async def second_breaks(argv, **options):
        calls.append(argv)
        if len(calls) == 2:
            raise RuntimeError("unopkg broke")
        return await run(argv, **options)

    monkeypatch.setattr(office_tool.isolate, "run", second_breaks)

    probed = await office_tool.probe(tool(tmp_path, "pdf"), extensions(tmp_path, "h2orestart"))

    assert probed.ready and not probed.hwp_ready
    assert "RuntimeError: unopkg broke" in probed.hwp_said
    pipelines.default_registry(web_snapshots=False, office=probed)
