"""The registry the Hub serves with reads an HWPX file end to end (#7 PR1): identify in the child, refine, the hwpx
extractor in its own child under its own limits table, and a body the contract takes."""

import pytest
from extract_harness import hub_with, valid_body
from hwp_files import (
    deflate_bomb,
    doctype_bomb,
    empty_rows,
    encrypted,
    equation,
    footnote,
    heading,
    hwpx,
    paragraph,
    run,
    section,
    table,
    text,
)
from test_capture_commit import blob_store, device

from campuslife_hub.extract import formats
from campuslife_hub.extract import hwpx as hwpx_reader
from campuslife_hub.extract.extractors import TEXT
from campuslife_hub.jobs import JobState, OutcomeCode

__all__ = ["blob_store", "device"]

LECTURE = section(
    heading(1, "1. 실습 안내"),
    paragraph(text("보고서는 HWPX로 제출합니다."), footnote("분량은 A4 두 쪽 이내입니다.")),
    paragraph(text("평균은 다음과 같이 구합니다."), equation("bar{x} = {1} over {n} sum _{i=1} ^{n} x_i")),
    paragraph(run(table([[("주차", 0, 0), ("과제", 1, 0)], [("1", 0, 1), ("정렬", 1, 1)], [("2", 0, 2, 2, 1)]]))),
)


def refs(body):
    return [(block["block_type"], block.get("text"), {k: v for k, v in block["refs"][0].items() if k not in ("v", "blob")}) for block in body["blocks"]]


def doc_path(heading_path, block_index):
    return {"kind": "doc_path", "heading_path": heading_path, "block_index": block_index}


async def test_the_served_registry_reads_an_hwpx_file_into_a_valid_body(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    capture = await hub.capture(("실습.hwpx", hwpx(tmp_path / "a.hwpx", [LECTURE]).read_bytes()))

    await hub.settle()

    [read] = await hub.jobs("extract.hwpx")
    assert (read.state, read.outcome_code) == (JobState.SUCCEEDED, None)
    [artifact] = await hub.artifacts("extraction")
    body, _ = await hub.body(artifact)
    assert valid_body("artifact/extraction", body)
    heading_path = ["1. 실습 안내"]
    assert refs(body) == [
        ("heading", "1. 실습 안내", doc_path([], 0)),
        ("paragraph", "보고서는 HWPX로 제출합니다.", doc_path(heading_path, 0)),
        ("footnote", "분량은 A4 두 쪽 이내입니다.", doc_path(heading_path, 1)),
        ("paragraph", "평균은 다음과 같이 구합니다.", doc_path(heading_path, 2)),
        ("equation", "bar{x} = {1} over {n} sum _{i=1} ^{n} x_i", doc_path(heading_path, 3)),
        ("table", "주차\t과제\n1\t정렬\n2\t", doc_path(heading_path, 4)),
    ]
    assert "warnings" not in body
    assert (await hub.attachment(capture["attachments"][0]["id"]))["detected_mime"] == formats.HWPX


@pytest.mark.parametrize(
    ("make", "outcome"),
    [
        (lambda path: hwpx(path, [doctype_bomb()]), OutcomeCode.UNSAFE_INPUT),
        (encrypted, OutcomeCode.PASSWORD_REQUIRED),
        (deflate_bomb, OutcomeCode.UNSAFE_INPUT),
        (lambda path: hwpx(path, [section(paragraph("본문"))], spine=None), OutcomeCode.CORRUPT),
    ],
    ids=["DOCTYPE bomb", "encrypted manifest", "deflate bomb", "no spine"],
)
async def test_a_dangerous_or_broken_hwpx_file_fails_with_its_outcome_without_a_retry(db, device, blob_store, tmp_path, make, outcome):
    hub = hub_with(db, blob_store, device, tmp_path)
    await hub.capture(("과제.hwpx", make(tmp_path / "a.hwpx").read_bytes()))

    await hub.settle(retries=1)

    [read] = await hub.jobs("extract.hwpx")
    assert (read.state, read.outcome_code, read.attempts) == (JobState.FAILED, outcome, 1)
    assert await hub.artifacts("extraction") == []


async def test_a_hub_that_gains_the_hwpx_reader_reads_the_hwpx_files_it_already_holds(db, device, blob_store, tmp_path):
    before = hub_with(db, blob_store, device, tmp_path, base=(TEXT,))
    await before.runner.catch_up()
    await before.capture(("실습.hwpx", hwpx(tmp_path / "a.hwpx", [LECTURE]).read_bytes()))
    await before.settle()
    assert await before.jobs("extract.hwpx") == []

    after = hub_with(db, blob_store, device, tmp_path)

    assert await after.runner.catch_up() == 1
    await after.settle()
    assert [(job.state, job.outcome_code) for job in await after.jobs("extract.hwpx")] == [(JobState.SUCCEEDED, None)]



async def test_a_table_of_a_million_empty_rows_under_a_wide_one_reads_partial_within_the_readers_own_bounds(db, device, blob_store, tmp_path):
    """Written out, 256 columns by a million rows would be some 2 GiB of cells; the child stops where the text is cut."""
    hub = hub_with(db, blob_store, device, tmp_path, limits=None)
    await hub.capture(("표.hwpx", empty_rows(tmp_path / "a.hwpx").read_bytes()))

    await hub.settle(retries=1)

    [read] = await hub.jobs("extract.hwpx")
    assert (read.state, read.outcome_code, read.attempts) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL, 1)
    [artifact] = await hub.artifacts("extraction")
    body, _ = await hub.body(artifact)
    assert body["warnings"] == [{"code": "limit_reached"}]
    assert sum(len(block["text"]) for block in body["blocks"]) == hwpx_reader.LIMITS.max_text_chars
