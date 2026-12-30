"""Handwriting read by a model (#17 decision 16): nothing goes before a press, a press sends what was shown once, and what may not
go or is not drawn any more stays. Synthetic strokes and the fake provider only."""

import asyncio
import json
import re
import subprocess
import sys
from contextlib import asynccontextmanager
from datetime import UTC, datetime, timedelta
from decimal import Decimal

import httpx
import pytest
from fake_provider import FAKE, KEY, PROMPT, T0, Clock, FakeProvider
from handwriting_bench import PAGE_BOX, Bench, add_device, adopt, new_id, resolve, save
from lecture_harness import VISION, VISION_PRICES, form_of, lecture_hub
from test_admin import BASE, ORIGIN, PORT, TOKEN, log_in
from test_backup import CRASH, CRASHING_RESTORE
from test_carry_ink import Editions, copy_of
from test_handwriting_admin import rendition

from campuslife_hub import backup, handwriting, ink_ocr, jobs, lectures, mutations
from campuslife_hub.admin import Admin, create_app
from campuslife_hub.admin_auth import AdminAuth
from campuslife_hub.core import open_core
from campuslife_hub.job_runner import JobContext, JobRunner
from campuslife_hub.jobs import JobSpec, JobState, OutcomeCode
from campuslife_hub.pipelines import build_registry
from campuslife_hub.providers import Capability, Cut, Reply, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.providers.approvals import ApprovalKind, approve
from campuslife_hub.providers.gateway import Answered, ProviderGateway
from campuslife_hub.providers.keys import KeyStore
from campuslife_hub.providers.sent import record
from campuslife_hub.redaction import Redactor
from campuslife_hub.search import scope
from campuslife_hub.search.index import Query

SAID = "정렬필기"
UNREAD, AGAIN = ink_ocr.Which.UNREAD, ink_ocr.Which.AGAIN
ONE = Decimal("0.001") + len(ink_ocr.PROMPT.encode()) * Decimal("0.000001") + ink_ocr.MAX_OUTPUT_TOKENS * Decimal("0.000002")
"""The estimate of one picture at the harness's prices."""
MAYBE_SENT = "복원 전에 이미 보냈을 수 있"


class Ticking(Clock):
    """A second later each time it is read, for the gateway and the pages alike."""

    def __call__(self):
        return self.advance(timedelta(seconds=1))


class Desk:
    def __init__(self, hub, client, pad):
        self.hub, self.core, self.client, self.pad = hub, hub.core, client, pad
        self.bench = Bench(hub.core.db, hub.core.blobs)

    async def pdf(self, name="week3", policy="cloud_allowed"):
        sha256 = await self.bench.pdf(name)
        await self.attached(sha256, policy)
        return sha256

    async def attached(self, sha256, policy="cloud_allowed", *more):
        """A Capture of the file, and of more beside it."""
        attachments = [{"id": new_id(), "blob_sha256": sha256, "role": "file", "original_filename": f"week{number}.pdf", "cloud_policy": policy}
                       for number, sha256 in enumerate((sha256, *more), 3)]
        capture = {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "import"}, "links": [], "attachments": attachments}
        [result] = await mutations.apply(self.core.db, [{"mutation_id": new_id(), "op": "capture.commit", "capture": capture}], self.core.hub_device)
        assert result["result"] == "applied", result
        return attachments[0]["id"]

    async def write(self, pdf, *ink, layer=None, base=None, page=1):
        layer = layer or new_id()
        assert await self.bench.write(self.pad, layer, pdf, *ink, base=base, page=page) == {"result": "applied"}
        return layer, (await self.bench.ink(*ink))[0]

    async def write_file(self, pdf, *strokes, page=1):
        """A layer of the strokes given in full."""
        data = json.dumps({"v": 1, "page_box": PAGE_BOX, "strokes": list(strokes)}).encode()
        layer, sha256, drawing = new_id(), await self.bench.put(data), await self.bench.put(b"synthetic drawing " + data)
        [result] = await self.bench.send(self.pad, save(layer, pdf, sha256, drawing, page=page))
        assert result == {"result": "applied"}
        return layer, sha256

    async def page(self):
        shown = await self.client.get("/handwriting")
        assert shown.status_code == 200
        return shown

    async def press(self, which=UNREAD, shown=None):
        """Send the form of which on the page shown, by default the page now."""
        shown = shown or await self.page()
        [form] = [form for form in forms(shown) if form["which"] == which.value]
        return await self.client.post("/handwriting/read", headers=ORIGIN, data=form)

    async def read(self, which=UNREAD):
        assert (await self.press(which)).status_code == 303
        await self.hub.settle()

    async def last(self, strokes):
        return (await self.core.db.read(lambda snap: jobs.of_subject(snap, f"blob:{strokes}")))[-1]

    async def text(self, strokes):
        """The body of the ocr Artifact of the strokes, or None."""
        found = [each for each in await self.hub.artifacts("ocr") if each["subject_ref"] == f"blob:{strokes}"]
        assert len(found) <= 1
        return await self.hub.body(found[0]) if found else None

    @property
    def sent(self):
        return self.hub.sent(Capability.SEE)

    async def set(self, write):
        await self.core.db.write(write)


def forms(page):
    return [dict(re.findall(r'<input type="hidden" name="([^"]*)" value="([^"]*)">', form))
            for form in re.findall(r'<form method="post" action="/handwriting/read">(.*?)</form>', page.text, re.S)]


@asynccontextmanager
async def desk_on(tmp_path, *, answer=SAID, **options):
    said = answer if callable(answer) else lambda capability, payload: answer
    async with lecture_hub(tmp_path, answer=said, **options) as hub:
        ink_ocr.register(hub.registry)
        clock = Ticking()
        hub.gateway._clock = clock
        redactor = Redactor()
        admin = Admin(hub.core, hub.runner, AdminAuth(TOKEN, redactor), redactor, gateway=hub.gateway, clock=clock)
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=create_app(admin, port=PORT)), base_url=BASE) as client:
            await log_in(client)
            yield Desk(hub, client, await add_device(hub.core.db))


async def test_handwriting_goes_only_after_a_press_and_then_once(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        _, strokes = await desk.write(pdf, 1)
        await desk.write(pdf, 2, page=2)
        await desk.hub.settle()
        shown = await desk.page()
        await desk.hub.settle()
        assert desk.sent == [] and "읽지 않은 필기 2쪽 읽기" in shown.text
        for said in ("그림 2장", FAKE, VISION.model, f"추정 {2 * ONE} USD", "실제 청구는 이보다 많을 수 있습니다", "형광펜으로 쓴 것은 읽지 않"):
            assert said in shown.text

        pressed = await desk.press(shown=shown)
        assert desk.sent == [] and "기다리거나 읽는 중인 필기 2쪽" in (await desk.page()).text
        again = await desk.press(shown=shown)
        await desk.hub.settle()
        await desk.hub.settle(retries=2)

        assert (pressed.status_code, again.status_code) == (303, 409)
        assert len(desk.sent) == 2 and all(image.data.startswith(b"\x89PNG") and image.media_type == "image/png" for image in desk.sent)
        [first, second] = await desk.hub.sends(Capability.SEE)
        assert {tuple(send["inputs"]) for send in (first, second)} >= {(f"blob:{strokes}",)}
        assert first["policy"] == "cloud_allowed" and first["confirmed"] is True
        [block] = (await desk.text(strokes))["blocks"]
        assert (block["text"], [ref["kind"] for ref in block["refs"]], block["refs"][0]["blob"]) == (SAID, ["annotation"], pdf)
        assert forms(await desk.page()) == [] and (await desk.press(shown=shown)).status_code == 409


async def test_two_presses_at_once_queue_and_send_once(tmp_path):
    async with desk_on(tmp_path) as desk:
        await desk.write(await desk.pdf(), 1)
        shown = await desk.page()
        answers = await asyncio.gather(*(desk.press(shown=shown) for _ in range(4)))
        await desk.hub.settle()
        assert sorted(each.status_code for each in answers) == [303, 409, 409, 409]
        assert len(desk.sent) == 1 and len(await desk.hub.jobs(ink_ocr.INK_OCR)) == 1
        for turned_down in (each.text for each in answers if each.status_code == 409):
            assert "이번에 누른 것으로는 아무것도 보내지 않았습니다" in turned_down and "이미 눌렀거나" in turned_down


async def test_what_waits_or_is_being_read_is_not_offered_again(tmp_path):
    async with desk_on(tmp_path) as desk:
        await desk.write(await desk.pdf(), 1)
        await desk.press()
        pages = [await desk.page()]

        async def reading():
            pages.append(await desk.page())

        desk.hub.provider.on_call = reading
        await desk.hub.settle()
        assert len(desk.sent) == 1 and len(pages) == 2
        for page in pages:
            assert forms(page) == [] and "읽을 차례를 기다리거나 읽는 중인 필기 1쪽" in page.text


async def test_the_same_strokes_on_another_page_are_not_bought_again(tmp_path):
    async with desk_on(tmp_path) as desk:
        one, two = await desk.pdf("one"), await desk.pdf("two")
        layer, strokes = await desk.write(one, 1)
        await desk.read()
        await desk.write(two, 1, page=3)
        await desk.bench.send(desk.pad, adopt(layer, new_id()))
        assert forms(await desk.page()) == [] and len(desk.sent) == 1
        places = await desk.core.db.read(lambda snap: handwriting.drawn_at(snap, [strokes]))
        assert {(place.page.target_blob_sha256, place.page.number) for place in places[strokes]} == {(one, 1), (two, 3)}


async def changed_strokes(desk, pdf, layer):
    await desk.write(pdf, 1, 2, layer=layer, base=(1,))


async def more_strokes(desk, pdf, layer):
    await desk.write(pdf, 7, page=5)


async def another_price(desk, pdf, layer):
    await desk.set(lambda tx: provider_settings.set_price(tx, VISION, "images", Decimal("0.002")))


async def another_model(desk, pdf, layer):
    other = Route(FAKE, "fake-vision-2")
    for unit in ("images", "input_tokens", "output_tokens"):
        await desk.set(lambda tx, unit=unit: provider_settings.set_price(tx, other, unit, Decimal("0.000001")))
    await desk.set(lambda tx: provider_settings.set_route(tx, Capability.SEE, other))


async def another_model_at_the_same_price(desk, pdf, layer):
    other = Route(FAKE, "fake-vision-2")
    for unit, price in VISION_PRICES.items():
        await desk.set(lambda tx, unit=unit, price=price: provider_settings.set_price(tx, other, unit, price))
    await desk.set(lambda tx: provider_settings.set_route(tx, Capability.SEE, other))


async def the_same_on_a_page_more(desk, pdf, layer):
    await desk.write(pdf, 1, page=2)


async def no_budget(desk, pdf, layer):
    await desk.set(lambda tx: provider_settings.set_budget(tx, monthly_usd=Decimal("0"), job_cap_usd=None))


async def blocked_since(desk, pdf, layer):
    await desk.attached(pdf, "blocked")


@pytest.mark.parametrize("change", [changed_strokes, more_strokes, another_price, another_model, another_model_at_the_same_price, the_same_on_a_page_more, no_budget, blocked_since])
async def test_a_press_on_what_is_not_so_any_more_sends_nothing_and_shows_it_anew(tmp_path, change):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        layer, _ = await desk.write(pdf, 1)
        shown = await desk.page()
        await change(desk, pdf, layer)
        pressed = await desk.press(shown=shown)
        await desk.hub.settle()
        assert pressed.status_code == 409 and "아무것도 보내지 않았습니다" in pressed.text and "정책, provider 설정이 달라졌으니" in pressed.text
        assert desk.sent == [] and await desk.hub.jobs(ink_ocr.INK_OCR) == []


@pytest.mark.parametrize("policy", ["local_only", "blocked"])
async def test_a_page_its_policy_keeps_is_counted_and_not_sent(tmp_path, policy):
    async with desk_on(tmp_path) as desk:
        _, kept = await desk.write(await desk.pdf("kept", policy), 1)
        await desk.write(await desk.pdf("free"), 2)
        shown = await desk.page()
        await desk.read()
        assert "읽지 않은 필기 1쪽 읽기" in shown.text and "읽지 않는 필기 1쪽" in shown.text
        assert len(desk.sent) == 1 and await desk.text(kept) is None and await desk.core.db.read(lambda snap: jobs.of_subject(snap, f"blob:{kept}")) == []


async def test_strokes_two_pdfs_share_go_by_the_stricter_of_them(tmp_path):
    async with desk_on(tmp_path) as desk:
        await desk.write(await desk.pdf("free"), 1)
        await desk.write(await desk.pdf("kept", "blocked"), 1)
        shown = await desk.page()
        assert forms(shown) == [] and "읽지 않는 필기 2쪽" in shown.text


async def test_the_policy_of_the_document_behind_a_rendition_holds_too(tmp_path):
    async with desk_on(tmp_path) as desk:
        office = await desk.bench.put(b"PK synthetic deck")
        await desk.attached(office, "local_only")
        await desk.write(await rendition(desk.bench, office, "slides"), 1)
        assert forms(await desk.page()) == []


@pytest.mark.parametrize("policy", ["local_only", "blocked"])
async def test_a_policy_tightened_while_the_job_waits_is_the_one_that_counts(tmp_path, policy):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        _, strokes = await desk.write(pdf, 1)
        assert (await desk.press()).status_code == 303
        await desk.attached(pdf, policy)
        await desk.hub.settle()
        job = await desk.last(strokes)
        assert desk.sent == [] and (job.state, job.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)


async def erased(desk, pdf, layer):
    await desk.write(pdf, layer=layer, base=(1,))


async def chosen_away(desk, pdf, layer):
    sibling = new_id()
    other = await add_device(desk.core.db)
    assert (await desk.bench.write(other, layer, pdf, 5, mutation_id=sibling))["result"] == "applied"
    rows = await desk.bench.layers()
    await desk.bench.send(desk.pad, resolve(rows[sibling], rows[layer], "sibling"))


@pytest.mark.parametrize("change", [erased, changed_strokes, chosen_away])
async def test_strokes_no_page_shows_when_their_turn_comes_are_not_sent(tmp_path, change):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        layer, strokes = await desk.write(pdf, 1)
        assert (await desk.press()).status_code == 303
        await change(desk, pdf, layer)
        await desk.hub.settle()
        job = await desk.last(strokes)
        assert desk.sent == [] and (job.state, job.error) == (JobState.CANCELLED, ink_ocr.NOT_DRAWN)
        assert "읽지 못한 까닭" not in (await desk.page()).text


async def test_strokes_drawn_again_after_their_job_ended_unsent_are_offered_and_sent_once(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        layer, strokes = await desk.write(pdf, 1)
        await desk.press()
        await erased(desk, pdf, layer)
        await desk.hub.settle()
        await desk.write(pdf, 1, layer=layer, base=())
        await desk.read()
        assert len(desk.sent) == 1 and (await desk.text(strokes))["blocks"][0]["text"] == SAID


async def test_an_adopted_layer_is_still_read_on_its_page(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        layer, strokes = await desk.write(pdf, 1)
        await desk.press()
        copy = new_id()
        await desk.bench.send(desk.pad, adopt(layer, copy))
        await desk.hub.settle()
        [block] = (await desk.text(strokes))["blocks"]
        assert [ref["layer"] for ref in block["refs"]] == [copy]


PEN = {"ink": "pen", "color": "#ffffffff", "width": 3, "points": [{"x": 0.2, "y": 0.5}, {"x": 0.8, "y": 0.5}]}
MARKER = {"ink": "marker", "color": "#ffff0080", "width": 20, "points": [{"x": 0.2, "y": 0.8}, {"x": 0.8, "y": 0.8}]}
OFF_THE_PAGE = {**PEN, "points": [{"x": 3, "y": 3}, {"x": 4, "y": 3}]}


@pytest.mark.parametrize("ink", [[MARKER], [MARKER, OFF_THE_PAGE]])
async def test_a_page_with_nothing_to_read_is_not_sent_and_not_offered_again(tmp_path, ink):
    async with desk_on(tmp_path) as desk:
        _, strokes = await desk.write_file(await desk.pdf(), *ink)
        await desk.read()
        assert desk.sent == [] and await desk.text(strokes) == {"v": 1, "blocks": []}
        assert (await desk.last(strokes)).state is JobState.SUCCEEDED and forms(await desk.page()) == []


async def failed_once(desk, strokes):
    desk.hub.provider.fail = RuntimeError("synthetic")
    await desk.read()
    desk.hub.provider.fail = None


async def test_a_send_that_failed_is_not_sent_again_by_itself(tmp_path):
    async with desk_on(tmp_path) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        await failed_once(desk, strokes)
        await desk.hub.settle(retries=3)
        assert len(desk.sent) == 1 and (await desk.last(strokes)).state is JobState.FAILED
        shown = await desk.page()
        assert [form["which"] for form in forms(shown)] == ["again"]
        assert "비용이 또 듭니다" in shown.text and "읽지 못한 필기 1쪽 다시 읽기" in shown.text and "읽지 못한 까닭" in shown.text

        await desk.read(AGAIN)
        await desk.hub.settle(retries=3)
        assert len(desk.sent) == 2 and len(await desk.hub.jobs(ink_ocr.INK_OCR)) == 1
        assert (await desk.text(strokes))["blocks"][0]["text"] == SAID and forms(await desk.page()) == []


async def test_a_retry_from_the_jobs_page_asks_before_it_sends_again(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        _, strokes = await desk.write(pdf, 1, page=3)
        await failed_once(desk, strokes)
        job = await desk.last(strokes)
        assert (await desk.client.post(f"/jobs/{job.id}/retry", headers=ORIGIN)).status_code == 303
        await desk.hub.settle()
        waiting = await desk.last(strokes)
        assert len(desk.sent) == 1 and waiting.outcome_code is OutcomeCode.CONFIRMATION_REQUIRED
        asks = await desk.client.get("/approvals")
        assert f'<a href="/handwriting/{pdf}/pages/3">week3.pdf p.3</a>' in asks.text and "each send of handwriting is asked for" in asks.text and MAYBE_SENT not in asks.text
        form = form_of(asks, f"/approvals/{job.id}")
        assert Decimal(form["approve_usd"]) == 2 * ONE
        await desk.client.post(f"/approvals/{job.id}", headers=ORIGIN, data=form)
        await desk.hub.settle()
        assert len(desk.sent) == 2 and (await desk.last(strokes)).state is JobState.SUCCEEDED


@pytest.mark.parametrize("price", ["known", "unknown", "free"])
async def test_a_hub_that_stopped_during_the_send_asks_before_it_sends_again(tmp_path, price):
    async with desk_on(tmp_path) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        if price == "unknown":
            await desk.set(lambda tx: tx.execute("DELETE FROM provider_prices"))
            assert "가격을 모릅니다" in (await desk.page()).text
        elif price == "free":
            for unit in ("images", "input_tokens", "output_tokens"):
                await desk.set(lambda tx, unit=unit: provider_settings.set_price(tx, VISION, unit, Decimal(0)))
        await desk.press()

        async def stopped():
            raise asyncio.CancelledError

        desk.hub.provider.on_call = stopped
        await desk.hub.settle()
        desk.hub.provider.on_call = None
        await desk.set(lambda tx: tx.execute("UPDATE processing_jobs SET state = 'running', next_attempt_at = NULL WHERE job_type = ?", (ink_ocr.INK_OCR,)))
        await desk.hub.start()
        await desk.hub.settle(retries=3)
        job = await desk.last(strokes)
        assert len(desk.sent) == 1 and (job.state, job.outcome_code) == (JobState.BLOCKED, OutcomeCode.CONFIRMATION_REQUIRED)
        assert [form["which"] for form in forms(await desk.page())] == ["again"]


async def test_a_skipped_send_is_offered_as_another_job(tmp_path):
    async with desk_on(tmp_path) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        await failed_once(desk, strokes)
        first = await desk.last(strokes)
        await desk.client.post(f"/jobs/{first.id}/retry", headers=ORIGIN)
        await desk.hub.settle()
        await desk.client.post(f"/approvals/{first.id}/skip", headers=ORIGIN, data={"approval": "confirmation"})
        assert (await desk.last(strokes)).state is JobState.CANCELLED and "읽지 못한 까닭" not in (await desk.page()).text
        await desk.read(AGAIN)
        second = await desk.last(strokes)
        assert second.id != first.id and second.params["after"] == first.id and len(desk.sent) == 2


async def test_a_job_that_waits_gives_way_to_one_for_another_model(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        _, strokes = await desk.write(pdf, 1)
        await failed_once(desk, strokes)
        first = await desk.last(strokes)
        await desk.client.post(f"/jobs/{first.id}/retry", headers=ORIGIN)
        await desk.hub.settle()
        await another_model(desk, pdf, None)
        await desk.read(AGAIN)
        states = {job.id: job.state for job in await desk.hub.jobs(ink_ocr.INK_OCR)}
        assert states.pop(first.id) is JobState.CANCELLED and list(states.values()) == [JobState.SUCCEEDED]
        assert len(desk.sent) == 2


async def test_a_failed_job_retried_after_another_model_read_the_same_does_not_even_ask(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        _, strokes = await desk.write(pdf, 1)
        await failed_once(desk, strokes)
        first = await desk.last(strokes)
        await another_model(desk, pdf, None)
        await desk.read(AGAIN)
        await desk.client.post(f"/jobs/{first.id}/retry", headers=ORIGIN)
        await desk.hub.settle()
        states = {job.id: (job.state, job.error) for job in await desk.hub.jobs(ink_ocr.INK_OCR)}
        assert states[first.id] == (JobState.CANCELLED, jobs.OUTDATED)
        assert len(desk.sent) == 2


async def test_a_text_that_was_cut_is_kept_and_marked(tmp_path):
    async with desk_on(tmp_path, answer=lambda capability, payload: Reply(SAID, payload.units(), Cut.OUTPUT_LIMIT)) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        await desk.read()
        body, job = await desk.text(strokes), await desk.last(strokes)
        assert body["blocks"][0]["text"] == SAID and body["warnings"][0]["code"] == "output_cut"
        assert (job.state, job.outcome_code) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL)


async def test_an_answer_cut_before_any_text_fails_and_is_not_sent_again_by_itself(tmp_path):
    async with desk_on(tmp_path, answer=lambda capability, payload: Reply("", payload.units(), Cut.OUTPUT_LIMIT)) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        await desk.read()
        await desk.hub.settle(retries=3)
        assert len(desk.sent) == 1 and (await desk.last(strokes)).state is JobState.FAILED and await desk.text(strokes) is None
        shown = await desk.page()
        assert [form["which"] for form in forms(shown)] == ["again"]
        why = shown.text.split("읽지 못한 까닭")[1]
        assert "reached its output limit" in why and ">week3.pdf p.1</a>" in why


@pytest.mark.parametrize("empty", ["", " \n "])
async def test_an_answer_without_any_text_is_a_failure_that_says_why_and_is_offered_again(tmp_path, empty):
    """It was paid for, and is told from marker ink, of which nothing was sent."""
    async with desk_on(tmp_path, answer=Reply(empty, {"input_tokens": 5}, None)) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        await desk.read()
        await desk.hub.settle(retries=3)
        shown = await desk.page()
        assert len(desk.sent) == 1 and (await desk.last(strokes)).state is JobState.FAILED and await desk.text(strokes) is None
        assert [form["which"] for form in forms(shown)] == ["again"] and "그림만 그린 필기는 다시 보내도 글이 없습니다" in shown.text
        assert "answered without any text" in shown.text.split("읽지 못한 까닭")[1]


async def test_a_provider_off_the_allow_list_is_not_said_to_be_the_documents_policy(tmp_path):
    async with desk_on(tmp_path) as desk:
        await desk.write(await desk.pdf(), 1)
        await desk.write(await desk.pdf("notes", "local_only"), 2)
        await desk.set(lambda tx: provider_settings.allow(tx, FAKE, False))
        said = (await desk.page()).text.split("필기 읽기</h2>")[1]
        assert f"{FAKE}가 허용 목록에 없어 읽지 않는 필기 1쪽" in said and '<a href="/providers">' in said
        assert "클라우드 전송이 허용되지 않아 읽지 않는 필기 1쪽" in said and forms(await desk.page()) == []
        KeyStore(desk.core.layout.provider_keys).remove(FAKE)
        assert "허용해야 읽을 수 있습니다" in (await desk.page()).text


async def test_pages_and_not_pictures_are_counted_for_a_provider_off_the_allow_list(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        layer, _ = await desk.write(pdf, 1)
        assert (await desk.bench.write(await add_device(desk.core.db), layer, pdf, 5, mutation_id=new_id()))["result"] == "applied"
        await desk.set(lambda tx: provider_settings.allow(tx, FAKE, False))
        assert "읽지 않는 필기 1쪽" in (await desk.page()).text


async def test_the_approvals_page_names_a_page_once_and_escapes_its_name(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        _, strokes = await desk.write(pdf, 1)
        await desk.write(pdf, 1)  # another layer of the same strokes on the page
        await desk.set(lambda tx: tx.execute("UPDATE attachments SET data = json_set(data, '$.original_filename', '<b>x</b>.pdf')"))
        await failed_once(desk, strokes)
        await desk.client.post(f"/jobs/{(await desk.last(strokes)).id}/retry", headers=ORIGIN)
        await desk.hub.settle()
        asks = (await desk.client.get("/approvals")).text
        assert asks.count("p.1</a>") == 1 and "&lt;b&gt;x&lt;/b&gt;.pdf p.1" in asks and "<b>x" not in asks


async def test_a_job_in_the_place_of_a_skipped_one_starts_from_nothing_spent(tmp_path):
    async with desk_on(tmp_path) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        await failed_once(desk, strokes)
        first = await desk.last(strokes)
        await desk.client.post(f"/jobs/{first.id}/retry", headers=ORIGIN)
        await desk.hub.settle()
        await desk.client.post(f"/approvals/{first.id}/skip", headers=ORIGIN, data={"approval": "confirmation"})
        await desk.set(lambda tx: provider_settings.set_budget(tx, monthly_usd=Decimal("100"), job_cap_usd=ONE * 3 / 2))
        assert "누르면 그것도 승인합니다" not in (await desk.page()).text
        await desk.read(AGAIN)
        assert len(desk.sent) == 2


async def test_siblings_are_read_each_on_their_one_page(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        layer, _ = await desk.write(pdf, 1)
        assert (await desk.bench.write(await add_device(desk.core.db), layer, pdf, 5, mutation_id=new_id()))["result"] == "applied"
        shown = await desk.page()
        assert "읽지 않은 필기 1쪽 읽기" in shown.text and "그림 2장" in shown.text
        await desk.read()
        assert len(desk.sent) == 2


async def test_passing_the_cap_of_one_job_with_its_sends_so_far_is_said_and_approved(tmp_path):
    async with desk_on(tmp_path) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        await desk.set(lambda tx: provider_settings.set_budget(tx, monthly_usd=Decimal("100"), job_cap_usd=ONE * 3 / 2))
        assert "누르면 그것도 승인합니다" not in (await desk.page()).text
        await failed_once(desk, strokes)
        assert "누르면 그것도 승인합니다" in (await desk.page()).text
        await desk.read(AGAIN)
        assert len(desk.sent) == 2


async def test_a_failed_job_of_an_earlier_pipeline_gives_way_to_a_new_one(tmp_path):
    async with desk_on(tmp_path) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        await failed_once(desk, strokes)
        await desk.set(lambda tx: tx.execute("UPDATE processing_jobs SET pipeline_version = 'ocr.ink-0' WHERE job_type = ?", (ink_ocr.INK_OCR,)))
        await desk.read(AGAIN)
        assert (await desk.last(strokes)).state is JobState.SUCCEEDED and len(desk.sent) == 2


async def test_strokes_that_come_back_after_a_purge_are_read_with_one_press(tmp_path):
    """The new job has the key of the one the purge let go, and what was spent under it counts against the approval."""
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        _, strokes = await desk.write(pdf, 1)
        await failed_once(desk, strokes)
        assert (await desk.client.post(f"/blobs/{pdf}/purge", headers=ORIGIN)).status_code == 200
        assert (await desk.write(await desk.pdf(), 1))[1] == strokes
        assert [form["which"] for form in forms(await desk.page())] == ["unread"]
        await desk.read()
        assert len(desk.sent) == 2 and (await desk.text(strokes))["blocks"]


async def test_an_older_job_that_waits_again_is_said_to_wait(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        _, strokes = await desk.write(pdf, 1)
        await failed_once(desk, strokes)
        first = await desk.last(strokes)
        await another_model(desk, pdf, None)
        desk.hub.provider.fail = RuntimeError("synthetic")
        await desk.read(AGAIN)
        await desk.client.post(f"/jobs/{first.id}/retry", headers=ORIGIN)
        shown = await desk.page()
        assert forms(shown) == [] and "기다리거나 읽는 중인 필기 1쪽" in shown.text and "읽지 못한 까닭" not in shown.text


async def test_an_old_page_buys_no_second_retry_at_an_unknown_price(tmp_path):
    async with desk_on(tmp_path) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        await desk.set(lambda tx: tx.execute("DELETE FROM provider_prices"))
        await failed_once(desk, strokes)
        await desk.set(lambda tx: provider_settings.set_route(tx, Capability.SEE, Route(FAKE, "fake-vision-2")))
        shown = await desk.page()
        desk.hub.provider.fail = RuntimeError("synthetic")
        assert (await desk.press(AGAIN, shown=shown)).status_code == 303
        await desk.hub.settle()
        assert (await desk.press(AGAIN, shown=shown)).status_code == 409
        await desk.hub.settle()
        assert len(desk.sent) == 2


async def test_passing_the_budget_is_said_and_approved_with_the_press(tmp_path):
    async with desk_on(tmp_path, monthly_usd=ONE * 3 / 2) as desk:
        pdf = await desk.pdf()
        for page in (1, 2):
            await desk.write(pdf, page, page=page)
        shown = await desk.page()
        await desk.read()
        assert "누르면 그것도 승인합니다" in shown.text and len(desk.sent) == 2


async def test_a_budget_spent_after_the_press_holds_the_rest_back(tmp_path):
    async with desk_on(tmp_path) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        assert "누르면 그것도 승인합니다" not in (await desk.page()).text
        await desk.press()
        await no_budget(desk, None, None)
        await desk.hub.settle()
        assert desk.sent == [] and (await desk.last(strokes)).outcome_code is OutcomeCode.BUDGET_BLOCKED


async def test_a_price_raised_after_the_press_asks_again(tmp_path):
    async with desk_on(tmp_path) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        await desk.press()
        await another_price(desk, None, None)
        await desk.hub.settle()
        assert desk.sent == [] and (await desk.last(strokes)).outcome_code is OutcomeCode.CONFIRMATION_REQUIRED


async def test_a_provider_on_this_computer_reads_what_may_not_leave_it_and_asks_for_no_approval(tmp_path):
    local = FakeProvider(name="here", local=True, text=SAID)
    async with desk_on(tmp_path, others=(local,)) as desk:
        await desk.set(lambda tx: provider_settings.set_route(tx, Capability.SEE, Route("here", "small")))
        _, strokes = await desk.write(await desk.pdf(policy="local_only"), 1)
        shown = await desk.page()
        await desk.read()
        assert "이 컴퓨터에서 읽습니다" in shown.text and "추정" not in shown.text
        assert desk.sent == [] and len(local.calls) == 1 and (await desk.text(strokes))["blocks"][0]["text"] == SAID


@pytest.mark.parametrize("missing", ["route", "key"])
async def test_without_a_provider_or_its_key_the_page_says_so_and_offers_nothing(tmp_path, missing):
    async with desk_on(tmp_path, routes=missing != "route", key=missing != "key") as desk:
        await desk.write(await desk.pdf(), 1)
        shown = await desk.page()
        assert forms(shown) == [] and "보낼 수 없습니다" in shown.text


async def test_a_purge_while_the_model_reads_leaves_nothing_of_it(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        _, strokes = await desk.write(pdf, 1)
        await desk.press()

        task = None

        async def in_the_call():
            nonlocal task
            task = asyncio.create_task(desk.client.post(f"/blobs/{pdf}/purge", headers=ORIGIN))
            await asyncio.sleep(0.2)

        desk.hub.provider.on_call = in_the_call
        await desk.hub.settle()
        await task
        assert len(desk.sent) == 1 and await desk.text(strokes) is None
        assert not await desk.bench.holds(strokes) and [each for each in (tmp_path / "root" / "blobs").rglob("*") if each.is_file() and SAID.encode() in each.read_bytes()] == []


async def test_a_text_paid_for_is_kept_when_its_strokes_are_erased_during_the_send(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        layer, strokes = await desk.write(pdf, 1)
        await desk.press()

        async def during():
            desk.hub.provider.on_call = None
            await erased(desk, pdf, layer)

        desk.hub.provider.on_call = during
        await desk.hub.settle()
        await desk.core.search.catch_up(desk.core.db, desk.core.blobs)

        async def found():
            page = await desk.core.search.query(desk.core.db, Query.parse(SAID, filter=scope.Filter(), limit=5))
            return [hit.source for hit in page.hits]

        assert (await desk.text(strokes))["blocks"][0]["text"] == SAID and await found() == []
        await desk.write(pdf, 1, layer=layer, base=())
        assert await found() == [f"blob:{strokes}"] and forms(await desk.page()) == []


async def test_ink_on_the_older_rendition_is_read_too(tmp_path):
    async with desk_on(tmp_path) as desk:
        office = await desk.bench.put(b"PK synthetic deck")
        await desk.attached(office)
        old, new = [await rendition(desk.bench, office, name) for name in ("old", "new")]
        for pdf, ink in ((old, 1), (new, 2)):
            await desk.write(pdf, ink)
        await desk.read()
        assert len(desk.sent) == 2 and {each["blocks"][0]["refs"][0]["blob"] for each in [await desk.hub.body(row) for row in await desk.hub.artifacts("ocr")]} == {old, new}


@pytest.mark.parametrize("on", ["pdf", "rendition"])
async def test_a_picture_of_handwriting_is_a_send_of_the_handwriting_alone(tmp_path, on):
    async with desk_on(tmp_path) as desk:
        if on == "pdf":
            document = pdf = await desk.pdf()
        else:
            document = await desk.bench.put(b"PK synthetic deck")
            await desk.attached(document)
            pdf = await rendition(desk.bench, document, "slides")
        for shown in (await desk.client.get("/"), await desk.page(), await desk.client.get(f"/blobs/{document}/purge")):
            assert "회 전송됨" not in shown.text
        layer, _ = await desk.write(pdf, 1)
        await desk.read()
        await desk.write(pdf, 1, 2, layer=layer, base=(1,))
        await desk.read()

        captures = re.sub(r"<[^>]+>", "", (await desk.client.get("/")).text)
        assert "필기 1쪽 · 2회 전송됨" in captures and captures.count("회 전송됨") == 1
        assert "필기 1쪽 · 2회 전송됨" in re.sub(r"<[^>]+>", "", (await desk.page()).text)
        purge = (await desk.client.get(f"/blobs/{document}/purge")).text
        assert "필기는 이미 2회 전송됨(회수 불가)" in purge and purge.count("회 전송됨") == 1

        await chosen_away(desk, pdf, layer)  # what lost went out all the same
        assert "필기 1쪽 · 2회 전송됨" in re.sub(r"<[^>]+>", "", (await desk.page()).text)
        assert "필기는 이미 2회 전송됨(회수 불가)" in (await desk.client.get(f"/blobs/{document}/purge")).text


def counts(text):
    return re.findall(r"필기 \d+쪽 · \d+회 전송됨", re.sub(r"<[^>]+>", "", text))


async def changed_policy(desk, way, to):
    """The page after the Captures page's way, restrict or loosen, sent for its one Capture."""
    [capture] = set(re.findall(rf"/captures/([0-9a-f-]{{36}})/{way}", (page := await desk.client.get("/")).text))
    form = form_of(page, f"/captures/{capture}/{way}") | {"to": to}
    return (await desk.client.post(f"/captures/{capture}/{way}", headers=ORIGIN, data=form, follow_redirects=True)).text


@pytest.mark.parametrize("on", ["pdf", "both renditions"])
async def test_making_a_document_stricter_says_how_often_its_handwriting_went(tmp_path, on):
    async with desk_on(tmp_path) as desk:
        if on == "pdf":
            pdfs = [await desk.pdf()]
        else:
            office = await desk.bench.put(b"PK synthetic deck")
            await desk.attached(office)
            pdfs = [await rendition(desk.bench, office, name) for name in ("old", "new")]
        for ink, pdf in enumerate(pdfs, 1):
            await desk.write(pdf, ink)
        await desk.read()
        restricted = await changed_policy(desk, "restrict", "blocked")
        assert f"필기는 이미 {len(pdfs)}회 전송됨(회수 불가)" in restricted and restricted.count("회 전송됨") == 1
        assert "회 전송됨" not in await changed_policy(desk, "loosen", "cloud_allowed")


async def test_making_a_document_stricter_says_nothing_of_handwriting_that_never_went(tmp_path):
    async with desk_on(tmp_path) as desk:
        await desk.write(await desk.pdf(), 1)
        restricted = await changed_policy(desk, "restrict", "blocked")
        assert "made blocked" in restricted and "전송됨" not in restricted


async def test_each_file_made_stricter_says_how_often_its_own_handwriting_went(tmp_path):
    async with desk_on(tmp_path) as desk:
        written, bare = [await desk.bench.pdf(name) for name in ("written", "bare")]
        await desk.attached(written, "cloud_allowed", bare)
        await desk.write(written, 1)
        await desk.read()
        rows = re.findall(r"<li>.*?</li>", await changed_policy(desk, "restrict", "blocked"))
        assert ["필기는 이미 1회 전송됨(회수 불가)" in row for row in rows] == [True, False] and "week3.pdf" in rows[0]


async def test_making_a_document_stricter_counts_handwriting_erased_since_it_went(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        layer, _ = await desk.write(pdf, 1)
        await desk.read()
        await erased(desk, pdf, layer)
        assert "필기는 이미 1회 전송됨(회수 불가)" in await changed_policy(desk, "restrict", "blocked")


async def test_a_document_that_went_itself_still_says_how_often_its_handwriting_did(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        await desk.write(pdf, 1)
        await desk.read()
        [call] = await desk.core.db.read(lambda snap: snap.execute("SELECT call_id FROM provider_send_blobs").fetchone())
        await desk.set(lambda tx: record(tx, call, [pdf]))
        restricted = await changed_policy(desk, "restrict", "blocked")
        assert "<strong>이미 1회 전송됨(회수 불가)</strong> <strong>필기는 이미 1회 전송됨(회수 불가)</strong>" in restricted


async def test_the_older_rendition_says_how_often_its_handwriting_went(tmp_path):
    async with desk_on(tmp_path) as desk:
        office = await desk.bench.put(b"PK synthetic deck")
        await desk.attached(office)
        for ink, name in enumerate(("old", "new"), 1):
            await desk.write(await rendition(desk.bench, office, name), ink)
        await desk.read()
        group = (await desk.page()).text.split("Handwriting its document does not open")[1].split("<h2>")[0]
        assert counts(group) == ["필기 1쪽 · 1회 전송됨"]


async def test_handwriting_without_a_capture_says_how_often_it_went(tmp_path, monkeypatch):
    """Though later handwriting takes its PDF off the first page of the list below."""
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        await desk.write(pdf, 1)
        await desk.read()
        for ink, name in enumerate(("later", "last"), 2):
            await desk.write(await desk.pdf(name), ink)
        await desk.set(lambda tx: tx.execute("DELETE FROM attachments WHERE blob_sha256 = ?", (pdf,)))
        monkeypatch.setattr("campuslife_hub.admin.PAGE_ROWS", 1)
        group = (await desk.page()).text.split("Handwriting without a Capture")[1].split("<h2>")[0]
        assert counts(group) == ["필기 1쪽 · 1회 전송됨"]


async def test_the_purge_page_of_strokes_counts_their_sends_once(tmp_path):
    async with desk_on(tmp_path) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        await desk.read()
        assert (await desk.client.get(f"/blobs/{strokes}/purge")).text.count("회 전송됨") == 1


async def test_a_lecture_note_does_not_read_handwriting(tmp_path):
    async with desk_on(tmp_path) as desk:
        _, strokes = await desk.write(await desk.pdf(), 1)
        await desk.read()
        assert desk.hub.sent(Capability.GENERATE) == [] and {job.job_type for job in await desk.hub.jobs()} & {lectures.NOTE} == set()


class Restored:
    """The Hub of a backup on another computer, with a provider of its own."""

    def __init__(self, core, runner, gateway, provider, client):
        self.core, self.runner, self.gateway, self.provider, self.client = core, runner, gateway, provider, client

    def key(self):
        KeyStore(self.core.layout.provider_keys).store(FAKE, KEY)

    async def start(self):
        await self.runner.catch_up()
        await self.runner.run_due()

    async def jobs(self):
        rows = await self.core.db.read(lambda snap: snap.execute("SELECT id FROM processing_jobs WHERE job_type = ? ORDER BY rowid", (ink_ocr.INK_OCR,)).fetchall())
        return [await self.core.db.read(lambda snap, job_id=job_id: jobs.get(snap, job_id)) for (job_id,) in rows]

    async def approve(self, job):
        """On the Approvals page, what the job waits for."""
        form = form_of(await self.client.get("/approvals"), f"/approvals/{job.id}")
        assert (await self.client.post(f"/approvals/{job.id}", headers=ORIGIN, data=form)).status_code == 303
        await self.runner.run_due()


@asynccontextmanager
async def restored(tmp_path, *, at=timedelta(days=1), now=timedelta(days=2)):
    """The backup on the drive restored when the clock says T0 + at, and served when it says T0 + now."""
    await backup.restore(tmp_path / "drive", tmp_path / "restored", sync_roots=[], clock=lambda: T0 + at)
    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        clock, provider, redactor = Ticking(T0 + now), FakeProvider(text=SAID), Redactor()
        gateway = ProviderGateway(core.db, providers={FAKE: provider}, keys=KeyStore(core.layout.provider_keys), clock=clock)
        runner = JobRunner(JobContext(core.db, core.blobs, build_registry(), core.layout.work, gateway=gateway))
        admin = Admin(core, runner, AdminAuth(TOKEN, redactor), redactor, gateway=gateway, clock=clock)
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=create_app(admin, port=PORT)), base_url=BASE) as client:
            await log_in(client)
            yield Restored(core, runner, gateway, provider, client)


async def test_a_hub_restored_to_before_the_text_was_made_offers_the_page_again_and_sends_nothing_by_itself(tmp_path):
    async with desk_on(tmp_path) as desk:
        await desk.write(await desk.pdf(), 1)
        await backup.back_up(desk.core, tmp_path / "drive")
        await desk.read()
        assert len(desk.sent) == 1
    async with restored(tmp_path) as hub:
        hub.key()
        await hub.start()
        now = await hub.core.db.read(lambda snap: ink_ocr.reading(snap, hub.gateway))
        assert hub.provider.calls == [] and {which: offer.pages for which, offer in now.offers.items()} == {UNREAD: 1}


@pytest.mark.parametrize("key", ["before the start", "after the start"])
async def test_a_press_the_backup_holds_unsent_waits_for_the_user_once_restored(tmp_path, key):
    """The Hub that was backed up sent it since."""
    async with desk_on(tmp_path) as desk:
        await desk.write(await desk.pdf(), 1)
        await desk.press()
        await backup.back_up(desk.core, tmp_path / "drive")
        await desk.hub.settle()
        assert len(desk.sent) == 1
    async with restored(tmp_path) as hub:
        if key == "before the start":
            hub.key()
        await hub.start()
        if key == "after the start":
            [job] = await hub.jobs()
            assert job.outcome_code is OutcomeCode.NOT_SET_UP
            hub.key()
            await hub.core.db.write(lambda tx: jobs.retry(tx, job.id, now=datetime.now(UTC)))
            await hub.runner.run_due()
        [job] = await hub.jobs()
        assert hub.provider.calls == [] and job.outcome_code is OutcomeCode.CONFIRMATION_REQUIRED

        await hub.approve(job)
        [job] = await hub.jobs()
        assert len(hub.provider.calls) == 1 and job.state is JobState.SUCCEEDED


@pytest.mark.parametrize(("at", "now"), [
    pytest.param(timedelta(minutes=-10), timedelta(hours=1), id="behind the press"),
    pytest.param(timedelta(days=1, hours=9), timedelta(days=1), id="ahead of the time after"),
])
async def test_the_clock_of_the_restore_decides_nothing(tmp_path, at, now):
    async with desk_on(tmp_path) as desk:
        await desk.write(await desk.pdf(), 1)
        await desk.press()
        await backup.back_up(desk.core, tmp_path / "drive")
    async with restored(tmp_path, at=at, now=now) as hub:
        hub.key()
        await hub.start()
        [job] = await hub.jobs()
        assert hub.provider.calls == [] and job.outcome_code is OutcomeCode.CONFIRMATION_REQUIRED
        await hub.approve(job)
        [job] = await hub.jobs()
        assert len(hub.provider.calls) == 1 and job.state is JobState.SUCCEEDED


async def test_a_restore_deletes_the_approvals_of_handwriting_and_of_no_other_send(tmp_path):
    both = {ApprovalKind.CONFIRMATION, ApprovalKind.BUDGET}
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        await desk.write(pdf, 1)
        await desk.set(lambda tx: provider_settings.set_budget(tx, monthly_usd=Decimal(0), job_cap_usd=None))
        await desk.set(lambda tx: provider_settings.set_confirm_each_send(tx, True))
        await desk.press()
        note = await desk.core.db.write(lambda tx: jobs.enqueue(tx, JobSpec(lectures.NOTE, f"blob:{pdf}", (pdf,), {}), lectures.NOTE_PIPELINE))
        others = {note.job_key, "a request outside the job runner"}

        def approved(tx):
            for key in others:
                for kind in both:
                    approve(tx, key, kind, Decimal(1), at=T0)

        await desk.set(approved)
        await backup.back_up(desk.core, tmp_path / "drive")
    async with restored(tmp_path) as hub:
        left = await hub.core.db.read(lambda snap: snap.execute("SELECT job_key, kind FROM provider_approvals").fetchall())
        assert {tuple(row) for row in left} == {(key, kind.value) for key in others for kind in both}
        hub.key()
        for key in others:
            assert isinstance(await hub.gateway.call(Capability.GENERATE, [f"blob:{pdf}"], PROMPT, job_key=key), Answered)


async def test_a_restore_that_crashed_as_it_placed_the_database_left_no_approval_of_handwriting(tmp_path):
    async with desk_on(tmp_path) as desk:
        await desk.write(await desk.pdf(), 1)
        await desk.press()
        await backup.back_up(desk.core, tmp_path / "drive")
    restore = [sys.executable, "-c", CRASHING_RESTORE, str(tmp_path / "drive"), str(tmp_path / "restored")]
    crashed = await asyncio.to_thread(subprocess.run, restore, capture_output=True, timeout=120)
    assert crashed.returncode == CRASH, crashed.stderr.decode()
    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        assert await core.db.read(lambda snap: snap.execute("SELECT count(*) FROM provider_approvals").fetchone()) == (0,)


async def test_what_waits_again_after_a_restore_is_said_to_have_gone_perhaps(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        await desk.write(pdf, 1)
        await desk.press()
        await desk.write(pdf, 2, page=2)
        await backup.back_up(desk.core, tmp_path / "drive")
    async with restored(tmp_path) as hub:
        hub.key()
        await hub.start()
        shown = await hub.client.get("/handwriting")
        assert "읽지 않은 필기 2쪽 읽기" in shown.text
        for page in (shown, await hub.client.get("/approvals")):
            assert MAYBE_SENT in page.text
        hub.provider.fail = RuntimeError("synthetic")
        await hub.approve((await hub.jobs())[-1])
        shown = await hub.client.get("/handwriting")
        assert [form["which"] for form in forms(shown)] == ["unread", "again"] and MAYBE_SENT not in shown.text


async def test_what_a_provider_on_this_computer_was_to_read_is_not_said_to_have_gone(tmp_path):
    async with desk_on(tmp_path) as desk:
        desk.hub.provider.local = True
        _, strokes = await desk.write(await desk.pdf(), 1)
        await failed_once(desk, strokes)
        shown = await desk.page()
        assert [form["which"] for form in forms(shown)] == ["again"] and MAYBE_SENT not in shown.text


async def test_of_several_a_backup_holds_none_is_sent_again_whether_it_had_gone_or_not(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        for number in (1, 2, 3):
            await desk.write(pdf, number, page=number)
        await desk.set(lambda tx: provider_settings.set_budget(tx, monthly_usd=Decimal(0), job_cap_usd=None))
        await desk.press()

        async def backed_up_during_the_second():
            if len(desk.sent) == 2:
                await backup.back_up(desk.core, tmp_path / "drive")

        desk.hub.provider.on_call = backed_up_during_the_second
        await desk.hub.settle()
        assert len(desk.sent) == 3
    async with restored(tmp_path) as hub:
        hub.key()
        await hub.start()
        assert hub.provider.calls == []
        waits = (JobState.BLOCKED, OutcomeCode.CONFIRMATION_REQUIRED)
        assert [(job.state, job.outcome_code) for job in await hub.jobs()] == [(JobState.SUCCEEDED, None), waits, waits]

        # an approval past the budget from before the restore lets nothing go either
        unsent = (await hub.jobs())[-1]
        await hub.approve(unsent)
        unsent = (await hub.jobs())[-1]
        assert hub.provider.calls == [] and unsent.outcome_code is OutcomeCode.BUDGET_BLOCKED
        await hub.approve(unsent)
        assert len(hub.provider.calls) == 1


async def test_the_words_a_model_read_lead_to_the_page_in_the_search(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await desk.pdf()
        layer, _ = await desk.write(pdf, 1, page=6)
        await desk.read()
        await desk.core.search.catch_up(desk.core.db, desk.core.blobs)
        shown = await desk.client.get("/search", params={"q": SAID})
        assert f"/handwriting/{pdf}/pages/6?layer={layer}" in shown.text and "week3.pdf" in shown.text


async def test_what_was_read_of_handwriting_is_found_on_the_edition_it_was_carried_to_and_is_not_bought_again(tmp_path):
    async with desk_on(tmp_path) as desk:
        old, new = await desk.pdf("one"), await desk.pdf("two")
        layer, _ = await desk.write(old, 1, page=6)
        await desk.read()
        jobs_before = await desk.core.db.read(lambda snap: snap.execute("SELECT id, state FROM processing_jobs ORDER BY id").fetchall())
        editions = Editions(desk.bench, old, new, desk.pad, desk.pad)
        suggestion = await editions.propose()

        assert await editions.accept(suggestion) == {"result": "applied"}

        await desk.hub.settle()
        await desk.core.search.catch_up(desk.core.db, desk.core.blobs)
        shown = await desk.client.get("/search", params={"q": SAID})
        for pdf, drawn in ((old, layer), (new, copy_of(layer, new))):
            assert f"/handwriting/{pdf}/pages/6?layer={drawn}" in shown.text
        assert forms(await desk.page()) == [] and len(desk.sent) == 1
        after = await desk.core.db.read(lambda snap: snap.execute("SELECT id, state FROM processing_jobs ORDER BY id").fetchall())
        assert len(after) == len(jobs_before) + 1 and set(jobs_before) <= set(after), "the one more is the bench's own page match"


async def test_handwriting_carried_to_an_edition_with_a_stricter_policy_is_no_longer_offered(tmp_path):
    async with desk_on(tmp_path) as desk:
        old, new = await desk.pdf("one"), await desk.pdf("two", "local_only")
        await desk.write(old, 1)
        [shown] = [page for page in [await desk.page()] if forms(page)]
        editions = Editions(desk.bench, old, new, desk.pad, desk.pad)

        assert await editions.accept() == {"result": "applied"}

        await desk.press(shown=shown)
        await desk.hub.settle()
        assert forms(await desk.page()) == [] and desk.sent == []
