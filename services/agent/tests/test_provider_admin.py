"""The Providers page (#8 decision 19): the route of each capability, the allow-list, prices, the budget and asking
before each send are set in the local UI; a key is stored by the CLI and only said to be there or not. Synthetic
recordings, the fake provider."""

from decimal import Decimal

from fake_provider import FAKE, FakeProvider
from lecture_harness import SEGMENT_0, SEGMENT_1, STT, admin_client, form_of, lecture_hub
from test_admin import ORIGIN

from campuslife_hub import jobs, purge
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import NOTE, TRANSCRIBE, TRANSCRIPT
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.purge import PurgeHooks

SET_UP = [
    ("/providers/route", {"capability": "transcribe", "provider": FAKE, "model": STT.model}),
    ("/providers/allow", {"provider": FAKE, "allowed": "1"}),
    ("/providers/price", {"provider": FAKE, "model": STT.model, "unit": "audio_seconds", "usd": "0.0001"}),
    ("/providers/budget", {"monthly_usd": "100", "job_cap_usd": ""}),
    ("/providers/confirm", {"confirm_each_send": "0"}),
]


async def settings(hub):
    return await hub.core.db.read(provider_settings.read)


async def test_a_job_waiting_for_a_provider_is_sent_once_the_page_sets_one_up_and_retries_it(tmp_path):
    async with lecture_hub(tmp_path, routes=False) as hub:
        await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        await hub.settle()
        [waiting] = await hub.jobs(TRANSCRIBE)
        async with admin_client(hub) as client:
            before = await client.get("/providers")
            posted = [await client.post(action, data=form, headers=ORIGIN) for action, form in SET_UP]
            shown = await client.get("/providers")
            retried = await client.post("/providers/retry", data=form_of(shown, "/providers/retry"), headers=ORIGIN)
            await hub.settle()
            after = await client.get("/providers")
        made = await hub.artifacts(TRANSCRIPT)
        [heard] = await hub.jobs(TRANSCRIBE)
        [note] = await hub.jobs(NOTE)
        chosen = await settings(hub)

    assert (waiting.state, waiting.outcome_code) == (JobState.BLOCKED, OutcomeCode.NOT_SET_UP)
    assert "설정을 기다리는 job 1개 다시 시도" in before.text
    assert [response.status_code for response in posted] == [303] * len(SET_UP)
    assert chosen.routes == {Capability.TRANSCRIBE: STT} and chosen.allowed == {FAKE}
    assert chosen.price(STT, "audio_seconds") == Decimal("0.0001") and chosen.monthly_budget_usd == Decimal("100") and chosen.job_cap_usd is None
    assert retried.status_code == 303 and (heard.id, heard.state) == (waiting.id, JobState.SUCCEEDED)
    assert hub.sent(Capability.TRANSCRIBE) and made
    assert (note.state, note.outcome_code) == (JobState.BLOCKED, OutcomeCode.NOT_SET_UP)
    assert "설정을 기다리는 job 1개 다시 시도" in after.text


async def test_a_setting_the_page_cannot_hold_is_refused_and_nothing_is_set(tmp_path):
    refused = [
        ("/providers/route", {"capability": "transcribe", "provider": "nobody", "model": "m"}),
        ("/providers/route", {"capability": "dream", "provider": FAKE, "model": "m"}),
        ("/providers/route", {"capability": "transcribe", "provider": FAKE, "model": ""}),
        ("/providers/allow", {"provider": "nobody", "allowed": "1"}),
        ("/providers/price", {"provider": FAKE, "model": STT.model, "unit": "audio_seconds", "usd": "-1"}),
        ("/providers/price", {"provider": FAKE, "model": STT.model, "unit": "minutes", "usd": "1"}),
        ("/providers/budget", {"monthly_usd": "a lot", "job_cap_usd": ""}),
        ("/providers/budget", {"monthly_usd": "NaN", "job_cap_usd": ""}),
        ("/providers/confirm", {"confirm_each_send": "maybe"}),
    ]
    async with lecture_hub(tmp_path, routes=False) as hub:
        before = await settings(hub)
        async with admin_client(hub) as client:
            sent = [await client.post(action, data=form, headers=ORIGIN) for action, form in refused]
        after = await settings(hub)

    assert [response.status_code for response in sent] == [400] * len(refused)
    assert after == before


async def test_the_page_says_whether_a_key_is_stored_and_which_providers_run_on_this_computer_without_reading_a_key(tmp_path):
    async with lecture_hub(tmp_path, key=False, others=[FakeProvider(name="local", local=True)]) as hub:
        async with admin_client(hub) as client:
            missing = (await client.get("/providers")).text
        hub.store_key()
        async with admin_client(hub) as client:
            stored = (await client.get("/providers")).text
        stored_now = hub.gateway.key_stored(FAKE)
        known = hub.gateway.providers()

    assert f"<td>{FAKE}</td><td>outside this computer</td><td>없음</td>" in missing
    assert f"<td>{FAKE}</td><td>outside this computer</td><td>저장됨</td>" in stored
    assert "<td>local</td><td>on this computer</td><td>no key needed</td>" in stored
    assert stored_now is True and known == ((FAKE, False), ("local", True))


async def test_a_route_set_to_nothing_leaves_the_capability_with_nowhere_to_go(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        async with admin_client(hub) as client:
            sent = await client.post("/providers/route", data={"capability": "see", "provider": "", "model": ""}, headers=ORIGIN)
        chosen = await settings(hub)

    assert sent.status_code == 303
    assert Capability.SEE not in chosen.routes and chosen.routes[Capability.GENERATE] == Route(FAKE, "fake-llm")


# Fix 1 of the review of #160.

async def test_a_job_whose_recording_was_purged_is_neither_offered_nor_retried_and_the_others_still_are(tmp_path, monkeypatch):
    """A purge leaves a blocked job of the recording blocked under a released key: history no retry can run."""
    async with lecture_hub(tmp_path, routes=False) as hub:
        session = await hub.session()
        purged = await hub.recording(session, segments=(SEGMENT_1,))
        kept = await hub.recording(session, segments=(SEGMENT_0,))
        await hub.settle()
        await purge.purge_blob(hub.core.db, hub.core.blobs, purged["attachments"][0]["blob_sha256"], hooks=PurgeHooks())
        woken = []
        monkeypatch.setattr(hub.runner, "wake", lambda: woken.append(1))
        async with admin_client(hub) as client:
            shown = await client.get("/providers")
            retried = await client.post("/providers/retry", headers=ORIGIN)
        states = {job.subject_ref: (job.state, jobs.is_released(job)) for job in await hub.jobs(TRANSCRIBE)}

    assert "설정을 기다리는 job 1개 다시 시도" in shown.text
    assert retried.status_code == 303 and woken == [1]
    assert states == {f"blob:{purged['attachments'][0]['blob_sha256']}": (JobState.BLOCKED, True),
                      f"blob:{kept['attachments'][0]['blob_sha256']}": (JobState.PENDING, False)}


async def test_the_retry_of_jobs_waiting_for_a_setting_leaves_a_job_waiting_for_an_approval_as_it_is(tmp_path):
    async with lecture_hub(tmp_path, routes=False) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.recording(session, segments=(SEGMENT_0,))
        await hub.settle()
        waiting, asking = await hub.jobs(TRANSCRIBE)
        await hub.core.db.write(lambda tx: tx.execute(
            "UPDATE processing_jobs SET outcome_code = 'confirmation_required', estimate = '{\"approve_usd\": \"1\"}' WHERE id = ?", (asking.id,)))
        async with admin_client(hub) as client:
            await client.post("/providers/retry", headers=ORIGIN)
        after = {job.id: (job.state, job.outcome_code, job.estimate) for job in await hub.jobs(TRANSCRIBE)}

    assert after[waiting.id][0] is JobState.PENDING
    assert after[asking.id] == (JobState.BLOCKED, OutcomeCode.CONFIRMATION_REQUIRED, {"approve_usd": "1"})
