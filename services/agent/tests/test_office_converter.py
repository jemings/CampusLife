"""The LibreOffice converter (#59 decision 1, 3-6, 13): soffice runs from the child, in a profile of its job's own,
on a copy of the Blob, and what it does maps to one outcome. A fake tool stands in for soffice (fake_soffice.py)."""

import hashlib
import json
import os
import signal
import sys
from dataclasses import replace
from pathlib import Path
from xml.etree import ElementTree

import pytest
from extract_harness import TEST_LIMITS, hub_with
from office_files import cell, docx, paragraph, pptx, row, shape, worksheet, xlsx
from test_capture_commit import blob_store, device, feed

from campuslife_hub.extract import office
from campuslife_hub.extract.extractors import Extractor, libreoffice
from campuslife_hub.extract.framework import Files
from campuslife_hub.extract.limits import Limits
from campuslife_hub.jobs import JobState, OutcomeCode

__all__ = ["blob_store", "device"]

FAKE = Path(__file__).with_name("fake_soffice.py")
WINDOWS = sys.platform == "win32"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def tool(tmp_path, behavior):
    return (sys.executable, "-I", str(FAKE), str(tmp_path / "seen.json"), behavior)


def seen(tmp_path):
    return json.loads((tmp_path / "seen.json").read_text(encoding="utf-8"))


def same_path(seen, expected):
    """Windows may give the same directory by its short name or in another case."""
    return os.path.normcase(os.path.realpath(seen)) == os.path.normcase(os.path.realpath(expected))


def deck(tmp_path):
    return pptx(tmp_path / "deck.pptx", [{"shapes": shape(["1강"], placeholder="title")}]).read_bytes()


def converting(db, blob_store, device, tmp_path, behavior, limits=TEST_LIMITS):
    return hub_with(db, blob_store, device, tmp_path, libreoffice(tool(tmp_path, behavior), "7.6.4.1"), base=(), limits=limits)


async def test_a_deck_becomes_a_rendition_of_the_pdf_soffice_wrote(db, device, blob_store, tmp_path):
    data = deck(tmp_path)
    hub = converting(db, blob_store, device, tmp_path, "pdf")
    await hub.capture(("deck.pptx", data))

    await hub.settle()

    [job] = await hub.jobs("render.libreoffice")
    assert job.state is JobState.SUCCEEDED
    [rendition] = await hub.artifacts("rendition")
    pdf = b"%PDF-1.7\n%" + data + b"\n%%EOF\n"
    assert (rendition["subject_ref"], rendition["content_blob"]) == (f"blob:{sha(data)}", sha(pdf))
    assert rendition["pipeline_version"].startswith("libreoffice-1_7.6.4.1+L")
    assert blob_store.path_of(rendition["content_blob"]).read_bytes() == pdf
    assert not (tmp_path / "work" / job.id).exists()
    [sent] = [row["data"] for row in await feed(db) if row["entity"] == "artifact" and row["id"] == rendition["id"]]
    assert (sent["artifact_type"], sent["subject_ref"], sent["content_blob"]) == ("rendition", f"blob:{sha(data)}", sha(pdf))


SETTINGS = {
    ("/org.openoffice.Office.Common/Security/Scripting", "DisableMacrosExecution", "true"),
    ("/org.openoffice.Office.Common/Security/Scripting", "BlockUntrustedRefererLinks", "true"),
    ("/org.openoffice.Office.Common/Security/Scripting", "DisableActiveContent", "true"),
    ("/org.openoffice.Office.Writer/Content/Update", "Link", "2"),
    ("/org.openoffice.Office.Calc/Content/Update", "Link", "1"),
    ("/org.openoffice.Office.Calc/Formula/Load", "OOXMLRecalcMode", "1"),
}
OOR = "{http://openoffice.org/2001/registry}"


def settings(xcu):
    """(path, name, value) of each item of a registrymodifications.xcu, each fused."""
    root = ElementTree.fromstring(xcu)
    found = set()
    for item in root.iter("item"):
        for prop in item.iter("prop"):
            assert prop.get(f"{OOR}op") == "fuse"
            found.add((item.get(f"{OOR}path"), prop.get(f"{OOR}name"), prop.find("value").text))
    return found


def expected_env(work):
    if sys.platform == "win32":
        return {**{name: os.environ[name] for name in ("SYSTEMROOT", "WINDIR") if name in os.environ}, "TEMP": str(work), "TMP": str(work)}
    return {"HOME": str(work), "TMPDIR": str(work)}


async def test_soffice_gets_a_profile_of_its_job_a_copy_of_the_blob_and_no_env_of_the_hub(db, device, blob_store, tmp_path, monkeypatch):
    monkeypatch.setenv("CAMPUSLIFE_SECRET", "hub only")
    data = deck(tmp_path)
    hub = converting(db, blob_store, device, tmp_path, "pdf")
    await hub.capture(("deck.pptx", data))

    await hub.settle()

    [job] = await hub.jobs("render.libreoffice")
    work = tmp_path / "work" / job.id
    run = seen(tmp_path)
    assert run["argv"] == [
        "--headless", "--norestore", "--nolockcheck", "--nodefault", "--nologo",
        f"-env:UserInstallation={(work / 'profile').as_uri()}",
        "--infilter=Impress MS PowerPoint 2007 XML",
        "--convert-to", 'pdf:impress_pdf_Export:{"ExportHiddenSlides":{"type":"boolean","value":"true"}}',
        "--outdir", str(work / "out"),
        str(work / "in" / "source.pptx"),
    ]
    assert same_path(run["cwd"], work)
    assert run["env"] == expected_env(work)
    assert settings(run["xcu"]) == SETTINGS
    assert bytes.fromhex(run["input"]) == data


async def test_a_tool_that_is_not_there_blocks_the_job_as_needing_a_conversion(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path, libreoffice((str(tmp_path / "no-soffice"),), "7.6.4.1"), base=())
    await hub.capture(("deck.pptx", deck(tmp_path)))

    await hub.settle()

    [job] = await hub.jobs("render.libreoffice")
    assert (job.state, job.outcome_code, job.attempts) == (JobState.BLOCKED, OutcomeCode.NEEDS_CONVERSION, 1)
    assert "no-soffice" in job.error
    assert await hub.artifacts("rendition") == []


def program_file(path, mode):
    path.write_bytes(b"not a program\n")
    path.chmod(mode)
    return (str(path),)


@pytest.mark.parametrize("make", [
    pytest.param(lambda tmp_path: program_file(tmp_path / "soffice", 0o644), id="not executable"),
    pytest.param(
        lambda tmp_path: program_file(tmp_path / "soffice", 0o755), id="not a program",
        marks=pytest.mark.skipif(WINDOWS, reason="Windows has no execute bit: the case above is this one there"),
    ),
])
async def test_a_tool_that_cannot_be_started_blocks_the_job_as_needing_a_conversion(db, device, blob_store, tmp_path, make):
    hub = hub_with(db, blob_store, device, tmp_path, libreoffice(make(tmp_path), "7.6.4.1"), base=())
    await hub.capture(("deck.pptx", deck(tmp_path)))

    await hub.settle()

    [job] = await hub.jobs("render.libreoffice")
    assert (job.state, job.outcome_code, job.attempts) == (JobState.BLOCKED, OutcomeCode.NEEDS_CONVERSION, 1)


@pytest.mark.parametrize(("behavior", "said"), [
    ("no_pdf", "Error: source file could not be loaded"),
    ("long_stderr", "Error: source file could not be loaded"),
    ("empty", "fake soffice: empty"),
    ("not_pdf", "fake soffice: not_pdf"),
    ("no_eof", "fake soffice: no_eof"),
    ("early_eof", "fake soffice: early_eof"),
    pytest.param("link", "fake soffice: link", marks=pytest.mark.skipif(WINDOWS, reason="a symbolic link needs a privilege on Windows")),
])
async def test_soffice_that_exits_0_without_a_whole_pdf_fails_the_job_as_unsupported(db, device, blob_store, tmp_path, behavior, said):
    hub = converting(db, blob_store, device, tmp_path, behavior)
    await hub.capture(("deck.pptx", deck(tmp_path)))

    await hub.settle()

    [job] = await hub.jobs("render.libreoffice")
    assert (job.state, job.outcome_code, job.attempts) == (JobState.FAILED, OutcomeCode.UNSUPPORTED, 1)
    assert said in job.error
    assert await hub.artifacts("rendition") == []


async def test_soffice_that_exits_non_zero_is_tried_once_more_and_then_fails(db, device, blob_store, tmp_path):
    hub = converting(db, blob_store, device, tmp_path, "fail")
    await hub.capture(("deck.pptx", deck(tmp_path)))

    await hub.settle()
    [first] = await hub.jobs("render.libreoffice")
    assert (first.state, first.attempts) == (JobState.RETRY_WAIT, 1)
    await hub.settle(retries=1)

    job = await hub.job(first.id)
    assert (job.state, job.outcome_code, job.attempts) == (JobState.FAILED, None, 2)
    assert "soffice exited 3" in job.error
    assert "fatal error" in job.error


async def test_soffice_that_runs_past_the_time_limit_fails_the_job_as_unsafe(db, device, blob_store, tmp_path):
    hub = converting(db, blob_store, device, tmp_path, "hang", limits=replace(TEST_LIMITS, timeout_s=3.0))
    await hub.capture(("deck.pptx", deck(tmp_path)))

    await hub.settle()

    [job] = await hub.jobs("render.libreoffice")
    assert (job.state, job.outcome_code) == (JobState.FAILED, OutcomeCode.UNSAFE_INPUT)
    assert seen(tmp_path)["argv"][-1].endswith("source.pptx")
    assert not (tmp_path / "work" / job.id).exists()
    if not WINDOWS:
        assert still_running(str(tmp_path / "seen.json")) == []


def still_running(marker):
    """POSIX: the processes whose command line names marker, killed so that none outlives the test."""
    found = []
    for entry in Path("/proc").iterdir():
        try:
            if entry.name.isdigit() and marker.encode() in (entry / "cmdline").read_bytes() and b"\0State:\tZ" not in b"\0" + (entry / "status").read_bytes():
                found.append(int(entry.name))
        except OSError:
            pass
    for pid in found:
        os.kill(pid, signal.SIGKILL)
    return found


async def test_soffice_that_needs_more_memory_than_the_limit_fails_the_job(db, device, blob_store, tmp_path):
    """Unsafe input on Windows, where the Job Object sees soffice break the limit; on POSIX it dies of the child's
    RLIMIT_AS with a non-zero exit, which the child cannot tell from a crash (accepted, as for PDFium, #90)."""
    hub = converting(db, blob_store, device, tmp_path, "hog")
    await hub.capture(("deck.pptx", deck(tmp_path)))

    await hub.settle()
    await hub.settle(retries=1)

    [job] = await hub.jobs("render.libreoffice")
    if WINDOWS:
        assert (job.state, job.outcome_code, job.attempts) == (JobState.FAILED, OutcomeCode.UNSAFE_INPUT, 1)
    else:
        assert (job.state, job.outcome_code, job.attempts) == (JobState.FAILED, None, 2)


def document(tmp_path):
    return docx(tmp_path / "notes.docx", paragraph("트리")).read_bytes()


def workbook(tmp_path):
    return xlsx(tmp_path / "data.xlsx", [("결과", worksheet(row(1, cell("A1", "1"))))]).read_bytes()


@pytest.mark.parametrize(("name", "make", "infilter", "convert_to", "source"), [
    ("notes.docx", document, "--infilter=MS Word 2007 XML", "pdf:writer_pdf_Export", "source.docx"),
    ("data.xlsx", workbook, "--infilter=Calc MS Excel 2007 XML", "pdf:calc_pdf_Export", "source.xlsx"),
])
async def test_a_document_and_a_workbook_are_read_and_exported_by_their_own_filters(db, device, blob_store, tmp_path, name, make, infilter, convert_to, source):
    data = make(tmp_path)
    hub = converting(db, blob_store, device, tmp_path, "pdf")
    await hub.capture((name, data))

    await hub.settle()

    [job] = await hub.jobs("render.libreoffice")
    assert job.state is JobState.SUCCEEDED
    argv = seen(tmp_path)["argv"]
    assert (argv[6], argv[8], Path(argv[-1]).name) == (infilter, convert_to, source)
    assert bytes.fromhex(seen(tmp_path)["input"]) == data


def test_where_soffice_is_installed_is_not_part_of_the_pipeline_and_its_version_is():
    here, there, newer = libreoffice(("/opt/a/soffice",), "7.6.4.1"), libreoffice(("/opt/b/soffice",), "7.6.4.1"), libreoffice(("/opt/a/soffice",), "24.2.1")

    assert Files.pipeline(here) == Files.pipeline(there)
    assert Files.pipeline(here) != Files.pipeline(newer)
    assert here.job_type == "render.libreoffice"


def test_the_libreoffice_converter_runs_under_its_own_unmeasured_bounds():
    assert libreoffice(("soffice",), "7.6.4.1").limits == office.LIMITS == Limits(timeout_s=120.0, mem_bytes=1 << 30)


def test_a_tool_is_a_tuple_and_never_a_string_split_into_letters():
    with pytest.raises(ValueError, match="argv prefix"):
        Extractor("convert", "1", "campuslife_hub.extract.office:render", {}, "render", tool="soffice")
    with pytest.raises(ValueError, match="argv prefix"):
        Extractor("convert", "1", "campuslife_hub.extract.office:render", {}, "render", tool=["soffice"])


def test_only_a_converter_runs_a_tool_and_the_libreoffice_converter_needs_one():
    with pytest.raises(ValueError, match="only a converter"):
        Extractor("text", "1", "campuslife_hub.extract.text:extract", {"text/plain": {}}, tool=("soffice",))
    with pytest.raises(ValueError, match="argv prefix"):
        libreoffice((), "7.6.4.1")
    with pytest.raises(ValueError, match="argv prefix"):
        Extractor("convert", "1", "campuslife_hub.extract.office:render", {}, "render", tool=("",))
