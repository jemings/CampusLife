import hashlib
import json
import re
import uuid
from datetime import UTC, datetime, timedelta

import pytest
from campuslife_contracts import contract_root, validate
from test_blobs import blob_store, source

from campuslife_hub import artifacts, changes, jobs, store
from campuslife_hub.jobs import JobSpec, Pipeline
from campuslife_hub.store import Entity, EntityRef

__all__ = ["blob_store"]

NOW = datetime(2026, 3, 2, 1, 10, tzinfo=UTC)
PDF = "a" * 64
SLIDES = "b" * 64
SUBJECT = "attachment:0f8fad5b-d9cb-469f-a165-70867728950e"
SUMMARIZE = Pipeline("summary-1", "local", "small-model", "3")


async def stored(blob_store, tmp_path, content):
    return (await blob_store.put_file(source(tmp_path, f"{content.hex()}.out", content))).sha256


async def queued(db, inputs=(PDF, SLIDES, PDF), pipeline=SUMMARIZE, job_type="summarize"):
    return await db.write(lambda tx: jobs.enqueue(tx, JobSpec(job_type, SUBJECT, inputs, {}), pipeline, now=NOW))


async def record(db, job, artifact_type, content_blob):
    return await db.write(lambda tx: artifacts.record(tx, job, artifact_type, content_blob, now=NOW))


async def artifact_rows(db):
    body = await db.read(lambda snap: changes.page(snap, 0, 500))
    assert validate("sync/changes_page", body) == []
    return [(row["id"], row["rev"], row["data"]) for row in body["changes"] if row["entity"] == "artifact"]


async def test_an_artifact_records_the_job_that_made_it_and_goes_out_in_the_feed(db, blob_store, tmp_path):
    job = await queued(db)
    content = await stored(blob_store, tmp_path, b"summary")

    artifact = await record(db, job, "summary", content)

    assert validate("artifact/artifact", artifact) == []
    assert re.fullmatch("[0-9a-f-]{36}", artifact["id"])
    assert {name: value for name, value in artifact.items() if name != "id"} == {
        "artifact_type": "summary", "subject_ref": SUBJECT, "job_key": job.job_key,
        "provider": "local", "model": "small-model", "prompt_version": "3", "pipeline_version": "summary-1",
        "input_hashes": [PDF, SLIDES], "content_blob": content, "created_at": "2026-03-02T01:10:00.000Z",
    }
    assert [(row_id, data) for row_id, _, data in await artifact_rows(db)] == [(artifact["id"], artifact)]


async def test_a_job_that_used_no_model_records_no_model_columns(db, blob_store, tmp_path):
    job = await queued(db, inputs=(PDF,), pipeline=Pipeline("extract-1"), job_type="extract.text")

    artifact = await record(db, job, "text", await stored(blob_store, tmp_path, b"text"))

    assert {"provider", "model", "prompt_version"}.isdisjoint(artifact)
    assert artifact["pipeline_version"] == "extract-1"


async def test_a_job_that_reads_no_blob_records_no_input_hashes(db, blob_store, tmp_path):
    job = await queued(db, inputs=(), pipeline=Pipeline("outline-1"), job_type="outline")

    artifact = await record(db, job, "outline", await stored(blob_store, tmp_path, b"outline"))

    assert artifact["input_hashes"] == []
    assert [data for _, _, data in await artifact_rows(db)] == [artifact]


async def test_the_same_job_recording_its_type_again_gets_the_first_artifact_back(db, blob_store, tmp_path):
    job = await queued(db)
    first = await record(db, job, "summary", await stored(blob_store, tmp_path, b"first run"))
    feed = await artifact_rows(db)

    again = await record(db, job, "summary", await stored(blob_store, tmp_path, b"second run"))

    assert again == first
    assert await artifact_rows(db) == feed
    assert await db.read(lambda snap: artifacts.made_by(snap, job.job_key, "summary")) == first


async def test_another_type_from_the_same_job_or_the_same_type_from_another_job_is_another_artifact(db, blob_store, tmp_path):
    job, rerun = await queued(db), await queued(db, pipeline=Pipeline("summary-2", "local", "small-model", "3"))
    content = await stored(blob_store, tmp_path, b"summary")

    made = [await record(db, job, "summary", content), await record(db, job, "outline", content), await record(db, rerun, "summary", content)]

    assert len({artifact["id"] for artifact in made}) == 3
    assert [artifact["job_key"] for artifact in made] == [job.job_key, job.job_key, rerun.job_key]
    assert await db.read(lambda snap: artifacts.made_by(snap, job.job_key, "slides")) is None


@pytest.mark.parametrize(
    ("artifact_type", "content", "inputs"),
    [("Summary", b"x", (PDF,)), ("summary", None, (PDF,)), ("web_snapshot", b"<html>", ())],
    ids=["type outside the contract", "content not stored", "web snapshot without what was fetched"],
)
async def test_an_artifact_the_contract_or_the_blob_store_cannot_hold_is_refused_and_nothing_is_written(
    db, blob_store, tmp_path, artifact_type, content, inputs
):
    job = await queued(db, inputs=inputs)
    content_blob = "c" * 64 if content is None else await stored(blob_store, tmp_path, content)

    with pytest.raises(artifacts.InvalidArtifact):
        await record(db, job, artifact_type, content_blob)

    assert await artifact_rows(db) == []


async def test_a_web_snapshot_records_what_was_fetched(db, blob_store, tmp_path):
    job = await queued(db, inputs=(), pipeline=Pipeline("web_snapshot-1"), job_type="fetch.web_snapshot")
    fetched = {"final_url": "https://school.test/notice", "media_type": "text/html"}

    content = await stored(blob_store, tmp_path, b"<html>")

    artifact = await db.write(lambda tx: artifacts.record(tx, job, "web_snapshot", content, fetched=fetched, now=NOW))

    assert validate("artifact/artifact", artifact) == []
    assert (artifact["fetched"], artifact["input_hashes"]) == (fetched, [])
    assert [data for _, _, data in await artifact_rows(db)] == [artifact]


@pytest.mark.parametrize("fetched", [
    {"final_url": "HTTPS://school.test/", "media_type": "text/html"},
    {"final_url": "https://school.test/a b", "media_type": "text/html"},
    {"final_url": "https://school.test/", "media_type": "Text/HTML"},
    {"final_url": "https://school.test/", "media_type": "text/html; charset=utf-8"},
])
async def test_a_fetched_member_the_contract_refuses_breaks_the_contract(db, blob_store, tmp_path, fetched):
    job = await queued(db, inputs=(), pipeline=Pipeline("web_snapshot-1"), job_type="fetch.web_snapshot")
    content = await stored(blob_store, tmp_path, b"<html>")

    with pytest.raises(artifacts.BreaksContract):
        await db.write(lambda tx: artifacts.record(tx, job, "web_snapshot", content, fetched=fetched, now=NOW))

    assert await artifact_rows(db) == []


CURRENT_VECTORS = sorted((contract_root() / "fixtures" / "current" / "pick").glob("*.json"))
"""The contract's golden vectors for the current rule (#8 decision 4), run as they are against the Hub's table."""


def test_the_current_vectors_are_there_to_run():
    assert len(CURRENT_VECTORS) >= 7


@pytest.mark.parametrize("order", ["as_listed", "reversed"])
@pytest.mark.parametrize("path", CURRENT_VECTORS, ids=lambda path: path.stem)
async def test_the_hub_picks_the_artifact_the_current_vector_expects_whatever_order_the_rows_went_in(db, path, order):
    """The rule reads (created_at, id), not the order the rows were written. The Hub keeps one Artifact per (job_key,
    artifact_type), and the job_key decides nothing here, so each row gets its own."""
    vector = json.loads(path.read_text(encoding="utf-8"))
    rows = vector["artifacts"] if order == "as_listed" else vector["artifacts"][::-1]

    def write(tx):
        for artifact in rows:
            own_job = {**artifact, "job_key": hashlib.sha256(artifact["id"].encode()).hexdigest()}
            store.write(tx, EntityRef(Entity.ARTIFACT, artifact["id"]), own_job)

    await db.write(write)
    current = await db.read(lambda snap: artifacts.current(snap, vector["subject_ref"], vector["artifact_type"]))

    assert (current or {}).get("id") == vector["expected"]


async def summaries(db, blob_store, tmp_path, *nows, subject=SUBJECT, artifact_type="summary"):
    """One Artifact of artifact_type about subject per now, each from a job of its own, recorded in that order."""
    made = []
    for n, now in enumerate(nows):
        job = await db.write(lambda tx: jobs.enqueue(tx, JobSpec("summarize", subject, (PDF,), {"run": str(uuid.uuid4())}), SUMMARIZE, now=NOW))
        content = await stored(blob_store, tmp_path, f"summary {n}".encode())
        made.append(await db.write(lambda tx: artifacts.record(tx, job, artifact_type, content, now=now)))
    return made


async def test_an_artifact_recorded_after_the_clock_went_back_is_still_created_after_the_one_before(db, blob_store, tmp_path):
    """#8 decision 4: created_at keeps the recording order, so the rule and the order agree."""
    first, second = await summaries(db, blob_store, tmp_path, NOW, NOW - timedelta(hours=1))

    assert (first["created_at"], second["created_at"]) == ("2026-03-02T01:10:00.000Z", "2026-03-02T01:10:00.001Z")
    assert (await db.read(lambda snap: artifacts.current(snap, SUBJECT, "summary")))["id"] == second["id"]


async def test_two_artifacts_recorded_in_the_same_millisecond_are_a_millisecond_apart(db, blob_store, tmp_path):
    made = await summaries(db, blob_store, tmp_path, NOW, NOW, NOW)

    assert [artifact["created_at"] for artifact in made] == ["2026-03-02T01:10:00.000Z", "2026-03-02T01:10:00.001Z", "2026-03-02T01:10:00.002Z"]
    assert (await db.read(lambda snap: artifacts.current(snap, SUBJECT, "summary")))["id"] == made[-1]["id"]


async def test_a_clock_that_moved_on_is_taken_as_it_is(db, blob_store, tmp_path):
    first, second = await summaries(db, blob_store, tmp_path, NOW, NOW + timedelta(minutes=5))

    assert second["created_at"] == "2026-03-02T01:15:00.000Z"


async def test_only_the_same_subject_and_type_hold_created_at_back(db, blob_store, tmp_path):
    [later] = await summaries(db, blob_store, tmp_path, NOW + timedelta(hours=1))
    [other_type] = await summaries(db, blob_store, tmp_path, NOW, artifact_type="outline")
    [other_subject] = await summaries(db, blob_store, tmp_path, NOW, subject="attachment:6ba7b811-9dad-41d1-80b4-00c04fd430c8")

    assert (later["created_at"], other_type["created_at"], other_subject["created_at"]) == (
        "2026-03-02T02:10:00.000Z", "2026-03-02T01:10:00.000Z", "2026-03-02T01:10:00.000Z",
    )


async def test_a_purged_artifact_holds_nothing_back_and_is_never_current(db, blob_store, tmp_path):
    """Purged is gone: its row leaves with its tombstone, so neither the rule nor the next created_at sees it."""
    [gone] = await summaries(db, blob_store, tmp_path, NOW + timedelta(hours=1))
    await db.write(lambda tx: store.write(tx, EntityRef(Entity.ARTIFACT, gone["id"]), None))
    [kept] = await summaries(db, blob_store, tmp_path, NOW)

    assert kept["created_at"] == "2026-03-02T01:10:00.000Z"
    assert (await db.read(lambda snap: artifacts.current(snap, SUBJECT, "summary")))["id"] == kept["id"]
