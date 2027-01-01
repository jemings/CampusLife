import asyncio
import json
import logging
import sqlite3
import subprocess
import time
import sys
from dataclasses import dataclass, replace
from datetime import UTC, datetime, timedelta
from itertools import permutations

import pytest
from campuslife_contracts import text_hash
from test_capture_commit import apply, blob_store, commit, device, feed, new_id, store_bytes
from waiting import until

from campuslife_hub import artifacts, fsck, jobs, mutations, purge
from campuslife_hub.artifacts import InvalidArtifact
from campuslife_hub.blobs import has_blob
from campuslife_hub.core import open_core
from campuslife_hub.data_root import Layout
from campuslife_hub.ingest import INGEST
from campuslife_hub.job_runner import JobContext, JobRegistry, JobRunner
from campuslife_hub.jobs import JobSpec, JobState, Pipeline
from campuslife_hub.local_import import import_files
from campuslife_hub.purge import PurgeHooks, PurgeRefused

__all__ = ["blob_store", "device"]

COURSE = "6ba7b810-9dad-41d1-80b4-00c04fd430c8"
CRASH = 71


@dataclass
class Lecture:
    """A Capture of a PDF and a recording, what jobs made from each, and what the user did with it."""

    pdf: str
    audio: str
    pdf_attachment: str
    audio_attachment: str
    capture: str
    transcript: dict
    summary: dict
    audio_notes: dict
    suggestion: dict
    kept_suggestion: dict
    item: str
    note: str
    kept_note: str


def page_at(pdf, page=2):
    return {"v": 1, "kind": "pdf_page", "blob": pdf, "page": page}


async def made(db, blob_store, tmp_path, job_type, subject, inputs, content):
    job = await db.write(lambda tx: jobs.enqueue(tx, JobSpec(job_type, subject, tuple(inputs), {}), Pipeline(f"{job_type}-1")))
    content_blob = await store_bytes(blob_store, tmp_path, content)
    return await db.write(lambda tx: artifacts.record(tx, job, job_type.replace(".", "_"), content_blob))


def note(forked_from, title="정리"):
    note_id = new_id()
    data = {"kind": "note", "title": title, "body": "스택과 큐\n", "fields": {"forked_from_artifact": forked_from}}
    return note_id, {"mutation_id": new_id(), "op": "create", "entity": "item", "id": note_id, "data": data}


async def lecture(db, device, blob_store, tmp_path) -> Lecture:
    course = {"kind": "course", "title": "자료구조", "fields": {}}
    await apply(db, device, {"mutation_id": new_id(), "op": "create", "entity": "item", "id": COURSE, "data": course})
    pdf = await store_bytes(blob_store, tmp_path, b"%PDF synthetic slides")
    audio = await store_bytes(blob_store, tmp_path, b"synthetic recording")
    pdf_attachment, audio_attachment = new_id(), new_id()
    capture = {
        "id": new_id(),
        "created_at": "2026-03-02T00:30:00.000Z",
        "origin": {"type": "import"},
        "links": [{"type": "about", "to": f"item:{COURSE}"}],
        "attachments": [
            {"id": pdf_attachment, "blob_sha256": pdf, "role": "file", "original_filename": "3주차.pdf", "cloud_policy": "local_only"},
            {"id": audio_attachment, "blob_sha256": audio, "role": "audio_segment", "seq": 0, "cloud_policy": "local_only"},
        ],
    }
    assert (await apply(db, device, commit(capture)))[0]["result"] == "applied"
    transcript = await made(db, blob_store, tmp_path, "ocr", f"attachment:{pdf_attachment}", [pdf], b"slide text")
    summary = await made(db, blob_store, tmp_path, "summarize", f"artifact:{transcript['id']}", [transcript["content_blob"]], b"summary")
    audio_notes = await made(db, blob_store, tmp_path, "transcribe", f"attachment:{audio_attachment}", [audio], b"spoken words")
    assignment = {"kind": "task", "title": "과제 2", "fields": {"progress": "inbox"}}
    suggestion = await db.write(lambda tx: suggestions_propose(tx, summary["id"], assignment, [page_at(pdf)]))
    kept_suggestion = await db.write(lambda tx: suggestions_propose(tx, audio_notes["id"], {**assignment, "title": "복습"}, []))
    assert (await apply(db, device, {"mutation_id": new_id(), "op": "suggestion.accept", "suggestion_id": suggestion["id"]}))[0]["result"] == "applied"
    [item] = [row["id"] for row in await feed(db) if row["entity"] == "item" and row["data"]["title"] == "과제 2"]
    note_id, create_note = note(summary["id"])
    kept_note_id, create_kept_note = note(audio_notes["id"], "녹음 정리")
    about_summary = {"mutation_id": new_id(), "op": "create", "entity": "relation", "id": f"item:{note_id}|about|artifact:{summary['id']}",
                     "data": {"from": f"item:{note_id}", "type": "about", "to": f"artifact:{summary['id']}"}}
    about_suggestion = {"mutation_id": new_id(), "op": "create", "entity": "relation", "id": f"item:{COURSE}|about|suggestion:{suggestion['id']}",
                        "data": {"from": f"item:{COURSE}", "type": "about", "to": f"suggestion:{suggestion['id']}"}}
    results = await apply(db, device, create_note, create_kept_note, about_summary, about_suggestion)
    assert [result["result"] for result in results] == ["applied"] * 4
    return Lecture(pdf, audio, pdf_attachment, audio_attachment, capture["id"], transcript, summary, audio_notes, suggestion,
                   kept_suggestion, item, note_id, kept_note_id)


def suggestions_propose(tx, artifact_id, proposed, evidence):
    from campuslife_hub import suggestions

    return suggestions.propose(tx, artifact_id, "create_item", proposed, evidence)


def live(changes, entity):
    return {row["id"]: row["data"] for row in changes if row["entity"] == entity and not row["deleted"]}


def tombstones(changes):
    return {(row["entity"], row["id"]) for row in changes if row["deleted"]}


def mentions(row, *names):
    text = json.dumps(row)
    return any(name in text for name in names)


async def held(db, sha):
    return await db.read(lambda snap: has_blob(snap, sha))


async def test_purging_a_blob_removes_its_attachments_what_was_made_from_it_and_every_relation_at_them(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    doomed_blobs = (lecture_.pdf, lecture_.transcript["content_blob"], lecture_.summary["content_blob"])

    purged = await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())

    changes = await feed(db)
    gone = (lecture_.pdf_attachment, lecture_.transcript["id"], lecture_.summary["id"], lecture_.suggestion["id"], *doomed_blobs)
    assert [row for entity in ("attachment", "artifact", "suggestion", "relation") for row in live(changes, entity).values() if mentions(row, *gone)] == []
    assert {("attachment", lecture_.pdf_attachment), ("artifact", lecture_.transcript["id"]), ("artifact", lecture_.summary["id"]),
            ("suggestion", lecture_.suggestion["id"])} <= tombstones(changes)
    assert set(live(changes, "attachment")) == {lecture_.audio_attachment}
    assert set(live(changes, "artifact")) == {lecture_.audio_notes["id"]}
    assert set(live(changes, "suggestion")) == {lecture_.kept_suggestion["id"]}
    assert {lecture_.item, lecture_.note, lecture_.kept_note, COURSE} == set(live(changes, "item"))
    assert set(live(changes, "relation")) == {f"attachment:{lecture_.audio_attachment}|about|item:{COURSE}"}
    assert [await held(db, sha) for sha in doomed_blobs] == [False, False, False]
    assert [blob_store.path_of(sha).exists() for sha in doomed_blobs] == [False, False, False]
    assert all([await held(db, sha) for sha in (lecture_.audio, lecture_.audio_notes["content_blob"])])
    assert purged.finished
    assert purged.target.blobs == tuple(sorted(doomed_blobs))


async def test_a_capture_whose_only_file_is_purged_keeps_its_row_in_the_feed(db, device, blob_store, tmp_path):
    """The apps tell a purge by it: the Capture's row with none of its Attachment, once their pull after the commit ended (#218)."""
    sha = await store_bytes(blob_store, tmp_path, b"file")
    await commit_files(db, device, sha)
    before = await feed(db)

    await purge.purge_blob(db, blob_store, sha, hooks=PurgeHooks())

    changes = await feed(db)
    assert live(changes, "capture").keys() == live(before, "capture").keys() and len(live(changes, "capture")) == 1
    assert live(changes, "attachment") == {}
    assert tombstones(changes) == {("attachment", attachment_id) for attachment_id in live(before, "attachment")}


async def test_a_note_forked_from_a_purged_artifact_stays_and_is_marked(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    before = live(await feed(db), "item")

    purged = await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())

    items = live(await feed(db), "item")
    marked = items[lecture_.note]
    assert {name: value for name, value in marked.items() if name not in ("evidence_purged_at", "rev")} == {
        name: value for name, value in before[lecture_.note].items() if name != "rev"
    }
    assert marked["fields"]["forked_from_artifact"] == lecture_.summary["id"]
    assert "evidence_purged_at" in marked
    assert "evidence_purged_at" not in items[lecture_.kept_note]
    assert purged.marked == (lecture_.note,)


async def test_a_soft_deleted_fork_note_is_marked_too(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    await apply(db, device, {"mutation_id": new_id(), "op": "delete", "entity": "item", "id": lecture_.note})

    await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())

    marked = live(await feed(db), "item")[lecture_.note]
    assert {"deleted_at", "evidence_purged_at"} <= marked.keys()


async def test_a_fork_note_created_after_the_purge_of_its_artifact_arrives_marked(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())
    late_id, create_late = note(lecture_.summary["id"], "오프라인 정리")
    kept_id, create_kept = note(lecture_.audio_notes["id"], "오프라인 녹음 정리")

    results = await apply(db, device, create_late, create_kept)

    assert [result["result"] for result in results] == ["applied", "applied"]
    [(purged_at,)] = await db.read(lambda snap: snap.execute("SELECT registered_at FROM purge_journal").fetchall())
    items = live(await feed(db), "item")
    assert items[late_id]["evidence_purged_at"] == purged_at
    assert "evidence_purged_at" not in items[kept_id]


async def test_a_purge_takes_the_conflict_records_of_what_it_purges_and_leaves_the_others(db, device, blob_store, tmp_path):
    """D24 decision 2: purging is the user destroying the entity, so what was kept for it goes too."""
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    policy = {"mutation_id": new_id(), "op": "patch", "entity": "attachment", "id": lecture_.pdf_attachment,
              "set": {"cloud_policy": {"from": "blocked", "to": "cloud_allowed"}}}
    other = {"mutation_id": new_id(), "op": "patch", "entity": "item", "id": COURSE, "set": {"title": {"from": "알고리즘", "to": "자료구조 2"}}}
    await apply(db, device, policy, other)

    await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())

    changes = await feed(db)
    assert ("conflict_record", policy["mutation_id"]) in tombstones(changes)
    assert other["mutation_id"] in live(changes, "conflict_record")


async def test_a_patch_resent_after_its_record_was_purged_keeps_nothing_again(db, device, blob_store, tmp_path):
    """A resend judged again after ninety days finds the entity purged; what the user destroyed is not kept again."""
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    policy = {"mutation_id": new_id(), "op": "patch", "entity": "attachment", "id": lecture_.pdf_attachment,
              "set": {"cloud_policy": {"from": "blocked", "to": "cloud_allowed"}}}
    await apply(db, device, policy)
    await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())
    before = await feed(db)
    await mutations.forget_old_results(db, datetime.now(UTC) + timedelta(days=91))

    [again] = await apply(db, device, policy)

    assert {name: value for name, value in again.items() if name != "mutation_id"} == {"result": "rejected", "reason": "deleted"}
    assert await feed(db) == before


async def test_fork_notes_the_user_chose_go_with_the_purge(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    stale = {"from_hash": None, "to": "다른 장치에서 쓴 글"}
    kept = {"mutation_id": new_id(), "op": "patch", "entity": "item", "id": lecture_.note, "set": {"body": stale}}
    assert (await apply(db, device, kept))[0]["conflict_record_ids"] == [kept["mutation_id"]]

    purged = await purge.purge_blob(db, blob_store, lecture_.pdf, delete_items=[lecture_.note], hooks=PurgeHooks())

    changes = await feed(db)
    assert ("item", lecture_.note) in tombstones(changes)
    assert [row for row in live(changes, "relation").values() if mentions(row, lecture_.note)] == []
    assert purged.target.items == (lecture_.note,)
    assert purged.marked == ()
    assert ("conflict_record", kept["mutation_id"]) in tombstones(changes)


def card(forked_from, title="스택의 연산은?"):
    card_id = new_id()
    data = {"kind": "flashcard", "title": title, "fields": {"forked_from_artifact": forked_from}}
    return card_id, {"mutation_id": new_id(), "op": "create", "entity": "item", "id": card_id, "data": data}


def recall(card_id, rating="good"):
    data = {"item_id": card_id, "rating": rating, "at": "2026-03-02T00:30:00.000Z"}
    return {"mutation_id": new_id(), "op": "create", "entity": "recall", "id": new_id(), "data": data}


async def test_a_purge_takes_the_cards_the_user_chose_with_their_recalls_and_marks_the_others(db, device, blob_store, tmp_path):
    """#66 decision 7: a card forked from what goes is asked about and marked as a Note is."""
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    (chosen, create_chosen), (kept, create_kept), (other, create_other) = (
        card(lecture_.summary["id"]), card(lecture_.summary["id"], "큐의 연산은?"), card(lecture_.audio_notes["id"], "힙이란?"))
    gone, stays = [recall(chosen), recall(chosen, "again")], recall(kept)
    await apply(db, device, create_chosen, create_kept, create_other, *gone, stays)
    plan = await db.read(lambda snap: purge.plan(snap, lecture_.pdf))
    assert [(fork.id, fork.kind) for fork in plan.dependents] == [(lecture_.note, "note"), (chosen, "flashcard"), (kept, "flashcard")]

    purged = await purge.purge_blob(db, blob_store, lecture_.pdf, delete_items=[chosen], hooks=PurgeHooks())

    changes = await feed(db)
    ids = {each["id"] for each in gone}
    assert {identifier for entity, identifier in tombstones(changes) if entity == "recall"} == ids
    assert ("item", chosen) in tombstones(changes)
    assert set(live(changes, "recall")) == {stays["id"]}
    items = live(changes, "item")
    assert "evidence_purged_at" in items[kept] and "evidence_purged_at" not in items[other]
    assert (purged.target.items, set(purged.target.recalls), purged.marked) == ((chosen,), ids, (lecture_.note, kept))


async def test_a_purge_leaves_a_kept_card_the_block_it_names_as_it_leaves_the_note(db, device, blob_store, tmp_path):
    """#236: forked_from_block goes and stays with forked_from_artifact."""
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    kept, create = card(lecture_.summary["id"])
    create["data"]["fields"]["forked_from_block"] = "ab" * 32
    await apply(db, device, create)

    await purge.purge_blob(db, blob_store, lecture_.pdf, delete_items=[], hooks=PurgeHooks())

    item = live(await feed(db), "item")[kept]
    assert "evidence_purged_at" in item
    assert item["fields"] == {"forked_from_artifact": lecture_.summary["id"], "forked_from_block": "ab" * 32}


async def test_a_card_a_purge_took_takes_no_more_recalls_and_its_old_ones_do_not_come_back(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    card_id, create = card(lecture_.summary["id"])
    sent = recall(card_id)
    await apply(db, device, create, sent)
    await purge.purge_blob(db, blob_store, lecture_.pdf, delete_items=[card_id], hooks=PurgeHooks())
    before = await feed(db)

    late, again = await apply(db, device, recall(card_id), {**sent, "mutation_id": new_id()})

    assert (late["result"], late["reason"], again["result"]) == ("rejected", "link_target_missing", "applied")
    assert await feed(db) == before


async def test_a_card_made_offline_from_an_artifact_a_purge_removed_arrives_marked(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())
    card_id, create = card(lecture_.summary["id"])

    await apply(db, device, create)

    assert "evidence_purged_at" in live(await feed(db), "item")[card_id]


async def test_a_note_the_purge_does_not_reach_cannot_be_chosen_and_nothing_is_purged(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    before = await feed(db)

    with pytest.raises(PurgeRefused):
        await purge.purge_blob(db, blob_store, lecture_.pdf, delete_items=[lecture_.kept_note], hooks=PurgeHooks())

    assert await feed(db) == before
    assert blob_store.path_of(lecture_.pdf).exists()


async def test_a_blob_the_hub_does_not_hold_is_refused(db, blob_store):
    with pytest.raises(PurgeRefused):
        await purge.purge_blob(db, blob_store, "e" * 64, hooks=PurgeHooks())


async def test_the_plan_shows_what_a_purge_removes_and_the_notes_it_would_mark(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    before = await feed(db)

    plan = await db.read(lambda snap: purge.plan(snap, lecture_.pdf))

    assert plan.target.attachments == (lecture_.pdf_attachment,)
    assert set(plan.target.artifacts) == {lecture_.transcript["id"], lecture_.summary["id"]}
    assert plan.target.suggestions == (lecture_.suggestion["id"],)
    assert len(plan.target.relations) == 4
    assert [(note_.id, note_.title, note_.deleted) for note_ in plan.dependents] == [(lecture_.note, "정리", False)]
    assert plan.filenames == ("3주차.pdf",)
    assert await feed(db) == before


@pytest.mark.parametrize("holder", ["attachment", "artifact"])
async def test_a_derived_blob_something_kept_also_names_stays(db, device, blob_store, tmp_path, holder):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    shared = lecture_.transcript["content_blob"]
    if holder == "attachment":
        same_bytes = {"id": new_id(), "created_at": "2026-03-03T00:30:00.000Z", "origin": {"type": "import"}, "links": [],
                      "attachments": [{"id": new_id(), "blob_sha256": shared, "role": "file", "cloud_policy": "local_only"}]}
        await apply(db, device, commit(same_bytes))
        kept = ("attachment", same_bytes["attachments"][0]["id"])
    else:
        same_output = await made(db, blob_store, tmp_path, "ocr.audio", f"attachment:{lecture_.audio_attachment}", [lecture_.audio], b"slide text")
        assert same_output["content_blob"] == shared
        kept = ("artifact", same_output["id"])

    purged = await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())

    assert shared not in purged.target.blobs
    assert await held(db, shared) and blob_store.path_of(shared).exists()
    assert kept[1] in live(await feed(db), kept[0])
    assert lecture_.transcript["id"] in purged.target.artifacts


async def test_an_artifact_made_from_bytes_a_kept_artifact_also_holds_stays(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    same_output = await made(db, blob_store, tmp_path, "transcribe.alt", f"attachment:{lecture_.audio_attachment}", [lecture_.audio], b"slide text")
    assert same_output["content_blob"] == lecture_.transcript["content_blob"]

    purged = await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())

    changes = await feed(db)
    assert purged.target.artifacts == (lecture_.transcript["id"],)
    assert purged.target.blobs == (lecture_.pdf,)
    assert {lecture_.summary["id"], same_output["id"]} <= set(live(changes, "artifact"))
    assert lecture_.suggestion["id"] in live(changes, "suggestion")
    assert purged.marked == ()
    assert await held(db, lecture_.summary["content_blob"])


async def test_a_content_blob_rejected_early_goes_once_its_naming_artifact_turns_out_to_go(db, device, blob_store, tmp_path):
    pdf = await store_bytes(blob_store, tmp_path, b"%PDF root")
    capture = {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "import"}, "links": [],
               "attachments": [{"id": new_id(), "blob_sha256": pdf, "role": "file", "cloud_policy": "local_only"}]}
    await apply(db, device, commit(capture))
    a1 = await made(db, blob_store, tmp_path, "ocr", f"capture:{capture['id']}", [pdf], b"shared bytes")
    a3 = await made(db, blob_store, tmp_path, "thumb", f"capture:{capture['id']}", [pdf], b"thumb bytes")
    a2 = await made(db, blob_store, tmp_path, "ocr.alt", f"artifact:{a3['id']}", [a3["content_blob"]], b"shared bytes")
    a4 = await made(db, blob_store, tmp_path, "summarize", f"artifact:{a1['id']}", [a1["content_blob"]], b"summary bytes")

    purged = await purge.purge_blob(db, blob_store, pdf, hooks=PurgeHooks())

    assert set(purged.target.artifacts) == {a1["id"], a2["id"], a3["id"], a4["id"]}
    assert set(purged.target.blobs) == {pdf, a1["content_blob"], a3["content_blob"], a4["content_blob"]}


async def test_purging_an_artifacts_content_removes_that_artifact_and_what_was_made_from_it(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)

    purged = await purge.purge_blob(db, blob_store, lecture_.transcript["content_blob"], hooks=PurgeHooks())

    assert purged.target.artifacts == tuple(sorted([lecture_.transcript["id"], lecture_.summary["id"]]))
    assert purged.target.attachments == ()
    assert await held(db, lecture_.pdf)


async def test_purging_cancels_the_jobs_still_to_run_on_what_it_removes(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    [ingest] = await db.read(lambda snap: jobs.of_subject(snap, f"capture:{lecture_.capture}"))

    async def queued(job_type, subject, *inputs):
        return await db.write(lambda tx: jobs.enqueue(tx, JobSpec(job_type, subject, inputs, {"n": 2}), Pipeline(f"{job_type}-2")))

    on_both = await queued("summarize", f"artifact:{lecture_.transcript['id']}", lecture_.transcript["content_blob"])
    on_attachment = await queued("thumbnail", f"attachment:{lecture_.pdf_attachment}", lecture_.audio)
    on_artifact = await queued("translate", f"artifact:{lecture_.transcript['id']}", lecture_.audio)
    reading = await queued("align.slides", f"capture:{lecture_.capture}", lecture_.pdf, lecture_.audio)
    other = await queued("summarize", f"artifact:{lecture_.audio_notes['id']}", lecture_.audio_notes["content_blob"])

    purged = await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())

    states = await db.read(lambda snap: {job.id: jobs.get(snap, job.id).state for job in (on_both, on_attachment, on_artifact, reading, other, ingest)})
    assert states == {on_both.id: JobState.CANCELLED, on_attachment.id: JobState.CANCELLED, on_artifact.id: JobState.CANCELLED,
                      reading.id: JobState.CANCELLED, other.id: JobState.PENDING, ingest.id: JobState.PENDING}
    cancelled = await db.read(lambda snap: {job_id for (job_id,) in snap.execute("SELECT id FROM processing_jobs WHERE state = 'cancelled'")})
    assert set(purged.cancelled) == cancelled


def two_files(pdf, audio):
    return {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "import"}, "links": [],
            "attachments": [{"id": new_id(), "blob_sha256": pdf, "role": "file", "cloud_policy": "local_only"},
                            {"id": new_id(), "blob_sha256": audio, "role": "audio_segment", "seq": 0, "cloud_policy": "local_only"}]}


async def test_purging_one_file_of_a_capture_leaves_its_ingest_to_plan_the_file_left(db, device, blob_store, tmp_path):
    pdf = await store_bytes(blob_store, tmp_path, b"%PDF to purge")
    audio = await store_bytes(blob_store, tmp_path, b"recording that stays")
    capture = two_files(pdf, audio)
    await apply(db, device, commit(capture))
    [ingest] = await db.read(lambda snap: jobs.of_subject(snap, f"capture:{capture['id']}"))

    await purge.purge_blob(db, blob_store, pdf, hooks=PurgeHooks())

    assert await db.read(lambda snap: jobs.get(snap, ingest.id).state) is JobState.PENDING
    registry, seen = JobRegistry(), []

    async def planner(view, context):
        seen.append([attachment["blob_sha256"] for attachment in view.attachments])
        return []

    registry.plan("files", planner)
    await JobRunner(JobContext(db, blob_store, registry)).run_one()
    assert seen == [[audio]]
    assert await db.read(lambda snap: jobs.get(snap, ingest.id).state) is JobState.SUCCEEDED


async def test_an_ingest_run_after_the_last_file_of_a_capture_was_purged_queues_nothing(db, device, blob_store, tmp_path):
    pdf = await store_bytes(blob_store, tmp_path, b"%PDF to purge")
    capture = two_files(pdf, pdf)
    await apply(db, device, commit(capture))
    [ingest] = await db.read(lambda snap: jobs.of_subject(snap, f"capture:{capture['id']}"))

    purged = await purge.purge_blob(db, blob_store, pdf, hooks=PurgeHooks())

    assert await db.read(lambda snap: jobs.get(snap, ingest.id).state) is JobState.PENDING
    assert ingest.id not in purged.cancelled
    registry = JobRegistry()
    registry.handle("ocr", Pipeline("ocr-1"), lambda job, context: None)

    async def planner(view, context):
        return [JobSpec("ocr", f"attachment:{attachment['id']}", (attachment["blob_sha256"],), {}) for attachment in view.attachments]

    registry.plan("files", planner)
    await JobRunner(JobContext(db, blob_store, registry)).run_one()
    assert await db.read(lambda snap: jobs.get(snap, ingest.id).state) is JobState.SUCCEEDED
    assert await db.read(lambda snap: snap.execute("SELECT count(*) FROM processing_jobs WHERE job_type != ?", (INGEST,)).fetchone()) == (0,)


def link_and_file(pdf):
    return {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "share"}, "links": [],
            "url": "https://example.com/syllabus", "user_note": "강의계획서",
            "attachments": [{"id": new_id(), "blob_sha256": pdf, "role": "file", "cloud_policy": "local_only"}]}


async def test_purging_the_file_of_a_link_capture_keeps_its_ingest_like_a_link_only_capture(db, device, blob_store, tmp_path):
    pdf = await store_bytes(blob_store, tmp_path, b"%PDF to purge")
    capture = link_and_file(pdf)
    link_only = {**link_and_file(pdf), "id": new_id(), "attachments": []}
    await apply(db, device, commit(capture), commit(link_only))
    [ingest] = await db.read(lambda snap: jobs.of_subject(snap, f"capture:{capture['id']}"))
    [link_ingest] = await db.read(lambda snap: jobs.of_subject(snap, f"capture:{link_only['id']}"))

    await purge.purge_blob(db, blob_store, pdf, hooks=PurgeHooks())

    assert await db.read(lambda snap: jobs.get(snap, link_ingest.id).state) is JobState.PENDING
    assert await db.read(lambda snap: jobs.get(snap, ingest.id).state) is JobState.PENDING


async def test_an_ingest_running_across_a_purge_queues_no_job_on_the_purged_file(db, device, blob_store, tmp_path):
    pdf = await store_bytes(blob_store, tmp_path, b"%PDF to purge")
    audio = await store_bytes(blob_store, tmp_path, b"recording that stays")
    capture = two_files(pdf, audio)
    await apply(db, device, commit(capture))
    registry = JobRegistry()

    async def never(job, context):
        raise AssertionError

    registry.handle("ocr", Pipeline("ocr-1"), never)

    async def planner(view, context):
        await purge.purge_blob(db, blob_store, pdf, hooks=PurgeHooks())
        return [JobSpec("ocr", f"attachment:{attachment['id']}", (attachment["blob_sha256"],), {}) for attachment in view.attachments]

    registry.plan("files", planner)
    await JobRunner(JobContext(db, blob_store, registry)).run_one()

    waiting = await db.read(lambda snap: snap.execute("SELECT subject_ref, inputs FROM processing_jobs WHERE job_type = 'ocr' AND state = 'pending'").fetchall())
    assert [json.loads(inputs) for _, inputs in waiting] == [[audio]]


async def test_an_ingest_running_across_a_purge_drops_a_job_on_the_purged_blob_with_a_warning(db, device, blob_store, tmp_path, caplog):
    pdf = await store_bytes(blob_store, tmp_path, b"%PDF to purge")
    audio = await store_bytes(blob_store, tmp_path, b"recording that stays")
    capture = two_files(pdf, audio)
    await apply(db, device, commit(capture))
    registry = JobRegistry()

    async def never(job, context):
        raise AssertionError

    registry.handle("render", Pipeline("render-1"), never)

    async def planner(view, context):
        await purge.purge_blob(db, blob_store, pdf, hooks=PurgeHooks())
        return [JobSpec("render", f"blob:{sha256}", (audio,), {}) for sha256 in (pdf, audio)]

    registry.plan("renditions", planner)
    with caplog.at_level(logging.WARNING, logger="campuslife_hub.ingest"):
        await JobRunner(JobContext(db, blob_store, registry)).run_one()

    [ingest] = await db.read(lambda snap: jobs.of_subject(snap, f"capture:{capture['id']}"))
    assert ingest.state is JobState.SUCCEEDED
    waiting = await db.read(lambda snap: snap.execute("SELECT subject_ref FROM processing_jobs WHERE job_type = 'render'").fetchall())
    assert waiting == [(f"blob:{audio}",)]
    assert f"dropped the planned render on blob:{pdf}" in caplog.text


async def test_a_job_cancelled_by_a_purge_records_no_artifact(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    running = await db.write(lambda tx: jobs.enqueue(tx, JobSpec("ocr", f"attachment:{lecture_.pdf_attachment}", (lecture_.pdf,), {"n": 2}), Pipeline("ocr-2")))
    content = await store_bytes(blob_store, tmp_path, b"late slide text")

    await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())

    with pytest.raises(InvalidArtifact):
        await db.write(lambda tx: artifacts.record(tx, running, "ocr", content))


async def test_hooks_run_once_after_the_commit_with_the_target(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    hooks, seen = PurgeHooks(), []
    hooks.register("index", lambda target: seen.append((target, blob_store.path_of(lecture_.pdf).exists())))

    purged = await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=hooks)
    again = await purge.finish_unfinished(db, blob_store, hooks)

    assert seen == [(purged.target, True)]
    assert again == []


async def test_a_purge_whose_hook_failed_runs_that_hook_again_when_the_core_opens(tmp_path):
    root = tmp_path / "root"
    seen = {"index": [], "thumbnails": []}

    def failing(target):
        raise OSError("index locked")

    first = PurgeHooks()
    first.register("index", failing)
    first.register("thumbnails", seen["thumbnails"].append)
    async with open_core(root, create=True, sync_roots=[], purge_hooks=first) as core:
        await import_files(core, [synthetic(tmp_path, b"%PDF to purge")])
        sha = await core.db.read(lambda snap: snap.execute("SELECT blob_sha256 FROM attachments").fetchone()[0])
        purged = await purge.purge_blob(core.db, core.blobs, sha, hooks=first)
        assert (purged.finished, purged.failed_hooks) == (False, ("index",))
        assert not core.blobs.path_of(sha).exists()
        assert live(await feed(core.db), "attachment") == {}

    second = PurgeHooks()
    second.register("index", seen["index"].append)
    second.register("thumbnails", seen["thumbnails"].append)
    async with open_core(root, create=False, sync_roots=[], purge_hooks=second) as core:
        assert seen == {"index": [purged.target], "thumbnails": [purged.target]}
        assert await purge.finish_unfinished(core.db, core.blobs, second) == []


def synthetic(tmp_path, content):
    path = tmp_path / "inbox" / f"{new_id()}.pdf"
    path.parent.mkdir(exist_ok=True)
    path.write_bytes(content)
    return path


CRASHING_PURGE = f"""
import asyncio, os, sys
from pathlib import Path
from campuslife_hub import purge
from campuslife_hub.core import open_core

async def crash(*args, **kwargs):
    os._exit({CRASH})

async def main(root, sha):
    purge._finish = crash
    async with open_core(Path(root), create=False, sync_roots=[]) as core:
        await purge.purge_blob(core.db, core.blobs, sha, hooks=purge.PurgeHooks())

asyncio.run(main(sys.argv[1], sys.argv[2]))
"""


async def test_after_a_crash_between_the_commit_and_the_file_removal_the_reopened_hub_finishes_the_purge(tmp_path):
    root = tmp_path / "root"
    async with open_core(root, create=True, sync_roots=[]) as core:
        await import_files(core, [synthetic(tmp_path, b"%PDF to purge")])
        sha = await core.db.read(lambda snap: snap.execute("SELECT blob_sha256 FROM attachments").fetchone()[0])

    crashed = subprocess.run([sys.executable, "-c", CRASHING_PURGE, str(root), sha], capture_output=True, timeout=120)
    assert crashed.returncode == CRASH, crashed.stderr.decode(errors="replace")

    seen = []
    hooks = PurgeHooks()
    hooks.register("index", seen.append)
    async with open_core(root, create=False, sync_roots=[], purge_hooks=hooks) as core:
        assert [target.blobs for target in seen] == [(sha,)]
        assert not core.blobs.path_of(sha).exists()
        assert live(await feed(core.db), "attachment") == {}


async def test_a_hook_name_is_registered_once():
    hooks = PurgeHooks()
    hooks.register("index", lambda target: None)

    with pytest.raises(ValueError):
        hooks.register("index", lambda target: None)


async def test_the_purge_target_survives_the_journal(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    purged = await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())

    [(target,)] = await db.read(lambda snap: snap.execute("SELECT target FROM purge_journal").fetchall())

    assert purge.PurgeTarget.from_json(target) == purged.target


async def test_discarding_a_blob_removes_its_file_only_once_no_row_names_it(db, blob_store, tmp_path):
    sha = await store_bytes(blob_store, tmp_path, b"stored again after a purge")

    assert await blob_store.discard(sha) == []
    assert blob_store.path_of(sha).exists()

    await db.write(lambda tx: tx.execute("DELETE FROM blobs WHERE sha256 = ?", (sha,)))
    assert await blob_store.discard(sha) == []
    assert not blob_store.path_of(sha).exists()
    assert await blob_store.discard(sha) == []


async def test_a_purge_leaves_the_files_while_a_backup_holds_blob_removals(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)

    async with blob_store.removals:
        purging = asyncio.create_task(purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks()))

        async def rows_removed():
            return not await held(db, lecture_.pdf)

        await until(rows_removed)
        assert not purging.done()
        assert blob_store.path_of(lecture_.pdf).exists()

    assert (await purging).finished
    assert not blob_store.path_of(lecture_.pdf).exists()


async def test_a_stored_blob_no_row_names_yet_is_purged_with_its_file(db, blob_store, tmp_path):
    sha = await store_bytes(blob_store, tmp_path, b"uploaded, never committed")

    purged = await purge.purge_blob(db, blob_store, sha, hooks=PurgeHooks())

    assert purged.target == purge.PurgeTarget(blobs=(sha,))
    assert purged.finished
    assert not await held(db, sha)
    assert not blob_store.path_of(sha).exists()


async def test_a_blob_purged_while_it_is_being_read_is_still_read_to_its_end(db, blob_store, tmp_path):
    sha = await store_bytes(blob_store, tmp_path, b"downloaded while purged")
    stored, handle = await blob_store.open_blob(sha)

    with handle:
        await purge.purge_blob(db, blob_store, sha, hooks=PurgeHooks())
        read = handle.read()

    assert read == b"downloaded while purged"
    assert not await held(db, sha)


@pytest.mark.skipif(sys.platform != "win32", reason="sharing violations are how Windows treats an open handle")
async def test_a_blob_purged_while_it_is_being_read_stays_on_the_unfinished_purge_until_the_reading_ends(db, blob_store, tmp_path):
    sha = await store_bytes(blob_store, tmp_path, b"downloaded while purged")
    stored, handle = await blob_store.open_blob(sha)

    with handle:
        purged = await purge.purge_blob(db, blob_store, sha, hooks=PurgeHooks())
    finished = await purge.finish_unfinished(db, blob_store, PurgeHooks())

    assert [kept.path for kept in purged.kept] == [blob_store.path_of(sha)]
    assert not purged.finished
    assert [finish.finished for finish in finished] == [True]
    assert not blob_store.path_of(sha).exists()


@pytest.fixture
def default_secure_delete_off(monkeypatch):
    """Every connection opens as on a build whose secure_delete default is 0, whatever this build's is."""
    real = sqlite3.connect

    def connect(*args, **kwargs):
        conn = real(*args, **kwargs)
        conn.execute("PRAGMA secure_delete = OFF")
        return conn

    monkeypatch.setattr(sqlite3, "connect", connect)


SECRET_BODY = "퍼지대상비밀문장XYZZY"
SECRET_FILENAME = "3주차.pdf"


def wal_of(database):
    return database.with_name(database.name + "-wal")


def database_file_bytes(database):
    return b"".join(path.read_bytes() for path in (database, wal_of(database)) if path.exists())


def test_a_connection_with_secure_delete_off_leaves_the_deleted_text_in_the_file(tmp_path):
    path = tmp_path / "control.db"
    conn = sqlite3.connect(path, isolation_level=None)
    conn.execute("PRAGMA journal_mode = WAL")
    conn.execute("PRAGMA secure_delete = OFF")
    conn.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, text TEXT)")
    conn.executemany("INSERT INTO t (text) VALUES (?)", [(f"filler {i}",) for i in range(200)] + [(SECRET_BODY,)])
    conn.execute("DELETE FROM t WHERE text = ?", (SECRET_BODY,))
    conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
    conn.close()

    assert SECRET_BODY.encode() in path.read_bytes()


async def test_a_purge_leaves_no_deleted_text_in_the_database_file_or_its_wal(default_secure_delete_off, db, device, blob_store, tmp_path):
    """The rows the purge removes: the marker is the purged Note's own body, the file name is the Attachment's."""
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    [written] = await apply(
        db, device, {"mutation_id": new_id(), "op": "patch", "entity": "item", "id": lecture_.note, "set": {"body": {"from_hash": text_hash("스택과 큐\n"), "to": SECRET_BODY}}}
    )
    assert written["result"] == "applied"
    held_before = database_file_bytes(Layout(tmp_path).database)
    assert SECRET_BODY.encode() in held_before and SECRET_FILENAME.encode() in held_before

    purged = await purge.purge_blob(db, blob_store, lecture_.pdf, delete_items=[lecture_.note], hooks=PurgeHooks())

    assert purged.finished
    left = database_file_bytes(Layout(tmp_path).database)
    assert SECRET_BODY.encode() not in left
    assert SECRET_FILENAME.encode() not in left


async def test_a_purge_leaves_no_text_of_the_conflict_records_it_takes_in_the_database_file_or_its_wal(default_secure_delete_off, db, device, blob_store, tmp_path):
    """The records the purge tombstones: the marker is only in a ConflictRecord, never in the Note's row."""
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    kept_aside = "충돌로남긴비밀문장QWERTY"
    stale = {"mutation_id": new_id(), "op": "patch", "entity": "item", "id": lecture_.note, "set": {"body": {"from_hash": None, "to": kept_aside}}}
    [outcome] = await apply(db, device, stale)
    assert outcome["conflict_record_ids"] == [stale["mutation_id"]]
    assert kept_aside.encode() in database_file_bytes(Layout(tmp_path).database)

    purged = await purge.purge_blob(db, blob_store, lecture_.pdf, delete_items=[lecture_.note], hooks=PurgeHooks())

    assert purged.finished
    assert kept_aside.encode() not in database_file_bytes(Layout(tmp_path).database)


async def test_an_edit_made_before_the_purge_and_sent_after_it_is_refused_and_keeps_nothing(default_secure_delete_off, db, device, blob_store, tmp_path):
    """D24 decision 2: the user destroyed the Note, so another Mutation that reaches the Hub after the purge brings
    none of its text back, not even in a record no purge could reach."""
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    await purge.purge_blob(db, blob_store, lecture_.pdf, delete_items=[lecture_.note], hooks=PurgeHooks())
    before = await feed(db)
    offline = "퍼지뒤도착한오프라인편집ZXCV"

    [result] = await apply(
        db, device, {"mutation_id": new_id(), "op": "patch", "entity": "item", "id": lecture_.note, "set": {"body": {"from_hash": text_hash("스택과 큐\n"), "to": offline}}}
    )

    assert {name: value for name, value in result.items() if name != "mutation_id"} == {"result": "rejected", "reason": "deleted"}
    assert await feed(db) == before
    assert offline.encode() not in database_file_bytes(Layout(tmp_path).database)


async def test_an_edit_sent_while_the_purge_is_unfinished_keeps_nothing(db, device, blob_store, tmp_path):
    """The rows went when the purge committed; a hook that failed leaves it unfinished, not undone."""
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    hooks = PurgeHooks()

    def failing(target):
        raise OSError("index locked")

    hooks.register("index", failing)
    purged = await purge.purge_blob(db, blob_store, lecture_.pdf, delete_items=[lecture_.note], hooks=hooks)
    assert not purged.finished
    before = await feed(db)

    [result] = await apply(
        db, device, {"mutation_id": new_id(), "op": "patch", "entity": "item", "id": lecture_.note, "set": {"body": {"from_hash": text_hash("스택과 큐\n"), "to": "다른 장치에서 쓴 글"}}}
    )

    assert {name: value for name, value in result.items() if name != "mutation_id"} == {"result": "rejected", "reason": "deleted"}
    assert await feed(db) == before


async def test_an_edit_of_a_purged_attachment_sent_after_the_purge_keeps_nothing(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())
    before = await feed(db)

    [result] = await apply(
        db, device, {"mutation_id": new_id(), "op": "patch", "entity": "attachment", "id": lecture_.pdf_attachment, "set": {"cloud_policy": {"from": "local_only", "to": "blocked"}}}
    )

    assert {name: value for name, value in result.items() if name != "mutation_id"} == {"result": "rejected", "reason": "deleted"}
    assert await feed(db) == before


def read_holding_the_wal(database):
    reader = sqlite3.connect(f"{database.resolve().as_uri()}?mode=ro", uri=True, isolation_level=None)
    reader.execute("BEGIN")
    reader.execute("SELECT count(*) FROM items").fetchone()
    return reader


async def test_a_purge_a_reader_keeps_from_emptying_the_wal_stays_unfinished_until_the_reader_lets_go(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    await apply(db, device, {"mutation_id": new_id(), "op": "patch", "entity": "item", "id": lecture_.note, "set": {"body": {"from_hash": None, "to": SECRET_BODY}}})
    database = Layout(tmp_path).database
    reader = read_holding_the_wal(database)
    try:
        started = time.monotonic()
        purged = await purge.purge_blob(db, blob_store, lecture_.pdf, delete_items=[lecture_.note], hooks=PurgeHooks())
        assert time.monotonic() - started < 3
        assert purged.wal_kept and not purged.finished
        assert await db.read(lambda snap: snap.execute("SELECT finished_at FROM purge_journal").fetchall()) == [(None,)]
        assert SECRET_BODY.encode() in database_file_bytes(database)
    finally:
        reader.execute("ROLLBACK")
        reader.close()

    [finish] = await purge.finish_unfinished(db, blob_store, PurgeHooks())

    assert finish.finished
    assert await db.read(lambda snap: snap.execute("SELECT finished_at IS NOT NULL FROM purge_journal").fetchall()) == [(1,)]
    assert SECRET_BODY.encode() not in database_file_bytes(database)


async def test_a_purge_with_a_reader_on_the_wal_does_not_hold_up_the_writer_for_the_busy_timeout(db, device, blob_store, tmp_path):
    lecture_ = await lecture(db, device, blob_store, tmp_path)
    reader = read_holding_the_wal(Layout(tmp_path).database)
    try:
        started = time.monotonic()
        await purge.purge_blob(db, blob_store, lecture_.pdf, hooks=PurgeHooks())
        elapsed = time.monotonic() - started
    finally:
        reader.execute("ROLLBACK")
        reader.close()
    assert elapsed < 2


async def test_a_purge_names_the_hooks_it_runs_so_none_is_left_out_by_a_default(db, blob_store):
    with pytest.raises(TypeError):
        await purge.purge_blob(db, blob_store, "0" * 64)
    with pytest.raises(TypeError):
        await purge.finish_unfinished(db, blob_store)
    assert not hasattr(purge, "HOOKS")


# What a purge took was made of, for the purges after it (#226 decision 11).

@dataclass
class Chain:
    """Files a, b, c and d; `middle` made of a and b, `note` of middle and c, `last` of note, and `other` of a and d."""

    files: dict[str, str]
    artifacts: dict[str, dict]
    items: dict[str, str]
    """An answer, a fork and a card of last, and an answer of other, by name."""


async def commit_files(db, device, *shas):
    attachments = [{"id": new_id(), "blob_sha256": sha, "role": "file", "cloud_policy": "local_only"} for sha in shas]
    capture = {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "import"}, "links": [], "attachments": attachments}
    assert (await apply(db, device, commit(capture)))[0]["result"] == "applied"


async def written(db, device, kind, fields):
    item_id = new_id()
    create = {"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id, "data": {"kind": kind, "title": "글", "fields": fields}}
    assert (await apply(db, device, create))[0]["result"] == "applied"
    return item_id


def locked(target):
    raise OSError("index locked")


async def chain(db, device, blob_store, tmp_path) -> Chain:
    files = {name: await store_bytes(blob_store, tmp_path, f"file {name}".encode()) for name in "abcd"}
    await commit_files(db, device, *files.values())
    made_of = {"middle": ["a", "b"], "note": ["middle", "c"], "last": ["note"], "other": ["a", "d"]}
    held_by, made_ = dict(files), {}
    for name, inputs in made_of.items():
        made_[name] = await made(db, blob_store, tmp_path, f"make.{name}", f"blob:{held_by[inputs[0]]}", [held_by[each] for each in inputs], f"text of {name}".encode())
        held_by[name] = made_[name]["content_blob"]
    items = {
        "answer": await written(db, device, "note", {"input_artifacts": [made_["last"]["id"]]}),
        "fork": await written(db, device, "note", {"forked_from_artifact": made_["last"]["id"]}),
        "card": await written(db, device, "flashcard", {"forked_from_artifact": made_["last"]["id"]}),
        "other": await written(db, device, "note", {"input_artifacts": [made_["other"]["id"]]}),
    }
    return Chain(held_by, made_, items)


async def reached(db, chain_, sha):
    plan = await db.read(lambda snap: purge.plan(snap, sha))
    names = {item_id: name for name, item_id in chain_.items.items()}
    return {names[each.id] for each in plan.dependents}


REACHED_BY = {"a": {"answer", "fork", "card", "other"}, "b": {"answer", "fork", "card"}, "c": {"answer", "fork", "card"}, "d": {"other"},
              "middle": {"answer", "fork", "card"}, "note": {"answer", "fork", "card"}}


@pytest.mark.parametrize("order", [(*each, "d") for each in permutations(("a", "b", "c", "middle"))] + [("d", "a", "b", "c"), ("note", "b", "a", "c", "d")], ids="-".join)
async def test_every_purge_of_what_an_item_was_made_of_reaches_it_over_steps_and_in_any_order(db, device, blob_store, tmp_path, order):
    made_ = await chain(db, device, blob_store, tmp_path)
    for name in order:
        sha = made_.files[name]
        if not await held(db, sha):
            continue
        assert await reached(db, made_, sha) == REACHED_BY[name], name
        purged = await purge.purge_blob(db, blob_store, sha, hooks=PurgeHooks())
        assert set(purged.marked) == {made_.items[each] for each in REACHED_BY[name]}, name


@pytest.mark.parametrize("order", [("a", "b"), ("b", "a")], ids="-".join)
async def test_a_blob_purged_put_in_again_and_purged_again_reaches_what_was_made_of_it_and_nothing_else(db, device, blob_store, tmp_path, order):
    made_ = await chain(db, device, blob_store, tmp_path)
    for name in order:
        await purge.purge_blob(db, blob_store, made_.files[name], hooks=PurgeHooks())
    for name in order:
        assert await store_bytes(blob_store, tmp_path, f"file {name}".encode()) == made_.files[name]
    await commit_files(db, device, made_.files["a"], made_.files["b"])
    unrelated = await made(db, blob_store, tmp_path, "make.unrelated", f"blob:{made_.files['b']}", [made_.files["b"]], b"text of unrelated")
    made_.items["unrelated"] = await written(db, device, "note", {"input_artifacts": [unrelated["id"]]})

    assert await reached(db, made_, made_.files["a"]) == REACHED_BY["a"]
    assert await reached(db, made_, made_.files["b"]) == REACHED_BY["b"] | {"unrelated"}


async def test_content_two_artifacts_share_reaches_what_was_made_of_it_only_when_it_goes(db, device, blob_store, tmp_path):
    a, b, c = [await store_bytes(blob_store, tmp_path, name) for name in (b"file a", b"file b", b"file c")]
    await commit_files(db, device, a, b, c)
    one, two = [await made(db, blob_store, tmp_path, f"see.{name}", f"blob:{sha}", [sha], b"nothing on it") for name, sha in (("a", a), ("b", b))]
    note_ = await made(db, blob_store, tmp_path, "write", f"artifact:{one['id']}", [one["content_blob"], c], b"a note")
    fork = await written(db, device, "note", {"forked_from_artifact": note_["id"]})
    assert one["content_blob"] == two["content_blob"]

    seen = []
    for sha in (c, a, b):
        seen.append([each.id for each in (await db.read(lambda snap, sha=sha: purge.plan(snap, sha))).dependents])
        await purge.purge_blob(db, blob_store, sha, hooks=PurgeHooks())

    assert seen == [[fork], [], [fork]]


async def test_content_that_stays_with_another_artifact_is_not_traced_to_what_the_removed_one_was_made_of(db, device, blob_store, tmp_path):
    """As while the note is there: the purge of a source of content another Artifact keeps does not take what was made of it."""
    a, b, e = [await store_bytes(blob_store, tmp_path, name) for name in (b"file a", b"file b", b"file e")]
    await commit_files(db, device, a, b, e)
    one = await made(db, blob_store, tmp_path, "see.a", f"blob:{a}", [a, e], b"nothing on it")
    await made(db, blob_store, tmp_path, "see.b", f"blob:{b}", [b], b"nothing on it")
    note_ = await made(db, blob_store, tmp_path, "write", f"artifact:{one['id']}", [one["content_blob"], a], b"a note")
    fork = await written(db, device, "note", {"forked_from_artifact": note_["id"]})

    seen = []
    for sha in (a, e, b):
        seen.append([each.id for each in (await db.read(lambda snap, sha=sha: purge.plan(snap, sha))).dependents])
        await purge.purge_blob(db, blob_store, sha, hooks=PurgeHooks())

    assert seen == [[fork], [], [fork]]


@pytest.mark.parametrize("order", [("a", "b", "e"), ("a", "e", "b")], ids="-".join)
async def test_content_that_goes_after_one_of_the_artifacts_that_had_it_is_traced_to_what_that_one_was_made_of_too(db, device, blob_store, tmp_path, order):
    """While the content stays nothing is traced through it; once it goes, what was made of it was made of the sources of both (#218)."""
    files = {name: await store_bytes(blob_store, tmp_path, f"file {name}".encode()) for name in "abe"}
    await commit_files(db, device, *files.values())
    one = await made(db, blob_store, tmp_path, "see.a", f"blob:{files['a']}", [files["a"], files["e"]], b"nothing on it")
    await made(db, blob_store, tmp_path, "see.b", f"blob:{files['b']}", [files["b"]], b"nothing on it")
    note_ = await made(db, blob_store, tmp_path, "write", f"artifact:{one['id']}", [one["content_blob"], files["a"]], b"a note")
    fork = await written(db, device, "note", {"forked_from_artifact": note_["id"]})

    seen = {}
    for name in order:
        seen[name] = [each.id for each in (await db.read(lambda snap, sha=files[name]: purge.plan(snap, sha))).dependents]
        await purge.purge_blob(db, blob_store, files[name], hooks=PurgeHooks())

    assert seen == {"a": [fork], "b": [fork], "e": [fork] if order.index("e") > order.index("b") else []}


@pytest.mark.parametrize("order", [("a", "b", "d"), ("a", "d", "b")], ids="-".join)
async def test_content_two_artifacts_share_that_goes_with_both_is_traced_to_what_each_was_made_of(db, device, blob_store, tmp_path, order):
    files = {name: await store_bytes(blob_store, tmp_path, f"file {name}".encode()) for name in "abd"}
    await commit_files(db, device, *files.values())
    one, two = [
        await made(db, blob_store, tmp_path, f"see.{name}", f"blob:{files['a']}", [files["a"], files[name]], b"nothing on it") for name in "bd"
    ]
    assert one["content_blob"] == two["content_blob"]
    note_ = await made(db, blob_store, tmp_path, "write", f"artifact:{one['id']}", [one["content_blob"]], b"a note")
    fork = await written(db, device, "note", {"forked_from_artifact": note_["id"]})

    for name in order:
        assert [each.id for each in (await db.read(lambda snap, sha=files[name]: purge.plan(snap, sha))).dependents] == [fork], name
        await purge.purge_blob(db, blob_store, files[name], hooks=PurgeHooks())


@pytest.mark.parametrize("finished", [True, False], ids=["finished", "a hook failed"])
async def test_content_made_again_is_not_traced_to_what_the_same_content_that_went_was_made_of(db, device, blob_store, tmp_path, finished):
    """A purge took the content with the last Artifact that had it: the same text made later of another file is other
    content (#218)."""
    files = {name: await store_bytes(blob_store, tmp_path, f"file {name}".encode()) for name in "abcde"}
    await commit_files(db, device, *files.values())
    await made(db, blob_store, tmp_path, "see.a", f"blob:{files['a']}", [files["a"], files["b"]], b"nothing on it")
    await made(db, blob_store, tmp_path, "see.c", f"blob:{files['c']}", [files["c"], files["e"]], b"nothing on it")
    hooks = PurgeHooks()
    if not finished:
        hooks.register("index", locked)
    for name in "ac":
        assert (await purge.purge_blob(db, blob_store, files[name], hooks=hooks)).finished == finished

    again = await made(db, blob_store, tmp_path, "see.d", f"blob:{files['d']}", [files["d"]], b"nothing on it")
    note_ = await made(db, blob_store, tmp_path, "write", f"artifact:{again['id']}", [again["content_blob"]], b"a note")
    fork = await written(db, device, "note", {"forked_from_artifact": note_["id"]})
    seen = {}
    for name in "dbe":
        seen[name] = [each.id for each in (await db.read(lambda snap, sha=files[name]: purge.plan(snap, sha))).dependents]
        await purge.purge_blob(db, blob_store, files[name], hooks=PurgeHooks())

    assert seen == {"d": [fork], "b": [], "e": []}


async def test_a_note_is_not_named_for_a_file_whose_text_only_reads_as_the_one_it_was_made_of(db, device, blob_store, tmp_path):
    """The note's Artifact went first and the text it read later, with its file: the purge that took the text ends what the
    journal says of it, so the same text made of another file leads to no note (#245)."""
    files = {name: await store_bytes(blob_store, tmp_path, f"file {name}".encode()) for name in "abd"}
    await commit_files(db, device, *files.values())
    text = await made(db, blob_store, tmp_path, "see.a", f"blob:{files['a']}", [files["a"]], b"nothing on it")
    answer = await made(db, blob_store, tmp_path, "write", f"blob:{files['b']}", [text["content_blob"], files["b"]], b"a note")
    fork = await written(db, device, "note", {"forked_from_artifact": answer["id"]})
    for name in "ba":
        reached = await db.read(lambda snap, sha=files[name]: purge.plan(snap, sha))
        assert [each.id for each in reached.dependents] == [fork]
        await purge.purge_blob(db, blob_store, files[name], hooks=PurgeHooks())
    await made(db, blob_store, tmp_path, "see.d", f"blob:{files['d']}", [files["d"]], b"nothing on it")

    assert (await db.read(lambda snap: purge.plan(snap, files["d"]))).dependents == ()


async def test_a_note_of_content_two_artifacts_shared_is_not_named_for_a_file_whose_text_reads_as_theirs_did(db, device, blob_store, tmp_path):
    """One of the two went, then the text it was made of; the note goes with the other, and is written down as made of what
    both were: of the first one's text no more, as a purge took that (#245)."""
    files = {name: await store_bytes(blob_store, tmp_path, f"file {name}".encode()) for name in "abdef"}
    await commit_files(db, device, *files.values())
    text = await made(db, blob_store, tmp_path, "see.a", f"blob:{files['a']}", [files["a"]], b"nothing on it")
    shared = await made(db, blob_store, tmp_path, "sum.b", f"blob:{files['b']}", [text["content_blob"], files["b"]], b"in short")
    await made(db, blob_store, tmp_path, "sum.e", f"blob:{files['e']}", [files["e"]], b"in short")
    answer = await made(db, blob_store, tmp_path, "write", f"blob:{files['f']}", [shared["content_blob"], files["f"]], b"a note")
    fork = await written(db, device, "note", {"forked_from_artifact": answer["id"]})
    for name in "ba":
        await purge.purge_blob(db, blob_store, files[name], hooks=PurgeHooks())
    await made(db, blob_store, tmp_path, "see.d", f"blob:{files['d']}", [files["d"]], b"nothing on it")
    seen = {}
    for name in "ed":
        seen[name] = [each.id for each in (await db.read(lambda snap, sha=files[name]: purge.plan(snap, sha))).dependents]
        await purge.purge_blob(db, blob_store, files[name], hooks=PurgeHooks())

    assert seen == {"e": [fork], "d": []}


async def test_a_job_that_awaits_approval_and_keeps_its_blobs_owes_no_end_hook_to_a_purge_of_its_subject(db, device, blob_store, tmp_path):
    """Only a job the purge lets go of has ended there: the one that read the file and has yet to end is another."""
    files = {name: await store_bytes(blob_store, tmp_path, f"file {name}".encode()) for name in "ab"}
    await commit_files(db, device, *files.values())
    seen = await made(db, blob_store, tmp_path, "see.a", f"blob:{files['a']}", [files["a"]], b"a text")
    [reading] = await db.read(lambda snap: jobs.of_subject(snap, f"blob:{files['a']}"))
    waits, goes = [await db.write(lambda tx, inputs=inputs: jobs.enqueue(tx, JobSpec("write", f"artifact:{seen['id']}", inputs, {}), Pipeline("write-1")))
                   for inputs in ((files["b"],), (files["a"],))]
    for job in (waits, goes):
        await db.write(lambda tx: jobs.claim(tx, ["write"], now=datetime.now(UTC)))
        await db.write(lambda tx, job=job: jobs.finish(tx, job.id, jobs.Blocked(jobs.OutcomeCode.CONFIRMATION_REQUIRED, "asks")))
    await purge.purge_blob(db, blob_store, files["a"], hooks=PurgeHooks())

    after = await db.read(lambda snap: [jobs.is_released(jobs.get(snap, job.id)) for job in (waits, goes)])
    assert (after, await db.read(jobs.owing_end_hooks)) == ([False, True], [reading.id, goes.id])


async def test_a_purge_of_another_file_does_not_end_what_an_earlier_one_wrote_of_content_that_is_left(db, device, blob_store, tmp_path):
    files = {name: await store_bytes(blob_store, tmp_path, f"file {name}".encode()) for name in "abex"}
    await commit_files(db, device, *files.values())
    one = await made(db, blob_store, tmp_path, "see.a", f"blob:{files['a']}", [files["a"], files["e"]], b"nothing on it")
    await made(db, blob_store, tmp_path, "see.b", f"blob:{files['b']}", [files["b"]], b"nothing on it")
    note_ = await made(db, blob_store, tmp_path, "write", f"artifact:{one['id']}", [one["content_blob"]], b"a note")
    fork = await written(db, device, "note", {"forked_from_artifact": note_["id"]})

    seen = {}
    for name in "axbe":
        seen[name] = [each.id for each in (await db.read(lambda snap, sha=files[name]: purge.plan(snap, sha))).dependents]
        await purge.purge_blob(db, blob_store, files[name], hooks=PurgeHooks())

    assert seen == {"a": [], "x": [], "b": [fork], "e": [fork]}


async def test_a_purge_made_before_an_unfinished_one_is_finished_reaches_what_that_one_took(db, device, blob_store, tmp_path):
    """A hook that failed leaves the first purge unfinished, not undone: what it wrote down is read at once."""
    made_ = await chain(db, device, blob_store, tmp_path)
    failing, hooks, seen = PurgeHooks(), PurgeHooks(), []
    failing.register("index", locked)
    hooks.register("index", seen.append)
    first = await purge.purge_blob(db, blob_store, made_.files["c"], hooks=failing)
    assert not first.finished

    assert await reached(db, made_, made_.files["b"]) == REACHED_BY["b"]
    second = await purge.purge_blob(db, blob_store, made_.files["b"], hooks=hooks)
    assert set(second.marked) == {made_.items[each] for each in REACHED_BY["b"]} and second.finished

    [finish] = await purge.finish_unfinished(db, blob_store, hooks)

    assert finish.finished and seen == [second.target, first.target]
    assert await reached(db, made_, made_.files["a"]) == REACHED_BY["a"]


async def test_the_journal_keeps_ids_and_hashes_of_what_went_and_the_rest_reads_as_before(db, device, blob_store, tmp_path):
    made_ = await chain(db, device, blob_store, tmp_path)
    purged = await purge.purge_blob(db, blob_store, made_.files["c"], hooks=PurgeHooks())
    [(target,)] = await db.read(lambda snap: snap.execute("SELECT target FROM purge_journal").fetchall())

    lineage = {tuple(each.split(" ")) for each in json.loads(target)["made_of"]}
    note_, last, files = made_.artifacts["note"]["id"], made_.artifacts["last"]["id"], made_.files
    assert lineage == {(note_, files["c"]), (note_, files["middle"]), (last, files["c"]), (last, files["middle"])}
    assert set(purged.target.artifacts) == {note_, last}
    assert set(purged.target.blobs) == {files["c"], files["note"], files["last"]}
    assert purge.PurgeTarget.from_json(target) == purged.target


async def test_a_journal_row_without_what_its_artifacts_were_made_of_reads_as_before_and_an_unfinished_one_is_finished(db, device, blob_store, tmp_path):
    made_ = await chain(db, device, blob_store, tmp_path)
    purged = await purge.purge_blob(db, blob_store, made_.files["c"], hooks=PurgeHooks())
    await db.write(lambda tx: tx.execute("UPDATE purge_journal SET target = json_remove(target, '$.made_of'), finished_at = NULL, hooks_done = '[]'"))
    seen, hooks = [], PurgeHooks()
    hooks.register("index", seen.append)

    [finish] = await purge.finish_unfinished(db, blob_store, hooks)

    assert finish.finished and seen == [replace(purged.target, made_of=())]
    assert await reached(db, made_, made_.files["b"]) == set()
    late = await written(db, device, "note", {"input_artifacts": [made_.artifacts["note"]["id"]]})
    assert "evidence_purged_at" in live(await feed(db), "item")[late]


async def test_fsck_finds_nothing_after_purges_that_reach_through_the_journal(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        made_ = await chain(core.db, core.hub_device, core.blobs, tmp_path)
        for name in ("c", "b", "a"):
            await purge.purge_blob(core.db, core.blobs, made_.files[name], hooks=core.purge_hooks)
        assert await fsck.check(core) == []


async def test_an_item_that_names_no_input_asks_nothing_of_the_journal():
    assert purge.inputs_purged_at(None, {"progress": "inbox", "refs": []}) is None


def link() -> dict:
    return {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "share"}, "url": "https://example.invalid/notice/17", "links": [], "attachments": []}


async def test_purging_a_capture_cancels_the_fetch_of_its_page_and_runs_the_hooks_with_the_target(db, device, blob_store):
    """Its rows are in packages/api-contracts/owner/vectors/purge_capture."""
    capture = link()
    await apply(db, device, commit(capture))
    fetch = await db.write(lambda tx: jobs.enqueue(tx, JobSpec("web_snapshot", f"capture:{capture['id']}", (), {}), Pipeline("web-1")))
    hooks, seen = PurgeHooks(), []
    hooks.register("seen", seen.append)

    [purged] = await purge.purge_capture(db, blob_store, capture["id"], hooks=hooks)

    assert (purged.target.captures, purged.cancelled, purged.finished) == ((capture["id"],), (fetch.id,), True)
    assert seen == [purged.target]


async def test_a_capture_an_artifact_is_about_is_refused_and_stays(db, device, blob_store, tmp_path):
    capture = link()
    await apply(db, device, commit(capture))
    fetched = {"final_url": capture["url"], "media_type": "text/html"}
    job = await db.write(lambda tx: jobs.enqueue(tx, JobSpec("web_snapshot", f"capture:{capture['id']}", (), {}), Pipeline("web-1")))
    page = await store_bytes(blob_store, tmp_path, b"<p>synthetic</p>")
    await db.write(lambda tx: artifacts.record(tx, job, "web_snapshot", page, fetched=fetched))
    before = await feed(db)

    with pytest.raises(PurgeRefused, match="an Artifact is about the Capture"):
        await purge.purge_capture(db, blob_store, capture["id"], hooks=PurgeHooks())

    assert await feed(db) == before
