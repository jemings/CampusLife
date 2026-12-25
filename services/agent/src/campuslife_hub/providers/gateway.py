"""ProviderGateway (D8, #8 decisions 8, 9, 11 and 12): the one way out of the Hub to an AI provider.

call(capability, inputs, payload) answers, or says why it did not with Denied(reason, estimate); the caller decides
what a denial becomes (a job: Denied.blocked(); a request in the local UI: a confirmation page, from the estimate).
In one write transaction it judges the call and, when the call may go, appends provider_send to the audit log, so
the send is on disk before the network is touched and a Hub that stops during the call still knows it sent; an
external send also records there the Blobs its inputs reached, from the trace that judged it (providers.sent, #8
decision 30). The answer appends provider_result with what was used and what it cost. Judging, in order:
1. A job_key that already made an Artifact calls nothing (AlreadyMade): what a job made is not bought twice (D4).
2. The effective policy of the inputs (policy.traced; no input is a ValueError). A payload that holds the name of a
   course or of a lecture has that Item as an input too (item:<id>), so the default of the course, or of the one the
   lecture is in then, is judged with the files, in the transaction that records the send (#228 decision 3); names_go
   says beforehand whether it would pass.
   blocked goes nowhere, so it is policy_blocked before anything else is looked at; a provider inside the Hub takes
   local_only; an external one takes only cloud_allowed and only when allowed.
3. Something to send to: a route, an adapter and, for an external provider, a key it can use (not_set_up otherwise).
   The key is read only once the inputs may go, and a key file that cannot be used, a copy from another user or
   machine, is not set up too: the job waits for the key to be stored again rather than failing its attempts away.
4. Asking first: an external send asks when confirm_each_send is set for the Hub or for a course an input is about,
   or when a price it needs is unknown (the closed side), until the user approves the job's sends up to an amount. A send
   that only a press starts (asked, #17 decision 16) goes under an approval whatever the settings say, and each approval
   lets one go: an attempt after a failure or a restart asks again. An approval from before a restore lets none go, as
   the Hub that was backed up may have used it since.
5. The budget: a send that costs anything and would pass the monthly budget (an unset one is 0) or the cap of its job
   is budget_blocked until the user approves the job past it.
An approval covers what the job's sends cost in all, so the amount to approve for a call is Estimate.approve_usd, what
the job spent so far and this send, not the send alone: after a send that failed, approving the send alone asks again.
Spending is read from the audit log by the rule of providers.spending, which the costs page adds up by too. There is no ledger of answers (decision 12): a Hub that stops between an answer and the
record of what it made calls once more, and the audit log shows both calls.
"""

from __future__ import annotations

import enum
import uuid
from collections.abc import Callable, Collection, Iterable, Mapping, Sequence
from dataclasses import dataclass, field
from datetime import UTC, datetime
from decimal import Decimal

from .. import audit, identity, policy
from ..audit import AuditEvent
from ..clock import DISPLAY_ZONE, instant
from ..db import Database, Snapshot, Tx
from ..jobs import Blocked, OutcomeCode
from ..redaction import Redactor
from ..store import Entity
from . import PAYLOADS, Audio, Capability, Image, Payload, Prompt, Provider, ProviderFailed, Reply, Route
from . import settings as provider_settings
from .approvals import Approval, ApprovalKind, approval
from .keys import KeyStore, KeyUnusable
from .openai import OpenAI
from . import sent
from .spending import sent_under, spent

CLOUD = "cloud_allowed"
LOCAL = "local_only"
BLOCKED = "blocked"


class DenyReason(enum.StrEnum):
    POLICY_BLOCKED = "policy_blocked"
    """An input's policy does not let it go to this provider, or the provider is not on the allow-list."""
    NOT_SET_UP = "not_set_up"
    """No route for the capability, no adapter for its provider, or no usable key stored for it."""
    CONFIRMATION_REQUIRED = "confirmation_required"
    BUDGET_BLOCKED = "budget_blocked"


OUTCOMES: Mapping[DenyReason, OutcomeCode] = {
    DenyReason.POLICY_BLOCKED: OutcomeCode.POLICY_BLOCKED,
    DenyReason.NOT_SET_UP: OutcomeCode.NOT_SET_UP,
    DenyReason.CONFIRMATION_REQUIRED: OutcomeCode.CONFIRMATION_REQUIRED,
    DenyReason.BUDGET_BLOCKED: OutcomeCode.BUDGET_BLOCKED,
}
"""What a job blocked by a denial records, each reason its own, so the local UI offers what clears it: a setting or a
key for not_set_up, not decision 10's cloud permission, which only a policy block asks for."""


def _usd(value: Decimal | None) -> str | None:
    return None if value is None else str(value)


@dataclass(frozen=True)
class Estimate:
    """What a call would send and cost, against what was spent: what a confirmation page shows (D8)."""

    capability: Capability
    route: Route | None
    local: bool
    inputs: tuple[str, ...]
    bytes: int
    units: Mapping[str, int]
    """The most the call may use, by the unit prices are set in."""
    cost_usd: Decimal | None
    """None: a price it needs is unknown."""
    policy: str
    job_key: str | None
    job_spent_usd: Decimal
    month_spent_usd: Decimal
    """This month in the display zone (D11)."""
    monthly_budget_usd: Decimal | None
    job_cap_usd: Decimal | None

    @property
    def passes_month(self) -> bool:
        """Whether it costs anything and would pass the monthly budget, an unset one being 0."""
        return bool(self.cost_usd) and self.month_spent_usd + self.cost_usd > (self.monthly_budget_usd or Decimal(0))

    @property
    def passes_cap(self) -> bool:
        """Whether it costs anything and the job's sends would pass the cap of one job."""
        return bool(self.cost_usd) and self.job_cap_usd is not None and self.approve_usd > self.job_cap_usd

    @property
    def approve_usd(self) -> Decimal | None:
        """What approving this call approves: the job's sends so far and this one, as an approval covers the job's
        sends in all. None: its price is unknown, approved as unknown."""
        return None if self.cost_usd is None else self.job_spent_usd + self.cost_usd

    def to_json(self) -> dict:
        return {
            "capability": self.capability.value,
            "provider": None if self.route is None else self.route.provider,
            "model": None if self.route is None else self.route.model,
            "local": self.local,
            "inputs": list(self.inputs),
            "bytes": self.bytes,
            "units": dict(self.units),
            "cost_usd": _usd(self.cost_usd),
            "policy": self.policy,
            "job_key": self.job_key,
            "job_spent_usd": _usd(self.job_spent_usd),
            "month_spent_usd": _usd(self.month_spent_usd),
            "monthly_budget_usd": _usd(self.monthly_budget_usd),
            "job_cap_usd": _usd(self.job_cap_usd),
            "approve_usd": _usd(self.approve_usd),
        }


@dataclass(frozen=True)
class PolicyRefusal:
    reason: str
    needs: str | None = None
    """The policy the provider needs, when the refusal is that it does not take the inputs'."""
    off_list: bool = False
    """Whether the inputs may go, and only the provider's place on the allow-list is missing."""


def policy_refusal(effective: str, route: Route | None, local: bool, allowed: Collection[str]) -> PolicyRefusal | None:
    """Why the cloud_policy keeps a send of inputs whose effective policy is effective from route, whose provider runs
    on this computer when local; None when the policy lets it go. The policy part of the gateway's judgment, which
    a caller that retries a job held back by the policy (capture_policy.why_held) judges by too: blocked goes to no
    provider, a provider takes local_only and cloud_allowed inside the Hub and only cloud_allowed outside it, and a
    provider outside it must be on the allow-list."""
    if effective == BLOCKED:
        return PolicyRefusal("an input's cloud_policy is blocked; it goes to no provider")
    if route is None:
        return None
    needs = LOCAL if local else CLOUD
    if effective not in ((LOCAL, CLOUD) if local else (CLOUD,)):
        return PolicyRefusal(f"an input's cloud_policy is {effective}; {route.provider} needs {needs}", needs)
    if not local and route.provider not in allowed:
        return PolicyRefusal(f"{route.provider} is not on the provider allow-list", off_list=True)
    return None


@dataclass(frozen=True)
class Denied:
    reason: DenyReason
    estimate: Estimate
    detail: str

    def blocked(self) -> Blocked:
        """What a job that got this denial finishes as, to wait for the user or a setting and then for retry."""
        return Blocked(OUTCOMES[self.reason], self.detail, self.estimate.to_json())


@dataclass(frozen=True)
class Answered:
    reply: Reply
    route: Route
    cost_usd: Decimal | None
    call_id: str


@dataclass(frozen=True)
class AlreadyMade:
    """The job_key already recorded these Artifacts: the job is done, and nothing was sent."""

    job_key: str
    artifact_ids: tuple[str, ...]


@dataclass(frozen=True)
class _Send:
    call_id: str
    key: str | None = field(repr=False)


@dataclass(frozen=True)
class _Allowed:
    estimate: Estimate
    key: str | None = field(repr=False)
    confirmed: bool
    budget_approved: bool
    reached: frozenset[str]
    """The Blobs the inputs reached in the trace that judged them: what the send records it went out of (#8 decision 30)."""


def adapters() -> dict[str, Provider]:
    """The providers this Hub can send to, by name."""
    return {"openai": OpenAI()}


def _cost(settings: provider_settings.ProviderSettings, route: Route, units: Mapping[str, int]) -> Decimal | None:
    total = Decimal(0)
    for unit, count in units.items():
        if count == 0:
            continue
        price = settings.price(route, unit)
        if price is None:
            return None
        total += price * count
    return total


def _used(runner: Tx | Snapshot, job_key: str, approved: Approval) -> bool:
    """Whether something went under job_key since it was approved."""
    last = sent_under(runner, job_key)
    return last is not None and last.at >= approved.approved_at


def _before_the_restore(runner: Tx | Snapshot, approved: Approval) -> bool:
    restored = identity.restored_at(runner)
    return restored is not None and approved.approved_at <= restored


def _month_start(now: datetime) -> str:
    local = now.astimezone(DISPLAY_ZONE)
    return instant(local.replace(day=1, hour=0, minute=0, second=0, microsecond=0))


class ProviderGateway:
    """The adapters and the key store it holds are its own: a handler that could reach them could send past the
    policy, the asking first, the budget and the audit log (tests/test_extract_boundary.py checks no other module
    names them)."""

    def __init__(
        self, db: Database, *, providers: Mapping[str, Provider], keys: KeyStore, redactor: Redactor | None = None,
        clock: Callable[[], datetime] = lambda: datetime.now(UTC),
    ) -> None:
        self.db = db
        self._adapters = dict(providers)
        self._key_store = keys
        self._redactor = redactor
        self._clock = clock

    def providers(self) -> tuple[tuple[str, bool], ...]:
        """The providers this Hub can send to, by name, each with whether it runs on this computer."""
        return tuple(sorted((name, provider.local) for name, provider in self._adapters.items()))

    def adapter_local(self, provider: str) -> bool | None:
        """Whether this Hub's adapter for provider runs on this computer; None when it has none."""
        adapter = self._adapters.get(provider)
        return None if adapter is None else adapter.local

    def key_stored(self, provider: str) -> bool:
        """Whether a key file is stored for provider; it is not read, so whether it can be used is the call's to judge."""
        return self._key_store.path(provider).exists()

    async def takes(self, capability: Capability) -> frozenset[str]:
        """The policies the provider set for capability takes now: local_only and cloud_allowed inside the Hub, only
        cloud_allowed otherwise, as when no provider is set or this Hub has no adapter for it (the closed side). What a
        caller that picks its inputs filters them by before a call (#11 decision 8); the call judges them again."""
        return await self.db.read(lambda snap: self.takes_in(snap, capability))

    def takes_in(self, runner: Tx | Snapshot, capability: Capability, route: Route | None = None) -> frozenset[str]:
        """takes, read in a transaction the caller holds, such as a planner's; by route, for a job that goes by its own."""
        route = route or provider_settings.read(runner).routes.get(Capability(capability))
        provider = None if route is None else self._adapters.get(route.provider)
        return frozenset({LOCAL, CLOUD}) if provider is not None and provider.local else frozenset({CLOUD})

    def route_takes(self, runner: Tx | Snapshot, effective: str, route: Route) -> bool:
        """Whether the policy lets inputs of effective go to route, as the call would judge it."""
        return self.route_refusal(runner, effective, route) is None

    def route_refusal(self, runner: Tx | Snapshot, effective: str, route: Route) -> PolicyRefusal | None:
        """Why it does not."""
        return policy_refusal(effective, route, self.adapter_local(route.provider) is True, provider_settings.read(runner).allowed)

    def names_go(self, runner: Tx | Snapshot, named: Iterable[str], route: Route) -> bool:
        """Whether the names of the Items named (item:<id> of a course or a lecture_session) may go to route, the one
        the call goes to: what a caller writes its payload by. A call that holds them has them among its inputs, so
        they are judged again as it goes; turned down then, or gone, they are left out."""
        try:
            return self.route_takes(runner, policy.effective_policy(runner, named), route)
        except policy.Untraced:
            return False

    async def unset(self, capability: Capability) -> str | None:
        """Why a call of capability cannot go whatever its inputs, as the call's not_set_up says it: no provider is set
        for it, or this Hub has no adapter for the one set; None when both are there (a key is the call's to judge)."""
        capability = Capability(capability)
        route = await self.db.read(lambda snap: provider_settings.read(snap).routes.get(capability))
        if route is None:
            return f"no provider is set for {capability}"
        if route.provider not in self._adapters:
            return f"this Hub has no adapter for {route.provider}"
        return None

    async def transcribe(self, inputs: Iterable[str], audio: Audio, *, job_key: str | None = None, route: Route | None = None):
        return await self.call(Capability.TRANSCRIBE, inputs, audio, job_key=job_key, route=route)

    async def see(self, inputs: Iterable[str], image: Image, *, job_key: str | None = None, route: Route | None = None, asked: bool = False):
        return await self.call(Capability.SEE, inputs, image, job_key=job_key, route=route, asked=asked)

    async def generate(self, inputs: Iterable[str], prompt: Prompt, *, job_key: str | None = None, route: Route | None = None):
        return await self.call(Capability.GENERATE, inputs, prompt, job_key=job_key, route=route)

    async def judge(
        self, capability: Capability, inputs: Iterable[str], payloads: Sequence[Payload], *, job_key: str | None = None,
        route: Route | None = None,
    ) -> Estimate | Denied | AlreadyMade:
        """How the calls of payloads, all made from inputs for job_key, would be judged as one send, without sending
        or recording anything: their units and bytes summed. A job that sends its work in parts (a segment's pieces)
        asks this first, so the user confirms, or the budget turns down, the whole rather than each part in turn; the
        parts then go under the one approval, and each call is judged again."""
        return await self.db.read(lambda snap: self.judge_in(snap, capability, inputs, payloads, job_key=job_key, route=route))

    def judge_in(
        self, runner: Tx | Snapshot, capability: Capability, inputs: Iterable[str], payloads: Sequence[Payload], *, job_key: str | None = None,
        route: Route | None = None,
    ) -> Estimate | Denied | AlreadyMade:
        """judge, read in a transaction the caller holds."""
        capability = Capability(capability)
        payloads = tuple(payloads)
        if not payloads or not all(isinstance(payload, PAYLOADS[capability]) for payload in payloads):
            raise TypeError(f"{capability} is judged for one or more {PAYLOADS[capability].__name__}")
        inputs = tuple(inputs)
        if not inputs:
            raise ValueError("a provider call has at least one input")
        units: dict[str, int] = {}
        for payload in payloads:
            for unit, count in payload.units().items():
                units[unit] = units.get(unit, 0) + count
        size = sum(payload.size for payload in payloads)
        chosen = route if route is not None else provider_settings.read(runner).routes.get(capability)
        provider = None if chosen is None else self._adapters.get(chosen.provider)
        decided = self._judge(runner, capability, inputs, units, size, job_key, chosen, provider, self._clock())
        return decided.estimate if isinstance(decided, _Allowed) else decided

    async def call(
        self, capability: Capability, inputs: Iterable[str], payload: Payload, *, job_key: str | None = None, route: Route | None = None,
        asked: bool = False,
    ) -> Answered | Denied | AlreadyMade:
        """Send payload made from inputs (entity refs, policy's) to route, by default the one set for capability.

        job_key: the job the call is for, or a key of its own for a request outside the job runner; its approvals
        and spending are counted under it. asked: only a press starts this send (judging, 4).
        """
        capability = Capability(capability)
        if not isinstance(payload, PAYLOADS[capability]):
            raise TypeError(f"{capability} takes {PAYLOADS[capability].__name__}, not {type(payload).__name__}")
        inputs = tuple(inputs)
        if not inputs:
            raise ValueError("a provider call has at least one input")
        if route is None:
            route = await self.db.read(lambda snap: provider_settings.read(snap).routes.get(capability))
        provider = None if route is None else self._adapters.get(route.provider)
        decided = await self.db.write(lambda tx: self._sent(tx, capability, inputs, payload, job_key, route, provider, self._clock(), asked))
        if not isinstance(decided, _Send):
            return decided
        key = decided.key
        named = {"call_id": decided.call_id, "job_key": job_key, "provider": route.provider, "model": route.model}
        try:
            reply = await provider.call(capability, route.model, payload, key)
        except Exception as error:
            failed = {**named, "failed": type(error).__name__}
            await self.db.write(lambda tx: audit.record(tx, AuditEvent.PROVIDER_RESULT, at=self._clock(), subject=job_key, details=failed))
            if isinstance(error, ProviderFailed) and (key is None or key not in str(error)):
                raise
            raise ProviderFailed(f"{route.provider} {route.model} failed: {type(error).__name__}") from None
        if provider.local:
            cost = Decimal(0)
        else:  # an answer that does not say what it used is counted at its estimate (providers.spending), not as free
            cost = await self.db.read(lambda snap: _cost(provider_settings.read(snap), route, reply.usage)) if reply.usage else None
        answered = {**named, "usage": dict(reply.usage), "cost_usd": _usd(cost)}
        await self.db.write(lambda tx: audit.record(tx, AuditEvent.PROVIDER_RESULT, at=self._clock(), subject=job_key, details=answered))
        return Answered(reply, route, cost, decided.call_id)

    def _sent(
        self, tx: Tx, capability: Capability, inputs: tuple[str, ...], payload: Payload, job_key: str | None, route: Route | None,
        provider: Provider | None, now: datetime, asked: bool,
    ) -> _Send | Denied | AlreadyMade:
        """The send of payload, judged and recorded in the audit log before it goes; or why it does not go."""
        decided = self._judge(tx, capability, inputs, payload.units(), payload.size, job_key, route, provider, now, asked)
        if not isinstance(decided, _Allowed):
            return decided
        call_id = str(uuid.uuid4())
        audit.record(tx, AuditEvent.PROVIDER_SEND, at=now, subject=job_key, details={
            "call_id": call_id, "job_key": job_key, "capability": capability.value, "provider": route.provider, "model": route.model,
            "local": decided.estimate.local, "inputs": list(inputs), "bytes": payload.size, "policy": decided.estimate.policy,
            "confirmed": decided.confirmed, "budget_approved": decided.budget_approved, "estimate_usd": _usd(decided.estimate.cost_usd),
        })
        if not decided.estimate.local:
            sent.record(tx, call_id, decided.reached)
        return _Send(call_id, decided.key)

    def _judge(
        self, tx: Tx | Snapshot, capability: Capability, inputs: tuple[str, ...], units: Mapping[str, int], size: int,
        job_key: str | None, route: Route | None, provider: Provider | None, now: datetime, asked: bool = False,
    ) -> _Allowed | Denied | AlreadyMade:
        if job_key is not None:
            made = tuple(artifact_id for (artifact_id,) in tx.execute("SELECT id FROM artifacts WHERE job_key = ? ORDER BY id", (job_key,)))
            if made:
                return AlreadyMade(job_key, made)
        traced = policy.traced(tx, inputs)
        effective = traced.policy
        settings = provider_settings.read(tx)
        local = provider is not None and provider.local
        cost = Decimal(0) if local else None if route is None else _cost(settings, route, units)
        job_spent = spent(tx, job_key=job_key) if job_key is not None else Decimal(0)
        estimate = Estimate(
            capability, route, local, inputs, size, units, cost, effective, job_key, job_spent,
            spent(tx, since=_month_start(now)), settings.monthly_budget_usd, settings.job_cap_usd,
        )
        refused = policy_refusal(effective, route, local, settings.allowed)
        if effective == BLOCKED and refused is not None:
            return Denied(DenyReason.POLICY_BLOCKED, estimate, refused.reason)
        if route is None:
            return Denied(DenyReason.NOT_SET_UP, estimate, f"no provider is set for {capability}")
        if provider is None:
            return Denied(DenyReason.NOT_SET_UP, estimate, f"this Hub has no adapter for {route.provider}")
        if refused is not None:
            return Denied(DenyReason.POLICY_BLOCKED, estimate, refused.reason)
        key = None
        if not local:
            try:
                key = self._key_store.read(route.provider)
            except KeyUnusable as unusable:
                return Denied(DenyReason.NOT_SET_UP, estimate, str(unusable))
            if key is None:
                return Denied(DenyReason.NOT_SET_UP, estimate, f"no key is stored for {route.provider}")
            if self._redactor is not None:
                self._redactor.register(key)
        job_total = estimate.approve_usd
        confirmed = False
        if not local and (asked or cost is None or settings.confirm_each_send or any(course["fields"].get("confirm_each_send") is True for course in policy.courses_of(tx, inputs))):
            approved = approval(tx, job_key, ApprovalKind.CONFIRMATION)
            if approved is None or not approved.covers(job_total) or asked and (_used(tx, job_key, approved) or _before_the_restore(tx, approved)):
                why = "its price is unknown" if cost is None else "sends are confirmed first"
                return Denied(DenyReason.CONFIRMATION_REQUIRED, estimate, f"a send to {route.provider} {route.model} waits for the user: {why}")
            confirmed = True
        budget_approved = False
        if estimate.passes_month or estimate.passes_cap:
            approved = approval(tx, job_key, ApprovalKind.BUDGET)
            if approved is None or not approved.covers(job_total) or asked and _before_the_restore(tx, approved):
                return Denied(DenyReason.BUDGET_BLOCKED, estimate, f"a send of {cost} USD would pass the budget")
            budget_approved = True
        return _Allowed(estimate, key, confirmed, budget_approved, traced.went)
