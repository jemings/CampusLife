"""The registry the Hub serves with reads source code, notebooks and subtitles end to end (#13 PR3): identify in the
child, refine, each extractor in its own child under its own limits table, and a body the contract takes."""

import base64
import codecs
import hashlib
import json
from dataclasses import replace

import pytest
from extract_harness import TEST_LIMITS, hub_with, valid_body
from test_capture_commit import blob_store, device

from campuslife_hub.extract.extractors import CODE, NOTEBOOK, SUBTITLES, TEXT
from campuslife_hub.extract.limits import MiB
from campuslife_hub.jobs import JobState, OutcomeCode

__all__ = ["blob_store", "device"]

PYTHON = "import sys\n\n\ndef main():\n    print('정렬')\n".encode()
NOTEBOOK_FILE = json.dumps({
    "nbformat": 4, "nbformat_minor": 5, "metadata": {},
    "cells": [
        {"cell_type": "markdown", "metadata": {}, "source": ["# 실습\n", "설명"]},
        {"cell_type": "code", "metadata": {}, "execution_count": 1, "source": "plot()", "outputs": [
            {"output_type": "display_data", "metadata": {}, "data": {"image/png": base64.b64encode(bytes(range(256)) * 4096).decode()}},
        ]},
    ],
}).encode()
SRT = "1\n00:00:01,000 --> 00:00:02,500\n오늘은 정렬\n\n2\n00:00:03,000 --> 00:00:0x,000\n깨진 큐\n".encode("cp949")
VTT = codecs.BOM_UTF8 + "WEBVTT\n\n00:01.000 --> 00:02.000\n<v 교수>안녕하세요\n".encode()
SAMI = "<SAMI><BODY><SYNC Start=1000><P Class=KRCC>첫 줄<br>둘째 줄\n<SYNC Start=2000><P Class=KRCC>&nbsp;</BODY></SAMI>".encode("cp949")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def places(body):
    return [(block["block_type"], block.get("text"), {k: v for k, v in block["refs"][0].items() if k not in ("v", "blob")}) for block in body["blocks"]]


async def bodies_by_blob(hub):
    found = {}
    for artifact in await hub.artifacts("extraction"):
        body, _ = await hub.body(artifact)
        assert valid_body("artifact/extraction", body)
        assert all(block["refs"][0]["blob"] == body["blob"] for block in body["blocks"])
        found[body["blob"]] = body
    return found


async def test_the_served_registry_reads_code_a_notebook_and_subtitles_into_valid_bodies(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    capture = await hub.capture(("main.py", PYTHON), ("실습.ipynb", NOTEBOOK_FILE), ("강의.srt", SRT), ("강의.vtt", VTT), ("강의.smi", SAMI))

    await hub.settle()

    assert sorted((job.job_type, job.state, job.outcome_code) for job in await hub.jobs() if job.job_type.startswith("extract.")) == [
        ("extract.code", JobState.SUCCEEDED, None), ("extract.notebook", JobState.SUCCEEDED, None),
        ("extract.subtitles", JobState.SUCCEEDED, None), ("extract.subtitles", JobState.SUCCEEDED, None), ("extract.subtitles", JobState.SUCCEEDED, None),
    ]
    bodies = await bodies_by_blob(hub)
    assert places(bodies[sha(PYTHON)]) == [
        ("code", "import sys", {"kind": "line_range", "start_line": 1, "end_line": 1}),
        ("code", "def main():\n    print('정렬')", {"kind": "line_range", "start_line": 4, "end_line": 5}),
    ]
    assert places(bodies[sha(NOTEBOOK_FILE)]) == [
        ("heading", "실습", {"kind": "doc_path", "heading_path": [], "block_index": 0}),
        ("paragraph", "설명", {"kind": "doc_path", "heading_path": ["실습"], "block_index": 0}),
        ("code", "plot()", {"kind": "doc_path", "heading_path": ["실습"], "block_index": 1}),
    ]
    assert bodies[sha(NOTEBOOK_FILE)]["warnings"] == [{"code": "outputs_skipped"}]
    assert places(bodies[sha(SRT)]) == [("cue", "오늘은 정렬", {"kind": "media_time", "start_ms": 1000, "end_ms": 2500})]
    assert bodies[sha(SRT)]["warnings"] == [{"code": "malformed_cues"}]
    assert places(bodies[sha(VTT)]) == [("cue", "안녕하세요", {"kind": "media_time", "start_ms": 1000, "end_ms": 2000})]
    assert places(bodies[sha(SAMI)]) == [("cue", "첫 줄\n둘째 줄", {"kind": "media_time", "start_ms": 1000, "end_ms": 2000})]
    detected = [(await hub.attachment(attachment["id"]))["detected_mime"] for attachment in capture["attachments"]]
    assert detected == ["text/x-python", "application/x-ipynb+json", "application/x-subrip", "text/vtt", "application/x-sami"]


@pytest.mark.parametrize(
    ("name", "data", "outcome", "warnings"),
    [
        ("깊은.py", ("(" * 300 + "1" + ")" * 300 + "\n").encode(), None, [{"code": "syntax_error"}]),
        ("스택.py", ("-" * 200_000 + "1\n").encode(), None, [{"code": "syntax_error"}]),
        ("널.py", b"x = 1\n" * 20_000 + b"\x00\n", None, [{"code": "syntax_error"}]),
        ("폭탄.ipynb", ("[" * 100_000 + "]" * 100_000).encode(), OutcomeCode.CORRUPT, None),
        ("깊은.ipynb", ('{"nbformat": 4, "cells": [{"cell_type": "code", "source": ' + "[" * 1200 + "]" * 1200 + "}]}").encode(), OutcomeCode.CORRUPT, None),
        ("레벨.ipynb", ('{"nbformat": 3, "worksheets": [{"cells": [{"cell_type": "heading", "source": "제목", "level": ' + "[" * 1000 + "]" * 1000 + "}]}]}").encode(), OutcomeCode.CORRUPT, None),
    ],
    ids=["deep parentheses", "parser stack", "nul past the identify sample", "json nesting bomb", "deep source", "deep level"],
)
async def test_hostile_code_and_notebooks_end_with_their_outcome(db, device, blob_store, tmp_path, name, data, outcome, warnings):
    hub = hub_with(db, blob_store, device, tmp_path)
    await hub.capture((name, data))

    await hub.settle(retries=1)

    [read] = await hub.jobs("extract.notebook" if name.endswith(".ipynb") else "extract.code")
    assert (read.outcome_code, read.attempts) == (outcome, 1)
    if outcome is None:
        [body] = (await bodies_by_blob(hub)).values()
        assert body["warnings"] == warnings


async def test_a_python_file_that_starts_with_a_nul_is_no_text_and_nothing_reads_it(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    capture = await hub.capture(("널.py", b"\x00x = 1\n"))

    await hub.settle()

    assert [job.job_type for job in await hub.jobs() if job.job_type.startswith("extract.")] == []
    assert (await hub.attachment(capture["attachments"][0]["id"]))["detected_mime"] == "application/octet-stream"


async def test_a_hub_that_gains_these_readers_reads_the_files_it_already_holds(db, device, blob_store, tmp_path):
    before = hub_with(db, blob_store, device, tmp_path, base=(TEXT,))
    await before.runner.catch_up()
    await before.capture(("main.py", PYTHON), ("실습.ipynb", NOTEBOOK_FILE), ("강의.srt", SRT))
    await before.settle()
    assert [job.job_type for job in await before.jobs() if job.job_type.startswith("extract.")] == []

    after = hub_with(db, blob_store, device, tmp_path, base=(TEXT, CODE, NOTEBOOK, SUBTITLES))

    assert await after.runner.catch_up() == 3
    await after.settle()
    assert sorted(job.job_type for job in await after.jobs() if job.job_type.startswith("extract.") and job.state is JobState.SUCCEEDED) == [
        "extract.code", "extract.notebook", "extract.subtitles",
    ]


async def test_a_sami_file_of_200_000_syncs_reads_in_a_few_seconds(db, device, blob_store, tmp_path):
    syncs = "".join(f"<SYNC Start={start}><P>&nbsp;\n" for start in range(1, 200_000))
    data = f"<SAMI><BODY><SYNC Start=0><P>시작\n{syncs}</BODY></SAMI>".encode()
    hub = hub_with(db, blob_store, device, tmp_path, limits=replace(TEST_LIMITS, timeout_s=5.0))
    await hub.capture(("긴.smi", data))

    await hub.settle()

    [read] = await hub.jobs("extract.subtitles")
    assert (read.state, read.outcome_code) == (JobState.SUCCEEDED, None)
    assert places((await bodies_by_blob(hub))[sha(data)]) == [("cue", "시작", {"kind": "media_time", "start_ms": 0, "end_ms": 1})]


async def test_a_subtitle_cue_of_millions_of_short_lines_stops_partial_rather_than_running_out_of_memory(db, device, blob_store, tmp_path):
    data = ("1\n00:00:00,000 --> 00:00:01,000\n앞\n\n2\n00:00:01,000 --> 00:00:02,000\n" + "ab\n" * 10_600_000).encode()
    hub = hub_with(db, blob_store, device, tmp_path, limits=None)
    await hub.capture(("긴.srt", data))

    await hub.settle()

    [read] = await hub.jobs("extract.subtitles")
    assert (read.state, read.outcome_code) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL)
    body = (await bodies_by_blob(hub))[sha(data)]
    assert places(body) == [("cue", "앞", {"kind": "media_time", "start_ms": 0, "end_ms": 1000})]
    assert (body["partial"], body["warnings"]) == (True, [{"code": "limit_reached"}])


async def test_a_notebook_whose_outputs_together_outgrow_memory_reads_its_cells(db, device, blob_store, tmp_path):
    """Short lines of output take some eight times their bytes once parsed: all 48 cells' at once would not fit."""
    output = {"output_type": "stream", "name": "stdout", "text": ["0.1\n"] * (MiB // 10)}
    cells = [{"cell_type": "code", "metadata": {}, "source": f"step({n})", "outputs": [output]} for n in range(48)]
    data = json.dumps({"nbformat": 4, "nbformat_minor": 5, "metadata": {}, "cells": cells}).encode()
    hub = hub_with(db, blob_store, device, tmp_path, limits=replace(TEST_LIMITS, mem_bytes=256 * MiB))
    await hub.capture(("출력.ipynb", data))

    await hub.settle()

    [read] = await hub.jobs("extract.notebook")
    assert (read.state, read.outcome_code) == (JobState.SUCCEEDED, None)
    assert len((await bodies_by_blob(hub))[sha(data)]["blocks"]) == 48
