"""The registry the Hub serves with reads CSV, TSV, DOCX, PPTX and XLSX end to end (#6 PR3): identify in the child,
refine, each extractor in its own child under its own limits table, and a body the contract takes."""

import codecs
import hashlib

from extract_harness import hub_with, valid_body
from office_files import cell, docx, paragraph, pptx, row, shape, worksheet, xlsx
from test_capture_commit import blob_store, device

from campuslife_hub.extract.extractors import TEXT
from campuslife_hub.jobs import JobState

__all__ = ["blob_store", "device"]

CSV = "이름,점수\n김,90\n".encode("cp949")
TSV = codecs.BOM_UTF16_LE + "주차\t주제\n1\t트리\n".encode("utf-16-le")


def office_files(tmp_path):
    return {
        "lecture.docx": docx(tmp_path / "lecture.docx", paragraph("1장", "Heading1") + paragraph("트리")).read_bytes(),
        "slides.pptx": pptx(tmp_path / "slides.pptx", [{"shapes": shape(["3강"], placeholder="title"), "notes": ["메모"]}]).read_bytes(),
        "data.xlsx": xlsx(tmp_path / "data.xlsx", [("결과", worksheet(row(1, cell("A1", "1"), cell("B1", "2", formula="A1*2"))))]).read_bytes(),
    }


def sha(data):
    return hashlib.sha256(data).hexdigest()


async def bodies_by_blob(hub):
    found = {}
    for artifact in await hub.artifacts("extraction"):
        body, _ = await hub.body(artifact)
        assert valid_body("artifact/extraction", body)
        found[body["blob"]] = body
    return found


async def test_the_served_registry_reads_each_office_and_delimited_format_into_a_valid_body(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    files = office_files(tmp_path)
    capture = await hub.capture(
        ("grades.csv", CSV, "application/vnd.ms-excel"), ("week.tsv", TSV), *((name, data) for name, data in files.items()),
    )

    await hub.settle()

    reads = sorted((job.job_type, job.state, job.outcome_code, job.params.get("fallback_delimiter")) for job in await hub.jobs() if job.job_type.startswith("extract."))
    assert reads == [
        ("extract.delimited", JobState.SUCCEEDED, None, "\t"), ("extract.delimited", JobState.SUCCEEDED, None, ","),
        ("extract.docx", JobState.SUCCEEDED, None, None), ("extract.pptx", JobState.SUCCEEDED, None, None), ("extract.xlsx", JobState.SUCCEEDED, None, None),
    ]
    by_blob = await bodies_by_blob(hub)
    first_refs = {blob: [(block["block_type"], block.get("text"), {k: v for k, v in block["refs"][0].items() if k not in ("v", "blob")}) for block in body["blocks"]] for blob, body in by_blob.items()}
    assert first_refs[sha(files["lecture.docx"])] == [
        ("heading", "1장", {"kind": "doc_path", "heading_path": [], "block_index": 0}),
        ("paragraph", "트리", {"kind": "doc_path", "heading_path": ["1장"], "block_index": 0}),
    ]
    assert first_refs[sha(files["slides.pptx"])] == [("heading", "3강", {"kind": "slide", "slide": 1}), ("notes", "메모", {"kind": "slide", "slide": 1})]
    assert first_refs[sha(files["data.xlsx"])] == [("table_row", "1\t2", {"kind": "sheet_range", "sheet": "결과", "a1": "A1:B1"})]
    assert by_blob[sha(files["data.xlsx"])]["blocks"][0]["payload"] == {"formulas": {"B1": "A1*2"}}
    attachments = {attachment["original_filename"]: attachment["id"] for attachment in capture["attachments"]}
    assert (await hub.attachment(attachments["grades.csv"]))["detected_mime"] == "text/csv"
    assert (await hub.db.read(lambda snap: hub.files.status(snap, attachments["grades.csv"]))).facts == ()


async def test_csv_and_tsv_bodies_cite_rows_without_a_sheet(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    await hub.capture(("grades.csv", CSV), ("week.tsv", TSV))

    await hub.settle()

    bodies = [(await hub.body(artifact))[0] for artifact in await hub.artifacts("extraction")]
    assert sorted([block["text"] for block in body["blocks"]] for body in bodies) == [["이름\t점수", "김\t90"], ["주차\t주제", "1\t트리"]]
    assert all(block["refs"][0]["kind"] == "sheet_range" and "sheet" not in block["refs"][0] for body in bodies for block in body["blocks"])


async def test_a_hub_that_gains_these_readers_reads_the_files_it_already_holds(db, device, blob_store, tmp_path):
    """The PR2 re-review's note for PR3: the first start with the new readers plans them for the files already read."""
    before = hub_with(db, blob_store, device, tmp_path, base=(TEXT,))
    await before.runner.catch_up()
    await before.capture(("grades.csv", CSV), *office_files(tmp_path).items())
    await before.settle()
    assert [job.job_type for job in await before.jobs() if job.job_type.startswith("extract.")] == []

    after = hub_with(db, blob_store, device, tmp_path)

    assert await after.runner.catch_up() == 4
    await after.settle()
    assert sorted(job.job_type for job in await after.jobs() if job.job_type.startswith("extract.") and job.state is JobState.SUCCEEDED) == [
        "extract.delimited", "extract.docx", "extract.pptx", "extract.xlsx",
    ]

