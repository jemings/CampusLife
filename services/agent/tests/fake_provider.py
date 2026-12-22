"""The fake provider the gateway tests send to (#8 decision 16): it answers from memory and records every call.

Nothing here reaches a network or holds a real key: KEY is a low-entropy stand-in.
"""

from __future__ import annotations

import hashlib
from collections.abc import Awaitable, Callable, Mapping
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from decimal import Decimal
from pathlib import Path

from campuslife_hub import artifacts
from campuslife_hub.jobs import Job, Pipeline, Succeeded
from campuslife_hub.local_import import import_files
from campuslife_hub.providers import Capability, Cut, Prompt, Reply, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.providers.gateway import AlreadyMade, Denied

KEY = "fake-provider-key-" + "0" * 24
FAKE = "fake"
LLM = Route(FAKE, "fake-llm")
PROMPT = Prompt(instructions="요약", text="강의 내용", max_output_tokens=100)
"""input_tokens bound 19 (its UTF-8 bytes), output_tokens 100: 0.000219 USD at PRICES."""
PRICES = {"input_tokens": Decimal("0.000001"), "output_tokens": Decimal("0.000002")}
PROMPT_COST = Decimal("0.000219")
T0 = datetime(2026, 3, 2, 1, 0, tzinfo=UTC)
SUMMARY = Pipeline("summary-1", FAKE, "fake-llm", "1")


class Clock:
    def __init__(self, now: datetime = T0) -> None:
        self.now = now

    def __call__(self) -> datetime:
        return self.now

    def advance(self, by: timedelta) -> datetime:
        self.now += by
        return self.now


@dataclass
class FakeProvider:
    name: str = FAKE
    local: bool = False
    text: str = "fake reply"
    answer: Callable[[Capability, object], str | Reply] | None = None
    """The reply to each call, from its capability and payload, in place of text: its text, or the whole Reply."""
    usage: Mapping[str, int] | None = None
    """What the reply says was used; the payload's own bound when None."""
    cut: Cut | None = None
    """Why the reply says it was cut."""
    fail: Exception | None = None
    on_call: Callable[[], Awaitable[None]] | None = None
    """Runs when the call reaches the provider, before it answers: what was written by then is written before the network."""
    calls: list[tuple[Capability, str, object, str | None]] = field(default_factory=list)

    async def call(self, capability: Capability, model: str, payload: object, key: str | None) -> Reply:
        self.calls.append((capability, model, payload, key))
        if self.on_call is not None:
            await self.on_call()
        if self.fail is not None:
            raise self.fail
        text = self.text if self.answer is None else self.answer(capability, payload)
        if isinstance(text, Reply):
            return text
        return Reply(text, dict(self.usage if self.usage is not None else payload.units()), self.cut)


def set_up(tx, *, route: Route = LLM, capability: Capability = Capability.GENERATE, prices: Mapping[str, Decimal] = PRICES,
           monthly_usd: Decimal | None = Decimal("10"), job_cap_usd: Decimal | None = None, allow: bool = True,
           confirm_each_send: bool = False) -> None:
    """Settings under which a call of capability goes to route and, at PRICES, fits the budget."""
    provider_settings.set_route(tx, capability, route)
    provider_settings.allow(tx, route.provider, allow)
    for unit, price in prices.items():
        provider_settings.set_price(tx, route, unit, price)
    provider_settings.set_budget(tx, monthly_usd=monthly_usd, job_cap_usd=job_cap_usd)
    provider_settings.set_confirm_each_send(tx, confirm_each_send)


async def imported(core, tmp_path: Path, content: bytes, policy: str | None, links=()) -> str:
    """The input ref of a file imported under policy (None: the linked course's default, else the global one)."""
    path = tmp_path / "inbox" / f"{hashlib.sha256(content).hexdigest()[:12]}.txt"
    path.parent.mkdir(exist_ok=True)
    path.write_bytes(content)
    result = await import_files(core, [path], links=list(links), cloud_policy=policy)
    assert result.result["result"] == "applied", result.result
    return f"blob:{hashlib.sha256(content).hexdigest()}"


async def summarize(job: Job, context, *, before_record: Callable[[], None] | None = None):
    """A job that sends its inputs to the fake LLM and records the answer as its summary Artifact."""
    answered = await context.gateway.generate([f"blob:{sha}" for sha in job.inputs], PROMPT, job_key=job.job_key, route=LLM)
    if isinstance(answered, AlreadyMade):
        return Succeeded()
    if isinstance(answered, Denied):
        return answered.blocked()
    made = context.work_dir(job)
    made.mkdir(parents=True, exist_ok=True)
    (made / "summary.txt").write_text(answered.reply.text, encoding="utf-8")
    content = await context.blobs.put_file(made / "summary.txt")
    if before_record is not None:
        before_record()
    await context.db.write(lambda tx: artifacts.record(tx, job, "summary", content.sha256))
    return Succeeded()
