"""The registry the Hub serves with reads an HWP 5 file end to end (#7 PR2): identify in the child, refine, the hwp
extractor in its own child under its own limits table, and a body the contract takes."""

import pytest
from extract_harness import hub_with, valid_body
from hwp_files import (
    COMPRESSED,
    DISTRIBUTION,
    DRM,
    PASSWORD,
    h_cell,
    h_equation,
    h_footnote,
    h_heading,
    h_paragraph,
    h_section,
    h_table,
    hwp,
    long_paragraph,
    many_shapes,
    record_header,
)
from test_capture_commit import blob_store, device

from campuslife_hub.extract import formats, sniff
from campuslife_hub.extract import hwp as hwp_reader
from campuslife_hub.extract.extractors import ALL, HWP
from campuslife_hub.jobs import JobState, OutcomeCode

__all__ = ["blob_store", "device"]

LECTURE = h_section(
    h_heading(1, "1. 실습 안내"),
    h_paragraph("보고서는 HWP로 제출합니다.", h_footnote(h_paragraph("분량은 A4 두 쪽 이내입니다."))),
    h_paragraph("평균은 다음과 같이 구합니다.", h_equation("bar{x} = {1} over {n} sum _{i=1} ^{n} x_i")),
    h_paragraph("", h_table([["주차", "과제"], ["1", "정렬"], [h_cell("2", col=0, row=2, col_span=2)]])),
)


def refs(body):
    return [(block["block_type"], block.get("text"), {k: v for k, v in block["refs"][0].items() if k not in ("v", "blob")}) for block in body["blocks"]]


def doc_path(heading_path, block_index):
    return {"kind": "doc_path", "heading_path": heading_path, "block_index": block_index}


async def test_the_served_registry_reads_an_hwp_file_into_a_valid_body(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    capture = await hub.capture(("실습.hwp", hwp(tmp_path / "a.hwp", [LECTURE]).read_bytes()))

    await hub.settle()

    [read] = await hub.jobs("extract.hwp")
    assert (read.state, read.outcome_code) == (JobState.SUCCEEDED, None)
    [artifact] = await hub.artifacts("extraction")
    body, _ = await hub.body(artifact)
    assert valid_body("artifact/extraction", body)
    heading_path = ["1. 실습 안내"]
    assert refs(body) == [
        ("heading", "1. 실습 안내", doc_path([], 0)),
        ("paragraph", "보고서는 HWP로 제출합니다.", doc_path(heading_path, 0)),
        ("footnote", "분량은 A4 두 쪽 이내입니다.", doc_path(heading_path, 1)),
        ("paragraph", "평균은 다음과 같이 구합니다.", doc_path(heading_path, 2)),
        ("equation", "bar{x} = {1} over {n} sum _{i=1} ^{n} x_i", doc_path(heading_path, 3)),
        ("table", "주차\t과제\n1\t정렬\n2\t", doc_path(heading_path, 4)),
    ]
    assert "warnings" not in body
    assert (await hub.attachment(capture["attachments"][0]["id"]))["detected_mime"] == formats.HWP


def varied(count):
    return h_section(*(h_paragraph("".join(chr(0xAC00 + (number * 131 + index * 37) % 11172) for index in range(120))) for number in range(count)))


@pytest.mark.parametrize(
    ("make", "outcome"),
    [
        (lambda path: hwp(path, [LECTURE], bits=COMPRESSED | PASSWORD), OutcomeCode.PASSWORD_REQUIRED),
        (lambda path: hwp(path, [LECTURE], bits=COMPRESSED | DISTRIBUTION), OutcomeCode.PASSWORD_REQUIRED),
        (lambda path: hwp(path, [LECTURE], bits=COMPRESSED | DRM), OutcomeCode.UNSUPPORTED),
        (lambda path: hwp(path, [h_section(*(h_paragraph("가" * 2000) for _ in range(400)))]), OutcomeCode.UNSAFE_INPUT),
        (lambda path: hwp(path, [record_header(0x42, 0, 4000)]), OutcomeCode.CORRUPT),
        (lambda path: hwp(path, [varied(100)], links={"BodyText/Section0": {3: 0}}, sizes={"BodyText/Section0": 64 << 20}), OutcomeCode.CORRUPT),
    ],
    ids=["password", "distribution", "DRM", "deflate bomb", "record past its stream", "FAT loop"],
)
async def test_a_protected_dangerous_or_broken_hwp_file_fails_with_its_outcome_without_a_retry(db, device, blob_store, tmp_path, make, outcome):
    hub = hub_with(db, blob_store, device, tmp_path)
    await hub.capture(("과제.hwp", make(tmp_path / "a.hwp").read_bytes()))

    await hub.settle(retries=1)

    [read] = await hub.jobs("extract.hwp")
    assert (read.state, read.outcome_code, read.attempts) == (JobState.FAILED, outcome, 1)
    assert await hub.artifacts("extraction") == []


async def test_the_reason_a_protected_file_fails_tells_a_password_from_a_distribution_document(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    await hub.capture(("암호.hwp", hwp(tmp_path / "a.hwp", [LECTURE], bits=COMPRESSED | PASSWORD).read_bytes()))
    await hub.capture(("배포.hwp", hwp(tmp_path / "b.hwp", [LECTURE], bits=COMPRESSED | DISTRIBUTION).read_bytes()))

    await hub.settle(retries=1)

    errors = sorted(job.error for job in await hub.jobs("extract.hwp"))
    assert "distribution" in errors[0] and "password" in errors[1]


IDENTIFY_BEFORE_THE_HWP_READER = "2"
"""The identify version of the Hubs before this reader, which identified the HWP files they hold: pinned here, so a
change of sniff.VERSION that would leave those files unread on an upgrade fails this test."""


async def test_a_hub_that_gains_the_hwp_reader_reads_the_hwp_files_it_already_holds(db, device, blob_store, tmp_path, monkeypatch):
    with monkeypatch.context() as earlier:
        earlier.setattr(sniff, "VERSION", IDENTIFY_BEFORE_THE_HWP_READER)
        before = hub_with(db, blob_store, device, tmp_path, base=tuple(reader for reader in ALL if reader is not HWP))
        await before.runner.catch_up()
        await before.capture(("실습.hwp", hwp(tmp_path / "a.hwp", [LECTURE]).read_bytes()))
        await before.settle()
        assert await before.jobs("extract.hwp") == []

    after = hub_with(db, blob_store, device, tmp_path)

    assert await after.runner.catch_up() == 1
    await after.settle()
    assert [(job.state, job.outcome_code) for job in await after.jobs("extract.hwp")] == [(JobState.SUCCEEDED, None)]


async def test_a_paragraph_of_133_million_characters_reads_partial_within_the_readers_own_bounds(db, device, blob_store, tmp_path):
    """The review's 1.7 MB file: decoding the paragraph whole passed mem_bytes."""
    hub = hub_with(db, blob_store, device, tmp_path, limits=None)
    await hub.capture(("긴 문단.hwp", long_paragraph(tmp_path / "a.hwp").read_bytes()))

    await hub.settle(retries=1)

    [read] = await hub.jobs("extract.hwp")
    assert (read.state, read.outcome_code, read.attempts) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL, 1)
    [artifact] = await hub.artifacts("extraction")
    body, _ = await hub.body(artifact)
    assert body["warnings"] == [{"code": "limit_reached"}]
    assert sum(len(block["text"]) for block in body["blocks"]) == hwp_reader.LIMITS.max_text_chars


async def test_a_docinfo_of_16_million_paragraph_shapes_reads_within_the_readers_own_bounds(db, device, blob_store, tmp_path):
    """The review's 0.7 MB file: a level kept for every shape passed mem_bytes."""
    hub = hub_with(db, blob_store, device, tmp_path, limits=None)
    await hub.capture(("모양.hwp", many_shapes(tmp_path / "a.hwp").read_bytes()))

    await hub.settle(retries=1)

    [read] = await hub.jobs("extract.hwp")
    assert (read.state, read.outcome_code, read.attempts) == (JobState.SUCCEEDED, None, 1)
