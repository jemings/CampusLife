"""Flashcards on the admin listener (#66 decisions 1, 4, 5 and 8): made of a note's questions, reviewed and counted."""

import asyncio
import html
import json
import re
import unicodedata
from datetime import UTC, datetime, timedelta
from pathlib import Path

import pytest
from campuslife_contracts import contract_root
from campuslife_contracts.review_vectors import discover_cards_vectors
from lecture_harness import admin_client, answering, block, form_of, lecture_hub
from sim_device import SimDevice, sim_hub
from sync_client import Waking
from test_admin import ORIGIN, hub, log_in
from test_lecture_admin import EVIL
from test_planner_admin import at
from test_review_admin import an_item, row

from campuslife_hub import cards, created, mutations, store
from campuslife_hub.clock import instant
from campuslife_hub.devices import DeviceSettings
from campuslife_hub.host import Hosted
from campuslife_hub.item_form import derived, new_id
from campuslife_hub.redaction import Redactor
from campuslife_hub.store import Entity, EntityRef
from campuslife_hub.sync_devices import sync_app

NOW = datetime(2026, 3, 2, 0, 30, tzinfo=UTC)
"""Monday 2026-03-02 09:30 in Asia/Seoul."""
QUESTION, QUIZ = "삽입 뒤 트리가 한쪽으로 기울면 무엇이 느려지는가?", "균형 잡힌 이진 탐색 트리의 탐색 시간은?"
COURSE = {"kind": "course", "title": "자료구조", "fields": {}}


def card(title, course=None, **data):
    return {"kind": "flashcard", "title": title, "fields": {"course_id": course} if course else {}, **data}


def exam(title, course, starts_at):
    return {"kind": "exam", "title": title, "fields": {"course_id": course}, **({"starts_at": starts_at} if starts_at else {})}


async def recalled(admin, item_id, rating, moment):
    data = {"item_id": item_id, "rating": rating, "at": instant(moment)}
    [result] = await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "recall", "id": new_id(), "data": data}],
                                     admin.core.hub_device)
    assert result["result"] == "applied", result


async def recalls(admin):
    return await admin.core.db.read(lambda snap: [
        dict(zip(("item_id", "rating", "at"), found, strict=True)) for found in snap.execute(
            "SELECT item_id, json_extract(data, '$.rating'), json_extract(data, '$.at') FROM recalls ORDER BY 3")])


def section(page, name):
    found = re.search(rf'<section id="{name}">(.*?)</section>', page.text, re.S)
    return found.group(1) if found else ""


def links(page, name):
    return [found.replace("&amp;", "&") for found in re.findall(r'<a href="(/cards/review[^"]*)">', section(page, name) if name else page.text)]


def titles(page, name):
    return re.findall(r'<a href="/items/[^"]*">([^<]*)</a>', section(page, name))


def boxes(page):
    """Each block the session page offers a card of: its text and whether it is chosen already."""
    form = re.search(r'<form method="post" action="/lectures/[^"]*/cards">(.*?)</form>', page.text, re.S)
    return [(text.strip(), "checked" in attributes) for attributes, text in
            re.findall(r'<input type="checkbox" name="block"([^>]*)>([^<]*)', form.group(1))] if form else None


async def started(client, query=""):
    """The first page of a new review: where it is and what it shows."""
    begun = await client.get(f"/cards/review{query}")
    assert begun.status_code == 303, begun.text
    return begun.headers["location"], await client.get(begun.headers["location"])


def asked(page):
    """The card a review page asks of: the id its form names, and its hidden fields; None when the review is over."""
    found = re.search(r'<form method="post" action="/cards/([^"/]*)/recall">', page.text)
    return (found.group(1), form_of(page, f"/cards/{found.group(1)}/recall")) if found else None


async def rated(client, page, rating):
    card_id, form = asked(page)
    return await client.post(f"/cards/{card_id}/recall", data={**form, "rating": rating}, headers=ORIGIN)


async def make(client, session, form, *blocks):
    return await client.post(f"/lectures/{session}/cards", headers=ORIGIN, data={**form, "block": list(blocks)})


async def drawn_form(client, session):
    """The hidden fields of the session page's Make cards form, a name drawn more than once with all its values."""
    text = (await client.get(f"/lectures/{session}")).text
    found = re.search(rf'<form method="post" action="/lectures/{session}/cards">(.*?)</form>', text, re.S).group(1)
    fields: dict = {}
    for name, value in re.findall(r'<input type="hidden" name="([^"]*)" value="([^"]*)">', found):
        fields.setdefault(name, []).append(value)
    return fields


async def flashcards(lecture):
    return [item for item in await lecture.items() if item["kind"] == "flashcard" and "deleted_at" not in item]


async def changed(lecture, *writes):
    results = await mutations.apply(lecture.core.db, [{"mutation_id": new_id(), "entity": "item", **write} for write in writes], lecture.core.hub_device)
    assert [result["result"] for result in results] == ["applied"] * len(writes), results


async def noted(lecture, session=None):
    session = session or await lecture.session()
    await lecture.recording(session)
    await lecture.settle()
    return session


# Decision 1: Make cards, on the session's page.

async def test_the_session_page_offers_a_card_of_each_question_and_quiz_and_makes_the_chosen_ones(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        course = await lecture.course()
        session = await noted(lecture, await lecture.session(course))
        [note] = await lecture.artifacts("lecture_note")
        blocks = (await lecture.body(note))["blocks"]
        async with admin_client(lecture) as client:
            page = await client.get(f"/lectures/{session}")
            made = await client.post(f"/lectures/{session}/cards", headers=ORIGIN,
                                     data={**form_of(page, f"/lectures/{session}/cards"), "block": ["2", "3"]})
            after = await client.get(f"/lectures/{session}")
        found = {item["title"]: item for item in await lecture.items() if item["kind"] == "flashcard"}

    assert boxes(page) == [(QUESTION, True), (QUIZ, True)]
    assert (made.status_code, made.headers["location"]) == (303, f"/lectures/{session}#cards")
    shared = {"course_id": course, "forked_from_artifact": note["id"]}
    assert found[QUESTION]["fields"] == {**shared, "forked_from_block": blocks[2]["id"], "refs": [{"key": "1", "locators": blocks[2]["refs"]}]}
    assert "body" not in found[QUESTION]
    assert found[QUIZ]["fields"] == {**shared, "forked_from_block": blocks[3]["id"], "refs": [{"key": "1", "locators": blocks[3]["refs"]}],
                                     "mcq": {"choices": ["O(1)", "O(log n)"], "answer": 1}}
    assert found[QUIZ]["body"] == "높이가 log n이다."
    assert boxes(after) == [(QUESTION, False), (QUIZ, False)]
    assert after.text.count("already made") == 2 and f'href="/items/{found[QUIZ]["id"]}"' in after.text


async def test_the_form_sent_twice_makes_nothing_twice_and_a_block_chosen_the_second_time_is_made_then(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/cards")
            answers = [await client.post(f"/lectures/{session}/cards", headers=ORIGIN, data={**form, "block": chosen})
                       for chosen in (["2"], ["2"], ["2", "3"])]
        made = sorted(item["title"] for item in await lecture.items() if item["kind"] == "flashcard")

    assert [answer.status_code for answer in answers] == [303] * 3
    assert made == sorted([QUESTION, QUIZ])


async def test_a_card_in_the_trash_is_not_already_made_and_one_whose_front_the_user_edited_is(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/cards")
            await client.post(f"/lectures/{session}/cards", headers=ORIGIN, data={**form, "block": ["2", "3"]})
            ids = {item["title"]: item["id"] for item in await lecture.items() if item["kind"] == "flashcard"}
            results = await mutations.apply(lecture.core.db, [
                {"mutation_id": new_id(), "op": "delete", "entity": "item", "id": ids[QUESTION]},
                {"mutation_id": new_id(), "op": "patch", "entity": "item", "id": ids[QUIZ], "set": {"title": {"from": QUIZ, "to": "탐색 시간은?"}}},
            ], lecture.core.hub_device)
            page = await client.get(f"/lectures/{session}")

    assert [result["result"] for result in results] == ["applied"] * 2
    assert boxes(page) == [(QUESTION, True), (QUIZ, False)]


async def test_a_block_another_tab_made_a_card_of_since_is_skipped_and_the_rest_is_made(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            first, second, third = [await drawn_form(client, session) for _ in range(3)]
            await make(client, session, first, "2")
            some = await make(client, session, second, "2", "3")
            after_some = sorted(item["title"] for item in await flashcards(lecture))
            none = await make(client, session, third, "2", "3")
            sent_again = await make(client, session, second, "2", "3")
        made = sorted(item["title"] for item in await flashcards(lecture))

    assert some.status_code == 200 and "1 card made." in some.text
    assert "1 skipped: a card of it was made after this form was drawn" in some.text and QUESTION in some.text
    assert none.status_code == 409 and "No card was made." in none.text and "2 skipped" in none.text
    assert "1 skipped" in sent_again.text
    assert after_some == made == sorted([QUESTION, QUIZ])


async def test_two_tabs_sent_at_once_make_each_card_once(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            forms = [await drawn_form(client, session) for _ in range(4)]
            answers = await asyncio.gather(*(make(client, session, form, "2", "3") for form in forms))
        made = await flashcards(lecture)

    assert sorted(answer.status_code for answer in answers) == [303, 409, 409, 409]
    assert len(made) == 2


async def test_a_block_drawn_as_already_made_and_chosen_on_purpose_is_made_again(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            await make(client, session, await drawn_form(client, session), "2")
            form = await drawn_form(client, session)
            answers = [await make(client, session, form, "2") for _ in range(2)]
        made = await flashcards(lecture)

    assert [answer.status_code for answer in answers] == [303, 303]
    assert [item["title"] for item in made] == [QUESTION] * 2


async def test_the_old_form_after_its_card_was_trashed_says_so_and_makes_none(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            form = await drawn_form(client, session)
            await make(client, session, form, "2")
            [made] = await flashcards(lecture)
            await changed(lecture, {"op": "delete", "id": made["id"]})
            again = await make(client, session, form, "2")
            with_another = await make(client, session, form, "2", "3")
        left = await flashcards(lecture)

    assert again.status_code == 409 and "No card was made." in again.text
    assert "is in the trash" in again.text and f'href="/items/{made["id"]}"' in again.text
    assert with_another.status_code == 200 and "1 card made." in with_another.text and "is in the trash" in with_another.text
    assert [item["title"] for item in left] == [QUIZ]


async def test_the_old_form_after_the_course_changed_and_its_card_was_trashed_says_so_and_makes_none(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        first, second = await lecture.course("첫 과목"), await lecture.course("둘째 과목")
        session = await noted(lecture, await lecture.session(first))
        async with admin_client(lecture) as client:
            form = await drawn_form(client, session)
            await make(client, session, form, "2")
            [made] = await flashcards(lecture)
            await changed(lecture, {"op": "patch", "id": session, "set": {"fields.course_id": {"from": first, "to": second}}},
                          {"op": "delete", "id": made["id"]})
            again = await make(client, session, form, "2")
        assert await flashcards(lecture) == []

    assert again.status_code == 409 and "is in the trash" in again.text and f'href="/items/{made["id"]}"' in again.text


async def test_a_question_the_note_holds_twice_is_chosen_once_at_first(tmp_path):
    same = {"choices": ["O(1)", "O(n)"], "answer": 1}
    note = {"blocks": [block("question", "왜?", "B:1"), block("question", "왜?", "B:2"), block("quiz", "왜?", "B:1", **same), block("quiz", "왜?", "B:2", **same)],
            "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(note)) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            drawn = boxes(await client.get(f"/lectures/{session}"))

    assert drawn == [("왜?", True), ("왜?", False), ("왜?", True), ("왜?", False)]


async def test_a_session_in_the_trash_makes_no_card_and_says_why(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            form = await drawn_form(client, session)
            await changed(lecture, {"op": "delete", "id": session})
            answer = await make(client, session, form, "2")
        made = await flashcards(lecture)

    assert (answer.status_code, made) == (409, []) and "in the trash" in answer.text


async def test_a_batch_refused_in_part_is_no_success_and_names_what_was_refused(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            form = await drawn_form(client, session)
            await changed(lecture, {"op": "create", "id": derived(form["seed"][0], "card", 3), "data": {"kind": "note", "title": "other", "fields": {}}})
            answer = await make(client, session, form, "2", "3")
        made = await flashcards(lecture)

    assert answer.status_code == 409 and "id_reuse" in answer.text and "1 card made." in answer.text
    assert [item["title"] for item in made] == [QUESTION]


async def test_an_edited_card_is_still_already_made_after_the_sessions_course_changed(tmp_path):
    """Neither the course nor the user's edits of the card count, its own course and choices among them."""
    async with lecture_hub(tmp_path) as lecture:
        first, second = await lecture.course("자료구조"), await lecture.course("알고리즘")
        session = await noted(lecture, await lecture.session(first))
        async with admin_client(lecture) as client:
            await make(client, session, await drawn_form(client, session), "2", "3")
            ids = {item["title"]: item["id"] for item in await flashcards(lecture)}
            await changed(
                lecture,
                {"op": "patch", "id": ids[QUIZ], "set": {
                    "title": {"from": QUIZ, "to": "탐색 시간은?"}, "fields.course_id": {"from": first, "to": second},
                    "fields.mcq": {"from": {"choices": ["O(1)", "O(log n)"], "answer": 1}, "to": {"choices": ["O(n)", "O(log n)"], "answer": 1}}}},
                {"op": "patch", "id": session, "set": {"fields.course_id": {"from": first, "to": second}}},
            )
            page = await client.get(f"/lectures/{session}")

    assert boxes(page) == [(QUESTION, False), (QUIZ, False)]


async def test_quizzes_of_one_text_with_other_choices_or_another_answer_are_different_cards(tmp_path):
    text = "다음 중 옳은 것은?"
    note = {"blocks": [
        block("quiz", text, "B:1", choices=["가", "나"], answer=0), block("quiz", text, "B:1", choices=["다", "라"], answer=0),
        block("quiz", text, "B:1", choices=["가", "나"], answer=1), block("question", text, "B:1"),
        block("quiz", text, "B:2", choices=["가", "나"], answer=0, explanation="같은 문제"),
    ], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(note)) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            await make(client, session, await drawn_form(client, session), "0")
            page = await client.get(f"/lectures/{session}")

    assert [chosen for _, chosen in boxes(page)] == [False, True, True, True, False]


async def test_a_card_edited_into_another_question_of_the_note_is_still_the_one_it_was_made_of(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            await make(client, session, await drawn_form(client, session), "3")
            [made] = await flashcards(lecture)
            await changed(lecture, {"op": "patch", "id": made["id"], "set": {
                "title": {"from": QUIZ, "to": QUESTION}, "fields.mcq": {"from": made["fields"]["mcq"], "to": None}}})
            page = await client.get(f"/lectures/{session}")

    assert boxes(page) == [(QUESTION, True), (QUIZ, False)]


async def test_a_card_another_client_made_of_the_note_is_known_by_its_question(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        [note] = await lecture.artifacts("lecture_note")
        await changed(lecture, {"op": "create", "id": new_id(), "data": {"kind": "flashcard", "title": QUESTION, "fields": {"forked_from_artifact": note["id"]}}})
        async with admin_client(lecture) as client:
            page = await client.get(f"/lectures/{session}")

    assert boxes(page) == [(QUESTION, False), (QUIZ, True)]


async def test_an_edited_card_is_known_by_the_block_it_names_and_not_by_what_it_was_created_as(tmp_path):
    """#236 decision 2: a card another device made, of data the Hub would not have written, and edited since."""
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        [note] = await lecture.artifacts("lecture_note")
        [quiz] = [each for each in (await lecture.body(note))["blocks"] if each["block_type"] == "quiz"]
        fields = {"forked_from_artifact": note["id"], "forked_from_block": quiz["id"]}
        await changed(lecture, {"op": "create", "id": new_id(), "data": {"kind": "flashcard", "title": "탐색은 얼마나 걸리는가?", "fields": fields}})
        [made] = await flashcards(lecture)
        await changed(lecture, {"op": "patch", "id": made["id"], "set": {"title": {"from": made["title"], "to": QUESTION}}})
        async with admin_client(lecture) as client:
            page = await client.get(f"/lectures/{session}")

    assert boxes(page) == [(QUESTION, True), (QUIZ, False)]


async def test_the_cards_made_here_name_their_blocks_which_no_form_or_page_shows(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        [note] = await lecture.artifacts("lecture_note")
        ids = {each["text"]: each["id"] for each in (await lecture.body(note))["blocks"]}
        async with admin_client(lecture) as client:
            await make(client, session, await drawn_form(client, session), "2", "3")
            made = await flashcards(lecture)
            pages = [await client.get(path) for path in ("/items/new?kind=flashcard", f"/items/{made[0]['id']}/edit", f"/items/{made[0]['id']}")]

    assert {item["title"]: item["fields"].get("forked_from_block") for item in made} == {QUESTION: ids[QUESTION], QUIZ: ids[QUIZ]}
    assert [each.status_code for each in pages] == [200] * 3
    assert not [each for each in pages if "forked_from_block" in each.text or ids[QUESTION] in each.text]


async def test_the_cards_made_before_a_card_named_its_block_are_still_already_made(db):
    """The rows are those the Hub of 9c246544 wrote: it made both cards, then the quiz's card was edited (its text, choices
    and course) and the session went to another course."""
    old = json.loads((Path(__file__).parent / "fixtures" / "cards_made_before_blocks.json").read_text(encoding="utf-8"))

    def stored(tx):
        for each in old["items"]:
            tx.execute("INSERT INTO items (id, data) VALUES (?, ?)", (each["id"], each["data"]))
        for each in old["created_content"]:
            tx.execute("INSERT INTO created_content (entity, id, content_sha256) VALUES (?, ?, ?)", (each["entity"], each["id"], each["content_sha256"]))

    await db.write(stored)
    offered = {ordinal: data for ordinal, block in enumerate(old["blocks"])
               if (data := cards.data_of(block, old["artifact_id"], old["course_id"])) is not None}
    made = await db.read(lambda snap: cards.already_made(snap, old["artifact_id"], offered))

    assert all("forked_from_block" in data["fields"] for data in offered.values())
    assert {offered[ordinal]["title"]: item["title"] for ordinal, item in made.items()} == {QUESTION: QUESTION, QUIZ: "탐색 시간은?"}


NOTE, OTHER_COURSE = "0f8fad5b-d9cb-469f-a165-70867728950e", "7c9e6679-7425-40de-944b-e07fc1f90ae7"
ASKED = {"id": "ab" * 32, "block_type": "question", "text": QUESTION, "refs": []}


def unnamed(title=QUESTION, *, created_in=None, now_in=None, first=QUESTION):
    """A card of ASKED from before a card named its block, created in one course and edited since: its row and what it was
    created as."""
    course = {"course_id": created_in} if created_in else {}
    item = {"id": new_id(), "kind": "flashcard", "schema_version": 1, "title": title, "rev": 1,
            "fields": {"forked_from_artifact": NOTE, **({"course_id": now_in} if now_in else {})}}
    return item, {"kind": "flashcard", "title": first, "fields": {"forked_from_artifact": NOTE, **course}}


async def already_made_of(db, *made, course_id):
    """The cards of made the block ASKED has, with the session in course_id."""
    def stored(tx):
        for item, first in made:
            ref = EntityRef(Entity.ITEM, item["id"])
            store.write(tx, ref, item)
            created.remember_create(tx, ref, first)

    await db.write(stored)
    return await db.read(lambda snap: cards.already_made(snap, NOTE, {0: cards.data_of(ASKED, NOTE, course_id)}))


async def test_an_edited_card_made_in_no_course_is_already_made_after_it_and_its_session_got_one(db):
    item, first = unnamed("고친 질문", now_in=OTHER_COURSE)

    assert await already_made_of(db, (item, first), course_id=new_id()) == {0: item}


async def test_an_edited_card_is_already_made_though_the_course_it_was_made_in_is_gone(db):
    """Neither the session nor any row of a course names it any more: the card alone does."""
    item, first = unnamed("고친 질문", created_in=OTHER_COURSE, now_in=OTHER_COURSE)

    assert await already_made_of(db, (item, first), course_id=None) == {0: item}


async def test_of_two_cards_of_one_question_the_one_made_first_is_named(db):
    made = [unnamed(), unnamed(), unnamed()]

    assert await already_made_of(db, *made, course_id=None) == {0: made[0][0]}


CARDS_VECTORS = discover_cards_vectors(contract_root())


@pytest.mark.parametrize("vector", CARDS_VECTORS, ids=[f"cards/{vector.name}" for vector in CARDS_VECTORS])
async def test_the_cards_of_the_contract_vector(db, vector):
    """#236 decision 4: every client makes the cards the Hub makes of a note, and knows the ones made."""
    case = json.loads(vector.path.read_text(encoding="utf-8"))
    note = case["artifact_id"]

    def stored(tx):
        for data in case["cards"]:
            store.write(tx, EntityRef(Entity.ITEM, data["id"]), data)

    await db.write(stored)
    offered = {block["id"]: data for block in case["blocks"] if (data := cards.data_of(block, note, case["course_id"])) is not None}
    assert offered == case["expected"]["data"]
    assert list(cards.made_of(case["cards"], note, offered)) == case["expected"]["made"]
    assert list(await db.read(lambda snap: cards.already_made(snap, note, offered))) == case["expected"]["made"]


async def test_a_note_without_a_question_offers_no_cards(tmp_path):
    note = {"blocks": [block("paragraph", "질문이 없는 노트", "B:1")], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(note)) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            page = await client.get(f"/lectures/{session}")

    assert boxes(page) is None and "질문이 없는 노트" in page.text


@pytest.mark.parametrize(("change", "status"), [
    ({"block": []}, 400), ({"block": ["0"]}, 400), ({"block": ["99"]}, 400), ({"block": ["x"]}, 400), ({"seed": "x"}, 400), ({"artifact": new_id()}, 404),
], ids=["none-chosen", "a-heading", "no-such-block", "not-a-number", "no-seed", "another-note"])
async def test_a_form_the_page_did_not_draw_makes_no_card(tmp_path, change, status):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/cards")
            answer = await client.post(f"/lectures/{session}/cards", headers=ORIGIN, data={**form, "block": ["2"], **change})
        made = [item for item in await lecture.items() if item["kind"] == "flashcard"]

    assert (answer.status_code, made) == (status, [])


def test_a_card_is_written_in_nfc_whatever_the_note_was_written_in():
    decomposed = unicodedata.normalize("NFD", "가나")
    quiz = {"id": "ab" * 32, "block_type": "quiz", "refs": [], "text": decomposed, "payload": {"choices": [decomposed, "O(n)"], "answer": 0, "explanation": decomposed}}

    made = cards.data_of(quiz, "a", None)

    assert (made["title"], made["body"], made["fields"]["mcq"]["choices"][0]) == ("가나", "가나", "가나")


def test_a_footnote_mark_the_model_wrote_is_taken_out_and_a_quiz_that_is_none_makes_no_card():
    quiz = {"id": "ab" * 32, "block_type": "quiz", "refs": [], "text": "시간은?[^3]", "payload": {"choices": ["O(1)[^1]", "O(n)"], "answer": 1, "explanation": "[^2]"}}

    assert cards.data_of(quiz, "a", None) == {
        "kind": "flashcard", "title": "시간은?",
        "fields": {"forked_from_artifact": "a", "forked_from_block": "ab" * 32, "mcq": {"choices": ["O(1)", "O(n)"], "answer": 1}}}
    for payload in (None, {"choices": ["하나"], "answer": 0}, {"choices": ["O(1)", "[^1]"], "answer": 0}, {"choices": ["O(1)", "O(n)"], "answer": 2}):
        assert cards.data_of({**quiz, "payload": payload}, "a", None) is None
    assert cards.data_of({"block_type": "question", "refs": [], "text": "[^1]"}, "a", None) is None
    assert cards.data_of({"block_type": "paragraph", "refs": [], "text": "문단"}, "a", None) is None


# Decision 4: what is due, by the Hub's clock in Seoul.

@pytest.mark.parametrize(("now", "due"), [
    (datetime(2026, 3, 2, 14, 59, 59, tzinfo=UTC), ["새 카드"]),
    (datetime(2026, 3, 2, 15, 0, tzinfo=UTC), ["새 카드", "어제 본 카드"]),
], ids=["23:59:59-in-seoul", "midnight-in-seoul"])
async def test_a_card_is_due_from_the_day_its_schedule_names_in_seoul_and_a_new_one_at_once(tmp_path, now, due):
    async with hub(tmp_path, clock=at(now)) as (client, admin):
        await log_in(client)
        await an_item(admin, card("새 카드"))
        await recalled(admin, await an_item(admin, card("어제 본 카드")), "good", NOW)
        page = await client.get("/cards")
        shown = set()
        _, review = await started(client)
        while asked(review):
            shown.add((await row(admin, Entity.ITEM, asked(review)[0]))["title"])
            review = await client.get((await rated(client, review, "good")).headers["location"])

    assert sorted(titles(page, "due")) == sorted(due)
    assert shown == set(due)


async def test_a_card_in_the_trash_is_neither_due_nor_reviewed_nor_often_wrong(tmp_path):
    async with hub(tmp_path, clock=at(NOW + timedelta(days=9))) as (client, admin):
        await log_in(client)
        gone = await an_item(admin, card("지운 카드"))
        await recalled(admin, gone, "again", NOW)
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "delete", "entity": "item", "id": gone}], admin.core.hub_device)
        page = await client.get("/cards")
        _, review = await started(client, "?all=1")

    assert "지운 카드" not in page.text and asked(review) is None


async def test_the_course_filter_keeps_that_courses_cards_on_the_page_and_in_the_review(tmp_path):
    async with hub(tmp_path, clock=at(NOW)) as (client, admin):
        await log_in(client)
        course, other = await an_item(admin, COURSE), await an_item(admin, {**COURSE, "title": "운영체제"})
        mine = await an_item(admin, card("스택", course))
        await an_item(admin, card("페이지", other))
        await an_item(admin, card("과목 없음"))
        everything, filtered = await client.get("/cards"), await client.get(f"/cards?course={course}")
        _, first = await started(client, f"?course={course}")
        last = await client.get((await rated(client, first, "good")).headers["location"])

    assert sorted(titles(everything, "due")) == ["과목 없음", "스택", "페이지"]
    assert titles(filtered, "due") == ["스택"]
    assert links(filtered, "due") == [f"/cards/review?course={course}"]
    assert f"/cards/review?course={course}&all=1" in links(filtered, None)
    assert asked(first)[0] == mine and asked(last) is None


async def test_with_nothing_due_the_page_says_how_many_cards_there_are_and_when_the_next_is_due(tmp_path):
    async with hub(tmp_path, clock=at(NOW + timedelta(hours=1))) as (client, admin):
        await log_in(client)
        nothing = await client.get("/cards")
        course, empty = await an_item(admin, COURSE), await an_item(admin, {**COURSE, "title": "운영체제"})
        for title, of, days in (("스택", course, 6), ("큐", course, 3), ("과목 없음", None, 0)):
            made = await an_item(admin, card(title, of))
            await recalled(admin, made, "good", NOW - timedelta(days=days))
            if days:
                await recalled(admin, made, "good", NOW)
        everything, of_course, of_empty = [await client.get(f"/cards{query}") for query in ("", f"?course={course}", f"?course={empty}")]

    assert "No cards yet" in section(nothing, "due") and "Make cards" in section(nothing, "due")
    assert "No card is due. You have 3 cards; the next one is due on 2026-03-03." in section(everything, "due")
    assert links(everything, "due") == ["/cards/review?all=1"]
    assert "You have 2 cards; the next one is due on 2026-03-08." in section(of_course, "due")
    assert links(of_course, "due") == [f"/cards/review?course={course}&all=1"]
    assert "No cards of this course yet" in section(of_empty, "due") and links(of_empty, None) == []


async def test_a_card_whose_next_day_no_calendar_holds_is_never_due(tmp_path):
    async with hub(tmp_path, clock=at(NOW)) as (client, admin):
        await log_in(client)
        made, at_the_end = await an_item(admin, card("마지막 날")), {"id": new_id(), "rating": "good", "at": "9999-12-31T14:59:59.999Z"}
        await admin.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.RECALL, at_the_end["id"]), {**at_the_end, "item_id": made}))
        page = await client.get("/cards")
        _, review = await started(client)

    assert titles(page, "due") == [] and asked(review) is None
    assert "You have 1 card; none has a day to come." in section(page, "due")


async def test_the_cards_often_got_wrong_come_by_their_lapses(tmp_path):
    async with hub(tmp_path, clock=at(NOW + timedelta(days=5))) as (client, admin):
        await log_in(client)
        for title, ratings in (("한 번", ["again"]), ("세 번", ["again"] * 3), ("맞힘", ["good"])):
            made = await an_item(admin, card(title))
            for day, rating in enumerate(ratings):
                await recalled(admin, made, rating, NOW + timedelta(days=day))
        page = await client.get("/cards")

    assert titles(page, "wrong") == ["세 번", "한 번"]


# The review: the answer hidden until asked, and one recall however often the form is sent.

async def test_a_card_shows_its_front_and_hides_its_answer_and_the_four_buttons_until_asked(tmp_path):
    async with hub(tmp_path, clock=at(NOW)) as (client, admin):
        await log_in(client)
        await an_item(admin, {"kind": "flashcard", "title": "탐색 시간은?", "body": "높이가 log n이다.", "fields": {"mcq": {"choices": ["O(1)", "O(log n)"], "answer": 1}}})
        _, page = await started(client)

    front, _, hidden = page.text.partition("<details><summary>답 보기</summary>")
    answer = hidden.partition("</details>")[0]
    assert "탐색 시간은?" in front and "<li>O(1)</li><li>O(log n)</li>" in front
    assert "높이가" not in front and 'name="rating"' not in front
    assert "2. O(log n)" in answer and "높이가 log n이다." in answer
    assert re.findall(r'<button name="rating" value="([a-z]*)">', hidden) == ["again", "hard", "good", "easy"]


async def test_a_question_card_shows_the_evidence_it_rests_on_and_claims_no_answer(tmp_path):
    async with lecture_hub(tmp_path) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/cards")
            await client.post(f"/lectures/{session}/cards", headers=ORIGIN, data={**form, "block": ["2"]})
            [made] = [item for item in await lecture.items() if item["kind"] == "flashcard"]
            _, page = await started(client)
            item_page = (await client.get(f"/items/{made['id']}")).text

    front, _, answer = page.text.partition("<details><summary>답 보기</summary>")
    assert "<audio" in answer and "ms 동안 말한 내용" in answer and "<audio" not in front
    assert "This card has no written answer" in answer
    assert "<audio" in item_page and "<h2>Cited</h2>" in item_page


async def test_a_rating_is_a_recall_at_the_hubs_clock_and_goes_on_to_the_next_card(tmp_path):
    async with hub(tmp_path, clock=at(NOW)) as (client, admin):
        await log_in(client)
        both = {await an_item(admin, card("하나")), await an_item(admin, card("둘"))}
        _, first = await started(client)
        answer = await rated(client, first, "hard")
        second = await client.get(answer.headers["location"])
        over = await client.get((await rated(client, second, "easy")).headers["location"])
        written = await recalls(admin)

    assert answer.status_code == 303 and {asked(first)[0], asked(second)[0]} == both
    assert {(each["item_id"], each["rating"], each["at"]) for each in written} == {
        (asked(first)[0], "hard", instant(NOW)), (asked(second)[0], "easy", instant(NOW))}
    assert asked(over) is None and "No more cards" in over.text


async def test_a_rating_sent_twice_counts_once_and_goes_on_as_the_first_did(tmp_path):
    clock = at(NOW)
    async with hub(tmp_path, clock=clock) as (client, admin):
        await log_in(client)
        await an_item(admin, card("하나"))
        _, page = await started(client)
        first = await rated(client, page, "good")
        clock.now += timedelta(seconds=2)
        second = await rated(client, page, "good")
        changed = await rated(client, page, "again")
        written = await recalls(admin)

    assert (first.status_code, second.status_code, second.headers["location"]) == (303, 303, first.headers["location"])
    assert changed.status_code == 409 and "Good" in changed.text
    assert [(each["rating"], each["at"]) for each in written] == [("good", instant(NOW))]


async def test_going_back_in_an_exam_review_shows_the_rating_given_and_asks_no_second_one(tmp_path):
    async with hub(tmp_path, clock=at(NOW)) as (client, admin):
        await log_in(client)
        await an_item(admin, card("하나"))
        where, page = await started(client, "?all=1")
        await rated(client, page, "again")
        back = await client.get(where)
        _, anew = await started(client, "?all=1")

    assert asked(back) is None and "You rated it Again in this review." in back.text
    assert asked(anew) is not None


async def test_the_next_card_of_one_already_rated_is_the_one_after_it(tmp_path):
    async with hub(tmp_path, clock=at(NOW)) as (client, admin):
        await log_in(client)
        await an_item(admin, card("하나"))
        await an_item(admin, card("둘"))
        where, first = await started(client, "?all=1")
        second = await client.get((await rated(client, first, "good")).headers["location"])
        back = await client.get(where)
        onward = await client.get(re.search(r'<a href="([^"]*)">Next card</a>', back.text).group(1).replace("&amp;", "&"))

    assert asked(back) is None and asked(onward)[0] == asked(second)[0] != asked(first)[0]


async def test_skipping_a_card_leaves_it_due_and_a_new_review_starts_over(tmp_path):
    async with hub(tmp_path, clock=at(NOW)) as (client, admin):
        await log_in(client)
        only = await an_item(admin, card("하나"))
        _, page = await started(client)
        over = await client.get(re.search(r'<a href="([^"]*)">Skip</a>', page.text).group(1).replace("&amp;", "&"))
        _, again = await started(client)
        written = await recalls(admin)

    assert asked(over) is None and asked(again)[0] == only and written == []


@pytest.mark.parametrize("change", [{"rating": "perfect"}, {"rating": ""}, {"run": "x"}, {"course": "x"}])
async def test_a_rating_the_page_did_not_draw_is_refused(tmp_path, change):
    async with hub(tmp_path, clock=at(NOW)) as (client, admin):
        await log_in(client)
        await an_item(admin, card("하나"))
        _, page = await started(client)
        card_id, form = asked(page)
        answer = await client.post(f"/cards/{card_id}/recall", data={**form, "rating": "good", **change}, headers=ORIGIN)
        written = await recalls(admin)

    assert (answer.status_code, written) == (400, [])


async def test_rating_a_card_that_is_gone_says_so_and_goes_on(tmp_path):
    async with hub(tmp_path, clock=at(NOW)) as (client, admin):
        await log_in(client)
        await an_item(admin, card("하나"))
        _, page = await started(client)
        answer = await client.post(f"/cards/{new_id()}/recall", data={**asked(page)[1], "rating": "good"}, headers=ORIGIN)

    assert answer.status_code == 409 and "no longer holds this card" in answer.text and "/cards/review?" in answer.text


async def test_a_review_with_a_query_it_cannot_read_is_refused(tmp_path):
    async with hub(tmp_path, clock=at(NOW)) as (client, _):
        await log_in(client)
        answers = [await client.get(path) for path in ("/cards?course=x", "/cards/review?course=x", "/cards/review?run=x", f"/cards/review?run={new_id()}&after=x")]

    assert [answer.status_code for answer in answers] == [400] * 4


# Decision 8: the review before an exam.

async def test_the_review_before_an_exam_takes_every_card_of_its_course_and_leaves_the_schedule_of_an_early_pass(tmp_path):
    """Several cards before their day: a review that fell back to what is due after the first rating would miss some,
    whichever id comes first."""
    async with hub(tmp_path, clock=at(NOW + timedelta(hours=1))) as (client, admin):
        await log_in(client)
        course = await an_item(admin, COURSE)
        early = {await an_item(admin, card(f"이른 카드 {n}", course)) for n in range(3)}
        new = await an_item(admin, card("새 카드", course))
        await an_item(admin, card("다른 과목", await an_item(admin, {**COURSE, "title": "운영체제"})))
        for each in early:
            await recalled(admin, each, "good", NOW)
        await an_item(admin, exam("중간고사", course, "2026-03-03T01:00:00.000Z"))
        page = await client.get("/cards")
        [link] = links(page, "exams")
        _, review = await started(client, link.removeprefix("/cards/review"))
        seen = []
        while asked(review):
            seen.append(asked(review)[0])
            review = await client.get((await rated(client, review, "good")).headers["location"])
        kept = await admin.core.db.read(lambda snap: cards.deck(snap))

    assert "Review all 4" in section(page, "exams")
    assert sorted(seen) == sorted(early | {new})
    assert {(each.schedule.next_on, each.schedule.reps) for each in kept if each.item["id"] in early} == {("2026-03-03", 1)}


async def test_the_exams_listed_are_those_of_today_or_later_of_the_course_shown_and_out_of_the_trash(tmp_path):
    async with hub(tmp_path, clock=at(NOW)) as (client, admin):
        await log_in(client)
        course, other = await an_item(admin, COURSE), await an_item(admin, {**COURSE, "title": "운영체제"})
        for title, of, starts_at in (("어제 시험", course, "2026-03-01T14:59:59.999Z"), ("오늘 시험", course, "2026-03-01T15:00:00.000Z"),
                                     ("다른 과목 시험", other, "2026-03-09T01:00:00.000Z"), ("날짜 없는 시험", course, None)):
            await an_item(admin, exam(title, of, starts_at))
        gone = await an_item(admin, exam("지운 시험", course, "2026-03-09T01:00:00.000Z"))
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "delete", "entity": "item", "id": gone}], admin.core.hub_device)
        everything, filtered = await client.get("/cards"), await client.get(f"/cards?course={course}")

    def listed(page):
        return re.findall(r"<td>([^<]*시험)</td>", section(page, "exams"))

    assert listed(everything) == ["오늘 시험", "다른 과목 시험", "날짜 없는 시험"]
    assert listed(filtered) == ["오늘 시험", "날짜 없는 시험"]


# Protections shared with the rest of the local UI.

async def test_card_text_with_markup_is_escaped_on_every_page_that_shows_it(tmp_path):
    async with hub(tmp_path, clock=at(NOW)) as (client, admin):
        await log_in(client)
        course = await an_item(admin, {**COURSE, "title": EVIL})
        made = await an_item(admin, {"kind": "flashcard", "title": EVIL, "body": EVIL, "fields": {"course_id": course, "mcq": {"choices": [EVIL, "b"], "answer": 0}}})
        await recalled(admin, made, "again", NOW - timedelta(days=3))
        await an_item(admin, {"kind": "exam", "title": EVIL, "starts_at": "2026-03-03T01:00:00.000Z", "fields": {"course_id": course}})
        pages = [await client.get("/cards"), await client.get(f"/cards?course={course}"), (await started(client))[1]]

    for page in pages:
        assert "<script>" not in page.text and "<img src=x" not in page.text, page.text
        assert page.text.count("&lt;script&gt;") >= 3


async def test_a_blocks_text_with_markup_is_escaped_in_the_make_cards_form(tmp_path):
    note = {"blocks": [block("question", EVIL, "B:1")], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(note)) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            page = await client.get(f"/lectures/{session}")

    assert len(boxes(page)) == 1 and "<script>" not in page.text


async def test_a_blocks_text_with_markup_is_escaped_where_the_answer_names_it(tmp_path):
    note = {"blocks": [block("question", EVIL, "B:1"), block("question", f"{EVIL} 2", "B:1")], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(note)) as lecture:
        session = await noted(lecture)
        async with admin_client(lecture) as client:
            first, second = await drawn_form(client, session), await drawn_form(client, session)
            await make(client, session, first, "0")
            skipped = await make(client, session, second, "0", "1")
            for made in await flashcards(lecture):
                await changed(lecture, {"op": "delete", "id": made["id"]})
            lost = await make(client, session, first, "0")

    assert "skipped" in skipped.text and "is in the trash" in lost.text
    for answer in (skipped, lost):
        assert EVIL not in answer.text and html.escape(EVIL) in answer.text


async def test_the_card_pages_need_a_login_and_their_forms_the_local_origin(tmp_path):
    async with hub(tmp_path, clock=at(NOW)) as (client, admin):
        paths = [("GET", "/cards"), ("GET", "/cards/review"), ("POST", f"/cards/{new_id()}/recall"), ("POST", f"/lectures/{new_id()}/cards")]
        outside = [(await client.request(method, path, headers=ORIGIN)).status_code for method, path in paths]
        await log_in(client)
        foreign = [(await client.post(path, headers={"origin": "http://evil.test"})).status_code for method, path in paths if method == "POST"]
        planner = await client.get("/planner")

    assert set(outside) <= {303, 401} and len(set(outside[2:])) == 1 and foreign == [403, 403]
    assert '<a href="/cards">Cards</a>' in planner.text


async def test_the_listener_behind_tailscale_serve_has_no_card_pages_even_for_a_paired_device(tmp_path):
    """The app the host serves on the sync port, not one a test puts together."""
    async with sim_hub(tmp_path) as served:
        served.app = sync_app(Hosted(served.core, Waking(), Redactor(), DeviceSettings()))
        phone = await SimDevice(served, "phone").pair()
        assert (await phone._send("GET", "/v1/hub")).status_code == 200
        answers = [await phone._send(method, path) for method, path in (
            ("GET", "/cards"), ("GET", "/cards/review"), ("POST", f"/cards/{new_id()}/recall"), ("POST", f"/lectures/{new_id()}/cards"))]

    assert [answer.status_code for answer in answers] == [404] * 4
