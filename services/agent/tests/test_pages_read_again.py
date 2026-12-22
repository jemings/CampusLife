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
from test_web_snapshots import fetching, response
from web_server import web_server

from campuslife_hub import answers, artifacts, jobs, lectures, mutations
from campuslife_hub.classify import CLASSIFICATION, CLASSIFY
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import LECTURE_NOTE, NOTE, OCR, OCR_TEXT
from campuslife_hub.providers import Capability, Cut, Route
from campuslife_hub.providers import settings as provider_settings

DOWN = [RuntimeError("the provider failed")] * jobs.MAX_ATTEMPTS
REFUSED = ("", Cut.REFUSED)
ONE_REFUSED = ("첫 쪽", REFUSED)
WRITES = {"lecture": NOTE, "inbox": CLASSIFY}


async def another_model(hub, capability=Capability.GENERATE, was=LLM):
    def write(tx):
        route = Route(was.provider, "another-model")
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
    assert held == 1 and len(notes) == 2 and len(notes[-1].params["inputs"]) == 3 and jobs.awaiting_approval(notes[-1])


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
    assert (old.state, old.error) == (JobState.CANCELLED, lectures.SUPERSEDED) and new.outcome_code is OutcomeCode.POLICY_BLOCKED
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


# A page whose tries ran out.

@pytest.mark.parametrize("where", WRITES)
@pytest.mark.parametrize("reading", ["first", "again"])
async def test_a_page_whose_tries_ran_out_is_left_unread_beside_the_pages_the_job_read(tmp_path, reading, where):
    """The page fails five times and is not sent by itself again; the pages after it are tried before the job ends."""
    before = () if reading == "first" else (REFUSED,) * 4
    replies = (*before, "첫 쪽", *DOWN, "셋째 쪽", REFUSED, "둘째 쪽", REFUSED)
    async with lecture_hub(tmp_path, answer=reader("표지", *replies), inbox=True) as hub:
        shown = await scanned(hub, where, 5)
        async with admin_client(hub) as client:
            if reading == "again":
                await read_again(client, await client.get(shown))
            await hub.settle(retries=6)
            job, (_, body) = latest(await hub.jobs(OCR)), await current(hub)
            sent, follow = len(hub.sent(Capability.SEE)), len(hub.sent(Capability.GENERATE))
            await hub.settle(retries=6)
            page = await client.get(shown)
            quiet = len(hub.sent(Capability.SEE))
            await read_again(client, page)
            await hub.settle()
        _, after = await current(hub)
    assert (job.state, job.outcome_code, job.attempts) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL, jobs.MAX_ATTEMPTS)
    assert texts(body) == [(1, "표지"), (2, "첫 쪽"), (4, "셋째 쪽")]
    assert answers.unread_pages(body) == {3: answers.TRIES_RAN_OUT, 5: Cut.REFUSED}
    assert follow == (1 if reading == "first" else 2) and quiet == sent == 5 + jobs.MAX_ATTEMPTS - 1 + len(before)
    assert f"3 ({escape(answers.why_cut(answers.TRIES_RAN_OUT))})" in page.text
    assert texts(after) == [(1, "표지"), (2, "첫 쪽"), (3, "둘째 쪽"), (4, "셋째 쪽")] and len(hub.sent(Capability.SEE)) == sent + 2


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
    assert (ended.id, ended.state, ended.error, ended.estimate) == (old.id, JobState.CANCELLED, lectures.SUPERSEDED, None)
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
