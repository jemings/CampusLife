"""#233 decision 16: one note of a session stands, the one planning would write now. Each state a note can be in, met by
what can happen to it: what is sent after it, counted at the fake provider, and the note that is current at the end.
Synthetic files; nothing leaves this process."""

import html
import re
from collections import Counter
from contextlib import asynccontextmanager
from datetime import timedelta

import pytest
from blob_files import lose_file
from fake_provider import FAKE
from jpeg_files import APP0, DHT, DQT, SOF0, camera_photo, jpeg
from lecture_harness import LLM, SEGMENT_1, admin_client, form_of, lecture_hub, new_id
from pdf_files import IMAGE, pdf_bytes
from test_admin import ORIGIN
from test_cut_answers import NOTE_JSON, latest, read_again
from test_pages_read_again import REFUSED, another_model, confirm_sends, patched, text_file
from test_web_snapshots import fetching

from campuslife_hub import artifacts, ingest, jobs, lectures, mutations, purge
from campuslife_hub.extract import framework
from campuslife_hub.extract.running import Answer
from campuslife_hub.ingest import INGEST
from campuslife_hub.job_runner import JobRunner
from campuslife_hub.jobs import Failed, JobState, OutcomeCode
from campuslife_hub.lectures import EXTRACTION, LECTURE_NOTE, NOTE, OCR, SEE, TRANSCRIBE
from campuslife_hub.providers import Capability, Cut, Reply
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.providers.keys import KeyStore
from campuslife_hub.web_snapshots import FETCH

DOWN, NOT_JSON = "down", "not JSON"


class Lecture:
    """A session with a scanned PDF, A, whose second page was refused, and the text files B and C. A note is known by
    what it reads: "A B", or "A2 B" once A is read a second time."""

    def __init__(self, hub, client, session):
        self.hub, self.client, self.session, self.page = hub, client, session, f"/lectures/{session}"
        self.files, self.names, self.readings, self.sent = {}, {}, Counter(), []
        self.see, self.writes, self.added = ["첫 쪽", REFUSED], NOTE_JSON, 0

    def answer(self, capability, payload):
        if capability is Capability.SEE:
            said = self.see.pop(0) if self.see else f"쪽 {len(self.hub.provider.calls)}"
            return said if isinstance(said, str) else Reply(said[0], dict(payload.units()), said[1])
        if self.writes == DOWN:
            raise RuntimeError(DOWN)
        return self.writes

    async def reads(self, artifact_ids) -> str:
        letters = {file["blob_sha256"]: letter for letter, file in self.files.items()}
        for each in await self.hub.artifacts():
            letter = letters.get(each["subject_ref"].removeprefix("blob:"))
            if each["id"] in self.names or letter is None:
                continue
            self.readings[letter, each["artifact_type"]] += 1
            which = self.readings[letter, each["artifact_type"]]
            self.names[each["id"]] = "" if (letter, each["artifact_type"]) == ("A", EXTRACTION) else letter + ("" if which == 1 else str(which))
        return " ".join(sorted(filter(None, (self.names[each] for each in artifact_ids))))

    async def notes(self):
        return [job for job in await self.hub.jobs(NOTE) if job.subject_ref == f"item:{self.session}"]

    async def standing(self):
        return [job for job in await self.notes() if job.state in jobs.UNFINISHED or jobs.awaiting_approval(job)]

    async def current(self) -> str:
        made = await self.hub.core.db.read(lambda snap: artifacts.current(snap, f"item:{self.session}", LECTURE_NOTE))
        return "" if made is None else await self.reads(next(job.params["inputs"] for job in await self.notes() if job.job_key == made["job_key"]))

    async def post(self, page, action):
        reply = await self.client.post(action, headers=ORIGIN, data=form_of(await self.client.get(page), action))
        assert reply.status_code == 303
        return reply

    async def decide(self, job, how=""):
        await self.post("/approvals", f"/approvals/{job.id}{how}")

    async def awaiting(self):
        return [job for job in await self.hub.jobs() if jobs.awaiting_approval(job)]

    async def add(self, letter):
        """Each file is imported a minute after the last, so the note reads them in the order they came."""
        self.added += 1
        capture = await self.hub.document(self.session, f"{letter}의 글".encode(), name=f"{letter}.txt", mime="text/plain",
                                          created_at=f"2026-03-02T00:{20 + self.added}:00.000Z")
        self.files[letter] = capture["attachments"][0]

    async def capture_of(self, letter) -> str:
        [(capture,)] = await self.hub.core.db.read(lambda snap: list(snap.execute("SELECT capture_id FROM attachments WHERE id = ?", (self.files[letter]["id"],))))
        return capture

    async def plan(self):
        """Run what comes before the note, and not the note."""
        while not any(job.state is JobState.PENDING for job in await self.notes()):
            assert await self.hub.runner.run_one() is not None

    async def shown(self) -> str:
        return html.unescape(re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", (await self.client.get(self.page)).text)))


@asynccontextmanager
async def lecture(tmp_path, **options):
    held = []
    async with lecture_hub(tmp_path, answer=lambda *asked: held[0].answer(*asked), **options) as hub, admin_client(hub) as client:
        lecture = Lecture(hub, client, await hub.session())
        held.append(lecture)
        generate = hub.gateway.generate

        async def watched(inputs, prompt, **options):
            calls, read = len(hub.provider.calls), await lecture.reads(each.removeprefix("artifact:") for each in inputs if each.startswith("artifact:"))
            try:
                return await generate(inputs, prompt, **options)
            finally:
                if len(hub.provider.calls) > calls:
                    how = "" if lecture.writes == NOTE_JSON else f" {lecture.writes}"
                    lecture.sent.append(read + how + ("" if options["route"].model == LLM.model else " by another model"))
        hub.gateway.generate = watched
        lecture.scan = await hub.document(lecture.session, pdf_bytes([IMAGE] * 2), name="a.pdf")
        lecture.files["A"] = lecture.scan["attachments"][0]
        yield lecture


# The states: how the note of A and B comes to stand in each.

async def planned(it, monkeypatch):
    await it.add("B")
    await it.plan()


async def awaiting(it, monkeypatch):
    await planned(it, monkeypatch)
    await confirm_sends(it.hub)
    await it.hub.settle()


async def retrying(it, monkeypatch):
    await planned(it, monkeypatch)
    it.writes = DOWN
    await it.hub.settle()


async def held_by_a_file(it, monkeypatch):
    await planned(it, monkeypatch)
    await patched(it.hub, it.files["B"]["id"], "cloud_allowed", "local_only")
    await it.hub.settle()


async def held_beside_a_note(it, monkeypatch):
    await it.hub.settle()
    await held_by_a_file(it, monkeypatch)


async def failed(it, monkeypatch):
    await planned(it, monkeypatch)
    it.writes = NOT_JSON
    await it.hub.settle()


async def failed_unsent(it, monkeypatch):
    await planned(it, monkeypatch)
    with monkeypatch.context() as patch:
        patch.setattr(lectures, "NOTE_PROMPT_CHARS", 1)
        await it.hub.settle()


async def skipped(it, monkeypatch):
    await awaiting(it, monkeypatch)
    [note] = await it.awaiting()
    await it.decide(note, "/skip")


async def took_a_place(it, monkeypatch):
    """The note of A waited for its approval as B came."""
    await confirm_sends(it.hub)
    await it.hub.settle()
    for _ in range(2):
        [reading] = [job for job in await it.awaiting() if job.job_type == OCR] or [None]
        if reading is not None:
            await it.decide(reading)
            await it.hub.settle()
    await it.add("B")
    await it.hub.settle()


async def took_a_place_and_retrying(it, monkeypatch):
    await took_a_place(it, monkeypatch)
    it.writes = DOWN
    [note] = await it.awaiting()
    await it.decide(note)
    await it.hub.settle()


async def done(it, monkeypatch):
    await planned(it, monkeypatch)
    await it.hub.settle()


# What happens.

async def file_added(it):
    await it.add("C")


async def read_again_with_text(it):
    it.see = ["둘째 쪽"]
    await read_again(it.client, await it.client.get(it.page))


async def read_again_without_text(it):
    it.see = [REFUSED]
    await read_again(it.client, await it.client.get(it.page))


async def reprocessed(it):
    assert (await it.client.post(f"/captures/{it.scan['id']}/reprocess", headers=ORIGIN)).status_code == 303


async def model_changed(it):
    await another_model(it.hub)


async def tightened(it):
    await patched(it.hub, it.files["B"]["id"], "cloud_allowed", "local_only")


async def _held(it):
    if not (await it.client.get(it.page)).text.count("/allow-cloud"):
        await tightened(it)


async def allowed(it):
    await _held(it)
    await it.post(it.page, f"{it.page}/allow-cloud")


async def allowed_with_another_model(it):
    await _held(it)
    await another_model(it.hub)
    await it.post(it.page, f"{it.page}/allow-cloud")


async def allowed_after_a_file(it):
    await _held(it)
    await it.add("C")
    await it.hub.settle()
    await it.post(it.page, f"{it.page}/allow-cloud")


async def purged(it):
    await purge.purge_blob(it.hub.core.db, it.hub.core.blobs, it.files["B"]["blob_sha256"], hooks=it.hub.core.purge_hooks)


async def approved(it):
    [note] = await it.awaiting()
    await it.decide(note)


async def refused(it):
    [note] = await it.awaiting()
    await it.decide(note, "/skip")


async def restarted(it):
    await it.hub.core.db.write(lambda tx: jobs.recover_after_restart(tx, now=it.hub.clock()))
    await it.hub.start()


async def retried(it):
    note = next(job for job in await it.notes() if job.state in (JobState.BLOCKED, JobState.FAILED))
    assert (await it.client.post(f"/jobs/{note.id}/retry", headers=ORIGIN)).status_code == 303


async def written_again(it):
    await it.post(it.page, f"{it.page}/regenerate")


ANOTHER = " by another model"
SKIPPED = "No note yet. The last note job cancelled: the user skipped this send instead of approving it 다시 만들기"
NO_ANSWER = "No note yet. The last note job failed: the model's note is not JSON 다시 만들기"
TOO_LONG = "No note yet. The last note job failed: not even the first block fits the bound of a note's prompt (1 characters), so nothing is sent 다시 만들기"
LEFT = ("No note yet. No note is planned, though nothing it waits for is left: an input left the session's note (it was purged, its policy "
        "changed, or it moved to another session) or its reading was cancelled, which plans nothing by itself. 다시 만들기")
SAID = {
    # what the page says where no note is current
    (awaiting, refused): SKIPPED, (skipped, read_again_without_text): SKIPPED,
    (failed, read_again_without_text): NO_ANSWER, (failed, model_changed): NO_ANSWER,
    (failed_unsent, restarted): TOO_LONG,
    (done, purged): LEFT,
}
CELLS = [
    # state, what happens, the notes sent after it, the note that is current then ("" for none)
    (planned, file_added, ["A B", "A B C"], "A B C"),
    (planned, read_again_without_text, ["A B"], "A B"),
    (planned, allowed_with_another_model, ["A B" + ANOTHER], "A B"),
    (planned, tightened, ["A"], "A"),
    (planned, purged, ["A"], "A"),
    (awaiting, file_added, ["A B C"], "A B C"),
    (awaiting, model_changed, ["A B"], "A B"),
    (awaiting, allowed_with_another_model, ["A B" + ANOTHER], "A B"),
    (awaiting, allowed_after_a_file, ["A B C"], "A B C"),
    (awaiting, tightened, ["A"], "A"),
    (awaiting, purged, ["A"], "A"),
    (awaiting, approved, ["A B"], "A B"),
    (awaiting, refused, [], ""),
    (awaiting, restarted, ["A B"], "A B"),
    (retrying, file_added, ["A B C"], "A B C"),
    (retrying, read_again_with_text, ["A2 B"], "A2 B"),
    (retrying, read_again_without_text, ["A B"], "A B"),
    (retrying, reprocessed, ["A2 B"], "A2 B"),
    (retrying, allowed, ["A B"], "A B"),
    (retrying, allowed_with_another_model, ["A B" + ANOTHER], "A B"),
    (retrying, allowed_after_a_file, ["A C down", "A B C"], "A B C"),
    (retrying, tightened, ["A"], "A"),
    (retrying, purged, ["A"], "A"),
    (retrying, restarted, ["A B"], "A B"),
    (held_by_a_file, file_added, ["A C"], "A C"),
    (held_by_a_file, allowed, ["A B"], "A B"),
    (held_by_a_file, allowed_with_another_model, ["A B" + ANOTHER], "A B"),
    (held_by_a_file, allowed_after_a_file, ["A C", "A B C"], "A B C"),
    (held_by_a_file, purged, [], "A"),
    (held_by_a_file, retried, [], "A"),
    (held_beside_a_note, read_again_without_text, [], "A"),
    (held_beside_a_note, allowed, ["A B"], "A B"),
    (held_beside_a_note, written_again, ["A"], "A"),
    (failed, read_again_without_text, [], ""),
    (failed, model_changed, [], ""),
    (failed, file_added, ["A B C"], "A B C"),
    (failed, retried, ["A B"], "A B"),
    (failed_unsent, read_again_without_text, ["A B"], "A B"),
    (failed_unsent, restarted, [], ""),
    (skipped, read_again_without_text, [], ""),
    (skipped, allowed_after_a_file, ["A B C"], "A B C"),
    (took_a_place, purged, ["A"], "A"),
    (took_a_place, allowed_with_another_model, ["A B" + ANOTHER], "A B"),
    (took_a_place_and_retrying, purged, ["A"], "A"),
    (took_a_place_and_retrying, allowed_with_another_model, ["A B" + ANOTHER], "A B"),
    (done, read_again_without_text, [], "A B"),
    (done, allowed_with_another_model, [], "A B"),
    (done, tightened, [], "A B"),
    (done, purged, [], ""),
    (done, written_again, ["A B"], "A B"),
]


@pytest.mark.parametrize("state, event, sent, current", CELLS, ids=[f"{state.__name__}, {event.__name__}" for state, event, *_ in CELLS])
async def test_the_note_planning_would_write_now_is_the_one_that_stands(tmp_path, monkeypatch, state, event, sent, current):
    async with lecture(tmp_path) as it:
        await state(it, monkeypatch)
        before, it.sent = it.sent, []
        await event(it)
        it.writes, most = NOTE_JSON, 0
        for _ in range(6):
            await it.hub.settle()
            waiting = await it.awaiting()
            most = max(most, len(await it.standing()))
            if waiting:
                await it.decide(waiting[0])
        await it.hub.settle(retries=3)
        now, shown = await it.current(), await it.shown()
    assert (it.sent, now) == (sent, current)
    assert most <= 1, "one note waits at most"
    written = [each for each in [*before, *it.sent] if each.replace(ANOTHER, "") == each and not each.endswith((DOWN, NOT_JSON))]
    assert len(written) == len(set(written)) or event is written_again
    assert bool(now) != ((state, event) in SAID) and SAID.get((state, event), "") in shown, "a session without a note says why"


async def test_a_note_an_earlier_one_was_sent_for_gives_way_as_soon_as_the_file_is_allowed(tmp_path, monkeypatch):
    """It ends with the press, before the runner comes to it."""
    async with lecture(tmp_path) as it:
        await planned(it, monkeypatch)
        await allowed_with_another_model(it)
        old, new = await it.notes()
    assert (old.state, old.error) == (JobState.CANCELLED, jobs.SUPERSEDED) and new.state is JobState.PENDING


async def test_a_file_read_before_in_another_session_takes_the_place_of_the_note_that_waits(tmp_path, monkeypatch):
    """Nothing of it is left to read, so its arrival plans the note itself, and no job's end does."""
    async with lecture(tmp_path) as it:
        await planned(it, monkeypatch)
        await text_file(it.hub, await it.hub.session(title="4주차", date="2026-03-09"), "C의 글", "C.txt")
        await it.hub.settle()
        await confirm_sends(it.hub)
        await written_again(it)
        await it.hub.settle()
        await it.add("C")
        await it.hub.settle()
        [waiting] = await it.standing()
        assert await it.reads(waiting.params["inputs"]) == "A B C" and jobs.awaiting_approval(waiting)


async def test_a_note_asked_for_again_waits_on_when_a_reading_brings_nothing(tmp_path, monkeypatch):
    """The note planning would write is written; the one waiting is the same note, which the user asked for."""
    async with lecture(tmp_path) as it:
        await done(it, monkeypatch)
        await confirm_sends(it.hub)
        await written_again(it)
        await it.hub.settle()
        [asked] = await it.awaiting()
        await confirm_sends(it.hub, False)
        await read_again_without_text(it)
        await it.hub.settle()
        assert [job.id for job in await it.standing()] == [asked.id]
        await it.decide(asked)
        await it.hub.settle()
        assert it.sent == ["A B", "A B"] and latest(await it.notes()).state is JobState.SUCCEEDED


async def test_a_note_waiting_without_a_file_that_is_back_ends_though_nothing_else_is_sent(tmp_path, monkeypatch):
    """The note of both files is written already; the one that waits for the user's word would put one without B over it."""
    async with lecture(tmp_path) as it:
        await done(it, monkeypatch)
        await tightened(it)
        await confirm_sends(it.hub)
        await written_again(it)
        await it.hub.settle()
        [without] = await it.awaiting()
        await patched(it.hub, it.files["B"]["id"], "local_only", "cloud_allowed")
        await confirm_sends(it.hub, False)
        await read_again_without_text(it)
        await it.hub.settle()
        assert await it.reads(without.params["inputs"]) == "A" and await it.standing() == []
        assert it.sent == ["A B"] and await it.current() == "A B" and f"{it.page}/regenerate" in (await it.client.get(it.page)).text


async def test_a_note_approved_after_a_file_was_let_go_elsewhere_ends_and_the_note_of_it_all_is_asked_for(tmp_path):
    """The Mutation that lets the file go plans nothing, so the note's own turn is what finds it is not the one."""
    async with lecture(tmp_path) as it:
        await it.add("B")
        await tightened(it)
        await confirm_sends(it.hub)
        for _ in range(3):
            await it.hub.settle()
            [asked] = await it.awaiting()
            if asked.job_type == NOTE:
                break
            await it.decide(asked)
        await patched(it.hub, it.files["B"]["id"], "local_only", "cloud_allowed")
        await it.decide(asked)
        await it.hub.settle()
        [whole] = await it.awaiting()
        assert await it.reads(asked.params["inputs"]) == "A" and await it.reads(whole.params["inputs"]) == "A B" and it.sent == []
        await it.decide(whole)
        await it.hub.settle()
        assert it.sent == ["A B"] and await it.current() == "A B"


async def test_an_older_note_run_again_is_the_one_the_page_shows_over_a_later_one_written(tmp_path, monkeypatch):
    async with lecture(tmp_path) as it:
        await held_by_a_file(it, monkeypatch)
        await confirm_sends(it.hub)
        await allowed(it)
        await it.hub.settle()
        first, later = await it.notes()
        page = await it.client.get(it.page)
    assert jobs.awaiting_approval(first) and later.state is JobState.SUCCEEDED
    assert "The note job is blocked (confirmation_required)" in page.text and f"{it.page}/regenerate" not in page.text


async def test_files_read_by_two_notes_and_by_no_one_note_are_written_together(tmp_path, monkeypatch):
    """A note was written of A and B, and one of A and C while B was held back: B let go, no note has it all."""
    async with lecture(tmp_path) as it:
        await done(it, monkeypatch)
        await tightened(it)
        await it.add("C")
        await it.hub.settle()
        await patched(it.hub, it.files["B"]["id"], "local_only", "cloud_allowed")
        await read_again_without_text(it)
        await it.hub.settle()
        assert it.sent == ["A B", "A C", "A B C"] and await it.current() == "A B C"


async def test_of_two_notes_a_file_held_one_goes_as_it_is_allowed(tmp_path, monkeypatch):
    """B's policy held the note of A and B, then the one of A, B and C."""
    async with lecture(tmp_path) as it:
        await held_by_a_file(it, monkeypatch)
        await patched(it.hub, it.files["B"]["id"], "local_only", "cloud_allowed")
        await it.add("C")
        await it.plan()
        await tightened(it)
        await it.hub.settle()
        await allowed(it)
        await it.hub.settle()
        assert it.sent.count("A B C") == 1 and "A B" not in it.sent and await it.current() == "A B C"


async def test_a_note_the_allow_list_held_ends_as_the_note_of_what_came_since_goes(tmp_path, monkeypatch):
    async with lecture(tmp_path) as it:
        await planned(it, monkeypatch)
        await it.hub.core.db.write(lambda tx: provider_settings.allow(tx, FAKE, False))
        await it.hub.settle()
        await it.hub.core.db.write(lambda tx: provider_settings.allow(tx, FAKE, True))
        await it.add("C")
        await it.hub.settle()
        held, now = await it.notes()
        assert it.sent == ["A B C"] and now.state is JobState.SUCCEEDED
    assert (held.state, held.error) == (JobState.CANCELLED, jobs.SUPERSEDED)


async def test_a_note_asked_for_again_that_the_allow_list_held_is_there_to_retry_when_a_reading_brings_nothing(tmp_path, monkeypatch):
    async with lecture(tmp_path) as it:
        await done(it, monkeypatch)
        await it.hub.core.db.write(lambda tx: provider_settings.allow(tx, FAKE, False))
        await written_again(it)
        await it.hub.settle()
        await it.hub.core.db.write(lambda tx: provider_settings.allow(tx, FAKE, True))
        await read_again_without_text(it)
        await it.hub.settle()
        _, asked = await it.notes()
        assert (asked.state, it.sent) == (JobState.BLOCKED, ["A B"])
        await retried(it)
        await it.hub.settle()
        assert it.sent == ["A B", "A B"]


@pytest.mark.parametrize("since", [file_added, written_again])
async def test_a_failed_note_retried_after_another_took_its_place_sends_nothing(tmp_path, monkeypatch, since):
    """The Jobs page runs any failed job again; what it was to write is written, or lacks a file."""
    async with lecture(tmp_path) as it:
        await failed(it, monkeypatch)
        it.writes = NOTE_JSON
        await since(it)
        await it.hub.settle()
        before, sent, made = await it.current(), list(it.sent), len(await it.hub.artifacts(LECTURE_NOTE))
        await retried(it)
        await it.hub.settle(retries=2)
        first, *_ = await it.notes()
        assert await it.current() == before and it.sent == sent and len(await it.hub.artifacts(LECTURE_NOTE)) == made
    assert (first.state, first.error) == (JobState.CANCELLED, jobs.SUPERSEDED)


async def test_a_reading_that_leaves_the_note_as_the_button_wrote_it_sends_no_other(tmp_path, monkeypatch):
    """B held back, the user had the note of A written; B's own Reprocess, read on this machine, changes nothing of it."""
    async with lecture(tmp_path) as it:
        await done(it, monkeypatch)
        await tightened(it)
        await written_again(it)
        await it.hub.settle()
        assert (await it.client.post(f"/captures/{await it.capture_of('B')}/reprocess", headers=ORIGIN)).status_code == 303
        await it.hub.settle()
        assert it.sent == ["A B", "A"] and await it.current() == "A"


async def test_the_page_and_the_button_go_by_the_note_that_stands_however_old_its_job_is(tmp_path, monkeypatch):
    """The first note, approved and then held by a file's policy, goes once the file is allowed and waits to be tried
    again; the narrower one that came after it gave way."""
    async with lecture(tmp_path) as it:
        await awaiting(it, monkeypatch)
        await tightened(it)
        [note] = await it.awaiting()
        await it.decide(note)
        await it.hub.settle()
        it.writes = DOWN
        await allowed(it)
        await it.hub.settle()
        first, narrower = await it.notes()
        page = await it.client.get(it.page)
        pressed = await it.hub.core.db.write(lambda tx: lectures.regenerate(
            tx, it.hub.registry, it.session, "nonce", takes=it.hub.gateway.takes_in(tx, Capability.GENERATE), blobs=it.hub.core.blobs))
    assert first.state is JobState.RETRY_WAIT and (narrower.state, narrower.error) == (JobState.CANCELLED, jobs.SUPERSEDED)
    assert "A note is being written: its job is retry_wait" in page.text and f"{it.page}/regenerate" not in page.text
    assert pressed == lectures.NotRegenerated("its note job is retry_wait")


async def test_a_note_held_by_a_file_does_not_hide_the_one_written_without_it(tmp_path, monkeypatch):
    """What planning would write now is written: the button writes it again, and Held back names the file."""
    async with lecture(tmp_path) as it:
        await held_beside_a_note(it, monkeypatch)
        page = await it.client.get(it.page)
        assert latest(await it.notes()).state is JobState.BLOCKED and await it.current() == "A"
    assert "The note job is blocked" not in page.text
    assert f"{it.page}/regenerate" in page.text and f"{it.page}/allow-cloud" in page.text


async def test_a_note_of_a_file_that_left_the_session_does_not_hide_the_one_written_without_it(tmp_path, monkeypatch):
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        await planned(it, monkeypatch)
        [done] = await mutations.apply(it.hub.core.db, [
            {"mutation_id": new_id(), "op": "delete", "entity": "relation", "id": f"attachment:{it.files['B']['id']}|about|item:{it.session}"}], it.hub.core.hub_device)
        await it.hub.settle()
        shown, page = await it.shown(), await it.client.get(it.page)
        assert done["result"] == "applied" and it.sent == ["A"] and await it.current() == "A"
        assert latest(await it.notes()).state is JobState.FAILED
    assert "The last note job failed" not in shown and f"{it.page}/regenerate" in page.text


async def test_a_note_held_by_the_allow_list_is_said_to_be_blocked(tmp_path, monkeypatch):
    """Nothing it reads is left out of the note, so it is the note, and the page says what it waits for."""
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        await planned(it, monkeypatch)
        await it.hub.core.db.write(lambda tx: provider_settings.allow(tx, FAKE, False))
        await it.hub.settle()
        shown = await it.shown()
        assert await it.current() == "A"
    assert "The note job is blocked (policy_blocked)" in shown and "is not on the provider allow-list" in shown


async def test_a_note_whose_file_is_purged_as_it_is_written_gives_way_to_the_note_of_the_rest(tmp_path, monkeypatch):
    """Its answer comes for a job the purge ended, so nothing of the purged file is kept."""
    async with lecture(tmp_path) as it:
        await planned(it, monkeypatch)
        call = it.hub.provider.call

        async def as_it_goes(capability, *sent):
            it.hub.provider.call = call
            reply = await call(capability, *sent)
            await purged(it)
            return reply
        it.hub.provider.call = as_it_goes
        await it.hub.settle()
        await it.hub.settle()
        assert it.sent == ["A B", "A"] and await it.current() == "A" and len(await it.hub.artifacts(LECTURE_NOTE)) == 1


async def test_a_file_let_go_as_the_note_of_it_is_written_sends_no_second_one(tmp_path, monkeypatch):
    """The button is pressed, another model set, while the provider writes: that note reads all there is."""
    async with lecture(tmp_path) as it:
        await planned(it, monkeypatch)
        call = it.hub.provider.call

        async def as_it_goes(capability, *sent):
            it.hub.provider.call = call
            reply = await call(capability, *sent)
            await allowed_with_another_model(it)
            return reply
        it.hub.provider.call = as_it_goes
        await it.hub.settle(retries=1)
        assert it.sent == ["A B"] and await it.current() == "A B"


async def test_purging_a_file_yet_to_be_read_writes_no_second_note_by_the_model_set_since(tmp_path):
    """Its reading awaited the user's approval as the purge took it, which ends the wait and brings nothing."""
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        await confirm_sends(it.hub)
        other = await it.hub.document(it.session, pdf_bytes([IMAGE]), name="b.pdf")
        it.files["B"] = other["attachments"][0]
        await it.hub.settle()
        [reading] = await it.awaiting()
        await another_model(it.hub)
        await confirm_sends(it.hub, False)
        await purged(it)
        await it.hub.settle(retries=1)
        assert reading.job_type == OCR and it.sent == ["A"] and await it.current() == "A"


async def test_a_note_a_purge_let_go_of_plans_nothing_at_the_next_purge(tmp_path, monkeypatch):
    """B's policy held the note of A, B and C as B was purged. The user then turned down the note of A and C: purging C is
    no reason to write one of A."""
    async with lecture(tmp_path) as it:
        await it.add("C")
        await planned(it, monkeypatch)
        await tightened(it)
        await confirm_sends(it.hub)
        await it.hub.settle()
        await purged(it)
        await it.hub.settle()
        await refused(it)
        await purge.purge_blob(it.hub.core.db, it.hub.core.blobs, it.files["C"]["blob_sha256"], hooks=it.hub.core.purge_hooks)
        await it.hub.settle()
        first, *rest = await it.notes()
        assert jobs.is_released(first) and len(rest) == 1 and await it.standing() == [] and it.sent == []


# The five orders of #245.

def said(shown):
    """What the page says of the note and its job; a comma or a full stop after a link stands apart in shown."""
    return shown.partition("AI note")[2].partition("Held back")[0].replace(" ,", ",").replace(" .", ".")


async def turned_away(it, how):
    """The note of A was sent and failed; B came, and the note of A and B is over: the user turned it away, or it was
    sent and failed too."""
    it.writes = NOT_JSON
    await it.hub.settle()
    if how == "failed":
        await it.add("B")
        await it.hub.settle()
    elif how == "skipped":
        await confirm_sends(it.hub)
        await it.add("B")
        await it.hub.settle()
        await refused(it)
        await confirm_sends(it.hub, False)
    else:
        it.writes = DOWN
        await it.add("B")
        await it.hub.settle()
        [note] = await it.standing()
        assert note.state is JobState.RETRY_WAIT
        assert (await it.client.post(f"/jobs/{note.id}/cancel", headers=ORIGIN)).status_code == 303
    it.writes, it.sent = NOTE_JSON, []


@pytest.mark.parametrize("how", ["skipped", "cancelled", "failed"])
async def test_a_note_run_again_gives_its_place_to_none_that_is_over(tmp_path, how):
    async with lecture(tmp_path) as it:
        await turned_away(it, how)
        await retried(it)
        await it.hub.settle(retries=2)
        first, away = await it.notes()
        shown = said(await it.shown())
        assert it.sent == ["A"] and await it.current() == "A"
        assert (first.state, away.state) == (JobState.SUCCEEDED, JobState.FAILED if how == "failed" else JobState.CANCELLED) and not jobs.is_superseded(away)
    assert "The note was written without B.txt, which the session has now. 다시 만들기" in shown


async def test_two_notes_run_again_leave_the_one_planning_would_write(tmp_path):
    """The user runs the failed note of A again, and while it waits for his approval that of A and B too."""
    async with lecture(tmp_path) as it:
        await turned_away(it, "failed")
        await confirm_sends(it.hub)
        for note in await it.notes():
            assert (await it.client.post(f"/jobs/{note.id}/retry", headers=ORIGIN)).status_code == 303
            await it.hub.settle()
            [asked] = await it.awaiting()
            assert asked.id == note.id
        await it.decide(asked)
        await it.hub.settle()
        assert it.sent == ["A B"] and await it.current() == "A B"


async def test_a_note_run_again_gives_its_place_to_the_one_a_purge_left_to_write(tmp_path):
    """The note of A failed, that of A, B and C was written, and B was purged: that of A and C comes with the Retry."""
    async with lecture(tmp_path) as it:
        it.writes = NOT_JSON
        await it.hub.settle()
        it.writes = NOTE_JSON
        for letter in "BC":
            await it.add(letter)
        await it.hub.settle()
        await purged(it)
        await it.hub.settle()
        assert it.sent == ["A not JSON", "A B C"] and await it.current() == ""
        await retried(it)
        await it.hub.settle(retries=2)
        assert it.sent == ["A not JSON", "A B C", "A C"] and await it.current() == "A C"


async def test_a_note_run_again_gives_no_place_to_a_written_one_a_purge_took(tmp_path):
    """The note of A, B and C read all there is to read, but it went with B, and the user turned that of A and C away."""
    async with lecture(tmp_path) as it:
        it.writes = NOT_JSON
        await it.hub.settle()
        it.writes = NOTE_JSON
        for letter in "BC":
            await it.add(letter)
        await it.hub.settle()
        await purged(it)
        await confirm_sends(it.hub)
        await written_again(it)
        await it.hub.settle()
        await refused(it)
        await confirm_sends(it.hub, False)
        await retried(it)
        await it.hub.settle(retries=2)
        assert it.sent == ["A not JSON", "A B C", "A"] and await it.current() == "A"


async def test_a_note_that_waits_gives_no_place_to_the_one_the_user_turned_away_when_a_reading_ends(tmp_path):
    async with lecture(tmp_path) as it:
        await turned_away(it, "skipped")
        it.writes = DOWN
        await retried(it)
        await it.hub.settle()
        await read_again_without_text(it)
        await it.hub.settle()
        [waiting] = await it.standing()
        assert await it.reads(waiting.params["inputs"]) == "A" and waiting.state is JobState.RETRY_WAIT
        it.writes = NOTE_JSON
        await it.hub.settle(retries=2)
        assert it.sent == ["A down", "A"] and await it.current() == "A"


async def test_a_note_a_policy_holds_ends_once_what_it_read_was_read_again(tmp_path, monkeypatch):
    """B's policy held the note of A and B; A was read again with new text, and B let go."""
    async with lecture(tmp_path) as it:
        await held_by_a_file(it, monkeypatch)
        it.sent = []
        await read_again_with_text(it)
        await it.hub.settle()
        await it.post(it.page, f"{it.page}/allow-cloud")
        it.writes = NOT_JSON
        await it.hub.settle(retries=2)
        held, *_ = await it.notes()
        summary = await it.hub.core.db.read(lambda snap: jobs.summary(snap, [f"item:{it.session}"]))
        assert it.sent == ["A2", "A2 B not JSON"] and await it.reads(held.params["inputs"]) == "A B"
        assert (held.state, held.error) == (JobState.CANCELLED, jobs.OUTDATED)
    assert "blocked" not in summary and "blocked_reasons" not in summary and summary["failed"] == 1


async def unlinked(it, letter):
    [done] = await mutations.apply(it.hub.core.db, [
        {"mutation_id": new_id(), "op": "delete", "entity": "relation", "id": f"attachment:{it.files[letter]['id']}|about|item:{it.session}"}], it.hub.core.hub_device)
    assert done["result"] == "applied"


@pytest.mark.parametrize("was", ["failed unsent", "held by its policy"])
async def test_a_file_that_comes_back_by_another_capture_has_the_note_of_it_run_again(tmp_path, monkeypatch, was):
    """Nothing of it is left to read, so it is the arrival itself that plans the note."""
    async with lecture(tmp_path) as it:
        await planned(it, monkeypatch)
        if was == "failed unsent":
            await unlinked(it, "B")
            await it.hub.settle()
        else:
            await tightened(it)
            await it.hub.settle()
            await patched(it.hub, it.files["B"]["id"], "local_only", "cloud_allowed")
        first, _ = await it.notes()
        assert it.sent == ["A"] and first.state is (JobState.FAILED if was == "failed unsent" else JobState.BLOCKED)
        await it.add("B")
        await it.hub.settle()
        again, _ = await it.notes()
        assert it.sent == ["A", "A B"] and await it.current() == "A B" and (again.id, again.state) == (first.id, JobState.SUCCEEDED)


async def test_a_file_that_comes_as_a_note_waits_plans_it_and_ends_the_other_at_once(tmp_path, monkeypatch):
    """The ingest settles which note stands as every other planner does."""
    async with lecture(tmp_path) as it:
        await planned(it, monkeypatch)
        await text_file(it.hub, await it.hub.session(title="4주차", date="2026-03-09"), "C의 글", "C.txt")
        await it.hub.settle()
        await confirm_sends(it.hub)
        await written_again(it)
        await it.hub.settle()
        [waiting] = await it.awaiting()
        await it.add("C")
        while (await it.hub.core.db.read(lambda snap: jobs.get(snap, waiting.id))).state is JobState.BLOCKED:
            assert not [job for job in await it.notes() if job.state is JobState.RUNNING] and await it.hub.runner.run_one() is not None
        [whole] = await it.standing()
        assert whole.state is JobState.PENDING and await it.reads(whole.params["inputs"]) == "A B C"


@pytest.mark.parametrize("older", [True, False], ids=["an older note", "no older note"])
async def test_a_note_narrower_than_the_session_since_a_purge_is_said_and_written_whole_when_asked(tmp_path, older):
    async with lecture(tmp_path) as it:
        if older:
            await it.hub.settle()
        for letter in "BC":
            await it.add(letter)
        await it.hub.settle()
        await purged(it)
        await it.hub.settle(retries=2)
        sent, current, shown = list(it.sent), await it.current(), said(await it.shown())
        await written_again(it)
        await it.hub.settle()
        assert await it.current() == "A C" and it.sent == [*sent, "A C"]
        after = said(await it.shown())
    assert (sent, current) == ((["A", "A B C"], "A") if older else (["A B C"], ""))
    assert ("The note was written without C.txt, which the session has now. 다시 만들기" if older else LEFT.removeprefix("No note yet. ")) in shown
    assert "The note was written" not in after and "nothing it waits for is left" not in after


async def test_the_page_says_a_file_was_read_again_since_the_note(tmp_path):
    """The user turned the note of the new text away."""
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        await confirm_sends(it.hub)
        await read_again_with_text(it)
        await it.hub.settle()
        [reading] = await it.awaiting()
        await it.decide(reading)
        await it.hub.settle()
        waiting = said(await it.shown())
        await refused(it)
        shown = said(await it.shown())
        assert it.sent == ["A"] and await it.current() == "A"
    assert "written without" not in waiting, "the note of it waits, and the page says so"
    assert "The note was written without what was read of a.pdf since. 다시 만들기" in shown


async def test_the_page_says_what_a_file_the_phone_let_go_adds_and_writes_it_once_asked(tmp_path, monkeypatch):
    """The note of A and B rests on the policy B had."""
    async with lecture(tmp_path) as it:
        await held_beside_a_note(it, monkeypatch)
        held = said(await it.shown())
        await patched(it.hub, it.files["B"]["id"], "local_only", "cloud_allowed")
        await it.hub.settle(retries=2)
        shown = said(await it.shown())
        assert it.sent == ["A"]
        await written_again(it)
        await it.hub.settle(retries=2)
        assert it.sent == ["A", "A B"] and await it.current() == "A B"
        assert [job.state for job in await it.notes()] == [JobState.SUCCEEDED, JobState.CANCELLED, JobState.SUCCEEDED]
    assert "written without" not in held, "B may not go"
    assert "The note was written without B.txt, which the session has now. 다시 만들기" in shown


@pytest.mark.parametrize("before", [planned, failed_unsent], ids=["", "it failed before it sent anything"])
async def test_a_note_let_go_takes_the_place_of_a_wider_one_that_may_not_go(tmp_path, monkeypatch, before):
    """That of A, B and C waited for its approval as B was held back and C left the session, held back too or unlinked; B
    is let go. A note of A and B that failed runs again, though its job is older than the wider one's."""
    async with lecture(tmp_path) as it:
        await before(it, monkeypatch)
        await confirm_sends(it.hub)
        await it.add("C")
        await it.hub.settle()
        [wider] = await it.awaiting()
        assert await it.reads(wider.params["inputs"]) == "A B C"
        await tightened(it)
        await (unlinked(it, "C") if before is failed_unsent else patched(it.hub, it.files["C"]["id"], "cloud_allowed", "local_only"))
        await it.post(it.page, f"{it.page}/allow-cloud")
        await it.hub.settle()
        [waiting] = await it.awaiting()
        assert await it.reads(waiting.params["inputs"]) == "A B"
        await it.decide(waiting)
        await it.hub.settle()
        assert it.sent == ["A B"] and await it.current() == "A B"


@pytest.mark.parametrize("confirms", [False, True], ids=["", "each send confirmed"])
async def test_allowing_a_file_plans_the_note_of_every_session_that_has_its_bytes(tmp_path, monkeypatch, confirms):
    """B is in two sessions by two Captures, and the value of one of them holds it back from both."""
    async with lecture(tmp_path) as it:
        other = await it.hub.session(title="4주차", date="2026-03-09")
        shared = await text_file(it.hub, other, "B의 글", "B.txt")
        it.files["C"] = await text_file(it.hub, other, "C의 글", "C.txt")
        await it.add("B")
        assert shared["blob_sha256"] == it.files["B"]["blob_sha256"] and shared["id"] != it.files["B"]["id"]
        await tightened(it)
        await it.hub.settle()
        assert sorted(it.sent) == ["A", "C"]
        it.sent = []
        await confirm_sends(it.hub, confirms)
        await it.post(it.page, f"{it.page}/allow-cloud")
        await it.hub.settle(retries=2)
        asked = await it.awaiting()
        assert (sorted(it.sent), len(asked)) == (([], 2) if confirms else (["A B", "B C"], 0))
        for note in asked:
            await it.decide(note)
        await it.hub.settle(retries=2)
        assert sorted(it.sent) == ["A B", "B C"]


async def test_allowing_a_file_another_session_holds_back_sends_neither_its_note(tmp_path, monkeypatch):
    async with lecture(tmp_path) as it:
        other = await it.hub.session(title="4주차", date="2026-03-09")
        it.files["C"] = await text_file(it.hub, other, "C의 글", "C.txt")
        shared = await text_file(it.hub, other, "B의 글", "B.txt")
        await it.add("B")
        await tightened(it)
        await patched(it.hub, shared["id"], "cloud_allowed", "local_only")
        await it.hub.settle()
        await it.post(it.page, f"{it.page}/allow-cloud")
        await it.hub.settle(retries=2)
        assert sorted(it.sent) == ["A", "C"]


@pytest.mark.parametrize("was", ["written", "failed", "skipped"])
async def test_allowing_a_file_sends_nothing_again_in_a_session_the_user_did_not_press_it_in(tmp_path, monkeypatch, was):
    """The note of B and C was sent, or turned away, in the other session before B was held back."""
    async with lecture(tmp_path) as it:
        other = await it.hub.session(title="4주차", date="2026-03-09")
        it.files["C"] = await text_file(it.hub, other, "C의 글", "C.txt")
        await text_file(it.hub, other, "B의 글", "B.txt")
        it.files["B"] = {"blob_sha256": (await it.hub.jobs())[-1].subject_ref}
        await it.add("B")
        it.see = ["첫 쪽", "둘째 쪽"]
        if was == "skipped":
            await confirm_sends(it.hub)
            await it.hub.settle()
            for _ in range(3):
                for job in await it.awaiting():
                    await it.decide(job, "/skip" if job.subject_ref == f"item:{other}" else "")
                await it.hub.settle()
            await confirm_sends(it.hub, False)
        else:
            it.writes = NOTE_JSON if was == "written" else NOT_JSON
            await it.hub.settle()
        await tightened(it)
        await it.post(f"/lectures/{other}", f"/lectures/{other}/regenerate")
        it.writes = NOTE_JSON
        await it.hub.settle(retries=2)
        it.sent = []
        await it.post(it.page, f"{it.page}/allow-cloud")
        await it.hub.settle(retries=2)
        assert not [each for each in it.sent if "C" in each]
        it.page = f"/lectures/{other}"
        shown = said(await it.shown())
    assert "The note was written without B.txt, which the session has now. 다시 만들기" in shown


# One Reprocess, one note.

async def never_planned(it, monkeypatch):
    """The note of A and C is written, B having been held back; the phone let B go, which plans nothing."""
    await it.add("B")
    await tightened(it)
    await it.add("C")
    await it.hub.settle()
    await patched(it.hub, it.files["B"]["id"], "local_only", "cloud_allowed")


async def held_and_let_go(it, monkeypatch):
    await it.add("C")
    await held_by_a_file(it, monkeypatch)
    await patched(it.hub, it.files["B"]["id"], "local_only", "cloud_allowed")


async def linked_again(it, letter):
    from_ = f"attachment:{it.files[letter]['id']}"
    [done] = await mutations.apply(it.hub.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "relation", "id": f"{from_}|about|item:{it.session}",
                                                     "data": {"from": from_, "type": "about", "to": f"item:{it.session}"}}], it.hub.core.hub_device)
    assert done["result"] == "applied"


async def failed_unsent_beside_a_note(it, monkeypatch):
    """B left the session as the note of it was to go, and is back."""
    await it.add("C")
    await planned(it, monkeypatch)
    await unlinked(it, "B")
    await it.hub.settle()
    await linked_again(it, "B")


async def read_once_more(it, letter):
    """A Reprocess of the letter's Capture, up to what its ingest queues: the jobs that read the file again."""
    assert (await it.client.post(f"/captures/{await it.capture_of(letter)}/reprocess", headers=ORIGIN)).status_code == 303
    while [job for job in await it.hub.jobs(INGEST) if job.state is JobState.PENDING]:
        assert await it.hub.runner.run_one() is not None


async def reading_again(it):
    return [job for job in await it.hub.jobs() if lectures.REPROCESS in job.params and job.job_type not in (INGEST, NOTE) and job.state is JobState.PENDING]


@pytest.mark.parametrize("letter", "BC")
@pytest.mark.parametrize("before", [never_planned, held_and_let_go, failed_unsent_beside_a_note])
async def test_a_reprocess_sends_the_note_once_of_what_was_read_again(tmp_path, monkeypatch, before, letter):
    """Not one of the text as it was first: what is read again plans the note as it ends."""
    async with lecture(tmp_path) as it:
        await before(it, monkeypatch)
        assert it.sent == ["A C"]
        await read_once_more(it, letter)
        await it.hub.settle(retries=2)
        whole = "A B2 C" if letter == "B" else "A B C2"
        assert it.sent == ["A C", whole] and await it.current() == whole


async def fails(it):
    lose_file(it.hub.core.blobs, it.files["B"]["blob_sha256"])


async def the_hub_dies_at_its_last_try(it):
    [identify] = await reading_again(it)
    await it.hub.core.db.write(lambda tx: tx.execute(
        "UPDATE processing_jobs SET state = 'running', next_attempt_at = NULL, attempts = ? WHERE id = ?", (jobs.MAX_ATTEMPTS, identify.id)))
    await restarted(it)


@pytest.mark.parametrize("end", [fails, the_hub_dies_at_its_last_try])
async def test_a_reprocess_that_reads_nothing_new_sends_the_note_of_what_there_is(tmp_path, monkeypatch, end):
    async with lecture(tmp_path) as it:
        await never_planned(it, monkeypatch)
        await read_once_more(it, "B")
        assert it.sent == ["A C"] and await it.standing() == []
        await end(it)
        await it.hub.settle(retries=6)
        assert it.sent == ["A C", "A B C"] and await it.current() == "A B C"


async def test_a_reprocess_that_reads_nothing_of_the_session_again_sends_the_note_itself(tmp_path, monkeypatch):
    """Its photo is in an earlier Capture too, whose job stands, and its file is about another session: no reading's end
    comes to this one."""
    async with lecture(tmp_path) as it:
        await it.hub.photos(it.session, camera_photo())
        photo = await it.hub._photo(camera_photo(), None, "cloud_allowed")
        file = {"id": new_id(), "blob_sha256": await it.hub._put("D의 글".encode()), "role": "file", "declared_mime": "text/plain", "cloud_policy": "cloud_allowed"}
        later = await it.hub._committed({"id": new_id(), "created_at": "2026-03-02T00:50:00.000Z", "origin": {"type": "import"},
                                         "links": [{"type": "about", "to": f"item:{it.session}"}], "attachments": [photo, file]})
        it.files |= {"P": photo, "D": file}
        await unlinked(it, "D")
        await never_planned(it, monkeypatch)
        assert it.sent == ["A C P"]
        assert (await it.client.post(f"/captures/{later['id']}/reprocess", headers=ORIGIN)).status_code == 303
        await it.hub.settle(retries=2)
        assert it.sent == ["A C P", "A B C P"] and await it.current() == "A B C P"


async def test_a_reprocess_of_a_file_it_has_read_again_already_sends_the_note_itself(tmp_path, monkeypatch):
    """Two Captures hold C, and one Reprocess reads both again: B is let go between the end of the first one's reading, which is
    the other's too, and the other's ingest."""
    async with lecture(tmp_path) as it:
        await never_planned(it, monkeypatch)
        await tightened(it)
        first = await it.capture_of("C")
        await it.add("C")
        other = await it.capture_of("C")
        await it.hub.settle()
        await it.hub.core.db.write(lambda tx: ingest.reprocess(tx, [first]))
        nonce = next(job.params[lectures.REPROCESS] for job in await it.hub.jobs(INGEST) if lectures.REPROCESS in job.params)
        await it.hub.settle()
        await patched(it.hub, it.files["B"]["id"], "local_only", "cloud_allowed")
        view = await it.hub.core.db.read(lambda snap: ingest._view(snap, other, nonce))
        await it.hub.core.db.write(lambda tx: it.hub.registry.enqueue(tx, ingest.ingest_spec({"id": other, "attachments": view.attachments}, reprocess=nonce)))
        assert it.sent == ["A C", "A C2"]
        await it.hub.settle(retries=2)
        assert it.sent == ["A C", "A C2", "A B C2"] and await it.current() == "A B C2"


# A Cancel sends nothing: the page says what the session is without, and 다시 만들기 sends it, once.

async def let_go(it):
    await patched(it.hub, it.files["B"]["id"], "local_only", "cloud_allowed")


async def never_planned_of_b(it, beside):
    await it.add("B")
    await tightened(it)
    if beside:
        await it.add("C")
    await it.hub.settle()
    await let_go(it)


async def held_by_its_policy(it, beside):
    if beside:
        await it.add("C")
    await it.add("B")
    await it.plan()
    await tightened(it)
    await it.hub.settle()
    await let_go(it)


async def failed_before_it_went(it, beside):
    if beside:
        await it.add("C")
    await it.add("B")
    await it.plan()
    await unlinked(it, "B")
    await it.hub.settle()
    await linked_again(it, "B")


async def written(it, beside):
    for letter in "BC" if beside else "B":
        await it.add(letter)
    await it.hub.settle()


async def _beside_c(it, beside):
    if beside:
        await it.add("C")
        await it.hub.settle()


async def sent_and_failed(it, beside):
    await _beside_c(it, beside)
    it.writes = NOT_JSON
    await it.add("B")
    await it.hub.settle()
    it.writes = NOTE_JSON


async def turned_away_by_the_user(it, beside):
    await _beside_c(it, beside)
    await confirm_sends(it.hub)
    await it.add("B")
    await it.hub.settle()
    await refused(it)
    await confirm_sends(it.hub, False)


async def cancelled(it):
    """Cancel of every job that reads something again; their types."""
    reading = await reading_again(it)
    for job in reading:
        assert (await it.client.post(f"/jobs/{job.id}/cancel", headers=ORIGIN)).status_code == 303
    return sorted(job.job_type for job in reading)


async def its_identify(it):
    await read_once_more(it, "B")
    assert await cancelled(it) == ["identify"]


async def its_reading(it):
    await read_once_more(it, "B")
    await it.hub.runner.run_one()
    assert await cancelled(it) == ["extract.text"]


async def the_reading_of_one_and_the_identify_of_another(it):
    for letter in "BC":
        await read_once_more(it, letter)
    assert await cancelled(it) == ["extract.text", "identify"]


WITHOUT_B = "The note was written without B.txt, which the session has now. 다시 만들기"
NO_NOTE = {
    # what the page says where the session has no other note
    never_planned_of_b: LEFT,
    held_by_its_policy: "No note yet. The note job is blocked (policy_blocked): an input's cloud_policy is local_only; fake needs cloud_allowed. "
                        "Retry it on the Jobs page once that is dealt with. 다시 만들기",
    failed_before_it_went: "No note yet. The last note job failed: ",
    sent_and_failed: "No note yet. The last note job failed: ",
    turned_away_by_the_user: SKIPPED,
}
STOPPED = [*((state, True, stopped) for state in (never_planned_of_b, held_by_its_policy, failed_before_it_went, written, sent_and_failed, turned_away_by_the_user)
             for stopped in (its_identify, its_reading, the_reading_of_one_and_the_identify_of_another)),
           *((state, False, stopped) for state in (*NO_NOTE, written) for stopped in (its_identify, its_reading))]


async def pressed_twice(it):
    """다시 만들기, its form sent twice as by a double click."""
    form = form_of(await it.client.get(it.page), f"{it.page}/regenerate")
    for _ in range(2):
        await it.client.post(f"{it.page}/regenerate", headers=ORIGIN, data=form)
    await it.hub.settle(retries=2)


@pytest.mark.parametrize("state, beside, stopped", STOPPED)
async def test_cancelling_what_is_read_again_sends_nothing_and_the_page_says_what_there_is(tmp_path, state, beside, stopped):
    """Whatever became of the note before, with one of A and C there (beside) or none. One press writes the note, once."""
    async with lecture(tmp_path) as it:
        if not beside:
            await unlinked(it, "A")
        await state(it, beside)
        sent, calls = list(it.sent), len(it.hub.provider.calls)
        await stopped(it)
        await it.hub.settle(retries=2)
        shown = said(await it.shown())
        assert it.sent == sent and len(it.hub.provider.calls) == calls
        if state is written:
            assert "without" not in shown and "다시 만들기" in shown
        else:
            assert (WITHOUT_B if beside else NO_NOTE[state]) in shown and "다시 만들기" in shown
        await pressed_twice(it)
        whole = "A B C" if beside else "B"
        assert it.sent == [*sent, whole] and await it.current() == whole


async def policy_of(it, letters, to):
    for letter in letters:
        await patched(it.hub, it.files[letter]["id"], *(("cloud_allowed", "local_only") if to == "local_only" else ("local_only", "cloud_allowed")))


async def test_a_note_held_back_whose_file_was_read_again_since_is_written_when_asked(tmp_path):
    """The note of B and C, which rests, ends as B is read again (#263), and the Cancel of C's reading plans no other: the
    page says so. There is no button while the policy holds both, nor while they are being read, when a press would be
    refused."""
    async with lecture(tmp_path) as it:
        await unlinked(it, "A")
        for letter in "BC":
            await it.add(letter)
        await it.plan()
        await policy_of(it, "BC", "local_only")
        await it.hub.settle()
        assert "다시 만들기" not in said(await it.shown())
        await policy_of(it, "BC", "cloud_allowed")
        for letter in "BC":
            await read_once_more(it, letter)
        assert "다시 만들기" not in said(await it.shown())
        while len(await reading_again(it)) > 1:
            assert await it.hub.runner.run_one() is not None
        await cancelled(it)
        await it.hub.settle(retries=2)
        assert it.sent == [] and LEFT in said(await it.shown())
        await pressed_twice(it)
        assert it.sent == ["B2 C"] and await it.current() == "B2 C"


async def test_a_rewrite_held_back_beside_a_note_of_all_there_is_has_no_button(tmp_path):
    """The note there lacks nothing: the Retry on the Jobs page writes it again, as the page says."""
    async with lecture(tmp_path) as it:
        await unlinked(it, "A")
        await it.add("B")
        await it.hub.settle()
        await it.post(it.page, f"{it.page}/regenerate")
        await policy_of(it, "B", "local_only")
        await it.hub.settle()
        await policy_of(it, "B", "cloud_allowed")
        shown = said(await it.shown())
        assert it.sent == ["B"] and "The note job is blocked (policy_blocked)" in shown and "다시 만들기" not in shown


async def a_file_comes(it):
    await it.add("D")


async def it_is_read_again(it):
    await read_once_more(it, "B")


async def it_is_let_go(it):
    await tightened(it)
    await it.post(it.page, f"{it.page}/allow-cloud")


@pytest.mark.parametrize("then, sends", [(a_file_comes, "A B C D"), (it_is_read_again, "A B2 C"), (it_is_let_go, "A B C"), (restarted, None)])
@pytest.mark.parametrize("state", [never_planned_of_b, held_by_its_policy, failed_before_it_went, written, sent_and_failed, turned_away_by_the_user])
async def test_what_comes_after_a_cancel_sends_the_note_once(tmp_path, state, then, sends):
    """A start of the Hub sends nothing by itself, nor does a file let go that the note there has read."""
    async with lecture(tmp_path) as it:
        await state(it, True)
        sent = list(it.sent)
        await its_identify(it)
        await then(it)
        await it.hub.settle(retries=2)
        comes = [] if sends is None or (state, then) == (written, it_is_let_go) else [sends]
        assert it.sent == [*sent, *comes] and await it.standing() == []
        if comes:
            assert await it.current() == sends and "without" not in said(await it.shown())


async def test_cancelling_all_that_reads_a_scan_again_sends_nothing(tmp_path):
    """Neither its pages, whose job the user said no to as well, nor the note, which is written of what there is."""
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        calls = len(it.hub.provider.calls)
        await read_once_more(it, "A")
        await it.hub.runner.run_one()
        assert await cancelled(it) == ["extract.pdf", "ocr.pdf"]
        await it.hub.settle(retries=2)
        assert len(it.hub.provider.calls) == calls and it.sent == ["A"] and await reading_again(it) == []


async def test_cancelling_the_last_of_what_is_read_again_leaves_what_was_read_to_the_page(tmp_path):
    """B was read again before it."""
    async with lecture(tmp_path) as it:
        await written(it, True)
        for letter in "BC":
            await read_once_more(it, letter)
        while len(await reading_again(it)) > 1:
            assert await it.hub.runner.run_one() is not None
        await cancelled(it)
        await it.hub.settle(retries=2)
        assert it.sent == ["A B C"] and await it.current() == "A B C"
        assert "The note was written without what was read of B.txt since. 다시 만들기" in said(await it.shown())
        await pressed_twice(it)
        assert it.sent == ["A B C", "A B2 C"]


async def added_and_cancelled(it, letter):
    """Its first identify."""
    await it.add(letter)
    blob = f"blob:{it.files[letter]['blob_sha256']}"
    while not (reading := [job for job in await it.hub.jobs() if job.job_type == "identify" and job.subject_ref == blob and job.state is JobState.PENDING]):
        assert await it.hub.runner.run_one() is not None
    assert (await it.client.post(f"/jobs/{reading[0].id}/cancel", headers=ORIGIN)).status_code == 303


async def test_cancelling_the_first_reading_of_a_file_sends_nothing(tmp_path, monkeypatch):
    async with lecture(tmp_path) as it:
        await never_planned(it, monkeypatch)
        await added_and_cancelled(it, "D")
        await it.hub.settle(retries=2)
        assert it.sent == ["A C"] and await it.standing() == [] and WITHOUT_B in said(await it.shown())


# What the Hub read nothing of: the page names it, why, and that a Reprocess reads it, beside a note and with none.

async def file_b(it, data, name, mime):
    capture = await it.hub.document(it.session, data, name=name, mime=mime, created_at="2026-03-02T00:50:00.000Z")
    it.files["B"] = capture["attachments"][0]


async def a_text(it):
    await it.add("B")


async def a_pdf(it):
    await file_b(it, pdf_bytes(["B is written here"]), "B.pdf", "application/pdf")


async def a_scan(it):
    await file_b(it, pdf_bytes([IMAGE] * 3), "B.pdf", "application/pdf")


async def a_half_scan(it):
    await file_b(it, pdf_bytes(["B is written here", IMAGE]), "B.pdf", "application/pdf")


async def an_image_file(it):
    await file_b(it, camera_photo(), "B.jpg", "image/jpeg")


async def a_broken_pdf(it):
    await file_b(it, b"%PDF-1.7 broken", "B.pdf", "application/pdf")


async def a_file_no_reader_reads(it):
    await file_b(it, b"\x7fELF" + bytes(60), "B.bin", "application/octet-stream")


async def a_photo(it):
    it.files["B"] = (await it.hub.photos(it.session, camera_photo()))["attachments"][0]


async def a_recording(it):
    it.files["B"] = (await it.hub.recording(it.session, segments=(SEGMENT_1,)))["attachments"][0]


CALLED = {a_text: "B.txt", an_image_file: "B.jpg", a_photo: "a photo", a_recording: "a recording", a_file_no_reader_reads: "B.bin"}
REPROCESS_IT = " To have one read, Reprocess its Capture on the Captures page."
UNTIL_THEN = " No new note is written until then."
READ_FIRST = (r"costs another call to the note's provider\. Before that, (B\.\w+|a photo|a recording) is read by its provider, as Not read below says, "
              r"which costs as well\. The recordings heard before are not heard again: ")


READ_BY_ITSELF = (" Its provider reads it, which costs, once anything is planned for this session next (for example, when 다시 만들기 is pressed "
                  "or another file is sent to it), as far as its cloud_policy and the Providers page allow.")
"""What is said of an input whose reading planning queues, and which nobody asked for yet."""


READS_IT = "which costs, once"


def not_read(kind, why):
    return f"Not read: {CALLED.get(kind, 'B.pdf')} ({why})."


def cancelled_at(kind, step):
    return not_read(kind, "the reading of its scanned pages was cancelled" if step == OCR else "its reading was cancelled") + REPROCESS_IT


async def up_to(it, step):
    """Run what comes before the job of B of this type, or of its Capture's ingest, and not that job."""
    blob = it.files["B"]["blob_sha256"]
    while not [job for job in await it.hub.jobs(step) if blob in job.inputs and job.state is JobState.PENDING]:
        assert await it.hub.runner.run_one() is not None


async def all_cancelled(it):
    for job in await it.hub.jobs():
        if job.state in jobs.UNFINISHED:
            assert (await it.client.post(f"/jobs/{job.id}/cancel", headers=ORIGIN)).status_code == 303


async def note_there(it, beside):
    if not beside:
        await unlinked(it, "A")
    await it.hub.settle()
    it.sent.clear()


async def reads_b(it):
    """Whether the current note was made of B."""
    note = await it.hub.core.db.read(lambda snap: artifacts.current(snap, f"item:{it.session}", LECTURE_NOTE))
    return note is not None and it.files["B"]["blob_sha256"] in next(job.inputs for job in await it.notes() if job.job_key == note["job_key"])


async def b_is_reprocessed(it):
    assert (await it.client.post(f"/captures/{await it.capture_of('B')}/reprocess", headers=ORIGIN)).status_code == 303


FIRST_READINGS = [
    (a_text, INGEST), (a_text, "identify"), (a_text, "extract.text"), (a_pdf, "extract.pdf"), (a_scan, "extract.pdf"), (a_scan, OCR), (a_half_scan, OCR),
    (an_image_file, "identify"), (an_image_file, SEE), (a_photo, INGEST), (a_photo, SEE), (a_recording, INGEST), (a_recording, TRANSCRIBE),
]


@pytest.mark.parametrize("beside", [True, False])
@pytest.mark.parametrize("kind, step", FIRST_READINGS)
async def test_cancelling_the_first_reading_of_a_file_names_it_as_not_read(tmp_path, kind, step, beside):
    async with lecture(tmp_path) as it:
        await note_there(it, beside)
        await kind(it)
        await up_to(it, step)
        calls = len(it.hub.provider.calls)
        await all_cancelled(it)
        await it.hub.settle(retries=2)
        shown = said(await it.shown())
        assert len(it.hub.provider.calls) == calls
        assert cancelled_at(kind, step) in shown and READS_IT not in shown and UNTIL_THEN not in shown
        assert ("The note was written without B.pdf, which the session has now." in shown) is (kind is a_half_scan and beside)
        await b_is_reprocessed(it)
        assert "Not read" not in said(await it.shown())
        await it.hub.settle(retries=2)
        assert len(it.sent) == 1 and await reads_b(it) and "Not read" not in said(await it.shown())


# What the page says of an unread input, against what then happens: the calls that go out, and the note.

async def recording_stopped(it, monkeypatch):
    await a_recording(it)
    await all_cancelled(it)


async def photo_stopped(it, monkeypatch):
    await a_photo(it)
    await all_cancelled(it)


async def photo_put_in_later(it, monkeypatch):
    """It came to the Inbox, and nothing asked for it to be seen."""
    capture = await it.hub.unfiled(camera_photo(), name="B.jpg", mime="image/jpeg")
    it.files["B"] = capture["attachments"][0]
    await it.hub.settle()
    await linked_again(it, "B")


async def scan_stopped_as_recorded(it, monkeypatch):
    await recorded_and_cancelled(it, monkeypatch, a_scan, "extract.pdf")


async def scan_stopped_as_it_was_identified(it, monkeypatch):
    """What identify queued as it recorded still reads the text of the PDF, and finds pages that are to be read."""
    await recorded_and_cancelled(it, monkeypatch, a_scan, "identify")


async def image_stopped_as_recorded(it, monkeypatch):
    await recorded_and_cancelled(it, monkeypatch, an_image_file, "identify")


async def text_stopped_before_it_was_identified(it, monkeypatch):
    await a_text(it)
    await all_cancelled(it)


async def photo_whose_ingest_failed(it, monkeypatch):
    """Nothing had its provider see it, and the user stopped nothing."""
    await a_photo(it)
    await it.hub.core.db.write(lambda tx: tx.execute("UPDATE processing_jobs SET state = 'failed', next_attempt_at = NULL WHERE job_type = ? AND state = 'pending'", (INGEST,)))


async def text_an_older_hub_took_in(it, monkeypatch):
    """Its ingest ended on a Hub that read no files yet, so no job of its reading is there."""
    await a_text(it)
    await up_to(it, "identify")
    blob = it.files["B"]["blob_sha256"]
    await it.hub.core.db.write(lambda tx: tx.execute("DELETE FROM processing_jobs WHERE job_type = 'identify' AND subject_ref = ?", (f"blob:{blob}",)))


async def text_stopped_as_it_was_read(it, monkeypatch):
    await a_text(it)
    await up_to(it, "extract.text")
    await all_cancelled(it)


async def photo_stopped_as_it_was_seen(it, monkeypatch):
    await a_photo(it)
    await up_to(it, SEE)
    await all_cancelled(it)


READ_NEXT = [photo_put_in_later, photo_whose_ingest_failed]
HOLDS_THE_NOTE = [text_an_older_hub_took_in]
LEFT_OUT = [text_stopped_before_it_was_identified, text_stopped_as_it_was_read, recording_stopped, photo_stopped, photo_stopped_as_it_was_seen,
            scan_stopped_as_it_was_identified, scan_stopped_as_recorded, image_stopped_as_recorded]
"""The user cancelled them, at whichever step (#263 decision 6)."""


async def the_button(it):
    """The answer of the press: 303 when it starts the note, 409 with why when it does not."""
    page = await it.client.get(it.page)
    reply = await it.client.post(f"{it.page}/regenerate", headers=ORIGIN, data=form_of(page, f"{it.page}/regenerate"))
    return reply.status_code, "still being read" in reply.text


async def another_file(it):
    await it.add("C")


async def another_reading_ends(it):
    """A is read again: its Reprocess was under way as B's reading was stopped."""
    await read_once_more(it, "A")


async def another_file_is_let_go(it):
    await it.add("C")
    await patched(it.hub, it.files["C"]["id"], "cloud_allowed", "local_only")
    await it.hub.settle()
    await allowed(it)


THEN = [the_button, another_file, another_reading_ends, another_file_is_let_go]


@pytest.mark.parametrize("then", THEN)
@pytest.mark.parametrize("left", READ_NEXT + HOLDS_THE_NOTE + LEFT_OUT)
async def test_what_the_page_says_of_an_unread_input_is_what_happens_next(tmp_path, monkeypatch, left, then):
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await left(it, monkeypatch)
        await it.hub.settle(retries=9)
        it.sent.clear()
        shown = said(await it.shown())
        reads, waits = READ_BY_ITSELF in shown, UNTIL_THEN in shown
        assert (reads, waits, REPROCESS_IT in shown) == (left in READ_NEXT, left in HOLDS_THE_NOTE, left not in READ_NEXT)
        assert bool(re.search(READ_FIRST, shown)) is reads and ("costs another call to the note's provider. The recordings are not" in shown) is not reads
        blob = it.files["B"]["blob_sha256"]

        answer = await then(it)
        await it.hub.settle(retries=9)

        of_b = [job for job in await it.hub.jobs() if blob in job.inputs and job.job_type in (SEE, TRANSCRIBE, OCR) and job.state is JobState.SUCCEEDED]
        assert bool(of_b) is reads and await reads_b(it) is reads, "B is read by its provider, and in the note, when the page says so"
        assert (len(it.sent) == 0) is waits, "no new note goes out when the page says so"
        if answer is not None:
            assert answer == ((303, False) if left in LEFT_OUT else (409, reads))
        if not reads:
            assert "Not read" in said(await it.shown())


READERS = (SEE, TRANSCRIBE, OCR, "extract.text", "extract.pdf")


@pytest.mark.parametrize("left", LEFT_OUT)
async def test_only_a_reprocess_of_its_capture_reads_what_the_user_stopped(tmp_path, monkeypatch, left):
    """Whatever else happens to the session, and once."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await left(it, monkeypatch)
        await it.hub.settle(retries=9)
        blob = it.files["B"]["blob_sha256"]

        async def read_since():
            return [job.job_type for job in await it.hub.jobs() if blob in job.inputs and job.job_type in READERS][before:]

        before = 0
        before = len(await read_since())
        for then in THEN:
            await then(it)
            await it.hub.settle(retries=9)
        assert await read_since() == [] and not await reads_b(it)
        it.sent.clear()
        await b_is_reprocessed(it)
        await it.hub.settle(retries=9)
        again = await read_since()
        assert again and len(again) == len(set(again)) and await reads_b(it) and len(it.sent) == 1
        assert "Not read" not in said(await it.shown())


@pytest.mark.parametrize("left", [text_stopped_before_it_was_identified, recording_stopped, photo_stopped, scan_stopped_as_recorded, image_stopped_as_recorded])
async def test_a_press_as_the_reprocess_of_what_was_stopped_has_yet_to_start_waits_for_it(tmp_path, monkeypatch, left):
    """It is read by the Reprocess alone, and the note comes once, with it."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await left(it, monkeypatch)
        await it.hub.settle(retries=9)
        it.sent.clear()
        blob = it.files["B"]["blob_sha256"]
        before = [job.id for job in await it.hub.jobs() if blob in job.inputs]
        await b_is_reprocessed(it)
        assert await the_button(it) == (409, True)
        await it.hub.settle(retries=9)
        read = [job.job_type for job in await it.hub.jobs() if blob in job.inputs and job.id not in before and job.job_type != INGEST]
        assert len(read) == len(set(read)) > 0 and len(it.sent) == 1 and await reads_b(it)


@pytest.mark.parametrize("left", [text_stopped_before_it_was_identified, photo_stopped])
async def test_a_reprocess_that_is_cancelled_too_stops_the_reading_again(tmp_path, monkeypatch, left):
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await left(it, monkeypatch)
        await b_is_reprocessed(it)
        await all_cancelled(it)
        assert await the_button(it) == (303, False)
        await it.hub.settle(retries=9)
        assert len(it.sent) == 1 and not await reads_b(it) and "Not read" in said(await it.shown())


async def is_cancelled(it, ingest):
    assert (await it.client.post(f"/jobs/{ingest.id}/cancel", headers=ORIGIN)).status_code == 303


async def fails(it, ingest):
    def failed(tx):
        jobs.claim(tx, {INGEST}, now=it.hub.clock())
        jobs.finish(tx, ingest.id, Failed("a full disk"), now=it.hub.clock())

    await it.hub.core.db.write(failed)


async def reprocessed_before_it_is_taken_in(it):
    """B's Capture is reprocessed as its first ingest has yet to run, which runs; the Reprocess's ingest is next."""
    [first] = [job for job in await it.hub.jobs(INGEST) if job.state is JobState.PENDING]
    await b_is_reprocessed(it)
    assert (await it.hub.runner.run_one()).id == first.id
    [again] = [job for job in await it.hub.jobs(INGEST) if job.state is JobState.PENDING]
    return again


@pytest.mark.parametrize("then", [None, restarted])
@pytest.mark.parametrize("ends", [is_cancelled, fails])
@pytest.mark.parametrize("kind", [a_photo, a_recording])
async def test_what_nobody_stopped_is_read_though_the_reprocess_that_waits_never_starts(tmp_path, kind, ends, then):
    async with lecture(tmp_path) as it:
        await note_there(it, False)
        await kind(it)
        await ends(it, await reprocessed_before_it_is_taken_in(it))
        if then is not None:
            await then(it)
        await it.hub.settle(retries=2)
        assert len(it.sent) == 1 and await reads_b(it) and "Not read" not in said(await it.shown())


async def test_the_pages_of_a_scan_are_read_though_the_reprocess_that_waits_never_starts(tmp_path):
    """Its first reading found them as the Reprocess waited."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await a_scan(it)
        await up_to(it, "extract.pdf")
        await b_is_reprocessed(it)
        assert (await it.hub.runner.run_one()).job_type == "extract.pdf"
        await is_cancelled(it, next(job for job in await it.hub.jobs(INGEST) if job.state is JobState.PENDING))
        await it.hub.settle(retries=2)
        assert len(it.sent) == 1 and await reads_b(it) and "Not read" not in said(await it.shown())


async def test_a_reprocess_of_a_scan_stopped_here_reads_its_pages_though_they_were_read_elsewhere(tmp_path):
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        elsewhere = await it.hub.document(await it.hub.session(), pdf_bytes([IMAGE] * 3), name="B.pdf")
        it.files["B"] = elsewhere["attachments"][0]
        await it.hub.settle()
        await a_scan(it)
        await all_cancelled(it)
        read = len(await it.hub.jobs(OCR))
        await b_is_reprocessed(it)
        await it.hub.settle(retries=2)
        again = (await it.hub.jobs(OCR))[read:]
        assert [(job.state, lectures.REPROCESS in job.params) for job in again] == [(JobState.SUCCEEDED, True)]


async def test_what_nobody_stopped_is_read_twice_when_its_reprocess_goes_on(tmp_path):
    """What the user asked for: whether the Reprocess will read it is not known as the first ingest runs."""
    async with lecture(tmp_path) as it:
        await note_there(it, False)
        await a_photo(it)
        await reprocessed_before_it_is_taken_in(it)
        it.see = ["첫 글", "다시 읽은 글"]
        await it.hub.settle(retries=2)
        assert it.see == [] and len(it.sent) == 1 and await reads_b(it)


async def test_what_was_stopped_waits_for_the_first_reprocess_though_a_second_is_cancelled(tmp_path):
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await photo_stopped(it, None)
        for _ in range(2):
            await b_is_reprocessed(it)
        [_, second] = [job for job in await it.hub.jobs(INGEST) if job.state is JobState.PENDING]
        await is_cancelled(it, second)
        assert await the_button(it) == (409, True)
        await it.hub.settle(retries=2)
        assert len(await it.hub.jobs(SEE)) == 1 and len(it.sent) == 1 and await reads_b(it)


async def stopped_in_two_captures(it, monkeypatch, left, again, *, first):
    """B is known by the first of the two, by which the session has it, or by the later."""
    brought = []
    for stopped in (left, again):
        await stopped(it, monkeypatch)
        brought.append(it.files["B"])
    taken = {each.attachment["id"] for each in await it.hub.core.db.read(lambda snap: lectures.session_inputs(snap, it.session))}
    [it.files["B"]] = [each for each in brought if (each["id"] in taken) is first]


async def scan_stopped(it, monkeypatch):
    await a_scan(it)
    await all_cancelled(it)


async def reprocessed_an_hour_later(it):
    """The Reprocess of B's Capture waits meanwhile."""
    await b_is_reprocessed(it)

    def put_off(tx):
        jobs.defer(tx, jobs.claim(tx, {INGEST}, now=it.hub.clock()).id, "to be tried again", at=it.hub.clock() + timedelta(hours=1), now=it.hub.clock())

    await it.hub.core.db.write(put_off)


@pytest.mark.parametrize("first", [True, False])
@pytest.mark.parametrize("stopped", [photo_stopped, recording_stopped])
async def test_a_reprocess_of_either_capture_of_what_was_stopped_reads_it(tmp_path, stopped, first):
    """The note of a text that comes as the Reprocess waits goes with it."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await stopped_in_two_captures(it, None, stopped, stopped, first=first)
        await reprocessed_an_hour_later(it)
        await it.add("C")
        await it.hub.settle()
        assert it.sent == []
        await it.hub.settle(retries=1)
        assert len(it.sent) == 1 and await it.current() == "A B C" and "Not read" not in said(await it.shown())
        assert len(await it.hub.jobs(SEE)) + len(await it.hub.jobs(TRANSCRIBE)) == 1


@pytest.mark.parametrize("first", [True, False])
async def test_a_reprocess_of_either_capture_of_a_stopped_scan_asks_for_the_pages_found_before(tmp_path, monkeypatch, first):
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await stopped_in_two_captures(it, monkeypatch, scan_stopped_as_recorded, scan_stopped, first=first)
        await b_is_reprocessed(it)
        assert (await it.hub.runner.run_one()).job_type == INGEST
        assert [job.state for job in await it.hub.jobs(OCR) if it.files["B"]["blob_sha256"] in job.inputs] == [JobState.PENDING]


async def test_a_reprocess_reads_nothing_of_another_capture_that_waits_for_its_own(tmp_path):
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        for letter, photo in (("C", camera_photo()), ("B", jpeg(APP0, DQT, SOF0, DHT))):
            it.files[letter] = (await it.hub.photos(it.session, photo))["attachments"][0]
        await all_cancelled(it)
        for _ in range(2):
            await b_is_reprocessed(it)
            it.files["B"], it.files["C"] = it.files["C"], it.files["B"]
        await it.hub.settle()
        assert len(await it.hub.jobs(SEE)) == 2 and it.sent == ["A B C"]


async def test_a_capture_that_brings_what_was_stopped_leaves_it_to_the_reprocess_that_waits(tmp_path, monkeypatch):
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await image_stopped_as_recorded(it, monkeypatch)
        await reprocessed_an_hour_later(it)
        await an_image_file(it)
        await it.hub.settle()
        assert await it.hub.jobs(SEE) == [] and it.sent == []
        await it.hub.settle(retries=1)
        assert len(await it.hub.jobs(SEE)) == 1 and len(it.sent) == 1 and await reads_b(it)


@pytest.mark.parametrize("step", [INGEST, "identify", "extract.pdf"])
async def test_a_reprocess_that_is_cancelled_does_not_stop_the_first_reading(tmp_path, step):
    """The scan was being read as its Capture was reprocessed, and only that was cancelled."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await a_scan(it)
        await up_to(it, "extract.pdf")
        later = it.hub.clock() + timedelta(minutes=5)

        def put_off(tx):
            job = jobs.claim(tx, {"extract.pdf"}, now=it.hub.clock())
            jobs.defer(tx, job.id, "to be tried again", at=later, now=it.hub.clock())
            return job.id

        first = await it.hub.core.db.write(put_off)
        await b_is_reprocessed(it)
        while not (again := [job for job in await it.hub.jobs(step) if job.id != first and job.state is JobState.PENDING]):
            assert await it.hub.runner.run_one() is not None
        assert (await it.client.post(f"/jobs/{again[-1].id}/cancel", headers=ORIGIN)).status_code == 303
        await it.hub.settle(retries=9)
        assert [job.state for job in await it.hub.jobs(OCR) if it.files["B"]["blob_sha256"] in job.inputs] == [JobState.SUCCEEDED]
        assert len(it.sent) == 1 and await reads_b(it) and "Not read" not in said(await it.shown())


@pytest.mark.parametrize("beside", [True, False])
@pytest.mark.parametrize("left", LEFT_OUT)
async def test_the_note_goes_without_what_was_stopped_once_the_other_reading_ends(tmp_path, monkeypatch, left, beside):
    """One of two readings is stopped. The note, the session's first or its next, waits for the other alone."""
    async with lecture(tmp_path) as it:
        await note_there(it, beside)
        await left(it, monkeypatch)
        await it.add("C")
        it.sent.clear()
        await it.hub.settle(retries=9)
        assert it.sent == ["A C" if beside else "C"] and not await reads_b(it)


@pytest.mark.parametrize("kind", [a_text, a_photo])
async def test_what_was_stopped_is_read_when_another_capture_brings_it(tmp_path, kind):
    """The user cancelled the reading that the first one asked for, not this one."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await kind(it)
        await all_cancelled(it)
        first = await it.capture_of("B")
        await kind(it)
        assert await it.capture_of("B") != first
        await it.hub.settle(retries=2)
        assert len(it.sent) == 1 and await reads_b(it) and "Not read" not in said(await it.shown())


@pytest.mark.parametrize("kind, step", [(a_text, "identify"), (a_text, "extract.text"), (a_scan, OCR), (a_photo, SEE), (a_recording, TRANSCRIBE)])
async def test_bytes_whose_reading_itself_was_cancelled_are_not_read_when_another_capture_brings_them(tmp_path, kind, step):
    """That reading is the one a second Capture of them would ask for."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await kind(it)
        await up_to(it, step)
        await all_cancelled(it)
        await kind(it)
        await it.hub.settle(retries=2)
        assert it.sent == [] and not await reads_b(it) and "Not read" in said(await it.shown())


async def test_a_text_stopped_here_that_is_read_for_the_inbox_is_waited_for(tmp_path):
    """A file is read once whichever Capture brought it, by no provider: the note comes once, with it."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await a_text(it)
        await all_cancelled(it)
        await it.hub.unfiled("B의 글".encode())
        await up_to(it, "identify")
        assert await the_button(it) == (409, True)
        await it.hub.settle()
        assert it.sent == ["A B"] and await reads_b(it)


async def test_a_photo_stopped_here_is_not_read_for_what_the_inbox_holds_of_it(tmp_path):
    """Nobody stopped the one in the Inbox, and nobody asked for it to be read in this session."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await a_photo(it)
        await all_cancelled(it)
        await it.hub.unfiled(camera_photo(), name="B.jpg", mime="image/jpeg")
        assert await the_button(it) == (303, False)
        await it.hub.settle()
        assert len(it.sent) == 1 and not await reads_b(it) and await it.hub.jobs(SEE) == []


async def test_a_scan_that_comes_back_after_a_purge_is_read_whatever_was_stopped_of_it_before(tmp_path):
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await a_scan(it)
        await up_to(it, "identify")
        await all_cancelled(it)
        await purged(it)
        await a_scan(it)
        await it.hub.settle(retries=2)
        assert len(it.sent) == 1 and await reads_b(it) and "Not read" not in said(await it.shown())


async def test_a_photo_stopped_in_another_session_is_read_in_this_one(tmp_path):
    """Its bytes came by another Capture, from the Inbox, which was put in this session later: nobody stopped that one."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        other = await it.hub.session()
        await it.hub.photos(other, camera_photo())
        await all_cancelled(it)
        await photo_put_in_later(it, None)
        assert not_read(a_photo, "its reading was cancelled").removesuffix(").") not in said(await it.shown())
        await the_button(it)
        await it.hub.settle()
        assert await reads_b(it)


@pytest.mark.parametrize("held", ["its policy", "no route", "each send is confirmed"])
async def test_an_input_nothing_lets_go_is_not_read_by_what_comes_next(tmp_path, held):
    """The sentence says so: as far as its cloud_policy and the Providers page allow."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await photo_put_in_later(it, None)
        if held == "its policy":
            await patched(it.hub, it.files["B"]["id"], "cloud_allowed", "local_only")
        if held == "no route":
            await it.hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.SEE, None))
        if held == "each send is confirmed":
            await confirm_sends(it.hub)
        calls = len(it.hub.provider.calls)
        assert not_read(an_image_file, "nothing has asked for it to be read") + READ_BY_ITSELF in said(await it.shown())
        assert await the_button(it) == (409, True)
        await it.hub.settle(retries=2)
        assert [capability for capability, *_ in it.hub.provider.calls[calls:] if capability is Capability.SEE] == []
        assert "Not read" not in said(await it.shown()), "it has words of its own by then"


@pytest.mark.parametrize("beside", [True, False])
async def test_what_reads_by_itself_and_what_does_not_are_said_apart(tmp_path, beside):
    async with lecture(tmp_path) as it:
        await note_there(it, beside)
        photos = {"C.jpg": jpeg(DQT, SOF0, DHT), "D.jpg": jpeg(APP0, DQT, SOF0, DHT)}
        for name, photo in photos.items():
            it.files[name] = (await it.hub.unfiled(photo, name=name, mime="image/jpeg"))["attachments"][0]
        await it.hub.settle()
        for name in photos:
            await linked_again(it, name)
        await photo_stopped(it, None)
        shown = said(await it.shown())
        assert cancelled_at(a_photo, INGEST) in shown and shown.count("Not read: ") == 2
        two = re.sub(r"\b[CD]\.jpg", "one", shown)
        by = "다시 만들기 is pressed" if beside else "their Captures are reprocessed on the Captures page"
        assert ("Not read: one (nothing has asked for it to be read), one (nothing has asked for it to be read). Their providers read them, which costs, "
                f"once anything is planned for this session next (for example, when {by} or another file is sent to it), as far as their cloud_policy and "
                "the Providers page allow.") in two
        assert ("one, one are read by their providers, as Not read below says" in two) is beside
        if beside:
            assert await the_button(it) == (409, True)


async def let_go_by_a_phone(it):
    """A photo its policy held back, which nothing runs again."""
    it.files["B"] = (await it.hub.photos(it.session, camera_photo(), policy="local_only"))["attachments"][0]
    await it.hub.settle()
    await patched(it.hub, it.files["B"]["id"], "local_only", "cloud_allowed")


CALLED[let_go_by_a_phone] = "a photo"


@pytest.mark.parametrize("kind, why, remedy", [
    (a_broken_pdf, "its reading failed", REPROCESS_IT), (let_go_by_a_phone, "its reading is blocked: policy_blocked", REPROCESS_IT),
    (a_file_no_reader_reads, "no extractor reads application/octet-stream", ""),
])
async def test_the_page_names_what_the_hub_could_not_read(tmp_path, kind, why, remedy):
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await kind(it)
        await it.hub.settle(retries=9)
        shown = said(await it.shown())
        assert not_read(kind, why) + remedy in shown and ("To have one read" in shown) is bool(remedy)


async def test_a_photo_the_user_skipped_is_named_as_skipped(tmp_path):
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await confirm_sends(it.hub)
        await a_photo(it)
        await it.hub.settle()
        assert "Not read" not in said(await it.shown())
        [photo] = await it.awaiting()
        await it.decide(photo, "/skip")
        assert not_read(a_photo, "you skipped its reading") + REPROCESS_IT in said(await it.shown())


async def test_what_is_read_waits_or_is_held_back_is_not_named_as_not_read(tmp_path):
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await a_photo(it)
        for step in (INGEST, SEE):
            await up_to(it, step)
            assert "Not read" not in said(await it.shown())
        await patched(it.hub, it.files["B"]["id"], "cloud_allowed", "local_only")
        await it.hub.settle()
        shown = await it.shown()
        assert "Not read" not in shown and "클라우드 처리 허용" in shown


@pytest.mark.parametrize("kind, step", [(a_text, INGEST), (a_text, "identify"), (a_text, "extract.text"), (a_scan, OCR), (a_photo, SEE)])
async def test_a_file_an_earlier_reading_still_reads_is_not_named_when_the_later_one_is_cancelled(tmp_path, kind, step):
    """The first waits to be tried again as a Reprocess reads the file again, and that one is cancelled."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await kind(it)
        await up_to(it, step)
        later = it.hub.clock() + timedelta(minutes=5)

        def put_off(tx):
            job = jobs.claim(tx, {step}, now=it.hub.clock())
            jobs.defer(tx, job.id, "to be tried again", at=later, now=it.hub.clock())
            return job.id

        first = await it.hub.core.db.write(put_off)
        await b_is_reprocessed(it)
        while not (again := [job for job in await it.hub.jobs(step) if job.id != first and job.state is JobState.PENDING]):
            assert await it.hub.runner.run_one() is not None
        assert (await it.client.post(f"/jobs/{again[0].id}/cancel", headers=ORIGIN)).status_code == 303
        assert "Not read" not in said(await it.shown())
        await it.hub.settle(retries=9)
        assert await reads_b(it) and "Not read" not in said(await it.shown())


async def test_a_photo_whose_earlier_reading_awaits_approval_is_said_to_as_the_later_one_is_cancelled(tmp_path):
    """The note does not wait for it any more, so nothing else on the page speaks of it."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await confirm_sends(it.hub)
        await a_photo(it)
        await it.hub.settle()
        await b_is_reprocessed(it)
        await up_to(it, SEE)
        await all_cancelled(it)
        [photo] = await it.awaiting()
        shown = said(await it.shown())
        assert not_read(a_photo, "an earlier reading of it waits for your approval on the Approvals page") in shown and "To have one read" not in shown
        await it.decide(photo)
        assert "Not read" not in said(await it.shown())


async def test_a_file_that_comes_by_another_capture_is_not_named_while_that_is_read(tmp_path):
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await a_text(it)
        await all_cancelled(it)
        assert cancelled_at(a_text, INGEST) in said(await it.shown())
        await a_text(it)
        assert "Not read" not in said(await it.shown())
        await it.hub.settle(retries=2)
        assert await reads_b(it) and "Not read" not in said(await it.shown())


async def test_a_photo_with_nothing_set_to_see_it_is_not_named_as_not_read(tmp_path):
    """Held back says what to set up."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await it.hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.SEE, None))
        await a_photo(it)
        await it.hub.settle()
        shown = await it.shown()
        assert "No provider is set for see" in shown and "Not read" not in shown


async def test_a_photo_let_go_is_named_when_nothing_is_set_to_see_it_any_more(tmp_path):
    """Held back names no provider and no policy then."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await let_go_by_a_phone(it)
        await it.hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.SEE, None))
        assert not_read(a_photo, "its reading is blocked: policy_blocked") + REPROCESS_IT in said(await it.shown())


async def test_a_photo_the_allow_list_holds_back_is_not_named_as_not_read(tmp_path):
    """A Reprocess would not read it: Held back names the provider, and the Providers page is where it is let go."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await it.hub.core.db.write(lambda tx: provider_settings.allow(tx, FAKE, False))
        await a_photo(it)
        await it.hub.settle()
        shown = await it.shown()
        assert "is not on the provider allow-list" in shown and "Not read" not in shown
        await it.hub.core.db.write(lambda tx: provider_settings.allow(tx, FAKE, True))
        assert not_read(a_photo, "its reading is blocked: policy_blocked") + REPROCESS_IT in said(await it.shown())


READING = "still being read; the note comes by itself once they are, so press again only if it does not"


async def test_making_the_note_again_says_what_waits_for_the_user(tmp_path):
    """The note comes by itself then: a press as well would have it written twice."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await confirm_sends(it.hub)
        await a_photo(it)
        await it.hub.settle()
        page = await it.client.get(it.page)
        reply = await it.client.post(f"{it.page}/regenerate", headers=ORIGIN, data=form_of(page, f"{it.page}/regenerate"))
        assert reply.status_code == 409 and ("the note comes by itself once each is approved or skipped, so press again only if it does not."
                                             in html.unescape(reply.text))


async def test_making_the_note_again_says_what_it_waits_for_when_nothing_is_read(tmp_path):
    """C and a photo came after B, which an older Hub took in. It answers that something is still being read only while
    something is."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await text_an_older_hub_took_in(it, None)
        await it.add("C")
        page = await it.client.get(it.page)

        async def answer():
            reply = await it.client.post(f"{it.page}/regenerate", headers=ORIGIN, data=form_of(page, f"{it.page}/regenerate"))
            assert reply.status_code == 409
            return html.unescape(re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", reply.text))).replace(" .", ".")

        assert READING in await answer()
        await it.hub.settle()
        photo = (await it.hub.photos(it.session, camera_photo()))["attachments"][0]["blob_sha256"]
        while not [job for job in await it.hub.jobs(SEE) if photo in job.inputs]:
            assert await it.hub.runner.run_one() is not None
        assert READING in await answer()
        await it.hub.settle()
        told = await answer()
        held_up = not_read(a_text, "nothing has asked for it to be read") + REPROCESS_IT + UNTIL_THEN
        assert "still being read" not in told and held_up in told
        assert it.sent == [] and held_up in said(await it.shown())


# A Cancel of a job whose result is recorded keeps the result, and what its end would have planned is not.

async def recorded_and_cancelled(it, monkeypatch, kind, step):
    """Its end could not be written, so it waits to be tried again as Cancel is pressed."""
    await kind(it)
    await up_to(it, step)
    finish, broke = JobRunner._finish, []

    def broken_once(self, tx, job_id, result, now):
        if not broke:
            broke.append(job_id)
            raise OSError("disk I/O error")
        return finish(self, tx, job_id, result, now)

    with monkeypatch.context() as patch:
        patch.setattr(JobRunner, "_finish", broken_once)
        await it.hub.runner.run_one()
    [job] = [job for job in await it.hub.jobs(step) if job.id in broke]
    assert job.state is JobState.RETRY_WAIT
    assert (await it.client.post(f"/jobs/{job.id}/cancel", headers=ORIGIN)).status_code == 303
    [job] = [each for each in await it.hub.jobs(step) if each.id == job.id]
    return job


STOPPED_SHORT = [(a_scan, "extract.pdf"), (an_image_file, "identify")]
"""The provider that is to read them was not asked yet."""
KEPT = [(a_text, "extract.text"), (a_scan, "extract.pdf"), (a_scan, OCR), (an_image_file, "identify"), (an_image_file, SEE), (a_photo, SEE), (a_recording, TRANSCRIBE)]


@pytest.mark.parametrize("beside", [True, False])
@pytest.mark.parametrize("kind, step", KEPT)
async def test_cancelling_a_reading_whose_result_is_recorded_sends_nothing_later(tmp_path, monkeypatch, kind, step, beside):
    async with lecture(tmp_path) as it:
        await note_there(it, beside)
        job = await recorded_and_cancelled(it, monkeypatch, kind, step)
        calls = len(it.hub.provider.calls)
        await it.hub.settle(retries=9)
        shown = said(await it.shown())
        assert job.state is JobState.SUCCEEDED and len(it.hub.provider.calls) == calls
        if (kind, step) in STOPPED_SHORT:
            why = "the reading of its scanned pages was cancelled" if kind is a_scan else "its reading was cancelled"
            assert not_read(kind, why) + REPROCESS_IT in shown and READS_IT not in shown
        else:
            assert "Not read" not in shown and "다시 만들기" in shown
            assert (f"The note was written without {CALLED.get(kind, 'B.pdf')}, which the session has now." if beside else LEFT) in shown
            await pressed_twice(it)
            assert len(it.sent) == 1 and await reads_b(it)


async def a_photo_beside_a_page(it):
    """A shared link and a photo in one Capture, in no session: its ingest was cancelled, and that of its Reprocess is next."""
    capture = await it.hub._committed({"id": new_id(), "created_at": "2026-03-02T00:40:00.000Z", "origin": {"type": "share"}, "url": "http://nowhere.test/a",
                                       "links": [], "attachments": [await it.hub._photo(camera_photo(), None, "cloud_allowed")]})
    it.files["B"] = capture["attachments"][0]
    await all_cancelled(it)
    await b_is_reprocessed(it)


async def test_a_page_still_to_be_fetched_reads_nothing_of_what_was_stopped_beside_it(tmp_path, monkeypatch):
    """The Reprocess was cancelled as well, once it had asked for the page."""
    async with lecture(tmp_path, web=fetching(None)) as it:
        await note_there(it, True)
        await recorded_and_cancelled(it, monkeypatch, a_photo_beside_a_page, INGEST)
        await linked_again(it, "B")
        await it.add("C")
        await it.hub.settle()
        assert [job.state for job in await it.hub.jobs(FETCH)] == [JobState.RETRY_WAIT] and it.sent == ["A C"]
        assert await the_button(it) == (303, False)
        await it.hub.settle()
        assert await it.hub.jobs(SEE) == [] and "Not read" in said(await it.shown())


async def read_in_part(it, monkeypatch, kind):
    """B is read only as far as a limit lets it: its reader says so itself, its provider's answer is cut, or a page of it is refused."""
    child = framework.run_child

    async def cut(job, *args, **options):
        answer = await child(job, *args, **options)
        return Answer(answer.result, True) if job.job_type == "extract.text" and isinstance(answer, Answer) else answer

    if kind is a_text:
        monkeypatch.setattr(framework, "run_child", cut)
    it.see = {a_scan: ["첫 쪽", REFUSED, "셋째 쪽"], a_photo: [("칠판의 앞부분", Cut.OUTPUT_LIMIT)]}.get(kind, [])


@pytest.mark.parametrize("whole", [True, False])
@pytest.mark.parametrize("kind, step", [(a_text, "extract.text"), (a_scan, OCR), (a_photo, SEE)])
async def test_a_cancelled_job_whose_result_is_recorded_says_whether_it_is_partial(tmp_path, monkeypatch, kind, step, whole):
    """As it would have, had it ended by itself. Captures lists what reads a file, Jobs every job."""
    outcomes = []
    for cancelled_too in (False, True):
        async with lecture(tmp_path / str(cancelled_too)) as it:
            await note_there(it, True)
            if not whole:
                await read_in_part(it, monkeypatch, kind)
            if cancelled_too:
                job = await recorded_and_cancelled(it, monkeypatch, kind, step)
            else:
                await kind(it)
                await it.hub.settle(retries=9)
                [job] = [job for job in await it.hub.jobs(step) if it.files["B"]["blob_sha256"] in job.inputs]
            outcomes.append((job.state, job.outcome_code))
            [row] = [row for row in (await it.client.get("/jobs")).text.split("<tr>") if f"<td>{step}</td>" in row and it.files["B"]["blob_sha256"] in row]
            assert ("<td>partial</td>" in row) is (not whole)
            if kind is a_text:
                assert ("extract.text succeeded (partial)" in (await it.client.get("/")).text) is (not whole)
        monkeypatch.undo()
    assert outcomes[0] == outcomes[1] == (JobState.SUCCEEDED, None if whole else OutcomeCode.PARTIAL)


async def test_a_cancelled_identify_says_that_what_it_queued_still_runs(tmp_path, monkeypatch):
    """Its reader was queued in the write that recorded it."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        job = await recorded_and_cancelled(it, monkeypatch, a_text, "identify")
        [reader] = [job for job in await it.hub.jobs("extract.text") if it.files["B"]["blob_sha256"] in job.inputs]
        assert reader.state is JobState.PENDING
        listed = html.unescape((await it.client.get("/jobs")).text)
        assert job.error in listed and "nothing more is planned from it, and any job queued along with it still runs" in job.error
        await it.hub.settle()
        assert await reads_b(it)


@pytest.mark.parametrize("then", [b_is_reprocessed, a_file_comes, restarted])
@pytest.mark.parametrize("kind, step", KEPT)
async def test_what_comes_after_a_recorded_reading_is_cancelled_sends_the_note_once(tmp_path, monkeypatch, kind, step, then):
    """A start of the Hub sends nothing by itself. What was stopped short of its provider is read by a Reprocess alone, and
    the note of another file goes without it (#263 decision 6)."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await recorded_and_cancelled(it, monkeypatch, kind, step)
        await then(it)
        await it.hub.settle(retries=9)
        reads = then is b_is_reprocessed or then is a_file_comes and (kind, step) not in STOPPED_SHORT
        assert len(it.sent) == (then is not restarted) and await reads_b(it) is reads


async def test_making_the_note_again_names_only_what_the_note_waits_for(tmp_path):
    """The page names the broken PDF too, which the note is written without."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await a_broken_pdf(it)
        await it.hub.settle(retries=9)
        await text_an_older_hub_took_in(it, None)
        shown = await it.client.get(it.page)
        told = await it.client.post(f"{it.page}/regenerate", headers=ORIGIN, data=form_of(shown, f"{it.page}/regenerate"))
        assert "B.pdf (its reading failed)" in said(await it.shown())
        assert told.status_code == 409 and "B.txt" in told.text and "B.pdf" not in told.text


async def test_a_file_whose_next_step_fails_after_a_recorded_one_was_cancelled_is_said_to_have_failed(tmp_path, monkeypatch):
    """Its reader was queued with what identify recorded, so it runs all the same."""
    async with lecture(tmp_path) as it:
        await note_there(it, True)
        await recorded_and_cancelled(it, monkeypatch, a_broken_pdf, "identify")
        await it.hub.settle(retries=9)
        assert not_read(a_broken_pdf, "its reading failed") + REPROCESS_IT in said(await it.shown())


async def test_a_note_the_user_had_made_that_failed_is_not_sent_by_the_same_file_coming_again(tmp_path):
    """다시 만들기 sent [A B] and its answer could not be used; B then comes by another Capture."""
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        await it.add("B")
        await patched(it.hub, it.files["B"]["id"], "cloud_allowed", "local_only")
        await it.hub.settle()
        await let_go(it)
        it.writes = NOT_JSON
        await it.post(it.page, f"{it.page}/regenerate")
        await it.hub.settle()
        it.writes = NOTE_JSON
        sent = list(it.sent)
        assert sent[-1].startswith("A B")
        await it.add("B")
        await it.hub.settle(retries=2)
        assert it.sent == sent


async def test_purging_a_file_as_it_is_read_again_plans_nothing(tmp_path):
    """The note of it was written, and goes with it."""
    async with lecture(tmp_path) as it:
        for letter in "BC":
            await it.add(letter)
        await it.hub.settle()
        await read_once_more(it, "B")
        await purge.purge_blob(it.hub.core.db, it.hub.core.blobs, it.files["B"]["blob_sha256"], hooks=it.hub.core.purge_hooks)
        await it.hub.settle(retries=2)
        shown = said(await it.shown())
        assert it.sent == ["A B C"] and await it.current() == ""
    assert LEFT.removeprefix("No note yet. ") in shown


async def test_the_page_says_what_the_note_lacks_when_the_file_read_again_was_purged(tmp_path):
    """The Reprocess had left the note of B to the end of D's reading, which does not come."""
    async with lecture(tmp_path) as it:
        for letter in "BD":
            await it.add(letter)
            await patched(it.hub, it.files[letter]["id"], "cloud_allowed", "local_only")
        await it.add("C")
        await it.hub.settle()
        for letter in "BD":
            await patched(it.hub, it.files[letter]["id"], "local_only", "cloud_allowed")
        await read_once_more(it, "D")
        await purge.purge_blob(it.hub.core.db, it.hub.core.blobs, it.files["D"]["blob_sha256"], hooks=it.hub.core.purge_hooks)
        await it.hub.settle(retries=2)
        assert it.sent == ["A C"] and await it.current() == "A C"
        assert "The note was written without B.txt, which the session has now. 다시 만들기" in said(await it.shown())


async def test_the_page_names_each_input_the_note_lacks_and_one_without_a_name_by_what_it_is(tmp_path):
    """The user turned the note of it all away. Phones give no name to a photo or a recording."""
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        await confirm_sends(it.hub)
        for letter in "BC":
            await it.add(letter)
        shared = {"id": new_id(), "blob_sha256": await it.hub._put("D의 글".encode()), "role": "text", "declared_mime": "text/plain", "cloud_policy": "cloud_allowed"}
        more = [await it.hub.recording(it.session, segments=([(9_000, True)],), photos=[(camera_photo(), None)]),
                await it.hub._committed({"id": new_id(), "created_at": "2026-03-02T00:50:00.000Z", "origin": {"type": "share"},
                                         "links": [{"type": "about", "to": f"item:{it.session}"}], "attachments": [shared]})]
        it.files |= dict(zip("SPD", [each for capture in more for each in capture["attachments"]], strict=True))
        for _ in range(4):
            await it.hub.settle()
            for job in await it.awaiting():
                if job.job_type != NOTE:
                    await it.decide(job)
        await refused(it)
        shown = said(await it.shown())
        assert it.sent == ["A"] and await it.current() == "A"
    assert "The note was written without B.txt, C.txt, a recording, a photo, a file, which the session has now. 다시 만들기" in shown


# What a wider note read, and what the page says beside a blocked one.

async def test_a_failed_note_run_again_gives_way_to_a_wider_one_that_is_written(tmp_path):
    """C has left the session since, so the note of now is that of A and B, and the current one reads all of it."""
    async with lecture(tmp_path) as it:
        it.writes = NOT_JSON
        await it.hub.settle()
        it.writes = NOTE_JSON
        for letter in "BC":
            await it.add(letter)
        await it.hub.settle()
        await unlinked(it, "C")
        await retried(it)
        await it.hub.settle(retries=2)
        first, _ = await it.notes()
        assert it.sent == ["A not JSON", "A B C"] and await it.current() == "A B C" and jobs.is_superseded(first)


async def test_what_a_wider_note_read_is_not_sent_again_when_another_note_comes_to_rest(tmp_path):
    """The note of A, B and C is written and C has left; that of A, B and D is held back over D as it is to go."""
    async with lecture(tmp_path) as it:
        for letter in "BC":
            await it.add(letter)
        await it.hub.settle()
        await unlinked(it, "C")
        await it.add("D")
        await it.plan()
        await patched(it.hub, it.files["D"]["id"], "cloud_allowed", "local_only")
        await it.hub.settle(retries=2)
        assert it.sent == ["A B C"] and await it.current() == "A B C"


async def test_a_note_held_by_a_file_waits_on_as_one_without_that_file_goes(tmp_path, monkeypatch):
    """It is the note to write once B is allowed, under the approval the user gave it."""
    async with lecture(tmp_path) as it:
        await awaiting(it, monkeypatch)
        await tightened(it)
        await approved(it)
        await confirm_sends(it.hub, False)
        await it.add("C")
        await it.hub.settle(retries=2)
        held, *_ = await it.notes()
        assert it.sent == ["A C"] and held.state is JobState.BLOCKED and await it.reads(held.params["inputs"]) == "A B"
        await unlinked(it, "C")
        await confirm_sends(it.hub)
        await it.post(it.page, f"{it.page}/allow-cloud")
        await it.hub.settle(retries=2)
        assert it.sent == ["A C", "A B"] and await it.current() == "A B" and await it.awaiting() == []


async def test_allowing_a_file_sends_nothing_in_a_session_where_a_wider_note_read_it(tmp_path):
    """In the other session the note of B, C and D is written, and D has left it."""
    async with lecture(tmp_path) as it:
        other = await it.hub.session(title="4주차", date="2026-03-09")
        for letter in "CD":
            it.files[letter] = await text_file(it.hub, other, f"{letter}의 글", f"{letter}.txt")
        await text_file(it.hub, other, "B의 글", "B.txt")
        await it.add("B")
        await it.hub.settle()
        assert sorted(it.sent) == ["A B", "B C D"]
        [done] = await mutations.apply(it.hub.core.db, [
            {"mutation_id": new_id(), "op": "delete", "entity": "relation", "id": f"attachment:{it.files['D']['id']}|about|item:{other}"}], it.hub.core.hub_device)
        assert done["result"] == "applied"
        await tightened(it)
        await it.post(it.page, f"{it.page}/allow-cloud")
        await it.hub.settle(retries=2)
        assert sorted(it.sent) == ["A B", "B C D"]


async def test_the_page_says_both_what_the_note_lacks_and_what_was_read_again(tmp_path):
    """The user turned away the note of A read again and of C."""
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        await confirm_sends(it.hub)
        await read_again_with_text(it)
        await it.add("C")
        await it.hub.settle()
        [reading] = await it.awaiting()
        await it.decide(reading)
        await it.hub.settle()
        await refused(it)
        shown = said(await it.shown())
        assert it.sent == ["A"] and await it.current() == "A"
    assert ("The note was written without C.txt, which the session has now, and without what was read of a.pdf since. 다시 만들기") in shown


async def test_beside_a_note_that_waits_for_a_setting_the_page_says_what_the_note_lacks_and_offers_no_other(tmp_path, monkeypatch):
    """The provider's key was taken away: Retry sends that note once there is one, and another would wait for it as well, also by another model."""
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        await planned(it, monkeypatch)
        KeyStore(it.hub.core.layout.provider_keys).remove(FAKE)
        await it.hub.settle()
        await another_model(it.hub)
        shown, page = said(await it.shown()), await it.client.get(it.page)
        assert it.sent == ["A"] and jobs.waits(latest(await it.notes()), {OutcomeCode.NOT_SET_UP})
    assert "The note job is blocked (not_set_up)" in shown and "The note was written without B.txt, which the session has now." in shown
    assert f"{it.page}/regenerate" not in page.text

