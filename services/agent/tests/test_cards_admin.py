"""Flashcards on the admin listener (#66 decisions 1, 4, 5 and 8): made of a note's questions, reviewed and counted."""

import re
from datetime import UTC, datetime, timedelta

import pytest
from lecture_harness import admin_client, answering, block, form_of, lecture_hub
from sim_device import SimDevice, sim_hub
from sync_client import Waking
from test_admin import ORIGIN, hub, log_in
from test_lecture_admin import EVIL
from test_planner_admin import at
from test_review_admin import an_item, row

from campuslife_hub import cards, mutations
from campuslife_hub.clock import instant
from campuslife_hub.devices import DeviceSettings
from campuslife_hub.host import Hosted
from campuslife_hub.item_form import new_id
from campuslife_hub.redaction import Redactor
from campuslife_hub.store import Entity
from campuslife_hub.sync_devices import sync_app

NOW = datetime(2026, 3, 2, 0, 30, tzinfo=UTC)
"""Monday 2026-03-02 09:30 in Asia/Seoul."""
QUESTION, QUIZ = "삽입 뒤 트리가 한쪽으로 기울면 무엇이 느려지는가?", "균형 잡힌 이진 탐색 트리의 탐색 시간은?"
COURSE = {"kind": "course", "title": "자료구조", "fields": {}}


def card(title, course=None, **data):
    return {"kind": "flashcard", "title": title, "fields": {"course_id": course} if course else {}, **data}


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
    assert found[QUESTION]["fields"] == {**shared, "refs": [{"key": "1", "locators": blocks[2]["refs"]}]}
    assert "body" not in found[QUESTION]
    assert found[QUIZ]["fields"] == {**shared, "refs": [{"key": "1", "locators": blocks[3]["refs"]}],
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


def test_a_footnote_mark_the_model_wrote_is_taken_out_and_a_quiz_that_is_none_makes_no_card():
    quiz = {"block_type": "quiz", "refs": [], "text": "시간은?[^3]", "payload": {"choices": ["O(1)[^1]", "O(n)"], "answer": 1, "explanation": "[^2]"}}

    assert cards.data_of(quiz, "a", None) == {
        "kind": "flashcard", "title": "시간은?", "fields": {"forked_from_artifact": "a", "mcq": {"choices": ["O(1)", "O(n)"], "answer": 1}}}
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
    assert asked(first)[0] == mine and asked(last) is None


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
    async with hub(tmp_path, clock=at(NOW + timedelta(hours=1))) as (client, admin):
        await log_in(client)
        course = await an_item(admin, COURSE)
        early, new = await an_item(admin, card("이른 카드", course)), await an_item(admin, card("새 카드", course))
        await an_item(admin, card("다른 과목", await an_item(admin, {**COURSE, "title": "운영체제"})))
        await recalled(admin, early, "good", NOW)
        for title, due_at in (("중간고사", "2026-03-03T01:00:00.000Z"), ("지난 시험", "2026-03-01T01:00:00.000Z")):
            await an_item(admin, {"kind": "exam", "title": title, "starts_at": due_at, "fields": {"course_id": course}})
        page = await client.get("/cards")
        link = re.search(r'<a href="/cards/review(\?[^"]*)">', section(page, "exams")).group(1).replace("&amp;", "&")
        _, review = await started(client, link)
        seen = set()
        while asked(review):
            seen.add(asked(review)[0])
            review = await client.get((await rated(client, review, "good")).headers["location"])
        kept = await admin.core.db.read(lambda snap: cards.deck(snap))

    assert "중간고사" in section(page, "exams") and "지난 시험" not in page.text
    assert seen == {early, new}
    [after] = [each.schedule for each in kept if each.item["id"] == early]
    assert (after.next_on, after.reps) == ("2026-03-03", 1)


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
