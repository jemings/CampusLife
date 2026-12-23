"""How the local UI draws an Item's keys as form fields and reads them back (#10 decision 11).

Each key is drawn as the contract types it (Shape), not by its name: an instant, or a date column that all_day leaves
an instant, is a datetime-local field in DISPLAY_ZONE (D11); a local_date is its JSON, or a date alone in DISPLAY_ZONE;
reminders are one such field per moment and one empty; a `<kind>_id` picks an Item of that kind; an enum or a boolean
is a choice; other text is taken as typed; anything else is strict JSON. A field left empty or as it was drawn gives
nothing, and on a new Item's form an emptied field is not written at all. No codec makes null: a column is cleared only
by the clear box of the edit form (D28).
"""

from __future__ import annotations

import hashlib
import json
import unicodedata
import uuid
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field
from datetime import UTC, date, datetime, time, timedelta
from enum import StrEnum
from functools import cache
from html import escape
from pathlib import Path

from campuslife_contracts import contract_root, expand_time_rule, validate
from campuslife_contracts.jsonio import NotStrictJson, loads_strict
from starlette.datastructures import FormData

from . import store
from .clock import DISPLAY_ZONE
from .db import Snapshot
from .store import Entity, EntityRef
from .suggestions import KIND_FIELDS

ITEM_SCHEMA = contract_root() / "schemas" / "item" / "item.json"
COLUMNS = ("title", "body", "starts_at", "ends_at", "due_at", "all_day")
"""The columns a form gives an Item besides its fields; kind is not one (#9 decision 4)."""
DATE_COLUMNS = ("starts_at", "ends_at", "due_at")
FIELDS = "fields."
JSON_DEPTH = 64
"""How deep the objects and lists of a typed value may nest before it is taken as text."""
REPEAT_LIMIT = 200
"""The most Items one repeat makes (#10 decision 3): one create each, and a client's batch holds at most 200 Mutations
(batch_request maxItems), so one form writes no more than one batch may."""
LOCAL_DATE_HINT = escape(f'a date, as 2027-03-16 in {DISPLAY_ZONE.key}, or a local_date, as {{"date": "2027-03-16", "tz": "Asia/Seoul"}}')


UNSHOWN_FIELDS = frozenset({"input_artifacts", "forked_from_block"})
"""The fields no form draws and no page lists: the ids a saved answer keeps for a purge to find it by (#226), and the id
of the block a card was made of (#236). A patch without the key leaves them as they are."""


def form_fields(kind: str | None) -> list[str]:
    """The keys of the fields a form of an Item of kind draws, in order."""
    return [f"{FIELDS}{name}" for name in sorted(KIND_FIELDS.get(kind, frozenset()) - UNSHOWN_FIELDS)]


class Shape(StrEnum):
    """How a key is drawn and read, by the type the contract gives it."""

    TEXT = "text"
    DATE_VALUE = "date_value"
    """An instant, or a local_date where all_day holds (E13)."""
    INSTANT = "instant"
    LOCAL_DATE = "local_date"
    REMINDERS = "reminders"
    PICK = "pick"
    """The id of an Item of the kind the key names: course_id, term_id, organization_id."""
    CHOICE = "choice"
    FLAG = "flag"
    JSON = "json"


def new_id() -> str:
    return str(uuid.uuid4())


def hidden(name: str, value: str) -> str:
    return f'<input type="hidden" name="{escape(name)}" value="{escape(value)}">'


def normalized(text: str) -> str:
    """What a form sends, as the Hub keeps text: NFC with LF line ends."""
    return unicodedata.normalize("NFC", text.replace("\r\n", "\n").replace("\r", "\n"))


def _document(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def _steps(schema: dict, at: Path) -> list[tuple[dict, Path]]:
    """schema and each schema its $ref leads to, with the file each is in."""
    steps = [(schema, at)]
    while "$ref" in schema:
        target, _, pointer = schema["$ref"].partition("#")
        at = (at.parent / target).resolve() if target else at
        schema = _document(at)
        for part in filter(None, pointer.split("/")):
            schema = schema[part]
        steps.append((schema, at))
    return steps


def _common(schema: dict, at: Path, name: str) -> bool:
    """Whether schema is, or leads to, the contract's common type of that name."""
    return any(path.parent.name == "common" and path.stem == name and "$id" in step for step, path in _steps(schema, at))


def _shape_of(schema: dict, at: Path, key: str) -> Shape:
    if _common(schema, at, "instant"):
        return Shape.INSTANT
    if _common(schema, at, "local_date"):
        return Shape.LOCAL_DATE
    resolved, where = _steps(schema, at)[-1]
    if {"then", "else"} <= resolved.keys() and _common(resolved["then"], where, "instant") and _common(resolved["else"], where, "local_date"):
        return Shape.DATE_VALUE
    if resolved.get("type") == "array" and "items" in resolved and _common(resolved["items"], where, "instant"):
        return Shape.REMINDERS
    if key.endswith("_id") and key.removeprefix(FIELDS).removesuffix("_id") in KIND_FIELDS and _common(schema, at, "uuid"):
        return Shape.PICK
    if "enum" in resolved and all(isinstance(value, str) for value in resolved["enum"]):
        return Shape.CHOICE
    if resolved.get("type") == "boolean":
        return Shape.FLAG
    if resolved.get("type") == "string":
        return Shape.TEXT
    return Shape.JSON


def _fields_schema(kind: str) -> tuple[dict, Path]:
    path = contract_root() / "schemas" / "item" / "fields" / f"{kind}.json"
    return _document(path), path


def _member(kind: str | None, key: str) -> tuple[dict, Path] | None:
    if key.startswith(FIELDS):
        if kind not in KIND_FIELDS:
            return None
        schema, path = _fields_schema(kind)
        member = schema.get("properties", {}).get(key.removeprefix(FIELDS))
        return (member, path) if member is not None else None
    member = _document(ITEM_SCHEMA)["properties"].get(key)
    return (member, ITEM_SCHEMA) if member is not None else None


@cache
def shape(kind: str | None, key: str) -> Shape:
    """How key of an Item of kind is drawn and read; a key the contract does not type is JSON."""
    member = _member(kind, key)
    return Shape.JSON if member is None else _shape_of(*member, key)


@cache
def choices(kind: str | None, key: str) -> tuple[str, ...]:
    member = _member(kind, key)
    return tuple(_steps(*member)[-1][0].get("enum", ())) if member is not None else ()


def required_fields(kind: str) -> list[str]:
    return _fields_schema(kind)[0].get("required", [])


def picked_kind(key: str) -> str:
    return key.removeprefix(FIELDS).removesuffix("_id")


def local(instant: object) -> datetime | None:
    """An instant in DISPLAY_ZONE; None for what is not one and for one past what datetime holds there, as Seoul's
    9999-12-31T15:00:00.000Z, which falls in year 10000."""
    if not isinstance(instant, str):
        return None
    try:
        return datetime.strptime(instant, "%Y-%m-%dT%H:%M:%S.%fZ").replace(tzinfo=UTC).astimezone(DISPLAY_ZONE)
    except (ValueError, OverflowError):
        return None


def offset(moment: datetime) -> str:
    """+09:00, with seconds where the zone's offset has them: Seoul's mean time before 1908 is +08:27:52."""
    seconds = int(moment.utcoffset().total_seconds())
    sign, seconds = "-" if seconds < 0 else "+", abs(seconds)
    return f"{sign}{seconds // 3600:02d}:{seconds // 60 % 60:02d}" + (f":{seconds % 60:02d}" if seconds % 60 else "")


def minute(moment: datetime, sep: str = "T") -> str:
    return moment.replace(tzinfo=None).isoformat(sep, timespec="minutes")


def in_display_zone(instant: object) -> str:
    """An instant as a page shows it, in DISPLAY_ZONE with its offset, or as it is when the zone cannot hold it. Not
    escaped."""
    moment = local(instant)
    return f"{minute(moment, ' ')} {offset(moment)}" if moment is not None else shown(instant)


def typed_instant(text: str) -> str | None:
    """What a datetime-local field sends, read in DISPLAY_ZONE to the minute, as an instant; None for text that is not a
    local time and for a time before the first instant, 0001-01-01T00:00:00.000Z."""
    for form in ("%Y-%m-%dT%H:%M", "%Y-%m-%dT%H:%M:%S", "%Y-%m-%dT%H:%M:%S.%f"):
        try:
            wall = datetime.strptime(text, form)
        except ValueError:
            continue
        try:
            moment = wall.replace(second=0, microsecond=0, tzinfo=DISPLAY_ZONE).astimezone(UTC)
        except OverflowError:
            return None
        return f"{moment.replace(tzinfo=None).isoformat(timespec='milliseconds')}Z"
    return None


def shown(value: object) -> str:
    """A value as a field holds it: text as it is, anything else as JSON. Not escaped."""
    if value is None:
        return ""
    return value if isinstance(value, str) else json.dumps(value, ensure_ascii=False)


def displayed(key: str, value: object, kind: str | None = None) -> str:
    """A value of an Item's key as a page shows it: what the contract types as an instant in DISPLAY_ZONE. Not escaped."""
    match shape(kind, key):
        case Shape.INSTANT | Shape.DATE_VALUE if isinstance(value, str):
            return in_display_zone(value)
        case Shape.REMINDERS if isinstance(value, list):
            return ", ".join(in_display_zone(moment) for moment in value)
    return shown(value)


def _as_sent(held: str) -> str:
    """What a browser sends for a field drawn holding held, as the Hub reads it: the HTML parser makes a NUL U+FFFD."""
    return normalized(held).replace("\0", "�")


def _nested_past(value: object, room: int) -> bool:
    if not isinstance(value, dict | list):
        return False
    return room == 0 or any(_nested_past(member, room - 1) for member in (value.values() if isinstance(value, dict) else value))


def json_or_text(text: str) -> object:
    """Text read as JSON the way sync reads a body (loads_strict), else as itself; so is JSON nested past JSON_DEPTH,
    which the applier's checks would recurse through, and null, which would clear the column."""
    try:
        value = loads_strict(text)
    except NotStrictJson:
        return text
    return text if value is None or _nested_past(value, JSON_DEPTH) else value


def _local_date(text: str) -> object:
    try:
        datetime.strptime(text, "%Y-%m-%d")
    except ValueError:
        return json_or_text(text)
    return {"date": text, "tz": DISPLAY_ZONE.key}


def _input(name: str, held: str) -> str:
    """A browser takes CR and LF out of an input's value, so text with either goes in a textarea; the HTML parser drops
    the one LF right after <textarea>, so its text starts with one it may drop."""
    if "\n" in normalized(held):
        return f'<textarea name="{escape(name)}" rows="4">\n{escape(held)}</textarea>'
    return f'<input name="{escape(name)}" value="{escape(held)}">'


def _select(name: str, held: str, options: Sequence[tuple[str, str]]) -> str:
    listed = [("", "")] + list(options)
    if held not in {value for value, _ in listed}:
        listed.append((held, held))
    drawn = "".join(
        f'<option value="{escape(value)}"{" selected" if value == held else ""}>{escape(text)}</option>' for value, text in listed
    )
    return f'<select name="{escape(name)}">{drawn}</select>'


@dataclass(frozen=True)
class ItemForm:
    """Each key a form draws with the value its field holds, and how each is drawn and read back."""

    kind: str | None
    held: dict[str, object]
    all_day: bool
    """Whether the date columns are local_dates (E13)."""
    picks: Mapping[str, Sequence[tuple[str, str]]] = field(default_factory=dict)
    """For each kind a PICK key names, the (id, title) of its Items."""

    def shape(self, key: str) -> Shape:
        return shape(self.kind, key)

    def timed(self, key: str) -> bool:
        """Whether key's field is a datetime-local one: an instant, holding nothing or one DISPLAY_ZONE can show."""
        value = self.held[key]
        instant = self.shape(key) is Shape.INSTANT or self.shape(key) is Shape.DATE_VALUE and not self.all_day
        return instant and (value is None or local(value) is not None)

    def dated(self, key: str) -> bool:
        return self.shape(key) is Shape.LOCAL_DATE or self.shape(key) is Shape.DATE_VALUE and self.all_day

    def text_of(self, key: str) -> str:
        """The text key's field holds as the page draws it."""
        value = self.held[key]
        if self.timed(key):
            moment = local(value)
            return minute(moment) if moment else ""
        if self.shape(key) is Shape.FLAG and isinstance(value, bool):
            return json.dumps(value)
        return shown(value)

    def _moments(self, key: str) -> list[str] | None:
        value = self.held[key]
        if value is None:
            return []
        return [minute(moment) for moment in map(local, value)] if isinstance(value, list) and all(map(local, value)) else None

    def control(self, key: str) -> str:
        name, held = f"edit.{key}", self.text_of(key)
        match self.shape(key):
            case _ if self.timed(key):
                zone = offset(local(self.held[key]) or datetime.now(DISPLAY_ZONE))
                return f'<input type="datetime-local" name="{escape(name)}" value="{held}"> <small>{DISPLAY_ZONE.key} {zone}</small>'
            case Shape.REMINDERS if (moments := self._moments(key)) is not None:
                fields = "".join(f'<input type="datetime-local" name="{escape(name)}" value="{moment}"> ' for moment in [*moments, ""])
                return f"{fields}<small>{DISPLAY_ZONE.key}; empty one to drop it</small>"
            case Shape.PICK:
                return _select(name, held, self.picks.get(picked_kind(key), ()))
            case Shape.CHOICE:
                return _select(name, held, [(value, value) for value in choices(self.kind, key)])
            case Shape.FLAG:
                return _select(name, held, [("true", "true"), ("false", "false")])
        field_ = f'<textarea name="{escape(name)}" rows="4">\n{escape(held)}</textarea>' if key == "body" else _input(name, held)
        return f"{field_} <small>{LOCAL_DATE_HINT}</small>" if self.dated(key) else field_

    def _typed(self, key: str, form: FormData) -> object | None:
        name = f"edit.{key}"
        if self.shape(key) is Shape.REMINDERS and (moments := self._moments(key)) is not None:
            sent = [normalized(str(value)) for value in form.getlist(name)]
            typed = [text for text in sent if text]
            if not typed or typed == moments:
                return None
            return list(dict.fromkeys(typed_instant(text) or text for text in typed))
        sent = form.get(name)
        text = normalized(str(sent)) if sent is not None else ""
        if text in ("", _as_sent(self.text_of(key))):
            return None
        if self.timed(key):
            return typed_instant(text) or text
        if self.dated(key):
            return _local_date(text)
        match self.shape(key):
            case Shape.TEXT | Shape.CHOICE | Shape.PICK:
                return text
            case Shape.FLAG:
                return {"true": True, "false": False}.get(text, text)
        return json_or_text(text)

    def typed(self, form: FormData) -> dict[str, object]:
        """Each key whose field the user changed, with its new value; never null."""
        return {key: value for key in self.held if (value := self._typed(key, form)) is not None}

    def emptied(self, form: FormData) -> set[str]:
        """The keys whose field the form sends empty or not at all."""
        return {key for key in self.held if not any(normalized(str(text)) for text in form.getlist(f"edit.{key}"))}

    def skipped(self, form: FormData) -> list[tuple[str, str]]:
        """Each local time typed that DISPLAY_ZONE skipped, with the time it was taken as: a time in the hour its clocks
        were put forward is read on the offset before, so it lands that much later (#10 facts)."""
        texts = []
        for key in self.typed(form):
            if self.timed(key):
                texts.append(normalized(str(form.get(f"edit.{key}"))))
            elif self.shape(key) is Shape.REMINDERS:
                texts.extend(normalized(str(text)) for text in form.getlist(f"edit.{key}") if text)
        return [(text[:16], taken) for text in texts if (taken := _taken_as(text)) is not None]


def _taken_as(text: str) -> str | None:
    instant = typed_instant(text)
    taken = minute(local(instant)) if instant is not None else None
    return taken if taken is not None and taken != text[:16] else None


def skipped_line(typed: str, taken: str) -> str:
    """Not escaped."""
    return (f"{typed.replace('T', ' ')} does not exist in {DISPLAY_ZONE.key}: its clocks were put forward then, so it was "
            f"taken as {taken.replace('T', ' ')}.")


def picks(snap: Snapshot, kind: str | None, keys: Sequence[str]) -> dict[str, list[tuple[str, str]]]:
    """For each kind a PICK key among keys names, the (id, title) of its Items out of the trash, by title."""
    named = {picked_kind(key) for key in keys if shape(kind, key) is Shape.PICK}
    found: dict[str, list[tuple[str, str]]] = {each: [] for each in named}
    rows = snap.execute(
        "SELECT json_extract(data, '$.kind'), id, json_extract(data, '$.title') FROM items"
        " WHERE json_extract(data, '$.kind') IN (SELECT value FROM json_each(?)) AND json_extract(data, '$.deleted_at') IS NULL"
        " ORDER BY json_extract(data, '$.title'), id",
        (json.dumps(sorted(named)),),
    )
    for each, item_id, title in rows:
        found[each].append((item_id, title))
    return found


def accept(snap: Snapshot, suggestion: dict) -> ItemForm:
    """The keys an accept's edits may name (#9 decision 3) with what the Suggestion proposes: a create_item's columns and
    its kind's fields, a patch_item's keys, with all_day as it sets it or else as the Item has it."""
    proposed = suggestion["proposed"]
    match suggestion["action"]:
        case "create_item":
            kind = proposed["kind"]
            held = {key: proposed.get(key) for key in COLUMNS} | {key: proposed["fields"].get(key.removeprefix(FIELDS)) for key in form_fields(kind)}
            all_day = proposed.get("all_day") is True
        case "patch_item":
            item = store.get(snap, EntityRef(Entity.ITEM, proposed["id"])) or {}
            kind, changes = item.get("kind"), proposed["set"]
            held = {key: change["to"] for key, change in changes.items() if key.removeprefix(FIELDS) not in UNSHOWN_FIELDS}
            all_day = (changes["all_day"]["to"] if "all_day" in changes else item.get("all_day")) is True
        case _:
            return ItemForm(None, {}, False)
    return ItemForm(kind, held, all_day, picks(snap, kind, list(held)))


def create(snap: Snapshot, kind: str, all_day: bool, prefill: Mapping[str, object] | None = None) -> ItemForm:
    """The keys a new Item of kind takes, each holding what prefill gives it; all_day is chosen before the form."""
    keys = [key for key in COLUMNS if key != "all_day"] + form_fields(kind)
    return ItemForm(kind, {key: (prefill or {}).get(key) for key in keys}, all_day, picks(snap, kind, keys))


def item_data(kind: str, all_day: bool, typed: Mapping[str, object]) -> dict:
    """A new Item's data of what its form took; the title loses the spaces around it."""
    data: dict = {"kind": kind, "fields": {}} | ({"all_day": True} if all_day else {})
    for key, value in typed.items():
        if key.startswith(FIELDS):
            data["fields"][key.removeprefix(FIELDS)] = value
        else:
            data[key] = value.strip() if key == "title" and isinstance(value, str) else value
    return data


def derived(seed: str, role: str, index: int) -> str:
    """A UUIDv4 made of the seed a page drew, so the form sent again names the same Items and Mutations (D4)."""
    digest = hashlib.sha256(f"{seed}/{role}/{index}".encode()).digest()
    return str(uuid.UUID(bytes=digest[:16], version=4))


class Refused(ValueError):
    """What a form asks that it does not send; the message says why. Not escaped."""


REPEAT_FIELDS = ("repeat.start", "repeat.end", "repeat.from", "repeat.until")


def repeat_rule(form: FormData) -> dict | None:
    """The local_time_rule in DISPLAY_ZONE a form's repeat section asks for, or None when it asks none."""
    weekdays = [str(day) for day in form.getlist("repeat.weekday")]
    if not weekdays and not any(form.get(name) for name in REPEAT_FIELDS):
        return None
    start, end, first, last = (str(form.get(name) or "") for name in REPEAT_FIELDS)
    days = sorted({int(day) for day in weekdays if day.isdecimal() and len(day) == 1})
    return {"weekdays": days, "start": start, "end": end, "tz": DISPLAY_ZONE.key, "from_date": first, "until_date": last}


def _days_of(rule: dict) -> int:
    first, last = date.fromisoformat(rule["from_date"]), date.fromisoformat(rule["until_date"])
    weeks, rest = divmod((last - first).days + 1, 7)
    return weeks * len(rule["weekdays"]) + sum((first + timedelta(days=day)).isoweekday() in rule["weekdays"] for day in range(rest))


def occurrences(rule: dict) -> list[dict[str, str]]:
    """Each occurrence of a repeat's rule, by expand_time_rule; its days are counted first, so a rule of more than
    REPEAT_LIMIT days is refused without being expanded."""
    if validate("common/local_time_rule", rule):
        raise Refused("A repeat takes one weekday or more, a start before its end, and the dates it runs from and until, both included.")
    days = _days_of(rule)
    if days > REPEAT_LIMIT:
        raise Refused(f"The repeat falls on {days} days; one form makes at most {REPEAT_LIMIT} Items.")
    found = expand_time_rule(rule)
    if not found:
        raise Refused(f"No day of the repeat falls from {rule['from_date']} until {rule['until_date']}.")
    return found


def moved(rule: dict, occurrence: Mapping[str, str]) -> list[tuple[str, str]]:
    """The start and end of an occurrence that DISPLAY_ZONE's skipped hour moved off the rule's wall times."""
    found = []
    for wall, instant in ((rule["start"], occurrence["start"]), (rule["end"], occurrence["end"])):
        taken = minute(local(instant))
        if taken[11:] != wall:
            found.append((f"{taken[:11]}{wall}", taken))
    return found


EDITED = ("title", "body", *DATE_COLUMNS)
"""The columns the edit form draws; all_day is chosen by the page, as it changes what every date column holds (E13)."""
X_TEXT = frozenset(name for name, member in _document(ITEM_SCHEMA)["properties"].items() if member.get("x-text"))
"""The columns a patch compares by from_hash (E7)."""


def value_of(item: Mapping[str, object], key: str) -> object:
    fields = item.get("fields")
    return (fields.get(key.removeprefix(FIELDS)) if isinstance(fields, dict) else None) if key.startswith(FIELDS) else item.get(key)


def edited_keys(kind: str) -> list[str]:
    return [*EDITED, *form_fields(kind)]


def edit(kind: str, current: Mapping[str, object], all_day: bool, choices_of: Mapping[str, Sequence[tuple[str, str]]] | None = None) -> ItemForm:
    """The keys of an Item of kind holding the values current gives them. Made all day or timed, its date columns
    hold nothing, so each is typed again (E13)."""
    switching = all_day != (current.get("all_day") is True)
    held = {key: None if switching and key in DATE_COLUMNS else value_of(current, key) for key in edited_keys(kind)}
    return ItemForm(kind, held, all_day, choices_of or {})


def clearable(kind: str, item: Mapping[str, object], key: str) -> bool:
    """Whether the edit form offers to clear key: an optional column or field the Item has."""
    required = key == "title" or key.startswith(FIELDS) and key.removeprefix(FIELDS) in required_fields(kind)
    return not required and value_of(item, key) is not None


def _local_day(value: object) -> date | None:
    if not isinstance(value, dict) or not isinstance(value.get("date"), str):
        return None
    try:
        return date.fromisoformat(value["date"])
    except ValueError:
        return None


def _instant(moment: datetime) -> str:
    return f"{moment.astimezone(UTC).replace(tzinfo=None).isoformat(timespec='milliseconds')}Z"


def late_reminders(item: Mapping[str, object]) -> list[str]:
    """The reminders of an Item after its due time: after the instant, or for an all-day due date (a local_date, that day
    included) from 00:00 of the next day in DISPLAY_ZONE (orchestrator decision 2026-12-05). Text order is time order for
    instants as the contract writes them."""
    due, reminders = item.get("due_at"), value_of(item, "fields.reminders")
    if not isinstance(reminders, list):
        return []
    if isinstance(due, str):
        return [moment for moment in reminders if isinstance(moment, str) and moment > due]
    day = _local_day(due)
    try:
        bound = _instant(datetime.combine(day + timedelta(days=1), time(), DISPLAY_ZONE)) if day is not None else None
    except OverflowError:
        bound = None
    return [moment for moment in reminders if isinstance(moment, str) and moment >= bound] if bound is not None else []


def late_line(item: Mapping[str, object]) -> str:
    """A warning of the reminders after the due time, or nothing."""
    late = late_reminders(item)
    if not late:
        return ""
    return (f'<p class="warning">{len(late)} reminder{"s come" if len(late) > 1 else " comes"} after the due time: '
            f"{escape(', '.join(map(in_display_zone, late)))}.</p>")


def _moment(instant: str) -> datetime:
    return datetime.strptime(instant, "%Y-%m-%dT%H:%M:%S.%fZ")


def _days_later(moment: str, days: int) -> str:
    """moment as many days later on DISPLAY_ZONE's wall clock; a wall time it skipped is read as typed_instant reads it."""
    wall = local(moment)
    if wall is None:
        raise ValueError(moment)
    return _instant((wall.replace(tzinfo=None) + timedelta(days=days)).replace(tzinfo=DISPLAY_ZONE))


def moved_with(reminders: object, due_from: object, due_to: object) -> list[str] | None:
    """reminders moved by as much as the due time moves (#10 decision 1): an instant by its length, an all-day date by
    its days on DISPLAY_ZONE's wall clock (orchestrator decision 2026-12-05). Two the wall clock makes one are kept
    once, where the first was, so the result stays reminders (#117). None when a move from one to the other has no
    length, or a reminder would leave the years an instant holds."""
    if not isinstance(reminders, list) or not reminders:
        return None
    try:
        if isinstance(due_from, str) and isinstance(due_to, str):
            by = _moment(due_to) - _moment(due_from)
            return [f"{(_moment(moment) + by).isoformat(timespec='milliseconds')}Z" for moment in reminders]
        first, last = _local_day(due_from), _local_day(due_to)
        if first is None or last is None:
            return None
        return list(dict.fromkeys(_days_later(moment, (last - first).days) for moment in reminders))
    except (ValueError, OverflowError, TypeError):
        return None


def prefill(proposed: Mapping[str, object], kind: str, all_day: bool) -> dict[str, object]:
    """What a create_item proposes, for a new Item of another kind (#9 decision 4): its columns, its dates only while
    all_day is as it proposes, and the fields kind has."""
    same_dates = (proposed.get("all_day") is True) == all_day
    columns = {key: proposed.get(key) for key in COLUMNS if key != "all_day" and (same_dates or key not in DATE_COLUMNS)}
    fields = proposed.get("fields") if isinstance(proposed.get("fields"), dict) else {}
    return columns | {key: fields[name] for key in form_fields(kind) if (name := key.removeprefix(FIELDS)) in fields}
