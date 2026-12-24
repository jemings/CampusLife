"""#233: what follows a reading of a scanned PDF's unread pages. For each way it ends, what is sent after it, counted at
the fake provider, and what the pages that show the file say. Synthetic PDFs; nothing leaves this process."""

import asyncio
import json
import re
from datetime import timedelta
from decimal import Decimal
from html import escape

import pytest
from lecture_harness import LLM, VISION, admin_client, form_of, lecture_hub, new_id
from pdf_files import IMAGE, pdf_bytes
from test_admin import ORIGIN
from test_cut_answers import READ_PAGES, latest, read_again, reader, scanned
from test_link_policy import URL, row_of
from test_link_policy import pages as served
from test_page_tries import Pages
from test_web_snapshots import fetching, response
from web_server import web_server

from campuslife_hub import answers, artifacts, capture_policy, jobs, lectures, mutations, purge
from campuslife_hub.classify import CLASSIFICATION, CLASSIFY
from campuslife_hub.extract.framework import IDENTIFY
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import LECTURE_NOTE, NOTE, OCR, OCR_TEXT
from campuslife_hub.providers import Capability, Cut, Route
from campuslife_hub.providers import settings as provider_settings

DOWN = [RuntimeError("the provider failed")] * jobs.MAX_ATTEMPTS
REFUSED = ("", Cut.REFUSED)
ONE_REFUSED = ("첫 쪽", REFUSED)
WRITES = {"lecture": NOTE, "inbox": CLASSIFY}


async def another_model(hub, capability=Capability.GENERATE, was=LLM, name="another-model"):
    def write(tx):
        route = Route(was.provider, name)
        provider_settings.set_route(tx, capability, route)
        for unit in ("input_tokens", "output_tokens", "images"):
            provider_settings.set_price(tx, route, unit, Decimal("0.000001"))
    await hub.core.db.write(write)


async def confirm_sends(hub, on=True):
    await hub.core.db.write(lambda tx: provider_settings.set_confirm_each_send(tx, on))


async def allow_provider(hub, on):
    await hub.core.db.write(lambda tx: provider_settings.allow(tx, VISION.provider, on))


async def attachment(hub) -> dict:
    [found] = await hub.core.db.read(lambda snap: [json.loads(data) for (data,) in snap.execute("SELECT data FROM attachments")])
    return found


async def policy(hub, before, to):
    [done] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "patch", "entity": "attachment", "id": (await attachment(hub))["id"],
                                                  "set": {"cloud_policy": {"from": before, "to": to}}}], hub.core.hub_device)
    assert done["result"] == "applied"


async def decide(hub, client, job, how=""):
    """Approve the job from the Approvals page, or skip it."""
    action = f"/approvals/{job.id}{how}"
    assert (await client.post(action, headers=ORIGIN, data=form_of(await client.get("/approvals"), action))).status_code == 303
    await hub.settle()


async def reprocess(hub, client):
    assert (await client.post(f"/captures/{(await attachment(hub))['capture_id']}/reprocess", headers=ORIGIN)).status_code == 303
    await hub.settle(retries=1)


async def current(hub) -> tuple[dict, dict]:
    subject = latest(await hub.artifacts(OCR_TEXT))["subject_ref"]
    found = await hub.core.db.read(lambda snap: artifacts.current(snap, subject, OCR_TEXT))
    return found, await hub.body(found)


def texts(body):
    return [(block["refs"][0]["page"], block["text"]) for block in body["blocks"]]


# What follows each end.

ENDS = {
    "new text": (("둘째 쪽", "셋째 쪽"), 1, []),
    "blank": (("", ""), 0, []),
    "part": (("둘째 쪽", *DOWN), 1, [3]),
    "blank and part": (("", *DOWN), 0, [3]),
    "refused": ((REFUSED, REFUSED), 0, [2, 3]),
    "failed": ((*DOWN, RuntimeError("down")), 0, [2, 3]),
    "blocked": ((), 0, [2, 3]),
    "skipped": ((), 0, [2, 3]),
}
"""For each end: what the provider answers to pages 2 and 3, the notes or classifications sent after it, the pages left."""


@pytest.mark.parametrize("model", ["the model as it was", "another model"])
@pytest.mark.parametrize("where", WRITES)
@pytest.mark.parametrize("end", ENDS)
async def test_a_note_or_a_classification_follows_a_reading_only_when_it_added_text(tmp_path, end, where, model):
    replies, follows, left = ENDS[end]
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", REFUSED, REFUSED, *replies), inbox=True) as hub:
        shown = await scanned(hub, where)
        written, sent = len(await hub.jobs(WRITES[where])), len(hub.sent(Capability.GENERATE))
        if model == "another model":
            await another_model(hub)
        if end == "blocked":
            await allow_provider(hub, False)
        await confirm_sends(hub, end == "skipped")
        async with admin_client(hub) as client:
            await read_again(client, await client.get(shown))
            await hub.settle(retries=6)
            if end == "skipped":
                await decide(hub, client, latest(await hub.jobs(OCR)), "/skip")
            after, on_jobs = await client.get(shown), await client.get("/jobs")
        _, body = await current(hub)
        made = await hub.jobs(WRITES[where])
    assert (len(made) - written, len(hub.sent(Capability.GENERATE)) - sent) == (follows, follows)
    if follows:
        assert made[-1].params["route"]["model"] == ("another-model" if model == "another model" else LLM.model)
    assert list(answers.unread_pages(body)) == left
    for page in (after, on_jobs):
        assert (READ_PAGES.search(page.text) is not None) == bool(left)
        assert ("못 읽은 쪽" in page.text) == bool(left)


@pytest.mark.parametrize("reply, notes", [("둘째 쪽", 2), ("", 1)])
async def test_a_hub_that_stopped_after_recording_a_reading_plans_what_follows_it_once_it_starts(tmp_path, reply, notes):
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, reply)) as hub:
        shown = await scanned(hub, "lecture", 2)
        async with admin_client(hub) as client:
            await read_again(client, await client.get(shown))
        finish = hub.runner._finish

        def stops(*_):
            raise KeyboardInterrupt
        hub.runner._finish = stops
        with pytest.raises(KeyboardInterrupt):
            await hub.runner.run_due()
        hub.runner._finish = finish
        assert latest(await hub.jobs(OCR)).state is JobState.RUNNING and len(await hub.artifacts(OCR_TEXT)) == 2
        await hub.start()
        await hub.settle(retries=1)
        job = latest(await hub.jobs(OCR))
    assert job.state is JobState.SUCCEEDED and len(hub.sent(Capability.SEE)) == 3
    assert len(hub.sent(Capability.GENERATE)) == notes


async def test_a_reading_overtaken_by_a_reprocess_that_read_its_pages_records_nothing_and_nothing_follows_it(tmp_path):
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, "늦게 읽은 둘째 쪽", "다시 읽은 첫 쪽", "먼저 읽은 둘째 쪽")) as hub:
        shown = await scanned(hub, "lecture", 2)
        call = hub.provider.call
        async with admin_client(hub) as client:

            async def overtaken(capability, *sent):
                hub.provider.call = call
                reply = await call(capability, *sent)
                await reprocess(hub, client)
                return reply
            page = await client.get(shown)
            hub.provider.call = overtaken
            await read_again(client, page)
            await hub.settle(retries=2)
        _, late, _ = await hub.jobs(OCR)
        read, body = await current(hub)
        assert len(await hub.artifacts(OCR_TEXT)) == 2 and len(await hub.jobs(NOTE)) == len(hub.sent(Capability.GENERATE)) == 2
    assert (late.state, late.error) == (JobState.FAILED, lectures.READ_SINCE) and read["job_key"] != late.job_key
    assert texts(body) == [(1, "다시 읽은 첫 쪽"), (2, "먼저 읽은 둘째 쪽")] and len(hub.sent(Capability.SEE)) == 5


async def test_what_was_planned_before_a_blank_page_was_read_still_stands_for_the_file(tmp_path):
    """The reading that added no text is another Artifact; the classification awaiting approval names the one before."""
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, ""), inbox=True) as hub:
        await hub.unfiled(pdf_bytes([IMAGE] * 2), name="scan.pdf", mime="application/pdf")
        while not await hub.jobs(CLASSIFY):
            await hub.runner.run_one()
        await confirm_sends(hub)
        await hub.settle()
        async with admin_client(hub) as client:
            await read_again(client, await client.get("/"))
            await hub.settle()
            await decide(hub, client, latest(await hub.jobs(OCR)))
            [waiting] = await hub.jobs(CLASSIFY)
            await decide(hub, client, waiting)
        [done], (_, body) = await hub.jobs(CLASSIFY), await current(hub)
    assert jobs.awaiting_approval(waiting) and answers.unread_pages(body) == {}
    assert done.state is JobState.SUCCEEDED, done.error


async def test_a_session_planned_again_after_a_blank_page_was_read_needs_no_other_note(tmp_path):
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, "")) as hub:
        shown = await scanned(hub, "lecture", 2)
        async with admin_client(hub) as client:
            await read_again(client, await client.get(shown))
            await hub.settle()
        [spec], [note] = await hub.plan(shown.rsplit("/", 1)[1]), await hub.jobs(NOTE)
        assert jobs.job_key(spec, hub.registry.pipeline(NOTE)) == note.job_key and len(await hub.artifacts(OCR_TEXT)) == 2


async def test_what_the_reading_held_back_is_written_once_it_ends_without_text(tmp_path):
    """A file that came while the reading awaited approval: the note waited for it, and is not lost with a skip."""
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED)) as hub:
        shown = await scanned(hub, "lecture", 2)
        await confirm_sends(hub)
        async with admin_client(hub) as client:
            await read_again(client, await client.get(shown))
            await hub.document(shown.rsplit("/", 1)[1], "나중에 온 글".encode(), name="notes.txt", mime="text/plain")
            await hub.settle()
            held = len(await hub.jobs(NOTE))
            await decide(hub, client, latest(await hub.jobs(OCR)), "/skip")
        notes = await hub.jobs(NOTE)
    assert held == 1 and len(notes) == 2 and len(notes[-1].params["inputs"]) == 2 and jobs.awaiting_approval(notes[-1])


# A blocked reading.

async def test_a_blocked_reading_does_not_hold_the_classification_and_its_text_is_classified_once_it_comes(tmp_path):
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, "둘째 쪽"), inbox=True) as hub:
        shown = await scanned(hub, "inbox", 2)
        async with admin_client(hub) as client:
            await allow_provider(hub, False)
            await read_again(client, await client.get(shown))
            await hub.settle()
            blocked = latest(await hub.jobs(OCR))
            await allow_provider(hub, True)
            before = len(hub.sent(Capability.GENERATE))
            await reprocess(hub, client)
            beside = len(hub.sent(Capability.GENERATE)) - before
            await read_again(client, await client.get(shown))
            await hub.settle()
        after = len(hub.sent(Capability.GENERATE)) - before
        [*_, last], [*_, job] = await hub.artifacts(CLASSIFICATION), await hub.jobs(CLASSIFY)
        read, _ = await current(hub)
    assert blocked.state is JobState.BLOCKED and (beside, after) == (1, 2)
    assert last["job_key"] == job.job_key and job.params["ocr"] == read["id"]


async def test_pressing_again_with_another_model_ends_the_blocked_request_and_each_page_goes_once(tmp_path):
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, "둘째 쪽", "또 읽은 둘째 쪽"), inbox=True) as hub:
        await scanned(hub, "inbox", 2)
        await policy(hub, "cloud_allowed", "local_only")
        async with admin_client(hub) as client:
            await read_again(client, await client.get("/"))
            await hub.settle()
            await another_model(hub, Capability.SEE, VISION)
            await read_again(client, await client.get("/"))
            await hub.settle()
            [_, old, new] = await hub.jobs(OCR)
            page, action = await client.get("/"), f"/captures/{(await attachment(hub))['capture_id']}/loosen"
            await client.post(action, headers=ORIGIN, data={**form_of(page, action), "to": "cloud_allowed"})
            await hub.settle(retries=1)
        [_, _, read] = await hub.jobs(OCR)
        used = [model for capability, model, _, _ in hub.provider.calls if capability is Capability.SEE]
    assert (old.state, old.error) == (JobState.CANCELLED, jobs.SUPERSEDED) and new.outcome_code is OutcomeCode.POLICY_BLOCKED
    assert read.state is JobState.SUCCEEDED and used == [VISION.model, VISION.model, "another-model"]


async def test_a_page_the_blocked_request_had_read_is_not_sent_again_by_the_one_that_takes_its_place(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", REFUSED, REFUSED, "둘째 쪽", "셋째 쪽"), inbox=True) as hub:
        await scanned(hub, "inbox")
        call = hub.provider.call

        async def then_stricter(capability, *sent):
            reply = await call(capability, *sent)
            hub.provider.call = call
            await policy(hub, "cloud_allowed", "local_only")
            return reply
        async with admin_client(hub) as client:
            page = await client.get("/")
            hub.provider.call = then_stricter
            await read_again(client, page)
            await hub.settle()
            blocked, sent = latest(await hub.jobs(OCR)), len(hub.sent(Capability.SEE))
            await policy(hub, "local_only", "cloud_allowed")
            await another_model(hub, Capability.SEE, VISION)
            await read_again(client, await client.get("/"))
            await hub.settle()
        _, body = await current(hub)
    assert (blocked.outcome_code, sent) == (OutcomeCode.POLICY_BLOCKED, 4)
    assert texts(body) == [(1, "첫 쪽"), (2, "둘째 쪽"), (3, "셋째 쪽")] and len(hub.sent(Capability.SEE)) == 5


async def test_a_page_drawn_before_the_last_try_ran_again_starts_nothing(tmp_path):
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, REFUSED, REFUSED)) as hub:
        shown = await scanned(hub, "lecture", 2)
        async with admin_client(hub) as client:
            await read_again(client, await client.get(shown))
            await hub.settle()
            drawn = await client.get(shown)
            await client.post(f"/jobs/{latest(await hub.jobs(OCR)).id}/retry", headers=ORIGIN)
            hub.clock.ahead += timedelta(minutes=1)
            await hub.settle()
            late = await read_again(client, drawn)
            await hub.settle()
    assert late.status_code == 409 and len(hub.sent(Capability.SEE)) == 4


async def test_the_approvals_page_names_what_reads_the_pages_of_a_skipped_reading_later(tmp_path):
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED), inbox=True) as hub:
        await scanned(hub, "inbox", 2)
        await confirm_sends(hub)
        await hub.unfiled(pdf_bytes([IMAGE, IMAGE, IMAGE]), name="other.pdf", mime="application/pdf")
        await hub.settle()
        first = latest(await hub.jobs(OCR))
        async with admin_client(hub) as client:
            await read_again(client, await client.get("/"))
            await hub.settle()
            again = latest(await hub.jobs(OCR))
            page = await client.get("/approvals")
            sections = {job.id: section for section in re.findall(r"<section>.*?</section>", page.text, re.S) for job in (first, again) if job.id in section}
            await decide(hub, client, again, "/skip")
            after = await client.get("/")
    assert "못 읽은 쪽만 다시 읽기" in sections[again.id] and "Reprocess" in sections[again.id]
    assert "못 읽은 쪽만 다시 읽기" not in sections[first.id]
    assert READ_PAGES.search(after.text)


@pytest.mark.parametrize("model", ["the model as it was", "another model"])
async def test_a_classification_its_policy_holds_goes_once_when_the_policy_lets_it(tmp_path, model):
    """What it reads is one file, so holding it back leaves nothing else to write: a reading that adds no text plans no
    second one beside it, whatever model is set by then (#233 decision 15)."""
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, REFUSED), inbox=True) as hub:
        await hub.unfiled(pdf_bytes([IMAGE] * 2), name="scan.pdf", mime="application/pdf")
        while not await hub.jobs(CLASSIFY):
            assert await hub.runner.run_one() is not None
        await policy(hub, "cloud_allowed", "local_only")
        await hub.settle()
        [held] = await hub.jobs(CLASSIFY)
        if model == "another model":
            await another_model(hub)
        async with admin_client(hub) as client:
            await read_again(client, await client.get("/"))
            await hub.settle()
        file = await attachment(hub)
        done = await capture_policy.loosen(hub.core, hub.gateway, file["capture_id"], {file["id"]: "local_only"}, "cloud_allowed", new_id(), now=hub.clock())
        await hub.settle(retries=1)
        made = await hub.artifacts(CLASSIFICATION)
    assert held.outcome_code is OutcomeCode.POLICY_BLOCKED and held.id in done.retried
    assert [each["job_key"] for each in made] == [held.job_key] and len(hub.sent(Capability.GENERATE)) == 1


# A page whose tries ran out.

@pytest.mark.parametrize("where", WRITES)
@pytest.mark.parametrize("reading", ["first", "again"])
async def test_a_page_whose_tries_ran_out_is_left_unread_beside_the_pages_the_job_read(tmp_path, monkeypatch, reading, where):
    """The page fails five times and is not sent by itself again; the pages after it are tried before the job ends."""
    before = 0 if reading == "first" else 4
    provider = Pages(monkeypatch, *([3], [5]) if reading == "first" else ((), [2, 3, 4, 5]))
    async with lecture_hub(tmp_path, answer=provider, inbox=True) as hub:
        shown = await scanned(hub, where, 5)
        async with admin_client(hub) as client:
            if reading == "again":
                provider.bad, provider.refused = {3}, {5}
                await read_again(client, await client.get(shown))
            await hub.settle(retries=6)
            job, (_, body) = latest(await hub.jobs(OCR)), await current(hub)
            sent, follow = len(hub.sent(Capability.SEE)), len(hub.sent(Capability.GENERATE))
            await hub.settle(retries=6)
            page = await client.get(shown)
            quiet, provider.bad = len(hub.sent(Capability.SEE)), set()
            await read_again(client, page)
            await hub.settle()
        _, after = await current(hub)
    assert (job.state, job.outcome_code, job.attempts) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL, jobs.MAX_ATTEMPTS)
    assert texts(body) == [(page, f"{page}쪽의 글") for page in (1, 2, 4)]
    assert answers.unread_pages(body) == {3: answers.TRIES_RAN_OUT, 5: Cut.REFUSED}
    assert follow == (1 if reading == "first" else 2) and quiet == sent == 5 + jobs.MAX_ATTEMPTS - 1 + before
    assert f"3 ({escape(answers.why_cut(answers.TRIES_RAN_OUT))})" in page.text
    assert texts(after) == [(page, f"{page}쪽의 글") for page in (1, 2, 3, 4)] and len(hub.sent(Capability.SEE)) == sent + 2


async def test_a_reading_whose_every_page_failed_fails_without_trying_them_all(tmp_path):
    async with lecture_hub(tmp_path, answer=reader(*DOWN, *DOWN)) as hub:
        await hub.document(await hub.session(), pdf_bytes([IMAGE] * 4))
        await hub.settle(retries=6)
        [job], made = await hub.jobs(OCR), await hub.artifacts(OCR_TEXT)
    assert (job.state, made) == (JobState.FAILED, []) and "RuntimeError" in job.error
    assert len(hub.sent(Capability.SEE)) == jobs.MAX_ATTEMPTS + 1


async def test_the_last_try_that_runs_out_of_time_keeps_the_pages_read(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", *DOWN[1:])) as hub:
        await hub.document(await hub.session(), pdf_bytes([IMAGE] * 2))
        await hub.settle(retries=3)
        call = hub.provider.call

        async def hangs(capability, *sent):
            if capability is Capability.SEE:
                await asyncio.sleep(60)
            return await call(capability, *sent)
        hub.provider.call = hangs
        hub.registry._timeouts[OCR] = timedelta(seconds=8)
        await hub.settle(retries=1)
        [job], (_, body) = await hub.jobs(OCR), await current(hub)
    assert (job.state, job.outcome_code, job.attempts) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL, jobs.MAX_ATTEMPTS)
    assert texts(body) == [(1, "첫 쪽")] and answers.unread_pages(body) == {2: answers.TRIES_RAN_OUT}


async def test_the_pages_the_last_try_had_no_time_for_are_not_laid_to_the_provider(tmp_path):
    """The provider answers every page, slowly: the page says the job stopped before the rest."""
    async with lecture_hub(tmp_path, answer=reader(*["글"] * 4)) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes([IMAGE] * 4))
        while not await hub.jobs(OCR):
            assert await hub.runner.run_one() is not None
        [job] = await hub.jobs(OCR)
        await hub.core.db.write(lambda tx: tx.execute("UPDATE processing_jobs SET attempts = ? WHERE id = ?", (jobs.MAX_ATTEMPTS - 1, job.id)))
        call = hub.provider.call

        async def then_hangs(capability, *sent):
            if len(hub.sent(Capability.SEE)) == 1:
                await asyncio.sleep(60)
            return await call(capability, *sent)
        hub.provider.call = then_hangs
        hub.registry._timeouts[OCR] = timedelta(seconds=8)
        await hub.settle()
        _, body = await current(hub)
        async with admin_client(hub) as client:
            page = await client.get(f"/lectures/{session}")
    assert answers.unread_pages(body) == {2: answers.TRIES_RAN_OUT, 3: answers.NOT_SENT, 4: answers.NOT_SENT}
    assert "3, 4 (not sent, since the job stopped before it)" in page.text and "provider failed" not in page.text


async def test_a_block_at_the_last_try_is_still_a_block(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", *DOWN[1:], "둘째 쪽")) as hub:
        await hub.document(await hub.session(), pdf_bytes([IMAGE] * 2))
        await hub.settle(retries=3)
        await allow_provider(hub, False)
        await hub.settle(retries=1)
        [blocked] = await hub.jobs(OCR)
        assert blocked.state is JobState.BLOCKED and await hub.artifacts(OCR_TEXT) == []
        await allow_provider(hub, True)
        await hub.core.db.write(lambda tx: jobs.retry(tx, blocked.id, now=hub.clock()))
        await hub.settle()
        _, body = await current(hub)
    assert texts(body) == [(1, "첫 쪽"), (2, "둘째 쪽")] and len(hub.sent(Capability.SEE)) == 1 + 4 - 1 + 1 + (len(DOWN) - 4)


# Pages never sent.

def paragraphs(page):
    return re.findall(r'<p class="warning">(.*?)</p>', page.text)


@pytest.mark.parametrize("where", WRITES)
async def test_the_pages_past_the_most_one_reading_takes_are_named_apart_from_the_ones_not_read(tmp_path, monkeypatch, where):
    monkeypatch.setattr(lectures, "OCR_MAX_PAGES", 2)
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, "둘째 쪽"), inbox=True) as hub:
        shown = await scanned(hub, where, 5)
        async with admin_client(hub) as client:
            before = await client.get(shown), await client.get("/jobs")
            await read_again(client, before[0])
            await hub.settle()
            after = await client.get(shown), await client.get("/jobs")
        job = latest(await hub.jobs(OCR))
    for page in before:
        said = " ".join(paragraphs(page))
        assert "못 읽은 쪽 1개: 2 (" in said and "보내지 않은 쪽 3개: 3–5" in said and "The rest of the file is read" not in said
    for page in after:
        said = " ".join(paragraphs(page))
        assert "못 읽은 쪽" not in said and "보내지 않은 쪽 3개: 3–5" in said and READ_PAGES.search(page.text) is None
    assert (job.state, job.outcome_code) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL) and len(hub.sent(Capability.SEE)) == 3


async def test_a_links_page_that_is_a_scanned_pdf_has_its_unread_pages_named_and_read_again(tmp_path):
    scan = response(body=pdf_bytes([IMAGE] * 2), headers=(("Content-Type", "application/pdf"),))
    async with web_server(served(**{"/notice": scan})) as server, \
            lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, "둘째 쪽"), inbox=True, web=fetching(server)) as hub:
        capture = await hub.link(URL)
        await hub.settle()
        async with admin_client(hub) as client:
            page = await client.get("/")
            action = f"/captures/{capture['id']}/loosen"
            await client.post(action, headers=ORIGIN, data={**form_of(page, action), "to": "cloud_allowed"})
            await hub.settle()
            row = row_of(await client.get("/"), capture)
            await read_again(client, await client.get("/"))
            await hub.settle()
            after = row_of(await client.get("/"), capture)
    assert "못 읽은 쪽 1개: 2 (" in row and READ_PAGES.search(row) and READ_PAGES.search(after) is None


# Two notes.

async def note_waiting(hub):
    """A lecture's scan whose second page was not read, its note awaiting approval."""
    session = await hub.session()
    await hub.document(session, pdf_bytes([IMAGE] * 2))
    while not await hub.jobs(NOTE):
        await hub.runner.run_one()
    await confirm_sends(hub)
    await hub.settle()
    return session


@pytest.mark.parametrize("way", ["read again", "Reprocess"])
async def test_a_note_planned_after_another_awaiting_approval_takes_its_place(tmp_path, way):
    more = ("둘째 쪽",) if way == "read again" else ("첫 쪽 다시", "둘째 쪽 다시")
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, *more)) as hub:
        session = await note_waiting(hub)
        [old] = await hub.jobs(NOTE)
        async with admin_client(hub) as client:
            drawn = await client.get("/approvals")
            if way == "read again":
                await read_again(client, await client.get(f"/lectures/{session}"))
                await hub.settle()
            else:
                await reprocess(hub, client)
            await decide(hub, client, latest(await hub.jobs(OCR)))
            ended, new = await hub.jobs(NOTE)
            late = await client.post(f"/approvals/{old.id}", headers=ORIGIN, data=form_of(drawn, f"/approvals/{old.id}"))
            page = await client.get("/approvals")
            await decide(hub, client, new)
            await hub.settle(retries=1)
        made, notes = await hub.artifacts(LECTURE_NOTE), await hub.jobs(NOTE)
    assert jobs.awaiting_approval(old) and jobs.awaiting_approval(new)
    assert (ended.id, ended.state, ended.error, ended.estimate) == (old.id, JobState.CANCELLED, jobs.SUPERSEDED, None)
    assert late.status_code == 409 and page.text.count("<section>") == 1
    assert [note["job_key"] for note in made] == [new.job_key] and len(notes) == 2 and len(hub.sent(Capability.GENERATE)) == 1


async def test_the_older_note_ends_as_the_later_one_is_planned_not_once_it_ran(tmp_path):
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, "둘째 쪽")) as hub:
        session = await note_waiting(hub)
        await confirm_sends(hub, False)
        async with admin_client(hub) as client:
            await read_again(client, await client.get(f"/lectures/{session}"))
        read = await hub.runner.run_one()
        notes = await hub.jobs(NOTE)
    assert (read.job_type, read.state) == (OCR, JobState.SUCCEEDED)
    assert [job.state for job in notes] == [JobState.CANCELLED, JobState.PENDING]


async def test_an_older_note_that_comes_to_await_approval_after_a_later_one_was_planned_ends(tmp_path):
    """It waited to be tried again when the later one was planned, so it awaited no approval then."""
    see = reader(*ONE_REFUSED, "둘째 쪽")
    failing = [RuntimeError("down")]

    def answer(capability, payload):
        if capability is Capability.GENERATE and failing:
            raise failing.pop()
        return see(capability, payload)
    async with lecture_hub(tmp_path, answer=answer) as hub:
        shown = await scanned_once(hub)
        [old] = await hub.jobs(NOTE)
        async with admin_client(hub) as client:
            await read_again(client, await client.get(shown))
            await confirm_sends(hub)
            await hub.settle()
            await decide(hub, client, latest(await hub.jobs(OCR)))
            await hub.settle(retries=2)
        notes = await hub.jobs(NOTE)
    assert old.state is JobState.RETRY_WAIT
    assert [(job.state, jobs.awaiting_approval(job)) for job in notes] == [(JobState.CANCELLED, False), (JobState.BLOCKED, True)]


async def scanned_once(hub):
    session = await hub.session()
    await hub.document(session, pdf_bytes([IMAGE] * 2))
    await hub.settle()
    return f"/lectures/{session}"


# What the review of PR #241 found (decisions 10 to 14).

async def patched(hub, attachment_id, before, to):
    [done] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "patch", "entity": "attachment", "id": attachment_id,
                                                  "set": {"cloud_policy": {"from": before, "to": to}}}], hub.core.hub_device)
    assert done["result"] == "applied"


async def text_file(hub, session, text, name):
    return (await hub.document(session, text.encode(), name=name, mime="text/plain"))["attachments"][0]


@pytest.mark.parametrize("end", ["skipped", "refused", "blank", "down"])
async def test_a_note_its_policy_kept_from_going_out_did_not_read_the_files_left(tmp_path, end):
    replies = {"skipped": (), "refused": (REFUSED,), "blank": ("",), "down": DOWN}[end]
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, *replies)) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes([IMAGE] * 2))
        other = await text_file(hub, session, "나중 글", "notes.txt")
        while not await hub.jobs(NOTE):
            await hub.runner.run_one()
        await confirm_sends(hub)
        await hub.settle()
        async with admin_client(hub) as client:
            await read_again(client, await client.get(f"/lectures/{session}"))
            await hub.settle()
            await patched(hub, other["id"], "cloud_allowed", "local_only")
            await decide(hub, client, (await hub.jobs(NOTE))[0])
            held = await hub.jobs(NOTE)
            await confirm_sends(hub, end != "down")
            await decide(hub, client, latest(await hub.jobs(OCR)), "/skip" if end == "skipped" else "")
            await hub.settle(retries=6)
        blocked, note = await hub.jobs(NOTE)
        left_out = await hub.left_out(note) if end == "down" else None
    assert [job.outcome_code for job in held] == [OutcomeCode.POLICY_BLOCKED] == [blocked.outcome_code]
    assert note.state is JobState.SUCCEEDED and left_out == (1, 0) if end == "down" else jobs.awaiting_approval(note)
    assert len(note.params["inputs"]) == 1


@pytest.mark.parametrize("ended", ["skipped", "cancelled", "failed"])
async def test_a_note_the_user_let_go_or_that_was_sent_is_not_sent_again_by_a_reading_without_text(tmp_path, ended):
    """The user said no to it, or paid for it once; the model set since would make it another job."""
    see = reader(*ONE_REFUSED, "")

    def answer(capability, payload):
        if capability is Capability.GENERATE and ended == "failed":
            return "not JSON"
        return see(capability, payload)
    async with lecture_hub(tmp_path, answer=answer) as hub:
        if ended == "failed":
            session = (await scanned_once(hub)).rsplit("/", 1)[1]
        else:
            session = await note_waiting(hub)
        [note] = await hub.jobs(NOTE)
        async with admin_client(hub) as client:
            if ended == "skipped":
                await decide(hub, client, note, "/skip")
            elif ended == "cancelled":
                await hub.core.db.write(lambda tx: jobs.retry(tx, note.id, now=hub.clock()))
                assert (await client.post(f"/jobs/{note.id}/cancel", headers=ORIGIN)).status_code == 303
            await confirm_sends(hub, False)
            await another_model(hub)
            sent = len(hub.sent(Capability.GENERATE))
            await read_again(client, await client.get(f"/lectures/{session}"))
            await hub.settle(retries=1)
        [same], (_, body) = await hub.jobs(NOTE), await current(hub)
    assert same.state is (JobState.FAILED if ended == "failed" else JobState.CANCELLED) and answers.unread_pages(body) == {}
    assert len(hub.sent(Capability.GENERATE)) == sent


async def test_the_pages_read_are_taken_over_through_each_model_asked_and_the_ended_jobs_keep_no_text(tmp_path):
    """The refused page is asked again by the next model, the read one is not; a last asking that fails leaves nothing."""
    replies = (REFUSED, REFUSED, REFUSED, "둘째 쪽", REFUSED, "넷째 쪽", "셋째 쪽")
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", *replies), inbox=True) as hub:
        await scanned(hub, "inbox", 4)
        work, call = hub.core.layout.work, hub.provider.call

        async def stricter_after_two(capability, *sent):
            reply = await call(capability, *sent)
            if len(hub.sent(Capability.SEE)) == 6:
                hub.provider.call = call
                await policy(hub, "cloud_allowed", "local_only")
            return reply

        def kept():
            return {path.parent.parent.name: set() for path in work.rglob("*.json")}
        async with admin_client(hub) as client:
            page = await client.get("/")
            hub.provider.call = stricter_after_two
            await read_again(client, page)
            await hub.settle()
            asked = [latest(await hub.jobs(OCR))]
            for model in ("model-b", "model-c"):
                await another_model(hub, Capability.SEE, VISION, model)
                await read_again(client, await client.get("/"))
                asked.append(latest(await hub.jobs(OCR)))
                assert set(kept()) == {asked[-1].id}
                if model == "model-b":
                    await hub.settle()
            await policy(hub, "local_only", "cloud_allowed")
            await hub.core.db.write(lambda tx: jobs.retry(tx, asked[-1].id, now=hub.clock())) if latest(await hub.jobs(OCR)).state is JobState.BLOCKED else None
            await hub.settle(retries=1)
        _, body = await current(hub)
        assert kept() == {}
    assert texts(body) == [(1, "첫 쪽"), (2, "둘째 쪽"), (3, "넷째 쪽"), (4, "셋째 쪽")]
    assert len(hub.sent(Capability.SEE)) == 8


@pytest.mark.parametrize("fails", ["at the press", "until the second try"])
async def test_a_page_that_cannot_be_taken_over_stays_and_is_taken_as_the_job_starts(tmp_path, monkeypatch, fails):
    """The disk is full as the later request copies page 2: its answer was paid for, and is not asked for again."""
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", REFUSED, REFUSED, "둘째 쪽", "셋째 쪽"), inbox=True) as hub:
        await scanned(hub, "inbox")
        call, keep = hub.provider.call, lectures._keep_read

        async def then_stricter(capability, *sent):
            reply = await call(capability, *sent)
            hub.provider.call = call
            await policy(hub, "cloud_allowed", "local_only")
            return reply

        def full(*page):
            raise OSError(28, "No space left on device")

        def left():
            return [(path.parent.parent.name, path.name) for path in hub.core.layout.work.rglob("*.json")]
        async with admin_client(hub) as client:
            page = await client.get("/")
            hub.provider.call = then_stricter
            await read_again(client, page)
            await hub.settle()
            blocked = latest(await hub.jobs(OCR))
            await policy(hub, "local_only", "cloud_allowed")
            await another_model(hub, Capability.SEE, VISION)
            page = await client.get("/")
            monkeypatch.setattr(lectures, "_keep_read", full)
            assert (await read_again(client, page)).status_code == 303
            assert left() == [(blocked.id, "2.json")]
            if fails == "until the second try":
                await hub.settle()
                assert left() == [(blocked.id, "2.json")] and len(hub.sent(Capability.SEE)) == 4
            monkeypatch.setattr(lectures, "_keep_read", keep)
            await hub.settle(retries=1)
        _, body = await current(hub)
        assert left() == []
    assert texts(body) == [(1, "첫 쪽"), (2, "둘째 쪽"), (3, "셋째 쪽")] and len(hub.sent(Capability.SEE)) == 5


async def test_a_page_refused_in_an_earlier_asking_is_asked_again_when_the_model_is_set_back(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", REFUSED, REFUSED, REFUSED, "둘째 쪽", "셋째 쪽"), inbox=True) as hub:
        await scanned(hub, "inbox", 3)
        call = hub.provider.call

        async def then_stricter(capability, *sent):
            reply = await call(capability, *sent)
            hub.provider.call = call
            await policy(hub, "cloud_allowed", "local_only")
            return reply
        async with admin_client(hub) as client:
            page = await client.get("/")
            hub.provider.call = then_stricter
            await read_again(client, page)
            await hub.settle()
            for route in (Route(VISION.provider, "model-b"), VISION):
                await another_model(hub, Capability.SEE, VISION, route.model)
                await read_again(client, await client.get("/"))
                await hub.settle()
            await policy(hub, "local_only", "cloud_allowed")
            await client.post(f"/jobs/{latest(await hub.jobs(OCR)).id}/retry", headers=ORIGIN)
            await hub.settle()
        _, body = await current(hub)
    assert texts(body) == [(1, "첫 쪽"), (2, "둘째 쪽"), (3, "셋째 쪽")] and len(hub.sent(Capability.SEE)) == 6


async def test_the_text_a_failed_asking_took_over_is_gone_with_it(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", REFUSED, REFUSED, "둘째 쪽"), inbox=True) as hub:
        await scanned(hub, "inbox")
        call = hub.provider.call

        async def then_stricter(capability, *sent):
            reply = await call(capability, *sent)
            hub.provider.call = call
            await policy(hub, "cloud_allowed", "local_only")
            return reply
        async with admin_client(hub) as client:
            page = await client.get("/")
            hub.provider.call = then_stricter
            await read_again(client, page)
            await hub.settle()
            await another_model(hub, Capability.SEE, VISION)
            await read_again(client, await client.get("/"))
            later = latest(await hub.jobs(OCR))
            moved = [path for path in hub.core.layout.work.rglob("*.json")]
            assert (await client.post(f"/jobs/{later.id}/cancel", headers=ORIGIN)).status_code == 303
        assert [path.name for path in moved] == ["2.json"] and later.id in str(moved[0])
        assert list(hub.core.layout.work.rglob("*.json")) == []


async def test_a_note_whose_place_was_taken_is_written_anew_once_the_later_one_loses_its_file(tmp_path):
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await hub.session()
        await text_file(hub, session, "가", "a.txt")
        await hub.settle()
        other = await text_file(hub, session, "나", "b.txt")
        await hub.settle()
        first, both = await hub.jobs(NOTE)
        await purge.purge_blob(hub.core.db, hub.core.blobs, other["blob_sha256"], hooks=hub.core.purge_hooks)
        await hub.settle(retries=1)
        ended, _, anew = await hub.jobs(NOTE)
        async with admin_client(hub) as client:
            await decide(hub, client, anew)
        await hub.core.db.write(lambda tx: lectures._plan_again(tx, [session], both, hub.runner.context))
        await hub.settle(retries=1)
        notes = await hub.jobs(NOTE)
    assert (first.id, ended.state, ended.error) == (ended.id, JobState.CANCELLED, jobs.SUPERSEDED)
    assert jobs.awaiting_approval(anew) and anew.params["inputs"] == first.params["inputs"]
    assert len(notes) == 3 and notes[-1].state is JobState.SUCCEEDED and len(hub.sent(Capability.GENERATE)) == 1


async def test_a_model_changed_and_set_back_leaves_the_note_that_waits_to_go_by_its_own(tmp_path):
    """The Approvals page showed that model (#263 decision 8), and the text is the same (decision 1)."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await hub.session()
        await text_file(hub, session, "가", "a.txt")
        await hub.settle()
        [old] = await hub.jobs(NOTE)
        [read] = await hub.jobs(IDENTIFY)
        for route in ("another-model", LLM.model):
            await another_model(hub, was=Route(LLM.provider, route)) if route != LLM.model else await hub.core.db.write(
                lambda tx: provider_settings.set_route(tx, Capability.GENERATE, LLM))
            await hub.core.db.write(lambda tx: lectures._plan_again(tx, [session], read, hub.runner.context))
            await hub.settle()
            async with admin_client(hub) as client:
                for job in await hub.jobs(NOTE):
                    if jobs.awaiting_approval(job):
                        await decide(hub, client, job)
        notes = await hub.jobs(NOTE)
    assert [(job.id, job.state) for job in notes] == [(old.id, JobState.SUCCEEDED)] and len(hub.sent(Capability.GENERATE)) == 1


async def test_an_older_note_waiting_to_be_tried_again_ends_as_a_later_one_is_planned(tmp_path):
    see = reader(*ONE_REFUSED, "둘째 쪽")
    failing = [RuntimeError("down")]

    def answer(capability, payload):
        if capability is Capability.GENERATE and failing:
            raise failing.pop()
        return see(capability, payload)
    async with lecture_hub(tmp_path, answer=answer) as hub:
        shown = await scanned_once(hub)
        async with admin_client(hub) as client:
            await read_again(client, await client.get(shown))
            await hub.settle(retries=2)
        (old, new), notes = await hub.jobs(NOTE), await hub.artifacts(LECTURE_NOTE)
    assert (old.state, old.error, new.state) == (JobState.CANCELLED, jobs.SUPERSEDED, JobState.SUCCEEDED)
    assert [note["job_key"] for note in notes] == [new.job_key] and len(hub.sent(Capability.GENERATE)) == 2


@pytest.mark.parametrize("approved", [True, False])
async def test_an_earlier_note_run_again_for_a_file_allowed_since_is_the_one_that_stands(tmp_path, approved):
    """The note of both files was held back by one's policy, and the note of the other took its turn; allowing the file
    runs the first one again (allow_cloud), which is what planning would write now, however old its job is: it waits, or
    goes out on the approval it has, and the narrower one is not to be written after it."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await hub.session()
        await text_file(hub, session, "가", "a.txt")
        other = await text_file(hub, session, "나", "b.txt")
        await hub.settle()
        async with admin_client(hub) as client:
            await patched(hub, other["id"], "cloud_allowed", "local_only")
            if approved:
                await decide(hub, client, latest(await hub.jobs(NOTE)))
            else:
                await hub.core.db.write(lambda tx: jobs.retry(tx, latest(jobs_of_note(tx, session)).id, now=hub.clock()))
                await hub.settle()
            before = await hub.jobs(NOTE)
            action = f"/lectures/{session}/allow-cloud"
            assert (await client.post(action, headers=ORIGIN, data=form_of(await client.get(f"/lectures/{session}"), action))).status_code == 303
            await hub.settle()
        both, one = await hub.jobs(NOTE)
    assert [job.outcome_code for job in before] == [OutcomeCode.POLICY_BLOCKED, OutcomeCode.CONFIRMATION_REQUIRED]
    assert both.state is JobState.SUCCEEDED if approved else jobs.awaiting_approval(both)
    assert (one.state, one.error) == (JobState.CANCELLED, jobs.SUPERSEDED) and len(hub.sent(Capability.GENERATE)) == approved


def jobs_of_note(tx, session):
    return [job for job in jobs.of_subject(tx, f"item:{session}") if job.job_type == NOTE]


@pytest.mark.parametrize("model", ["the model as it was", "another model"])
async def test_a_first_reading_that_wakes_after_a_reprocess_sends_and_records_nothing(tmp_path, model):
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", DOWN[0], "다시 첫 쪽", "다시 둘째 쪽", "늦은 둘째 쪽")) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes([IMAGE] * 2))
        await hub.settle()
        [waiting] = await hub.jobs(OCR)
        async with admin_client(hub) as client:
            assert (await client.post(f"/captures/{(await attachment(hub))['capture_id']}/reprocess", headers=ORIGIN)).status_code == 303
            await hub.settle()
        read, _ = await current(hub)
        if model == "another model":
            await another_model(hub)
        await hub.settle(retries=2)
        (first, again), (now, body), notes = await hub.jobs(OCR), await current(hub), await hub.jobs(NOTE)
    assert waiting.state is JobState.RETRY_WAIT and again.state is JobState.SUCCEEDED
    assert (first.state, first.error) == (JobState.FAILED, lectures.READ_SINCE) and now["id"] == read["id"]
    assert texts(body) == [(1, "다시 첫 쪽"), (2, "다시 둘째 쪽")]
    assert len(hub.sent(Capability.SEE)) == 4 and len(notes) == len(hub.sent(Capability.GENERATE)) == 1


async def test_a_first_reading_still_going_as_a_reprocess_records_the_file_records_nothing(tmp_path):
    """The runner leaves behind a job that does not stop, and runs the next: whether a later reading stands is asked
    again as this one records."""
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", "늦은 둘째 쪽", "다시 첫 쪽", "다시 둘째 쪽")) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes([IMAGE] * 2))
        call = hub.provider.call
        async with admin_client(hub) as client:
            async def overtaken(capability, *sent):
                reply = await call(capability, *sent)
                if len(hub.sent(Capability.SEE)) == 2:
                    hub.provider.call = call
                    assert (await client.post(f"/captures/{(await attachment(hub))['capture_id']}/reprocess", headers=ORIGIN)).status_code == 303
                    while not await hub.artifacts(OCR_TEXT):
                        assert await hub.runner.run_one() is not None
                return reply
            hub.provider.call = overtaken
            await hub.settle()
        (first, again), (_, body) = await hub.jobs(OCR), await current(hub)
        assert len(await hub.artifacts(OCR_TEXT)) == 1
    assert (first.state, first.error) == (JobState.FAILED, lectures.READ_SINCE) and again.state is JobState.SUCCEEDED
    assert texts(body) == [(1, "다시 첫 쪽"), (2, "다시 둘째 쪽")]


async def test_a_blocked_reprocess_stands_beside_a_pressed_reading_and_still_reads_the_file(tmp_path):
    """Pressing ends only an earlier pressing: a Reprocess the user asked for is not one."""
    async with lecture_hub(tmp_path, answer=reader(*ONE_REFUSED, "둘째 쪽", "다시 첫 쪽", "다시 둘째 쪽")) as hub:
        shown = await scanned(hub, "lecture", 2)
        async with admin_client(hub) as client:
            await allow_provider(hub, False)
            await reprocess(hub, client)
            whole = latest(await hub.jobs(OCR))
            await allow_provider(hub, True)
            await read_again(client, await client.get(shown))
            await hub.settle()
            beside = (await hub.jobs(OCR))[1]
            await client.post(f"/jobs/{whole.id}/retry", headers=ORIGIN)
            await hub.settle()
        _, body = await current(hub)
    assert whole.state is beside.state is JobState.BLOCKED
    assert texts(body) == [(1, "다시 첫 쪽"), (2, "다시 둘째 쪽")]
