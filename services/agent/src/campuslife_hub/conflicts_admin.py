"""The open ConflictRecords in the local UI (#18 decision 10), beside the Inbox.

- GET /conflicts: every open record with the entity it was sent to and the keys it holds; the nav says how many.
- GET /conflicts/{id}: what the Hub holds now beside what the record keeps, key by key, a BOUND_KEYS group as one, and
  a form to settle it: for each, keep the Hub's value or take the submitted one; Item.body may also be written anew.
- POST /conflicts/{id}/resolve: one conflict.resolve, its set the values taken (D24 decision 3). With nothing taken it
  keeps the Hub's values and only closes the record. Taking a value for an Item in the trash restores it first, in the
  same batch, so nothing restores an Item without being asked. The applier writes each Mutation of a batch on its own,
  so values the applier's schema check would refuse are refused before the restore is sent, and a resolve refused after
  the restore was written says the Item left the trash without them.

Each from and from_hash is the value the page showed, drawn into it when it is rendered: a value that changed since
loses compare-and-set and is kept in a new record instead of being overwritten (D18). So is every mutation_id, so a
form sent twice is a duplicate the second time. A record resolved since its page was drawn takes the form like any
second resolution: what it takes is a compare-and-set like a patch. Every value shown is escaped.
"""

from __future__ import annotations

import json
from html import escape
from typing import TYPE_CHECKING

from campuslife_contracts import text_hash
from fastapi import APIRouter, Request
from fastapi.responses import RedirectResponse, Response
from starlette.datastructures import FormData
from starlette.types import ASGIApp, Receive, Scope, Send

from . import conflict_records, course_policy, mutations, store
from .admin_auth import AUTH_SCOPE_KEY
from .admin_page import OPEN_CONFLICTS, page
from .clock import instant
from .db import Snapshot
from .names import shown_name
from .review_admin import UUID, answer, apply_as_hub, displayed, hidden, new_id, normalized, outcome_of, refused, sent_before
from .store import Entity, EntityRef
from .user_data import TEXT_COLUMNS, could_be_created, units, value_of, with_value

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()

CONFLICT_ROWS = 200
"""The most open records the list shows."""
CHOICES = ("hub", "submitted", "written")


def counting(app: ASGIApp, admin: Admin) -> ASGIApp:
    """The admin app with OPEN_CONFLICTS set for each signed-in page request, so every page's nav can show it."""

    async def counted(scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http" or scope.get(AUTH_SCOPE_KEY) != "session" or scope["path"].startswith("/static/"):
            await app(scope, receive, send)
            return
        token = OPEN_CONFLICTS.set(await admin.core.db.read(conflict_records.open_count))
        try:
            await app(scope, receive, send)
        finally:
            OPEN_CONFLICTS.reset(token)

    return counted


def _admin(request: Request) -> Admin:
    return request.app.state.admin


def _open(snap: Snapshot) -> list[dict]:
    """The open records, the one made or changed last first."""
    rows = snap.execute(
        "SELECT r.data FROM conflict_records r JOIN sync_index s ON s.entity = 'conflict_record' AND s.id = r.id "
        "WHERE json_type(r.data, '$.set') IS NOT NULL ORDER BY s.rev DESC LIMIT ?",
        (CONFLICT_ROWS + 1,),
    ).fetchall()
    return [json.loads(data) for (data,) in rows]


def _named(snap: Snapshot, target: EntityRef, row: dict | None) -> str:
    """The entity a record was sent to, in words. Not escaped."""
    if row is None:
        return f"{target.entity.value} {target.id} (gone)"
    name = shown_name(snap, row) if target.entity is Entity.ATTACHMENT else {
        Entity.ITEM: row.get("title"), Entity.TAG: row.get("name"), Entity.CAPTURE: row.get("url")}.get(target.entity)
    shown = f"{target.entity.value} “{name}”" if name else f"{target.entity.value} {target.id}"
    return f"{shown} (in the trash)" if "deleted_at" in row else shown


def _link(snap: Snapshot, target: EntityRef, row: dict | None) -> str:
    named = escape(_named(snap, target, row))
    return f'<a href="/items/{escape(target.id)}">{named}</a>' if target.entity is Entity.ITEM and row is not None else named


@router.get("/conflicts")
async def conflicts_page(request: Request) -> Response:
    admin = _admin(request)

    def listed(snap: Snapshot) -> tuple[list[str], bool]:
        records = _open(snap)
        rows = []
        for record in records[:CONFLICT_ROWS]:
            target = conflict_records.target(record)
            keys = ", ".join(record["set"])
            rows.append(
                f"<tr><td>{_link(snap, target, store.get(snap, target))}</td><td>{escape(keys)}</td>"
                f'<td><a href="/conflicts/{escape(record["id"])}">Compare</a></td></tr>'
            )
        return rows, len(records) > CONFLICT_ROWS

    rows, more = await admin.core.db.read(listed)
    if not rows:
        return page("Conflicts", "<p>No open conflicts.</p>")
    note = f"<p><small>The {CONFLICT_ROWS} changed last are shown; settle some to see the rest.</small></p>" if more else ""
    intro = "<p>Values a device sent that the Hub did not write, because what they were sent over had changed, or the target was in the trash.</p>"
    return page("Conflicts", intro + "<table><tr><th>Sent to</th><th>Keys</th><th></th></tr>" + "".join(rows) + "</table>" + note)


def _value_cell(key: str, value: object, kind: str | None) -> str:
    if value is None:
        return "<td><small>(none)</small></td>"
    if isinstance(value, str) and (key == "body" or "\n" in value):
        return f"<td><pre>{escape(value)}</pre></td>"
    return f"<td>{escape(displayed(key, value, kind))}</td>"


def _from_fields(target: EntityRef, key: str, now: object) -> str:
    """The value the page shows the Hub holding, as the compare-and-set of what the form takes compares against."""
    if key in TEXT_COLUMNS[target.entity]:
        return hidden(f"from_hash.{key}", "" if now is None else text_hash(now))
    return hidden(f"from.{key}", json.dumps(now, ensure_ascii=False))


def _unit_rows(target: EntityRef, row: dict | None, record: dict, unit: tuple[str, ...]) -> str:
    changes = record["set"]
    first = unit[0]
    hub = {key: None if row is None else value_of(row, key) for key in unit}
    kind = row.get("kind") if row is not None and target.entity is Entity.ITEM else None
    cells = "".join(
        f"<tr><th><code>{escape(key)}</code></th>{_value_cell(key, hub[key], kind)}{_value_cell(key, changes[key]['to'], kind)}</tr>"
        for key in unit
    )
    carried = "".join(_from_fields(target, key, hub[key]) + hidden(f"to.{key}", json.dumps(changes[key]["to"], ensure_ascii=False)) for key in unit)
    choice = f"choice.{first}"
    radios = (
        f'<label><input type="radio" name="{escape(choice)}" value="hub" checked> Keep the Hub’s</label> '
        f'<label><input type="radio" name="{escape(choice)}" value="submitted"> Take the submitted</label>'
    )
    if len(unit) == 1 and first in TEXT_COLUMNS[target.entity]:
        written = changes[first]["to"] if isinstance(changes[first]["to"], str) else ""
        # The HTML parser drops the one LF right after <textarea>, so the text starts with one it may drop.
        radios += (
            f' <label><input type="radio" name="{escape(choice)}" value="written"> Write it anew:</label>'
            f'<textarea name="text.{escape(first)}" rows="8">\n{escape(written)}</textarea>'
        )
    group = f"<p><small>{escape(', '.join(unit))} go together.</small></p>" if len(unit) > 1 else ""
    return f"{cells}<tr><td></td><td colspan=\"2\">{group}{carried}{radios}</td></tr>"


def _record_page(snap: Snapshot, record: dict) -> str:
    target = conflict_records.target(record)
    row = store.get(snap, target)
    action = f"/conflicts/{escape(record['id'])}/resolve"
    parts = [f"<p>Sent to {_link(snap, target, row)}.</p>"]
    if "resolved" in record:
        parts.append(f'<p class="notice">Resolved {escape(record["resolved"]["at"])}.</p>')
        return "".join(parts)
    if row is None:
        parts.append(
            '<p class="warning">What these values were sent to is gone, so nothing can take them. Closing the record lets them go.</p>'
            f'<form method="post" action="{action}">{hidden("mutation_id", new_id())}<button>Close without them</button></form>'
        )
        return "".join(parts)
    restore = ""
    if "deleted_at" in row:
        parts.append('<p class="warning">The Item is in the trash. Taking a submitted value restores it first; keeping every Hub value leaves it there.</p>')
        restore = hidden("restore_mutation_id", new_id())
    rows = "".join(_unit_rows(target, row, record, unit) for unit in units(record["set"]))
    box = course_policy.box() if course_policy.asks_for_box(snap, _taking(target, {
        key: {"from": value_of(row, key), "to": change["to"]} for key, change in record["set"].items() if key == course_policy.KEY})) else ""
    parts.append(
        f'<form method="post" action="{action}">{hidden("mutation_id", new_id())}{restore}'
        f"<table><tr><th>Key</th><th>The Hub holds</th><th>Submitted</th></tr>{rows}</table>{box}"
        "<p><button>Resolve</button> <small>Keeping every Hub value closes the record and writes nothing else.</small></p></form>"
    )
    return "".join(parts)


async def _record(admin: Admin, record_id: str) -> dict | None:
    return await admin.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.CONFLICT_RECORD, record_id)))


@router.get("/conflicts/{record_id}")
async def conflict_page(request: Request, record_id: str) -> Response:
    admin = _admin(request)
    record = await _record(admin, record_id)
    if record is None:
        return page("Not found", "<p>No such conflict.</p>", status=404)
    return page("Conflict", await admin.core.db.read(lambda snap: _record_page(snap, record)))


class Unreadable(ValueError):
    """A form its page did not draw."""


def _change(form: FormData, key: str, choice: str) -> dict:
    """The change a form takes for key: the from or from_hash the page showed, and the submitted or written value."""
    if f"from_hash.{key}" in form:
        held = str(form[f"from_hash.{key}"])
        change: dict = {"from_hash": held or None}
    elif f"from.{key}" in form:
        change = {"from": _json(form[f"from.{key}"])}
    else:
        raise Unreadable(key)
    if choice == "written":
        if "from_hash" not in change or f"text.{key}" not in form:
            raise Unreadable(key)
        return {**change, "to": normalized(str(form[f"text.{key}"]))}
    return {**change, "to": _json(form[f"to.{key}"])}


def _json(value: object) -> object:
    try:
        return json.loads(str(value))
    except ValueError:
        raise Unreadable(str(value)) from None


def _taken(form: FormData) -> dict[str, dict]:
    """The set the form takes: each unit its choice takes, with every key of the unit."""
    keys = [str(name).removeprefix("to.") for name in form if str(name).startswith("to.")]
    taken = {}
    for unit in units(keys):
        choice = str(form.get(f"choice.{unit[0]}") or "hub")
        if choice not in CHOICES:
            raise Unreadable(choice)
        if choice != "hub":
            taken |= {key: _change(form, key, choice) for key in unit}
    return taken


@router.post("/conflicts/{record_id}/resolve")
async def resolve_form(request: Request, record_id: str) -> Response:
    admin = _admin(request)
    form = await request.form()
    mutation_id, restore_id = str(form.get("mutation_id") or ""), form.get("restore_mutation_id")
    if not UUID.fullmatch(mutation_id) or restore_id is not None and not UUID.fullmatch(str(restore_id)):
        return refused("Send the form as the conflict's page drew it.")
    try:
        taken = _taken(form)
    except Unreadable:
        return refused("Send the form as the conflict's page drew it.")
    record = await _record(admin, record_id)
    if record is None:
        return page("Not found", "<p>No such conflict.</p>", status=404)
    target = conflict_records.target(record)
    if taken and await admin.core.db.read(lambda snap: mutations.first_result(snap, mutation_id)) is None:
        try:
            save = await admin.core.db.read(lambda snap: course_policy.judged(
                snap, _taking(target, taken), mutation_id, form.get(course_policy.CONFIRM) == "yes", instant(admin.clock())))
        except course_policy.Unconfirmed as why:
            return page("Not resolved", f'<p>{escape(str(why))}</p><p><a href="/conflicts/{escape(record_id)}">Back to the conflict</a></p>',
                        status=400)
        if save is not None:
            await admin.core.db.write(lambda tx: course_policy.record(tx, save))
    resolve = {"mutation_id": mutation_id, "op": "conflict.resolve", "conflict_record_id": record_id, "entity": target.entity.value}
    batch = [{**resolve, "set": taken}] if taken else [resolve]
    trashed = await admin.core.db.read(lambda snap: _in_the_trash(snap, target))
    if taken and restore_id is not None and trashed is not None:
        if not _could_take(trashed, target, taken, mutation_id):
            return page("Not resolved", "<p>The values taken would leave an Item no device could make, so nothing was written and the Item "
                        f'stays in the trash. Take them together with the values they go with.</p><p><a href="/conflicts/{escape(record_id)}">'
                        "Back to the conflict</a></p>", status=409)
        batch.insert(0, {"mutation_id": str(restore_id), "op": "restore", "entity": target.entity.value, "id": target.id})
    course = target.id if await admin.core.db.read(lambda snap: course_policy.saved(snap, mutation_id)) is not None else None
    return await _answered(admin, batch, record_id, course)


def _course_lines(snap: Snapshot, course_id: str, mutation_id: str) -> str:
    course = store.get(snap, EntityRef(Entity.ITEM, course_id))
    return "" if course is None else course_policy.lines(snap, course, mutation_id)


def _taking(target: EntityRef, taken: dict[str, dict]) -> dict:
    """The patch of the record's entity that taking these values writes, as course_policy judges it."""
    return {"op": "patch", "entity": target.entity.value, "id": target.id, "set": taken}


def _in_the_trash(snap: Snapshot, target: EntityRef) -> dict | None:
    row = store.get(snap, target)
    return row if row is not None and "deleted_at" in row else None


def _could_take(trashed: dict, target: EntityRef, taken: dict[str, dict], mutation_id: str) -> bool:
    """Whether the Item restored, every taken value written, passes the schema check the applier makes once every key
    wins compare-and-set. Every key does: a patch of an Item in the trash is refused, so it holds what the page showed."""
    taking = trashed
    for key, change in taken.items():
        taking = with_value(taking, key, change["to"])
    return could_be_created(target.entity, taking, mutation_id)


async def _answered(admin: Admin, batch: list[dict], record_id: str, course: str | None = None) -> Response:
    """The record is resolved once the resolve is applied, or is a conflict: then what changed since is kept in a record
    of the resolve's own, which the page links. A refused one resolves nothing. A resolve that saved course's default
    goes to the course's page, which says what changed (course_policy.lines)."""
    results = await apply_as_hub(admin, batch)
    outcomes = [outcome_of(result) for result in results]
    if all(result["result"] == "duplicate" for result in results):
        return sent_before(outcomes, None)
    resolved = outcomes[-1]
    if all(outcome["result"] == "applied" for outcome in outcomes):
        return RedirectResponse(f"/items/{course}?saved={batch[-1]['mutation_id']}" if course else "/conflicts", status_code=303)
    rows = "".join(f"<li>{escape(answer(result))}</li>" for result in results)
    if len(batch) == 2 and outcomes[0]["result"] == "applied" and resolved["result"] == "rejected":
        return page("Restored without the values", "<p>The Item was taken out of the trash, but the values could not be written and the "
                    f'conflict stays open.</p><ul>{rows}</ul><p><a href="/conflicts/{escape(record_id)}">Back to the conflict</a></p>', status=409)
    if resolved["result"] == "conflict":
        kept = "".join(f'<li><a href="/conflicts/{escape(record)}">Compare what changed since</a></li>' for record in resolved["conflict_record_ids"])
        told = await admin.core.db.read(lambda snap: _course_lines(snap, course, batch[-1]["mutation_id"])) if course else ""
        return page("Resolved in part", f"<p>The conflict is resolved, but some values had changed since its page was drawn; they are kept "
                    f"as a conflict of their own.</p><ul>{rows}{kept}</ul>{told}<p><a href=\"/conflicts\">Back to the conflicts</a></p>")
    back = f"/conflicts/{record_id}"
    return page("Not resolved", f"<ul>{rows}</ul><p><a href=\"{escape(back)}\">Back to the conflict</a></p>", status=409)

