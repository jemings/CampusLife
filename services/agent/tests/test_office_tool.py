"""Finding the LibreOffice to convert with (#59 decision 2): serve --libreoffice names soffice, the Hub asks it its
version once at start, and registers the converter only when it answers. A fake tool stands in for soffice."""

import sys
from dataclasses import replace
from pathlib import Path

import pytest
from extract_harness import hub_with
from test_capture_commit import blob_store, device
from test_office_converter import deck, expected_env, seen, tool

from campuslife_hub import office_tool, pipelines
from campuslife_hub.extract import office
from campuslife_hub.extract.extractors import ALL
from campuslife_hub.extract.limits import MiB
from campuslife_hub.job_runner import ToolStatus
from campuslife_hub.jobs import JobState
from campuslife_hub.office_tool import NOT_SET, OfficeTool

__all__ = ["blob_store", "device"]

LAUNCHER_LOCALE = "LC_CTYPE"
"""isolate starts a program on POSIX through a Python launcher, whose locale coercion (PEP 538) sets LC_CTYPE."""


async def test_a_soffice_that_says_its_version_is_the_tool_the_hub_converts_with(tmp_path):
    probed = await office_tool.probe(tool(tmp_path, "pdf"))

    assert probed.tool == OfficeTool(tool(tmp_path, "pdf"), "7.6.4.1")
    assert probed.ready
    assert "LibreOffice 7.6.4.1" in probed.said


async def test_the_probe_runs_soffice_in_a_profile_of_its_own_with_no_env_of_the_hub_and_removes_it(tmp_path, monkeypatch):
    monkeypatch.setenv("CAMPUSLIFE_SECRET", "hub only")

    await office_tool.probe(tool(tmp_path, "pdf"))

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
    probed = await office_tool.probe(make(tmp_path))

    assert (probed.tool, probed.ready) == (None, False)
    assert said in probed.said


async def test_a_soffice_that_does_not_answer_in_time_is_not_used(tmp_path, monkeypatch):
    monkeypatch.setattr(office_tool, "PROBE_TIMEOUT_S", 2.0)

    probed = await office_tool.probe(tool(tmp_path, "hang"))

    assert probed.tool is None
    assert "2.0s" in probed.said


async def test_a_soffice_that_needs_more_memory_than_a_conversion_may_have_is_not_used(tmp_path, monkeypatch):
    """The probe runs under the converter's memory bound, as a conversion does."""
    monkeypatch.setattr(office, "LIMITS", replace(office.LIMITS, mem_bytes=256 * MiB))

    probed = await office_tool.probe(tool(tmp_path, "hog"))

    assert not probed.ready, probed.said


async def test_the_version_is_the_numbers_after_libreoffice(tmp_path):
    probed = await office_tool.probe(printing(tmp_path, "LibreOffice 7.6.4.1-rc2 60(Build:1)"))

    assert probed.tool == OfficeTool(printing(tmp_path, ""), "7.6.4.1")


async def test_a_probe_that_breaks_leaves_the_hub_without_the_converter_rather_than_unable_to_start(tmp_path, monkeypatch):
    async def breaking(*arguments, **options):
        raise RuntimeError("the killed program did not end")

    monkeypatch.setattr(office_tool.isolate, "run", breaking)

    probed = await office_tool.probe(tool(tmp_path, "pdf"))

    assert not probed.ready
    assert "RuntimeError: the killed program did not end" in probed.said


async def test_a_hub_that_gains_libreoffice_renders_the_decks_it_already_holds(db, device, blob_store, tmp_path):
    """#6 PR2's catch-up: the files a Hub holds get the renditions it can make once soffice is set."""
    before = hub_with(db, blob_store, device, tmp_path, base=ALL, registry=pipelines.default_registry(web_snapshots=False))
    await before.capture(("deck.pptx", deck(tmp_path)))
    await before.settle()
    assert await before.artifacts("rendition") == []

    probed = await office_tool.probe(tool(tmp_path, "pdf"))
    after = hub_with(db, blob_store, device, tmp_path, base=ALL, registry=pipelines.default_registry(web_snapshots=False, office=probed))

    assert await after.runner.catch_up() == 1
    await after.settle()

    [job] = await after.jobs("render.libreoffice")
    assert job.state is JobState.SUCCEEDED
    assert len(await after.artifacts("rendition")) == 1


async def test_no_libreoffice_given_is_said_once_and_probes_nothing():
    probed = await office_tool.probe(None)

    assert probed == NOT_SET
    assert "--libreoffice" in probed.said


def test_the_registry_converts_with_a_libreoffice_that_answered_and_says_so():
    found = office_tool.Probed(OfficeTool(("/opt/soffice",), "7.6.4.1"), "LibreOffice 7.6.4.1 at /opt/soffice")

    registry = pipelines.default_registry(web_snapshots=False, office=found)

    assert "render.libreoffice" in registry.job_types
    assert registry.pipeline("render.libreoffice").version.startswith("libreoffice-1_7.6.4.1+L")
    assert registry.tools == {"libreoffice": ToolStatus(True, "LibreOffice 7.6.4.1 at /opt/soffice")}


@pytest.mark.parametrize("probed", [NOT_SET, office_tool.Probed(None, "LibreOffice at /opt/soffice is not used: --version exited 3")])
def test_without_a_libreoffice_that_answered_no_converter_is_registered_and_the_registry_says_why(probed):
    registry = pipelines.default_registry(web_snapshots=False, office=probed)

    assert not any(job_type.startswith("render.") for job_type in registry.job_types)
    assert registry.job_types == pipelines.default_registry(web_snapshots=False).job_types
    assert registry.tools == {"libreoffice": ToolStatus(False, probed.said)}


async def test_a_deck_gets_no_render_job_when_the_probe_failed(db, device, blob_store, tmp_path):
    registry = pipelines.default_registry(web_snapshots=False, office=await office_tool.probe(tool(tmp_path, "fail")))
    hub = hub_with(db, blob_store, device, tmp_path, base=ALL, registry=registry)
    await hub.capture(("deck.pptx", deck(tmp_path)))

    await hub.settle()

    assert [job.job_type for job in await hub.jobs()] == ["capture.ingest", "identify", "extract.pptx"]
    assert await hub.artifacts("rendition") == []


async def test_a_deck_gets_a_rendition_when_the_probe_found_libreoffice(db, device, blob_store, tmp_path):
    registry = pipelines.default_registry(web_snapshots=False, office=await office_tool.probe(tool(tmp_path, "pdf")))
    hub = hub_with(db, blob_store, device, tmp_path, base=ALL, registry=registry)
    await hub.capture(("deck.pptx", deck(tmp_path)))

    await hub.settle()

    assert len(await hub.artifacts("rendition")) == 1
