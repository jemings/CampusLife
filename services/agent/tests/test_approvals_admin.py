"""The Approvals page (#8 decisions 9, 20 and 27): a job blocked for a confirmation or the budget keeps the Estimate it
was denied with, and the page approves exactly what it shows, then retries the job. Synthetic recordings, the fake
provider."""

from decimal import Decimal

from lecture_harness import LLM, SEGMENT_0, SEGMENT_1, STT, admin_client, form_of, lecture_hub
from test_admin import ORIGIN

from campuslife_hub import jobs, purge
from campuslife_hub.jobs import Blocked, JobState, OutcomeCode, Succeeded
from campuslife_hub.lectures import NOTE, TRANSCRIBE
from campuslife_hub.providers import Capability
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.purge import PurgeHooks


async def approvals(hub):
    return await hub.core.db.read(lambda snap: snap.execute("SELECT job_key, kind, estimate FROM provider_approvals ORDER BY job_key, kind").fetchall())


async def held(hub, job_type=TRANSCRIBE):
    [job] = await hub.jobs(job_type)
    return job


def approve_form(page, job):
    return form_of(page, f"/approvals/{job.id}")


async def test_a_send_waiting_for_confirmation_is_approved_for_what_the_page_shows_and_its_job_runs_again(tmp_path):
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        async with admin_client(hub) as client:
            shown = await client.get("/approvals")
            form = approve_form(shown, blocked)
            sent = await client.post(f"/approvals/{blocked.id}", data=form, headers=ORIGIN)
            retried = await held(hub)
            rows = await approvals(hub)
            await hub.settle()

    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, OutcomeCode.CONFIRMATION_REQUIRED)
    assert blocked.estimate is not None and blocked.estimate["approve_usd"] is not None
    assert blocked.estimate["provider"] == STT.provider and blocked.estimate["model"] == STT.model
    assert form == {"approval": "confirmation", "approve_usd": blocked.estimate["approve_usd"]}
    assert f"Approve {blocked.estimate['approve_usd']} USD for this job" in shown.text and "Approvals (1)" in shown.text
    assert sent.status_code == 303
    assert rows == [(blocked.job_key, "confirmation", blocked.estimate["approve_usd"])]
    assert (retried.state, retried.estimate) == (JobState.PENDING, None)
    assert hub.sent(Capability.TRANSCRIBE)


async def test_a_note_past_the_budget_says_so_on_its_session_and_is_written_once_the_budget_is_approved(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        await hub.core.db.write(lambda tx: provider_settings.set_price(tx, LLM, "output_tokens", Decimal("1")))
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub, NOTE)
        async with admin_client(hub) as client:
            waiting = await client.get(f"/lectures/{session}")
            form = approve_form(await client.get("/approvals"), blocked)
            sent = await client.post(f"/approvals/{blocked.id}", data=form, headers=ORIGIN)
            await hub.settle()
            written = await client.get(f"/lectures/{session}")
        note = await held(hub, NOTE)

    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, OutcomeCode.BUDGET_BLOCKED)
    assert 'href="/approvals"' in waiting.text.split("<main>")[1]
    assert form["approval"] == "budget" and sent.status_code == 303
    assert (note.id, note.state) == (blocked.id, JobState.SUCCEEDED) and 'href="/approvals"' not in written.text.split("<main>")[1]


async def test_a_price_the_hub_does_not_know_is_approved_as_unknown(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        await hub.core.db.write(lambda tx: provider_settings.set_price(tx, STT, "audio_seconds", None))
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        async with admin_client(hub) as client:
            shown = await client.get("/approvals")
            form = approve_form(shown, blocked)
            sent = await client.post(f"/approvals/{blocked.id}", data=form, headers=ORIGIN)
        rows = await approvals(hub)

    assert (blocked.outcome_code, blocked.estimate["approve_usd"]) == (OutcomeCode.CONFIRMATION_REQUIRED, None)
    assert form["approve_usd"] == "" and "Approve a send whose price is not known" in shown.text
    assert sent.status_code == 303 and rows == [(blocked.job_key, "confirmation", None)]


async def test_an_approval_of_another_amount_or_kind_or_of_a_page_gone_stale_records_nothing(tmp_path):
    """What the page showed is checked against the job in the transaction that approves: the job still blocked, for
    the kind named, with the amount shown (None only as None)."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        amount = blocked.estimate["approve_usd"]
        async with admin_client(hub) as client:
            form = approve_form(await client.get("/approvals"), blocked)
            other_amount = await client.post(f"/approvals/{blocked.id}", data={**form, "approve_usd": str(Decimal(amount) * 2)}, headers=ORIGIN)
            unknown = await client.post(f"/approvals/{blocked.id}", data={**form, "approve_usd": ""}, headers=ORIGIN)
            other_kind = await client.post(f"/approvals/{blocked.id}", data={**form, "approval": "budget"}, headers=ORIGIN)
            still = await held(hub)
            await hub.core.db.write(lambda tx: jobs.retry(tx, blocked.id, now=hub.clock()))
            stale = await client.post(f"/approvals/{blocked.id}", data=form, headers=ORIGIN)
            not_a_form = await client.post(f"/approvals/{blocked.id}", data={**form, "approve_usd": "-1"}, headers=ORIGIN)
            no_job = await client.post("/approvals/00000000-0000-4000-8000-000000000000", data=form, headers=ORIGIN)
        rows = await approvals(hub)

    assert [response.status_code for response in (other_amount, unknown, other_kind, stale)] == [409] * 4
    assert "Nothing was approved" in other_amount.text
    assert (still.state, still.estimate) == (JobState.BLOCKED, blocked.estimate)
    assert (not_a_form.status_code, no_job.status_code) == (400, 404)
    assert rows == []


async def test_a_blocked_job_keeps_the_estimate_it_was_denied_with_until_it_finishes_otherwise_or_is_retried(tmp_path):
    """#8 decision 20: Denied.blocked() carries Estimate.to_json; finish and retry clear it."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)

        def run_again(tx):
            retried = jobs.retry(tx, blocked.id, now=hub.clock())
            claimed = jobs.claim(tx, [TRANSCRIBE], now=hub.clock())
            again = jobs.finish(tx, claimed.id, Blocked(OutcomeCode.NOT_SET_UP, "no key"))
            jobs.retry(tx, blocked.id, now=hub.clock())
            jobs.claim(tx, [TRANSCRIBE], now=hub.clock())
            done = jobs.finish(tx, claimed.id, Succeeded())
            return retried, again, done

        retried, again, done = await hub.core.db.write(run_again)

    assert blocked.estimate["capability"] == "transcribe" and blocked.estimate["job_key"] == blocked.job_key
    assert (retried.estimate, again.estimate, done.estimate) == (None, None, None)


async def test_every_page_names_the_approvals_waiting_the_costs_and_the_provider_settings(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        async with admin_client(hub) as client:
            page = (await client.get("/lectures")).text

    nav = page.split("<nav>")[1].split("</nav>")[0]
    assert '<a href="/approvals">Approvals</a>' in nav and '<a href="/costs">Costs</a>' in nav and '<a href="/providers">Providers</a>' in nav


# Fix 1 of the review of #160.

async def test_a_job_whose_recording_was_purged_waits_for_no_approval_and_an_approval_of_it_records_nothing(tmp_path):
    """The purge leaves the blocked job under a released key; it is history, not something to approve."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        capture = await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        await purge.purge_blob(hub.core.db, hub.core.blobs, capture["attachments"][0]["blob_sha256"], hooks=PurgeHooks())
        form = {"approval": "confirmation", "approve_usd": blocked.estimate["approve_usd"]}
        async with admin_client(hub) as client:
            shown = await client.get("/approvals")
            sent = await client.post(f"/approvals/{blocked.id}", data=form, headers=ORIGIN)
        rows = await approvals(hub)
        still = await held(hub)

    assert jobs.is_released(still) and still.state is JobState.BLOCKED
    assert "Approvals (1)" not in shown.text and f'action="/approvals/{blocked.id}"' not in shown.text
    assert sent.status_code == 409 and "Nothing was approved" in sent.text and rows == []


async def test_an_amount_posted_for_a_send_whose_price_is_not_known_records_nothing(tmp_path):
    """Decision 20: None only as None, the other way round too."""
    async with lecture_hub(tmp_path) as hub:
        await hub.core.db.write(lambda tx: provider_settings.set_price(tx, STT, "audio_seconds", None))
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        async with admin_client(hub) as client:
            form = approve_form(await client.get("/approvals"), blocked)
            sent = await client.post(f"/approvals/{blocked.id}", data={**form, "approve_usd": "0"}, headers=ORIGIN)
        rows = await approvals(hub)

    assert blocked.estimate["approve_usd"] is None
    assert sent.status_code == 409 and rows == []


async def test_an_approval_wakes_the_runner_to_send_at_once(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        woken = []
        monkeypatch.setattr(hub.runner, "wake", lambda: woken.append(1))
        async with admin_client(hub) as client:
            form = approve_form(await client.get("/approvals"), blocked)
            refused = await client.post(f"/approvals/{blocked.id}", data={**form, "approve_usd": "9"}, headers=ORIGIN)
            woken_before = list(woken)
            sent = await client.post(f"/approvals/{blocked.id}", data=form, headers=ORIGIN)

    assert (refused.status_code, woken_before) == (409, [])
    assert sent.status_code == 303 and woken == [1]



# Fix 2 of the review of #160.

async def test_an_approval_of_a_job_that_waits_for_a_setting_records_nothing(tmp_path):
    async with lecture_hub(tmp_path, routes=False) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        async with admin_client(hub) as client:
            sent = await client.post(f"/approvals/{blocked.id}", data={"approval": "confirmation", "approve_usd": ""}, headers=ORIGIN)
        rows = await approvals(hub)

    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, OutcomeCode.NOT_SET_UP)
    assert sent.status_code == 409 and rows == []


async def test_the_latest_send_waiting_for_an_approval_is_listed_first(tmp_path):
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.recording(session, segments=(SEGMENT_0,))
        await hub.settle()
        older, newer = await hub.core.db.read(lambda snap: [job_id for (job_id,) in snap.execute(
            "SELECT id FROM processing_jobs WHERE job_type = ? AND state = 'blocked' ORDER BY rowid", (TRANSCRIBE,))])
        async with admin_client(hub) as client:
            page = (await client.get("/approvals")).text

    assert page.index(f'action="/approvals/{newer}"') < page.index(f'action="/approvals/{older}"')
