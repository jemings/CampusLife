"""The recording and photo pipeline (#8 PR3; decisions 1, 2, 3, 6, 7, 12, 13, 14 and 15) against the fake provider.

A lecture session's segments are transcribed piece by piece and its photos described without their EXIF; once every
one of those jobs has ended, its note is written in one call that sees only the blocks it may, cites them by alias,
and proposes the assignments and exams it heard of. Every recording, photo and reply is synthetic.
"""

import hashlib
import json
import re
import shutil
import sys
import uuid
from decimal import Decimal
from pathlib import Path

import pytest
from jpeg_files import APP0, DHT, DQT, GPS_TEXT, SOF0, camera_photo, jpeg, pixels_of
from fake_provider import FAKE, PRICES, FakeProvider, set_up
from lecture_harness import LLM, PHOTO_AT_NS, PHOTO_TEXT, SEGMENT_0, SEGMENT_1, STT, STT_PRICES, WHOLE_IMAGE, answering, block, lecture_hub, set_up_all, suggestion

from campuslife_contracts import canonical_json, validate
from campuslife_hub import artifacts, changes, ffmpeg_tool, ingest, jobs, mutations, purge, qa, suggestions
from campuslife_hub.ffmpeg_tool import CannotStart, FFmpeg
from campuslife_hub.jobs import MAX_ATTEMPTS, JobState, OutcomeCode
from campuslife_hub.lectures import IMAGE_DESCRIPTION, LECTURE_NOTE, NOTE, SEE, TRANSCRIBE, TRANSCRIPT
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers.approvals import ApprovalKind, approve
from campuslife_hub.providers.gateway import Denied
from campuslife_hub.search.index import Query
from campuslife_hub.search.scope import Filter

HEIC = b"\x00\x00\x00\x18ftypheic\x00\x00\x00\x00mif1heic" + b"\x00" * 32
PNG = b"\x89PNG\r\n\x1a\n" + b"\x00" * 32
WEBP = b"RIFF\x24\x00\x00\x00WEBPVP8 " + b"\x00" * 32
HEX_ID = re.compile(r"\b[0-9a-f]{64}\b")
REPLY = {"blocks": [block("paragraph", "강의", "B:1")], "suggestions": []}
OTHER_PHOTO = jpeg(APP0, DQT, SOF0, DHT, scan=b"\x01\x02\x03\x04")


def block_id(job_key, ordinal):
    return hashlib.sha256(canonical_json([job_key, ordinal])).hexdigest()


def media_time(start_ms, end_ms, *, capture=None, blob=None):
    anchor = {"capture": capture} if capture is not None else {"blob": blob}
    return {"v": 1, "kind": "media_time", **anchor, "start_ms": start_ms, "end_ms": end_ms}


def whole(photo_sha):
    return {"v": 1, "kind": "image_region", "blob": photo_sha, "box": WHOLE_IMAGE}


def blobs(capture):
    return [attachment["blob_sha256"] for attachment in capture["attachments"]]


async def the_note(hub):
    [note] = await hub.artifacts(LECTURE_NOTE)
    return note, await hub.body(note)


async def test_a_session_with_a_recording_and_a_photo_becomes_one_note_cited_on_the_recording_and_the_photo(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        course = await hub.course()
        session = await hub.session(course)
        recording = await hub.recording(session, photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        note, body = await the_note(hub)
        [proposed] = await hub.suggestions()
        kinds = [item["kind"] for item in await hub.items()]

    capture, photo = recording["id"], blobs(recording)[2]
    assert note["subject_ref"] == f"item:{session}"
    assert (note["provider"], note["model"]) == (LLM.provider, LLM.model)
    assert validate("artifact/artifact", note) == [] and validate("artifact/lecture_note", body) == []
    assert [each["block_type"] for each in body["blocks"]] == ["heading", "paragraph", "question", "quiz"]
    assert [each["id"] for each in body["blocks"]] == [block_id(note["job_key"], ordinal) for ordinal in range(4)]
    heading, paragraph, question, quiz = body["blocks"]
    assert heading["refs"] == []
    assert paragraph["refs"] == [media_time(100_000, 140_000, capture=capture), whole(photo), media_time(120_000, 120_000, capture=capture)]
    assert question["refs"] == [media_time(0, 45_990, capture=capture)]
    assert quiz["payload"] == {"choices": ["O(1)", "O(log n)"], "answer": 1, "explanation": "높이가 log n이다."}
    assert "warnings" not in body
    assert proposed["source_artifact_id"] == note["id"] and proposed["state"] == "open" and proposed["action"] == "create_item"
    assert proposed["proposed"] == {"kind": "assignment", "title": "과제 3", "fields": {"course_id": course}, "due_at": "2026-03-09T14:59:00.000Z", "all_day": False}
    assert proposed["evidence"] == [media_time(140_000, 170_000, capture=capture)]
    assert validate("suggestion/suggestion", proposed) == []
    assert kinds == ["course", "lecture_session"]


async def test_each_segment_is_transcribed_piece_by_piece_into_a_transcript_of_its_own_blob(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.session())
        await hub.settle()
        transcripts = await hub.artifacts(TRANSCRIPT)
        bodies = [await hub.body(each) for each in transcripts]
        pieces = hub.sent(Capability.TRANSCRIBE)

    first, second = blobs(recording)
    assert [each["subject_ref"] for each in transcripts] == [f"blob:{first}", f"blob:{second}"]
    assert [each["input_hashes"] for each in transcripts] == [[first], [second]]
    assert all((each["provider"], each["model"]) == (STT.provider, STT.model) for each in transcripts)
    assert [(piece.media_type, piece.duration_ms) for piece in pieces] == [("audio/wav", ms) for ms in (45_990, 54_010, 40_000, 30_000)]
    assert all(validate("artifact/transcript", body) == [] for body in bodies)
    key = transcripts[0]["job_key"]
    assert bodies[0] == {"v": 1, "blob": first, "blocks": [
        {"id": block_id(key, 0), "block_type": "paragraph", "text": "45990 ms 동안 말한 내용", "refs": [media_time(0, 45_990, blob=first)]},
        {"id": block_id(key, 1), "block_type": "paragraph", "text": "54010 ms 동안 말한 내용", "refs": [media_time(45_990, 100_000, blob=first)]},
    ]}
    assert [each["refs"] for each in bodies[1]["blocks"]] == [[media_time(0, 40_000, blob=second)], [media_time(40_000, 70_000, blob=second)]]


async def test_a_recording_without_a_timeline_is_cited_on_its_segment_blobs_and_its_photo_by_the_image_alone(tmp_path):
    """A journal the phone could not read leaves the Capture without a timeline: no place on the whole recording is
    known, so the note cites each segment's own time and a photo by its image."""
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.session(), with_timeline=False, photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        _, body = await the_note(hub)
        [proposed] = await hub.suggestions()

    first, second, photo = blobs(recording)
    assert body["blocks"][1]["refs"] == [media_time(0, 40_000, blob=second), whole(photo)]
    assert body["blocks"][2]["refs"] == [media_time(0, 45_990, blob=first)]
    assert proposed["evidence"] == [media_time(40_000, 70_000, blob=second)]
    assert all("capture" not in ref for each in body["blocks"] for ref in each["refs"])
    assert validate("artifact/lecture_note", body) == []


async def test_a_photo_goes_to_the_provider_without_its_exif_and_with_its_picture_unchanged(tmp_path):
    photo = camera_photo()
    async with lecture_hub(tmp_path) as hub:
        taken = await hub.photos(await hub.session(), photo)
        await hub.settle()
        [image] = hub.sent(Capability.SEE)
        [described] = await hub.artifacts(IMAGE_DESCRIPTION)
        body = await hub.body(described)
        kept = hub.core.blobs.path_of(blobs(taken)[0]).read_bytes()

    sha = blobs(taken)[0]
    assert image.media_type == "image/jpeg"
    assert b"\xff\xe1" not in image.data and GPS_TEXT not in image.data
    assert pixels_of(image.data) == pixels_of(photo)
    assert kept == photo
    assert described["subject_ref"] == f"blob:{sha}" and described["input_hashes"] == [sha]
    assert body == {"v": 1, "blocks": [{"id": block_id(described["job_key"], 0), "block_type": "paragraph", "text": PHOTO_TEXT, "refs": [whole(sha)]}]}
    assert validate("artifact/body", body) == []


@pytest.mark.parametrize(("data", "state", "outcome"), [
    (HEIC, JobState.BLOCKED, OutcomeCode.NEEDS_CONVERSION),
    (PNG, JobState.FAILED, OutcomeCode.CORRUPT),
    (WEBP, JobState.FAILED, OutcomeCode.UNSUPPORTED),
], ids=["heic", "broken png", "webp"])
async def test_a_photo_that_is_not_a_whole_jpeg_or_png_is_not_sent(tmp_path, data, state, outcome):
    """A PNG is seen since #8 PR6c (decision 7), once it reads as a whole one; HEIC and WEBP stay as they were."""
    async with lecture_hub(tmp_path) as hub:
        await hub.photos(await hub.session(), data)
        await hub.settle()
        [seen] = await hub.jobs(SEE)

    assert (seen.state, seen.outcome_code) == (state, outcome)
    assert hub.sent(Capability.SEE) == []


async def test_without_ffmpeg_a_segment_waits_for_conversion_and_nothing_is_sent(tmp_path):
    async with lecture_hub(tmp_path, ffmpeg=False) as hub:
        await hub.recording(await hub.session())
        await hub.settle()
        transcribing = await hub.jobs(TRANSCRIBE)
        notes = await hub.jobs(NOTE)

    assert [(job.state, job.outcome_code) for job in transcribing] == [(JobState.BLOCKED, OutcomeCode.NEEDS_CONVERSION)] * 2
    assert all("ffmpeg" in job.error for job in transcribing)
    assert hub.sent(Capability.TRANSCRIBE) == []
    assert notes == []


async def test_the_prompt_names_each_block_by_a_short_alias_and_never_by_its_id(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        await hub.recording(await hub.session(), photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        [prompt] = hub.sent(Capability.GENERATE)

    assert [prompt.text.index(f"[B:{n}]") for n in range(1, 6)] == sorted(prompt.text.index(f"[B:{n}]") for n in range(1, 6))
    assert "[B:6]" not in prompt.text
    assert HEX_ID.search(prompt.text) is None
    assert "40000 ms 동안 말한 내용" in prompt.text and PHOTO_TEXT in prompt.text
    assert prompt.schema is not None


async def test_a_citation_of_a_block_or_alias_the_prompt_did_not_hold_is_refused_and_counted(tmp_path):
    """Decision 6 and D13: what the model cites is checked against the blocks this prompt held; anything else, an
    alias it was not given, a misshapen one or a block's real id, is dropped, and a block left without any is shown
    as unsupported."""
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.session())
        await hub.settle()
        [transcript] = [each for each in await hub.artifacts(TRANSCRIPT) if each["subject_ref"] == f"blob:{blobs(recording)[0]}"]
        real_id = (await hub.body(transcript))["blocks"][0]["id"]
    reply = {
        "blocks": [
            block("paragraph", "근거가 섞인 문단", "B:2", "B:99", "B:01", "B:2, B:3", real_id, "B:3"),
            block("paragraph", "근거 없는 문단", "B:6"),
        ],
        "suggestions": [suggestion("exam", "중간고사", "2026-04-20", None, "B:42")],
    }
    (tmp_path / "again").mkdir()
    async with lecture_hub(tmp_path / "again", answer=answering(reply)) as hub:
        course = await hub.course()
        recording = await hub.recording(await hub.session(course))
        await hub.settle()
        _, body = await the_note(hub)
        [proposed] = await hub.suggestions()

    capture = recording["id"]
    assert [each["refs"] for each in body["blocks"]] == [[media_time(45_990, 100_000, capture=capture), media_time(100_000, 140_000, capture=capture)], []]
    assert body["warnings"] == [{"code": "citations_refused", "payload": {"count": 6}}]
    assert proposed["evidence"] == []
    assert proposed["proposed"] == {"kind": "exam", "title": "중간고사", "fields": {"course_id": course}, "starts_at": {"date": "2026-04-20", "tz": "Asia/Seoul"}, "all_day": True}
    assert validate("artifact/lecture_note", body) == []


async def test_a_quiz_whose_answer_is_not_one_of_its_choices_and_a_block_of_no_known_type_are_refused(tmp_path):
    reply = {"blocks": [
        block("quiz", "답이 범위 밖", "B:1", choices=["가", "나"], answer=2),
        block("quiz", "보기가 하나", "B:1", choices=["가"], answer=0),
        block("quiz", "답이 음수", "B:1", choices=["가", "나"], answer=-1),
        block("quiz", "답이 참", "B:1", choices=["가", "나"], answer=True),
        block("image", "그림", "B:1"),
        block("quiz", "맞는 퀴즈", "B:1", choices=["가", "나"], answer=0),
        block("paragraph", "   "),
    ], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(reply)) as hub:
        await hub.recording(await hub.session())
        await hub.settle()
        note, body = await the_note(hub)

    assert [(each["text"], each["payload"]) for each in body["blocks"]] == [("맞는 퀴즈", {"choices": ["가", "나"], "answer": 0})]
    assert body["blocks"][0]["id"] == block_id(note["job_key"], 0)
    assert body["warnings"] == [{"code": "blocks_refused", "payload": {"count": 6}}]


async def test_an_answer_that_is_not_the_notes_shape_fails_the_job_and_records_nothing(tmp_path):
    def answer(capability, payload):
        return "이건 JSON이 아니다" if capability is Capability.GENERATE else answering()(capability, payload)

    async with lecture_hub(tmp_path, answer=answer) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        [writing] = await hub.jobs(NOTE)
        recorded = await hub.artifacts(LECTURE_NOTE)
        proposed = await hub.suggestions()

    assert writing.state is JobState.FAILED and len(hub.sent(Capability.GENERATE)) == 1
    assert recorded == [] and proposed == []


async def test_inputs_the_note_provider_may_not_take_are_left_out_of_its_prompt_and_counted_in_the_note(tmp_path):
    """Decision 7: a local_only photo in a cloud-noted session leaves the note to the rest and says one was left out;
    its own job is policy_blocked, which decision 10's permission retries."""
    reply = {"blocks": [block("paragraph", "연결리스트의 삽입", "B:1", "B:2")], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(reply)) as hub:
        session = await hub.session()
        recording = await hub.recording(session, segments=(SEGMENT_1,))
        await hub.photos(session, camera_photo(), policy="local_only")
        await hub.settle()
        note, body = await the_note(hub)
        [seen] = await hub.jobs(SEE)
        [transcript] = await hub.artifacts(TRANSCRIPT)
        [sent] = await hub.sends(Capability.GENERATE)

    assert (seen.state, seen.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert body["warnings"] == [{"code": "inputs_excluded", "payload": {"count": 1}}]
    assert note["input_hashes"] == blobs(recording)
    assert sent["inputs"] == [f"artifact:{transcript['id']}"] and sent["policy"] == "cloud_allowed"
    assert hub.sent(Capability.SEE) == []


async def test_a_photo_its_policy_blocked_is_described_and_noted_once_the_policy_allows_it_and_its_job_is_retried(tmp_path):
    """Decision 10: loosening a photo's policy and retrying its policy_blocked job describes it, and the session gets
    a new note that holds it; the recording is not transcribed again."""
    reply = {"blocks": [block("paragraph", "칠판과 강의", "B:1")], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(reply)) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        taken = await hub.photos(session, camera_photo(), policy="local_only")
        await hub.settle()
        [blocked] = await hub.jobs(SEE)
        loosened = {"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "attachment", "id": taken["attachments"][0]["id"],
                    "set": {"cloud_policy": {"from": "local_only", "to": "cloud_allowed"}}}
        [patched] = await mutations.apply(hub.core.db, [loosened], hub.core.hub_device)
        await hub.core.db.write(lambda tx: jobs.retry(tx, blocked.id, now=hub.clock()))
        await hub.settle()
        [seen] = await hub.jobs(SEE)
        notes = await hub.jobs(NOTE)
        bodies = [await hub.body(each) for each in await hub.artifacts(LECTURE_NOTE)]

    assert (blocked.outcome_code, patched["result"]) == (OutcomeCode.POLICY_BLOCKED, "applied")
    assert seen.id == blocked.id and seen.state is JobState.SUCCEEDED
    assert [job.state for job in notes] == [JobState.SUCCEEDED] * 2
    assert bodies[0]["warnings"] == [{"code": "inputs_excluded", "payload": {"count": 1}}] and "warnings" not in bodies[1]
    assert len(hub.sent(Capability.TRANSCRIBE)) == 2 and len(hub.sent(Capability.SEE)) == 1


async def test_planning_a_session_again_plans_nothing_new_until_its_inputs_change(tmp_path):
    """Decision 3: plan_session converges. The same inputs give the same jobs, whoever plans them; a photo that joins
    the session gets its own job, and once that ends a new note; then nothing again."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        keys = {job.job_key for job in await hub.jobs()}
        planned = await hub.plan(session)
        planned_again = await hub.plan(session)
        [first_note] = await hub.jobs(NOTE)

        await hub.photos(session, camera_photo())
        await hub.settle()
        notes = await hub.jobs(NOTE)
        [seen] = await hub.jobs(SEE)
        [described] = await hub.artifacts(IMAGE_DESCRIPTION)
        transcribing = await hub.jobs(TRANSCRIBE)
        settled = {job.job_key for job in await hub.jobs()}
        finally_planned = await hub.plan(session)
        current = await hub.core.db.read(lambda snap: artifacts.current(snap, f"item:{session}", LECTURE_NOTE))

    def key(spec):
        return jobs.job_key(spec, hub.registry.pipeline(spec.job_type))

    assert planned == planned_again
    assert [spec.job_type for spec in planned] == [NOTE] and key(planned[0]) == first_note.job_key
    assert {key(spec) for spec in planned} <= keys
    assert len(transcribing) == 1 and seen.state is JobState.SUCCEEDED
    assert [job.state for job in notes] == [JobState.SUCCEEDED, JobState.SUCCEEDED]
    assert notes[1].params["inputs"] == [*notes[0].params["inputs"], described["id"]]
    assert {key(spec) for spec in finally_planned} <= settled and len(finally_planned) == 1
    assert current["job_key"] == notes[1].job_key


async def test_a_reprocess_of_the_recording_transcribes_it_again_and_writes_a_new_note(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        await hub.core.db.write(lambda tx: ingest.reprocess(tx, [recording["id"]]))
        await hub.settle()
        transcribing = await hub.jobs(TRANSCRIBE)
        notes = await hub.jobs(NOTE)

    assert [job.state for job in transcribing] == [JobState.SUCCEEDED] * 2
    assert transcribing[1].params[ingest.REPROCESS] and ingest.REPROCESS not in transcribing[0].params
    assert [job.state for job in notes] == [JobState.SUCCEEDED] * 2
    assert len(hub.sent(Capability.TRANSCRIBE)) == 4


async def test_the_note_and_its_suggestions_are_recorded_in_one_transaction(tmp_path, monkeypatch):
    """A note whose suggestions could not be written is not recorded either; its job runs again and records both."""
    async with lecture_hub(tmp_path) as hub:
        await hub.recording(await hub.session(), photos=[(camera_photo(), PHOTO_AT_NS)])
        with monkeypatch.context() as broken:
            def propose(*args, **kwargs):
                raise RuntimeError("the disk is full")
            broken.setattr(suggestions, "propose", propose)
            await hub.settle()
            [writing] = await hub.jobs(NOTE)
            unrecorded = await hub.artifacts(LECTURE_NOTE)
            unproposed = await hub.suggestions()
        await hub.settle(retries=1)
        [written] = await hub.jobs(NOTE)
        recorded = await hub.artifacts(LECTURE_NOTE)
        proposed = await hub.suggestions()

    assert writing.state is JobState.RETRY_WAIT and "the disk is full" in writing.error
    assert unrecorded == [] and unproposed == []
    assert written.state is JobState.SUCCEEDED
    assert len(recorded) == 1 and [each["source_artifact_id"] for each in proposed] == [recorded[0]["id"]]


async def test_a_retry_after_the_note_was_recorded_calls_no_provider(tmp_path, monkeypatch):
    """Decision 12: a Hub that recorded the note and stopped before the job ended runs the job again for nothing."""
    async with lecture_hub(tmp_path) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        finish = jobs.finish
        stopped = []

        def stop_once(tx, job_id, result, **kwargs):
            if jobs.get(tx, job_id).job_type == NOTE and not stopped:
                stopped.append(job_id)
                raise RuntimeError("the Hub stopped")
            return finish(tx, job_id, result, **kwargs)

        monkeypatch.setattr(jobs, "finish", stop_once)
        await hub.settle()
        waiting = await hub.jobs(NOTE)
        calls = len(hub.provider.calls)
        await hub.settle(retries=1)
        [written] = await hub.jobs(NOTE)
        recorded = await hub.artifacts(LECTURE_NOTE)

    assert [job.state for job in waiting] == [JobState.RETRY_WAIT] and len(recorded) == 1
    assert written.state is JobState.SUCCEEDED and len(hub.provider.calls) == calls


@pytest.mark.parametrize(("setting", "outcome"), [
    ("local_only", OutcomeCode.POLICY_BLOCKED),
    ("no key", OutcomeCode.NOT_SET_UP),
    ("confirm each send", OutcomeCode.CONFIRMATION_REQUIRED),
    ("no budget", OutcomeCode.BUDGET_BLOCKED),
])
async def test_each_denial_ends_the_job_blocked_with_its_own_reason(tmp_path, setting, outcome):
    options = {"key": setting != "no key", "confirm_each_send": setting == "confirm each send"}
    if setting == "no budget":
        options["monthly_usd"] = Decimal("0")
    async with lecture_hub(tmp_path, **options) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,), policy="local_only" if setting == "local_only" else "cloud_allowed")
        await hub.settle()
        [transcribing] = await hub.jobs(TRANSCRIBE)

    assert (transcribing.state, transcribing.outcome_code) == (JobState.BLOCKED, outcome)
    assert hub.provider.calls == []


async def test_a_job_not_set_up_goes_on_once_its_key_is_stored_and_it_is_retried(tmp_path):
    async with lecture_hub(tmp_path, key=False) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,), photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        blocked = await hub.jobs()
        hub.store_key()
        for job in blocked:
            if job.state is JobState.BLOCKED:
                await hub.core.db.write(lambda tx, job=job: jobs.retry(tx, job.id, now=hub.clock()))
        await hub.settle()
        after = await hub.jobs()
        transcripts = await hub.artifacts(TRANSCRIPT)

    assert sorted((job.job_type, job.outcome_code) for job in blocked if job.state is JobState.BLOCKED) == [
        (SEE, OutcomeCode.NOT_SET_UP), (TRANSCRIBE, OutcomeCode.NOT_SET_UP)]
    assert {job.job_type: job.state for job in after} == {"capture.ingest": JobState.SUCCEEDED, TRANSCRIBE: JobState.SUCCEEDED,
                                                         SEE: JobState.SUCCEEDED, NOTE: JobState.SUCCEEDED}
    assert len(transcripts) == 1


async def test_a_job_planned_before_any_provider_was_set_goes_on_once_one_is_set_and_it_is_retried(tmp_path):
    async with lecture_hub(tmp_path, routes=False) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        [blocked] = await hub.jobs(TRANSCRIBE)
        await hub.core.db.write(set_up_all)
        await hub.core.db.write(lambda tx: jobs.retry(tx, blocked.id, now=hub.clock()))
        await hub.settle()
        [transcribed] = await hub.jobs(TRANSCRIBE)
        [transcript] = await hub.artifacts(TRANSCRIPT)

    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, OutcomeCode.NOT_SET_UP)
    assert transcribed.id == blocked.id and transcribed.state is JobState.SUCCEEDED
    assert (transcript["provider"], transcript["model"]) == (STT.provider, STT.model)


async def test_a_job_planned_under_one_model_is_sent_to_that_model(tmp_path):
    """D4: the model is part of what a job is, so a job runs on the model it was planned under."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.core.db.write(lambda tx: set_up_all(tx, stt=Route(STT.provider, "fake-stt-old")))
        await hub.recording(session, segments=(SEGMENT_1,))
        ingested = await hub.runner.run_one()
        await hub.core.db.write(set_up_all)
        await hub.settle()
        [transcript] = await hub.artifacts(TRANSCRIPT)
        models = {model for called, model, _, _ in hub.provider.calls if called is Capability.TRANSCRIBE}

    assert ingested.job_type == "capture.ingest"
    assert models == {"fake-stt-old"} and transcript["model"] == "fake-stt-old"


async def test_one_approval_of_a_segments_whole_cost_lets_every_piece_of_it_go(tmp_path):
    """Asking before each send asks once for a segment: the user approves its pieces as one, and a retry sends each
    piece once, rather than asking again for each next piece."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        denials = []
        for name in ("call", "judge"):
            original = getattr(hub.gateway, name)

            async def spy(*args, original=original, **kwargs):
                made = await original(*args, **kwargs)
                if isinstance(made, Denied):
                    denials.append(made)
                return made
            setattr(hub.gateway, name, spy)
        await hub.recording(await hub.session(), segments=(SEGMENT_0,))
        await hub.settle()
        [blocked] = await hub.jobs(TRANSCRIBE)
        [denied] = [each for each in denials if each.estimate.capability is Capability.TRANSCRIBE]
        await hub.core.db.write(lambda tx: approve(tx, blocked.job_key, ApprovalKind.CONFIRMATION, denied.estimate.approve_usd, at=hub.clock()))
        await hub.core.db.write(lambda tx: jobs.retry(tx, blocked.id, now=hub.clock()))
        await hub.settle()
        [transcribed] = await hub.jobs(TRANSCRIBE)

    assert blocked.outcome_code is OutcomeCode.CONFIRMATION_REQUIRED
    assert denied.estimate.units == {"audio_seconds": 46 + 55}
    assert transcribed.state is JobState.SUCCEEDED
    assert [piece.duration_ms for piece in hub.sent(Capability.TRANSCRIBE)] == [45_990, 54_010]


async def test_each_job_state_change_sends_the_rows_it_is_about_again_with_their_processing_summary(tmp_path):
    async with lecture_hub(tmp_path, key=False) as hub:
        session = await hub.session()
        since = (await hub.core.db.read(lambda snap: changes.page(snap, 0, 1000)))["next_since"]
        recording = await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await hub.core.db.read(lambda snap: changes.page(snap, since, 1000))
        hub.store_key()
        [transcribing] = await hub.jobs(TRANSCRIBE)
        await hub.core.db.write(lambda tx: jobs.retry(tx, transcribing.id, now=hub.clock()))
        await hub.settle()
        done = await hub.core.db.read(lambda snap: changes.page(snap, blocked["next_since"], 1000))

    def summaries(page, entity):
        return {change["id"]: change["data"].get("processing_summary") for change in page["changes"] if change["entity"] == entity}

    segment = recording["attachments"][0]["id"]
    assert validate("sync/changes_page", blocked) == [] and validate("sync/changes_page", done) == []
    assert summaries(blocked, "attachment")[segment] == {"blocked": 1, "blocked_reasons": {"not_set_up": 1}}
    assert summaries(blocked, "capture")[recording["id"]] == {"succeeded": 1, "blocked": 1, "blocked_reasons": {"not_set_up": 1}}
    assert summaries(done, "attachment")[segment] == {"succeeded": 1}
    assert summaries(done, "capture")[recording["id"]] == {"succeeded": 2}
    assert summaries(done, "item")[session] == {"succeeded": 1}


async def test_transcripts_and_notes_are_searched_and_asked_about_under_their_inputs_policy(tmp_path):
    """#11's questions read the new types' blocks: a local_only recording's transcript is found but not sent to a cloud
    model, and the cloud one's transcript and note are cited by their Locators."""
    def answer(capability, payload):
        if capability is Capability.TRANSCRIBE:
            return f"연결리스트 {payload.duration_ms} ms"
        return answering()(capability, payload)

    local = Route("local", "fake-local-stt")
    async with lecture_hub(tmp_path, answer=answer, others=[FakeProvider(name="local", local=True, answer=answer)], stt=local) as hub:
        course = await hub.course()
        shared = await hub.recording(await hub.session(course, "1주차"), segments=(SEGMENT_1,))
        private = await hub.recording(await hub.session(course, "2주차"), segments=(SEGMENT_0,), policy="local_only")
        await hub.settle()
        await hub.core.search.catch_up(hub.core.db, hub.core.blobs)
        found = await hub.core.search.query(hub.core.db, Query.parse("연결리스트", limit=50))
        noted = await hub.core.search.query(hub.core.db, Query.parse("리프에", limit=50))
        answered = await qa.ask(hub.core, hub.gateway, "연결리스트는?", Filter(), f"qa:{uuid.uuid4()}", words="연결리스트")
        [prompt] = [payload for payload in hub.sent(Capability.GENERATE) if payload.schema is None]
        [note] = await hub.artifacts(LECTURE_NOTE)

    shared_segment, private_segment = blobs(shared)[0], blobs(private)[0]
    assert {hit.source for hit in found.hits} == {f"blob:{shared_segment}", f"blob:{private_segment}"}
    assert {hit.source for hit in noted.hits} == {note["subject_ref"]}
    assert "40000 ms" in prompt.text and "45990 ms" not in prompt.text
    assert answered.excluded >= 1 and answered.cited
    assert {locator["blob"] for cited in answered.cited for locator in cited.locators} == {shared_segment}


def describing_nothing(capability, payload):
    return "" if capability is Capability.SEE else answering(REPLY)(capability, payload)


def made_of(made, capture):
    """The Artifacts made of capture's Blobs, as a note's call names them."""
    held = {f"blob:{sha}" for sha in blobs(capture)}
    return sorted(f"artifact:{artifact['id']}" for artifact in made if artifact["subject_ref"] in held)


async def test_two_sessions_whose_photos_describe_to_nothing_each_get_their_note_of_their_own_inputs(tmp_path):
    """An empty description is the same bytes for every photo, so one content Blob (D2): each note still names the
    Artifacts of its own session by id, and the other session's photo neither breaks it nor reaches its policy."""
    async with lecture_hub(tmp_path, answer=describing_nothing) as hub:
        course = await hub.course()
        first, second = await hub.session(course, "1주차"), await hub.session(course, "2주차")
        earlier = await hub.recording(first, segments=(SEGMENT_1,), photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        later = await hub.recording(second, segments=(SEGMENT_0,), photos=[(OTHER_PHOTO, PHOTO_AT_NS)])
        await hub.settle()
        notes = await hub.jobs(NOTE)
        described = await hub.artifacts(IMAGE_DESCRIPTION)
        made = await hub.artifacts()
        sends = await hub.sends(Capability.GENERATE)

    assert len({each["content_blob"] for each in described}) == 1
    assert [(job.state, job.error) for job in notes] == [(JobState.SUCCEEDED, None)] * 2
    assert [sorted(send["inputs"]) for send in sends] == [made_of(made, earlier), made_of(made, later)]


async def test_two_sessions_holding_the_same_recording_each_note_it_from_its_one_transcript(tmp_path):
    """The same bytes recorded into two sessions are one Blob with one transcript; each session's note names that
    Artifact, not its content Blob."""
    async with lecture_hub(tmp_path, answer=answering(REPLY)) as hub:
        course = await hub.course()
        for title in ("1주차", "2주차"):
            await hub.recording(await hub.session(course, title), segments=(SEGMENT_1,))
        await hub.settle()
        notes = await hub.jobs(NOTE)
        [transcript] = await hub.artifacts(TRANSCRIPT)
        sends = await hub.sends(Capability.GENERATE)

    assert [job.state for job in notes] == [JobState.SUCCEEDED] * 2
    assert [send["inputs"] for send in sends] == [[f"artifact:{transcript['id']}"]] * 2


async def tightened_once_the_note_is_planned(hub) -> dict:
    """A session of a recording and a photo, run until its note is planned; then the photo is made local_only and
    every job run. The photo's Capture."""
    session = await hub.session()
    recording = await hub.recording(session, segments=(SEGMENT_1,), photos=[(camera_photo(), PHOTO_AT_NS)])
    while not await hub.jobs(NOTE):
        assert await hub.runner.run_one() is not None
    tightened = {"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "attachment", "id": recording["attachments"][1]["id"],
                 "set": {"cloud_policy": {"from": "cloud_allowed", "to": "local_only"}}}
    [patched] = await mutations.apply(hub.core.db, [tightened], hub.core.hub_device)
    assert patched["result"] == "applied"
    await hub.settle()
    return recording


async def test_a_policy_made_stricter_after_the_note_was_planned_blocks_that_note_before_anything_is_sent(tmp_path):
    """D8 at the note's call: every input is judged then, so the photo made local_only is not sent to the cloud model."""
    async with lecture_hub(tmp_path, answer=answering(REPLY)) as hub:
        await tightened_once_the_note_is_planned(hub)
        first = (await hub.jobs(NOTE))[0]
        [described] = await hub.artifacts(IMAGE_DESCRIPTION)
        sends = await hub.sends(Capability.GENERATE)

    assert (first.state, first.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert all(f"artifact:{described['id']}" not in send["inputs"] for send in sends)
    assert all(PHOTO_TEXT not in prompt.text for prompt in hub.sent(Capability.GENERATE))


async def test_a_note_blocked_by_a_stricter_policy_plans_its_session_again_without_that_input(tmp_path):
    """Decision 7: "그사이 정책이 엄격해졌으면 Blocked이고, 다시 계획합니다." The new note leaves the photo out and says so."""
    async with lecture_hub(tmp_path, answer=answering(REPLY)) as hub:
        await tightened_once_the_note_is_planned(hub)
        notes = await hub.jobs(NOTE)
        note, body = await the_note(hub)

    assert [(job.state, job.outcome_code) for job in notes] == [(JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED), (JobState.SUCCEEDED, None)]
    assert (notes[1].params["excluded"], len(notes[1].params["inputs"])) == (1, 1)
    assert note["job_key"] == notes[1].job_key
    assert body["warnings"] == [{"code": "inputs_excluded", "payload": {"count": 1}}]


async def test_the_note_leaves_out_what_its_own_provider_may_not_take_when_transcription_is_local(tmp_path):
    """Decision 7 with a local speech recognizer and a cloud note model: the local_only recording is transcribed, and
    the note, judged by the note model's provider, counts it out rather than being blocked by it."""
    local = Route("local", "fake-local-stt")
    async with lecture_hub(tmp_path, answer=answering(REPLY), others=[FakeProvider(name="local", local=True, answer=answering(REPLY))], stt=local) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.photos(session, camera_photo())
        await hub.settle()
        [note_job] = await hub.jobs(NOTE)
        note, body = await the_note(hub)

    assert note_job.state is JobState.SUCCEEDED
    assert body["warnings"] == [{"code": "inputs_excluded", "payload": {"count": 1}}]


async def test_a_note_written_without_an_input_its_job_could_not_process_says_so(tmp_path):
    """The note does not pass over what was not processed: without ffmpeg the recording waits for conversion, and the
    note of the photo alone warns that one input was left unprocessed."""
    async with lecture_hub(tmp_path, ffmpeg=False, answer=answering(REPLY)) as hub:
        await hub.recording(await hub.session(), photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        transcribing = await hub.jobs(TRANSCRIBE)
        note, body = await the_note(hub)

    assert {job.outcome_code for job in transcribing} == {OutcomeCode.NEEDS_CONVERSION}
    assert body["warnings"] == [{"code": "inputs_unprocessed", "payload": {"count": 2}}]


async def test_a_segment_job_a_restart_failed_lets_the_note_be_written_when_the_runner_starts_again(tmp_path):
    """A job left running past MAX_ATTEMPTS fails when the runner starts again; that start plans its session again, so
    the note is written of the rest."""
    async with lecture_hub(tmp_path, answer=answering(REPLY)) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,), photos=[(camera_photo(), PHOTO_AT_NS)])
        assert (await hub.runner.run_one()).job_type == ingest.INGEST
        [transcribing] = await hub.jobs(TRANSCRIBE)

        def left_running(tx):
            jobs.claim(tx, [TRANSCRIBE], now=hub.clock(), skipping=[])
            tx.execute("UPDATE processing_jobs SET attempts = ? WHERE id = ?", (MAX_ATTEMPTS, transcribing.id))

        await hub.core.db.write(left_running)
        await hub.settle()
        await hub.start()
        [failed] = await hub.jobs(TRANSCRIBE)
        [note_job] = await hub.jobs(NOTE)
        note, body = await the_note(hub)

    assert (failed.state, failed.error) == (JobState.FAILED, jobs.STOPPED_BY_RESTART)
    assert note_job.state is JobState.SUCCEEDED
    assert body["warnings"] == [{"code": "inputs_unprocessed", "payload": {"count": 1}}]


async def test_a_piece_that_failed_for_a_moment_is_sent_again_alone(tmp_path):
    """The pieces a segment's job sent before one failed are not bought again when the job runs again: two pieces and
    one dropped connection are three sends, not four."""
    calls = []

    def flaky(capability, payload):
        if capability is Capability.TRANSCRIBE:
            calls.append(payload.duration_ms)
            if len(calls) == 2:
                raise ConnectionResetError("dropped")
        return answering(REPLY)(capability, payload)

    async with lecture_hub(tmp_path, answer=flaky) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_0,))
        await hub.settle(retries=1)
        [transcribed] = await hub.jobs(TRANSCRIBE)
        [transcript] = await hub.artifacts(TRANSCRIPT)
        body = await hub.body(transcript)
        sends = await hub.sends(Capability.TRANSCRIBE)

    assert transcribed.state is JobState.SUCCEEDED
    assert calls == [45_990, 54_010, 54_010]
    assert len(sends) == 3
    assert [block["text"] for block in body["blocks"]] == ["45990 ms 동안 말한 내용", "54010 ms 동안 말한 내용"]


async def test_a_decode_that_runs_out_of_time_waits_to_run_again_rather_than_failing_as_corrupt(tmp_path, monkeypatch):
    """A segment ffmpeg has not decoded within its time is not known to be corrupt (a busy Hub can be slow): the job
    runs again later, and decodes then."""
    monkeypatch.setattr(ffmpeg_tool, "DECODE_TIMEOUT_S", 1.0)
    slow = FFmpeg((sys.executable, "-c", "import time; time.sleep(60)"), "slow")
    async with lecture_hub(tmp_path) as hub:
        copy = hub.decoder.decode
        hub.decoder.decode = slow.decode
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        [waiting] = await hub.jobs(TRANSCRIBE)
        hub.decoder.decode = copy
        await hub.settle(retries=1)
        [transcribed] = await hub.jobs(TRANSCRIBE)

    assert (waiting.state, waiting.outcome_code) == (JobState.RETRY_WAIT, None)
    assert transcribed.state is JobState.SUCCEEDED


FIRST_PIECE = "45990 ms 동안 말한 내용"


def kept_texts(work) -> list[str]:
    """Every file under the Hub's work directory, as text."""
    return [path.read_text(encoding="utf-8", errors="replace") for path in sorted(work.rglob("*")) if path.is_file()]


def second_piece_drops(times: int):
    """The fake provider, but the first `times` sends of the 54010 ms piece drop."""
    dropped = []

    def answer(capability, payload):
        if capability is Capability.TRANSCRIBE and payload.duration_ms == 54_010 and len(dropped) < times:
            dropped.append(payload.duration_ms)
            raise ConnectionResetError("dropped")
        return answering(REPLY)(capability, payload)

    return answer


async def test_a_purged_recording_leaves_no_text_heard_of_it_in_the_work_directory(tmp_path):
    """U2: the pieces a segment's job heard before a send dropped are text made of the recording, so its purge takes
    them at once rather than when the Hub next opens."""
    async with lecture_hub(tmp_path, answer=second_piece_drops(1)) as hub:
        recording = await hub.recording(await hub.session(), segments=(SEGMENT_0,))
        await hub.settle()
        [waiting] = await hub.jobs(TRANSCRIBE)
        before = kept_texts(hub.core.layout.work)
        purged = await purge.purge_blob(hub.core.db, hub.core.blobs, blobs(recording)[0], hooks=hub.core.purge_hooks)
        after = kept_texts(hub.core.layout.work)

    assert waiting.state is JobState.RETRY_WAIT
    assert any(FIRST_PIECE in text for text in before)
    assert waiting.id in purged.cancelled
    assert not any(FIRST_PIECE in text for text in after), f"the purged recording's text is still in work/: {after}"


async def test_a_purged_recording_leaves_no_text_its_blocked_segment_job_heard(tmp_path):
    """A blocked job is not cancelled by a purge but released, and what it heard goes with the recording all the same."""
    async with lecture_hub(tmp_path, answer=second_piece_drops(1)) as hub:
        recording = await hub.recording(await hub.session(), segments=(SEGMENT_0,))
        await hub.settle()
        await hub.core.db.write(lambda tx: set_up_all(tx, confirm_each_send=True))
        await hub.settle(retries=1)
        [blocked] = await hub.jobs(TRANSCRIBE)
        before = kept_texts(hub.core.layout.work)
        purged = await purge.purge_blob(hub.core.db, hub.core.blobs, blobs(recording)[0], hooks=hub.core.purge_hooks)
        [released] = await hub.jobs(TRANSCRIBE)
        after = kept_texts(hub.core.layout.work)

    assert blocked.state is JobState.BLOCKED
    assert any(FIRST_PIECE in text for text in before)
    assert blocked.id not in purged.cancelled and jobs.is_released(released)
    assert not any(FIRST_PIECE in text for text in after), f"the purged recording's text is still in work/: {after}"


async def test_a_segment_job_that_failed_for_good_leaves_no_text_heard_of_it(tmp_path):
    """data_root.work (S15): a job's work directory goes when the job ends, and one that used up MAX_ATTEMPTS has."""
    async with lecture_hub(tmp_path, answer=second_piece_drops(MAX_ATTEMPTS)) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_0,))
        await hub.settle(retries=MAX_ATTEMPTS)
        [failed] = await hub.jobs(TRANSCRIBE)
        after = kept_texts(hub.core.layout.work)

    assert failed.state is JobState.FAILED
    assert not any(FIRST_PIECE in text for text in after), f"a failed job's heard text stays in work/: {after}"


async def test_a_segment_job_cancelled_while_it_waits_leaves_no_text_heard_of_it(tmp_path):
    async with lecture_hub(tmp_path, answer=second_piece_drops(1)) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_0,))
        await hub.settle()
        [waiting] = await hub.jobs(TRANSCRIBE)
        before = kept_texts(hub.core.layout.work)
        cancelled = await hub.runner.cancel(waiting.id)
        after = kept_texts(hub.core.layout.work)

    assert any(FIRST_PIECE in text for text in before)
    assert cancelled.state is JobState.CANCELLED
    assert after == []


async def test_a_segment_job_that_succeeded_leaves_nothing_in_its_work_directory(tmp_path):
    async with lecture_hub(tmp_path, answer=second_piece_drops(1)) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_0,))
        await hub.settle(retries=1)
        [done] = await hub.jobs(TRANSCRIBE)
        left = kept_texts(hub.core.layout.work)

    assert done.state is JobState.SUCCEEDED
    assert left == []


async def test_a_kept_piece_of_another_span_is_sent_again(tmp_path):
    async with lecture_hub(tmp_path, answer=answering(REPLY)) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_0,))
        assert (await hub.runner.run_one()).job_type == ingest.INGEST
        [transcribing] = await hub.jobs(TRANSCRIBE)
        kept = hub.core.layout.work / transcribing.id / "heard"
        kept.mkdir(parents=True)
        other_span = {"start_ms": 0, "end_ms": 1, "text": "다른 구간", "route": {"provider": STT.provider, "model": STT.model}}
        (kept / "0.json").write_text(json.dumps(other_span), encoding="utf-8")
        await hub.settle()
        [transcript] = await hub.artifacts(TRANSCRIPT)
        body = await hub.body(transcript)

    assert [payload.duration_ms for payload in hub.sent(Capability.TRANSCRIBE)] == [45_990, 54_010]
    assert "다른 구간" not in [block["text"] for block in body["blocks"]]


async def test_a_transcript_names_the_model_that_heard_every_piece_it_holds(tmp_path):
    """A segment's job planned before a transcription model was set sends to the one set when it runs; a piece an
    earlier attempt heard by another model is heard again, so the transcript is one model's and names it."""
    async with lecture_hub(tmp_path, answer=second_piece_drops(1), routes=False) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_0,))
        await hub.settle()
        [blocked] = await hub.jobs(TRANSCRIBE)
        await hub.core.db.write(lambda tx: set_up_all(tx))
        await hub.core.db.write(lambda tx: jobs.retry(tx, blocked.id, now=hub.clock()))
        await hub.settle()
        other = Route(FAKE, "fake-stt-2")
        await hub.core.db.write(lambda tx: set_up(tx, route=other, capability=Capability.TRANSCRIBE, prices=STT_PRICES, monthly_usd=Decimal("100")))
        await hub.settle(retries=1)
        [transcript] = await hub.artifacts(TRANSCRIPT)
        body = await hub.body(transcript)
        heard_by = {}
        for capability, model, payload, _ in hub.provider.calls:
            if capability is Capability.TRANSCRIBE:
                heard_by[payload.duration_ms] = model

    assert blocked.params["route"] is None
    assert transcript["model"] == other.model
    assert heard_by == {45_990: other.model, 54_010: other.model}, f"pieces heard by {heard_by}; the transcript names {transcript['model']}"
    assert [block["text"] for block in body["blocks"]] == [FIRST_PIECE, "54010 ms 동안 말한 내용"]


def left_running_at_its_last_attempt(hub, job_type):
    """What a Hub that stopped mid-job leaves: the job running, its attempts used up."""
    def left(tx):
        claimed = jobs.claim(tx, [job_type], now=hub.clock(), skipping=[])
        tx.execute("UPDATE processing_jobs SET attempts = ? WHERE id = ?", (MAX_ATTEMPTS, claimed.id))

    return hub.core.db.write(left)


async def test_a_photo_job_a_restart_failed_lets_the_note_be_written_when_the_runner_starts_again(tmp_path):
    async with lecture_hub(tmp_path, answer=answering(REPLY)) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,), photos=[(camera_photo(), PHOTO_AT_NS)])
        assert (await hub.runner.run_one()).job_type == ingest.INGEST
        await left_running_at_its_last_attempt(hub, SEE)
        await hub.settle()
        await hub.start()
        [failed] = await hub.jobs(SEE)
        [note_job] = await hub.jobs(NOTE)

    assert (failed.state, failed.error) == (JobState.FAILED, jobs.STOPPED_BY_RESTART)
    assert note_job.state is JobState.SUCCEEDED


async def test_a_later_start_writes_no_note_no_one_asked_for_after_the_note_model_changed(tmp_path):
    """A start plans again only the sessions of the jobs that start found left running: a job an earlier start failed
    has had its session planned then, and the note made then stands under a new note model (decision 3)."""
    async with lecture_hub(tmp_path, answer=answering(REPLY)) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,), photos=[(camera_photo(), PHOTO_AT_NS)])
        assert (await hub.runner.run_one()).job_type == ingest.INGEST
        await left_running_at_its_last_attempt(hub, TRANSCRIBE)
        await hub.settle()
        await hub.start()
        written = len(hub.sent(Capability.GENERATE))
        await hub.core.db.write(lambda tx: set_up(tx, route=Route(FAKE, "fake-llm-2"), capability=Capability.GENERATE, prices=PRICES, monthly_usd=Decimal("100")))
        await hub.start()
        notes = await hub.jobs(NOTE)

    assert written == 1
    assert len(notes) == 1, f"the later start wrote another note: {[job.params['route'] for job in notes]}"
    assert len(hub.sent(Capability.GENERATE)) == 1


async def test_a_segment_job_an_opening_without_a_runner_failed_still_lets_its_sessions_note_be_written(tmp_path):
    """A command that opens the data root while the Hub does not serve (the CLI) fails a job left running past its last
    attempt, and no runner is there to run its end hooks; the Hub's next start runs them, so the note is written."""
    async with lecture_hub(tmp_path, answer=answering(REPLY)) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,), photos=[(camera_photo(), PHOTO_AT_NS)])
        assert (await hub.runner.run_one()).job_type == ingest.INGEST
        await left_running_at_its_last_attempt(hub, TRANSCRIBE)
        await hub.settle()
        await hub.core.db.write(lambda tx: jobs.recover_after_restart(tx, now=hub.clock()))
        await hub.start()
        [failed] = await hub.jobs(TRANSCRIBE)
        notes = await hub.jobs(NOTE)

    assert (failed.state, failed.error) == (JobState.FAILED, jobs.STOPPED_BY_RESTART)
    assert [note.state for note in notes] == [JobState.SUCCEEDED], f"note jobs: {notes}"


async def test_a_segment_job_that_starts_with_no_transcription_model_sends_nothing_until_it_is_retried(tmp_path):
    """No route, no call: a model set while such an attempt runs is not picked up piece by piece, which would leave a
    transcript naming no model or several. The job waits as not set up, and its retry is heard by the model set."""
    async with lecture_hub(tmp_path, answer=answering(REPLY), routes=False) as hub:
        judge, set_once = hub.gateway.judge, []

        async def setting_meanwhile(*args, **kwargs):
            if not set_once:
                set_once.append(True)
                await hub.core.db.write(lambda tx: set_up_all(tx))
            return await judge(*args, **kwargs)

        hub.gateway.judge = setting_meanwhile
        await hub.recording(await hub.session(), segments=(SEGMENT_0,))
        await hub.settle()
        [blocked] = await hub.jobs(TRANSCRIBE)
        assert blocked.params["route"] is None
        assert (blocked.state, blocked.outcome_code, hub.sent(Capability.TRANSCRIBE)) == (JobState.BLOCKED, OutcomeCode.NOT_SET_UP, [])
        await hub.core.db.write(lambda tx: set_up_all(tx))
        await hub.core.db.write(lambda tx: jobs.retry(tx, blocked.id, now=hub.clock()))
        await hub.settle()
        [transcript] = await hub.artifacts(TRANSCRIPT)
        heard_by = {model for capability, model, _, _ in hub.provider.calls if capability is Capability.TRANSCRIBE}

    assert heard_by == {STT.model}
    assert (transcript["provider"], transcript["model"]) == (STT.provider, STT.model)


def failing_to_remove(paths):
    """shutil.rmtree, but a work directory in paths cannot be removed, as Windows refuses a file a process holds open."""
    real = shutil.rmtree

    def rmtree(path, *args, **kwargs):
        if Path(path) in paths and not kwargs.get("ignore_errors"):
            raise PermissionError(32, "The process cannot access the file because it is being used by another process", str(path))
        return real(path, *args, **kwargs)

    return rmtree


async def test_a_purge_leaves_a_running_segment_jobs_work_directory_to_its_runner(tmp_path, monkeypatch):
    """On Windows the directory of a job still running holds its ffmpeg's working directory and cannot go; the purge
    does not try, and the job's runner removes it once it stops the job (admin purge cancels it through the runner)."""
    async with lecture_hub(tmp_path, answer=answering(REPLY)) as hub:
        recording = await hub.recording(await hub.session(), segments=(SEGMENT_0,))
        assert (await hub.runner.run_one()).job_type == ingest.INGEST
        running = await hub.core.db.write(lambda tx: jobs.claim(tx, [TRANSCRIBE], now=hub.clock(), skipping=[]))
        work = hub.core.layout.work / running.id
        (work / "decoding").mkdir(parents=True)
        monkeypatch.setattr(shutil, "rmtree", failing_to_remove({work}))
        purged = await purge.purge_blob(hub.core.db, hub.core.blobs, blobs(recording)[0], hooks=hub.core.purge_hooks)
        monkeypatch.undo()
        left = work.exists()
        await hub.runner.cancel(running.id)

        assert running.id in purged.cancelled
        assert (purged.finished, purged.failed_hooks) == (True, ())
        assert left
        assert not work.exists()


async def two_segment_jobs_holding_what_they_heard(hub):
    """A recording whose segment job waits to retry with a piece it heard, and a reprocess's second job on it, the same."""
    recording = await hub.recording(await hub.session(), segments=(SEGMENT_0,))
    await hub.settle()
    await hub.core.db.write(lambda tx: ingest.reprocess(tx, [recording["id"]]))
    await hub.settle()
    waiting = await hub.jobs(TRANSCRIBE)
    assert [job.state for job in waiting] == [JobState.RETRY_WAIT, JobState.RETRY_WAIT]
    assert sum(FIRST_PIECE in text for text in kept_texts(hub.core.layout.work)) == 2
    return recording, waiting


async def test_a_purge_takes_the_work_directories_of_every_job_on_the_recording(tmp_path):
    async with lecture_hub(tmp_path, answer=second_piece_drops(2)) as hub:
        recording, _ = await two_segment_jobs_holding_what_they_heard(hub)
        await purge.purge_blob(hub.core.db, hub.core.blobs, blobs(recording)[0], hooks=hub.core.purge_hooks)
        after = kept_texts(hub.core.layout.work)

    assert not any(FIRST_PIECE in text for text in after), f"left after the purge: {after}"


async def test_a_purge_that_cannot_remove_one_work_directory_removes_the_others_and_that_one_at_the_next_maintenance(tmp_path, monkeypatch):
    """U2: a directory that cannot go (a file in use on Windows) leaves the purge unfinished, and the jobs after it in
    the purge's list still lose theirs; the next maintenance (finish_unfinished) removes the one left."""
    async with lecture_hub(tmp_path, answer=second_piece_drops(2)) as hub:
        recording, waiting = await two_segment_jobs_holding_what_they_heard(hub)
        first, second = sorted(job.id for job in waiting)
        monkeypatch.setattr(shutil, "rmtree", failing_to_remove({hub.core.layout.work / first}))
        purged = await purge.purge_blob(hub.core.db, hub.core.blobs, blobs(recording)[0], hooks=hub.core.purge_hooks)
        monkeypatch.undo()
        left = (hub.core.layout.work / first).exists(), (hub.core.layout.work / second).exists()
        finished = await purge.finish_unfinished(hub.core.db, hub.core.blobs, hub.core.purge_hooks)
        after = kept_texts(hub.core.layout.work)

    assert purged.failed_hooks == ("work",)
    assert left == (True, False)
    assert [each.failed_hooks for each in finished] == [()]
    assert after == []


async def test_a_start_after_the_note_model_changed_writes_no_note_when_no_job_was_left_running(tmp_path):
    async with lecture_hub(tmp_path, answer=answering(REPLY)) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,), photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        await hub.core.db.write(lambda tx: set_up(tx, route=Route(FAKE, "fake-llm-2"), capability=Capability.GENERATE, prices=PRICES, monthly_usd=Decimal("100")))
        await hub.start()
        notes = await hub.jobs(NOTE)

    assert len(notes) == 1


async def test_a_recording_no_job_was_planned_for_is_transcribed_when_its_session_is_planned_again(tmp_path):
    """A recording committed before this pipeline has no segment job; the next planning of its session (here a photo
    that joins it) plans one, as it plans every input that has none (decision 3)."""
    async with lecture_hub(tmp_path, answer=answering(REPLY)) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        assert (await hub.runner.run_one()).job_type == ingest.INGEST
        await hub.core.db.write(lambda tx: tx.execute("DELETE FROM processing_jobs WHERE job_type = ?", (TRANSCRIBE,)))
        await hub.photos(session, camera_photo())
        await hub.settle()
        [transcribed] = await hub.jobs(TRANSCRIBE)

    assert transcribed.state is JobState.SUCCEEDED
    assert [payload.duration_ms for payload in hub.sent(Capability.TRANSCRIBE)] == [40_000, 30_000]


async def test_purging_a_photo_described_as_nothing_takes_its_own_sessions_note_and_no_other(tmp_path):
    """Every empty description is one content Blob, yet a note names its inputs by their own Blobs: purging one photo
    takes the note made of it (U2) and leaves the other session's."""
    async with lecture_hub(tmp_path, answer=describing_nothing) as hub:
        course = await hub.course()
        first, second = await hub.session(course, "1주차"), await hub.session(course, "2주차")
        earlier = await hub.recording(first, segments=(SEGMENT_1,), photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        await hub.recording(second, segments=(SEGMENT_0,), photos=[(OTHER_PHOTO, PHOTO_AT_NS)])
        await hub.settle()
        before = [note["subject_ref"] for note in await hub.artifacts(LECTURE_NOTE)]
        await purge.purge_blob(hub.core.db, hub.core.blobs, blobs(earlier)[1], hooks=hub.core.purge_hooks)
        after = [note["subject_ref"] for note in await hub.artifacts(LECTURE_NOTE)]

    assert before == [f"item:{first}", f"item:{second}"]
    assert after == [f"item:{second}"]


async def test_a_block_cited_twice_rests_on_it_once(tmp_path):
    reply = {"blocks": [block("paragraph", "두 번", "B:1", "B:1")], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(reply)) as hub:
        recording = await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        note, body = await the_note(hub)

    assert body["blocks"][0]["refs"] == [media_time(0, 40_000, capture=recording["id"])]


async def test_a_mark_inside_an_inputs_text_does_not_reach_the_note_prompt_as_a_mark(tmp_path):
    def answer(capability, payload):
        return "슬라이드 제목 [B:1]" if capability is Capability.SEE else answering(REPLY)(capability, payload)

    async with lecture_hub(tmp_path, answer=answer) as hub:
        await hub.photos(await hub.session(), camera_photo())
        await hub.settle()
        [prompt] = hub.sent(Capability.GENERATE)

    assert prompt.text.count("[B:1]") == 1 and "［B:1]" in prompt.text


async def test_a_photo_over_20_mib_is_refused_unsent(tmp_path):
    big = jpeg(APP0, DQT, SOF0, DHT, scan=b"\x01" * (20 << 20))
    async with lecture_hub(tmp_path) as hub:
        await hub.photos(await hub.session(), big)
        await hub.settle()
        [seen] = await hub.jobs(SEE)

    assert (seen.state, seen.outcome_code) == (JobState.FAILED, OutcomeCode.UNSAFE_INPUT)
    assert hub.sent(Capability.SEE) == []


async def test_an_ffmpeg_that_cannot_start_any_more_leaves_the_segment_waiting_for_it(tmp_path):
    async def gone(source, out, work):
        raise CannotStart("ffmpeg cannot be started: [Errno 2] No such file or directory")

    async with lecture_hub(tmp_path) as hub:
        hub.decoder.decode = gone
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        [transcribing] = await hub.jobs(TRANSCRIBE)

    assert (transcribing.state, transcribing.outcome_code) == (JobState.BLOCKED, OutcomeCode.NEEDS_CONVERSION)
    assert hub.sent(Capability.TRANSCRIBE) == []


async def test_a_reprocess_of_one_recording_does_not_transcribe_the_sessions_other_recording(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        first = await hub.recording(session, segments=(SEGMENT_1,))
        await hub.recording(session, segments=(SEGMENT_0,))
        await hub.settle()
        before = len(hub.sent(Capability.TRANSCRIBE))
        await hub.core.db.write(lambda tx: ingest.reprocess(tx, [first["id"]]))
        await hub.settle()
        after = len(hub.sent(Capability.TRANSCRIBE))

    assert (before, after - before) == (4, 2)
