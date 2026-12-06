"""processing_summary (#8 decision 13, E20): how the Hub's jobs about a feed row stand, counted by state, computed each
time the row is sent and stored nowhere; a job whose state changes sends its subject's rows again. An Attachment's
jobs are those of its Blob, a Capture's its own and its Attachments', an Item's those about the Item."""

from datetime import UTC, datetime

from test_capture_commit import apply, blob_store, commit, device, new_id, store_bytes

from campuslife_contracts import validate
from campuslife_hub import changes, jobs, mutations, store
from campuslife_hub.jobs import Blocked, Failed, JobSpec, OutcomeCode, Pipeline, Succeeded
from campuslife_hub.store import Entity, EntityRef

__all__ = ["blob_store", "device"]

NOW = datetime(2026, 3, 2, 1, 0, tzinfo=UTC)
READ = Pipeline("read-1")


async def committed(db, device, blob_store, tmp_path, *contents):
    attachments = [
        {"id": new_id(), "blob_sha256": await store_bytes(blob_store, tmp_path, content), "role": "file", "cloud_policy": "local_only"}
        for content in contents
    ]
    capture = {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "import"}, "links": [], "attachments": attachments}
    [result] = await apply(db, device, commit(capture))
    assert result["result"] == "applied", result
    return capture


async def page(db, since=0):
    body = await db.read(lambda snap: changes.page(snap, since, 500))
    assert validate("sync/changes_page", body) == []
    return body


def sent(body, entity):
    return {change["id"]: change["data"] for change in body["changes"] if change["entity"] == entity and not change["deleted"]}


async def queued(db, subject_ref, inputs=(), n=0):
    return await db.write(lambda tx: jobs.enqueue(tx, JobSpec("read.file", subject_ref, tuple(inputs), {"n": n}), READ, now=NOW))


async def ended(db, job, result):
    def end(tx):
        claimed = jobs.claim(tx, ["read.file"], now=NOW, skipping=[])
        assert claimed.id == job.id
        return jobs.finish(tx, job.id, result, now=NOW)
    return await db.write(end)


async def test_a_job_on_a_blob_sends_every_attachment_holding_it_and_their_captures_again(db, device, blob_store, tmp_path):
    first = await committed(db, device, blob_store, tmp_path, b"handout")
    second = await committed(db, device, blob_store, tmp_path, b"handout")
    sha = first["attachments"][0]["blob_sha256"]
    since = (await page(db))["next_since"]

    job = await queued(db, f"blob:{sha}", [sha])
    waiting = await page(db, since)
    await ended(db, job, Blocked(OutcomeCode.NEEDS_CONVERSION, "no tool"))
    blocked = await page(db, waiting["next_since"])

    holders = {first["attachments"][0]["id"], second["attachments"][0]["id"]}
    assert set(sent(waiting, "attachment")) == holders
    assert set(sent(waiting, "capture")) == {first["id"], second["id"]}
    assert {data["processing_summary"]["pending"] for data in sent(waiting, "attachment").values()} == {1}
    assert set(sent(blocked, "attachment")) == holders
    for data in sent(blocked, "attachment").values():
        assert data["processing_summary"] == {"blocked": 1, "blocked_reasons": {"needs_conversion": 1}}
    stored = await db.read(lambda snap: store.get(snap, EntityRef(Entity.ATTACHMENT, first["attachments"][0]["id"])))
    assert "processing_summary" not in stored


async def test_a_capture_counts_its_own_jobs_and_those_of_its_attachments(db, device, blob_store, tmp_path):
    capture = await committed(db, device, blob_store, tmp_path, b"slides", b"handout")
    slides, handout = (attachment["blob_sha256"] for attachment in capture["attachments"])

    read_slides = await queued(db, f"blob:{slides}", [slides])
    await ended(db, read_slides, Succeeded())
    read_handout = await queued(db, f"blob:{handout}", [handout], n=1)
    await ended(db, read_handout, Failed("not a PDF", OutcomeCode.CORRUPT))
    body = await page(db)

    assert sent(body, "capture")[capture["id"]]["processing_summary"] == {"pending": 1, "succeeded": 1, "failed": 1}
    by_blob = {data["blob_sha256"]: data["processing_summary"] for data in sent(body, "attachment").values()}
    assert by_blob == {slides: {"succeeded": 1}, handout: {"failed": 1}}


async def test_an_item_counts_the_jobs_about_it_and_is_sent_again_when_one_changes(db, device):
    item_id = new_id()
    [created] = await mutations.apply(db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id,
                                           "data": {"kind": "course", "title": "자료구조", "fields": {}}}], device)
    assert created["result"] == "applied", created
    since = (await page(db))["next_since"]

    job = await queued(db, f"item:{item_id}")
    waiting = await page(db, since)
    await ended(db, job, Blocked(OutcomeCode.CONFIRMATION_REQUIRED, "asks first"))
    blocked = await page(db, waiting["next_since"])

    assert sent(waiting, "item")[item_id]["processing_summary"] == {"pending": 1}
    assert sent(blocked, "item")[item_id]["processing_summary"] == {"blocked": 1, "blocked_reasons": {"confirmation_required": 1}}


async def test_a_row_no_job_is_about_carries_no_summary(db, device):
    item_id = new_id()
    await mutations.apply(db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id,
                                "data": {"kind": "course", "title": "알고리즘", "fields": {}}}], device)

    body = await page(db)

    assert "processing_summary" not in sent(body, "item")[item_id]


async def test_a_job_released_with_its_blob_is_not_counted_when_the_same_bytes_come_again(db, device, blob_store, tmp_path):
    """A purge releases the finished jobs of a Blob it removes (migration 0010): history that no longer runs, so the
    Attachment that holds the same bytes again shows none of it."""
    first = await committed(db, device, blob_store, tmp_path, b"handout")
    sha = first["attachments"][0]["blob_sha256"]
    read = await queued(db, f"blob:{sha}", [sha])
    await ended(db, read, Succeeded())
    await db.write(lambda tx: tx.execute("DELETE FROM blobs WHERE sha256 = ?", (sha,)))

    again = await committed(db, device, blob_store, tmp_path, b"handout")
    body = await page(db)

    assert jobs.is_released(await db.read(lambda snap: jobs.get(snap, read.id)))
    assert "processing_summary" not in sent(body, "attachment")[again["attachments"][0]["id"]]
    assert sent(body, "capture")[again["id"]]["processing_summary"] == {"pending": 1}
