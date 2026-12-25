"""ProviderGateway (#8 decisions 8, 9, 11, 12, D8) against the fake provider: the one exit to a provider."""

import asyncio
import json
import uuid
from contextlib import asynccontextmanager
from datetime import timedelta
from decimal import Decimal

import pytest
from fake_provider import FAKE, KEY, LLM, PRICES, PROMPT, PROMPT_COST, SUMMARY, Clock, FakeProvider, imported, set_up

from campuslife_hub import artifacts, audit, jobs, purge, store
from campuslife_hub.audit import AuditEvent
from campuslife_hub.clock import instant
from campuslife_hub.core import open_core
from campuslife_hub.jobs import Blocked, JobSpec, OutcomeCode
from campuslife_hub.providers import Audio, Capability, Image, Prompt, ProviderFailed, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.providers import spending
from campuslife_hub.providers.approvals import ApprovalKind, approve
from campuslife_hub.providers.gateway import AlreadyMade, Answered, Denied, DenyReason, ProviderGateway
from campuslife_hub.providers.keys import KeyStore
from campuslife_hub.redaction import REDACTED, Redactor
from campuslife_hub.store import Entity, EntityRef

COURSE = "6f1e8a52-3b7c-4d2e-9a10-5c4b3a291801"


@asynccontextmanager
async def gateway_on(tmp_path, *providers, clock=None, key=True):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        keys = KeyStore(core.layout.provider_keys)
        if key:
            keys.store(FAKE, KEY)
        redactor = Redactor()
        gateway = ProviderGateway(
            core.db, providers={provider.name: provider for provider in providers or (FakeProvider(),)}, keys=keys, redactor=redactor,
            clock=clock or Clock(),
        )
        yield core, gateway, redactor


async def provider_entries(core):
    return [entry for entry in await core.db.read(audit.entries) if entry.event in (AuditEvent.PROVIDER_SEND, AuditEvent.PROVIDER_RESULT)]


async def test_a_call_whose_inputs_all_allow_the_cloud_reaches_the_provider_once_with_its_key(tmp_path):
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        slides = await imported(core, tmp_path, b"slides", "cloud_allowed")

        answered = await gateway.call(Capability.GENERATE, [handout, slides], PROMPT)

    assert isinstance(answered, Answered)
    assert (answered.reply.text, answered.route, answered.cost_usd) == ("fake reply", LLM, PROMPT_COST)
    assert fake.calls == [(Capability.GENERATE, "fake-llm", PROMPT, KEY)]


async def test_one_stricter_input_keeps_every_input_from_an_external_provider(tmp_path):
    """D8: the effective policy is the minimum over the inputs, computed at the call."""
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(set_up)
        loose = await imported(core, tmp_path, b"handout", "cloud_allowed")
        strict = await imported(core, tmp_path, b"recording", "local_only")

        denied = await gateway.call(Capability.GENERATE, [loose, strict], PROMPT)
        entries = await provider_entries(core)

    assert isinstance(denied, Denied)
    assert (denied.reason, denied.estimate.policy) == (DenyReason.POLICY_BLOCKED, "local_only")
    assert (fake.calls, entries) == ([], [])


async def test_a_local_provider_takes_local_only_inputs_and_no_blocked_one(tmp_path):
    local = FakeProvider(name="local-fake", local=True)
    async with gateway_on(tmp_path, local) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, route=Route("local-fake", "small"), prices={}, allow=False, monthly_usd=None))
        kept_home = await imported(core, tmp_path, b"recording", "local_only")
        blocked = await imported(core, tmp_path, b"private", "blocked")

        answered = await gateway.call(Capability.GENERATE, [kept_home], PROMPT)
        denied = await gateway.call(Capability.GENERATE, [kept_home, blocked], PROMPT)

    assert isinstance(answered, Answered) and answered.cost_usd == 0
    assert isinstance(denied, Denied) and (denied.reason, denied.estimate.policy) == (DenyReason.POLICY_BLOCKED, "blocked")
    assert [call[3] for call in local.calls] == [None]


async def test_a_provider_off_the_allow_list_is_not_sent_to(tmp_path):
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, allow=False))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")

        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT)

    assert isinstance(denied, Denied) and denied.reason == DenyReason.POLICY_BLOCKED
    assert fake.calls == []


async def test_a_call_without_inputs_is_refused_before_anything_is_sent_or_written(tmp_path):
    """Decision 8: no input, no policy; the closed side."""
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(set_up)

        with pytest.raises(ValueError):
            await gateway.call(Capability.GENERATE, [], PROMPT)
        entries = await provider_entries(core)

    assert (fake.calls, entries) == ([], [])


async def test_an_input_the_hub_cannot_trace_to_a_policy_is_refused(tmp_path):
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(set_up)

        with pytest.raises(ValueError):
            await gateway.call(Capability.GENERATE, [f"blob:{'9' * 64}"], PROMPT)

    assert fake.calls == []


async def test_asking_before_each_send_denies_with_the_estimate_until_the_job_is_approved(tmp_path):
    """Decision 9: the estimate is what the confirmation page shows; an approval of it lets the job's send go."""
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, confirm_each_send=True))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        job_key = "a" * 64

        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)
        await core.db.write(lambda tx: approve(tx, job_key, ApprovalKind.CONFIRMATION, denied.estimate.approve_usd, at=Clock()()))
        answered = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)
        [send, _] = await provider_entries(core)

    assert isinstance(denied, Denied) and denied.reason == DenyReason.CONFIRMATION_REQUIRED
    estimate = denied.estimate
    assert (estimate.route, estimate.local, estimate.inputs, estimate.cost_usd, estimate.job_key) == (LLM, False, (handout,), PROMPT_COST, job_key)
    assert estimate.approve_usd == PROMPT_COST
    assert estimate.units == {"input_tokens": 19, "output_tokens": 100}
    assert estimate.bytes == len("요약강의 내용".encode())
    assert isinstance(answered, Answered) and len(fake.calls) == 1
    assert send.details["confirmed"] is True


async def test_an_approval_covers_no_more_than_the_estimate_approved(tmp_path):
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, confirm_each_send=True))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        job_key = "b" * 64
        await core.db.write(lambda tx: approve(tx, job_key, ApprovalKind.CONFIRMATION, PROMPT_COST, at=Clock()()))

        first = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)
        second = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)

    assert isinstance(first, Answered)
    assert isinstance(second, Denied) and second.reason == DenyReason.CONFIRMATION_REQUIRED
    assert (second.estimate.job_spent_usd, second.estimate.cost_usd, second.estimate.approve_usd) == (PROMPT_COST, PROMPT_COST, 2 * PROMPT_COST)


async def test_approving_what_the_confirmation_page_shows_lets_the_retry_of_a_failed_send_go(tmp_path):
    """A failed send counts its estimate for the job, so the page asks again for the job's total; approving the amount
    it shows (approve_usd) lets the next call go rather than asking for ever."""
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, confirm_each_send=True))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        key = f"qa:{uuid.uuid4()}"

        first = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=key)
        await core.db.write(lambda tx: approve(tx, key, ApprovalKind.CONFIRMATION, first.estimate.approve_usd, at=Clock()()))
        fake.fail = ProviderFailed("fake answered 503")
        with pytest.raises(ProviderFailed):
            await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=key)
        fake.fail = None
        again = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=key)
        await core.db.write(lambda tx: approve(tx, key, ApprovalKind.CONFIRMATION, again.estimate.approve_usd, at=Clock()()))
        after_approval = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=key)

    assert isinstance(again, Denied) and again.reason == DenyReason.CONFIRMATION_REQUIRED
    assert (again.estimate.job_spent_usd, again.estimate.approve_usd) == (PROMPT_COST, 2 * PROMPT_COST)
    assert isinstance(after_approval, Answered)


async def test_an_approval_of_an_unknown_cost_does_not_cover_a_known_one(tmp_path):
    """A NULL estimate approves sends the Hub cannot price, and only those."""
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, confirm_each_send=True))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        job_key = "9" * 64
        await core.db.write(lambda tx: approve(tx, job_key, ApprovalKind.CONFIRMATION, None, at=Clock()()))

        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)

    assert isinstance(denied, Denied) and denied.reason == DenyReason.CONFIRMATION_REQUIRED


async def test_a_course_that_asks_before_each_send_asks_for_its_own_material_only(tmp_path):
    """D8: confirm_each_send is global or per course; the course's is read through the Capture's about link."""
    course = {"id": COURSE, "kind": "course", "schema_version": 1, "title": "자료구조", "fields": {"confirm_each_send": True}, "rev": 0}
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(set_up)
        await core.db.write(lambda tx: store.write(tx, EntityRef(Entity.ITEM, COURSE), course))
        of_course = await imported(core, tmp_path, b"course handout", "cloud_allowed", links=[f"item:{COURSE}"])
        elsewhere = await imported(core, tmp_path, b"club notice", "cloud_allowed")

        denied = await gateway.call(Capability.GENERATE, [of_course, elsewhere], PROMPT)
        answered = await gateway.call(Capability.GENERATE, [elsewhere], PROMPT)

    assert isinstance(denied, Denied) and denied.reason == DenyReason.CONFIRMATION_REQUIRED
    assert isinstance(answered, Answered) and len(fake.calls) == 1


async def test_a_model_without_a_price_asks_first_rather_than_blocking_on_budget(tmp_path):
    """Decision 9: an unknown price is the closed side, and budget_blocked is only for a budget that would be passed."""
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, prices={"input_tokens": Decimal("0.000001")}, monthly_usd=Decimal("0")))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        job_key = "c" * 64

        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)
        await core.db.write(lambda tx: approve(tx, job_key, ApprovalKind.CONFIRMATION, None, at=Clock()()))
        answered = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)

    assert isinstance(denied, Denied)
    assert (denied.reason, denied.estimate.cost_usd) == (DenyReason.CONFIRMATION_REQUIRED, None)
    assert isinstance(answered, Answered) and answered.cost_usd is None


async def test_an_approval_of_a_known_cost_does_not_cover_an_unknown_one(tmp_path):
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, prices={}))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        job_key = "d" * 64
        await core.db.write(lambda tx: approve(tx, job_key, ApprovalKind.CONFIRMATION, Decimal("100"), at=Clock()()))

        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)

    assert isinstance(denied, Denied) and denied.reason == DenyReason.CONFIRMATION_REQUIRED


async def test_a_call_past_the_monthly_budget_is_budget_blocked_until_the_job_is_approved_past_it(tmp_path):
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, monthly_usd=Decimal("0.0001")))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        job_key = "e" * 64

        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)
        await core.db.write(lambda tx: approve(tx, job_key, ApprovalKind.BUDGET, denied.estimate.cost_usd, at=Clock()()))
        answered = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)
        [send, _] = await provider_entries(core)

    assert isinstance(denied, Denied)
    assert (denied.reason, denied.estimate.monthly_budget_usd, denied.estimate.month_spent_usd) == (DenyReason.BUDGET_BLOCKED, Decimal("0.0001"), 0)
    assert isinstance(answered, Answered) and len(fake.calls) == 1
    assert send.details["budget_approved"] is True


async def test_what_was_spent_this_month_counts_and_the_next_month_starts_over(tmp_path):
    """Months are counted in the display zone: 2026-03-31T15:00Z is April in Seoul."""
    clock = Clock()
    async with gateway_on(tmp_path, clock=clock) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, monthly_usd=Decimal("0.0003")))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")

        first = await gateway.call(Capability.GENERATE, [handout], PROMPT)
        second = await gateway.call(Capability.GENERATE, [handout], PROMPT)
        clock.now = clock.now.replace(month=3, day=31, hour=15)
        next_month = await gateway.call(Capability.GENERATE, [handout], PROMPT)

    assert isinstance(first, Answered) and isinstance(next_month, Answered)
    assert isinstance(second, Denied)
    assert (second.reason, second.estimate.month_spent_usd) == (DenyReason.BUDGET_BLOCKED, PROMPT_COST)


async def test_a_send_with_no_result_counts_its_estimate_as_spent(tmp_path):
    """A Hub that stopped after a send cannot know what it cost: the estimate stands in, the closed side."""
    fake = FakeProvider(fail=ProviderFailed("fake failed"))
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, monthly_usd=Decimal("0.0003")))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")

        with pytest.raises(ProviderFailed):
            await gateway.call(Capability.GENERATE, [handout], PROMPT)
        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT)

    assert isinstance(denied, Denied)
    assert (denied.reason, denied.estimate.month_spent_usd) == (DenyReason.BUDGET_BLOCKED, PROMPT_COST)


async def test_a_send_whose_result_never_came_counts_its_estimate(tmp_path):
    """The Hub stopped while the provider worked: no provider_result at all, not a failed one."""
    async def stopped():
        raise asyncio.CancelledError

    fake = FakeProvider(on_call=stopped)
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, monthly_usd=Decimal("0.0003")))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        with pytest.raises(asyncio.CancelledError):
            await gateway.call(Capability.GENERATE, [handout], PROMPT)
        events = [entry.event for entry in await provider_entries(core)]
        fake.on_call = None
        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT)

    assert events == [AuditEvent.PROVIDER_SEND]
    assert isinstance(denied, Denied)
    assert (denied.reason, denied.estimate.month_spent_usd) == (DenyReason.BUDGET_BLOCKED, PROMPT_COST)


class Planned:
    """A transaction that keeps the query plan of each statement it runs."""

    def __init__(self, tx):
        self.tx = tx
        self.plans = []

    def execute(self, sql, params=()):
        self.plans.append([row[3] for row in self.tx.execute(f"EXPLAIN QUERY PLAN {sql}", params)])
        return self.tx.execute(sql, params)


async def test_what_was_spent_is_read_through_indexes_not_by_scanning_the_audit_log(tmp_path):
    """The spending is read in the Hub's one write transaction at every call, while the audit log only grows: a scan of
    it per send, or per send for its result, would hold every write up longer with each lecture."""
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key="3" * 64)

        def plans(tx):
            planned = Planned(tx)
            month = spending.spent(planned, since="2026-03-01T00:00:00.000Z")
            job = spending.spent(planned, job_key="3" * 64)
            return month, job, planned.plans

        month, job, plans = await core.db.write(plans)

    assert (month, job) == (PROMPT_COST, PROMPT_COST)
    steps = [step for plan in plans for step in plan]
    assert steps and not [step for step in steps if step.startswith("SCAN")], steps


async def test_a_job_past_its_cap_is_budget_blocked(tmp_path):
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, job_cap_usd=Decimal("0.0003")))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        job_key = "f" * 64

        first = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)
        second = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)
        other_job = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key="0" * 64)

    assert isinstance(first, Answered) and isinstance(other_job, Answered)
    assert isinstance(second, Denied)
    assert (second.reason, second.estimate.job_spent_usd, second.estimate.job_cap_usd) == (DenyReason.BUDGET_BLOCKED, PROMPT_COST, Decimal("0.0003"))


async def test_no_monthly_budget_set_blocks_any_send_that_costs(tmp_path):
    """Budget defaults are #138's; until the user sets one, a priced send waits for an approval."""
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, monthly_usd=None))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")

        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT)

    assert isinstance(denied, Denied) and denied.reason == DenyReason.BUDGET_BLOCKED


async def test_without_a_route_or_a_key_nothing_is_set_up_to_send_to(tmp_path):
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake, key=False) as (core, gateway, _):
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        no_route = await gateway.call(Capability.GENERATE, [handout], PROMPT)
        await core.db.write(set_up)
        no_key = await gateway.call(Capability.GENERATE, [handout], PROMPT)

    assert isinstance(no_route, Denied) and isinstance(no_key, Denied)
    assert (no_route.reason, no_key.reason) == (DenyReason.NOT_SET_UP, DenyReason.NOT_SET_UP)
    assert fake.calls == []


def spoil_the_key(core):
    """A key file the Hub cannot use: not one it sealed, as a file copied from another user or machine is."""
    keys = KeyStore(core.layout.provider_keys)
    keys.path(FAKE).write_bytes(b"\xff\xfe copied-from-elsewhere")


async def test_a_key_the_hub_cannot_use_leaves_the_call_not_set_up_rather_than_failing(tmp_path):
    """A job whose key file went bad waits for the key to be stored again, as one with no key does, instead of
    failing its attempts away."""
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        spoil_the_key(core)

        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT)
        entries = await provider_entries(core)

    assert isinstance(denied, Denied) and denied.reason == DenyReason.NOT_SET_UP
    assert "copied-from-elsewhere" not in denied.detail
    assert (fake.calls, entries) == ([], [])


async def test_a_blocked_input_is_policy_blocked_before_any_key_is_read(tmp_path):
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(set_up)
        blocked = await imported(core, tmp_path, b"recording", "blocked")
        spoil_the_key(core)
        blocked_without_a_route = await gateway.call(Capability.SEE, [blocked], Image(b"\xff\xd8\xff", "image/jpeg", "칠판", max_output_tokens=50))

        denied = await gateway.call(Capability.GENERATE, [blocked], PROMPT)

    assert isinstance(denied, Denied) and (denied.reason, denied.estimate.policy) == (DenyReason.POLICY_BLOCKED, "blocked")
    assert isinstance(blocked_without_a_route, Denied) and blocked_without_a_route.reason == DenyReason.POLICY_BLOCKED


@pytest.mark.parametrize(
    ("reason", "outcome"),
    [
        (DenyReason.POLICY_BLOCKED, OutcomeCode.POLICY_BLOCKED),
        (DenyReason.NOT_SET_UP, "not_set_up"),
        (DenyReason.CONFIRMATION_REQUIRED, OutcomeCode.CONFIRMATION_REQUIRED),
        (DenyReason.BUDGET_BLOCKED, OutcomeCode.BUDGET_BLOCKED),
    ],
)
async def test_a_denial_maps_to_the_outcome_a_job_is_blocked_with(tmp_path, reason, outcome):
    async with gateway_on(tmp_path) as (core, gateway, _):
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT)

    blocked = Denied(reason, denied.estimate, "why").blocked()

    assert isinstance(blocked, Blocked)
    assert (blocked.outcome_code, blocked.error) == (outcome, "why")


async def test_the_send_is_logged_before_the_network_and_the_result_after_the_answer(tmp_path):
    """Decision 11: a Hub that stops while the provider works keeps the send it made."""
    seen_during_the_call = []
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        fake.on_call = lambda: _record_events(core, seen_during_the_call)
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        job_key = "1" * 64

        answered = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job_key)
        send, result = await provider_entries(core)

    assert seen_during_the_call == [[AuditEvent.PROVIDER_SEND]]
    assert send.subject == result.subject == job_key
    assert send.details == {
        "call_id": answered.call_id, "job_key": job_key, "capability": "generate", "provider": FAKE, "model": "fake-llm", "local": False,
        "inputs": [handout], "bytes": len("요약강의 내용".encode()), "policy": "cloud_allowed", "confirmed": False, "budget_approved": False,
        "estimate_usd": str(PROMPT_COST),
    }
    assert result.details == {
        "call_id": answered.call_id, "job_key": job_key, "provider": FAKE, "model": "fake-llm",
        "usage": {"input_tokens": 19, "output_tokens": 100}, "cost_usd": str(PROMPT_COST),
    }


async def _record_events(core, into):
    into.append([entry.event for entry in await provider_entries(core)])


async def test_the_cost_is_what_the_reply_says_was_used(tmp_path):
    fake = FakeProvider(usage={"input_tokens": 10, "output_tokens": 5})
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")

        answered = await gateway.call(Capability.GENERATE, [handout], PROMPT)

    assert answered.cost_usd == Decimal("0.000020")


async def test_a_provider_that_fails_leaves_its_send_and_a_failed_result_that_names_no_key(tmp_path):
    fake = FakeProvider(fail=ProviderFailed("fake answered 500"))
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")

        with pytest.raises(ProviderFailed) as failed:
            await gateway.call(Capability.GENERATE, [handout], PROMPT)
        send, result = await provider_entries(core)

    assert (send.event, result.event) == (AuditEvent.PROVIDER_SEND, AuditEvent.PROVIDER_RESULT)
    assert result.details["failed"] == "ProviderFailed" and "cost_usd" not in result.details
    assert KEY not in str(failed.value) and KEY not in repr(result.details)


@pytest.mark.parametrize("error", [ProviderFailed(f"refused {KEY}"), RuntimeError(f"boom {KEY}")], ids=["provider_failed", "foreign"])
async def test_an_adapter_failure_that_holds_the_key_is_raised_without_it(tmp_path, error):
    async with gateway_on(tmp_path, FakeProvider(fail=error)) as (core, gateway, _):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        with pytest.raises(ProviderFailed) as failed:
            await gateway.call(Capability.GENERATE, [handout], PROMPT)

    assert type(failed.value) is ProviderFailed
    assert KEY not in str(failed.value) and failed.value.__cause__ is None


async def test_the_key_reaches_no_audit_entry_no_database_page_and_no_log_line(tmp_path):
    async with gateway_on(tmp_path) as (core, gateway, redactor):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        await gateway.call(Capability.GENERATE, [handout], PROMPT)
        entries = await core.db.read(audit.entries)
        database = core.layout.database

    stored = b"".join(path.read_bytes() for path in database.parent.iterdir() if path.is_file())
    assert entries and all(KEY not in repr(entry) for entry in entries)
    assert KEY.encode() not in stored
    assert redactor.redact(f"Authorization: Bearer {KEY}") == f"Authorization: Bearer {REDACTED}"


async def test_a_job_whose_artifact_is_recorded_calls_no_provider_again(tmp_path):
    """Decision 12 (D4): what a job_key made is not bought twice."""
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        sha = handout.removeprefix("blob:")
        job = await core.db.write(lambda tx: jobs.enqueue(tx, JobSpec("summarize", f"blob:{sha}", (sha,)), SUMMARY))
        await core.db.write(lambda tx: artifacts.record(tx, job, "summary", sha))

        again = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=job.job_key)
        entries = await provider_entries(core)

    assert isinstance(again, AlreadyMade) and again.job_key == job.job_key
    assert (fake.calls, entries) == ([], [])


@pytest.mark.parametrize(
    ("capability", "payload"),
    [
        (Capability.TRANSCRIBE, Audio(b"RIFF....WAVE", "audio/wav", duration_ms=30_500, language="ko")),
        (Capability.SEE, Image(b"\xff\xd8\xff", "image/jpeg", prompt="칠판", max_output_tokens=50)),
        (Capability.GENERATE, PROMPT),
    ],
)
async def test_each_typed_facade_sends_its_capability_to_the_route_set_for_it(tmp_path, capability, payload):
    fake = FakeProvider()
    route = Route(FAKE, f"fake-{capability}")
    prices = {unit: Decimal("0.000001") for unit in payload.units()}
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, route=route, capability=capability, prices=prices))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        facade = {Capability.TRANSCRIBE: gateway.transcribe, Capability.SEE: gateway.see, Capability.GENERATE: gateway.generate}[capability]

        answered = await facade([handout], payload)

    assert isinstance(answered, Answered)
    assert fake.calls == [(capability, route.model, payload, KEY)]


def test_a_payload_bounds_what_it_may_use():
    assert Audio(b"x", "audio/wav", duration_ms=30_001).units() == {"audio_seconds": 31}
    assert Image(b"x", "image/png", prompt="칠판", max_output_tokens=50).units() == {"images": 1, "input_tokens": 6, "output_tokens": 50}
    schema = {"type": "object"}
    assert Prompt("a", "b", max_output_tokens=7, schema=schema).units() == {"input_tokens": 2 + len(b'{"type":"object"}'), "output_tokens": 7}


async def test_a_payload_of_another_capability_is_refused(tmp_path):
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")

        with pytest.raises(TypeError):
            await gateway.call(Capability.TRANSCRIBE, [handout], PROMPT)

    assert fake.calls == []


async def test_a_call_pinned_to_a_route_goes_there_and_still_needs_it_allowed(tmp_path):
    """A job's Pipeline names its provider and model (D4): the gateway sends there, not to whatever is set now."""
    fake = FakeProvider()
    pinned = Route(FAKE, "fake-older")
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(set_up)
        await core.db.write(lambda tx: [provider_settings.set_price(tx, pinned, unit, price) for unit, price in PRICES.items()])
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")

        answered = await gateway.call(Capability.GENERATE, [handout], PROMPT, route=pinned)
        await core.db.write(lambda tx: provider_settings.allow(tx, FAKE, False))
        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT, route=pinned)

    assert isinstance(answered, Answered) and fake.calls[0][1] == "fake-older"
    assert isinstance(denied, Denied) and denied.reason == DenyReason.POLICY_BLOCKED


async def test_a_policy_made_stricter_after_a_send_stops_the_next_one(tmp_path):
    """D8: the policy is read at each call, not stored with what was planned."""
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        [attachment] = await core.db.read(
            lambda snap: [row[0] for row in snap.execute("SELECT data FROM attachments WHERE blob_sha256 = ?", (handout.removeprefix("blob:"),))]
        )

        first = await gateway.call(Capability.GENERATE, [handout], PROMPT)
        stricter = {**json.loads(attachment), "cloud_policy": "local_only"}
        await core.db.write(lambda tx: store.write(tx, EntityRef(Entity.ATTACHMENT, stricter["id"]), stricter))
        second = await gateway.call(Capability.GENERATE, [handout], PROMPT)

    assert isinstance(first, Answered)
    assert isinstance(second, Denied) and second.reason == DenyReason.POLICY_BLOCKED


async def test_a_request_outside_the_job_runner_can_be_approved_under_a_key_of_its_own(tmp_path):
    """#11 PR4: a question asked in the local UI has no job; it names its own key for the approval."""
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, confirm_each_send=True))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        request_key = f"qa:{uuid.uuid4()}"

        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=request_key)
        await core.db.write(lambda tx: approve(tx, request_key, ApprovalKind.CONFIRMATION, denied.estimate.approve_usd, at=Clock()()))
        answered = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=request_key)

    assert isinstance(denied, Denied) and isinstance(answered, Answered)
    assert denied.estimate.to_json()["approve_usd"] == str(PROMPT_COST)


async def test_the_estimate_a_confirmation_page_reads_is_plain_json(tmp_path):
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, confirm_each_send=True, job_cap_usd=Decimal("1")))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")

        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key="2" * 64)

    assert denied.estimate.to_json() == {
        "capability": "generate", "provider": FAKE, "model": "fake-llm", "local": False, "inputs": [handout],
        "bytes": len("요약강의 내용".encode()), "units": {"input_tokens": 19, "output_tokens": 100}, "cost_usd": str(PROMPT_COST),
        "policy": "cloud_allowed", "job_key": "2" * 64, "job_spent_usd": "0", "month_spent_usd": "0", "monthly_budget_usd": "10",
        "job_cap_usd": "1", "approve_usd": str(PROMPT_COST),
    }


async def test_what_the_user_approved_for_a_purged_blobs_job_does_not_carry_over_to_the_same_bytes_imported_again(tmp_path):
    """The same bytes imported again make the same job_key: an approval of the purged ones would let the new send go
    unasked, so the purge takes it too (#8 decision 9)."""
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, confirm_each_send=True))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        sha = handout.removeprefix("blob:")
        job = await core.db.write(lambda tx: jobs.enqueue(tx, JobSpec("summarize", handout, (sha,)), SUMMARY))
        await core.db.write(lambda tx: approve(tx, job.job_key, ApprovalKind.CONFIRMATION, PROMPT_COST, at=Clock()()))

        await purge.purge_blob(core.db, core.blobs, sha, hooks=purge.PurgeHooks())
        assert await imported(core, tmp_path, b"handout", "cloud_allowed") == handout
        again = await core.db.write(lambda tx: jobs.enqueue(tx, JobSpec("summarize", handout, (sha,)), SUMMARY))
        denied = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key=again.job_key)

    assert again.job_key == job.job_key and again.id != job.id
    assert isinstance(denied, Denied) and denied.reason == DenyReason.CONFIRMATION_REQUIRED
    assert fake.calls == []


STT = Route(FAKE, "fake-stt")
STT_PRICE = {"audio_seconds": Decimal("0.001")}


def parts(*seconds):
    return [Audio(b"RIFF" + bytes(n), "audio/wav", duration_ms=n * 1000) for n in seconds]


async def test_judging_a_jobs_parts_estimates_them_as_one_send_and_sends_and_writes_nothing(tmp_path):
    """A job that sends in parts (#8 decision 1: a segment's pieces) is judged for all of them first: one denial, for
    the whole, is what the user sees and approves."""
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, route=STT, capability=Capability.TRANSCRIBE, prices=STT_PRICE, confirm_each_send=True))
        segment = await imported(core, tmp_path, b"segment", "cloud_allowed")
        before = await core.db.read(audit.entries)

        judged = await gateway.judge(Capability.TRANSCRIBE, [segment], parts(40, 31), job_key="c" * 64)

        after = await core.db.read(audit.entries)

    assert isinstance(judged, Denied) and judged.reason == DenyReason.CONFIRMATION_REQUIRED
    assert judged.estimate.units == {"audio_seconds": 71}
    assert judged.estimate.bytes == 4 * 2 + 40 + 31
    assert judged.estimate.approve_usd == Decimal("0.071")
    assert fake.calls == [] and after == before


async def test_parts_approved_as_a_whole_each_go_under_that_one_approval(tmp_path):
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, route=STT, capability=Capability.TRANSCRIBE, prices=STT_PRICE, confirm_each_send=True))
        segment = await imported(core, tmp_path, b"segment", "cloud_allowed")
        job_key = "d" * 64
        pieces = parts(40, 31)

        denied = await gateway.judge(Capability.TRANSCRIBE, [segment], pieces, job_key=job_key)
        await core.db.write(lambda tx: approve(tx, job_key, ApprovalKind.CONFIRMATION, denied.estimate.approve_usd, at=Clock()()))
        judged = await gateway.judge(Capability.TRANSCRIBE, [segment], pieces, job_key=job_key)
        sent = [await gateway.transcribe([segment], piece, job_key=job_key) for piece in pieces]

    assert judged.approve_usd == Decimal("0.071") and judged.cost_usd == Decimal("0.071")
    assert all(isinstance(each, Answered) for each in sent)
    assert [call[2] for call in fake.calls] == pieces


async def test_judging_answers_as_the_call_would_for_policy_setup_and_what_a_job_already_made(tmp_path):
    async with gateway_on(tmp_path, key=False) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, route=STT, capability=Capability.TRANSCRIBE, prices=STT_PRICE))
        local = await imported(core, tmp_path, b"local segment", "local_only")
        cloud = await imported(core, tmp_path, b"cloud segment", "cloud_allowed")
        job = await core.db.write(lambda tx: jobs.enqueue(tx, JobSpec("summary", cloud, (cloud.removeprefix("blob:"),)), SUMMARY))
        content = (await core.blobs.put_bytes(b"made before")).sha256
        await core.db.write(lambda tx: artifacts.record(tx, job, "summary", content))

        blocked = await gateway.judge(Capability.TRANSCRIBE, [local], parts(10))
        not_set_up = await gateway.judge(Capability.TRANSCRIBE, [cloud], parts(10))
        made = await gateway.judge(Capability.TRANSCRIBE, [cloud], parts(10), job_key=job.job_key)

    assert (blocked.reason, not_set_up.reason) == (DenyReason.POLICY_BLOCKED, DenyReason.NOT_SET_UP)
    assert isinstance(made, AlreadyMade) and made.job_key == job.job_key


async def test_what_a_provider_takes_is_read_in_the_transaction_a_planner_runs_in(tmp_path):
    async with gateway_on(tmp_path, FakeProvider(), FakeProvider(name="local", local=True)) as (core, gateway, _):
        unset = await core.db.read(lambda snap: gateway.takes_in(snap, Capability.GENERATE))
        await core.db.write(set_up)
        cloud = await core.db.read(lambda snap: gateway.takes_in(snap, Capability.GENERATE))
        await core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, Route("local", "fake-local")))
        local = await core.db.read(lambda snap: gateway.takes_in(snap, Capability.GENERATE))
        also = await gateway.takes(Capability.GENERATE)

    assert unset == frozenset({"cloud_allowed"}) and cloud == frozenset({"cloud_allowed"})
    assert local == also == frozenset({"local_only", "cloud_allowed"})


@pytest.mark.parametrize("price", ["known", "unknown"])
async def test_a_send_only_a_press_starts_goes_once_for_each_approval(tmp_path, price):
    """#17 decision 16: whatever the settings say about asking first, and after a failure too."""
    fake, clock = FakeProvider(), Clock()
    async with gateway_on(tmp_path, fake, clock=clock) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, prices=PRICES if price == "known" else {}))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")

        async def sent():
            answer = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key="pressed", asked=True)
            return answer.reason if isinstance(answer, Denied) else type(answer)

        def approved(times):
            cost = None if price == "unknown" else PROMPT_COST * times
            return core.db.write(lambda tx: approve(tx, "pressed", ApprovalKind.CONFIRMATION, cost, at=clock.advance(timedelta(seconds=1))))

        before = await sent()
        await approved(5)
        clock.advance(timedelta(seconds=1))
        fake.fail = RuntimeError("synthetic")
        with pytest.raises(ProviderFailed):
            await sent()
        fake.fail = None
        after_a_failure = await sent()
        await approved(5)
        clock.advance(timedelta(seconds=1))
        again = await sent()

    assert before is after_a_failure is DenyReason.CONFIRMATION_REQUIRED and again is Answered
    assert len(fake.calls) == 2


async def test_an_approval_of_the_same_instant_as_the_send_is_used(tmp_path):
    fake, clock = FakeProvider(), Clock()
    async with gateway_on(tmp_path, fake, clock=clock) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, prices={}))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        await core.db.write(lambda tx: approve(tx, "pressed", ApprovalKind.CONFIRMATION, None, at=clock()))
        answers = [await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key="pressed", asked=True) for _ in range(2)]
    assert [type(each) for each in answers] == [Answered, Denied] and len(fake.calls) == 1


@pytest.mark.parametrize(("asked", "approved", "goes"), [(True, -1, False), (True, 0, False), (True, 1, True), (False, -1, True)])
async def test_only_a_send_a_press_starts_needs_an_approval_given_since_the_restore(tmp_path, asked, approved, goes):
    fake, clock = FakeProvider(), Clock()
    async with gateway_on(tmp_path, fake, clock=clock) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, confirm_each_send=True))
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        await core.db.write(lambda tx: tx.execute("UPDATE hub_state SET restored_at = ?", (instant(clock()),)))
        await core.db.write(lambda tx: approve(tx, "pressed", ApprovalKind.CONFIRMATION, PROMPT_COST, at=clock() + timedelta(seconds=approved)))
        clock.advance(timedelta(seconds=5))
        answer = await gateway.call(Capability.GENERATE, [handout], PROMPT, job_key="pressed", asked=asked)
    assert isinstance(answer, Answered) is goes and len(fake.calls) == goes
    assert goes or answer.reason is DenyReason.CONFIRMATION_REQUIRED
