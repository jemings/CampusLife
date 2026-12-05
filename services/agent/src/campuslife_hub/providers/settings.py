"""The Hub's own provider settings (D8, #8 decision 16): the allow-list, the route of each capability, prices, the
budget and asking before each send. They live in Hub-local tables (migration 0014), are never synced and hold no key.
"""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass
from decimal import Decimal, InvalidOperation

from ..db import Snapshot, Tx
from . import UNITS, Capability, Route


@dataclass(frozen=True)
class ProviderSettings:
    confirm_each_send: bool
    monthly_budget_usd: Decimal | None
    """None: not set, so a send that costs anything waits for an approval."""
    job_cap_usd: Decimal | None
    """None: no cap on one job."""
    allowed: frozenset[str]
    routes: Mapping[Capability, Route]
    prices: Mapping[tuple[str, str, str], Decimal]
    """USD per unit by (provider, model, unit)."""

    def price(self, route: Route, unit: str) -> Decimal | None:
        return self.prices.get((route.provider, route.model, unit))


def amount(text: str | None) -> Decimal | None:
    return None if text is None else Decimal(text)


def _amount_text(value: Decimal | None, said: str) -> str | None:
    if value is None:
        return None
    try:
        checked = Decimal(value)
    except (InvalidOperation, TypeError, ValueError):
        raise ValueError(f"{said} is a decimal amount in USD") from None
    if not checked.is_finite() or checked < 0:
        raise ValueError(f"{said} is a finite amount of at least 0 USD")
    return str(checked)


def read(runner: Tx | Snapshot) -> ProviderSettings:
    confirm, monthly, cap = runner.execute("SELECT confirm_each_send, monthly_budget_usd, job_cap_usd FROM provider_settings").fetchone()
    return ProviderSettings(
        confirm_each_send=bool(confirm),
        monthly_budget_usd=amount(monthly),
        job_cap_usd=amount(cap),
        allowed=frozenset(provider for (provider,) in runner.execute("SELECT provider FROM provider_allowed")),
        routes={Capability(capability): Route(provider, model) for capability, provider, model in runner.execute("SELECT capability, provider, model FROM provider_routes")},
        prices={(provider, model, unit): Decimal(price) for provider, model, unit, price in runner.execute("SELECT provider, model, unit, usd_per_unit FROM provider_prices")},
    )


def set_route(tx: Tx, capability: Capability, route: Route | None) -> None:
    """Send capability to route when a caller names none; None leaves it with nowhere to go."""
    capability = Capability(capability)
    if route is None:
        tx.execute("DELETE FROM provider_routes WHERE capability = ?", (capability.value,))
        return
    tx.execute(
        "INSERT INTO provider_routes (capability, provider, model) VALUES (?, ?, ?)"
        " ON CONFLICT (capability) DO UPDATE SET provider = excluded.provider, model = excluded.model",
        (capability.value, route.provider, route.model),
    )


def allow(tx: Tx, provider: str, allowed: bool = True) -> None:
    """Put an external provider on the allow-list, or take it off."""
    if allowed:
        tx.execute("INSERT INTO provider_allowed (provider) VALUES (?) ON CONFLICT DO NOTHING", (provider,))
    else:
        tx.execute("DELETE FROM provider_allowed WHERE provider = ?", (provider,))


def set_price(tx: Tx, route: Route, unit: str, usd_per_unit: Decimal | None) -> None:
    """USD per unit of route's model; None forgets it, and an unknown price asks the user first."""
    if unit not in UNITS:
        raise ValueError(f"a price is per one of {sorted(UNITS)}, not {unit!r}")
    if usd_per_unit is None:
        tx.execute("DELETE FROM provider_prices WHERE provider = ? AND model = ? AND unit = ?", (route.provider, route.model, unit))
        return
    tx.execute(
        "INSERT INTO provider_prices (provider, model, unit, usd_per_unit) VALUES (?, ?, ?, ?)"
        " ON CONFLICT (provider, model, unit) DO UPDATE SET usd_per_unit = excluded.usd_per_unit",
        (route.provider, route.model, unit, _amount_text(usd_per_unit, "a price")),
    )


def set_budget(tx: Tx, *, monthly_usd: Decimal | None, job_cap_usd: Decimal | None) -> None:
    tx.execute(
        "UPDATE provider_settings SET monthly_budget_usd = ?, job_cap_usd = ?",
        (_amount_text(monthly_usd, "the monthly budget"), _amount_text(job_cap_usd, "the cap of one job")),
    )


def set_confirm_each_send(tx: Tx, value: bool) -> None:
    tx.execute("UPDATE provider_settings SET confirm_each_send = ?", (bool(value),))
