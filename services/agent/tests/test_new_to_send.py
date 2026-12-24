"""#263: a lecture note and a classification of the Inbox go out again only for text no job that counts as having read
has read (lectures._unread), or because the user asked. Synthetic files and the fake provider; nothing leaves this
process."""

import re
from contextlib import asynccontextmanager
from datetime import timedelta
from decimal import Decimal
from types import SimpleNamespace

import pytest
from fake_provider import FAKE, KEY, FakeProvider, set_up
from jpeg_files import APP0, DHT, DQT, SCAN, SOF0, camera_photo, jpeg
from lecture_harness import LLM, SEGMENT_1, admin_client, form_of, lecture_hub, new_id
from pdf_files import IMAGE, Page, pdf_bytes
from test_admin import ORIGIN
from test_approvals_admin import approve_waiting
from test_archive_extractor import zip_bytes
from test_cut_answers import NOTE_JSON, read_again, reader
from test_inbox_producer import NOTICE, classified, classifying
from test_lecture_admin import HELD_BY_ITS_POLICY
from test_pages_read_again import REFUSED, another_model, confirm_sends, decide, patched
from test_which_note_stands import (
    DOWN, NOT_JSON, allowed, approved, awaiting, done, failed, failed_unsent, file_added, held_by_a_file, lecture, linked_again, photo_put_in_later,
    planned, purged, recorded_and_cancelled, reprocessed, restarted, retried, retrying, said, skipped, tightened, turned_away, unlinked, written_again,
)

from campuslife_hub import jobs, lectures, mutations, purge
from campuslife_hub.classify import CLASSIFICATION, CLASSIFY
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import EXTRACTION, IMAGE_DESCRIPTION, LECTURE_NOTE, NOTE, OCR, OCR_TEXT, SEE, TRANSCRIPT
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.providers.keys import KeyStore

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


async def pressed_again(hub, client, session):
    again = f"/lectures/{session}/regenerate"
    assert (await client.post(again, headers=ORIGIN, data=form_of(await client.get(f"/lectures/{session}"), again))).status_code == 303


# What a note says it was written without.

async def over_the_budget(it, monkeypatch):
    await planned(it, monkeypatch)
    await it.hub.core.db.write(lambda tx: provider_settings.set_budget(tx, monthly_usd=Decimal(0), job_cap_usd=None))
    await it.hub.settle()


async def planned_and_put_off(it, monkeypatch):
    """Queued, behind what else the Hub has to run."""
    await planned(it, monkeypatch)
    await _put_off(it)


async def _put_off(it, job_type=NOTE):
    later = f"{it.hub.clock() + timedelta(hours=1):%Y-%m-%dT%H:%M:%S.000Z}"
    await it.hub.core.db.write(lambda tx: tx.execute("UPDATE processing_jobs SET next_attempt_at = ? WHERE job_type = ? AND state = 'pending'", (later, job_type)))


async def without_a_key(it, monkeypatch):
    await planned(it, monkeypatch)
    KeyStore(it.hub.core.layout.provider_keys).remove(FAKE)
    await it.hub.settle()


async def the_provider_answers(it):
    it.writes = NOTE_JSON
    await it.hub.settle(retries=1)


async def a_key_is_stored(it):
    it.hub.store_key()
    await retried(it)


WAITS = [
    (awaiting, approved, ["A B"]), (over_the_budget, approved, ["A B"]), (retrying, the_provider_answers, ["A B"]),
    (without_a_key, a_key_is_stored, ["A B by another model"]),
]


@pytest.mark.parametrize("state, goes, sent", WAITS, ids=[state.__name__ for state, *_ in WAITS])
async def test_a_note_that_waits_goes_once_and_counts_what_is_left_out_as_it_goes(tmp_path, monkeypatch, state, goes, sent):
    """It goes by the model the Approvals page showed, and what came since neither asks again nor changes it. One that
    waits for its provider to be set up has sent nothing and shown nothing: it goes by the model set now."""
    async with lecture(tmp_path) as it:
        await state(it, monkeypatch)
        it.sent.clear()
        await another_model(it.hub)
        for comes in (a_local_only_file, a_blocked_file, a_broken_pdf, an_empty_text):
            await comes(it)
            await it.hub.settle()
        [waits] = [job for job in await it.notes() if job.state in lectures.WRITING]
        assert it.sent == [] and len(await it.notes()) == (2 if state is without_a_key else 1)
        await goes(it)
        await it.hub.settle(retries=1)
        assert it.sent == sent and await it.hub.left_out(waits) == (2, 1)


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


async def put_in_the_trash(hub, session):
    [put] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "delete", "entity": "item", "id": session}], hub.core.hub_device)
    assert put["result"] == "applied"


async def test_a_note_counts_what_it_was_written_without_though_its_session_is_in_the_trash(tmp_path):
    """The session was put there after 다시 만들기 was pressed, and comes back out."""
    async with lecture_hub(tmp_path) as hub, admin_client(hub) as client:
        session = await hub.session()
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.document(session, b"kept here", name="L.txt", mime="text/plain", policy="local_only")
        await hub.document(session, b"%PDF-1.7 broken", name="Z.pdf")
        await hub.settle()
        await pressed_again(hub, client, session)
        await put_in_the_trash(hub, session)
        await hub.settle()
        assert [await hub.left_out(note) for note in await hub.jobs(NOTE)] == [(1, 1), (1, 1)]


async def test_a_file_read_since_its_session_was_put_in_the_trash_gets_no_note(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await put_in_the_trash(hub, session)
        await hub.settle()
        assert len(await hub.artifacts(EXTRACTION)) == 1 and await hub.jobs(NOTE) == []


# The pages a model gave no text for.

async def _cut(hub, artifact_type):
    """The inputs_cut of each Artifact of the type."""
    return [sum(warning["payload"]["count"] for warning in (await hub.body(each)).get("warnings", []) if warning["code"] == "inputs_cut")
            for each in await hub.artifacts(artifact_type)]


@pytest.mark.parametrize("where, made", [("lecture", LECTURE_NOTE), ("inbox", CLASSIFICATION)])
async def test_the_pages_left_unread_are_counted_though_the_others_of_their_reading_are_blank(tmp_path, where, made):
    """The reading holds no text, so it is no input; what is written of the page of text still says what it lacks."""
    data = pdf_bytes([Page(text="강의의 글"), IMAGE, IMAGE, IMAGE])
    async with lecture_hub(tmp_path, answer=reader("", REFUSED, REFUSED), inbox=True) as hub:
        if where == "lecture":
            await hub.document(await hub.session(), data)
        else:
            await hub.unfiled(data, name="notice.pdf", mime="application/pdf")
        await hub.settle(retries=1)
        assert await _cut(hub, made) == [2]


async def test_a_page_of_a_file_read_twice_is_counted_once(tmp_path):
    """The third page of the first reading was refused. In the second, which can come between the turn of the first
    one's note and its send, the first page is blank and the others were refused: what is written from the first says
    what the first left unread, and what is written of neither what the second did."""
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", "둘째 쪽", REFUSED, "", REFUSED, REFUSED)) as hub, admin_client(hub) as client:
        scan = await hub.document(await hub.session(), pdf_bytes([IMAGE] * 3), name="scan.pdf")
        await hub.settle()
        [first] = await hub.artifacts(OCR_TEXT)
        await _reprocess(client, scan)
        await hub.settle()
        assert len(await hub.artifacts(OCR_TEXT)) == 2 and await _cut(hub, LECTURE_NOTE) == [1]
        file = [scan["attachments"][0]["blob_sha256"]]
        assert await hub.core.db.read(lambda snap: [lectures.left_unread(snap, hub.core.blobs, file, read) for read in ([first], [])]) == [1, 2]


async def test_a_page_found_blank_since_is_not_counted(tmp_path):
    """The page of a scan that holds no text was refused, and is blank when it is read again."""
    async with lecture_hub(tmp_path, answer=reader("", REFUSED, "")) as hub, admin_client(hub) as client:
        session = await hub.session()
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.document(session, pdf_bytes([IMAGE] * 2), name="scan.pdf")
        await hub.settle()
        page = await client.get(f"/lectures/{session}")
        await read_again(client, page)
        await hub.settle()
        assert await _cut(hub, LECTURE_NOTE) == [1]
        await pressed_again(hub, client, session)
        await hub.settle()
        assert await _cut(hub, LECTURE_NOTE) == [1, 0]


async def test_a_file_its_policy_leaves_out_is_counted_as_one_and_not_by_its_pages(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("", REFUSED)) as hub, admin_client(hub) as client:
        session = await hub.session()
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        scan = await hub.document(session, pdf_bytes([IMAGE] * 2), name="scan.pdf")
        await hub.settle()
        await patched(hub, scan["attachments"][0]["id"], "cloud_allowed", "local_only")
        await pressed_again(hub, client, session)
        await hub.settle()
        assert await _cut(hub, LECTURE_NOTE) == [1, 0]
        assert [await hub.left_out(note) for note in await hub.jobs(NOTE)] == [(0, 0), (1, 0)]


async def test_the_pages_of_a_file_with_text_the_user_turned_away_are_not_counted(tmp_path):
    """The page says the note was written without the file, which another note may read."""
    reads, written = reader("첫 쪽", REFUSED), ["not JSON", NOTE_JSON]

    def answer(capability, payload):
        return written.pop(0) if capability is Capability.GENERATE else reads(capability, payload)

    async with lecture_hub(tmp_path, answer=answer) as hub, admin_client(hub) as client:
        session = await hub.session()
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
        await confirm_sends(hub)
        await hub.document(session, pdf_bytes([IMAGE] * 2), name="scan.pdf")
        await hub.settle()
        [reading] = await hub.jobs(OCR)
        await decide(hub, client, reading)
        [narrow, wide] = await hub.jobs(NOTE)
        await decide(hub, client, wide, "/skip")
        await confirm_sends(hub, False)
        assert (await client.post(f"/jobs/{narrow.id}/retry", headers=ORIGIN)).status_code == 303
        await hub.settle()
        assert written == [] and await _cut(hub, LECTURE_NOTE) == [0]
        assert "without scan.pdf, which the session has now" in words(await client.get(f"/lectures/{session}"))


@pytest.mark.parametrize("where", ["lecture", "inbox"])
async def test_a_page_of_white_space_beside_one_of_text_is_not_sent(tmp_path, where):
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub:
        data = pdf_bytes([Page(text="첫 쪽의 글"), Page(text="  ")])
        if where == "lecture":
            await hub.document(await hub.session(), data)
        else:
            await hub.unfiled(data, name="notice.pdf", mime="application/pdf")
        await hub.settle()
        [prompt] = hub.sent(Capability.GENERATE)
    assert prompt.text.count("[B:") == 1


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


async def test_a_session_without_text_does_not_say_all_was_read_when_pages_were_not(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("", REFUSED, REFUSED)) as hub, admin_client(hub) as client:
        session = await hub.session()
        await hub.document(session, pdf_bytes([IMAGE] * 3), name="scan.pdf")
        await hub.settle()
        page = await client.get(f"/lectures/{session}")
        pressed = await client.post(f"/lectures/{session}/regenerate", headers=ORIGIN, data={"nonce": new_id()})
    assert NO_TEXT not in page.text and "/read-pages" in page.text and "/regenerate" not in page.text
    assert ("2 scanned pages were not read, as Pages not read below says. 못 읽은 쪽만 다시 읽기 there has 2 read, which costs.") in page.text
    assert pressed.status_code == 409 and "2 scanned pages were not read" in pressed.text


async def test_a_session_without_text_names_no_button_for_pages_no_reading_takes(tmp_path, monkeypatch):
    monkeypatch.setattr(lectures, "OCR_MAX_PAGES", 1)
    async with lecture_hub(tmp_path, answer=lambda *asked: "") as hub, admin_client(hub) as client:
        session = await hub.session()
        await hub.document(session, pdf_bytes([IMAGE] * 2), name="scan.pdf")
        await hub.settle()
        page = await client.get(f"/lectures/{session}")
        pressed = await client.post(f"/lectures/{session}/regenerate", headers=ORIGIN, data={"nonce": new_id()})
    assert NO_TEXT not in page.text and "1 scanned page was not read, as Pages not read below says." in page.text
    assert "못 읽은 쪽만 다시 읽기" not in page.text
    assert pressed.status_code == 409 and "1 scanned page was not read" in pressed.text


REPLACED = "The note was written from a reading of a photo that a later one replaced, and the later one holds no text"


def words(page):
    """What the page says, without its links."""
    return re.sub(r"<[^>]+>", "", page.text)


async def test_beside_a_note_of_a_photo_that_holds_no_text_any_more_the_page_says_so(tmp_path):
    """A.txt still holds some, so 다시 만들기 is there."""
    async with lecture_hub(tmp_path, answer=reader("칠판의 글", "")) as hub, admin_client(hub) as client:
        session = await hub.session()
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        capture = await hub.photos(session, camera_photo())
        await hub.settle()
        before = await client.get(f"/lectures/{session}")
        await _reprocess(client, capture)
        await hub.settle()
        page = await client.get(f"/lectures/{session}")
        assert len(hub.sent(Capability.GENERATE)) == 1
        await pressed_again(hub, client, session)
        await hub.settle()
        after = await client.get(f"/lectures/{session}")
    assert f"{REPLACED}." in words(page) and REPLACED not in words(before) + words(after)


async def test_photos_that_hold_no_text_any_more_are_told_by_their_number(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("칠판의 글", "화면의 글", "", "")) as hub, admin_client(hub) as client:
        session = await hub.session()
        capture = await hub.photos(session, camera_photo(), jpeg(APP0, DQT, SOF0, DHT, scan=SCAN + b"2"))
        await hub.settle()
        await _reprocess(client, capture)
        await hub.settle()
        page = await client.get(f"/lectures/{session}")
    assert "The note was written from readings of 2 photos that later ones replaced, and the later ones hold no text, so" in words(page)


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
    assert f"{REPLACED}, so there is nothing to write a new note from." in words(page)


async def test_a_note_to_be_tried_again_is_shown_though_nothing_left_in_its_session_holds_text(tmp_path):
    """Its file was moved out of the session, which leaves a photo of nothing."""
    def answer(capability, payload):
        if capability is Capability.GENERATE:
            raise RuntimeError(DOWN)
        return ""

    async with lecture_hub(tmp_path, answer=answer) as hub, admin_client(hub) as client:
        session = await hub.session()
        await hub.photos(session, camera_photo())
        text = await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
        [moved] = await mutations.apply(hub.core.db, [{
            "mutation_id": new_id(), "op": "delete", "entity": "relation", "id": f"attachment:{text['attachments'][0]['id']}|about|item:{session}",
        }], hub.core.hub_device)
        page = await client.get(f"/lectures/{session}")
        assert moved["result"] == "applied" and [job.state for job in await hub.jobs(NOTE)] == [JobState.RETRY_WAIT]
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


# A note that waits for its provider to be set up.

async def another_provider(hub):
    KeyStore(hub.core.layout.provider_keys).store("other", KEY)
    await hub.core.db.write(lambda tx: set_up(tx, route=Route("other", "other-llm")))


async def an_unrelated_file(hub, client, session):
    await hub.document(session, b"kept here", name="L.txt", mime="text/plain", policy="local_only")


@pytest.mark.parametrize("asks", [pressed_again, an_unrelated_file])
async def test_a_note_its_provider_has_no_key_for_goes_once_by_the_provider_set_since(tmp_path, asks):
    """And not again as the first one gets its key and the note that waited for it is run."""
    other = FakeProvider(name="other", answer=lambda *asked: NOTE_JSON)
    async with lecture_hub(tmp_path, key=False, others=[other]) as hub, admin_client(hub) as client:
        session = await hub.session()
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
        [waited] = await hub.jobs(NOTE)
        assert jobs.waits(waited, {OutcomeCode.NOT_SET_UP})
        await another_provider(hub)
        page = await client.get(f"/lectures/{session}")
        await asks(hub, client, session)
        await hub.settle()
        assert len(other.calls) == 1
        hub.store_key()
        await client.post("/providers/retry", headers=ORIGIN)
        await client.post(f"/jobs/{waited.id}/retry", headers=ORIGIN)
        await hub.document(session, b"%PDF-1.7 broken", name="Z.pdf")
        await hub.settle(retries=1)
        assert (len(other.calls), hub.provider.calls, len(await hub.jobs(NOTE))) == (1, [], 2)
    assert "or press 다시 만들기, which goes to the provider set now." in words(page)
    assert "fake cannot be sent to for generate" in page.text and "other cannot be sent to" not in page.text


async def test_a_note_planned_while_no_provider_was_set_goes_to_the_one_set_since(tmp_path):
    async with lecture_hub(tmp_path, routes=False) as hub, admin_client(hub) as client:
        session = await hub.session()
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
        before = await client.get(f"/lectures/{session}")
        await hub.core.db.write(set_up)
        page = await client.get(f"/lectures/{session}")
        await pressed_again(hub, client, session)
        await hub.settle()
        assert len(hub.sent(Capability.GENERATE)) == 1
    assert "No provider is set for generate" in words(before) and "/regenerate" not in before.text
    assert "is missing" not in words(page) and "fake was not set up for generate when it was tried: check its key, then retry it on the Providers page." in words(page)


async def test_a_key_that_is_stored_but_cannot_be_used_is_to_be_checked_before_the_retry(tmp_path):
    async with lecture_hub(tmp_path) as hub, admin_client(hub) as client:
        KeyStore(hub.core.layout.provider_keys).path(FAKE).write_bytes(b"")
        await hub.document(session := await hub.session(), "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
        page = await client.get(f"/lectures/{session}")
    assert "fake was not set up for generate when it was tried: check its key, then retry it on the Providers page." in words(page)


async def test_a_provider_on_this_computer_has_no_key_to_check_before_the_retry(tmp_path):
    """An earlier build of the Hub had no adapter for it."""
    async with lecture_hub(tmp_path) as hub:
        await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, Route("local", "fake-local-llm")))
        await hub.document(session := await hub.session(), "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
    async with lecture_hub(tmp_path, others=[FakeProvider(name="local", local=True)]) as hub, admin_client(hub) as client:
        page = await client.get(f"/lectures/{session}")
    assert "local was not set up for generate when it was tried: retry it on the Providers page." in words(page)


async def test_a_key_stored_for_a_provider_this_hub_has_no_adapter_for_sets_nothing_up(tmp_path):
    async with lecture_hub(tmp_path) as hub, admin_client(hub) as client:
        await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, Route("ghost", "ghost-llm")))
        session = await hub.session()
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
        KeyStore(hub.core.layout.provider_keys).store("ghost", KEY)
        page = await client.get(f"/lectures/{session}")
    assert "ghost cannot be sent to for generate: its adapter or key is missing" in words(page) and "when it was tried" not in words(page)


async def test_a_note_with_nothing_left_for_the_provider_set_since_is_offered_no_other(tmp_path):
    async with lecture_hub(tmp_path, key=False, others=[FakeProvider(name="other")]) as hub, admin_client(hub) as client:
        session = await hub.session()
        text = await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
        await another_provider(hub)
        await patched(hub, text["attachments"][0]["id"], "cloud_allowed", "local_only")
        page = await client.get(f"/lectures/{session}")
    assert "The note job is blocked (not_set_up)" in words(page) and "/regenerate" not in page.text


@pytest.mark.parametrize("routes", [True, False], ids=["no key", "no provider"])
async def test_a_note_nothing_can_send_piles_up_no_jobs(tmp_path, routes):
    async with lecture_hub(tmp_path, key=False, routes=routes) as hub:
        session = await hub.session()
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
        [waits] = await hub.jobs(NOTE)
        for number in range(3):
            await hub.document(session, f"kept {number}".encode(), name=f"{number}.txt", mime="text/plain", policy="local_only")
            await hub.settle()
            await restarted(SimpleNamespace(hub=hub))
        [still] = await hub.jobs(NOTE)
        assert still.id == waits.id and jobs.waits(still, {OutcomeCode.NOT_SET_UP}) and hub.provider.calls == []


async def test_a_note_that_waits_for_its_provider_again_has_nothing_else_read(tmp_path, monkeypatch):
    """A photo was put in its session since, which the next plan has its provider see: the note's Retry is none."""
    async with lecture(tmp_path) as it:
        await it.hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, Route("gone", "gone-llm")))
        await it.hub.settle()
        await photo_put_in_later(it, monkeypatch)
        seen = len(it.hub.sent(Capability.SEE))
        await retried(it)
        await it.hub.settle()
        [note] = await it.notes()
        assert jobs.waits(note, {OutcomeCode.NOT_SET_UP}) and len(it.hub.sent(Capability.SEE)) == seen


# A note that waits as a file it reads is read again: text a later reading replaced is never sent.

async def nothing_beside(it, monkeypatch):
    """The session has A alone."""
    async def no_file(letter):
        """B does not come."""
    monkeypatch.setattr(it, "add", no_file)


async def text_beside(it, monkeypatch):
    """The session has the text file B beside A."""


async def everything_is_let_go(it):
    """The user approves what waits and tries each blocked or failed note again, and the Hub starts anew."""
    for job in await it.awaiting():
        await it.decide(job)
    for job in await it.notes():
        if job.state in (JobState.BLOCKED, JobState.FAILED):
            await it.client.post(f"/jobs/{job.id}/retry", headers=ORIGIN)
    await restarted(it)
    await it.hub.settle(retries=1)


async def _reads_may_go(it):
    """A is read again without a word from the user, and by a provider that answers."""
    await confirm_sends(it.hub, False)
    await it.hub.core.db.write(lambda tx: provider_settings.set_budget(tx, monthly_usd=Decimal(100), job_cap_usd=None))
    it.writes = NOTE_JSON


UNSENT = [planned_and_put_off, awaiting, over_the_budget, retrying, failed_unsent, failed]


@pytest.mark.parametrize("beside", [text_beside, nothing_beside])
@pytest.mark.parametrize("state", UNSENT)
async def test_a_note_of_text_a_later_reading_replaced_with_none_is_never_sent(tmp_path, monkeypatch, state, beside):
    """What is left goes once, and with nothing left the page says so and no page asks for the send."""
    async with lecture(tmp_path) as it:
        await beside(it, monkeypatch)
        await state(it, monkeypatch)
        await _reads_may_go(it)
        it.sent.clear()
        it.see = ["", ""]
        await reprocessed(it)
        await it.hub.settle()
        ended = (await it.notes())[0].state
        waiting, asked = await it.awaiting(), (await it.client.get("/approvals")).text
        await everything_is_let_go(it)
        page = await it.client.get(it.page)
        assert it.see == [] and waiting == [] and "/skip" not in asked
        assert ended is (JobState.FAILED if state in (failed_unsent, failed) else JobState.CANCELLED)
        assert (it.sent, await it.current()) == ((["B"], "B") if beside is text_beside else ([], ""))
        assert (NO_TEXT in page.text) == (beside is nothing_beside) == (f"{it.page}/regenerate" not in page.text)


async def test_a_note_its_policy_held_ends_once_text_it_reads_was_replaced(tmp_path, monkeypatch):
    """The note of A was written meanwhile, so nothing goes by itself; B goes alone once it is let go."""
    async with lecture(tmp_path) as it:
        await held_by_a_file(it, monkeypatch)
        it.see = ["", ""]
        await reprocessed(it)
        await it.hub.settle()
        assert it.sent == ["A"] and not [job for job in await it.notes() if job.state is JobState.BLOCKED]
        await allowed(it)
        await it.hub.settle()
        await everything_is_let_go(it)
        assert it.sent == ["A", "B"]


async def a_reading_that_failed(it):
    it.see = [REFUSED, REFUSED]
    await reprocessed(it)
    await it.hub.settle()


async def a_reading_that_was_cancelled(it):
    await reprocessed(it)
    while not (waiting := [job for job in await it.hub.jobs(OCR) if job.state is JobState.PENDING]):
        assert await it.hub.runner.run_one() is not None
    assert (await it.client.post(f"/jobs/{waiting[0].id}/cancel", headers=ORIGIN)).status_code == 303


async def a_reading_yet_to_end(it):
    await confirm_sends(it.hub)
    await reprocessed(it)
    await it.hub.settle()
    await confirm_sends(it.hub, False)


@pytest.mark.parametrize("reads", [a_reading_that_failed, a_reading_that_was_cancelled, a_reading_yet_to_end])
async def test_a_reading_that_made_nothing_replaces_nothing(tmp_path, monkeypatch, reads):
    async with lecture(tmp_path) as it:
        await awaiting(it, monkeypatch)
        await confirm_sends(it.hub, False)
        await reads(it)
        [note] = [job for job in await it.awaiting() if job.job_type == NOTE]
        await it.decide(note)
        await it.hub.settle()
        assert it.sent == ["A B"]


async def test_a_note_waits_on_when_a_page_it_lacks_is_found_blank(tmp_path):
    """The reading that found it so added no text, and so replaced none."""
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", REFUSED, "")) as hub, admin_client(hub) as client:
        session = await hub.session()
        await hub.document(session, pdf_bytes([IMAGE] * 2), name="scan.pdf")
        while not await hub.jobs(NOTE):
            assert await hub.runner.run_one() is not None
        await confirm_sends(hub)
        await hub.settle()
        await confirm_sends(hub, False)
        await read_again(client, await client.get(f"/lectures/{session}"))
        await hub.settle()
        [note] = await hub.jobs(NOTE)
        assert len(await hub.artifacts(OCR_TEXT)) == 2 and jobs.awaiting_approval(note)
        await decide(hub, client, note)
        assert len(hub.sent(Capability.GENERATE)) == 1


async def test_a_note_of_replaced_text_ends_at_once_though_another_file_is_yet_to_be_read(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("칠판의 글", "")) as hub, admin_client(hub) as client:
        session = await hub.session()
        capture = await hub.photos(session, camera_photo())
        while not await hub.jobs(NOTE):
            assert await hub.runner.run_one() is not None
        await confirm_sends(hub)
        await hub.settle()
        await confirm_sends(hub, False)
        await _reprocess(client, capture)
        while len(await hub.jobs(SEE)) == 1:
            assert await hub.runner.run_one() is not None
        await hub.photos(session, jpeg(APP0, DQT, SOF0, DHT, scan=SCAN + b"2"))
        while len(await hub.artifacts(IMAGE_DESCRIPTION)) == 1:
            assert await hub.runner.run_one() is not None
        assert [job.state for job in await hub.jobs(SEE)] == [JobState.SUCCEEDED, JobState.SUCCEEDED, JobState.PENDING]
        assert [job.state for job in await hub.jobs(NOTE)] == [JobState.CANCELLED]


async def out_of_the_trash(hub, session):
    [back] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "restore", "entity": "item", "id": session}], hub.core.hub_device)
    assert back["result"] == "applied"


@pytest.mark.parametrize("restored", [False, True])
async def test_a_note_of_replaced_text_is_not_sent_either_when_its_session_is_in_the_trash(tmp_path, restored):
    """The session was put there as the photo was being read again, so no plan of it ended the note, which waits on.
    Allowed there it ends, and the note of what is read now goes in its place; 다시 만들기 has that one written once the
    session is back."""
    async with lecture_hub(tmp_path, answer=reader("칠판의 글", "")) as hub, admin_client(hub) as client:
        session = await hub.session()
        capture = await hub.photos(session, camera_photo())
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        while not await hub.jobs(NOTE):
            assert await hub.runner.run_one() is not None
        await confirm_sends(hub)
        await hub.settle()
        await confirm_sends(hub, False)
        await _reprocess(client, capture)
        while len(await hub.jobs(SEE)) == 1:
            assert await hub.runner.run_one() is not None
        await put_in_the_trash(hub, session)
        await hub.settle()
        assert len(await hub.artifacts(IMAGE_DESCRIPTION)) == 2
        [note] = await hub.jobs(NOTE)
        if restored:
            await out_of_the_trash(hub, session)
            pressed = await client.post(f"/lectures/{session}/regenerate", headers=ORIGIN, data={"nonce": new_id()})
            assert pressed.status_code == 303
            await hub.settle()
        else:
            await decide(hub, client, note)
        assert (await hub.jobs(NOTE))[0].state is JobState.CANCELLED
        assert ["칠판의 글" in each.text for each in hub.sent(Capability.GENERATE)] == [False]


async def test_a_file_read_again_in_part_replaces_nothing_yet(tmp_path):
    """Its typed text was read again, and the reading of its scanned page waits for the user."""
    async with lecture_hub(tmp_path, answer=reader("둘째 쪽")) as hub, admin_client(hub) as client:
        file = await hub.document(await hub.session(), pdf_bytes(["첫 쪽", IMAGE]), name="mixed.pdf")
        while not await hub.jobs(NOTE):
            assert await hub.runner.run_one() is not None
        await confirm_sends(hub)
        await hub.settle()
        await _reprocess(client, file)
        await hub.settle()
        assert len(await hub.artifacts(EXTRACTION)) == 2 and [job.state for job in await hub.jobs(OCR)] == [JobState.SUCCEEDED, JobState.BLOCKED]
        [note] = await hub.jobs(NOTE)
        await decide(hub, client, note)
        assert len(hub.sent(Capability.GENERATE)) == 1


GONE = "사라진 글"


def _reads(payload):
    return [text for text in (GONE, "A의 글") if text in payload.text]


async def retry_all(hub, client):
    await client.post("/providers/retry", headers=ORIGIN)
    await hub.settle(retries=1)


async def a_key_and_retry_all(hub, client, session):
    KeyStore(hub.core.layout.provider_keys).store("other", KEY)
    await retry_all(hub, client)


async def a_key_and_a_file(hub, client, session):
    """The note of what is left goes first, as the file is read, and then the old one is tried again."""
    KeyStore(hub.core.layout.provider_keys).store("other", KEY)
    await hub.document(session, b"%PDF-1.7 broken", name="Z.pdf")
    await hub.settle()
    await retry_all(hub, client)


async def another_provider_and_then_a_key(hub, client, session):
    """The note goes to the provider that has a key, and then the first is given one."""
    await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, LLM))
    if f"/lectures/{session}/regenerate" in (await client.get(f"/lectures/{session}")).text:
        await pressed_again(hub, client, session)
    await hub.settle()
    await a_key_and_retry_all(hub, client, session)


@pytest.mark.parametrize("beside", [True, False], ids=["text beside", "nothing beside"])
@pytest.mark.parametrize("sends", [a_key_and_retry_all, a_key_and_a_file, another_provider_and_then_a_key])
@pytest.mark.parametrize("kind", ["photo", "scan"])
async def test_of_two_notes_that_wait_for_a_key_only_the_one_of_what_is_read_now_goes(tmp_path, kind, sends, beside):
    other = FakeProvider(name="other", answer=lambda *asked: NOTE_JSON)
    async with lecture_hub(tmp_path, answer=reader(GONE, ""), others=[other]) as hub, admin_client(hub) as client:
        await hub.core.db.write(lambda tx: set_up(tx, route=Route("other", "other-llm")))
        session = await hub.session()
        capture = await (hub.photos(session, camera_photo()) if kind == "photo" else hub.document(session, pdf_bytes([IMAGE]), name="scan.pdf"))
        if beside:
            await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
        await _reprocess(client, capture)
        await hub.settle()
        assert (await hub.jobs(NOTE))[0].state is JobState.CANCELLED
        await sends(hub, client, session)
        for job in await hub.jobs(NOTE):
            if job.state in (JobState.BLOCKED, JobState.FAILED):
                await client.post(f"/jobs/{job.id}/retry", headers=ORIGIN)
        await hub.settle(retries=1)
        sent = [_reads(payload) for payload in [*(payload for _, _, payload, _ in other.calls), *hub.sent(Capability.GENERATE)]]
        page = await client.get(f"/lectures/{session}")
    assert sent == ([["A의 글"]] if beside else [])
    assert (NO_TEXT in page.text) != beside


# Two of a file's readings, one after the other: what one that ended replaced is not sent, though the next has yet to end.

async def _photo(hub, session):
    return await hub.photos(session, camera_photo())


async def _image_file(hub, session):
    return await hub.document(session, camera_photo(), name="board.jpg", mime="image/jpeg")


async def _recording(hub, session):
    return await hub.recording(session, segments=(SEGMENT_1,))


async def _scan(hub, session):
    return await hub.document(session, pdf_bytes([IMAGE]), name="scan.pdf")


async def _typed_and_scanned(hub, session):
    return await hub.document(session, pdf_bytes([Page(text="첫 쪽"), IMAGE]), name="mixed.pdf")


async def _text(hub, session):
    return await hub.document(session, "다시 읽을 글".encode(), name="text.txt", mime="text/plain")


READ_BY = [(_photo, IMAGE_DESCRIPTION), (_image_file, IMAGE_DESCRIPTION), (_recording, TRANSCRIPT), (_scan, OCR_TEXT), (_typed_and_scanned, OCR_TEXT), (_text, EXTRACTION)]


async def note_awaits_approval(hub):
    """Everything the session was given is read, and its note waits for the user."""
    while not await hub.jobs(NOTE):
        assert await hub.runner.run_one() is not None
    await confirm_sends(hub)
    await hub.settle()
    await confirm_sends(hub, False)


async def made_of(hub, capture, artifact_type):
    """The Artifacts of this type made of the Capture's one file, the first made first."""
    return [each["id"] for each in await hub.artifacts(artifact_type) if each["subject_ref"] == f"blob:{capture['attachments'][0]['blob_sha256']}"]


async def read_until(hub, capture, artifact_type, times):
    while len(await made_of(hub, capture, artifact_type)) < times:
        assert await hub.runner.run_one() is not None


@pytest.mark.parametrize("comes, artifact_type", READ_BY, ids=[comes.__name__[1:] for comes, _ in READ_BY])
async def test_a_note_of_replaced_text_ends_at_once_though_its_file_is_read_a_third_time(tmp_path, comes, artifact_type):
    """The user pressed Reprocess twice. One note goes, of the last reading, and the user is asked for no other."""
    async with lecture_hub(tmp_path) as hub, admin_client(hub) as client:
        session = await hub.session()
        capture = await comes(hub, session)
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await note_awaits_approval(hub)
        await _reprocess(client, capture)
        await _reprocess(client, capture)
        await read_until(hub, capture, artifact_type, 2)
        assert [job for job in await hub.jobs() if job.state is JobState.PENDING and job.job_type != NOTE]
        assert [job.state for job in await hub.jobs(NOTE)] == [JobState.CANCELLED]
        await hub.settle(retries=1)
        [_, note] = await hub.jobs(NOTE)
        *_, last = await made_of(hub, capture, artifact_type)
        assert note.state is JobState.SUCCEEDED and last in note.params["inputs"] and len(hub.sent(Capability.GENERATE)) == 1


async def test_a_note_of_the_pages_of_a_scan_ends_once_its_file_is_read_again_without_them(tmp_path, monkeypatch):
    """The reader of a later build may find a text layer where an earlier one found a scan."""
    async with lecture_hub(tmp_path) as hub, admin_client(hub) as client:
        session = await hub.session()
        capture = await _scan(hub, session)
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await note_awaits_approval(hub)
        monkeypatch.setattr(lectures, "_textless", lambda path: ())
        await _reprocess(client, capture)
        await hub.settle(retries=1)
        [waited, note] = await hub.jobs(NOTE)
        [pages] = await made_of(hub, capture, OCR_TEXT)
        assert waited.error == jobs.OUTDATED and pages in waited.params["inputs"]
        assert note.state is JobState.SUCCEEDED and pages not in note.params["inputs"] and len(hub.sent(Capability.GENERATE)) == 1


@pytest.mark.parametrize("again", ["둘째로 읽은 글", ""], ids=["other text", "no text"])
@pytest.mark.parametrize("comes", [_photo, _scan])
async def test_a_failed_note_of_replaced_text_is_not_tried_again_while_its_file_is_read_a_third_time(tmp_path, comes, again):
    """The third reading waits for the user, and the note's Retry is pressed meanwhile."""
    see, note = reader(GONE, again, "셋째로 읽은 글"), {"says": NOT_JSON}

    def answer(capability, payload):
        return note["says"] if capability is Capability.GENERATE else see(capability, payload)

    async with lecture_hub(tmp_path, answer=answer) as hub, admin_client(hub) as client:
        session = await hub.session()
        capture = await comes(hub, session)
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
        note["says"] = NOTE_JSON
        await confirm_sends(hub)
        for _ in range(2):
            await _reprocess(client, capture)
            await hub.settle()
        second, third = [job for job in await hub.jobs() if jobs.awaiting_approval(job)]
        await decide(hub, client, second)
        await confirm_sends(hub, False)
        [failed] = await hub.jobs(NOTE)
        assert failed.state is JobState.FAILED and (await client.post(f"/jobs/{failed.id}/retry", headers=ORIGIN)).status_code == 303
        await hub.settle()
        assert len(hub.sent(Capability.GENERATE)) == 1
        await decide(hub, client, third)
        sent = [[text for text in (GONE, "둘째로 읽은 글", "셋째로 읽은 글") if text in each.text] for each in hub.sent(Capability.GENERATE)]
        assert sent == [[GONE], ["셋째로 읽은 글"]]


# 다시 만들기 whose note ends as its text is replaced: it goes once, of what is left.

async def for_approval(it):
    await confirm_sends(it.hub)
    await written_again(it)
    await it.hub.settle()


async def for_the_budget(it):
    await it.hub.core.db.write(lambda tx: provider_settings.set_budget(tx, monthly_usd=Decimal(0), job_cap_usd=None))
    await written_again(it)
    await it.hub.settle()


async def for_its_next_try(it):
    it.writes = DOWN
    await written_again(it)
    await it.hub.settle()


async def for_its_key(it):
    KeyStore(it.hub.core.layout.provider_keys).remove(FAKE)
    await written_again(it)
    await it.hub.settle()
    it.hub.store_key()


async def for_its_turn(it):
    await written_again(it)
    await _put_off(it)


async def a_is_read_again(it, *pages):
    """A, a scan of two pages, reads as pages say, whatever sends are confirmed."""
    it.see = list(pages)
    await reprocessed(it)
    await it.hub.settle()


async def written_and_pressed(it, waits):
    """[A B] is written, and 다시 만들기 waits."""
    await it.add("B")
    await it.hub.settle()
    await waits(it)
    await _reads_may_go(it)
    it.sent.clear()


async def comes_to_nothing_more(it):
    """Files that bring no text and a restart bring no other note."""
    await a_broken_pdf(it)
    await it.hub.settle(retries=1)
    await restarted(it)
    await a_local_only_file(it)
    await it.hub.settle(retries=1)
    assert await it.awaiting() == []


@pytest.mark.parametrize("beside", [text_beside, nothing_beside])
@pytest.mark.parametrize("waits", [for_approval, for_the_budget, for_its_next_try, for_its_key, for_its_turn])
async def test_a_note_asked_for_again_is_written_of_what_is_left(tmp_path, monkeypatch, waits, beside):
    """What is left was read by the note there, which is no reason not to write the one the user asked for."""
    async with lecture(tmp_path) as it:
        await beside(it, monkeypatch)
        await written_and_pressed(it, waits)
        await a_is_read_again(it, "", "")
        await it.hub.settle(retries=1)
        sent, page = list(it.sent), await it.client.get(it.page)
        await comes_to_nothing_more(it)
        left = ["B"] if beside is text_beside else []
        assert (sent, it.sent, await it.current()) == (left, left, "B" if left else "A")
        assert (NO_TEXT in page.text) == (beside is nothing_beside) == (f"{it.page}/regenerate" not in page.text)


async def _waits_for_the_user(it):
    """What is queued of the notes runs, and waits for the user's word; what is read from then on does not."""
    await confirm_sends(it.hub)
    await it.hub.settle()
    await confirm_sends(it.hub, False)
    [note] = await it.awaiting()
    return note


async def _read_again_until_a_note_is_planned(it, *pages):
    notes = len(await it.notes())
    it.see = list(pages)
    await reprocessed(it)
    while len(await it.notes()) == notes:
        assert await it.hub.runner.run_one() is not None


async def is_replaced_too(it):
    """A reads as text again, whose note takes its place, and then as none."""
    await _waits_for_the_user(it)
    await _read_again_until_a_note_is_planned(it, "셋째로 읽은 글", "")
    await _waits_for_the_user(it)
    await a_is_read_again(it, "", "")


async def gives_way_to_a_photo_that_is_replaced(it):
    await _waits_for_the_user(it)
    it.see = ["칠판의 글"]
    photo = await it.hub.photos(it.session, camera_photo())
    it.files["C"] = photo["attachments"][0]
    while len(await it.hub.artifacts(IMAGE_DESCRIPTION)) == 0:
        assert await it.hub.runner.run_one() is not None
    await _waits_for_the_user(it)
    it.see = [""]
    await _reprocess(it.client, photo)
    await it.hub.settle()


async def is_skipped(it):
    await it.decide(await _waits_for_the_user(it), "/skip")


async def is_cancelled(it):
    [note] = await it.standing()
    assert (await it.client.post(f"/jobs/{note.id}/cancel", headers=ORIGIN)).status_code == 303


async def is_sent_and_fails(it):
    it.writes = NOT_JSON
    await it.hub.settle()
    it.writes = NOTE_JSON


async def is_refused_by_the_budget(it):
    """It waits on the Approvals page, alone, whatever comes, and goes once approved."""
    await it.hub.core.db.write(lambda tx: provider_settings.set_budget(tx, monthly_usd=Decimal(0), job_cap_usd=None))
    await it.hub.settle()
    await an_empty_text(it)
    await it.hub.settle()
    [note] = await it.awaiting()
    assert it.sent == [] and note.outcome_code is OutcomeCode.BUDGET_BLOCKED
    await it.decide(note)
    await _reads_may_go(it)


BECOMES = [
    (is_replaced_too, ["B"]), (gives_way_to_a_photo_that_is_replaced, ["B"]), (is_skipped, []), (is_cancelled, []),
    (is_sent_and_fails, ["B " + NOT_JSON]), (is_refused_by_the_budget, ["B"]),
]


@pytest.mark.parametrize("becomes, sent", BECOMES, ids=[becomes.__name__ for becomes, _ in BECOMES])
async def test_the_note_of_what_is_left_goes_once_unless_the_user_turns_it_away(tmp_path, becomes, sent):
    """It took the place of the one asked for, is queued, and meets what any note can."""
    async with lecture(tmp_path) as it:
        await written_and_pressed(it, for_approval)
        await _read_again_until_a_note_is_planned(it, "", "")
        await becomes(it)
        await it.hub.settle(retries=1)
        assert it.sent == sent
        await comes_to_nothing_more(it)
        assert it.sent == sent


async def test_a_note_asked_for_again_is_written_though_an_earlier_one_read_just_what_is_left(tmp_path):
    """The note of A was written before the photo came, and is a job of its own."""
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        it.see = ["칠판의 글", ""]
        photo = await it.hub.photos(it.session, camera_photo())
        it.files["B"] = photo["attachments"][0]
        await it.hub.settle()
        await for_approval(it)
        await _reads_may_go(it)
        it.sent.clear()
        await _reprocess(it.client, photo)
        await it.hub.settle()
        await comes_to_nothing_more(it)
        assert it.see == [] and it.sent == ["A"]


async def test_what_was_asked_for_a_second_time_is_carried_on_too(tmp_path):
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        await written_again(it)
        await written_and_pressed(it, for_approval)
        await a_is_read_again(it, "", "")
        assert it.sent == ["B"]


async def test_a_note_asked_for_again_goes_once_what_is_left_may_go_to_its_provider(tmp_path):
    """B was tightened as the note waited, and A then read as nothing; the note there read B, and yet another is owed."""
    async with lecture(tmp_path) as it:
        await written_and_pressed(it, for_approval)
        await tightened(it)
        await a_is_read_again(it, "", "")
        assert it.sent == [] and [job for job in await it.notes() if job.state in lectures.WRITING] == []
        await allowed(it)
        await it.hub.settle()
        assert it.sent == ["B"]
        await comes_to_nothing_more(it)
        assert it.sent == ["B"]


@pytest.mark.parametrize("build", ["this one", "an earlier one"])
async def test_a_note_that_answered_what_was_asked_for_is_not_asked_for_again(tmp_path, build):
    """The note of C took the place of the one asked for, in a job that an earlier build did not name by the press. Of
    what it read, less is left in the end: a note of its own, were one owed."""
    async with lecture(tmp_path) as it:
        await written_and_pressed(it, for_approval)
        await it.add("C")
        while len(await it.notes()) < 3:
            assert await it.hub.runner.run_one() is not None
        if build == "an earlier one":
            took_its_place = (await it.notes())[-1].id
            await it.hub.core.db.write(lambda tx: tx.execute("UPDATE processing_jobs SET params = json_remove(params, '$.reprocess') WHERE id = ?", (took_its_place,)))
        await it.hub.settle()
        assert it.sent == ["A B C"]
        it.sent.clear()
        notes = len(await it.notes())
        it.see = ["칠판의 글", ""]
        photo = await it.hub.photos(it.session, camera_photo())
        it.files["D"] = photo["attachments"][0]
        while len(await it.notes()) == notes:
            assert await it.hub.runner.run_one() is not None
        await _waits_for_the_user(it)
        await tightened(it)
        await _reprocess(it.client, photo)
        await it.hub.settle()
        await comes_to_nothing_more(it)
        assert it.see == [] and it.sent == []


async def test_a_note_asked_for_again_that_still_waits_is_not_owed(tmp_path):
    """B was tightened as it waited. What is left holds no other text than it and the note there read."""
    async with lecture(tmp_path) as it:
        await written_and_pressed(it, for_approval)
        await tightened(it)
        notes = len(await it.notes())
        await a_broken_pdf(it)
        await it.hub.settle()
        assert len(await it.notes()) == notes and len(await it.awaiting()) == 1


async def the_one_before_is_written_instead(it):
    """The one before had failed, and the user tried it again while the one asked for waited for its provider."""
    it.writes = NOT_JSON
    await it.hub.settle()
    await it.hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, Route("gone", "gone-llm")))
    await written_again(it)
    await it.hub.settle()
    [before, asked_for] = await it.notes()
    assert before.state is JobState.FAILED and jobs.waits(asked_for, {OutcomeCode.NOT_SET_UP})
    it.writes = NOTE_JSON
    it.sent.clear()
    await it.client.post(f"/jobs/{before.id}/retry", headers=ORIGIN)
    await it.hub.settle()
    await it.hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, LLM))


async def test_a_note_asked_for_again_is_not_owed_once_the_one_before_was_written_instead(tmp_path):
    async with lecture(tmp_path) as it:
        await the_one_before_is_written_instead(it)
        await comes_to_nothing_more(it)
        assert it.sent == ["A"]


async def test_a_purge_of_what_is_read_for_the_first_time_plans_no_note_where_none_ended_for_its_text(tmp_path):
    """The last note gave way to one that was written. C is read, and waits for the photo with the button."""
    async with lecture(tmp_path) as it:
        await the_one_before_is_written_instead(it)
        photo = await it.hub.photos(it.session, camera_photo())
        while not await it.hub.jobs(SEE):
            assert await it.hub.runner.run_one() is not None
        await _put_off(it, SEE)
        await it.add("C")
        await it.hub.settle()
        it.files["B"] = photo["attachments"][0]
        await purged(it)
        await it.hub.settle(retries=1)
        assert it.sent == ["A"] and f"{it.page}/regenerate" in (await it.client.get(it.page)).text


async def test_a_note_asked_for_again_is_not_owed_once_a_file_it_waited_with_is_purged(tmp_path):
    """What is left is what the note of A read, which is there again. A photo comes then, and is read again as nothing."""
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        await written_and_pressed(it, for_approval)
        await purged(it)
        await it.hub.settle()
        notes = len(await it.notes())
        it.see = ["칠판의 글", ""]
        photo = await it.hub.photos(it.session, camera_photo())
        it.files["C"] = photo["attachments"][0]
        while len(await it.notes()) == notes:
            assert await it.hub.runner.run_one() is not None
        await _waits_for_the_user(it)
        await _reprocess(it.client, photo)
        await it.hub.settle()
        await comes_to_nothing_more(it)
        assert it.see == [] and it.sent == []


async def test_a_note_that_came_back_after_it_gave_way_was_not_asked_for(tmp_path):
    """Its job is named by the one that gave way, as a note asked for is by the press."""
    async with lecture(tmp_path) as it:
        await it.hub.settle()
        it.sent.clear()
        it.see = ["칠판의 글", ""]
        photo = await it.hub.photos(it.session, camera_photo())
        it.files["C"] = photo["attachments"][0]
        while len(await it.notes()) == 1:
            assert await it.hub.runner.run_one() is not None
        gave_way = await _waits_for_the_user(it)
        await confirm_sends(it.hub)
        await it.add("B")
        await it.hub.settle()
        await purged(it)
        back = await _waits_for_the_user(it)
        assert back.params["reprocess"] == gave_way.id and back.params["inputs"] == gave_way.params["inputs"]
        await _reprocess(it.client, photo)
        await it.hub.settle()
        await comes_to_nothing_more(it)
        assert it.see == [] and it.sent == []


# The last of what is read again ends in another way than by being read: the note comes once all the same.

SECOND_PHOTO = jpeg(APP0, DQT, SOF0, DHT, scan=SCAN + b"2")
OLD, NEW = ("첫 칠판", "둘째 칠판"), ("첫 화면", "둘째 화면")


@asynccontextmanager
async def two_photos_read_again(tmp_path, *, first_reads=NEW[0], asked=False):
    """The note of two photos and A.txt waits for its approval, 다시 만들기 having been pressed for it when asked. Both
    photos are read again, the first already, as first_reads, which ended that note, and the second is next."""
    see, trouble = reader(*OLD, first_reads, NEW[1]), []

    def answer(capability, payload):
        if capability is Capability.SEE and trouble:
            raise trouble.pop()
        return see(capability, payload)

    async with lecture_hub(tmp_path, answer=answer) as hub, admin_client(hub) as client:
        session = await hub.session()
        photos = await hub.photos(session, camera_photo(), SECOND_PHOTO)
        text = await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await note_awaits_approval(hub)
        if asked:
            await decide(hub, client, (await hub.jobs(NOTE))[0])
            await confirm_sends(hub)
            await pressed_again(hub, client, session)
            await hub.settle()
            await confirm_sends(hub, False)
        await _reprocess(client, photos)
        await read_until(hub, photos, IMAGE_DESCRIPTION, 2)
        [reading] = [job for job in await hub.jobs(SEE) if job.state is JobState.PENDING]
        assert (await hub.jobs(NOTE))[-1].state is JobState.CANCELLED
        yield SimpleNamespace(hub=hub, client=client, session=session, text=text, second=photos["attachments"][1], reading=reading, trouble=trouble,
                              before=len(hub.sent(Capability.GENERATE)))


def sent_since(it):
    """What each note sent since the photos were read again was written of."""
    return [[text for text in (*OLD, *NEW, "A의 글") if text in each.text] for each in it.hub.sent(Capability.GENERATE)[it.before:]]


async def _purged(it):
    await purge.purge_blob(it.hub.core.db, it.hub.core.blobs, it.second["blob_sha256"], hooks=it.hub.core.purge_hooks)


async def purged_before_it_is_read(it, monkeypatch):
    await _purged(it)


async def purged_as_it_waits_to_be_tried_again(it, monkeypatch):
    it.trouble.append(RuntimeError(DOWN))
    assert (await it.hub.runner.run_one()).state is JobState.RETRY_WAIT
    await _purged(it)


async def purged_as_it_is_read(it, monkeypatch):
    see = it.hub.gateway.see

    async def while_it_is_out(*asked, **options):
        await _purged(it)
        return await see(*asked, **options)

    with monkeypatch.context() as patch:
        patch.setattr(it.hub.gateway, "see", while_it_is_out)
        await it.hub.runner.run_one()


async def read_in_the_trash(it, monkeypatch):
    await put_in_the_trash(it.hub, it.session)
    await it.hub.settle()
    await out_of_the_trash(it.hub, it.session)


async def purged_in_the_trash(it, monkeypatch):
    await put_in_the_trash(it.hub, it.session)
    await _purged(it)
    await it.hub.settle()
    await out_of_the_trash(it.hub, it.session)


async def as_its_reading_awaits_approval(hub):
    await confirm_sends(hub)
    await hub.settle()
    await confirm_sends(hub, False)


async def purged_as_it_awaits_approval(it, monkeypatch):
    await as_its_reading_awaits_approval(it.hub)
    await _purged(it)


async def purged_in_the_trash_as_it_awaits_approval(it, monkeypatch):
    await as_its_reading_awaits_approval(it.hub)
    await purged_in_the_trash(it, monkeypatch)


ENDS_AS = [
    (purged_before_it_is_read, ["첫 화면", "A의 글"]), (purged_as_it_waits_to_be_tried_again, ["첫 화면", "A의 글"]), (purged_as_it_is_read, ["첫 화면", "A의 글"]),
    (read_in_the_trash, ["첫 화면", "둘째 화면", "A의 글"]), (purged_in_the_trash, ["첫 화면", "A의 글"]),
    (purged_as_it_awaits_approval, ["첫 화면", "A의 글"]), (purged_in_the_trash_as_it_awaits_approval, ["첫 화면", "A의 글"]),
]


@pytest.mark.parametrize("ends, reads", ENDS_AS, ids=[ends.__name__ for ends, _ in ENDS_AS])
async def test_the_note_comes_once_however_the_last_reading_ends(tmp_path, monkeypatch, ends, reads):
    async with two_photos_read_again(tmp_path) as it:
        await ends(it, monkeypatch)
        await it.hub.settle(retries=1)
        assert sent_since(it) == [reads]
        await an_unrelated_file(it.hub, it.client, it.session)
        await restarted(it)
        await it.hub.settle(retries=1)
        assert sent_since(it) == [reads]


@pytest.mark.parametrize("ends", [purged_before_it_is_read, purged_in_the_trash])
async def test_a_note_asked_for_again_comes_once_however_the_last_reading_ends(tmp_path, monkeypatch, ends):
    """Of A alone, which the note before it read: the first photo holds no text any more."""
    async with two_photos_read_again(tmp_path, first_reads="", asked=True) as it:
        await ends(it, monkeypatch)
        await it.hub.settle(retries=1)
        await an_unrelated_file(it.hub, it.client, it.session)
        await it.hub.settle(retries=1)
        assert sent_since(it) == [["A의 글"]]


async def the_button_again(it):
    await pressed_again(it.hub, it.client, it.session)


async def another_file_comes(it):
    await an_unrelated_file(it.hub, it.client, it.session)


async def the_same_photo_comes(it):
    """Nothing has to be read for it."""
    await it.hub.photos(it.session, SECOND_PHOTO)


@pytest.mark.parametrize("then", [the_button_again, another_file_comes, the_same_photo_comes])
@pytest.mark.parametrize("asked", [False, True])
async def test_a_cancel_of_the_last_reading_leaves_the_note_to_the_button_or_the_next_plan(tmp_path, asked, then):
    """The photo whose reading was cancelled keeps what was read of it before."""
    async with two_photos_read_again(tmp_path, first_reads="" if asked else NEW[0], asked=asked) as it:
        assert (await it.client.post(f"/jobs/{it.reading.id}/cancel", headers=ORIGIN)).status_code == 303
        await it.hub.settle(retries=1)
        await restarted(it)
        assert sent_since(it) == [] and "/regenerate" in (await it.client.get(f"/lectures/{it.session}")).text
        for _ in range(2):
            if then is another_file_comes or sent_since(it) == []:
                await then(it)
            await it.hub.settle(retries=1)
            assert sent_since(it) == [["둘째 칠판", *([] if asked else ["첫 화면"]), "A의 글"]]


# What a purge plans is the sessions that what it removed was about, and no other (#273).

async def as_it_is_next(hub):
    while not [job for job in await hub.jobs(SEE) if job.state is JobState.PENDING]:
        assert await hub.runner.run_one() is not None


PURGED = [as_it_is_next, as_its_reading_awaits_approval]
FOURTH_PHOTO = jpeg(APP0, DQT, SOF0, DHT, scan=SCAN + b"4")


async def a_photo_is_purged(hub, session, purged):
    """It is the last thing of the session to be read."""
    capture = await hub.photos(session, FOURTH_PHOTO)
    await purged(hub)
    await purge.purge_blob(hub.core.db, hub.core.blobs, capture["attachments"][0]["blob_sha256"], hooks=hub.core.purge_hooks)
    await hub.settle(retries=1)


async def in_the_inbox(hub):
    """A photo that nothing asked for to be seen."""
    capture = await hub.unfiled(jpeg(APP0, DQT, SOF0, DHT, scan=SCAN + b"3"), name="C.jpg", mime="image/jpeg")
    await hub.settle()
    return capture["attachments"][0]


async def put_in(hub, session, photo):
    await linked_again(SimpleNamespace(hub=hub, session=session, files={"C": photo}), "C")


async def the_last_reading_is_cancelled(it):
    assert (await it.client.post(f"/jobs/{it.reading.id}/cancel", headers=ORIGIN)).status_code == 303
    await it.hub.settle(retries=1)


@pytest.mark.parametrize("purged", PURGED)
@pytest.mark.parametrize("trash", [False, True])
@pytest.mark.parametrize("later", [False, True])
async def test_a_purge_in_another_session_sends_nothing_of_one_whose_last_reading_was_cancelled(tmp_path, purged, trash, later):
    """Its note had ended for its text. Nor is a photo read that was put in it since."""
    async with two_photos_read_again(tmp_path) as it:
        await the_last_reading_is_cancelled(it)
        if later:
            await put_in(it.hub, it.session, await in_the_inbox(it.hub))
        if trash:
            await put_in_the_trash(it.hub, it.session)
        seen = len(it.hub.sent(Capability.SEE))
        await a_photo_is_purged(it.hub, await it.hub.session(title="4주차", date="2026-03-09"), purged)
        assert sent_since(it) == [] and len(it.hub.sent(Capability.SEE)) == seen


@pytest.mark.parametrize("purged", PURGED)
async def test_a_purge_in_another_session_has_no_photo_read_of_one_with_nothing_left(tmp_path, purged):
    """Its one photo read as nothing as its note waited, so that ended and no other came; nobody cancelled anything."""
    async with lecture_hub(tmp_path, answer=reader("칠판의 글", "")) as hub, admin_client(hub) as client:
        session = await hub.session()
        capture = await hub.photos(session, camera_photo())
        await note_awaits_approval(hub)
        await _reprocess(client, capture)
        await hub.settle()
        await put_in(hub, session, await in_the_inbox(hub))
        await a_photo_is_purged(hub, await hub.session(title="4주차", date="2026-03-09"), purged)
        assert len(hub.sent(Capability.SEE)) == 2 and hub.sent(Capability.GENERATE) == []


async def test_a_purge_of_a_photo_two_sessions_hold_brings_the_note_of_each(tmp_path):
    """Each note waited for that photo alone, whose reading awaits approval."""
    async with lecture_hub(tmp_path) as hub:
        sessions = [await hub.session(), await hub.session(title="4주차", date="2026-03-09")]
        for letter, session in zip("AB", sessions, strict=True):
            await hub.document(session, f"{letter}의 글".encode(), name=f"{letter}.txt", mime="text/plain")
        await confirm_sends(hub)
        for session in sessions:
            capture = await hub.photos(session, camera_photo())
        await hub.settle()
        await confirm_sends(hub, False)
        assert await hub.jobs(NOTE) == []
        await purge.purge_blob(hub.core.db, hub.core.blobs, capture["attachments"][0]["blob_sha256"], hooks=hub.core.purge_hooks)
        await hub.settle()
        assert sorted("A의 글" in each.text for each in hub.sent(Capability.GENERATE)) == [False, True]


async def test_a_purge_of_a_photo_that_was_taken_out_of_its_session_plans_none(tmp_path):
    """B.txt waited for it, and its note is left to the button or the next plan, as when the photo is not purged."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
        await hub.document(session, "B의 글".encode(), name="B.txt", mime="text/plain")
        photo = (await hub.photos(session, camera_photo()))["attachments"][0]
        await as_its_reading_awaits_approval(hub)
        await unlinked(SimpleNamespace(hub=hub, session=session, files={"C": photo}), "C")
        await purge.purge_blob(hub.core.db, hub.core.blobs, photo["blob_sha256"], hooks=hub.core.purge_hooks)
        await hub.settle()
        assert [job.state for job in await hub.jobs(NOTE)] == [JobState.SUCCEEDED]


@pytest.mark.parametrize("purged, sent", [(as_it_is_next, []), (as_its_reading_awaits_approval, [["첫 화면", "A의 글"]])])
async def test_a_job_an_earlier_build_released_plans_as_it_did_there(tmp_path, purged, sent):
    """It does not say which sessions it was about: only one that awaited approval has its note planned."""
    async with two_photos_read_again(tmp_path) as it:
        await purged(it.hub)
        await _purged(it)
        await it.hub.core.db.write(lambda tx: tx.execute("UPDATE processing_jobs SET params = json_remove(params, ?)", (f"$.{jobs.WAS_ABOUT}",)))
        await it.hub.settle(retries=1)
        assert sent_since(it) == sent


async def test_a_purge_plans_nothing_of_a_session_whose_ended_note_was_replaced(tmp_path):
    """No note of it is missing: a photo put in it, which nothing asked for to be read, is not read as another is purged."""
    async with two_photos_read_again(tmp_path) as it:
        await it.hub.settle()
        later, seen = await in_the_inbox(it.hub), len(it.hub.sent(Capability.SEE))
        capture = await it.hub.photos(it.session, FOURTH_PHOTO)
        await as_it_is_next(it.hub)
        await put_in(it.hub, it.session, later)
        await purge.purge_blob(it.hub.core.db, it.hub.core.blobs, capture["attachments"][0]["blob_sha256"], hooks=it.hub.core.purge_hooks)
        await it.hub.settle(retries=1)
        assert sent_since(it) == [[*NEW, "A의 글"]] and len(it.hub.sent(Capability.SEE)) == seen


async def test_a_note_asked_for_again_goes_once_as_another_file_is_reprocessed(tmp_path):
    """As what is read again ends, and not as the Reprocess is taken in."""
    async with two_photos_read_again(tmp_path, first_reads="", asked=True) as it:
        await the_last_reading_is_cancelled(it)
        await _reprocess(it.client, it.text)
        await it.hub.settle(retries=1)
        assert sent_since(it) == [["둘째 칠판", "A의 글"]]


async def test_a_photo_put_in_later_is_not_read_in_the_trash(tmp_path):
    """The last reading ends there, and the note that would take the place of the one that ended waits for the photo."""
    async with two_photos_read_again(tmp_path) as it:
        it.trouble.append(RuntimeError(DOWN))
        assert (await it.hub.runner.run_one()).state is JobState.RETRY_WAIT
        await put_in(it.hub, it.session, await in_the_inbox(it.hub))
        await put_in_the_trash(it.hub, it.session)
        await it.hub.settle(retries=1)
        assert (await it.hub.jobs(SEE))[-1].id == it.reading.id and sent_since(it) == []


async def test_a_note_asked_for_again_goes_too_as_its_text_is_let_go_in_another_session(tmp_path):
    async with two_photos_read_again(tmp_path, first_reads="", asked=True) as it:
        assert (await it.client.post(f"/jobs/{it.reading.id}/cancel", headers=ORIGIN)).status_code == 303
        other = await it.hub.session(title="4주차", date="2026-03-09")
        await it.hub.document(other, "A의 글".encode(), name="A.txt", mime="text/plain", policy="local_only")
        await it.hub.settle(retries=1)
        assert sent_since(it) == []
        page = f"/lectures/{other}"
        let_go = await it.client.post(f"{page}/allow-cloud", headers=ORIGIN, data=form_of(await it.client.get(page), f"{page}/allow-cloud"))
        await it.hub.settle(retries=1)
        assert let_go.status_code == 303 and sorted(sent_since(it)) == [["A의 글"], ["둘째 칠판", "A의 글"]]


async def test_a_session_whose_note_never_waited_gets_none_in_the_trash(tmp_path):
    """Nothing of it was asked for or put off: its photo, read for the first time there, is read, and no note is sent."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.photos(session, camera_photo())
        while not await hub.jobs(SEE):
            assert await hub.runner.run_one() is not None
        await put_in_the_trash(hub, session)
        await hub.settle()
        assert len(await hub.artifacts(IMAGE_DESCRIPTION)) == 1 and await hub.jobs(NOTE) == []


async def test_a_note_for_a_provider_on_this_computer_is_judged_by_what_that_one_takes(tmp_path):
    """The photo may not go to the provider set since, which says nothing of whether the note that waits is of old text."""
    said_by, see = {"note": DOWN}, reader(GONE, "다시 읽은 글")

    def answer(capability, payload):
        if capability is Capability.GENERATE and said_by["note"] == DOWN:
            raise RuntimeError(DOWN)
        return see(capability, payload)

    local = FakeProvider(name="local", local=True, answer=answer)
    async with lecture_hub(tmp_path, answer=answer, others=[local]) as hub, admin_client(hub) as client:
        for capability, model in ((Capability.GENERATE, "fake-local-llm"), (Capability.SEE, "fake-local-eye")):
            await hub.core.db.write(lambda tx, capability=capability, model=model: provider_settings.set_route(tx, capability, Route("local", model)))
        session = await hub.session()
        capture = await hub.photos(session, camera_photo(), policy="local_only")
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await hub.settle()
        await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, LLM))
        said_by["note"] = NOTE_JSON
        await _reprocess(client, capture)
        await read_until(hub, capture, IMAGE_DESCRIPTION, 2)
        await hub.settle(retries=1)
        tried = [payload.text for capability, _, payload, _ in local.calls if capability is Capability.GENERATE]
        sent = [each.text for each in hub.sent(Capability.GENERATE)]
    assert len(tried) == 1 and len(sent) == 1 and "A의 글" in sent[0] and GONE not in sent[0]


async def test_a_note_that_reads_what_its_provider_may_not_take_any_more_waits_on_though_that_was_read_again(tmp_path):
    """What holds it back is the policy, as its approval shows: the note of the rest goes then, and once allowed that of all."""
    see = reader(GONE, "다시 읽은 글")
    local = FakeProvider(name="local", local=True, answer=see)
    async with lecture_hub(tmp_path, answer=see, others=[local]) as hub, admin_client(hub) as client:
        await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.SEE, Route("local", "fake-local-eye")))
        session = await hub.session()
        capture = await hub.photos(session, camera_photo())
        await hub.document(session, "A의 글".encode(), name="A.txt", mime="text/plain")
        await note_awaits_approval(hub)
        await patched(hub, capture["attachments"][0]["id"], "cloud_allowed", "local_only")
        await _reprocess(client, capture)
        await read_until(hub, capture, IMAGE_DESCRIPTION, 2)
        await hub.settle()
        [note] = await hub.jobs(NOTE)
        assert jobs.awaiting_approval(note) and hub.sent(Capability.GENERATE) == []
        await decide(hub, client, note)
        await hub.settle()
        assert jobs.waits((await hub.jobs(NOTE))[0], {OutcomeCode.POLICY_BLOCKED})
        page = f"/lectures/{session}"
        await client.post(f"{page}/allow-cloud", headers=ORIGIN, data=form_of(await client.get(page), f"{page}/allow-cloud"))
        await hub.settle(retries=1)
        sent = [[text for text in (GONE, "다시 읽은 글", "A의 글") if text in each.text] for each in hub.sent(Capability.GENERATE)]
    assert sent == [["A의 글"], ["다시 읽은 글", "A의 글"]]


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
