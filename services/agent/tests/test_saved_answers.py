"""A purge and the answers saved as Notes (#226, D41): what the purge page lists, what it marks when it is kept, and what
the Item page says of it, for each road from what is purged to the text of a saved answer."""

import html
import json
import re
from contextlib import asynccontextmanager

import pytest
from fake_provider import FakeProvider, set_up
from jpeg_files import camera_photo
from lecture_harness import PHOTO_AT_NS, admin_client, form_of, lecture_hub, new_id
from test_admin import ORIGIN, hub, log_in
from test_qa import TERM, asked, gateway_of, indexed, material, sent_to
from test_summary_admin import WEEK, course_of, notes, writing

from campuslife_hub import backup, cards, item_form, mutations, purge, store
from campuslife_hub.core import open_core
from campuslife_hub.store import Entity, EntityRef

CITES_THE_FIRST = "첫 강의는 삽입을 다룬다[B:1]."
"""A summary of two lectures that cites the first one's note alone."""
BY_CITATION_ONLY = "인용한 근거로만 찾습니다"


def blobs_of(capture, role=None):
    return [each["blob_sha256"] for each in capture["attachments"] if role in (None, each["role"])]


def listed(page):
    """The Items the purge page offers to delete, each with its line."""
    assert page.status_code == 200, page.text
    lines = re.findall(r'<li><label><input type="checkbox" name="[a-z_]+" value="([0-9a-f-]{36})">(.*?)</li>', page.text, re.S)
    return {item_id: re.sub(r"\s+", " ", html.unescape(re.sub("<[^>]+>", "", line))).strip() for item_id, line in lines}


async def purge_page(client, blob):
    return await client.get(f"/blobs/{blob}/purge")


async def purged(client, blob, *chosen):
    """Purge blob from its page, with the listed Items in chosen."""
    offered = await purge_page(client, blob)
    field = re.search(r'type="checkbox" name="([a-z_]+)"', offered.text)
    done = await client.post(f"/blobs/{blob}/purge", headers=ORIGIN, data={field.group(1): list(chosen)} if chosen else {})
    assert done.status_code == 200 and "Purged" in done.text, done.text
    return done


async def sent_mutation(core, mutation):
    [result] = await mutations.apply(core.db, [{"mutation_id": new_id(), **mutation}], core.hub_device)
    assert result["result"] == "applied", result


async def a_note(core, fields, **columns):
    note_id = new_id()
    data = {"kind": "note", "title": "예전에 저장한 답", "body": "글[^1]", "fields": fields, **columns}
    await sent_mutation(core, {"op": "create", "entity": "item", "id": note_id, "data": data})
    return note_id


async def item(core, item_id):
    return await core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ITEM, item_id)))


async def journal(core):
    """When each purge was, the first first."""
    return [at for (at,) in await core.db.read(lambda snap: snap.execute("SELECT registered_at FROM purge_journal ORDER BY rowid").fetchall())]


class Summarized:
    """Two lectures of a week, each a recording of two segments, the first with a photo; a third a week later, which is
    in no summary; and the answer page of a summary that cites the first lecture alone."""

    def __init__(self, lecture, client):
        self.lecture, self.client = lecture, client

    async def setup(self):
        self.course = await course_of(self.lecture)
        self.sessions, self.recordings = [], []
        for number, (date, photos) in enumerate((("2026-03-02", [(camera_photo(), PHOTO_AT_NS)]), ("2026-03-04", []), ("2026-03-11", []))):
            session = await self.lecture.session(self.course, title=f"{number + 1}주차", date=date)
            segments = ([(30_000 + number * 1000, True)], [(20_000 + number * 1000, True)])
            self.sessions.append(session)
            self.recordings.append(await self.lecture.recording(session, segments=segments, photos=photos))
            await self.lecture.settle()
        confirmation = await self.client.get("/summary", params={"course": self.course, **WEEK})
        self.answer = await self.client.post("/summary", headers=ORIGIN, data=form_of(confirmation, "/summary"))
        assert self.answer.status_code == 200, self.answer.text
        return self

    async def note_of(self, number):
        [note] = [each for each in await self.lecture.artifacts("lecture_note") if each["subject_ref"] == f"item:{self.sessions[number]}"]
        return note

    async def save(self):
        saved = await self.client.post("/ask/note", headers=ORIGIN, data=form_of(self.answer, "/ask/note"))
        assert saved.status_code == 303, saved.text
        [note] = await notes(self.lecture)
        return note

    async def cited(self):
        """The refs of the summary, as a Note saved before the inputs were kept holds them."""
        return json.loads(form_of(self.answer, "/ask/note")["refs"])


@pytest.fixture
def summarized(tmp_path):
    """Opens the Hub of Summarized: async with summarized() as made."""
    @asynccontextmanager
    async def opened():
        async with lecture_hub(tmp_path, answer=writing(CITES_THE_FIRST)) as lecture, admin_client(lecture) as client:
            yield await Summarized(lecture, client).setup()
    return opened


# What a saved answer was written from.

@pytest.mark.parametrize(("lecture", "file"), [(0, 0), (0, 1), (0, 2), (1, 0), (1, 1)],
                         ids=["cited, segment 0", "cited, segment 1", "cited, photo", "sent and not cited, segment 0", "sent and not cited, segment 1"])
async def test_a_saved_summary_is_listed_and_marked_by_a_purge_of_any_file_of_any_lecture_it_was_written_from(summarized, lecture, file):
    async with summarized() as made:
        note = await made.save()
        blob = blobs_of(made.recordings[lecture])[file]
        page = await purge_page(made.client, blob)
        done = await purged(made.client, blob)
        kept = await item(made.lecture.core, note["id"])
        [at] = await journal(made.lecture.core)
        shown = await made.client.get(f"/items/{note['id']}")

    assert listed(page) == {note["id"]: f"{note['title']} 입력 2개 가운데 1개가 지워집니다"}
    assert "1 Notes and cards stay, marked" in done.text
    assert kept["evidence_purged_at"] == at
    assert (kept["body"], kept["fields"]) == (note["body"], note["fields"])
    assert "근거가 purge됐습니다" in shown.text and "입력 2개 가운데 1개" in shown.text and "글은 남아 있습니다" in shown.text


async def test_a_purge_of_what_a_saved_answer_was_not_written_from_neither_lists_nor_marks_it(summarized):
    async with summarized() as made:
        note = await made.save()
        old = await a_note(made.lecture.core, {"refs": await made.cited()})
        plain = await a_note(made.lecture.core, {})
        blob = blobs_of(made.recordings[2])[0]
        page = await purge_page(made.client, blob)
        await purged(made.client, blob)
        kept = [await item(made.lecture.core, each) for each in (note["id"], old, plain)]
        shown = await made.client.get(f"/items/{note['id']}")

    assert listed(page) == {}
    assert not any("evidence_purged_at" in each for each in kept)
    assert "근거가 purge" not in shown.text


async def test_a_listed_answer_the_user_chooses_goes_with_the_purge(summarized):
    async with summarized() as made:
        note = await made.save()
        blob = blobs_of(made.recordings[1])[0]
        done = await purged(made.client, blob, note["id"])
        assert await item(made.lecture.core, note["id"]) is None
    assert "1 Notes and cards and 0 recalls" in done.text


async def test_purging_a_whole_session_lists_the_answer_first_and_counts_on_when_the_next_lecture_goes(summarized):
    async with summarized() as made:
        note = await made.save()
        seen = []
        for recording in made.recordings[1::-1]:
            for blob in blobs_of(recording):
                seen.append(listed(await purge_page(made.client, blob)).get(note["id"]))
                await purged(made.client, blob)
        kept, times = await item(made.lecture.core, note["id"]), await journal(made.lecture.core)
        shown = await made.client.get(f"/items/{note['id']}")

    title = note["title"]
    assert seen == [f"{title} 입력 2개 가운데 1개가 지워집니다", None, f"{title} 입력 2개 가운데 1개가 지워집니다",
                    f"{title} 인용한 파일과 녹음 1개 가운데 1개가 지워집니다", None]
    assert kept["evidence_purged_at"] == times[3], "the last purge that reached it"
    assert "입력 2개 가운데 2개" in shown.text


@pytest.mark.parametrize("cited", [True, False], ids=["cited", "sent and not cited"])
async def test_an_answer_saved_from_ask_is_listed_by_a_purge_of_a_pdf_it_was_sent(tmp_path, cited):
    async with hub(tmp_path, gateway_of=gateway_of(FakeProvider(text="삽입은 O(1)입니다[B:1]."))) as (client, admin):
        await log_in(client)
        await admin.core.db.write(set_up)
        pdfs = [(await material(admin, tmp_path, f"{TERM} {name} 블록", "cloud_allowed"))[0] for name in ("첫", "둘째")]
        other = (await material(admin, tmp_path, "스택 블록", "cloud_allowed"))[0]
        await indexed(admin)
        answer = await asked(client)
        saved = await sent_to(client, answer, "/ask/note")
        note_id = saved.headers["location"].removeprefix("/items/")
        [ref] = (await item(admin.core, note_id))["fields"]["refs"]
        [pdf] = [each for each in pdfs if (each == ref["locators"][0]["blob"]) is cited]
        page, unrelated = await purge_page(client, pdf), await purge_page(client, other)

    assert list(listed(page)) == [note_id] and "입력 2개 가운데 1개가 지워집니다" in page.text
    assert listed(unrelated) == {}


# Notes saved before their inputs were kept.

@pytest.mark.parametrize(("lecture", "file", "found"), [(0, 0, True), (0, 1, True), (0, 2, False), (1, 0, False)],
                         ids=["cited, segment 0", "cited, segment 1", "a photo of the cited recording", "not cited"])
async def test_an_answer_saved_without_its_inputs_is_found_by_what_it_cites_and_the_page_says_that_is_all(summarized, lecture, file, found):
    async with summarized() as made:
        old = await a_note(made.lecture.core, {"refs": await made.cited()})
        blob = blobs_of(made.recordings[lecture])[file]
        page = await purge_page(made.client, blob)
        await purged(made.client, blob)
        kept = await item(made.lecture.core, old)
        shown = await made.client.get(f"/items/{old}")

    assert list(listed(page)) == ([old] if found else [])
    assert f"저장한 답 1개는 {BY_CITATION_ONLY}" in page.text
    assert ("evidence_purged_at" in kept) is found
    assert ("인용한 파일과 녹음 1개 가운데 1개" in shown.text and "글은 남아 있습니다" in shown.text) is found


async def test_the_page_speaks_of_finding_by_citation_only_when_a_note_is_found_so(summarized):
    async with summarized() as made:
        await made.save()
        for fields in ({}, {"refs": []}):
            await a_note(made.lecture.core, fields)
        artifact = await made.note_of(0)
        await a_note(made.lecture.core, {"forked_from_artifact": artifact["id"], "refs": await made.cited()})
        page = await purge_page(made.client, blobs_of(made.recordings[0])[0])
    assert BY_CITATION_ONLY not in page.text and len(listed(page)) == 2


async def test_an_old_answer_that_cites_only_a_photo_is_listed_by_the_recording_the_photo_is_placed_on_too(summarized):
    """Decision 2's cost: the photo's ref names the recording it was taken in, so the recording's purge lists it."""
    async with summarized() as made:
        photo = blobs_of(made.recordings[0], "photo")[0]
        locators = [{"v": 1, "kind": "image_region", "blob": photo, "box": [0, 0, 1, 1]},
                    {"v": 1, "kind": "media_time", "capture": made.recordings[0]["id"], "start_ms": 1000, "end_ms": 1000}]
        old = await a_note(made.lecture.core, {"refs": [{"key": "1", "locators": locators}]})
        pages = [listed(await purge_page(made.client, blob)) for blob in blobs_of(made.recordings[0])]
    line = "예전에 저장한 답 인용한 파일과 녹음 2개 가운데 1개가 지워집니다"
    assert pages == [{old: line}, {old: line}, {old: line}]


# An answer saved after the purge.

async def test_an_answer_saved_from_a_page_opened_before_the_purge_arrives_marked(summarized):
    async with summarized() as made:
        await purged(made.client, blobs_of(made.recordings[1])[0])
        note = await made.save()
        [at] = await journal(made.lecture.core)
        shown = await made.client.get(f"/items/{note['id']}")
    assert note["evidence_purged_at"] == at
    assert "입력 2개 가운데 1개" in shown.text


@pytest.mark.parametrize("backwards", [False, True])
async def test_a_late_answer_is_marked_with_the_last_of_the_purges_that_took_its_inputs(summarized, backwards):
    async with summarized() as made:
        inputs = [(await made.note_of(number))["id"] for number in (0, 1)]
        for recording in made.recordings:
            await purged(made.client, blobs_of(recording)[0])
        first, second, _ = await journal(made.lecture.core)
        late = await item(made.lecture.core, await a_note(made.lecture.core, {"input_artifacts": inputs[::-1] if backwards else inputs}))
        both = await item(made.lecture.core, await a_note(made.lecture.core, {"forked_from_artifact": inputs[1], "input_artifacts": inputs[:1]}))
        one = await item(made.lecture.core, await a_note(made.lecture.core, {"input_artifacts": inputs[:1]}))
    assert first < second
    assert [each["evidence_purged_at"] for each in (late, both, one)] == [second, second, first]


async def test_an_input_the_hub_does_not_know_is_taken_and_counted_as_no_purge(summarized):
    async with summarized() as made:
        purged_input, unknown = (await made.note_of(1))["id"], new_id()
        unmarked = await item(made.lecture.core, await a_note(made.lecture.core, {"input_artifacts": [unknown]}))
        await purged(made.client, blobs_of(made.recordings[1])[0])
        marked = await a_note(made.lecture.core, {"input_artifacts": [purged_input, unknown]})
        shown = await made.client.get(f"/items/{marked}")
    assert "evidence_purged_at" not in unmarked
    assert "입력 2개 가운데 1개" in shown.text


async def test_an_answer_saved_after_the_page_was_drawn_is_marked_by_the_purge_all_the_same(summarized):
    async with summarized() as made:
        blob = blobs_of(made.recordings[1])[0]
        before = await purge_page(made.client, blob)
        note = await made.save()
        await made.client.post(f"/blobs/{blob}/purge", headers=ORIGIN)
        kept = await item(made.lecture.core, note["id"])
    assert listed(before) == {} and "evidence_purged_at" in kept


# What happened to the Note since.

async def test_an_answer_edited_since_or_in_the_trash_is_listed_and_marked(summarized):
    async with summarized() as made:
        note = await made.save()
        core, ref = made.lecture.core, {"entity": "item", "id": note["id"]}
        page = await made.client.get(f"/items/{note['id']}/edit")
        form = form_of(page, f"/items/{note['id']}/edit")
        edited = await made.client.post(f"/items/{note['id']}/edit", headers=ORIGIN, data={**form, "edit.title": "고친 제목", "clear": ["fields.refs", "body"]})
        assert edited.status_code == 303, edited.text
        after = await item(core, note["id"])
        await sent_mutation(core, {"op": "delete", **ref})
        blob = blobs_of(made.recordings[0])[0]
        listing = listed(await purge_page(made.client, blob))
        await purged(made.client, blob)
        kept = await item(core, note["id"])
    assert (after["title"], after["fields"]) == ("고친 제목", {"input_artifacts": note["fields"]["input_artifacts"]})
    assert listing == {note["id"]: "고친 제목 (in the trash) 입력 2개 가운데 1개가 지워집니다"}
    assert {"deleted_at", "evidence_purged_at"} <= kept.keys()


async def test_an_answer_restored_with_its_recording_is_listed_again(summarized, tmp_path):
    async with summarized() as made:
        note = await made.save()
        blob = blobs_of(made.recordings[1])[0]
        await backup.back_up(made.lecture.core, tmp_path / "drive")
        await purged(made.client, blob)
    await backup.restore(tmp_path / "drive", tmp_path / "restored", sync_roots=[])
    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        restored = await item(core, note["id"])
        plan = await core.db.read(lambda snap: purge.plan(snap, blob))
        done = await purge.purge_blob(core.db, core.blobs, blob, hooks=core.purge_hooks)
    assert "evidence_purged_at" not in restored
    assert [each.id for each in plan.dependents] == [note["id"]] == list(done.marked)


# What stays as it was, and what the pages show.

async def test_a_saved_answer_is_neither_one_of_a_sessions_notes_nor_a_card_already_made(summarized):
    async with summarized() as made:
        note = await made.save()
        artifact = await made.note_of(0)
        page = await made.client.get(f"/lectures/{made.sessions[0]}")
        forks = await made.lecture.core.db.read(lambda snap: purge.forks_of(snap, [artifact["id"]]))
        already = await made.lecture.core.db.read(lambda snap: cards.already_made(snap, artifact["id"], {0: {"kind": "flashcard", "title": note["title"], "fields": {}}}))
    assert note["id"] not in page.text and "My notes" not in page.text
    assert (forks, already) == ([], {})


async def test_the_inputs_are_on_no_form_and_not_among_the_values_an_item_page_shows(summarized):
    async with summarized() as made:
        note = await made.save()
        core = made.lecture.core
        proposal = {"action": "create_item", "proposed": {"kind": "note", "title": "제안", "fields": {}}}
        patch = {"action": "patch_item", "proposed": {"id": note["id"], "set": {"title": {"from": "a", "to": "b"}, "fields.input_artifacts": {"from": None, "to": [new_id()]}}}}
        held = [await core.db.read(lambda snap, each=each: item_form.accept(snap, each).held.keys()) for each in (proposal, patch)]
        filled = item_form.prefill({"title": "제안", "fields": note["fields"]}, "note", False)
        pages = [await made.client.get(path) for path in ("/items/new?kind=note", f"/items/{note['id']}/edit", f"/items/{note['id']}")]
    others = {"fields.forked_from_artifact", "fields.refs"}
    assert others <= held[0] and "fields.input_artifacts" not in held[0]
    assert held[1] == {"title"}
    assert "fields.refs" in filled and "fields.input_artifacts" not in filled
    assert all(each.status_code == 200 and "input_artifacts" not in each.text and "refs" in each.text for each in pages)


async def test_the_saved_note_holds_every_artifact_sent_once_and_no_other_input(summarized):
    async with summarized() as made:
        note = await made.save()
        sent = [(await made.note_of(number))["id"] for number in (0, 1)]
        [capture] = {locator["capture"] for ref in note["fields"]["refs"] for locator in ref["locators"]}
    assert note["fields"]["input_artifacts"] == sent
    assert capture == made.recordings[0]["id"]


@pytest.mark.parametrize("change", ["dropped", "emptied", "one fewer", "another", "not a list"])
async def test_a_save_form_whose_inputs_were_changed_is_refused_and_writes_nothing(summarized, change):
    async with summarized() as made:
        form = form_of(made.answer, "/ask/note")
        inputs = json.loads(form["inputs"])
        changed = {"dropped": None, "emptied": "[]", "one fewer": json.dumps(inputs[:1]), "another": json.dumps([*inputs, new_id()]), "not a list": "x"}[change]
        sent = {name: value for name, value in {**form, "inputs": changed}.items() if value is not None}
        answer = await made.client.post("/ask/note", headers=ORIGIN, data=sent)
        assert await notes(made.lecture) == []
    assert answer.status_code == 400


# The Items an accept made (decision 9), and forks.

async def test_the_page_counts_the_items_accepted_from_what_goes_that_stay(summarized):
    async with summarized() as made:
        core = made.lecture.core
        blob = blobs_of(made.recordings[0])[0]
        before = await purge_page(made.client, blob)
        sha = blobs_of(made.recordings[0], "photo")[0]
        for number in range(2):
            task = new_id()
            await sent_mutation(core, {"op": "create", "entity": "item", "id": task, "data": {"kind": "task", "title": f"과제 {number}", "fields": {"progress": "inbox"}}})
            for to in {f"blob:{sha}", f"attachment:{made.recordings[0]['attachments'][2]['id']}"}:
                await sent_mutation(core, {"op": "create", "entity": "relation", "id": f"item:{task}|evidence|{to}", "data": {"from": f"item:{task}", "type": "evidence", "to": to}})
        photo = await purge_page(made.client, sha)
        recording = await purge_page(made.client, blob)
        await purged(made.client, sha)
        stays = await item(core, task)
    assert "수락해 만든 Item 2개는 남습니다" in photo.text
    assert all("수락해 만든" not in each.text for each in (before, recording))
    assert "evidence_purged_at" not in stays


@pytest.mark.parametrize("kind", ["note", "flashcard"])
async def test_a_fork_and_a_card_a_purge_marked_say_so_on_their_page(summarized, kind):
    async with summarized() as made:
        artifact = await made.note_of(2)
        forked = await a_note(made.lecture.core, {"forked_from_artifact": artifact["id"]}, kind=kind)
        before = await made.client.get(f"/items/{forked}")
        await purged(made.client, blobs_of(made.recordings[2])[1])
        after = await made.client.get(f"/items/{forked}")
    assert "근거가 purge됐습니다" not in before.text
    assert "근거가 purge됐습니다" in after.text and "입력 1개 가운데 1개" in after.text and "글은 남아 있습니다" in after.text
