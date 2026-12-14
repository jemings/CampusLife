"""The provider settings in the local UI (#8 decision 19): the admin listener only.

- GET /providers: each provider this Hub has an adapter for, whether it runs on this computer, whether a key is stored
  for it (the CLI stores one: campuslife-hub provider-key set; the page never reads it) and whether it is on the
  allow-list; the provider and model each capability goes to; the price of each unit of those models; the monthly
  budget, the cap of one job and asking before each send; and a retry of the jobs waiting for a setting.
- POST /providers/route, /allow, /price, /budget, /confirm: one setting each, checked here and written to the Hub's
  own provider tables; a value the page cannot hold is refused and nothing is written.
- POST /providers/retry: every job blocked as not_set_up runs again (jobs.retry), and the runner is woken.

A setting is not audited (D8 audits sends) and changes no job already planned: a job keeps the route it was planned
with until its Capture is reprocessed.
"""

from __future__ import annotations

from collections.abc import Mapping
from html import escape
from typing import TYPE_CHECKING

from fastapi import APIRouter, Request
from fastapi.responses import RedirectResponse, Response

from . import jobs
from .admin_page import page
from .db import Snapshot, Tx
from .item_form import hidden, normalized
from .jobs import JobState, OutcomeCode
from .providers import UNITS, Capability, Route
from .providers import settings as provider_settings
from .review_admin import refused
from .send_approval import form_amount

if TYPE_CHECKING:
    from .admin import Admin
    from .providers.gateway import ProviderGateway

router = APIRouter()

MODEL_CHARS = 200
_NOT_SET_UP = f"FROM processing_jobs WHERE state = '{JobState.BLOCKED.value}' AND outcome_code = '{OutcomeCode.NOT_SET_UP.value}'"
NO_GATEWAY = '<p class="warning">This Hub runs without a provider gateway; nothing is sent to a provider.</p>'


def _admin(request: Request) -> Admin:
    return request.app.state.admin


def _waiting(runner: Tx | Snapshot) -> list[str]:
    return [job_id for (job_id,) in runner.execute(f"SELECT id {_NOT_SET_UP} ORDER BY rowid")]


def _usd(value: object) -> str:
    return "" if value is None else escape(str(value))


def _providers_table(gateway: ProviderGateway, settings: provider_settings.ProviderSettings) -> str:
    rows = []
    for name, local in gateway.providers():
        if local:
            key, allowed = "no key needed", "needs none"
        else:
            key = "저장됨" if gateway.key_stored(name) else "없음"
            on = name in settings.allowed
            allowed = (f'<form method="post" action="/providers/allow">{hidden("provider", name)}{hidden("allowed", "0" if on else "1")}'
                       f'{"allowed " if on else "not allowed "}<button>{"Take off the allow-list" if on else "Allow"}</button></form>')
        rows.append(f"<tr><td>{escape(name)}</td><td>{'on this computer' if local else 'outside this computer'}</td><td>{key}</td><td>{allowed}</td></tr>")
    return ("<h2>Providers</h2><table><tr><th>Provider</th><th>Runs</th><th>Key</th><th>Allow-list</th></tr>" + "".join(rows) + "</table>"
            "<p><small>A key is stored with <code>campuslife-hub provider-key set &lt;provider&gt;</code>; this page only says "
            "whether one is there. Only a cloud_allowed input goes outside this computer, and only to a provider on the allow-list.</small></p>")


def _routes(gateway: ProviderGateway, settings: provider_settings.ProviderSettings) -> str:
    forms = []
    for capability in Capability:
        route = settings.routes.get(capability)
        options = '<option value="">not set</option>' + "".join(
            f'<option value="{escape(name)}"{" selected" if route is not None and route.provider == name else ""}>{escape(name)}</option>'
            for name, _ in gateway.providers()
        )
        forms.append(
            f'<form method="post" action="/providers/route">{hidden("capability", capability.value)}<p>{escape(capability.value)} '
            f'<select name="provider">{options}</select> <input type="text" name="model" value="{escape(route.model) if route else ""}" '
            f'placeholder="model"> <button>Set</button></p></form>'
        )
    return "<h2>What each capability goes to</h2>" + "".join(forms)


def _prices(settings: provider_settings.ProviderSettings) -> str:
    routes = sorted(set(settings.routes.values()), key=lambda route: (route.provider, route.model))
    if not routes:
        return "<h2>Prices</h2><p>Set a provider for a capability to price its model.</p>"
    rows = "".join(
        f'<tr><td>{escape(route.provider)} {escape(route.model)}</td><td>{escape(unit)}</td><td><form method="post" action="/providers/price">'
        f'{hidden("provider", route.provider)}{hidden("model", route.model)}{hidden("unit", unit)}'
        f'<input type="text" name="usd" value="{_usd(settings.price(route, unit))}" placeholder="not known"> <button>Set</button></form></td></tr>'
        for route in routes for unit in sorted(UNITS)
    )
    return ("<h2>Prices</h2><table><tr><th>Model</th><th>Unit</th><th>USD per unit</th></tr>" + rows + "</table>"
            "<p><small>A price left empty is not known, and a send that needs it waits for your confirmation.</small></p>")


def _budget(settings: provider_settings.ProviderSettings) -> str:
    asking = settings.confirm_each_send
    return (
        '<h2>Budget</h2><form method="post" action="/providers/budget"><p><label>Monthly budget, USD '
        f'<input type="text" name="monthly_usd" value="{_usd(settings.monthly_budget_usd)}" placeholder="not set"></label> '
        f'<label>Cap of one job, USD <input type="text" name="job_cap_usd" value="{_usd(settings.job_cap_usd)}" placeholder="no cap"></label> '
        "<button>Set</button></p></form><p><small>With no monthly budget set, a send that costs anything waits for your "
        "approval; a send past either waits too.</small></p>"
        f'<form method="post" action="/providers/confirm">{hidden("confirm_each_send", "0" if asking else "1")}<p>'
        f'{"Every send outside this computer waits for your confirmation." if asking else "Sends within the budget go without asking."} '
        f'<button>{"Stop asking before each send" if asking else "Ask before each send"}</button></p></form>'
    )


def _retry(waiting: list[str]) -> str:
    if not waiting:
        return ""
    return (f'<form method="post" action="/providers/retry"><p><button>설정을 기다리는 job {len(waiting)}개 다시 시도</button> '
            "<small>the jobs that found no provider, adapter or key to send to</small></p></form>")


@router.get("/providers")
async def providers_page(request: Request) -> Response:
    admin = _admin(request)
    gateway = admin.gateway
    if gateway is None:
        return page("Providers", NO_GATEWAY)
    settings, waiting = await admin.core.db.read(lambda snap: (provider_settings.read(snap), _waiting(snap)))
    return page("Providers", _retry(waiting) + _providers_table(gateway, settings) + _routes(gateway, settings) + _prices(settings) + _budget(settings))


def _named(gateway: ProviderGateway, form: Mapping) -> str:
    name = str(form.get("provider") or "")
    if name not in dict(gateway.providers()):
        raise ValueError("Name a provider this Hub has an adapter for.")
    return name


def _model(form: Mapping) -> str:
    model = normalized(str(form.get("model") or "")).strip()
    if not model or len(model) > MODEL_CHARS:
        raise ValueError(f"Name the model, in at most {MODEL_CHARS} characters.")
    return model


def _route_change(gateway: ProviderGateway, form: Mapping):
    try:
        capability = Capability(str(form.get("capability") or ""))
    except ValueError:
        raise ValueError("Set the route of transcribe, see or generate.") from None
    if not form.get("provider"):
        return lambda tx: provider_settings.set_route(tx, capability, None)
    route = Route(_named(gateway, form), _model(form))
    return lambda tx: provider_settings.set_route(tx, capability, route)


def _allow_change(gateway: ProviderGateway, form: Mapping):
    name = _named(gateway, form)
    if dict(gateway.providers())[name]:
        raise ValueError(f"{name} runs on this computer and needs no place on the allow-list.")
    allowed = {"1": True, "0": False}.get(str(form.get("allowed") or ""))
    if allowed is None:
        raise ValueError("Allow a provider or take it off the allow-list.")
    return lambda tx: provider_settings.allow(tx, name, allowed)


def _price_change(gateway: ProviderGateway, form: Mapping):
    route = Route(_named(gateway, form), _model(form))
    unit = str(form.get("unit") or "")
    if unit not in UNITS:
        raise ValueError(f"A price is per one of {', '.join(sorted(UNITS))}.")
    usd = form_amount(str(form.get("usd") or "").strip())
    return lambda tx: provider_settings.set_price(tx, route, unit, usd)


def _budget_change(gateway: ProviderGateway, form: Mapping):
    monthly = form_amount(str(form.get("monthly_usd") or "").strip())
    cap = form_amount(str(form.get("job_cap_usd") or "").strip())
    return lambda tx: provider_settings.set_budget(tx, monthly_usd=monthly, job_cap_usd=cap)


def _confirm_change(gateway: ProviderGateway, form: Mapping):
    value = {"1": True, "0": False}.get(str(form.get("confirm_each_send") or ""))
    if value is None:
        raise ValueError("Ask before each send, or stop asking.")
    return lambda tx: provider_settings.set_confirm_each_send(tx, value)


def _setting(change):
    async def sent(request: Request) -> Response:
        admin = _admin(request)
        if admin.gateway is None:
            return page("Not set", NO_GATEWAY, status=503)
        form = await request.form()
        try:
            write = change(admin.gateway, form)
        except ValueError as error:
            return refused(str(error) if str(error) != "not an amount" else "An amount is a number of USD of at least 0, or empty.")
        await admin.core.db.write(write)
        return RedirectResponse("/providers", status_code=303)

    return sent


for path, change in (("route", _route_change), ("allow", _allow_change), ("price", _price_change), ("budget", _budget_change), ("confirm", _confirm_change)):
    router.add_api_route(f"/providers/{path}", _setting(change), methods=["POST"])


@router.post("/providers/retry")
async def retry_sent(request: Request) -> Response:
    admin = _admin(request)
    now = admin.clock()

    def retried(tx: Tx) -> int:
        waiting = _waiting(tx)
        for job_id in waiting:
            jobs.retry(tx, job_id, now=now)
        return len(waiting)

    if await admin.core.db.write(retried):
        admin.runner.wake()
    return RedirectResponse("/providers", status_code=303)
