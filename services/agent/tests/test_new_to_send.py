"""#263: a lecture note and a classification of the Inbox go out again only for text no job that counts as having read
has read (lectures._unread), or because the user asked. Synthetic files and the fake provider; nothing leaves this
process."""

from datetime import timedelta
from types import SimpleNamespace

import pytest
from fake_provider import FakeProvider
from jpeg_files import camera_photo
from lecture_harness import LLM, admin_client, lecture_hub, new_id
from pdf_files import IMAGE, Page, pdf_bytes
from test_admin import ORIGIN
from test_approvals_admin import approve_waiting
from test_archive_extractor import zip_bytes
from test_cut_answers import NOTE_JSON
from test_inbox_producer import NOTICE, classified, classifying
from test_lecture_admin import HELD_BY_ITS_POLICY
from test_pages_read_again import another_model, confirm_sends
from test_which_note_stands import (
    DOWN, awaiting, done, failed, file_added, lecture, recorded_and_cancelled, reprocessed, retried, said, skipped, tightened, turned_away,
    written_again,
)

from campuslife_hub import jobs, lectures, mutations
from campuslife_hub.classify import CLASSIFY
from campuslife_hub.jobs import JobState
from campuslife_hub.lectures import EXTRACTION, LECTURE_NOTE, NOTE, OCR
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers import settings as provider_settings

FIRST, LAST = "2026-03-02T00:01:00.000Z", "2026-03-02T00:55:00.000Z"
BLANK_TEXT = b" \n \n"
SPOKEN_NOTHING = [(5_000, False)]


# What comes to a session and brings its note nothing to read.

async def _comes(it, data, name, mime="text/plain", *, created_at=LAST, **options):
    capture = await it.hub.document(it.session, data, name=name, mime=mime, created_at=created_at, **options)
    it.files["Z"] = capture["attachments"][0]


async def a_local_only_file(it):
    await _comes(it, b"kept here", "Z.txt", policy="local_only")


async def a_blocked_file(it):
    await _comes(it, b"blocked here", "Z.txt", policy="blocked")


async def a_file_no_reader_reads(it):
    await _comes(it, b"\x7fELF" + bytes(60), "Z.bin", "application/octet-stream")


async def a_broken_pdf(it):
    await _comes(it, b"%PDF-1.7 broken", "Z.pdf", "application/pdf")


async def an_empty_text(it):
    await _comes(it, BLANK_TEXT, "Z.txt")


async def a_photo_of_nothing(it):
    it.see = [""]
    it.files["Z"] = (await it.hub.photos(it.session, camera_photo()))["attachments"][0]


async def a_blank_scan(it):
    it.see = [""]
    await _comes(it, pdf_bytes([IMAGE]), "Z.pdf", "application/pdf")


async def the_same_bytes_earlier(it):
    """The order of the note's inputs changes: B is before A."""
    await it.hub.document(it.session, "B의 글".encode(), name="B.txt", mime="text/plain", created_at=FIRST)


async def the_same_bytes_later(it):
    await it.hub.document(it.session, "B의 글".encode(), name="B.txt", mime="text/plain", created_at=LAST)


async def another_model_and_a_local_only_file(it):
    await another_model(it.hub)
    await a_local_only_file(it)


async def a_file_tightened_and_a_local_only_file(it):
    await tightened(it)
    await a_local_only_file(it)


NOTHING_NEW = [
    a_local_only_file, a_blocked_file, a_file_no_reader_reads, a_broken_pdf, an_empty_text, a_photo_of_nothing, a_blank_scan,
    the_same_bytes_earlier, the_same_bytes_later, another_model_and_a_local_only_file, a_file_tightened_and_a_local_only_file,
]
OVER = [(done, comes) for comes in NOTHING_NEW] + [
    (state, comes) for state in (failed, skipped) for comes in (a_local_only_file, an_empty_text, the_same_bytes_earlier)]


@pytest.mark.parametrize("state, comes", OVER, ids=[f"{state.__name__}, {comes.__name__}" for state, comes in OVER])
async def test_what_brings_a_note_nothing_to_read_sends_no_other(tmp_path, monkeypatch, state, comes):
    """Nor does it ask for a send: a note that is over stays over, whichever way it ended."""
    async with lecture(tmp_path) as it:
        await state(it, monkeypatch)
        was, sent, it.writes = await it.current(), list(it.sent), NOTE_JSON
        await comes(it)
        await it.hub.settle(retries=3)
        assert it.sent == sent and await it.current() == was and await it.standing() == []


@pytest.mark.parametrize("asks, sends", [(file_added, "A B C"), (reprocessed, "A2 B"), (written_again, "A B")])
async def test_new_text_and_what_the_user_asks_for_go_once_by_the_model_set_now(tmp_path, monkeypatch, asks, sends):
    async with lecture(tmp_path) as it:
        await done(it, monkeypatch)
        it.sent.clear()
        await another_model(it.hub)
        await asks(it)
        await it.hub.settle(retries=3)
        assert it.sent == [sends + " by another model"] and await it.current() == sends


# What a note says it was written without.

async def test_a_note_that_waits_goes_as_it_was_asked_and_counts_what_is_left_out_as_it_goes(tmp_path, monkeypatch):
    """The Approvals page showed its model and its amount: what came since neither asks again nor changes them."""
    async with lecture(tmp_path) as it:
        await awaiting(it, monkeypatch)
        [asked] = await it.awaiting()
        await another_model(it.hub)
        for comes in (a_local_only_file, a_blocked_file, a_broken_pdf, an_empty_text):
            await comes(it)
            await it.hub.settle(retries=3)
        assert [job.id for job in await it.awaiting()] == [asked.id]
        await it.decide(asked)
        await it.hub.settle()
        assert it.sent == ["A B"] and await it.hub.left_out(asked) == (2, 1)


async def test_a_note_sent_without_a_file_the_user_turned_away_counts_only_what_no_note_could_read(tmp_path):
    """B is not among the counted: the session's note could read it, and the page says that this one did not."""
    async with lecture(tmp_path) as it:
        await turned_away(it, "skipped")
        await a_local_only_file(it)
        await it.hub.settle()
        await retried(it)
        await it.hub.settle(retries=2)
        assert it.sent == ["A"] and await it.hub.left_out((await it.hub.jobs(NOTE))[0]) == (1, 0)
        assert "The note was written without B.txt, which the session has now." in said(await it.shown())


async def test_a_note_for_a_model_on_this_computer_counts_out_nothing_it_read(tmp_path):
    """A model of the cloud is set as the note waits to be tried again: it could not take B, and this note did."""
    said_by = {"note": DOWN}

    def answer(capability, payload):
        if capability is Capability.GENERATE and said_by["note"] == DOWN:
            raise RuntimeError(DOWN)
        return NOTE_JSON

    async with lecture_hub(tmp_path, answer=answer, others=[FakeProvider(name="local", local=True, answer=answer)]) as hub:
        await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, Route("local", "fake-local-llm")))
        session = await hub.session()
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.document(session, "B의 글".encode(), name="B.txt", mime="text/plain", policy="local_only")
        await hub.settle()
        await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, LLM))
        said_by["note"] = NOTE_JSON
        await hub.settle(retries=1)
        [note] = await hub.jobs(NOTE)
        assert note.state is JobState.SUCCEEDED and hub.sent(Capability.GENERATE) == [] and await hub.left_out(note) == (0, 0)


# A session of which everything is read, and nothing of it is text.

async def an_empty_file(hub, session):
    await hub.document(session, BLANK_TEXT, name="empty.txt", mime="text/plain")


async def a_photo(hub, session):
    await hub.photos(session, camera_photo())


async def a_scan(hub, session):
    await hub.document(session, pdf_bytes([IMAGE]), name="scan.pdf")


async def a_page_of_white_space(hub, session):
    """Its text layer keeps it from being read off its image."""
    await hub.document(session, pdf_bytes([Page(text="  ")]), name="space.pdf")


async def an_archive(hub, session):
    """Of files the Hub does not read: their names say what it holds, not what it says."""
    await hub.document(session, zip_bytes([("A.bin", bytes(8))]), name="files.zip", mime="application/zip")


async def a_recording(hub, session):
    await hub.recording(session, segments=(SPOKEN_NOTHING,))


NO_TEXT = "No note is planned: every recording, photo and file the Hub could read has been read, and none holds any text to write a note from."


@pytest.mark.parametrize("comes", [an_empty_file, a_photo, a_scan, a_page_of_white_space, an_archive, a_recording])
async def test_a_session_that_holds_no_text_gets_no_note_and_the_page_says_so(tmp_path, comes):
    """It does not say that it waits for a recording, and offers no 다시 만들기, which could only fail. A page drawn
    while there was a note to make again gets the same answer."""
    async with lecture_hub(tmp_path, answer=lambda *asked: "") as hub, admin_client(hub) as client:
        session = await hub.session()
        await comes(hub, session)
        await hub.settle(retries=1)
        page = await client.get(f"/lectures/{session}")
        pressed = await client.post(f"/lectures/{session}/regenerate", headers=ORIGIN, data={"nonce": new_id()})
        await hub.settle()
        assert await hub.jobs(NOTE) == [] and hub.sent(Capability.GENERATE) == []
    assert NO_TEXT in page.text and "/regenerate" not in page.text and "once every recording" not in page.text
    assert pressed.status_code == 409 and "none of its recordings, photos and files holds any text" in pressed.text


async def test_a_note_whose_files_hold_no_text_any_more_is_kept_and_offers_no_other(tmp_path):
    see = ["칠판의 글", ""]

    def answer(capability, payload):
        return see.pop(0) if capability is Capability.SEE else NOTE_JSON

    async with lecture_hub(tmp_path, answer=answer) as hub, admin_client(hub) as client:
        session = await hub.session()
        capture = await hub.photos(session, camera_photo())
        await hub.settle()
        assert (await client.post(f"/captures/{capture['id']}/reprocess", headers=ORIGIN)).status_code == 303
        await hub.settle(retries=1)
        page = await client.get(f"/lectures/{session}")
        assert len(hub.sent(Capability.GENERATE)) == 1 and len(await hub.artifacts(LECTURE_NOTE)) == 1
    assert "Fork into a Note" in page.text and NO_TEXT in page.text and "/regenerate" not in page.text


async def test_a_note_to_be_tried_again_is_shown_though_its_files_hold_no_text_any_more(tmp_path):
    see = ["칠판의 글", ""]

    def answer(capability, payload):
        if capability is Capability.GENERATE:
            raise RuntimeError(DOWN)
        return see.pop(0)

    async with lecture_hub(tmp_path, answer=answer) as hub, admin_client(hub) as client:
        session = await hub.session()
        capture = await hub.photos(session, camera_photo())
        await hub.settle()
        await _reprocess(client, capture)
        await hub.settle()
        page = await client.get(f"/lectures/{session}")
        assert see == [] and [job.state for job in await hub.jobs(NOTE)] == [JobState.RETRY_WAIT]
    assert "its job is retry_wait" in page.text and NO_TEXT not in page.text


async def test_text_a_policy_holds_back_is_told_beside_a_photo_that_holds_none(tmp_path):
    async with lecture_hub(tmp_path, answer=lambda *asked: "") as hub, admin_client(hub) as client:
        session = await hub.session()
        await hub.photos(session, camera_photo())
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain", policy="local_only")
        await hub.settle()
        page = await client.get(f"/lectures/{session}")
    assert HELD_BY_ITS_POLICY in page.text and NO_TEXT not in page.text


async def test_an_artifact_whose_body_the_hub_lost_is_not_taken_for_one_without_text(tmp_path):
    """The note that reads it then fails and says so, rather than being written without it."""
    async with lecture_hub(tmp_path) as hub:
        assert lectures.holds_text(hub.core.blobs, {"content_blob": "0" * 64})


# The Inbox's classifications.

async def _reprocess(client, capture):
    assert (await client.post(f"/captures/{capture['id']}/reprocess", headers=ORIGIN)).status_code == 303


async def taken_out_of_a_lecture(hub, client):
    session = await hub.session()
    capture = await hub.document(session, NOTICE, name="notice.txt", mime="text/plain")
    await hub.settle()
    [taken] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "delete", "entity": "relation",
                                                    "id": f"attachment:{capture['attachments'][0]['id']}|about|item:{session}"}], hub.core.hub_device)
    assert taken["result"] == "applied"
    return capture


async def stopped_as_it_was_recorded(hub, client):
    """Its reading is cancelled once its result is recorded, so nothing classified it."""
    capture = await hub.unfiled(NOTICE)
    it = SimpleNamespace(hub=hub, client=client, files={"B": capture["attachments"][0]})

    async def came(_):
        pass

    stopped = await recorded_and_cancelled(it, pytest.MonkeyPatch(), came, "extract.text")
    await hub.settle(retries=1)
    assert stopped.state is JobState.SUCCEEDED and classified(hub) == []
    return capture


async def classified_and_another_model_set(hub, client):
    capture = await hub.unfiled(NOTICE)
    await hub.settle()
    await another_model(hub)
    return capture


@pytest.mark.parametrize("before", [taken_out_of_a_lecture, stopped_as_it_was_recorded, classified_and_another_model_set])
async def test_a_reprocess_classifies_a_file_once_when_it_is_read_again(tmp_path, before):
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub, admin_client(hub) as client:
        capture = await before(hub, client)
        sent = len(classified(hub))
        await _reprocess(client, capture)
        await hub.settle(retries=1)
        assert len(classified(hub)) == sent + 1
        *_, last = await hub.artifacts(EXTRACTION)
        *_, job = await hub.jobs(CLASSIFY)
        assert job.params["extraction"] == last["id"]


@pytest.mark.parametrize("before", [taken_out_of_a_lecture, stopped_as_it_was_recorded, classified_and_another_model_set])
async def test_cancelling_a_reprocess_classifies_nothing(tmp_path, before):
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub, admin_client(hub) as client:
        capture = await before(hub, client)
        sent = classified(hub)
        await _reprocess(client, capture)
        while not (reading := [job for job in await hub.jobs("identify") if job.state is JobState.PENDING]):
            assert await hub.runner.run_one() is not None
        assert (await client.post(f"/jobs/{reading[0].id}/cancel", headers=ORIGIN)).status_code == 303
        await hub.settle(retries=1)
        assert classified(hub) == sent


async def test_a_file_shared_again_after_the_model_changed_is_not_classified_again(tmp_path):
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub, admin_client(hub) as client:
        await classified_and_another_model_set(hub, client)
        await hub.unfiled(NOTICE)
        await hub.settle(retries=1)
        assert len(classified(hub)) == 1


def seeing(see):
    """classifying(), and what see says of a page: that the provider is DOWN, or its text."""
    other = classifying()

    def answer(capability, payload):
        if capability is Capability.SEE:
            if see["says"] == DOWN:
                raise RuntimeError(DOWN)
            return see["says"]
        return other(capability, payload)

    return answer


async def test_pages_that_turn_out_blank_do_not_have_the_text_classified_again(tmp_path):
    """The reading of its scanned page failed, so its text layer was classified; the Retry finds the page blank."""
    see = {"says": DOWN}
    async with lecture_hub(tmp_path, answer=seeing(see), inbox=True) as hub, admin_client(hub) as client:
        await hub.unfiled(pdf_bytes([Page(text="모집 안내"), IMAGE]), name="poster.pdf", mime="application/pdf")
        await hub.settle(retries=5)
        [reading] = await hub.jobs(OCR)
        assert reading.state is JobState.FAILED and len(classified(hub)) == 1
        see["says"] = ""
        assert (await client.post(f"/jobs/{reading.id}/retry", headers=ORIGIN)).status_code == 303
        await hub.settle(retries=1)
        [reading] = await hub.jobs(OCR)
        assert reading.state is JobState.SUCCEEDED and len(classified(hub)) == 1


async def test_a_classification_that_waits_sends_nothing_once_a_page_it_lacks_was_read_and_classified(tmp_path):
    see = {"says": DOWN}
    async with lecture_hub(tmp_path, answer=seeing(see), inbox=True) as hub, admin_client(hub) as client:
        await hub.unfiled(pdf_bytes([Page(text="모집 안내"), IMAGE]), name="poster.pdf", mime="application/pdf")
        while not await hub.jobs(CLASSIFY):
            if await hub.runner.run_one() is None:
                hub.clock.ahead += timedelta(hours=2)
        await confirm_sends(hub)
        await hub.settle()
        [reading], [waits] = await hub.jobs(OCR), await hub.jobs(CLASSIFY)
        assert reading.state is JobState.FAILED and jobs.awaiting_approval(waits)
        see["says"] = "포스터의 글"
        await confirm_sends(hub, False)
        assert (await client.post(f"/jobs/{reading.id}/retry", headers=ORIGIN)).status_code == 303
        await hub.settle(retries=1)
        await approve_waiting(hub, client, CLASSIFY)
        [first, _] = await hub.jobs(CLASSIFY)
        assert first.state is JobState.FAILED and "not the current reading" in first.error and len(classified(hub)) == 1


async def test_a_scans_classification_that_waits_sends_nothing_once_the_one_its_reprocess_brought_went(tmp_path):
    """Its new extraction holds no text either, and the page read off it is the same: the two read the same text."""
    async with lecture_hub(tmp_path, answer=seeing({"says": "포스터의 글"}), inbox=True) as hub, admin_client(hub) as client:
        capture = await hub.unfiled(pdf_bytes([IMAGE]), name="scan.pdf", mime="application/pdf")
        while not await hub.jobs(CLASSIFY):
            assert await hub.runner.run_one() is not None
        await confirm_sends(hub)
        await hub.settle()
        [waits] = await hub.jobs(CLASSIFY)
        assert jobs.awaiting_approval(waits)
        await confirm_sends(hub, False)
        await _reprocess(client, capture)
        await hub.settle(retries=1)
        await approve_waiting(hub, client, CLASSIFY)
        [first, second] = await hub.jobs(CLASSIFY)
        assert (first.id, first.state, second.state) == (waits.id, JobState.FAILED, JobState.SUCCEEDED) and len(classified(hub)) == 1
