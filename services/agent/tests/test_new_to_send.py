"""#263: a lecture note and a classification of the Inbox go out again only for text no job that counts as having read
has read (lectures._unread), or because the user asked. Synthetic files and the fake provider; nothing leaves this
process."""

import re
from datetime import timedelta
from decimal import Decimal
from types import SimpleNamespace

import pytest
from fake_provider import FAKE, KEY, FakeProvider, set_up
from jpeg_files import APP0, DHT, DQT, SCAN, SOF0, camera_photo, jpeg
from lecture_harness import LLM, admin_client, form_of, lecture_hub, new_id
from pdf_files import IMAGE, Page, pdf_bytes
from test_admin import ORIGIN
from test_approvals_admin import approve_waiting
from test_archive_extractor import zip_bytes
from test_cut_answers import NOTE_JSON, read_again, reader
from test_inbox_producer import NOTICE, classified, classifying
from test_lecture_admin import HELD_BY_ITS_POLICY
from test_pages_read_again import REFUSED, another_model, confirm_sends, decide, patched
from test_which_note_stands import (
    DOWN, allowed, approved, awaiting, done, failed, failed_unsent, file_added, held_by_a_file, lecture, photo_put_in_later, planned,
    recorded_and_cancelled, reprocessed, restarted, retried, retrying, said, skipped, tightened, turned_away, written_again,
)

from campuslife_hub import jobs, lectures, mutations
from campuslife_hub.classify import CLASSIFICATION, CLASSIFY
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import EXTRACTION, IMAGE_DESCRIPTION, LECTURE_NOTE, NOTE, OCR, OCR_TEXT, SEE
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
    later = f"{it.hub.clock() + timedelta(hours=1):%Y-%m-%dT%H:%M:%S.000Z}"
    await it.hub.core.db.write(lambda tx: tx.execute("UPDATE processing_jobs SET next_attempt_at = ? WHERE job_type = ? AND state = 'pending'", (later, NOTE)))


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
    assert "is missing" not in words(page) and "fake was not set up for generate when it was tried: retry it on the Providers page." in words(page)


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
    Allowed there it sends nothing, and 다시 만들기, once the session is back, writes of what is read now."""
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
        assert ["칠판의 글" in each.text for each in hub.sent(Capability.GENERATE)] == [False] * restored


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
