"""The summary of a period on the admin listener (#66 decision 9): what a fake provider got, what was asked first, and
what is kept."""

import asyncio
import hashlib
import html
import json
import re
import unicodedata
from datetime import UTC, date, datetime
from decimal import Decimal

import pytest
from fake_provider import KEY as PROVIDER_KEY
from fake_provider import LLM, PRICES, FakeProvider
from lecture_harness import admin_client, answering, block, form_of, lecture_hub, new_id
from test_admin import ORIGIN, hub, log_in
from test_lecture_admin import EVIL
from test_planner_admin import at
from test_qa import CUT

from campuslife_contracts import canonical_json, validate
from campuslife_hub import audit, lectures, mutations, purge, qa, store, summaries
from campuslife_hub.agenda import DateRange
from campuslife_hub.audit import AuditEvent
from campuslife_hub.providers import Capability, ProviderFailed, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.providers.keys import KeyStore
from campuslife_hub.store import Entity, EntityRef

KEY = re.compile(r"summary:[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
SUMMARY = "첫 강의는 삽입을 다룬다[B:1]. 이어서 회전을 다룬다[B:2]."
EMPTY = "노트가 빈 강의"
PLAIN = {"blocks": [block("paragraph", "본문", "B:1")], "suggestions": []}
WEEK = {"from": "2026-03-02", "to": "2026-03-08"}


def writing(summary=SUMMARY):
    """A model that writes each lecture a note of its title, and summary of a period."""
    def answer(capability, payload):
        if capability is Capability.GENERATE and payload.schema is not None:
            title = re.search(r"^Lecture: (.*)$", payload.text, re.M).group(1)
            if title == EMPTY:
                return json.dumps({"blocks": [], "suggestions": []})
            return json.dumps({"blocks": [block("heading", f"{title} 제목줄"), block("paragraph", f"{title} 본문줄", "B:1")], "suggestions": []}, ensure_ascii=False)
        return answering(qa=summary)(capability, payload)
    return answer


async def course_of(lecture, title="자료구조", policy="cloud_allowed"):
    """A course whose default cloud_policy is policy, or none with None."""
    return await lecture._created({"kind": "course", "title": title, "fields": {"default_cloud_policy": policy} if policy else {}})


class Course:
    """A course whose lectures each have a recording of their own bytes, so a policy or a purge reaches one of them."""

    def __init__(self, lecture, course_id):
        self.lecture, self.id, self.count = lecture, course_id, 0

    async def lecture_on(self, date, title, *, note=True):
        session = await self.lecture.session(self.id, title=title, date=date)
        if note:
            await self.recorded(session)
        return session

    async def recorded(self, session):
        self.count += 1
        capture = await self.lecture.recording(session, segments=([(30_000 + self.count * 1000, True)],))
        await self.lecture.settle()
        return capture

    async def note_of(self, session):
        [note] = [each for each in await self.lecture.artifacts("lecture_note") if each["subject_ref"] == f"item:{session}"]
        return note


async def two_lectures(lecture):
    course = Course(lecture, await course_of(lecture))
    first = await course.lecture_on("2026-03-02", "1주차 삽입")
    second = await course.lecture_on("2026-03-04", "2주차 회전")
    return course, first, second


async def narrowed(lecture, session, policy="local_only"):
    def write(tx):
        ref = f"item:{session}"
        captures = [row[0].partition(":")[2] for row in tx.execute("SELECT json_extract(data, '$.from') FROM relations WHERE json_extract(data, '$.to') = ?", (ref,))]
        rows = [json.loads(data) for (data,) in tx.execute("SELECT data FROM attachments WHERE capture_id IN (SELECT value FROM json_each(?)) OR id IN (SELECT value FROM json_each(?))",
                                                           (json.dumps(captures), json.dumps(captures)))]
        assert rows
        for row in rows:
            store.write(tx, EntityRef(Entity.ATTACHMENT, row["id"]), {**row, "cloud_policy": policy})
    await lecture.core.db.write(write)


async def patched(lecture, item_id, changes):
    [result] = await mutations.apply(lecture.core.db, [{"mutation_id": new_id(), "op": "patch", "entity": "item", "id": item_id, "set": changes}], lecture.core.hub_device)
    assert result["result"] == "applied", result


async def asking(lecture, course, stored, asked):
    """An open conflict that asks for asked as the course's default, which stays stored."""
    lost = next(each for each in ("blocked", "local_only", "cloud_allowed") if each not in (stored, asked))
    [result] = await mutations.apply(lecture.core.db, [{"mutation_id": new_id(), "op": "patch", "entity": "item", "id": course,
                                                        "set": {"fields.default_cloud_policy": {"from": lost, "to": asked}}}], lecture.core.hub_device)
    assert result["result"] == "conflict", result
    assert (await lecture.item(course))["fields"].get("default_cloud_policy") == stored


async def previewed(client, course, **period):
    return await client.get("/summary", params={"course": course.id, **WEEK, **period})


async def sent(client, page):
    return await client.post("/summary", headers=ORIGIN, data=form_of(page, "/summary"))


def asked(lecture):
    """The prompts of summaries the provider got: a note's prompt has a schema."""
    return [payload for payload in lecture.sent(Capability.GENERATE) if payload.schema is None]


async def logged(lecture):
    """The provider entries of summaries in the audit log."""
    entries = await lecture.core.db.read(audit.entries)
    return [entry for entry in entries if entry.event in (AuditEvent.PROVIDER_SEND, AuditEvent.PROVIDER_RESULT) and str(entry.details["job_key"]).startswith("summary:")]


async def approvals(lecture):
    return await lecture.core.db.read(lambda snap: snap.execute("SELECT job_key, kind FROM provider_approvals ORDER BY 2").fetchall())


async def notes(lecture):
    return [item for item in await lecture.items() if item["kind"] == "note"]


def listed(page, name="notes"):
    """The notes the page says go, each with what it says of it; or, named stay, those of which nothing goes."""
    found = re.search(rf'<ul id="{name}">(.*?)</ul>', page.text, re.S)
    return [html.unescape(re.sub(r"\s+", " ", re.sub("<[^>]+>", "", row))).strip() for row in re.findall(r"<li>(.*?)</li>", found.group(1), re.S)] if found else []


# Rule 2: what is confirmed, and that it goes once.

async def test_the_page_says_what_goes_to_whom_and_at_what_cost_and_sends_nothing(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, first, second = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
        assert asked(lecture) == [] and await logged(lecture) == [] and await approvals(lecture) == []

    assert page.status_code == 200
    assert listed(page) == ["2026-03-02 1주차 삽입", "2026-03-04 2주차 회전"]
    assert f'href="/lectures/{first}"' in page.text and f'href="/lectures/{second}"' in page.text
    assert "자료구조" in page.text and "<td>fake</td>" in page.text and "<td>fake-llm</td>" in page.text
    assert "<td>outside this computer</td>" in page.text and "선택지와 답" in page.text
    form = form_of(page, "/summary")
    assert KEY.fullmatch(form["key"]) and Decimal(form["approve_usd"]) > 0 and f"<td>{form['approve_usd']}</td>" in page.text


async def test_a_confirmed_summary_sends_the_notes_blocks_and_shows_the_answer_with_its_evidence(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, first, second = await two_lectures(lecture)
        ids = [(await course.note_of(session))["id"] for session in (first, second)]
        before = len(await lecture.items()), len(await lecture.artifacts())
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            answer = await sent(client, page)
            costs = await client.get("/costs?month=2026-03")
        assert (len(await lecture.items()), len(await lecture.artifacts())) == before
        [prompt] = asked(lecture)
        send, result = await logged(lecture)

    assert re.findall(r"^.*[제목본문]줄$", prompt.text, re.M) == [
        "(2026-03-02 1주차 삽입) 1주차 삽입 제목줄", "[B:1] (2026-03-02 1주차 삽입) 1주차 삽입 본문줄",
        "(2026-03-04 2주차 회전) 2주차 회전 제목줄", "[B:2] (2026-03-04 2주차 회전) 2주차 회전 본문줄"]
    assert "2026-03-02 to 2026-03-08" in prompt.text and "자료구조" in prompt.text
    assert answer.status_code == 200 and "첫 강의는 삽입을 다룬다<sup>" in answer.text and answer.text.count('<li id="cite-') == 2
    assert (send.event, result.event) == (AuditEvent.PROVIDER_SEND, AuditEvent.PROVIDER_RESULT)
    assert send.details["inputs"] == [*(f"artifact:{note}" for note in ids), f"item:{course.id}", f"item:{first}", f"item:{second}"]
    assert send.details["job_key"] == form_of(page, "/summary")["key"]
    logs = json.dumps([send.details, result.details], ensure_ascii=False)
    assert "주차" not in logs and "자료구조" not in logs
    assert re.search(r"<td>Period summaries</td><td>1</td>", costs.text)


async def test_a_send_the_settings_ask_about_is_approved_by_the_one_confirmation(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        await lecture.core.db.write(lambda tx: provider_settings.set_confirm_each_send(tx, True))
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            answer = await sent(client, page)
        assert len(asked(lecture)) == 1
        assert await approvals(lecture) == [(form_of(page, "/summary")["key"], "confirmation")]
    assert "첫 강의는" in answer.text


async def test_a_send_past_the_budget_says_so_and_goes_once_that_is_approved_too(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)

        def strict(tx):
            provider_settings.set_confirm_each_send(tx, True)
            provider_settings.set_budget(tx, monthly_usd=Decimal("0.0001"), job_cap_usd=None)
        await lecture.core.db.write(strict)
        async with admin_client(lecture) as client:
            first = await previewed(client, course)
            second = await sent(client, first)
            assert asked(lecture) == []
            answer = await sent(client, second)
        assert len(asked(lecture)) == 1
        assert [kind for _, kind in await approvals(lecture)] == ["budget", "confirmation"]
    assert "budget" in second.text and listed(second) == listed(first)
    assert "첫 강의는" in answer.text


@pytest.mark.parametrize("change", [{"key": ""}, {"key": "qa:" + new_id()}, {"approval": "all"}, {"approve_usd": "-1"}, {"from": ""}])
async def test_a_send_the_page_did_not_draw_is_refused(tmp_path, change):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            form = form_of(await previewed(client, course), "/summary")
            answer = await client.post("/summary", headers=ORIGIN, data={**form, **change})
        assert answer.status_code == 400 and asked(lecture) == [] and await approvals(lecture) == []


async def test_a_key_the_hub_would_not_draw_now_sends_nothing_and_is_asked_about_anew(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            form = form_of(await previewed(client, course), "/summary")
            answer = await client.post("/summary", headers=ORIGIN, data={**form, "key": f"summary:{new_id()}"})
        assert asked(lecture) == []
    assert "changed since" in answer.text and form_of(answer, "/summary") == form


async def test_a_double_click_sends_once_and_both_show_the_answer_and_save_one_note(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        reached, go = asyncio.Event(), asyncio.Event()

        async def on_call():
            reached.set()
            await go.wait()
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            lecture.provider.on_call = on_call
            clicks = [asyncio.create_task(sent(client, page)) for _ in range(2)]
            await asyncio.wait_for(reached.wait(), 10)
            await asyncio.sleep(0.05)
            go.set()
            answers = await asyncio.gather(*clicks)
            saved = [await client.post("/ask/note", headers=ORIGIN, data=form_of(answer, "/ask/note")) for answer in answers]
        assert len(asked(lecture)) == 1
        assert len(await notes(lecture)) == 1
    assert all(answer.status_code == 200 and "첫 강의는" in answer.text for answer in answers)
    assert saved[0].status_code == 303 and "sent before" in saved[1].text.lower()


async def test_the_click_whose_browser_went_away_does_not_stop_the_send_for_the_other(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        reached, go = asyncio.Event(), asyncio.Event()

        async def on_call():
            reached.set()
            await go.wait()
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            lecture.provider.on_call = on_call
            gone = asyncio.create_task(sent(client, page))
            await asyncio.wait_for(reached.wait(), 10)
            gone.cancel()
            await asyncio.gather(gone, return_exceptions=True)
            stays = asyncio.create_task(sent(client, page))
            await asyncio.sleep(0.05)
            go.set()
            answer = await stays
        assert len(asked(lecture)) == 1
    assert "첫 강의는" in answer.text


async def test_the_old_form_sent_again_says_it_was_sent_even_after_the_hub_restarted_and_a_new_page_draws_a_new_key(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            page, tab = await previewed(client, course), await previewed(client, course)
            await sent(client, page)
            back, other_tab = await sent(client, page), await sent(client, tab)
        async with admin_client(lecture) as client:
            restarted = await sent(client, page)
            assert len(asked(lecture)) == 1
            again = await previewed(client, course)
            answer = await sent(client, again)
        assert len(asked(lecture)) == 2
        assert len({entry.details["job_key"] for entry in await logged(lecture)}) == 2
    for each in (back, other_tab, restarted):
        assert each.status_code == 409 and "already sent" in each.text and '<a href="/summary?' in each.text
    assert "sent before" in again.text and "sent before" not in page.text
    assert "첫 강의는" in answer.text


async def test_a_send_cut_off_before_its_answer_is_not_sent_again_by_itself_and_says_the_answer_is_not_known(tmp_path):
    async def cut_off():
        raise asyncio.CancelledError
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            lecture.provider.on_call = cut_off
            await asyncio.gather(sent(client, page), return_exceptions=True)
            lecture.provider.on_call = None
            assert len(asked(lecture)) == 1
            old = await sent(client, page)
            again = await previewed(client, course)
        assert len(asked(lecture)) == 1
    assert old.status_code == 409 and "not known whether" in old.text
    assert "not known whether" in again.text and form_of(again, "/summary")["key"] != form_of(page, "/summary")["key"]


@pytest.mark.parametrize("change", ["price", "model", "provider"])
async def test_a_cost_or_a_provider_changed_since_the_page_is_asked_about_anew(tmp_path, change):
    elsewhere = FakeProvider(name="elsewhere", answer=writing())
    async with lecture_hub(tmp_path, answer=writing(), others=(elsewhere,)) as lecture:
        course, *_ = await two_lectures(lecture)
        KeyStore(lecture.core.layout.provider_keys).store("elsewhere", PROVIDER_KEY)

        def write(tx):
            if change == "price":
                provider_settings.set_price(tx, LLM, "output_tokens", Decimal("0.000003"))
            else:
                other = Route(LLM.provider, "fake-other") if change == "model" else Route("elsewhere", LLM.model)
                provider_settings.allow(tx, other.provider, True)
                provider_settings.set_route(tx, Capability.GENERATE, other)
                for unit, price in PRICES.items():
                    provider_settings.set_price(tx, other, unit, price)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await lecture.core.db.write(write)
            answer = await sent(client, page)
        assert asked(lecture) == [] and elsewhere.calls == []
    assert "changed since" in answer.text and form_of(answer, "/summary") != form_of(page, "/summary")


async def test_a_note_written_again_after_the_page_was_drawn_is_asked_about_anew(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, first, _ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            takes = await lecture.gateway.takes(Capability.GENERATE)
            await lecture.core.db.write(lambda tx: lectures.regenerate(tx, lecture.registry, first, new_id(), takes=takes, blobs=lecture.core.blobs))
            await lecture.settle()
            answer = await sent(client, page)
        assert len([note for note in await lecture.artifacts("lecture_note") if note["subject_ref"] == f"item:{first}"]) == 2
        assert asked(lecture) == []
    assert "changed since" in answer.text


async def test_a_lecture_renamed_after_the_page_was_drawn_is_asked_about_anew(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, first, _ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await patched(lecture, first, {"title": {"from": "1주차 삽입", "to": "9주차 삽입"}})
            answer = await sent(client, page)
        assert asked(lecture) == []
    assert "changed since" in answer.text


async def test_a_budget_used_up_after_the_page_was_drawn_is_asked_about_before_the_send(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await lecture.core.db.write(lambda tx: provider_settings.set_budget(tx, monthly_usd=Decimal("0.0001"), job_cap_usd=None))
            answer = await sent(client, page)
        assert asked(lecture) == [] and await approvals(lecture) == []
    assert "monthly budget" in answer.text and form_of(answer, "/summary")["approval"] == "budget"


async def test_a_route_changed_as_it_goes_does_not_change_whom_it_goes_to(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        generate = lecture.gateway.generate

        def moved(tx):
            other = Route(LLM.provider, "fake-other")
            provider_settings.set_route(tx, Capability.GENERATE, other)
            for unit, price in PRICES.items():
                provider_settings.set_price(tx, other, unit, price)

        async def late(*args, **kwargs):
            await lecture.core.db.write(moved)
            return await generate(*args, **kwargs)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            monkeypatch.setattr(lecture.gateway, "generate", late)
            await sent(client, page)
    assert [model for capability, model, payload, _ in lecture.provider.calls if capability is Capability.GENERATE and payload.schema is None] == ["fake-llm"]


async def test_a_price_that_is_not_known_is_said_and_sent_once_that_is_confirmed(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        await lecture.core.db.write(lambda tx: tx.execute("DELETE FROM provider_prices WHERE model = ?", (LLM.model,)))
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            answer = await sent(client, page)
        assert len(asked(lecture)) == 1
    assert "at a price that is not known" in page.text and form_of(page, "/summary")["approve_usd"] == "" and "첫 강의는" in answer.text


# Rule 1: the policy of every note.

async def test_a_note_the_policy_blocks_is_counted_before_anything_goes_and_named_nowhere(tmp_path):
    async with lecture_hub(tmp_path, answer=writing("삽입을 다룬다[B:1].")) as lecture:
        course, _, second = await two_lectures(lecture)
        hidden_note = await course.note_of(second)
        await narrowed(lecture, second)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            answer = await sent(client, page)
        [prompt] = asked(lecture)
        entries = await logged(lecture)
    assert "1개 제외" in page.text and "1개 제외" in answer.text and listed(page) == ["2026-03-02 1주차 삽입"]
    logs = json.dumps([entry.details for entry in entries], ensure_ascii=False)
    for text in (page.text, prompt.text, prompt.instructions, answer.text, logs):
        assert "2주차" not in text and "회전" not in text and hidden_note["id"] not in text


async def test_a_local_provider_takes_a_local_only_note_and_no_blocked_one(tmp_path):
    inside = FakeProvider(name="inside", local=True, answer=writing("안에서 요약[B:1]."))
    async with lecture_hub(tmp_path, answer=writing(), others=(inside,)) as lecture:
        course, first, second = await two_lectures(lecture)
        await narrowed(lecture, first, "local_only")
        await narrowed(lecture, second, "blocked")
        await lecture.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, Route("inside", "small")))
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            assert inside.calls == []
            await sent(client, page)
        assert asked(lecture) == []
    [(_, _, prompt, _)] = inside.calls
    assert "1주차" in prompt.text and "2주차" not in prompt.text and "1개 제외" in page.text
    assert "<td>on this computer</td>" in page.text


async def test_with_every_note_blocked_nothing_is_offered_to_send(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, first, second = await two_lectures(lecture)
        await narrowed(lecture, first)
        await narrowed(lecture, second, "blocked")
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
        assert asked(lecture) == []
    assert "2개 제외" in page.text and "Nothing to summarize" in page.text and 'action="/summary"' not in page.text and "주차" not in page.text


async def test_a_policy_narrowed_after_the_page_was_drawn_wins_and_is_asked_about_anew(tmp_path):
    async with lecture_hub(tmp_path, answer=writing("요약[B:1].")) as lecture:
        course, _, second = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await narrowed(lecture, second)
            anew = await sent(client, page)
            assert asked(lecture) == []
            answer = await sent(client, anew)
        [prompt] = asked(lecture)
    assert "changed since" in anew.text and "1개 제외" in anew.text and "2주차" not in anew.text
    assert "요약" in answer.text and "2주차" not in prompt.text


async def test_a_blocked_note_added_after_the_page_was_drawn_is_told_of_before_anything_goes(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await narrowed(lecture, await course.lecture_on("2026-03-06", "3주차 삭제"))
            answer = await sent(client, page)
        assert asked(lecture) == []
    assert "제외" not in page.text and "1개 제외" in answer.text and "3주차" not in answer.text


async def test_a_policy_narrowed_after_the_hub_last_looked_is_stopped_by_the_gateway(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, _, second = await two_lectures(lecture)
        generate = lecture.gateway.generate

        async def late(*args, **kwargs):
            await narrowed(lecture, second)
            return await generate(*args, **kwargs)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            monkeypatch.setattr(lecture.gateway, "generate", late)
            answer = await sent(client, page)
        assert asked(lecture) == [] and await logged(lecture) == []
    assert "Nothing was sent" in answer.text and "1개 제외" in answer.text and "2주차" not in answer.text


# The names: they go only where the course's own default policy lets them.

@pytest.mark.parametrize("policy", [None, "local_only", "blocked"])
async def test_the_names_of_a_course_whose_default_keeps_them_in_stay_and_its_allowed_notes_go_under_their_dates(tmp_path, policy):
    async with lecture_hub(tmp_path, answer=answering(PLAIN, qa="요약[B:1].")) as lecture:
        course = Course(lecture, await course_of(lecture, "비밀 과목", policy))
        await course.lecture_on("2026-03-02", "비밀 강의")
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            answer = await sent(client, page)
        [prompt] = asked(lecture)
        logs = json.dumps([entry.details for entry in await logged(lecture)], ensure_ascii=False)
    assert "비밀" not in prompt.text and "비밀" not in prompt.instructions and "비밀" not in logs
    assert "[B:1] (2026-03-02) 본문" in prompt.text and "2026-03-02 to 2026-03-08" in prompt.text
    assert "이름은 보내지 않습니다" in page.text and listed(page) == ["2026-03-02 비밀 강의"]
    assert "비밀 과목" in answer.text


async def test_the_names_go_where_the_default_allows_and_the_page_does_not_say_they_stay(tmp_path):
    async with lecture_hub(tmp_path, answer=answering(PLAIN, qa="요약[B:1].")) as lecture:
        course = Course(lecture, await course_of(lecture, "열린 과목"))
        await course.lecture_on("2026-03-02", "열린 강의")
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await sent(client, page)
        [prompt] = asked(lecture)
    assert "Course: 열린 과목" in prompt.text and "(2026-03-02 열린 강의) 본문" in prompt.text and "이름은 보내지 않습니다" not in page.text


@pytest.mark.parametrize(("policy", "goes"), [(None, True), ("local_only", True), ("blocked", False)])
async def test_a_provider_on_this_computer_gets_the_names_a_local_only_default_allows(tmp_path, policy, goes):
    inside = FakeProvider(name="inside", local=True, text="요약[B:1].")
    async with lecture_hub(tmp_path, answer=answering(PLAIN), others=(inside,)) as lecture:
        course = Course(lecture, await course_of(lecture, "비밀 과목", policy))
        await course.lecture_on("2026-03-02", "비밀 강의")
        await lecture.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, Route("inside", "small")))
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await sent(client, page)
    [(_, _, prompt, _)] = inside.calls
    assert ("비밀 과목" in prompt.text, "비밀 강의" in prompt.text, "이름은 보내지 않습니다" in page.text) == (goes, goes, not goes)


async def test_a_default_narrowed_after_the_page_was_drawn_is_asked_about_anew(tmp_path):
    async with lecture_hub(tmp_path, answer=answering(PLAIN, qa="요약[B:1].")) as lecture:
        course = Course(lecture, await course_of(lecture, "비밀 과목"))
        await course.lecture_on("2026-03-02", "비밀 강의")
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await patched(lecture, course.id, {"fields.default_cloud_policy": {"from": "cloud_allowed", "to": "blocked"}})
            answer = await sent(client, page)
        assert asked(lecture) == []
    assert "changed since" in answer.text and "이름은 보내지 않습니다" in answer.text


async def test_the_page_says_a_name_written_in_a_note_goes_though_the_names_do_not(tmp_path):
    note = {"blocks": [block("paragraph", "비밀 과목의 첫 시간", "B:1")], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(note, qa="요약[B:1].")) as lecture:
        course = Course(lecture, await course_of(lecture, "비밀 과목", "local_only"))
        await course.lecture_on("2026-03-02", "비밀 강의")
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await sent(client, page)
        [prompt] = asked(lecture)
    assert "이름은 보내지 않습니다" in page.text and "노트의 글에 적힌 이름은 그대로 갑니다" in page.text
    assert "(2026-03-02) 비밀 과목의 첫 시간" in prompt.text and "Course:" not in prompt.text and "비밀 강의" not in prompt.text


@pytest.mark.parametrize("asks", ["blocked", "local_only", None])
async def test_an_open_conflict_that_asks_for_a_stricter_default_keeps_the_names_in_and_the_page_says_it_is_why(tmp_path, asks):
    async with lecture_hub(tmp_path, answer=answering(PLAIN, qa="요약[B:1].")) as lecture:
        course = Course(lecture, await course_of(lecture, "비밀 과목"))
        await course.lecture_on("2026-03-02", "비밀 강의")
        await asking(lecture, course.id, "cloud_allowed", asks)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await sent(client, page)
        [prompt] = asked(lecture)
    assert "비밀" not in prompt.text and "[B:1] (2026-03-02) 본문" in prompt.text
    assert "이름은 보내지 않습니다" in page.text and f"an open conflict asks for {asks or 'local_only'}" in page.text
    assert '<a href="/conflicts">Conflicts page</a>' in page.text


async def test_the_page_names_no_conflict_when_the_default_itself_keeps_the_names_in(tmp_path):
    async with lecture_hub(tmp_path, answer=answering(PLAIN)) as lecture:
        course = Course(lecture, await course_of(lecture, "비밀 과목", "local_only"))
        await course.lecture_on("2026-03-02", "비밀 강의")
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
    assert "이름은 보내지 않습니다" in page.text and "conflict asks" not in page.text


async def test_a_default_narrowed_as_the_summary_goes_sends_nothing_and_is_asked_about_anew(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, answer=answering(PLAIN, qa="요약[B:1].")) as lecture:
        course = Course(lecture, await course_of(lecture, "비밀 과목"))
        await course.lecture_on("2026-03-02", "비밀 강의")
        generate = lecture.gateway.generate

        async def late(*args, **kwargs):
            await patched(lecture, course.id, {"fields.default_cloud_policy": {"from": "cloud_allowed", "to": "blocked"}})
            return await generate(*args, **kwargs)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            monkeypatch.setattr(lecture.gateway, "generate", late)
            anew = await sent(client, page)
            assert asked(lecture) == [] and await logged(lecture) == []
            monkeypatch.setattr(lecture.gateway, "generate", generate)
            answer = await sent(client, anew)
        [prompt] = asked(lecture)
    assert "changed since" in anew.text and "이름은 보내지 않습니다" in anew.text
    assert "요약" in answer.text and "비밀" not in prompt.text


async def test_a_default_narrowed_as_the_page_is_drawn_draws_the_page_without_the_names(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, answer=answering(PLAIN, qa="요약[B:1].")) as lecture:
        course = Course(lecture, await course_of(lecture, "비밀 과목"))
        await course.lecture_on("2026-03-02", "비밀 강의")
        judge, judged = lecture.gateway.judge, []

        async def late(*args, **kwargs):
            if not judged:
                await patched(lecture, course.id, {"fields.default_cloud_policy": {"from": "cloud_allowed", "to": "blocked"}})
            judged.append(args)
            return await judge(*args, **kwargs)
        async with admin_client(lecture) as client:
            monkeypatch.setattr(lecture.gateway, "judge", late)
            page = await previewed(client, course)
            await sent(client, page)
        [prompt] = asked(lecture)
    assert "이름은 보내지 않습니다" in page.text and "비밀" not in prompt.text


async def test_a_stored_default_that_keeps_the_names_in_by_itself_is_named_and_not_the_conflict_beside_it(tmp_path):
    async with lecture_hub(tmp_path, answer=answering(PLAIN)) as lecture:
        course = Course(lecture, await course_of(lecture, "비밀 과목", "local_only"))
        await course.lecture_on("2026-03-02", "비밀 강의")
        await asking(lecture, course.id, "local_only", "blocked")
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
    assert "이름은 보내지 않습니다" in page.text and "conflict asks" not in page.text


async def late_call(lecture, monkeypatch, change):
    """Await change once, as the summary reaches the gateway."""
    generate, done = lecture.gateway.generate, []

    async def late(*args, **kwargs):
        if not done:
            done.append(True)
            await change()
        return await generate(*args, **kwargs)
    monkeypatch.setattr(lecture.gateway, "generate", late)


async def test_a_lecture_moved_to_a_blocked_course_as_the_summary_goes_keeps_its_title_in(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, answer=writing("요약[B:1].")) as lecture:
        course, first, second = await two_lectures(lecture)
        shut = await course_of(lecture, "막은 과목", "blocked")
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await late_call(lecture, monkeypatch, lambda: patched(lecture, second, {"fields.course_id": {"from": course.id, "to": shut}}))
            anew = await sent(client, page)
            assert asked(lecture) == []
            await sent(client, anew)
        [prompt] = asked(lecture)
    assert "changed since" in anew.text and listed(anew) == ["2026-03-02 1주차 삽입"]
    assert "1주차" in prompt.text and "2주차" not in prompt.text


async def test_a_lecture_gone_as_the_summary_goes_sends_nothing(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, _, second = await two_lectures(lecture)

        async def gone():
            await lecture.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.ITEM, second), None))
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await late_call(lecture, monkeypatch, gone)
            answer = await sent(client, page)
        assert asked(lecture) == [] and await logged(lecture) == []
    assert answer.status_code == 409 and '<a href="/summary?' in answer.text


async def test_a_default_and_every_note_narrowed_as_the_summary_goes_leaves_nothing_to_send(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, first, second = await two_lectures(lecture)

        async def narrow():
            await patched(lecture, course.id, {"fields.default_cloud_policy": {"from": "cloud_allowed", "to": "blocked"}})
            await narrowed(lecture, first)
            await narrowed(lecture, second)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await late_call(lecture, monkeypatch, narrow)
            answer = await sent(client, page)
        assert asked(lecture) == []
    assert "Nothing to summarize" in answer.text and "2개 제외" in answer.text and 'action="/summary"' not in answer.text


async def test_the_key_of_a_summary_is_made_of_its_notes_and_text_so_one_sent_before_the_names_were_judged_is_known(tmp_path):
    """D41: the course and the lectures among the call's inputs are no part of the key; a Hub from before #228 made this one."""
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        planned = await summaries.plan(lecture.core, lecture.gateway, summaries.Period(course.id, DateRange(date(2026, 3, 2), date(2026, 3, 8))))
    named = {
        "provider": LLM.provider, "model": LLM.model, "inputs": [each for each in planned.inputs if each.startswith("artifact:")],
        "instructions": planned.prompt.instructions, "text": planned.prompt.text, "max_output_tokens": planned.prompt.max_output_tokens,
        "left_out": [0, 0, 0], "time": 0,
    }
    assert len(planned.inputs) == 5 and "Course: 자료구조" in planned.prompt.text
    assert planned.key == qa.request_key(hashlib.sha256(canonical_json(named)).hexdigest(), "summary")


# Rule 3: citations.

async def test_a_block_the_model_made_up_is_taken_out_of_the_answer(tmp_path):
    async with lecture_hub(tmp_path, answer=writing("맞다[B:2]. 지어냈다[B:9]. 각주[^7].")) as lecture:
        course, *_ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            answer = await sent(client, await previewed(client, course))
    assert "Took out 2 citation marks" in answer.text and "[B:9]" not in answer.text and "[^7]" not in answer.text
    assert answer.text.count('<li id="cite-') == 1


async def test_a_blocks_own_text_cannot_write_a_mark_and_is_sent_whole(tmp_path):
    long = "가" * 5000
    note = {"blocks": [block("paragraph", "본문 [B:2] 가짜", "B:1"), block("paragraph", long, "B:1")], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(note, qa="요약[B:1]")) as lecture:
        course = Course(lecture, await course_of(lecture))
        await course.lecture_on("2026-03-02", "1주차 삽입")
        async with admin_client(lecture) as client:
            await sent(client, await previewed(client, course))
        [prompt] = asked(lecture)
    assert re.findall(r"\[B:\d+\]", prompt.text) == ["[B:1]", "[B:2]"] and long in prompt.text


async def test_a_title_cannot_write_a_blocks_mark_into_the_prompt(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course = Course(lecture, await course_of(lecture, "과목 [B:3]"))
        await course.lecture_on("2026-03-02", "[B:2] 제목")
        async with admin_client(lecture) as client:
            await sent(client, await previewed(client, course))
        [prompt] = asked(lecture)
    assert re.findall(r"\[B:\d+\]", prompt.text) == ["[B:1]"]


async def test_a_block_with_no_evidence_goes_without_a_mark_so_a_saved_summary_always_points_to_a_source(tmp_path):
    async with lecture_hub(tmp_path, answer=writing("제목만 보고 썼다[B:2].")) as lecture:
        course = Course(lecture, await course_of(lecture))
        await course.lecture_on("2026-03-02", "1주차 삽입")
        async with admin_client(lecture) as client:
            answer = await sent(client, await previewed(client, course))
        [prompt] = asked(lecture)
    assert prompt.text.count("[B:") == 1 and "제목줄" in prompt.text
    assert "Took out 1 citation mark" in answer.text and 'action="/ask/note"' not in answer.text


async def test_an_answer_that_cites_nothing_is_not_offered_to_save(tmp_path):
    async with lecture_hub(tmp_path, answer=writing("근거 없는 요약.")) as lecture:
        course, *_ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            answer = await sent(client, await previewed(client, course))
    assert "근거가 없습니다" in answer.text and 'action="/ask/note"' not in answer.text


# Rule 4: the range.

async def test_the_first_and_the_last_day_are_in_the_range_and_other_days_courses_and_the_trash_are_not(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, other = Course(lecture, await course_of(lecture)), Course(lecture, await course_of(lecture, "다른 과목"))
        other.count = 50
        for date, title in (("2026-03-01", "전날"), ("2026-03-02", "첫날"), ("2026-03-08", "끝날"), ("2026-03-09", "다음날")):
            await course.lecture_on(date, title)
        trashed = await course.lecture_on("2026-03-05", "버린 강의")
        await other.lecture_on("2026-03-05", "남의 강의")
        [result] = await mutations.apply(lecture.core.db, [{"mutation_id": new_id(), "op": "delete", "entity": "item", "id": trashed}], lecture.core.hub_device)
        assert result["result"] == "applied"
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await sent(client, page)
            one_day = await previewed(client, course, **{"from": "2026-03-08", "to": "2026-03-08"})
        [prompt] = asked(lecture)
    assert listed(page) == ["2026-03-02 첫날", "2026-03-08 끝날"] and listed(one_day) == ["2026-03-08 끝날"]
    assert not any(name in prompt.text for name in ("전날", "다음날", "버린 강의", "남의 강의"))


async def test_lectures_without_a_note_or_whose_note_was_purged_are_counted_and_one_being_written_again_goes_as_it_is(tmp_path):
    async with lecture_hub(tmp_path, answer=writing("요약[B:1].")) as lecture:
        course = Course(lecture, await course_of(lecture))
        again = await course.lecture_on("2026-03-02", "다시 쓰는 강의")
        await course.lecture_on("2026-03-03", "노트 없는 강의", note=False)
        await course.lecture_on("2026-03-03", EMPTY)
        purged = await course.lecture_on("2026-03-04", "지워진 강의", note=False)
        capture = await course.recorded(purged)
        await purge.purge_blob(lecture.core.db, lecture.core.blobs, capture["attachments"][0]["blob_sha256"], delete_forks=[], hooks=lecture.core.purge_hooks)
        takes = await lecture.gateway.takes(Capability.GENERATE)
        done = await lecture.core.db.write(lambda tx: lectures.regenerate(tx, lecture.registry, again, new_id(), takes=takes, blobs=lecture.core.blobs))
        assert isinstance(done, lectures.Regenerated)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            await sent(client, page)
        [prompt] = asked(lecture)
    [line] = listed(page)
    assert line.startswith("2026-03-02 다시 쓰는 강의") and "being written again" in line
    assert "3 lectures of the period have no AI note" in page.text
    assert "지워진" not in prompt.text and "노트 없는" not in prompt.text


@pytest.mark.parametrize("sessions", [False, True])
async def test_a_range_with_nothing_to_summarize_says_so_and_offers_no_send(tmp_path, sessions):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course = Course(lecture, await course_of(lecture))
        if sessions:
            await course.lecture_on("2026-03-03", "노트 없는 강의", note=False)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
        assert asked(lecture) == []
    assert "Nothing to summarize" in page.text and 'action="/summary"' not in page.text
    assert ("1 lecture of the period has no AI note" in page.text) is sessions
    assert ("no lecture of the course" in page.text) is not sessions


@pytest.mark.parametrize("period", [{"from": ""}, {"to": ""}, {"from": "2026-03-09"}, {"from": "3월 2일"}, {"course": "nothing"}, {"course": new_id()}, {"course": ""}])
async def test_a_range_or_a_course_that_does_not_read_is_refused(tmp_path, period):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course = Course(lecture, await course_of(lecture))
        async with admin_client(lecture) as client:
            answer = await client.get("/summary", params={"course": course.id, **WEEK, **period})
    assert answer.status_code == 400


async def test_a_course_in_the_trash_is_refused(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            form = form_of(await previewed(client, course), "/summary")
            [result] = await mutations.apply(lecture.core.db, [{"mutation_id": new_id(), "op": "delete", "entity": "item", "id": course.id}], lecture.core.hub_device)
            assert result["result"] == "applied", result
            answers = [await previewed(client, course), await client.post("/summary", headers=ORIGIN, data=form)]
        assert asked(lecture) == []
    assert [answer.status_code for answer in answers] == [400, 400]


async def test_the_form_starts_with_the_seven_days_up_to_today_in_seoul(tmp_path):
    async with hub(tmp_path, clock=at(datetime(2026, 3, 8, 15, 0, tzinfo=UTC))) as (client, _):
        await log_in(client)
        page = await client.get("/summary")
    assert re.search(r'name="from" value="2026-03-03"', page.text) and re.search(r'name="to" value="2026-03-09"', page.text)


async def test_what_does_not_fit_the_cap_is_named_before_the_send_and_never_goes_unsaid(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, answer=writing("요약[B:1].")) as lecture:
        course, first, _ = await two_lectures(lecture)
        await course.lecture_on("2026-03-06", "3주차 삭제")
        note = await course.note_of(first)
        line = "(2026-03-02 1주차 삽입) 1주차 삽입 제목줄"
        monkeypatch.setattr(summaries, "SUMMARY_PROMPT_CHARS", len("[B:1] ") + len(line))
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            answer = await sent(client, page)
        [prompt] = asked(lecture)
        send, _ = await logged(lecture)
    assert listed(page) == ["2026-03-02 1주차 삽입 1 of its 2 blocks goes"]
    assert listed(page, "stay") == ["2026-03-04 2주차 회전", "2026-03-06 3주차 삭제"]
    for each in (page, answer):
        assert "5 of the 6 blocks" in each.text
    assert line in prompt.text and "본문줄" not in prompt.text and "2주차" not in prompt.text
    assert send.details["inputs"] == [f"artifact:{note['id']}", f"item:{course.id}", note["subject_ref"]]


async def test_when_not_even_the_first_block_fits_nothing_is_offered_to_send(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        monkeypatch.setattr(summaries, "SUMMARY_PROMPT_CHARS", 5)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
    assert "not even the first block" in page.text and 'action="/summary"' not in page.text


# Rule 5: nothing is kept but the Note.

async def test_a_saved_summary_is_a_note_with_every_locator_it_cites_and_the_page_says_what_a_purge_leaves(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, first, second = await two_lectures(lecture)
        refs = []
        for session in (first, second):
            body = await lecture.body(await course.note_of(session))
            refs.append(body["blocks"][1]["refs"])
        async with admin_client(lecture) as client:
            answer = await sent(client, await previewed(client, course))
            assert await notes(lecture) == []
            saved = await client.post("/ask/note", headers=ORIGIN, data=form_of(answer, "/ask/note"))
            again = await client.post("/ask/note", headers=ORIGIN, data=form_of(answer, "/ask/note"))
        [note] = await notes(lecture)
    assert "When a recording or file it rests on is purged later, the Note stays and the purge page does not list it" in answer.text
    assert saved.status_code == 303 and "sent before" in again.text.lower()
    assert note["title"] == "자료구조 2026-03-02 – 2026-03-08 요약"
    assert note["body"] == "첫 강의는 삽입을 다룬다[^1]. 이어서 회전을 다룬다[^2]."
    assert refs[0] and refs[0] != refs[1]
    assert note["fields"]["refs"] == [{"key": "1", "locators": refs[0]}, {"key": "2", "locators": refs[1]}]
    assert validate("item/item", note) == []


@pytest.mark.parametrize("name", ["과목\r\n이름", "과목\r이름", "과목\t이름", "과목\x1b\x07이름", "과목\x85이름", unicodedata.normalize("NFD", "과목 이름")])
async def test_a_course_name_with_control_characters_is_saved_clean(tmp_path, name):
    async with lecture_hub(tmp_path, answer=writing("요약[B:1].")) as lecture:
        course = Course(lecture, await course_of(lecture))
        await course.lecture_on("2026-03-02", "1주차 삽입")
        ref = EntityRef(Entity.ITEM, course.id)
        await lecture.core.db.write(lambda tx: store.write(tx, ref, {**store.get(tx, ref), "title": name}))
        async with admin_client(lecture) as client:
            answer = await sent(client, await previewed(client, course))
            saved = await client.post("/ask/note", headers=ORIGIN, data=form_of(answer, "/ask/note"))
        [note] = await notes(lecture)
    assert saved.status_code == 303 and note["title"] == "과목 이름 2026-03-02 – 2026-03-08 요약"


@pytest.mark.parametrize(("cut", "said"), CUT)
async def test_a_cut_summary_says_so_before_its_text_and_its_save_form_and_in_the_note(tmp_path, cut, said):
    async with lecture_hub(tmp_path, answer=writing("요약[B:1]. 가장 중요한 점은")) as lecture:
        course, *_ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            lecture.provider.cut = cut
            answer = await sent(client, page)
            await client.post("/ask/note", headers=ORIGIN, data=form_of(answer, "/ask/note"))
        assert len(asked(lecture)) == 1
        [note] = await notes(lecture)
    text, form = answer.text.index('<p class="answer">'), answer.text.index('action="/ask/note"')
    assert said in answer.text[:text] and said in answer.text[text:form]
    assert note["body"].startswith(said) and note["body"].endswith("요약[^1]. 가장 중요한 점은")


# Rule 6: a provider that does not answer.

@pytest.mark.parametrize("failing", [ProviderFailed("openai answered 429"), TimeoutError("slow"), "  \n"])
async def test_a_provider_that_gives_no_answer_is_said_and_can_be_tried_again_under_a_new_confirmation(tmp_path, failing):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            if isinstance(failing, str):
                lecture.provider.answer = writing(failing)
            else:
                lecture.provider.fail = failing
            failed = await sent(client, page)
            old = await sent(client, page)
            assert len(asked(lecture)) == 1
            lecture.provider.fail, lecture.provider.answer = None, writing()
            again = await client.get(html.unescape(re.search(r'<a href="(/summary\?[^"]*)"', failed.text).group(1)))
            assert len(asked(lecture)) == 1
            answer = await sent(client, again)
        assert len(asked(lecture)) == 2
    assert failed.status_code == 502 and "gave no answer" in failed.text and 'action="/ask/note"' not in failed.text
    assert old.status_code == 409 and "already sent" in old.text
    assert form_of(again, "/summary")["key"] != form_of(page, "/summary")["key"] and "첫 강의는" in answer.text


async def test_material_purged_while_it_is_sent_asks_to_look_again(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course = Course(lecture, await course_of(lecture))
        session = await course.lecture_on("2026-03-02", "1주차 삽입", note=False)
        capture = await course.recorded(session)
        generate = lecture.gateway.generate

        async def late(*args, **kwargs):
            await purge.purge_blob(lecture.core.db, lecture.core.blobs, capture["attachments"][0]["blob_sha256"], delete_forks=[], hooks=lecture.core.purge_hooks)
            return await generate(*args, **kwargs)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            monkeypatch.setattr(lecture.gateway, "generate", late)
            answer = await sent(client, page)
        assert asked(lecture) == []
    assert answer.status_code == 409 and "nothing was sent" in answer.text.lower()


# The listener, and what is written on it.

async def test_without_a_provider_for_generate_the_page_says_how_to_set_one(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        await lecture.core.db.write(lambda tx: tx.execute("DELETE FROM provider_routes"))
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
    assert "no provider is set for generate" in page.text and 'action="/summary"' not in page.text


async def test_without_a_gateway_nothing_can_be_summarized(tmp_path):
    async with hub(tmp_path) as (client, _):
        await log_in(client)
        page = await client.get("/summary")
        asked_for = await client.get("/summary", params={"course": new_id(), **WEEK})
    assert "without a provider gateway" in page.text and asked_for.status_code == 503


async def test_titles_and_the_answer_with_markup_are_escaped(tmp_path):
    async with lecture_hub(tmp_path, answer=writing(f"{EVIL}[B:1].")) as lecture:
        course = Course(lecture, await course_of(lecture, f"과목 {EVIL}"))
        await course.lecture_on("2026-03-02", f"강의 {EVIL}")
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            answer = await sent(client, page)
            form = await client.get("/summary")
            lecture.provider.fail = ProviderFailed(EVIL)
            failed = await sent(client, await previewed(client, course))
    for each in (page, answer, form, failed):
        assert EVIL not in each.text and html.escape(EVIL) in each.text


async def test_the_summary_pages_need_a_login_and_the_local_origin(tmp_path):
    async with lecture_hub(tmp_path, answer=writing()) as lecture:
        course, *_ = await two_lectures(lecture)
        async with admin_client(lecture) as client:
            page = await previewed(client, course)
            foreign = [await client.post("/summary", headers=headers, data=form_of(page, "/summary")) for headers in ({}, {"Origin": "https://evil.example"})]
        async with admin_client(lecture, logged_in=False) as client:
            anonymous = [await previewed(client, course), await sent(client, page)]
        assert asked(lecture) == []
    assert [each.status_code for each in foreign] == [403, 403]
    assert all(each.status_code in (303, 401) for each in anonymous)
