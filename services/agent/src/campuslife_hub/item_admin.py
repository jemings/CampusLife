"""Making Items in the local UI (#10 PR3), beside the Inbox.

- GET /items/new: the kinds; with ?kind= the form of a new Item of that kind, and with &all_day=1 its dates are dates.
- POST /items: the Item, or with a repeat one Item for each occurrence of its rule (#10 decision 3).
- GET /items/{id}/edit and POST /items/{id}/edit: an Item's keys as it has them, one patch of what the user changed or
  cleared; ?all_day=1 or 0 makes it all day or timed, and each date it has is then typed again.
- POST /items/{id}/delete and POST /items/{id}/restore: into the trash and back.

The form draws one seed into the page, and each Item and Mutation it makes is named from it (item_form.derived), so
the form sent twice is a duplicate the second time. What the contract refuses, as an end before its start or without
one, is refused before anything is sent. A time typed in the hour Asia/Seoul skipped is kept as its clocks read and
said on the page that follows.

The edit page draws the value of each key it shows into the form, as from or for body as from_hash, with its
mutation_id (#10 decision 12): what the patch compares is what the user saw, so a value changed since loses
compare-and-set and is kept in a ConflictRecord (D18). A field left empty or as drawn changes nothing; only the clear
box clears a column (D28). Moving the due time moves the reminders by as much unless the user unticks it, and a
reminder after the due time is warned of (#10 decision 1).
"""

from __future__ import annotations

import json
from collections.abc import Mapping, Sequence
from html import escape
from typing import TYPE_CHECKING

from campuslife_contracts import text_hash, validate
from fastapi import APIRouter, Request
from fastapi.responses import RedirectResponse, Response

from . import item_form, mutations, store
from .admin_page import page
from .db import Snapshot
from .item_form import FIELDS, ItemForm, Refused, derived, hidden, in_display_zone, new_id, skipped_line
from .review_admin import UUID, answer, applied_or_refused, apply_as_hub, outcome_of, refused, sent_before
from .store import Entity, EntityRef
from .suggestions import KIND_FIELDS
from .user_data import ITEM_DATA, with_value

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


def _from_field(key: str, now: object) -> str:
    if key in item_form.X_TEXT:
        return hidden(f"from_hash.{key}", "" if now is None else text_hash(now))
    return hidden(f"from.{key}", json.dumps(now, ensure_ascii=False))


def edit_form(snap: Snapshot, item: dict, all_day: bool) -> str:
    kind, item_id = item["kind"], item["id"]
    keys = item_form.edited_keys(kind)
    form = item_form.edit(kind, item, all_day, item_form.picks(snap, kind, keys))
    switching = all_day != (item.get("all_day") is True)
    froms = "".join(_from_field(key, item_form.value_of(item, key)) for key in [*keys, "all_day"])
    rows = []
    for key in keys:
        clear = (f' <label><input type="checkbox" name="clear" value="{escape(key)}"> clear</label>'
                 if item_form.clearable(kind, item, key) else "")
        rows.append(f"<p><label>{_label(form, key)} {form.control(key)}</label>{clear}</p>")
    move = ""
    if isinstance(item.get("due_at"), str) and item_form.value_of(item, "fields.reminders"):
        move = '<p><label><input type="checkbox" name="move_reminders" checked> Move the reminders with the due time</label></p>'
    other = "timed" if all_day else "all day"
    note = (f'<p class="warning">Made {"all day" if all_day else "timed"}, each date it has is typed again or cleared.</p>'
            if switching else "")
    return (
        f'<p>kind <strong>{escape(kind)}</strong> · dates are {"dates" if all_day else "times"} · '
        f'<a href="/items/{escape(item_id)}/edit?all_day={"0" if all_day else "1"}">make it {other}</a></p>{note}{item_form.late_line(item)}'
        f'<form method="post" action="/items/{escape(item_id)}/edit">{hidden("mutation_id", new_id())}'
        f'{hidden("all_day", "true" if all_day else "false")}{froms}{"".join(rows)}{move}'
        "<p><small>A field left empty or as it is changes nothing; the clear box clears it.</small></p>"
        "<p><button>Save</button></p></form>"
    )


async def _item(admin: Admin, item_id: str) -> dict | None:
    return await admin.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ITEM, item_id)))


def in_the_trash(item_id: str) -> Response:
    return page("In the trash", f'<p>The Item is in the trash; restore it before editing it.</p><p><a href="/items/{escape(item_id)}">'
                "Open the Item</a></p>", status=409)


@router.get("/items/{item_id}/edit")
async def edit_page(request: Request, item_id: str) -> Response:
    admin = _admin(request)
    item = await _item(admin, item_id)
    if item is None:
        return page("Not found", "<p>No such Item.</p>", status=404)
    if "deleted_at" in item:
        return in_the_trash(item_id)
    all_day = {"1": True, "0": False}.get(request.query_params.get("all_day") or "", item.get("all_day") is True)
    return page(f"Edit {item['title']}", await admin.core.db.read(lambda snap: edit_form(snap, item, all_day)))


class Unreadable(ValueError):
    """A form its page did not draw."""


def _froms(form: Mapping[str, object], keys: Sequence[str]) -> dict[str, dict]:
    """The from or from_hash the page drew for each key, as a patch's change carries it."""
    froms = {}
    for key in keys:
        if key in item_form.X_TEXT and f"from_hash.{key}" in form:
            froms[key] = {"from_hash": str(form[f"from_hash.{key}"]) or None}
        elif f"from.{key}" in form:
            try:
                froms[key] = {"from": json.loads(str(form[f"from.{key}"]))}
            except ValueError:
                raise Unreadable(key) from None
        else:
            raise Unreadable(key)
    return froms


def _as_drawn(kind: str, item: dict, froms: dict[str, dict], all_day: bool) -> ItemForm:
    """The form as its page drew it, of the values it drew; body, drawn as text, is the Item's while its hash holds."""
    shown: dict = {"fields": {}}
    for key, change in froms.items():
        value = change.get("from")
        if key in item_form.X_TEXT:
            now = item.get(key)
            value = now if change["from_hash"] == (None if now is None else text_hash(now)) else None
        shown = with_value(shown, key, value)
    return item_form.edit(kind, shown, all_day)


def changes(form, kind: str, item: dict) -> tuple[dict[str, dict], ItemForm]:
    """The set of the patch an edit form asks for, and the form as its page drew it."""
    all_day = form.get("all_day") == "true"
    keys = item_form.edited_keys(kind)
    froms = _froms(form, [*keys, "all_day"])
    drawn = _as_drawn(kind, item, froms, all_day)
    typed = drawn.typed(form)
    for key in item_form.X_TEXT & typed.keys():
        if drawn.held[key] is None and froms[key]["from_hash"] == text_hash(typed[key]):
            del typed[key]
    changed = {key: {**froms[key], "to": value} for key, value in typed.items()}
    changed |= {key: {**froms[key], "to": None} for key in map(str, form.getlist("clear")) if key in drawn.held and key not in changed}
    if all_day != (froms["all_day"]["from"] is True):
        changed["all_day"] = {**froms["all_day"], "to": True if all_day else None}
        again = [key for key in item_form.DATE_COLUMNS if froms[key]["from"] is not None and key not in changed]
        if again:
            raise Refused(f"Made {'all day' if all_day else 'timed'}, {', '.join(again)} is typed again as a "
                          f"{'date' if all_day else 'time'}, or cleared.")
    reminders = "fields.reminders"
    if form.get("move_reminders") and "due_at" in changed and reminders in froms and reminders not in changed:
        moved = item_form.moved_with(froms[reminders]["from"], froms["due_at"]["from"], changed["due_at"]["to"])
        if moved is not None:
            changed[reminders] = {**froms[reminders], "to": moved}
    return changed, drawn


def _could_be(item: dict, changed: dict[str, dict], mutation_id: str) -> list[str]:
    row = item
    for key, change in changed.items():
        row = with_value(row, key, change["to"])
    data = {name: row[name] for name in ITEM_DATA if name in row}
    create = {"mutation_id": mutation_id, "op": "create", "entity": "item", "id": item["id"], "data": data}
    return [violation_line(violation) for violation in validate("mutation/mutation", create)]


@router.post("/items/{item_id}/edit")
async def edit_sent(request: Request, item_id: str) -> Response:
    admin = _admin(request)
    form = await request.form()
    mutation_id = str(form.get("mutation_id") or "")
    if not UUID.fullmatch(mutation_id) or form.get("all_day") not in ("true", "false"):
        return refused("Send the form as the Item's edit page drew it.")
    first = await admin.core.db.read(lambda snap: mutations.first_result(snap, mutation_id))
    if first is not None:
        return sent_before([first], f"/items/{item_id}")
    item = await _item(admin, item_id)
    if item is None:
        return page("Not found", "<p>No such Item.</p>", status=404)
    if "deleted_at" in item:
        return in_the_trash(item_id)
    try:
        changed, drawn = changes(form, item["kind"], item)
    except Unreadable:
        return refused("Send the form as the Item's edit page drew it.")
    except Refused as why:
        return refused_lines([str(why)])
    if not changed:
        return RedirectResponse(f"/items/{item_id}", status_code=303)
    lines = _could_be(item, changed, mutation_id)
    if lines:
        return refused_lines(lines)
    said = [skipped_line(typed, taken) for typed, taken in drawn.skipped(form)]
    [result] = await apply_as_hub(admin, [{"mutation_id": mutation_id, "op": "patch", "entity": "item", "id": item_id, "set": changed}])
    link = f'<p><a href="/items/{escape(item_id)}">Open the Item</a></p>'
    match result["result"]:
        case "applied" if not said:
            return RedirectResponse(f"/items/{item_id}", status_code=303)
        case "applied":
            return page("Saved", "".join(f'<p class="warning">{escape(line)}</p>' for line in said) + link)
        case "conflict":
            return page("Not saved as sent", f"<p>{escape(answer(result))}. What did not go in is kept as a conflict: "
                        f'<a href="/conflicts">settle it there</a>.</p>{link}', status=409)
    return page("Not saved", f"<p>{escape(answer(result))}</p>{link}", status=409)


async def _trash(request: Request, item_id: str, op: str) -> Response:
    admin = _admin(request)
    mutation_id = str((await request.form()).get("mutation_id") or "")
    if not UUID.fullmatch(mutation_id) or not UUID.fullmatch(item_id):
        return refused("Send the form as the Item's page drew it.")
    if await _item(admin, item_id) is None:
        return page("Not found", "<p>No such Item.</p>", status=404)
    return await applied_or_refused(admin, [{"mutation_id": mutation_id, "op": op, "entity": "item", "id": item_id}], f"/items/{item_id}")


@router.post("/items/{item_id}/delete")
async def delete_sent(request: Request, item_id: str) -> Response:
    return await _trash(request, item_id, "delete")


@router.post("/items/{item_id}/restore")
async def restore_sent(request: Request, item_id: str) -> Response:
    return await _trash(request, item_id, "restore")
