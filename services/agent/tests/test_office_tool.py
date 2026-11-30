"""Finding the LibreOffice to convert with (#59 decision 2): serve --libreoffice names soffice, the Hub asks it its
version once at start, and registers the converter only when it answers. A fake tool stands in for soffice."""

from pathlib import Path

import pytest
from extract_harness import hub_with
from test_capture_commit import blob_store, device
from test_office_converter import deck, expected_env, seen, tool

from campuslife_hub import office_tool, pipelines
from campuslife_hub.extract.extractors import ALL
from campuslife_hub.job_runner import ToolStatus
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


@pytest.mark.parametrize(("make", "said"), [
    (lambda tmp_path: (str(tmp_path / "no-soffice"),), "cannot be started"),
    (lambda tmp_path: tool(tmp_path, "fail"), "fatal error"),
    (lambda tmp_path: tool(tmp_path, "no_version"), "no LibreOffice version"),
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
