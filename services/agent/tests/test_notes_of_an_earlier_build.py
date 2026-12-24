"""#263: the lecture notes and the classification an earlier build left, on a Hub that is upgraded. Their params counted
what was left out and named what holds no text, so planning computes another job_key now: nothing goes out by itself for
that, and nothing that waited is lost. fixtures/hub_459986d1.zip is the root leave() makes when it runs on the code of
459986d1, without its lock and key; the same is asked of the root it makes on this one. Synthetic files and the fake
provider."""

import zipfile
from contextlib import asynccontextmanager
from pathlib import Path

import pytest
from jpeg_files import APP0, DHT, DQT, SCAN, SOF0, jpeg
from lecture_harness import admin_client, form_of, lecture_hub
from pdf_files import IMAGE, Page, pdf_bytes
from test_admin import ORIGIN
from test_cut_answers import NOTE_JSON
from test_new_to_send import FIRST, LAST
from test_new_to_send import NO_TEXT as SAID_OF_NO_TEXT
from test_pages_read_again import confirm_sends, patched

from campuslife_hub import jobs, lectures
from campuslife_hub.classify import CLASSIFY
from campuslife_hub.jobs import JobState
from campuslife_hub.lectures import LECTURE_NOTE, NOTE
from campuslife_hub.providers import Capability

LEFT = Path(__file__).parent / "fixtures" / "hub_459986d1.zip"
WRITTEN, WAITS, HELD, FAILED, UNSENT, REWRITTEN, SKIPPED, NO_TEXT = STATES = (
    "written", "waits for approval", "held by its policy", "sent and failed", "failed before it was sent", "failed at first",
    "skipped", "nothing holds text")
POSTER = pdf_bytes([Page(text="모집 안내"), IMAGE])


async def notes_of(hub, session):
    return [job for job in await hub.jobs(NOTE) if job.subject_ref == f"item:{session}"]


async def leave(hub, client, monkeypatch, says):
    """A session for each of STATES, titled so, says answering for the note's model. But for the last, each holds a
    text, A.txt, a photo in which nothing is seen and a file only this computer may read; the last a blank scan. And in
    the Inbox a PDF, POSTER, of a page of text and a scanned one in which nothing is seen, whose classification waits for
    the user's approval."""
    course = await hub.course()
    for number, state in enumerate(STATES):
        session, says["note"] = await hub.session(course, title=state, date=f"2026-03-{number + 2:02d}"), NOTE_JSON
        if state == NO_TEXT:
            await hub.document(session, pdf_bytes([IMAGE]), name="scan.pdf")
            await hub.settle()
            continue
        text = await hub.document(session, f"{state}: A".encode(), name="A.txt", mime="text/plain", created_at=FIRST)
        photo = jpeg(APP0, DQT, SOF0, DHT, scan=SCAN + bytes([number]))
        if state != REWRITTEN:
            await hub.photos(session, photo)
        await hub.document(session, f"{state}: kept".encode(), name="kept.txt", mime="text/plain", created_at=LAST, policy="local_only")
        while not await notes_of(hub, session):
            assert await hub.runner.run_one() is not None
        if state in (WAITS, SKIPPED):
            await confirm_sends(hub)
        elif state == HELD:
            await patched(hub, text["attachments"][0]["id"], "cloud_allowed", "local_only")
        elif state == FAILED:
            says["note"] = "not JSON"
        with monkeypatch.context() as patch:
            if state in (UNSENT, REWRITTEN):
                patch.setattr(lectures, "NOTE_PROMPT_CHARS", 1)
            await hub.settle()
        if state == REWRITTEN:
            await hub.photos(session, photo)
            await hub.settle()
        if state == SKIPPED:
            [note] = await notes_of(hub, session)
            await press(client, "/approvals", f"/approvals/{note.id}/skip")
            await hub.settle()
        await confirm_sends(hub, False)
    await hub.unfiled(POSTER, name="poster.pdf", mime="application/pdf")
    while not await hub.jobs(CLASSIFY):
        assert await hub.runner.run_one() is not None
    await confirm_sends(hub)
    await hub.settle()
    await confirm_sends(hub, False)


async def press(client, page, action):
    assert (await client.post(action, headers=ORIGIN, data=form_of(await client.get(page), action))).status_code == 303


class Upgraded:
    """The Hub that was left, open under this build: its sessions by the state of their note."""

    def __init__(self, hub, client, sessions):
        self.hub, self.client, self.sessions = hub, client, sessions

    async def sent(self) -> dict[str, int]:
        """The notes sent since the upgrade, by session."""
        told = [next(state for state in STATES if f"{state}: A" in payload.text) for payload in self.hub.sent(Capability.GENERATE) if "모집 안내" not in payload.text]
        return {state: told.count(state) for state in STATES if state in told}

    async def left_out(self, state) -> tuple[int, int]:
        return await self.hub.left_out((await notes_of(self.hub, self.sessions[state]))[-1])

    def page(self, state) -> str:
        return f"/lectures/{self.sessions[state]}"


pytestmark = pytest.mark.parametrize("left_by", ["459986d1", "this build"])


@asynccontextmanager
async def upgraded(tmp_path, monkeypatch, left_by):
    says = {"note": NOTE_JSON}

    def answer(capability, payload):
        return "" if capability is Capability.SEE else says["note"]

    if left_by == "this build":
        async with lecture_hub(tmp_path, answer=answer, inbox=True) as hub, admin_client(hub) as client:
            await leave(hub, client, monkeypatch, says)
    else:
        with zipfile.ZipFile(LEFT) as left:
            left.extractall(tmp_path / "root")
    says["note"] = NOTE_JSON
    async with lecture_hub(tmp_path, answer=answer, inbox=True) as hub, admin_client(hub) as client:
        yield Upgraded(hub, client, {item["title"]: item["id"] for item in await hub.items() if item["kind"] == "lecture_session"})


async def test_starting_the_new_build_sends_and_ends_nothing(tmp_path, monkeypatch, left_by):
    async with upgraded(tmp_path, monkeypatch, left_by) as it:
        before = [(job.id, job.state, job.error) for job in await it.hub.jobs()]
        await it.hub.start()
        await it.hub.settle(retries=2)
        assert await it.sent() == {} and [(job.id, job.state, job.error) for job in await it.hub.jobs()] == before


async def test_a_file_that_brings_no_text_sends_only_the_note_that_never_went(tmp_path, monkeypatch, left_by):
    """The note that waits still waits, as the job the user was shown."""
    async with upgraded(tmp_path, monkeypatch, left_by) as it:
        hub = it.hub
        [waits] = [job for job in await hub.jobs(NOTE) if jobs.awaiting_approval(job)]
        for session in it.sessions.values():
            await hub.document(session, f"kept too, {session}".encode(), name="Z.txt", mime="text/plain", policy="local_only")
        await hub.settle(retries=2)
        assert await it.sent() == {UNSENT: 1} and await it.left_out(UNSENT) == (2, 0)
        assert [job.id for job in await hub.jobs(NOTE) if jobs.awaiting_approval(job)] == [waits.id]
        await press(it.client, "/approvals", f"/approvals/{waits.id}")
        await hub.settle(retries=2)
        assert await it.sent() == {UNSENT: 1, WAITS: 1} and await it.left_out(WAITS) == (2, 0)


async def test_a_photo_of_nothing_read_again_to_nothing_leaves_the_note_that_waits(tmp_path, monkeypatch, left_by):
    """The one the earlier build left names the photo's first reading, which held no text to replace."""
    async with upgraded(tmp_path, monkeypatch, left_by) as it:
        hub = it.hub
        [waits] = [job for job in await hub.jobs(NOTE) if jobs.awaiting_approval(job)]
        inputs = await hub.core.db.read(lambda snap: lectures.session_inputs(snap, it.sessions[WAITS]))
        [photo] = [each for each in inputs if each.attachment["role"] == "photo"]
        assert (await it.client.post(f"/captures/{photo.capture['id']}/reprocess", headers=ORIGIN)).status_code == 303
        await hub.settle(retries=2)
        assert len([each for each in await hub.artifacts(lectures.IMAGE_DESCRIPTION) if each["subject_ref"] == f"blob:{photo.sha256}"]) == 2
        assert [job.id for job in await hub.jobs(NOTE) if jobs.awaiting_approval(job)] == [waits.id]


async def test_new_text_has_each_note_written_once(tmp_path, monkeypatch, left_by):
    async with upgraded(tmp_path, monkeypatch, left_by) as it:
        hub = it.hub
        for session in it.sessions.values():
            await hub.document(session, f"new, {session}".encode(), name="C.txt", mime="text/plain")
        await hub.settle(retries=2)
        sent = [payload.text for payload in hub.sent(Capability.GENERATE)]
        assert len(sent) == len(set(sent)) == len(STATES) and all("(file C.txt)" in text for text in sent)
        assert not any(jobs.awaiting_approval(job) for job in await hub.jobs(NOTE))


async def test_making_each_note_again_sends_it_once(tmp_path, monkeypatch, left_by):
    """Not beside the note that waits, nor where nothing may go or nothing holds text."""
    async with upgraded(tmp_path, monkeypatch, left_by) as it:
        for state in STATES:
            action = f"{it.page(state)}/regenerate"
            page = await it.client.get(it.page(state))
            if action in page.text:
                await it.client.post(action, headers=ORIGIN, data=form_of(page, action))
        await it.hub.settle(retries=2)
        assert await it.sent() == dict.fromkeys((WRITTEN, FAILED, UNSENT, REWRITTEN, SKIPPED), 1)


async def test_allowing_the_file_its_policy_held_sends_the_note_once_and_ends_the_one_that_was_held(tmp_path, monkeypatch, left_by):
    """The photo in which nothing is seen is no reason to keep it: there is nothing to allow of it."""
    async with upgraded(tmp_path, monkeypatch, left_by) as it:
        hub, page = it.hub, it.page(HELD)
        await press(it.client, page, f"{page}/allow-cloud")
        await hub.settle(retries=2)
        notes = await notes_of(hub, it.sessions[HELD])
        assert await it.sent() == {HELD: 1} and notes[-1].state is JobState.SUCCEEDED
        assert notes[0] == notes[-1] or jobs.is_superseded(notes[0])


async def test_running_a_failed_note_again_after_another_was_written_of_its_text_sends_nothing(tmp_path, monkeypatch, left_by):
    async with upgraded(tmp_path, monkeypatch, left_by) as it:
        hub, page = it.hub, it.page(UNSENT)
        [failed] = await notes_of(hub, it.sessions[UNSENT])
        await press(it.client, page, f"{page}/regenerate")
        await hub.settle(retries=2)
        assert await it.sent() == {UNSENT: 1}
        assert (await it.client.post(f"/jobs/{failed.id}/retry", headers=ORIGIN)).status_code == 303
        await hub.settle(retries=2)
        assert await it.sent() == {UNSENT: 1}


async def test_running_a_failed_note_again_that_the_earlier_build_wrote_another_after_sends_nothing(tmp_path, monkeypatch, left_by):
    """The one it wrote names the photo too. This build runs the failed one itself as the photo comes."""
    async with upgraded(tmp_path, monkeypatch, left_by) as it:
        *failed, written = await notes_of(it.hub, it.sessions[REWRITTEN])
        assert written.state is JobState.SUCCEEDED and len(failed) == (left_by != "this build")
        for note in failed:
            assert (await it.client.post(f"/jobs/{note.id}/retry", headers=ORIGIN)).status_code == 303
        await it.hub.settle(retries=2)
        assert await it.sent() == {}


async def test_a_failed_note_that_fails_again_before_it_is_sent_has_no_other_written(tmp_path, monkeypatch, left_by):
    async with upgraded(tmp_path, monkeypatch, left_by) as it:
        [failed] = await notes_of(it.hub, it.sessions[UNSENT])
        monkeypatch.setattr(lectures, "NOTE_PROMPT_CHARS", 1)
        assert (await it.client.post(f"/jobs/{failed.id}/retry", headers=ORIGIN)).status_code == 303
        await it.hub.settle(retries=2)
        [note] = await notes_of(it.hub, it.sessions[UNSENT])
        assert (note.id, note.state) == (failed.id, JobState.FAILED) and note.updated_at > failed.updated_at and await it.sent() == {}


async def test_a_session_without_text_says_so_beside_the_note_that_failed_for_it_and_offers_no_other(tmp_path, monkeypatch, left_by):
    """The earlier build planned that note, and this one plans none."""
    async with upgraded(tmp_path, monkeypatch, left_by) as it:
        page = (await it.client.get(it.page(NO_TEXT))).text
        assert SAID_OF_NO_TEXT in page and "/regenerate" not in page
        assert ("The last note job failed" in page) == (left_by != "this build")


async def test_a_photo_in_which_nothing_was_ever_seen_is_not_told_as_one_that_held_text(tmp_path, monkeypatch, left_by):
    """The earlier build named it among what the note reads."""
    async with upgraded(tmp_path, monkeypatch, left_by) as it:
        page = (await it.client.get(it.page(WRITTEN))).text
        assert "Fork into a Note" in page and "that a later one replaced" not in page


async def test_a_classification_that_waits_goes_once_it_is_approved_and_once_in_all(tmp_path, monkeypatch, left_by):
    """An earlier build named the pages in which nothing was seen among what it reads."""
    async with upgraded(tmp_path, monkeypatch, left_by) as it:
        hub = it.hub
        [waits] = await hub.jobs(CLASSIFY)
        await hub.unfiled(POSTER, name="again.pdf", mime="application/pdf")
        await hub.settle(retries=2)
        assert jobs.awaiting_approval(waits) and [job.id for job in await hub.jobs(CLASSIFY)] == [waits.id]
        await press(it.client, "/approvals", f"/approvals/{waits.id}")
        await hub.unfiled(POSTER, name="and again.pdf", mime="application/pdf")
        await hub.settle(retries=2)
        [done] = await hub.jobs(CLASSIFY)
        assert done.state is JobState.SUCCEEDED and [payload.text.count("모집 안내") for payload in hub.sent(Capability.GENERATE)] == [1]
