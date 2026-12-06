"""The recording and photo pipeline (#8 PR3; decisions 1, 2, 3, 6, 7, 12, 13, 14 and 15) against the fake provider.

A lecture session's segments are transcribed piece by piece and its photos described without their EXIF; once every
one of those jobs has ended, its note is written in one call that sees only the blocks it may, cites them by alias,
and proposes the assignments and exams it heard of. Every recording, photo and reply is synthetic.
"""

import hashlib
import re
import uuid
from decimal import Decimal

import pytest
from jpeg_files import GPS_TEXT, camera_photo, pixels_of
from fake_provider import FakeProvider
from lecture_harness import LLM, PHOTO_AT_NS, PHOTO_TEXT, SEGMENT_0, SEGMENT_1, STT, WHOLE_IMAGE, answering, block, lecture_hub, set_up_all, suggestion

from campuslife_contracts import canonical_json, validate
from campuslife_hub import artifacts, changes, ingest, jobs, mutations, qa, suggestions
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import IMAGE_DESCRIPTION, LECTURE_NOTE, NOTE, SEE, TRANSCRIBE, TRANSCRIPT
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers.approvals import ApprovalKind, approve
from campuslife_hub.providers.gateway import Denied
from campuslife_hub.search.index import Query
from campuslife_hub.search.scope import Filter

HEIC = b"\x00\x00\x00\x18ftypheic\x00\x00\x00\x00mif1heic" + b"\x00" * 32
PNG = b"\x89PNG\r\n\x1a\n" + b"\x00" * 32
HEX_ID = re.compile(r"\b[0-9a-f]{64}\b")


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
    (PNG, JobState.FAILED, OutcomeCode.UNSUPPORTED),
], ids=["heic", "png"])
async def test_a_photo_that_is_not_a_jpeg_is_not_sent(tmp_path, data, state, outcome):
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
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.photos(session, camera_photo(), policy="local_only")
        await hub.settle()
        note, body = await the_note(hub)
        [seen] = await hub.jobs(SEE)
        [transcript] = await hub.artifacts(TRANSCRIPT)
        [sent] = await hub.sends(Capability.GENERATE)

    assert (seen.state, seen.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert body["warnings"] == [{"code": "inputs_excluded", "payload": {"count": 1}}]
    assert note["input_hashes"] == [transcript["content_blob"]]
    assert sent["inputs"] == [f"blob:{transcript['content_blob']}"] and sent["policy"] == "cloud_allowed"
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
    assert notes[1].params["inputs"] == [*notes[0].params["inputs"], described["content_blob"]]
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
