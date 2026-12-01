"""What search results belong to, worked out from a database snapshot when a query runs (#11 decision 4).

The index holds sources (`item:<id>`, `attachment:<id>`, `blob:<sha256>`) and nothing of courses, terms, tags or dates,
so a Relation that changes sends nothing back to the index. A filter is worked out at query time instead: `members`
gives the sources it lets through, and the query keeps to them.

Two things can be members. An Item, through its own columns and Relations. A holder of a Blob: an Attachment, or the
Capture a web_snapshot Artifact is about, as a link snapshot (#63) has no Attachment. A holder makes members of its
own file name (an Attachment's) and of the blocks extracted from its Blob. A holder is `about` what its own Relations
lead to, and a Capture also what those of its Attachments lead to: commit puts a Capture's links on its Attachments
when it has any (A5), so a shared link with a screenshot carries them on the screenshot. A filter lets a member through when every
rule it sets holds for that member, so a Blob two holders share belongs wherever one of its holders does (D2).

`RULES` holds every rule, each for an Item and for a holder:
- course: the course Item itself, an Item whose `fields.course_id` names it, and an Item or holder that is `about` the
  course or one of its lecture_sessions;
- term: the term Item, its courses (`fields.term_id`), and whatever belongs to one of them or is `about` the term;
- tag: an Item `tagged` with the Tag, and a holder `about` such an Item (one step);
- kind: an Item of that kind, or with FILE_KIND, every holder;
- dates: an Item whose starts_at, due_at or lecture date, or a holder whose taking (the Attachment's captured_at, else
  its Capture's created_at), falls in the range, each counted as a local date in DISPLAY_ZONE (D11).

`live` is the result filter: what the index found but the database no longer holds (an Item in the trash, a Capture
gone, a Blob nothing holds any more) is not shown, whether or not the follower has caught up with it.
"""

from __future__ import annotations

import json
from collections.abc import Callable, Iterable
from dataclasses import dataclass, field, fields
from datetime import date

from ..clock import display_day
from ..db import Snapshot, Tx
from ..store import Entity, EntityRef

SNAPSHOT_ARTIFACT_TYPE = "web_snapshot"
FILE_KIND = "file"
"""The kind a filter gives for files, beside the Item kinds: whatever holders make members."""


def _holders_sql(of_one_blob: bool) -> str:
    """Every holder whose Capture the database holds, as (ref, Blob, when it was taken, its Capture's id): of the Blob
    bound to both parameters, or of every Blob."""
    attachment_blob, snapshot_blob = ("attachments.blob_sha256 = ?", "artifacts.content_blob = ?") if of_one_blob else ("1", "1")
    return (
        "SELECT 'attachment:' || attachments.id, attachments.blob_sha256,"
        " coalesce(json_extract(attachments.data, '$.captured_at'), json_extract(captures.data, '$.created_at')), captures.id"
        f" FROM attachments JOIN captures ON captures.id = attachments.capture_id WHERE {attachment_blob}"
        " UNION ALL SELECT 'capture:' || captures.id, artifacts.content_blob, json_extract(captures.data, '$.created_at'), captures.id"
        " FROM artifacts JOIN captures ON 'capture:' || captures.id = json_extract(artifacts.data, '$.subject_ref')"
        f" WHERE artifacts.artifact_type = '{SNAPSHOT_ARTIFACT_TYPE}' AND {snapshot_blob}"
    )


_HOLDERS_OF_ONE, _HOLDERS_OF_ALL = _holders_sql(True), _holders_sql(False)


def _holder_rows(runner: Tx | Snapshot, sha256: str) -> list[tuple[str, str, str, str]]:
    return runner.execute(_HOLDERS_OF_ONE, (sha256, sha256)).fetchall()


def holders(runner: Tx | Snapshot, sha256: str) -> set[EntityRef]:
    """What holds the Blob, through which the blocks extracted from it belong to a course or tag: every Attachment
    naming it, and the Capture a web_snapshot Artifact holding it is about; of either, only those whose Capture the
    database holds."""
    return {ref for (name, *_) in _holder_rows(runner, sha256) if (ref := EntityRef.parse(name)) is not None}


@dataclass(frozen=True)
class DateRange:
    """Local dates from first to last, both included; an end left None is open."""

    first: date | None = None
    last: date | None = None

    def __post_init__(self) -> None:
        if self.first is not None and self.last is not None and self.first > self.last:
            raise ValueError(f"a date range from {self.first} cannot end on {self.last}")

    def holds(self, day: date) -> bool:
        return (self.first is None or self.first <= day) and (self.last is None or day <= self.last)


@dataclass(frozen=True)
class Filter:
    """What a search is narrowed to; a member left None does not narrow it."""

    course: str | None = None
    """A course Item's id."""
    term: str | None = None
    """A term Item's id."""
    tag: str | None = None
    """A Tag's id."""
    kind: str | None = None
    """An Item kind, or FILE_KIND."""
    dates: DateRange | None = None

    @property
    def narrows(self) -> bool:
        return any(getattr(self, member.name) is not None for member in fields(self))


@dataclass(frozen=True)
class _Item:
    ref: str
    id: str
    kind: str
    fields: dict
    days: frozenset[date]


@dataclass(frozen=True)
class _Holder:
    ref: str
    sources: tuple[str, ...]
    """The sources it makes members: an Attachment's file name, and the Blob."""
    day: date | None
    ends: frozenset[str]
    """The refs whose `about` Relations say what it is about: its own, and a Capture's Attachments'."""


@dataclass
class _Graph:
    """What the rules read, from one snapshot."""

    items: list[_Item]
    holders: list[_Holder]
    about: dict[str, set[str]] = field(default_factory=dict)
    """From an end to what it is about."""
    tagged: dict[str, set[str]] = field(default_factory=dict)
    """From a Tag's ref to the refs of the Items tagged with it."""


def _day(value: object) -> date | None:
    """The local date a date column holds: a local_date's own date, or the day an instant falls on in DISPLAY_ZONE."""
    if isinstance(value, dict):
        try:
            return date.fromisoformat(value["date"])
        except (KeyError, TypeError, ValueError):
            return None
    return display_day(value) if isinstance(value, str) else None


def _item(data: dict) -> _Item:
    own = data.get("fields") or {}
    dated = (data.get("starts_at"), data.get("due_at"), own.get("date") if data["kind"] == "lecture_session" else None)
    return _Item(f"item:{data['id']}", data["id"], data["kind"], own, frozenset(day for value in dated if (day := _day(value)) is not None))


def _holders(rows: Iterable[tuple[str, str, str | None, str]]) -> list[_Holder]:
    rows = list(rows)
    files_of: dict[str, set[str]] = {}
    for name, _, _, capture_id in rows:
        if name.startswith(f"{Entity.ATTACHMENT}:"):
            files_of.setdefault(capture_id, set()).add(name)
    made = []
    for name, sha256, taken, capture_id in rows:
        is_file = name.startswith(f"{Entity.ATTACHMENT}:")
        own = (name,) if is_file else ()
        ends = frozenset({name}) if is_file else frozenset({name, *files_of.get(capture_id, ())})
        made.append(_Holder(name, (*own, f"blob:{sha256}"), _day(taken), ends))
    return made


def _graph(snap: Snapshot) -> _Graph:
    graph = _Graph(
        [_item(json.loads(data)) for (data,) in snap.execute("SELECT data FROM items")],
        _holders(snap.execute(_HOLDERS_OF_ALL)),
    )
    ends = snap.execute("SELECT json_extract(data, '$.from'), json_extract(data, '$.type'), json_extract(data, '$.to') FROM relations")
    for source, kind, target in ends:
        if kind == "about":
            graph.about.setdefault(source, set()).add(target)
        elif kind == "tagged":
            graph.tagged.setdefault(target, set()).add(source)
    return graph


@dataclass(frozen=True)
class _Rule:
    """Whether an Item belongs, and whether a holder does."""

    item: Callable[[_Item], bool]
    holder: Callable[[_Holder], bool]


def _reaches(graph: _Graph, ends: Iterable[str], targets: set[str]) -> bool:
    """Whether one of ends is about one of targets."""
    return any(not graph.about.get(end, set()).isdisjoint(targets) for end in ends)


def _within(graph: _Graph, own: set[str], courses: set[str], about: set[str]) -> _Rule:
    """The Items whose id is in own, those naming one of courses, and the Items and holders about one of about or of
    the lecture_sessions of courses."""
    sessions = {item.ref for item in graph.items if item.kind == "lecture_session" and item.fields.get("course_id") in courses}
    targets = about | {f"item:{course}" for course in courses} | sessions
    return _Rule(
        lambda item: item.id in own or item.fields.get("course_id") in courses or _reaches(graph, {item.ref}, targets),
        lambda holder: _reaches(graph, holder.ends, targets),
    )


def _course(graph: _Graph, course: str) -> _Rule:
    return _within(graph, {course}, {course}, set())


def _term(graph: _Graph, term: str) -> _Rule:
    courses = {item.id for item in graph.items if item.kind == "course" and item.fields.get("term_id") == term}
    return _within(graph, {term, *courses}, courses, {f"item:{term}"})


def _tag(graph: _Graph, tag: str) -> _Rule:
    tagged = graph.tagged.get(f"tag:{tag}", set())
    return _Rule(lambda item: item.ref in tagged, lambda holder: _reaches(graph, holder.ends, tagged))


def _kind(graph: _Graph, kind: str) -> _Rule:
    return _Rule(lambda item: item.kind == kind, lambda holder: kind == FILE_KIND)


def _dates(graph: _Graph, dates: DateRange) -> _Rule:
    return _Rule(lambda item: any(map(dates.holds, item.days)), lambda holder: holder.day is not None and dates.holds(holder.day))


RULES: dict[str, Callable[[_Graph, object], _Rule]] = {"course": _course, "term": _term, "tag": _tag, "kind": _kind, "dates": _dates}
"""The rule of each member of Filter."""


def members(snap: Snapshot, filter: Filter) -> set[str]:
    """The sources filter lets through: those of every Item and every holder for which each rule it sets holds."""
    graph = _graph(snap)
    rules = [RULES[member.name](graph, value) for member in fields(filter) if (value := getattr(filter, member.name)) is not None]
    return {item.ref for item in graph.items if all(rule.item(item) for rule in rules)} | {
        source for holder in graph.holders if all(rule.holder(holder) for rule in rules) for source in holder.sources
    }


def live(snap: Snapshot, sources: Iterable[str]) -> set[str]:
    """Of sources, those the database holds: an Item not in the trash, an Attachment whose Capture is there, and a Blob
    one of whose holders is."""
    kept = set()
    for source in set(sources):
        kind, _, identifier = source.partition(":")
        if kind == Entity.ITEM:
            there = snap.execute("SELECT 1 FROM items WHERE id = ? AND json_extract(data, '$.deleted_at') IS NULL", (identifier,)).fetchone()
        elif kind == Entity.ATTACHMENT:
            there = snap.execute("SELECT 1 FROM attachments JOIN captures ON captures.id = attachments.capture_id WHERE attachments.id = ?", (identifier,)).fetchone()
        else:
            there = _holder_rows(snap, identifier)
        if there:
            kept.add(source)
    return kept
