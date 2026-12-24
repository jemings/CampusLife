"""#8 PR6d (decision 2): an audio file imported about a lecture session (role file, audio by identify) is transcribed
by the recording segments' own job (transcribe.segment), anchored on its Blob, and read by the session's note under
a label of its own; the same bytes are heard once. Synthetic WAV, MP3 and MP4, the fake provider."""

import sys
import uuid
from decimal import Decimal

import pytest
from audio_files import wav
from fake_provider import FakeProvider
from lecture_harness import (
    SEGMENT_0, SEGMENT_1, admin_client, answering, block, form_of, lecture_hub, set_up_all,
)
from jpeg_files import APP0, jpeg
from media_files import LECTURE_MP4, adts_frame, audio_entry, ftyp, movie, mpeg_frames, trak

import lecture_harness
from campuslife_hub import evidence, ffmpeg_tool, jobs, lectures, media, mutations
from campuslife_hub.ffmpeg_tool import FFmpeg
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import LECTURE_NOTE, NOTE, TRANSCRIBE, TRANSCRIPT
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.providers.approvals import ApprovalKind, approve

TALK = [(31_000, True)]
"""31 s with no quiet place: one piece."""
LONG_TALK = [(40_000, True), (1_000, False), (40_000, True)]
"""81 s, quiet at 40 s: pieces 0-40.99 s and 40.99-81 s."""


def sha_of(capture, index=0):
    return capture["attachments"][index]["blob_sha256"]


def blob_time(sha, start_ms, end_ms):
    return {"v": 1, "kind": "media_time", "blob": sha, "start_ms": start_ms, "end_ms": end_ms}


def note_prompts(hub) -> list[str]:
    return [payload.text for payload in hub.sent(Capability.GENERATE)]


async def audio(hub, session, data, *, name="guest-lecture.wav", mime="audio/wav", policy="cloud_allowed", role="file"):
    return await hub.document(session, data, name=name, mime=mime, policy=policy, role=role)


async def test_an_imported_audio_file_is_transcribed_on_its_blob_and_read_by_the_note_under_its_own_label(tmp_path):
    """NOTE_REPLY's paragraph cites B:3 (a piece of the recording) and B:5, the imported file's one piece: its place is
    a span of the file's Blob, not of the session's recording."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session)
        imported = await audio(hub, session, wav(TALK))
        await hub.settle()
        transcribing = await hub.jobs(TRANSCRIBE)
        sends = await hub.sends(Capability.TRANSCRIBE)
        transcripts = await hub.artifacts(TRANSCRIPT)
        [note_job] = await hub.jobs(NOTE)
        [note] = await hub.artifacts(LECTURE_NOTE)
        body = await hub.body(note)
        [prompt] = note_prompts(hub)

    sha = sha_of(imported)
    [own] = [job for job in transcribing if job.subject_ref == f"blob:{sha}"]
    [made] = [each for each in transcripts if each["subject_ref"] == f"blob:{sha}"]
    assert len(transcribing) == 3 and own.state is JobState.SUCCEEDED
    assert [send["inputs"] for send in sends].count([f"blob:{sha}"]) == 1
    assert made["id"] in note_job.params["inputs"] and sha in note_job.inputs
    assert "(audio file guest-lecture.wav) 31000 ms 동안 말한 내용" in prompt
    assert prompt.index("(audio file guest-lecture.wav)") > prompt.index("] 40000 ms 동안 말한 내용")
    assert body["blocks"][1]["refs"][-1] == blob_time(sha, 0, 31_000)
    assert all(ref.get("capture") != recording["id"] or "blob" not in ref for ref in body["blocks"][1]["refs"])


async def test_a_session_of_imported_audio_alone_has_a_note_whose_citations_the_hub_checks(tmp_path):
    """D13: the model cites aliases; one the prompt held becomes the block's Locator, one it did not is refused."""
    note = {"blocks": [block("paragraph", "초청 강연의 요지.", "B:1", "B:7")], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(note)) as hub:
        session = await hub.session()
        imported = await audio(hub, session, wav(TALK))
        await hub.settle()
        [made] = await hub.artifacts(LECTURE_NOTE)
        body = await hub.body(made)

    assert body["blocks"][0]["refs"] == [blob_time(sha_of(imported), 0, 31_000)]
    assert {"code": "citations_refused", "payload": {"count": 1}} in body["warnings"]


@pytest.mark.parametrize("file_first", [False, True])
async def test_a_recording_segment_also_imported_into_its_own_session_is_one_input_heard_once(tmp_path, file_first):
    """Within a session a Blob is one input (session_inputs); across sessions see the one-pass test below."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        if file_first:
            await audio(hub, session, wav(SEGMENT_0))
            await hub.settle()
        await hub.recording(session, segments=(SEGMENT_0, SEGMENT_1))
        if not file_first:
            await hub.settle()
            await audio(hub, session, wav(SEGMENT_0))
        await hub.settle()
        transcribing = await hub.jobs(TRANSCRIBE)
        sent = hub.sent(Capability.TRANSCRIBE)

    assert len(transcribing) == 2 and all(job.state is JobState.SUCCEEDED for job in transcribing)
    assert len(sent) == 4


async def test_the_same_bytes_allowed_in_one_session_and_blocked_as_a_file_in_another_are_not_heard(tmp_path):
    """One job per Blob takes the strictest policy of its Attachments (as PR6c's review checked for images)."""
    async with lecture_hub(tmp_path) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_0,))
        await audio(hub, await hub.session(title="4주차", date="2026-03-09"), wav(SEGMENT_0), policy="blocked")
        await hub.settle()
        [heard_job] = await hub.jobs(TRANSCRIBE)

    assert (heard_job.state, heard_job.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert hub.sent(Capability.TRANSCRIBE) == []


@pytest.mark.parametrize(("data", "name", "mime", "role"), [
    (LECTURE_MP4, "lecture.mp4", "video/mp4", "file"),
    (wav(TALK), "notes.wav", "audio/wav", "text"),
    (b"not audio at all, only text\n" * 4, "fake.wav", "audio/wav", "file"),
], ids=["a video", "role text", "text named .wav"])
async def test_what_identify_does_not_read_as_audio_of_role_file_is_not_transcribed(tmp_path, data, name, mime, role):
    """Decision 2: audio only; a video's frames and sound have no owner (D33)."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await audio(hub, session, data, name=name, mime=mime, role=role)
        await hub.settle()
        transcribing = await hub.jobs(TRANSCRIBE)
        notes = await hub.jobs(NOTE)

    assert len(transcribing) == 1
    assert [job.state for job in notes] == [JobState.SUCCEEDED]


async def test_an_audio_file_that_does_not_decode_fails_as_corrupt_and_sends_nothing(tmp_path):
    """The harness decoder copies, so MP3 frames reach the cutter undecoded, as a decode failure would."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        imported = await audio(hub, session, mpeg_frames(40), name="talk.mp3", mime="audio/mpeg")
        await hub.settle()
        [failed] = await hub.jobs(TRANSCRIBE)

    assert failed.subject_ref == f"blob:{sha_of(imported)}"
    assert (failed.state, failed.outcome_code) == (JobState.FAILED, OutcomeCode.CORRUPT)
    assert hub.sent(Capability.TRANSCRIBE) == []


async def test_an_empty_audio_file_sends_nothing_and_a_silent_one_adds_nothing_to_the_note(tmp_path):
    def answer(capability, payload):
        if capability is Capability.TRANSCRIBE and payload.duration_ms == 31_000:
            return ""
        return answering()(capability, payload)

    async with lecture_hub(tmp_path, answer=answer) as hub:
        session = await hub.session()
        await hub.recording(session)
        empty = await audio(hub, session, wav([]), name="empty.wav")
        silent = await audio(hub, session, wav([(31_000, False)]), name="silent.wav")
        await hub.settle()
        transcribing = {job.subject_ref: job for job in await hub.jobs(TRANSCRIBE)}
        transcripts = {each["subject_ref"]: each for each in await hub.artifacts(TRANSCRIPT)}
        empty_body = await hub.body(transcripts[f"blob:{sha_of(empty)}"])
        silent_body = await hub.body(transcripts[f"blob:{sha_of(silent)}"])
        [prompt] = note_prompts(hub)

    assert transcribing[f"blob:{sha_of(empty)}"].state is transcribing[f"blob:{sha_of(silent)}"].state is JobState.SUCCEEDED
    assert empty_body["blocks"] == [] and silent_body["blocks"] == []
    assert len(hub.sent(Capability.TRANSCRIBE)) == 4 + 1
    assert "empty.wav" not in prompt and "silent.wav" not in prompt


async def test_a_blocked_audio_file_is_never_sent_and_the_note_counts_it_out(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session)
        imported = await audio(hub, session, wav(TALK), policy="blocked")
        await hub.settle()
        held = [job for job in await hub.jobs(TRANSCRIBE) if job.subject_ref == f"blob:{sha_of(imported)}"]
        [note_job] = await hub.jobs(NOTE)
        left_out = await hub.left_out(note_job)
        sends = await hub.sends(Capability.TRANSCRIBE)

    assert [(job.state, job.outcome_code) for job in held] == [(JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)]
    assert left_out == (1, 0)
    assert [f"blob:{sha_of(imported)}"] not in [send["inputs"] for send in sends]


def failing_once(at: int):
    """answering(), but the at-th TRANSCRIBE call (from 1) raises once, as a provider error would."""
    calls = {"made": 0, "failed": False}
    other = answering()

    def answer(capability, payload):
        if capability is Capability.TRANSCRIBE:
            calls["made"] += 1
            if calls["made"] == at and not calls["failed"]:
                calls["failed"] = True
                raise RuntimeError("the provider failed")
        return other(capability, payload)
    return answer


async def test_a_long_file_the_budget_holds_back_is_heard_once_approved_and_the_note_follows(tmp_path):
    """The budget guard (decision 2): the approval covers what the job sent so far and what is left (the PR2 and 6b
    rule), a piece heard before a provider error is not sent again (the 40.01 s left round up to 41), and the note is
    planned once it is heard (the same budget then holds the note back for its own approval)."""
    async with lecture_hub(tmp_path, answer=failing_once(2)) as hub:
        session = await hub.session()
        imported = await audio(hub, session, wav(LONG_TALK))
        await hub.settle()
        [failed_once] = await hub.jobs(TRANSCRIBE)
        await hub.core.db.write(lambda tx: set_up_all(tx, monthly_usd=Decimal("0")))
        await hub.settle(retries=1)
        [blocked] = await hub.jobs(TRANSCRIBE)
        notes_while_blocked = await hub.jobs(NOTE)
        await hub.core.db.write(lambda tx: approve(tx, blocked.job_key, ApprovalKind.BUDGET, Decimal(blocked.estimate["approve_usd"]), at=hub.clock()))
        await hub.core.db.write(lambda tx: jobs.retry(tx, blocked.id, now=hub.clock()))
        await hub.settle()
        [done] = await hub.jobs(TRANSCRIBE)
        [made] = await hub.artifacts(TRANSCRIPT)
        body = await hub.body(made)
        notes = await hub.jobs(NOTE)
        sent = hub.sent(Capability.TRANSCRIBE)

    assert failed_once.state is JobState.RETRY_WAIT
    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, OutcomeCode.BUDGET_BLOCKED)
    assert blocked.estimate["units"]["audio_seconds"] == 41
    assert Decimal(blocked.estimate["approve_usd"]) == Decimal(blocked.estimate["job_spent_usd"]) + Decimal(blocked.estimate["cost_usd"])
    assert notes_while_blocked == []
    assert done.state is JobState.SUCCEEDED and len(sent) == 1 + 1 + 1
    assert [ref for each in body["blocks"] for ref in each["refs"]] == [blob_time(sha_of(imported), 0, 40_990), blob_time(sha_of(imported), 40_990, 81_000)]
    assert [(job.state, job.outcome_code, job.params["inputs"]) for job in notes] == [(JobState.BLOCKED, OutcomeCode.BUDGET_BLOCKED, [made["id"]])]


async def test_a_budget_too_small_for_the_whole_file_holds_it_back_before_anything_is_sent(tmp_path):
    """The whole file is judged from the length the media extractor read, before it is decoded (PR6d Fix 1): its 81 s
    and a second for the rounding of each piece of at least 30 s past the first it may be cut into."""
    async with lecture_hub(tmp_path, monthly_usd=Decimal("0")) as hub:
        session = await hub.session()
        await audio(hub, session, wav(LONG_TALK))
        await hub.settle()
        [blocked] = await hub.jobs(TRANSCRIBE)

    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, OutcomeCode.BUDGET_BLOCKED)
    assert blocked.estimate["units"]["audio_seconds"] == 82
    assert hub.sent(Capability.TRANSCRIBE) == [] and hub.decoder.calls == []


async def test_a_local_only_audio_file_is_offered_for_the_cloud_on_the_session_page(tmp_path):
    """The note is written on this computer, so only speech recognition, which is in the cloud, holds the file back;
    no route reads images, so nothing else would."""

    def routed(tx):
        provider_settings.set_route(tx, Capability.GENERATE, Route("local", "fake-local-llm"))
        provider_settings.set_route(tx, Capability.SEE, None)

    async with lecture_hub(tmp_path, others=[FakeProvider(name="local", local=True, answer=answering())]) as hub:
        await hub.core.db.write(routed)
        session = await hub.session()
        imported = await audio(hub, session, wav(TALK), policy="local_only")
        await hub.settle()
        [held] = await hub.jobs(TRANSCRIBE)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/allow-cloud")

    assert (held.state, held.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert form[f"from:{imported['attachments'][0]['id']}"] == "local_only"


SRT = "1\n00:00:01,000 --> 00:00:04,000\n이진 트리의 삽입을 설명합니다\n\n".encode()


async def test_a_subtitle_file_is_labelled_a_file_not_an_audio_file(tmp_path):
    """PR6d review row 2: a subtitle file's cues cite spans of the file too; what labels a block audio is that its input
    was heard, not the shape of its refs."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session)
        await hub.document(session, SRT, name="lecture.srt", mime="application/x-subrip")
        await hub.settle()
        [prompt] = note_prompts(hub)

    assert "(file lecture.srt) 이진 트리의 삽입을 설명합니다" in prompt
    assert "(audio file lecture.srt)" not in prompt


@pytest.mark.parametrize("file_first", [False, True])
async def test_the_same_bytes_as_a_segment_of_the_sessions_recording_and_an_imported_file_are_the_segment(tmp_path, file_first):
    """PR6d review row 4: the input is the segment whatever the Captures' order: its place on the recording, no label,
    a recording's citation."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        if file_first:
            await audio(hub, session, wav(SEGMENT_0), name="exported-seg0.wav")
            await hub.settle()
        recording = await hub.recording(session, segments=(SEGMENT_0, SEGMENT_1))
        if not file_first:
            await audio(hub, session, wav(SEGMENT_0), name="exported-seg0.wav")
        await hub.settle()
        notes = await hub.artifacts(LECTURE_NOTE)
        body = await hub.body(notes[-1])
        prompt = note_prompts(hub)[-1]

    refs = [ref for each in body["blocks"] for ref in each["refs"]]
    assert "exported-seg0.wav" not in prompt
    assert not any("blob" in ref for ref in refs if ref.get("kind") == "media_time")
    assert {"v": 1, "kind": "media_time", "capture": recording["id"], "start_ms": 0, "end_ms": 45_990} in refs


async def test_one_planning_pass_that_meets_a_blob_as_a_segment_and_as_a_file_makes_one_job(tmp_path):
    """PR6d review row 3 (the reviewer's R3): file F, bytes S, is read before it is linked to session B; then one
    recording Capture of segment S about A and B is ingested, and Lectures.plan plans both on one snapshot: A meets S
    as a segment and B as the file. Only the same spec shares the job (D2)."""
    async with lecture_hub(tmp_path) as hub:
        a = await hub.session(title="3주차")
        b = await hub.session(title="4주차", date="2026-03-09")
        data = wav(SEGMENT_1)
        sha = await hub._put(data)
        attachment = {"id": str(uuid.uuid4()), "blob_sha256": sha, "role": "file", "declared_mime": "audio/wav",
                      "original_filename": "s.wav", "cloud_policy": "cloud_allowed"}
        await hub._committed({"id": str(uuid.uuid4()), "created_at": "2026-03-02T00:20:00.000Z", "origin": {"type": "import"},
                              "links": [], "attachments": [attachment]})
        await hub.settle()
        await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "create", "entity": "relation",
                                             "id": f"attachment:{attachment['id']}|about|item:{b}",
                                             "data": {"from": f"attachment:{attachment['id']}", "type": "about", "to": f"item:{b}"}}],
                              hub.core.hub_device)
        before = await hub.jobs(TRANSCRIBE)
        segment = {"id": str(uuid.uuid4()), "blob_sha256": sha, "role": "audio_segment", "seq": 0, "declared_mime": "audio/wav",
                   "cloud_policy": "cloud_allowed"}
        await hub._committed({"id": str(uuid.uuid4()), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "record"},
                              "links": [{"type": "about", "to": f"item:{a}"}, {"type": "about", "to": f"item:{b}"}],
                              "attachments": [segment], "timeline": lecture_harness.timeline([70_000])})
        await hub.settle()
        heard_jobs = await hub.jobs(TRANSCRIBE)
        sent = hub.sent(Capability.TRANSCRIBE)

    assert before == []
    assert len(heard_jobs) == 1 and len(sent) == 2


def relate(hub, source: str, session: str):
    return mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "create", "entity": "relation",
                                          "id": f"{source}|about|item:{session}",
                                          "data": {"from": source, "type": "about", "to": f"item:{session}"}}], hub.core.hub_device)


async def test_a_segment_of_one_session_and_a_file_of_another_planned_in_one_pass_share_the_job(tmp_path):
    """D2 once more, now that a session's segment wins over its imported copy (where the reviewer's R3 has session B
    meet the segment too): file F (bytes S), read and linked to session B alone; then one recording Capture about
    session A, of segment S and a photo linked to B as well, so its ingest plans A and B on one snapshot, A meeting S as
    a segment and B as the file. Only the same spec shares the job."""
    async with lecture_hub(tmp_path) as hub:
        a = await hub.session(title="3주차")
        b = await hub.session(title="4주차", date="2026-03-09")
        sha = await hub._put(wav(SEGMENT_1))
        file = {"id": str(uuid.uuid4()), "blob_sha256": sha, "role": "file", "declared_mime": "audio/wav", "original_filename": "s.wav",
                "cloud_policy": "cloud_allowed"}
        await hub._committed({"id": str(uuid.uuid4()), "created_at": "2026-03-02T00:20:00.000Z", "origin": {"type": "import"},
                              "links": [], "attachments": [file]})
        await hub.settle()
        await relate(hub, f"attachment:{file['id']}", b)
        photo = {"id": str(uuid.uuid4()), "blob_sha256": await hub._put(jpeg(APP0)), "role": "photo", "declared_mime": "image/jpeg",
                 "cloud_policy": "cloud_allowed"}
        await hub._committed({"id": str(uuid.uuid4()), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "record"},
                              "links": [{"type": "about", "to": f"item:{a}"}],
                              "attachments": [{"id": str(uuid.uuid4()), "blob_sha256": sha, "role": "audio_segment", "seq": 0,
                                               "declared_mime": "audio/wav", "cloud_policy": "cloud_allowed"}, photo],
                              "timeline": lecture_harness.timeline([70_000])})
        await relate(hub, f"attachment:{photo['id']}", b)
        before = await hub.jobs(TRANSCRIBE)
        await hub.settle()
        heard_jobs = await hub.jobs(TRANSCRIBE)
        sent = hub.sent(Capability.TRANSCRIBE)

    assert before == []
    assert len(heard_jobs) == 1 and len(sent) == 2


@pytest.mark.parametrize(("data", "name", "mime"), [
    (ftyp(b"M4A ", b"isom") + movie(trak(b"soun", audio_entry(), 48000, 48000 * 31), duration=31_000), "talk.m4a", "audio/mp4"),
    (adts_frame() * 200, "talk.aac", "audio/aac"),
], ids=["m4a", "aac"])
async def test_an_m4a_or_aac_file_is_heard(tmp_path, data, name, mime):
    """PR6d review row 6: a phone recorder's M4A and raw AAC are audio; the harness decoder only copies WAV, so the job
    is all this looks at."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        imported = await audio(hub, session, data, name=name, mime=mime)
        await hub.settle()
        heard_jobs = await hub.jobs(TRANSCRIBE)

    assert [job.subject_ref for job in heard_jobs] == [f"blob:{sha_of(imported)}"]


async def test_a_citation_into_an_imported_aac_file_plays_on_the_hub(tmp_path):
    """PR6d review row 5: what is heard is what the Hub's evidence plays (media.TIMED)."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        imported = await audio(hub, session, adts_frame() * 200, name="talk.aac", mime="audio/aac")
        await hub.settle()
        sha = sha_of(imported)
        placed = await hub.core.db.read(lambda snap: evidence.place(snap, blob_time(sha, 0, 1000)))

    assert isinstance(placed, evidence.Playable)
    assert lectures.HEARD_AUDIO <= media.TIMED


def shorter_decodes(monkeypatch, seconds: int) -> None:
    """Each decode at most seconds long (ffmpeg_tool.LONGEST_DECODED_S, and the -fs bound from it), so a file of
    LONG_TALK is longer than one decode, as a lecture file is longer than an hour."""
    monkeypatch.setattr(ffmpeg_tool, "LONGEST_DECODED_S", seconds)
    monkeypatch.setattr(ffmpeg_tool, "DECODED_MAX_BYTES", seconds * 16_000 * 2 + 4096)


async def test_a_file_longer_than_one_decode_is_heard_in_windows_of_one_decode_each(tmp_path, monkeypatch):
    """PR6d review row 1: an imported file is decoded LONGEST_DECODED_S at a time, so the per-decode bound holds and the
    file is not refused as corrupt; the last window runs to the file's end, whatever length the extractor read, and the
    spans are of the whole file."""
    shorter_decodes(monkeypatch, 40)
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        imported = await audio(hub, session, wav(LONG_TALK))
        await hub.settle()
        [done] = await hub.jobs(TRANSCRIBE)
        [made] = await hub.artifacts(TRANSCRIPT)
        body = await hub.body(made)

    sha = sha_of(imported)
    assert done.state is JobState.SUCCEEDED
    assert hub.decoder.windows == [(0, 40_000), (40_000, 40_000), (80_000, None)]
    assert [ref for each in body["blocks"] for ref in each["refs"]] == [blob_time(sha, 0, 40_000), blob_time(sha, 40_000, 80_000), blob_time(sha, 80_000, 81_000)]


async def test_a_long_file_is_held_by_the_budget_before_any_window_is_decoded_and_resumes_at_the_window_left(tmp_path, monkeypatch):
    """The budget judges the whole file from its length before a decode; after a provider error in the second window
    (whose call counts as spent) the budget judges what is left, again before a decode, and once that is approved the
    first window is neither decoded nor sent again."""
    shorter_decodes(monkeypatch, 40)
    async with lecture_hub(tmp_path, answer=failing_once(2), monthly_usd=Decimal("0")) as hub:
        session = await hub.session()
        await audio(hub, session, wav(LONG_TALK))
        await hub.settle()
        [blocked] = await hub.jobs(TRANSCRIBE)
        decoded_while_blocked = list(hub.decoder.windows)
        await hub.core.db.write(lambda tx: approve(tx, blocked.job_key, ApprovalKind.BUDGET, Decimal(blocked.estimate["approve_usd"]), at=hub.clock()))
        await hub.core.db.write(lambda tx: jobs.retry(tx, blocked.id, now=hub.clock()))
        await hub.settle()
        [failed_once] = await hub.jobs(TRANSCRIBE)
        hub.decoder.windows.clear()
        await hub.settle(retries=1)
        [blocked_again] = await hub.jobs(TRANSCRIBE)
        decoded_while_blocked_again = list(hub.decoder.windows)
        await hub.core.db.write(lambda tx: approve(tx, blocked_again.job_key, ApprovalKind.BUDGET, Decimal(blocked_again.estimate["approve_usd"]), at=hub.clock()))
        await hub.core.db.write(lambda tx: jobs.retry(tx, blocked_again.id, now=hub.clock()))
        await hub.settle()
        [done] = await hub.jobs(TRANSCRIBE)
        sent = hub.sent(Capability.TRANSCRIBE)

    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, OutcomeCode.BUDGET_BLOCKED)
    assert decoded_while_blocked == []
    assert blocked.estimate["units"]["audio_seconds"] == 40 + 40 + 1
    assert failed_once.state is JobState.RETRY_WAIT
    assert (blocked_again.state, blocked_again.outcome_code) == (JobState.BLOCKED, OutcomeCode.BUDGET_BLOCKED)
    assert blocked_again.estimate["units"]["audio_seconds"] == 40 + 1 and decoded_while_blocked_again == []
    assert done.state is JobState.SUCCEEDED
    assert hub.decoder.windows == [(40_000, 40_000), (80_000, None)]
    assert [payload.duration_ms for payload in sent] == [40_000, 40_000, 40_000, 1_000]


async def test_a_file_longer_than_the_hub_hears_is_refused_unsafe_and_counted_unprocessed(tmp_path, monkeypatch):
    """LONGEST_HEARD_S bounds a file's length (not measured, [사내] #138): past it nothing is decoded or sent, the job
    ends unsafe_input (not corrupt: the file is whole), and the note counts it unprocessed."""
    monkeypatch.setattr(lectures, "LONGEST_HEARD_S", 60)
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        imported = await audio(hub, session, wav(LONG_TALK))
        await hub.settle()
        refused = [job for job in await hub.jobs(TRANSCRIBE) if job.subject_ref == f"blob:{sha_of(imported)}"]
        [note_job] = await hub.jobs(NOTE)
        left_out = await hub.left_out(note_job)
        sends = await hub.sends(Capability.TRANSCRIBE)

    assert [(job.state, job.outcome_code) for job in refused] == [(JobState.FAILED, OutcomeCode.UNSAFE_INPUT)]
    assert left_out == (0, 1)
    assert [f"blob:{sha_of(imported)}"] not in [send["inputs"] for send in sends]
    assert all(window is None for window in hub.decoder.windows)


STAND_IN_FFMPEG = """
import struct, sys, wave
args = sys.argv[1:]
limit = int(args[args.index('-fs') + 1])
source, out = args[args.index('-i') + 1], args[-1]
with wave.open(source, 'rb') as reader:
    rate = reader.getframerate()
    start = round(float(args[args.index('-ss') + 1]) * rate) if '-ss' in args else 0
    reader.setpos(min(start, reader.getnframes()))
    frames = reader.readframes(round(float(args[args.index('-t') + 1]) * rate) if '-t' in args else reader.getnframes())
frames = frames[:max(0, limit - 44)]
with open(out, 'wb') as f:
    f.write(b'RIFF' + struct.pack('<I', 36 + len(frames)) + b'WAVEfmt ' + struct.pack('<IHHIIHH', 16, 1, 1, rate, rate * 2, 2, 16))
    f.write(b'data' + struct.pack('<I', len(frames)) + frames)
"""
"""ffmpeg as the Hub runs it, for a 16 kHz mono WAV: -ss and -t pick the span, -fs stops writing at the byte bound."""


async def test_the_real_decode_path_hears_a_file_longer_than_one_decode(tmp_path, monkeypatch):
    """The reviewer's R4: through FFmpeg.decode (isolated, -fs bound) a file longer than LONGEST_DECODED_S failed as
    corrupt before the budget saw it; decoded in windows, it is heard."""
    tool = tmp_path / "stand_in_ffmpeg.py"
    tool.write_text(STAND_IN_FFMPEG, encoding="utf-8")
    real = FFmpeg((sys.executable, str(tool)), "stand-in")
    shorter_decodes(monkeypatch, 40)

    async def decode(self, source, out, work, window=None):
        self.windows.append(window)
        await real.decode(source, out, work, *([] if window is None else [window]))

    monkeypatch.setattr(lecture_harness.CopyDecoder, "decode", decode)
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await audio(hub, session, wav(LONG_TALK), name="full-lecture.wav")
        await hub.settle()
        [job] = await hub.jobs(TRANSCRIBE)
        sent = hub.sent(Capability.TRANSCRIBE)

    assert (job.state, job.outcome_code) == (JobState.SUCCEEDED, None)
    assert [payload.duration_ms for payload in sent] == [40_000, 40_000, 1_000]
