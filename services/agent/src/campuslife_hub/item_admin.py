"""Making Items in the local UI (#10 PR3), beside the Inbox.

- GET /items/new: the kinds; with ?kind= the form of a new Item of that kind, and with &all_day=1 its dates are dates.
- POST /items: the Item, or with a repeat one Item for each occurrence of its rule (#10 decision 3).

The form draws one seed into the page, and each Item and Mutation it makes is named from it (item_form.derived), so
the form sent twice is a duplicate the second time. What the contract refuses, as an end before its start or without
one, is refused before anything is sent. A time typed in the hour Asia/Seoul skipped is kept as its clocks read and
said on the page that follows.
"""

from __future__ import annotations

from collections.abc import Sequence
from html import escape
from typing import TYPE_CHECKING

from campuslife_contracts import validate
from fastapi import APIRouter, Request
from fastapi.responses import RedirectResponse, Response

from . import item_form, mutations
from .admin_page import page
from .db import Snapshot
from .item_form import FIELDS, ItemForm, Refused, derived, hidden, in_display_zone, new_id, skipped_line
from .review_admin import UUID, answer, apply_as_hub, outcome_of, refused, sent_before
from .suggestions import KIND_FIELDS

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()

KINDS = tuple(sorted(KIND_FIELDS))
WEEKDAYS = ("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
DATE_COLUMNS = frozenset(item_form.DATE_COLUMNS)


def _admin(request: Request) -> Admin:
    return request.app.state.admin


def _label(form: ItemForm, key: str) -> str:
    required = key == "title" or key.removeprefix(FIELDS) in item_form.required_fields(form.kind) and key.startswith(FIELDS)
    return f"{escape(key)}{' <small>(required)</small>' if required else ''}"


def _repeat_section() -> str:
    days = "".join(f'<label><input type="checkbox" name="repeat.weekday" value="{day}"> {name}</label> ' for day, name in enumerate(WEEKDAYS, 1))
    return (
        "<fieldset><legend>Repeat</legend>"
        f"<p>{days}</p>"
        '<p><label>from <input type="time" name="repeat.start"></label> <label>to <input type="time" name="repeat.end"></label> '
        f"<small>{item_form.DISPLAY_ZONE.key}</small></p>"
        '<p><label>on days from <input type="date" name="repeat.from"></label> <label>until <input type="date" name="repeat.until"></label></p>'
        f"<p><small>Each day of the repeat, both dates included, is an Item of its own with that day's start and end, at most "
        f"{item_form.REPEAT_LIMIT}. Leave the dates and reminders above empty.</small></p></fieldset>"
    )


def new_item_form(snap: Snapshot, kind: str, all_day: bool) -> str:
    form = item_form.create(snap, kind, all_day)
    other = "timed" if all_day else "all day"
    switch = f'<a href="/items/new?kind={escape(kind)}{"" if all_day else "&amp;all_day=1"}">{other}</a>'
    fields = "".join(f"<p><label>{_label(form, key)} {form.control(key)}</label></p>" for key in form.held)
    return (
        f"<p>kind <strong>{escape(kind)}</strong> · dates are {'dates' if all_day else 'times'} · make it {switch}</p>"
        f'<form method="post" action="/items">{hidden("kind", kind)}{hidden("all_day", "true" if all_day else "false")}{hidden("seed", new_id())}'
        f"{fields}{'' if all_day else _repeat_section()}<p><button>Make the Item</button></p></form>"
    )


@router.get("/items/new")
async def new_item_page(request: Request) -> Response:
    kind, all_day = request.query_params.get("kind"), request.query_params.get("all_day") == "1"
    if kind not in KIND_FIELDS:
        links = "".join(f'<li><a href="/items/new?kind={kind}">{kind}</a></li>' for kind in KINDS)
        return page("New Item", f"<ul>{links}</ul>")
    return page(f"New {kind}", await _admin(request).core.db.read(lambda snap: new_item_form(snap, kind, all_day)))


def violation_line(violation: object) -> str:
    """What a contract violation of an Item's data says, as a person reads it. Not escaped."""
    key = str(getattr(violation, "path", "")).removeprefix("/data/").replace("/", ".") or "the Item"
    what = getattr(violation, "keyword", None) or getattr(getattr(violation, "rule", None), "value", "")
    if what == "dependentRequired" and key == "starts_at":
        return "ends_at needs starts_at."
    if what == "range_order":
        return f"{key} comes before the start it ends."
    return f"{key}: {what}."


def refused_lines(lines: Sequence[str]) -> Response:
    return page("Refused", "<p>Nothing was written:</p><ul>" + "".join(f"<li>{escape(line)}</li>" for line in lines) + "</ul>", status=400)


def creates(seed: str, data: dict, rule: dict | None) -> tuple[list[dict], list[tuple[str, str]]]:
    """The create of each Item the form makes, and each start or end the skipped hour moved."""
    if rule is None:
        return [{"mutation_id": derived(seed, "mutation", 0), "op": "create", "entity": "item", "id": derived(seed, "item", 0), "data": data}], []
    taken = [key for key in DATE_COLUMNS | {"fields.reminders"} if key in data or key.removeprefix(FIELDS) in data["fields"]]
    if taken:
        raise Refused(f"A repeating Item takes its start and end from the repeat; leave {', '.join(sorted(taken))} empty.")
    found, moved = item_form.occurrences(rule), []
    batch = []
    for index, occurrence in enumerate(found):
        batch.append({"mutation_id": derived(seed, "mutation", index), "op": "create", "entity": "item", "id": derived(seed, "item", index),
                      "data": {**data, "starts_at": occurrence["start"], "ends_at": occurrence["end"]}})
        moved += item_form.moved(rule, occurrence)
    return batch, moved


def made_page(batch: Sequence[dict], said: Sequence[str]) -> Response:
    notes = "".join(f'<p class="warning">{escape(line)}</p>' for line in said)
    links = "".join(
        f'<li><a href="/items/{escape(create["id"])}">{escape(create["data"]["title"])}</a>'
        + (f" {escape(in_display_zone(create['data']['starts_at']))}" if isinstance(create["data"].get("starts_at"), str) else "") + "</li>"
        for create in batch
    )
    return page("Made", f"{notes}<p>Made {len(batch)} Item{'s' if len(batch) > 1 else ''}:</p><ul>{links}</ul>")


async def written(admin: Admin, batch: list[dict], said: Sequence[str]) -> Response:
    """The page after a batch of creates: the Item when there is one and nothing to say, else each Item made."""
    results = await apply_as_hub(admin, batch)
    outcomes = [outcome_of(result) for result in results]
    if not all(outcome["result"] == "applied" for outcome in outcomes):
        return page("Not done", "<ul>" + "".join(f"<li>{escape(answer(result))}</li>" for result in results) + "</ul>", status=409)
    if len(batch) == 1 and not said:
        return RedirectResponse(f"/items/{batch[0]['id']}", status_code=303)
    return made_page(batch, said)


@router.post("/items")
async def create_form(request: Request) -> Response:
    admin = _admin(request)
    form = await request.form()
    kind, all_day, seed = str(form.get("kind") or ""), form.get("all_day") == "true", str(form.get("seed") or "")
    if kind not in KIND_FIELDS or not UUID.fullmatch(seed):
        return refused("Send the form as the new Item page drew it.")
    first = await admin.core.db.read(lambda snap: mutations.first_result(snap, derived(seed, "mutation", 0)))
    if first is not None:
        return sent_before([first], None)
    drawn = await admin.core.db.read(lambda snap: item_form.create(snap, kind, all_day))
    data = item_form.item_data(kind, all_day, drawn.typed(form))
    try:
        rule = None if all_day else item_form.repeat_rule(form)
        batch, moved = creates(seed, data, rule)
    except Refused as why:
        return refused_lines([str(why)])
    violations = validate("mutation/mutation", batch[0])
    if violations:
        return refused_lines([violation_line(violation) for violation in violations])
    said = [skipped_line(typed, taken) for typed, taken in [*drawn.skipped(form), *moved]]
    return await written(admin, batch, said)
