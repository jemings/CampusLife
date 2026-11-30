"""The registry the Hub serves with reads a PDF end to end (#6 PR4): identify in the child, refine, the pdf extractor
in its own child under its own limits table (on POSIX, under RLIMIT_AS), and a body the contract takes."""

import sys
from dataclasses import replace

from extract_harness import TEST_LIMITS, hub_with, valid_body
from pdf_files import IMAGE, Encryption, Page, pdf_bytes
from test_capture_commit import blob_store, device

from campuslife_hub.extract.extractors import TEXT
from campuslife_hub.jobs import JobState, OutcomeCode

__all__ = ["blob_store", "device"]

LECTURE = pdf_bytes(["3강 트리\n이진 탐색 트리", IMAGE])
LOCKED = pdf_bytes(["비밀"], encrypt=Encryption(user_password="user"))


def refs(body):
    return [(block["block_type"], block.get("text"), {k: v for k, v in block["refs"][0].items() if k not in ("v", "blob")}) for block in body["blocks"]]


async def test_the_served_registry_reads_a_pdf_into_a_valid_body_of_page_blocks(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    capture = await hub.capture(("3강.pdf", LECTURE))

    await hub.settle()

    [read] = await hub.jobs("extract.pdf")
    assert (read.state, read.outcome_code) == (JobState.SUCCEEDED, None)
    [artifact] = await hub.artifacts("extraction")
    body, _ = await hub.body(artifact)
    assert valid_body("artifact/extraction", body)
    assert refs(body) == [("page", "3강 트리\n이진 탐색 트리", {"kind": "pdf_page", "page": 1}), ("page", None, {"kind": "pdf_page", "page": 2})]
    assert body["warnings"] == [{"code": "no_text_layer"}]
    assert (await hub.attachment(capture["attachments"][0]["id"]))["detected_mime"] == "application/pdf"


async def test_a_pdf_that_asks_for_a_password_fails_password_required_without_a_retry(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    await hub.capture(("locked.pdf", LOCKED))

    await hub.settle(retries=1)

    [read] = await hub.jobs("extract.pdf")
    assert (read.state, read.outcome_code, read.attempts) == (JobState.FAILED, OutcomeCode.PASSWORD_REQUIRED, 1)
    assert await hub.artifacts("extraction") == []


async def test_a_hub_that_gains_the_pdf_reader_reads_every_pdf_it_already_holds(db, device, blob_store, tmp_path):
    """The PR2 re-review's note for PR4: adding the pdf reader plans every PDF already identified."""
    before = hub_with(db, blob_store, device, tmp_path, base=(TEXT,))
    await before.runner.catch_up()
    await before.capture(("3강.pdf", LECTURE), ("4강.pdf", pdf_bytes(["4강 그래프"])), ("locked.pdf", LOCKED))
    await before.settle()
    assert await before.jobs("extract.pdf") == []

    after = hub_with(db, blob_store, device, tmp_path)

    assert await after.runner.catch_up() == 3
    await after.settle()
    assert sorted((job.state, job.outcome_code) for job in await after.jobs("extract.pdf")) == sorted([
        (JobState.SUCCEEDED, None), (JobState.SUCCEEDED, None), (JobState.FAILED, OutcomeCode.PASSWORD_REQUIRED),
    ])


async def test_a_pdf_that_needs_more_memory_than_mem_bytes_fails_unsafe_input_on_windows(db, device, blob_store, tmp_path):
    """PDFium does not raise MemoryError when an allocation fails: it aborts. On Windows, where the Hub runs, the Job
    Object reports the breach and the job fails unsafe_input. On POSIX the child dies by a signal under RLIMIT_AS,
    which the Hub cannot tell from a crash: it is tried once more and fails without an outcome (accepted, D29). A
    million text objects need about 520 MiB of PDFium (local, Linux), twice the bound here."""
    hub = hub_with(db, blob_store, device, tmp_path, limits=replace(TEST_LIMITS, mem_bytes=256 << 20))
    await hub.capture(("bomb.pdf", pdf_bytes([Page(text="가", repeat=1_000_000)])))

    await hub.settle(retries=1)

    [read] = await hub.jobs("extract.pdf")
    if sys.platform == "win32":
        assert (read.state, read.outcome_code, read.attempts) == (JobState.FAILED, OutcomeCode.UNSAFE_INPUT, 1)
    else:
        assert (read.state, read.outcome_code, read.attempts) == (JobState.FAILED, None, 2)
    assert await hub.artifacts("extraction") == []
