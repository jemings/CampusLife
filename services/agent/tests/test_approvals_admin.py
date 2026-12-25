"""The Approvals page (#8 decisions 9, 20 and 27): a job blocked for a confirmation or the budget keeps the Estimate it
was denied with, and the page approves exactly what it shows, then retries the job. Synthetic recordings, the fake
provider."""

from decimal import Decimal

import pytest

from lecture_harness import LLM, SEGMENT_0, SEGMENT_1, STT, admin_client, form_of, lecture_hub
from test_admin import ORIGIN

from campuslife_hub import ingest, jobs, purge
from campuslife_hub.approvals_admin import KIND_OF
from campuslife_hub.jobs import Blocked, JobState, OutcomeCode, Succeeded
from campuslife_hub.lectures import NOTE, TRANSCRIBE, TRANSCRIPT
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
    assert f"Approve {blocked.estimate['approve_usd']} USD for this job" in shown.text and "Approvals (1)" in shown.text and "복원 전에" not in shown.text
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


# #189 decision 3: a send held for approval can be skipped.

def skip_form(page, job):
    return form_of(page, f"/approvals/{job.id}/skip")


async def test_a_send_waiting_for_confirmation_is_skipped_and_its_job_ends_cancelled_without_sending(tmp_path):
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        async with admin_client(hub) as client:
            shown = await client.get("/approvals")
            form = skip_form(shown, blocked)
            sent = await client.post(f"/approvals/{blocked.id}/skip", data=form, headers=ORIGIN)
            await hub.settle()
            after = await client.get("/approvals")
        skipped = await held(hub)
        rows = await approvals(hub)

    assert form == {"approval": "confirmation"} and "Skip" in shown.text
    assert sent.status_code == 303
    assert (skipped.state, skipped.error, skipped.estimate) == (JobState.CANCELLED, jobs.SKIPPED, None)
    assert hub.sent(Capability.TRANSCRIBE) == [] and rows == []
    assert f'action="/approvals/{blocked.id}' not in after.text and "Approvals (1)" not in after.text


@pytest.mark.parametrize("held_back", ["policy", "setting"])
async def test_a_job_held_back_by_its_policy_or_a_setting_offers_no_skip_and_a_skip_of_it_changes_nothing(tmp_path, held_back):
    """Skipping is for a send awaiting approval only: a job its policy or a missing setting holds back is let go by
    allowing it or setting it up, never by a skip."""
    async with lecture_hub(tmp_path, routes=held_back != "setting") as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,), policy="local_only" if held_back == "policy" else "cloud_allowed")
        await hub.settle()
        blocked = await held(hub)
        async with admin_client(hub) as client:
            shown = await client.get("/approvals")
            sent = [await client.post(f"/approvals/{blocked.id}/skip", data={"approval": kind}, headers=ORIGIN) for kind in ("confirmation", "budget")]
        still = await held(hub)

    expected = OutcomeCode.POLICY_BLOCKED if held_back == "policy" else OutcomeCode.NOT_SET_UP
    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, expected)
    assert f'action="/approvals/{blocked.id}/skip"' not in shown.text
    assert [response.status_code for response in sent] == [409, 409] and "Nothing was skipped" in sent[0].text
    assert still == blocked


async def test_a_skip_of_another_kind_or_of_a_job_that_ran_meanwhile_changes_nothing(tmp_path):
    """The page and the runner race: a job approved and running, or done, by the time the skip comes is not skipped."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        async with admin_client(hub) as client:
            form = skip_form(await client.get("/approvals"), blocked)
            other_kind = await client.post(f"/approvals/{blocked.id}/skip", data={"approval": "budget"}, headers=ORIGIN)
            running = await hub.core.db.write(lambda tx: (jobs.retry(tx, blocked.id, now=hub.clock()), jobs.claim(tx, [TRANSCRIBE], now=hub.clock()))[1])
            while_running = await client.post(f"/approvals/{blocked.id}/skip", data=form, headers=ORIGIN)
            after_running = await held(hub)
            done = await hub.core.db.write(lambda tx: jobs.finish(tx, blocked.id, Succeeded()))
            when_done = await client.post(f"/approvals/{blocked.id}/skip", data=form, headers=ORIGIN)
            after_done = await held(hub)
            not_a_form = await client.post(f"/approvals/{blocked.id}/skip", data={"approval": "maybe"}, headers=ORIGIN)
            no_job = await client.post("/approvals/00000000-0000-4000-8000-000000000000/skip", data=form, headers=ORIGIN)

    assert other_kind.status_code == 409
    assert (running.id, running.state) == (blocked.id, JobState.RUNNING)
    assert while_running.status_code == 409 and after_running == running
    assert when_done.status_code == 409 and after_done == done and done.state is JobState.SUCCEEDED
    assert (not_a_form.status_code, no_job.status_code) == (400, 404)


async def test_a_job_skipped_once_or_whose_recording_was_purged_is_not_skipped_again(tmp_path):
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        purged = await hub.recording(session, segments=(SEGMENT_0,))
        await hub.settle()
        sha256 = purged["attachments"][0]["blob_sha256"]
        [first] = [job for job in await hub.jobs(TRANSCRIBE) if job.subject_ref != f"blob:{sha256}"]
        [gone] = [job for job in await hub.jobs(TRANSCRIBE) if job.subject_ref == f"blob:{sha256}"]
        await purge.purge_blob(hub.core.db, hub.core.blobs, sha256, hooks=PurgeHooks())
        form = {"approval": "confirmation"}
        async with admin_client(hub) as client:
            once = await client.post(f"/approvals/{first.id}/skip", data=form, headers=ORIGIN)
            twice = await client.post(f"/approvals/{first.id}/skip", data=form, headers=ORIGIN)
            released = await client.post(f"/approvals/{gone.id}/skip", data=form, headers=ORIGIN)
        skipped, still = [await hub.core.db.read(lambda snap, job=job: jobs.get(snap, job.id)) for job in (first, gone)]

    assert (once.status_code, twice.status_code, released.status_code) == (303, 409, 409)
    assert skipped.state is JobState.CANCELLED
    assert jobs.is_released(still) and still.state is JobState.BLOCKED


async def test_a_skip_wakes_the_runner_for_what_waited_on_the_job(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        woken = []
        monkeypatch.setattr(hub.runner, "wake", lambda: woken.append(1))
        async with admin_client(hub) as client:
            refused = await client.post(f"/approvals/{blocked.id}/skip", data={"approval": "budget"}, headers=ORIGIN)
            woken_before = list(woken)
            sent = await client.post(f"/approvals/{blocked.id}/skip", data={"approval": "confirmation"}, headers=ORIGIN)

    assert (refused.status_code, woken_before) == (409, [])
    assert sent.status_code == 303 and woken == [1]


async def approve_waiting(hub, client, job_type):
    """Approve, from the Approvals page, the one job of job_type waiting, then run what is due."""
    [waiting] = [job for job in await hub.jobs(job_type) if jobs.awaiting_approval(job)]
    form = approve_form(await client.get("/approvals"), waiting)
    assert (await client.post(f"/approvals/{waiting.id}", data=form, headers=ORIGIN)).status_code == 303
    await hub.settle()


async def test_a_sessions_note_leaves_out_a_recording_whose_send_was_skipped(tmp_path):
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await hub.session()
        kept = await hub.recording(session, segments=(SEGMENT_1,))
        dropped = await hub.recording(session, segments=(SEGMENT_0,))
        await hub.settle()
        [skipped] = [job for job in await hub.jobs(TRANSCRIBE) if job.inputs == (dropped["attachments"][0]["blob_sha256"],)]
        async with admin_client(hub) as client:
            sent = await client.post(f"/approvals/{skipped.id}/skip", data={"approval": "confirmation"}, headers=ORIGIN)
            await hub.settle()
            await approve_waiting(hub, client, TRANSCRIBE)
            await approve_waiting(hub, client, NOTE)
        [note] = await hub.jobs(NOTE)
        left_out = await hub.left_out(note)
        sends = await hub.sends(Capability.TRANSCRIBE)

    assert sent.status_code == 303
    assert {tuple(send["inputs"]) for send in sends} == {(f"blob:{kept['attachments'][0]['blob_sha256']}",)}
    assert len(hub.sent(Capability.GENERATE)) == 1
    assert note.state is JobState.SUCCEEDED and note.inputs == (kept["attachments"][0]["blob_sha256"],)
    assert len(note.params["inputs"]) == 1 and left_out == (0, 1)


async def test_a_skipped_recording_is_asked_about_again_once_its_capture_is_reprocessed(tmp_path):
    """The way to send a skipped input after all is the existing one: a reprocess plans its job anew, which asks again."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        recording = await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        async with admin_client(hub) as client:
            await client.post(f"/approvals/{blocked.id}/skip", data={"approval": "confirmation"}, headers=ORIGIN)
            await hub.core.db.write(lambda tx: ingest.reprocess(tx, [recording["id"]]))
            await hub.settle()
            asked = await client.get("/approvals")
            skipped, again = await hub.jobs(TRANSCRIBE)
            await approve_waiting(hub, client, TRANSCRIBE)
        transcripts = await hub.artifacts(TRANSCRIPT)
        sends = await hub.sends(Capability.TRANSCRIBE)

    assert skipped.id == blocked.id and skipped.state is JobState.CANCELLED
    assert jobs.awaiting_approval(again) and f'action="/approvals/{again.id}"' in asked.text
    assert {send["job_key"] for send in sends} == {again.job_key} and len(transcripts) == 1


def test_the_page_names_an_approval_for_each_outcome_awaiting_one_and_for_no_other():
    """jobs.AWAITING_APPROVAL is the one set: a kind the page could approve but the transition would not skip, or the
    other way round, would show a Skip that always answers 409."""
    assert set(KIND_OF) == jobs.AWAITING_APPROVAL


async def test_a_job_blocked_before_the_hub_kept_estimates_is_still_skipped_from_the_page(tmp_path):
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        await hub.core.db.write(lambda tx: tx.execute("UPDATE processing_jobs SET estimate = NULL WHERE id = ?", (blocked.id,)))
        async with admin_client(hub) as client:
            shown = await client.get("/approvals")
            form = skip_form(shown, blocked)
            sent = await client.post(f"/approvals/{blocked.id}/skip", data=form, headers=ORIGIN)
        skipped = await held(hub)

    assert "The Hub did not keep what this send costs" in shown.text and form == {"approval": "confirmation"}
    assert sent.status_code == 303 and skipped.state is JobState.CANCELLED


async def test_a_send_past_the_budget_is_skipped_from_the_page(tmp_path):
    async with lecture_hub(tmp_path, monthly_usd=Decimal("0")) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        async with admin_client(hub) as client:
            form = skip_form(await client.get("/approvals"), blocked)
            sent = await client.post(f"/approvals/{blocked.id}/skip", data=form, headers=ORIGIN)
        skipped = await held(hub)

    assert blocked.outcome_code is OutcomeCode.BUDGET_BLOCKED and form == {"approval": "budget"}
    assert sent.status_code == 303 and skipped.state is JobState.CANCELLED and hub.sent(Capability.TRANSCRIBE) == []


async def test_a_skipped_job_loses_its_work_directory(tmp_path):
    """A blocked job keeps its work directory for the approval to go on from (the pieces heard); a skip ends it, so
    the directory goes as any other ended job's does (S15)."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        blocked = await held(hub)
        work = hub.runner.context.work_dir(blocked)
        work.mkdir(parents=True, exist_ok=True)
        (work / "heard").write_text("a piece heard before")
        async with admin_client(hub) as client:
            sent = await client.post(f"/approvals/{blocked.id}/skip", data={"approval": "confirmation"}, headers=ORIGIN)

    assert sent.status_code == 303 and not work.exists()
