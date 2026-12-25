"""The cloud_policy of what a provider call sends (D8, #8 decision 8), computed here and nowhere else.

A call names its inputs as entity refs: blob:<sha256>, attachment:<id>, artifact:<id>, capture:<id>, or item:<id> of a
course or a lecture_session whose name the call sends (#228 decision 3). Each is traced back to where a policy is kept,
at the call, so a policy made stricter stops the next call:
- an Attachment holds its own, made no looser by a stricter one an open ConflictRecord submitted (#18 decision 11);
- a Blob takes those of the Attachments that hold it, and when it is an Artifact's content, that Artifact's;
- the strokes and the drawing of a layer, of any revision and of one a layer.resolve removed too, take those of the PDF it
  is on. A PDF only handwriting names is blocked (#17 decision 14): an app brought it back after a restore, and how
  private its Capture was is not known. Where the user accepted a carry of handwriting onto that PDF, whatever is written
  on it takes those of the PDF it came from too, and so on back (#17 decision 17). A purge of one leaves on the carry what
  it gave then (of_ink_on), which holds even once the PDF is back;
- an Artifact takes those of its inputs (D8's derived rule); a web_snapshot reads no Blob and takes its Capture's;
- a Capture takes its Attachments' and its own value, the user's (#187 decision 2); a link Capture without an Attachment
  takes D8's resolution: its own value, else the default of the courses it is about, else GLOBAL_DEFAULT_CLOUD_POLICY
  (#63, #187 decision 1). A stricter value an open ConflictRecord of the Capture submitted counts as for an Attachment;
- a course takes its default, else GLOBAL_DEFAULT_CLOUD_POLICY, and a lecture_session that of the course it is in now.
  Wherever a course's default is read here, a stricter one
  an open ConflictRecord of the course asks for counts (course_default, #228 decision 2).
The effective policy is the strictest of everything reached. No input is a ValueError and an input that reaches no
policy is Untraced, one too: the closed side. traced also names the Blobs a send of the inputs counts for (#8 decision 30):
those on the way, but not a PDF that only its handwriting or a carry led to, as nothing of the page goes with the strokes (#17
decision 16). held_stricter says, in one place for every page that lets a policy go, what still holds a Blob back (#195
decision 2).
"""

from __future__ import annotations

import enum
import json
from collections.abc import Iterable, Mapping
from dataclasses import dataclass

from campuslife_contracts import effective_cloud_policy
from campuslife_contracts.policy import CLOUD_POLICIES

from . import handwriting, store
from .artifacts import WEB_SNAPSHOT
from .conflict_records import submitted
from .db import Snapshot, Tx
from .store import Entity, EntityRef

GLOBAL_DEFAULT_CLOUD_POLICY = "local_only"
"""D8: what a new Attachment gets when neither the client nor a linked course names one."""
COURSE_DEFAULT = "fields.default_cloud_policy"
"""What a Mutation, and so a ConflictRecord, calls a course's default."""
TRACED = frozenset({"blob", Entity.ATTACHMENT.value, Entity.ARTIFACT.value, Entity.CAPTURE.value, Entity.ITEM.value})


class Untraced(ValueError):
    """An input reaches no cloud_policy the Hub holds, as one a purge took does."""


def _linked_item(snap: Tx | Snapshot, entity_ref: str) -> dict | None:
    entity, _, identifier = entity_ref.partition(":")
    return store.get(snap, EntityRef(Entity(entity), identifier)) if entity == Entity.ITEM else None


def _course_of(snap: Tx | Snapshot, item: dict | None) -> dict | None:
    if item is not None and item.get("kind") == "lecture_session":
        return store.get(snap, EntityRef(Entity.ITEM, item["fields"]["course_id"]))
    return item if item is not None and item.get("kind") == "course" else None


def _courses(snap: Tx | Snapshot, links: Iterable[str]) -> list[dict]:
    """The course Items the links reach, directly or through a lecture_session, each once."""
    found = {}
    for link in links:
        course = _course_of(snap, _linked_item(snap, link))
        if course is not None:
            found.setdefault(course["id"], course)
    return list(found.values())


def _stricter(policy: str, to: str) -> bool:
    return CLOUD_POLICIES.index(policy) < CLOUD_POLICIES.index(to)


@dataclass(frozen=True)
class Default:
    """The cloud_policy something takes with no value of its own."""

    policy: str
    """What applies now: stored, or the stricter one an open ConflictRecord of a course asks for."""
    stored: str
    """What the defaults the courses hold give, whatever their open records ask for: what is left once those are
    settled as the Hub has it."""

    @property
    def by_conflict(self) -> bool:
        return _stricter(self.policy, self.stored)

    def only_by_conflict(self, to: str) -> bool:
        """Whether an open record alone keeps it stricter than to: the stored defaults would not."""
        return _stricter(self.policy, to) and not _stricter(self.stored, to)


UNSET = Default(GLOBAL_DEFAULT_CLOUD_POLICY, GLOBAL_DEFAULT_CLOUD_POLICY)
"""What applies where no course names a default."""


def _asked_defaults(snap: Tx | Snapshot, courses: Iterable[dict]) -> dict[str, list[str]]:
    """What the open records of the courses ask each one's default to be, by course, in one query: those looser than it
    is left out, and a record that removes it asking for GLOBAL_DEFAULT_CLOUD_POLICY (#228 decision 2)."""
    now = {f"{Entity.ITEM}:{course['id']}": course["fields"].get("default_cloud_policy", GLOBAL_DEFAULT_CLOUD_POLICY) for course in courses}
    asked = submitted(snap, now, COURSE_DEFAULT)
    return {
        ref.removeprefix(f"{Entity.ITEM}:"): [value for each in values if not _stricter(now[ref], value := each or GLOBAL_DEFAULT_CLOUD_POLICY)]
        for ref, values in asked.items()
    }


def _default_of(courses: Iterable[dict], asked: Mapping[str, list[str]]) -> Default | None:
    """The strictest default of the courses, with what their open records ask for (_asked_defaults); None when none
    names one."""
    courses = list(courses)
    stored = [course["fields"]["default_cloud_policy"] for course in courses if "default_cloud_policy" in course["fields"]]
    borrowed = [value for course in courses for value in asked.get(course["id"], ())]
    if not stored and not borrowed:
        return None
    return Default(effective_cloud_policy([*stored, *borrowed]), effective_cloud_policy(stored) if stored else GLOBAL_DEFAULT_CLOUD_POLICY)


def _linked_default(snap: Tx | Snapshot, links: Iterable[str]) -> Default | None:
    courses = _courses(snap, links)
    return _default_of(courses, _asked_defaults(snap, courses))


def course_default(snap: Tx | Snapshot, links: Iterable[str]) -> Default:
    """What something new about the links alone takes with no value of its own (D8)."""
    return _linked_default(snap, links) or UNSET


def course_default_policy(snap: Tx | Snapshot, links: Iterable[str]) -> str | None:
    """default_cloud_policy of the courses the links reach, the strictest when they differ (D8), made no looser by a
    stricter one an open ConflictRecord asks for; None when none names one."""
    default = _linked_default(snap, links)
    return None if default is None else default.policy


class _Reached:
    """What a call's inputs trace back to: the Attachments, the Captures reached themselves (through a capture: input or
    a snapshot), which of those hold no Attachment, the courses named, or whose lecture_session is, and whether a PDF
    only handwriting names was reached."""

    def __init__(self, *, under_ink: bool = True) -> None:
        self.under_ink = under_ink
        """Whether strokes lead on to the PDF they are on, as they do for the policy."""
        self.met_ink = False
        self.courses: set[str] = set()
        self.attachments: dict[str, dict] = {}
        self.captures: dict[str, dict] = {}
        self.bare_captures: set[str] = set()
        self.unkept_pdf = False
        self.left_by_purges: set[str] = set()
        """The policies purged PDFs left for the ink carried from them."""
        self.traced: dict[str, bool] = {}


def _rows(runner: Tx | Snapshot, sql: str, value: str) -> list[dict]:
    return [json.loads(data) for (data,) in runner.execute(sql, (value,))]


def _about(runner: Tx | Snapshot, entity_ref: str) -> list[str]:
    """What entity_ref is about: capture.commit makes a link's Relation from each Attachment, or from the Capture
    when it has none."""
    return [
        target for (target,) in runner.execute(
            "SELECT json_extract(data, '$.to') FROM relations WHERE json_extract(data, '$.from') = ? AND json_extract(data, '$.type') = 'about'",
            (entity_ref,),
        )
    ]


def _trace(runner: Tx | Snapshot, ref: str, reached: _Reached) -> bool:
    """Add what ref traces back to; whether every path from it ends where a policy is kept."""
    if ref not in reached.traced:
        reached.traced[ref] = True
        reached.traced[ref] = _trace_once(runner, ref, reached)
    return reached.traced[ref]


def _trace_once(runner: Tx | Snapshot, ref: str, reached: _Reached) -> bool:
    kind, _, identifier = ref.partition(":")
    if kind not in TRACED or not identifier:
        raise ValueError(f"{ref!r} names nothing a provider call can send: use blob:, attachment:, artifact:, capture: or item:")
    if kind == "blob":
        holders = _rows(runner, "SELECT data FROM attachments WHERE blob_sha256 = ?", identifier)
        made = _rows(runner, "SELECT data FROM artifacts WHERE content_blob = ?", identifier)
        for attachment in holders:
            reached.attachments[attachment["id"]] = attachment
        only_handwriting = not (holders or made) and bool(handwriting.pages_on(runner, [identifier]))
        reached.unkept_pdf |= only_handwriting
        onward = [f"{Entity.ARTIFACT}:{artifact['id']}" for artifact in made]
        under = sorted(handwriting.pdfs_under(runner, identifier))
        reached.met_ink |= bool(under)
        if reached.under_ink:
            onward += [f"blob:{sha}" for sha in under]
            _trace_carried(runner, under, reached)
        return bool(holders or onward or only_handwriting) and all([_trace(runner, each, reached) for each in onward])
    entity = Entity(kind)
    data = store.get(runner, EntityRef(entity, identifier))
    if data is None:
        return False
    if entity is Entity.ITEM:
        if data["kind"] not in ("course", "lecture_session"):
            raise ValueError(f"{ref!r} is a {data['kind']}: of the Items only a course and its lecture_sessions have a policy a call is judged by")
        course = _course_of(runner, data)
        if course is not None:
            reached.courses.add(course["id"])
        return course is not None
    if entity is Entity.ATTACHMENT:
        reached.attachments[identifier] = data
        return True
    if entity is Entity.ARTIFACT:
        if data["artifact_type"] == WEB_SNAPSHOT:
            return _trace(runner, data["subject_ref"], reached)
        inputs = data.get("input_hashes", [])
        return bool(inputs) and all([_trace(runner, f"blob:{sha}", reached) for sha in inputs])
    reached.captures[identifier] = data
    attachments = _rows(runner, "SELECT data FROM attachments WHERE capture_id = ?", identifier)
    for attachment in attachments:
        reached.attachments[attachment["id"]] = attachment
    if not attachments:
        reached.bare_captures.add(identifier)
    return True


def _trace_carried(runner: Tx | Snapshot, pdfs: Iterable[str], reached: _Reached) -> None:
    """Add what the PDFs ink was carried from onto these trace back to, and what those purged since left. One that is gone
    without either leaves how private it was unknown."""
    for source, left in handwriting.carried_onto(runner, pdfs):
        if left is not None:
            reached.left_by_purges.add(left)
        if not _trace(runner, f"blob:{source}", reached) and left is None:
            reached.unkept_pdf = True


def _reach(runner: Tx | Snapshot, inputs: Iterable[str]) -> _Reached:
    inputs = list(inputs)
    if not inputs:
        raise ValueError("a provider call has at least one input")
    reached = _Reached()
    for ref in inputs:
        if not _trace(runner, ref, reached):
            raise Untraced(f"{ref} reaches no cloud_policy the Hub holds")
    return reached


@dataclass(frozen=True)
class Traced:
    """What a call's inputs trace back to, read together: the effective policy, by which the gateway judges a send, and what it
    records one by (#8 decision 30)."""

    policy: str
    went: frozenset[str]
    """Every Blob whose bytes, or what was made of them, are in a send of the inputs: a blob: input, the Blobs an Artifact was
    made of, those of an Attachment or a Capture."""
    captures: frozenset[str]


def traced(runner: Tx | Snapshot, inputs: Iterable[str]) -> Traced:
    """The strictest cloud_policy over everything the inputs trace back to, read now, with the Blobs and Captures reached."""
    inputs = list(inputs)
    reached = went = _reach(runner, inputs)
    if reached.met_ink:
        went = _Reached(under_ink=False)
        for ref in inputs:
            _trace(runner, ref, went)
    blobs = {ref.removeprefix("blob:") for ref in went.traced if ref.startswith("blob:")}
    blobs |= {attachment["blob_sha256"] for attachment in went.attachments.values()}
    captures = {attachment["capture_id"] for attachment in reached.attachments.values()} | reached.bare_captures
    return Traced(_strictest(runner, reached), frozenset(blobs), frozenset(captures))


def effective_policy(runner: Tx | Snapshot, inputs: Iterable[str]) -> str:
    """The strictest cloud_policy over everything the inputs trace back to, read now."""
    return traced(runner, inputs).policy


def of_ink_on(runner: Tx | Snapshot, pdf: str) -> str:
    """What the PDF gives the handwriting on it, and on every PDF that was carried to."""
    reached = _Reached()
    if not _trace(runner, f"blob:{pdf}", reached):
        reached.unkept_pdf = True
    _trace_carried(runner, [pdf], reached)
    return _strictest(runner, reached)


def default_policies(runner: Tx | Snapshot, capture_ids: Iterable[str]) -> dict[str, Default]:
    """What each link Capture takes without a value of its own (D8): the default of the courses it is about, else
    GLOBAL_DEFAULT_CLOUD_POLICY. One query of the Relations and one of the ConflictRecords however many there are (the
    Captures page asks for a page of them)."""
    sources = {f"{Entity.CAPTURE}:{capture_id}": capture_id for capture_id in capture_ids}
    about: dict[str, list[str]] = {capture_id: [] for capture_id in sources.values()}
    for source, target in runner.execute(
        "SELECT json_extract(data, '$.from'), json_extract(data, '$.to') FROM relations WHERE json_extract(data, '$.type') = 'about'"
        " AND json_extract(data, '$.from') IN (SELECT value FROM json_each(?))",
        (json.dumps(sorted(sources)),),
    ):
        about[sources[source]].append(target)
    courses = {capture_id: _courses(runner, links) for capture_id, links in about.items()}
    asked = _asked_defaults(runner, [course for linked in courses.values() for course in linked])
    return {capture_id: _default_of(linked, asked) or UNSET for capture_id, linked in courses.items()}


def default_policy(runner: Tx | Snapshot, capture_id: str) -> Default:
    """default_policies of one Capture."""
    return default_policies(runner, [capture_id])[capture_id]


def _holds_files(runner: Tx | Snapshot, capture_id: str) -> bool:
    return runner.execute("SELECT 1 FROM attachments WHERE capture_id = ? LIMIT 1", (capture_id,)).fetchone() is not None


def asked_cloud_policy(runner: Tx | Snapshot, holder: EntityRef) -> str | None:
    """The strictest cloud_policy the open records of the Attachment or Capture ask for, or None. While such a record
    is open the Hub's value may be looser than one the user asked for, so a provider call takes the minimum of the two
    (D8, D24 decision 11, #187 decision 3). A record that removed a link's value asks for the default it then takes; a
    Capture with files takes its policy from them, so there a removal asks for nothing stricter (#187 Fix 1)."""
    asked = []
    ref = f"{holder.entity.value}:{holder.id}"
    for value in submitted(runner, [ref], "cloud_policy").get(ref, ()):
        if value is not None:
            asked.append(value)
        elif holder.entity is Entity.CAPTURE and not _holds_files(runner, holder.id):
            asked.append(default_policy(runner, holder.id).policy)
    return effective_cloud_policy(asked) if asked else None


def _strictest(runner: Tx | Snapshot, reached: _Reached) -> str:
    """min over every Attachment reached and every Capture reached or holding one of them (#187 decision 2): a Capture
    with files adds its own value, a link without one its default; over every course named, its default;
    what purged PDFs left for the ink carried from them; and blocked for a PDF only handwriting names."""
    policies = [*reached.left_by_purges, *(["blocked"] if reached.unkept_pdf else [])]
    policies += [course_default(runner, [f"{Entity.ITEM}:{course_id}"]).policy for course_id in reached.courses]
    captures = dict(reached.captures)
    for attachment_id, attachment in reached.attachments.items():
        policies.append(attachment["cloud_policy"])
        policies.append(asked_cloud_policy(runner, EntityRef(Entity.ATTACHMENT, attachment_id)))
        if attachment["capture_id"] not in captures:
            captures[attachment["capture_id"]] = store.get(runner, EntityRef(Entity.CAPTURE, attachment["capture_id"]))
    for capture_id, capture in captures.items():
        own = capture.get("cloud_policy")
        if own is None and capture_id in reached.bare_captures:
            own = default_policy(runner, capture_id).policy
        policies.append(own)
        policies.append(asked_cloud_policy(runner, EntityRef(Entity.CAPTURE, capture_id)))
    return effective_cloud_policy([each for each in policies if each is not None])


def courses_of(runner: Tx | Snapshot, inputs: Iterable[str]) -> list[dict]:
    """The course Items the inputs name, or their Attachments and Captures are about, directly or through a
    lecture_session (D8's per-course confirm_each_send is read from them)."""
    reached = _reach(runner, inputs)
    captures = {attachment["capture_id"] for attachment in reached.attachments.values()} | reached.bare_captures
    sources = sorted({f"{Entity.ATTACHMENT}:{attachment_id}" for attachment_id in reached.attachments} | {f"{Entity.CAPTURE}:{capture_id}" for capture_id in captures})
    named = [f"{Entity.ITEM}:{course_id}" for course_id in sorted(reached.courses)]
    return _courses(runner, [*named, *(link for source in sources for link in _about(runner, source))])


class Holds(enum.StrEnum):
    """What holds a Blob stricter than a policy (held_stricter), as seen from one Capture."""

    CONFLICT = "conflict"
    FILE = "file"
    """One of the Capture's files that holds the Blob's bytes."""
    CAPTURE_FILE = "capture_file"
    """A file of the Capture the Blob is the page of: a page takes its Capture's files' policy (#187 decision 6)."""
    OWN_VALUE = "own_value"
    """The Capture's own cloud_policy (#187 decision 2)."""
    DEFAULT = "default"
    """The default a link Capture without a value of its own takes (D8)."""
    COURSE_CONFLICT = "course_conflict"
    """That default, as an open conflict over a course's asks for it (#228 decision 2)."""
    ANOTHER_CAPTURE = "another_capture"
    MADE_INTO = "made_into"
    """Nothing the Blob is kept by: what it was made into, or what it was made of."""


@dataclass(frozen=True)
class Stricter:
    holds: Holds
    policy: str | None
    """The stricter policy it holds; None for MADE_INTO."""
    with_files: bool = False
    """For OWN_VALUE, whether the Capture has files: then only the Mutation API sets its value."""

    @property
    def said(self) -> str:
        match self.holds:
            case Holds.CONFLICT:
                return f"an open conflict asks for {self.policy}; settle it on the Conflicts page"
            case Holds.FILE:
                return f"this file is still {self.policy}"
            case Holds.CAPTURE_FILE:
                return f"a file of this Capture is still {self.policy}"
            case Holds.OWN_VALUE:
                return f"this Capture's own cloud_policy is {self.policy}" + (" (set through the API)" if self.with_files else "")
            case Holds.DEFAULT:
                return f"this Capture takes {self.policy} by default"
            case Holds.COURSE_CONFLICT:
                return f"an open conflict asks for {self.policy} as a course's default; settle it on the Conflicts page"
            case Holds.ANOTHER_CAPTURE:
                return f"another Capture holds the same file as {self.policy}"
            case Holds.MADE_INTO:
                return "what it was made into is held stricter"


@dataclass(frozen=True)
class _Keeper:
    ref: EntityRef
    capture_id: str
    policy: str | None
    """What it keeps: a file's policy, a Capture's own value, a link's default; None for a Capture with files and no
    value of its own, which keeps only what its open records ask for."""
    holds: Holds
    """What it is to its own Capture."""
    with_files: bool = False
    default: Default | None = None
    """For DEFAULT, the default it takes, whose stored part is policy."""


def _keepers(runner: Tx | Snapshot, sha256: str) -> list[_Keeper]:
    """What keeps a policy over the Blob: the Attachments holding it, the files of the Captures it is a page of, and
    each of those Captures, with its own value or, for a link without files or a value, its default (D2, #187
    decisions 2 and 6)."""
    held = _rows(runner, "SELECT data FROM attachments WHERE blob_sha256 = ? ORDER BY rowid", sha256)
    found = [_Keeper(EntityRef(Entity.ATTACHMENT, each["id"]), each["capture_id"], each["cloud_policy"], Holds.FILE) for each in held]
    pages = [ref.id for (subject,) in runner.execute(
        "SELECT json_extract(data, '$.subject_ref') FROM artifacts WHERE content_blob = ? AND artifact_type = ? ORDER BY rowid", (sha256, WEB_SNAPSHOT))
        if (ref := EntityRef.parse(subject)) is not None and ref.entity is Entity.CAPTURE]
    for capture_id in dict.fromkeys(pages):
        found += [_Keeper(EntityRef(Entity.ATTACHMENT, each["id"]), capture_id, each["cloud_policy"], Holds.CAPTURE_FILE)
                  for each in _rows(runner, "SELECT data FROM attachments WHERE capture_id = ? ORDER BY rowid", capture_id)]
    for capture_id in dict.fromkeys([*(each["capture_id"] for each in held), *pages]):
        ref = EntityRef(Entity.CAPTURE, capture_id)
        capture = store.get(runner, ref)
        if capture is None:
            continue
        own, with_files = capture.get("cloud_policy"), _holds_files(runner, capture_id)
        if own is not None:
            found.append(_Keeper(ref, capture_id, own, Holds.OWN_VALUE, with_files))
        elif not with_files:
            default = default_policy(runner, capture_id)
            found.append(_Keeper(ref, capture_id, default.stored, Holds.DEFAULT, default=default))
        else:
            found.append(_Keeper(ref, capture_id, None, Holds.OWN_VALUE, with_files))
    return found


def held_stricter(runner: Tx | Snapshot, sha256: str, capture_id: str, to: str) -> Stricter:
    """Why the Blob is held stricter than `to`, read now and seen from the Capture capture_id: an open conflict that
    asks for a stricter policy (#18 decision 11), or for a stricter course default where the stored one would let a link
    go as far as `to` (#228 decision 2), else
    the first of its keepers stricter than `to` (this file, a file of this Capture, this Capture's own value or
    default, another Capture holding the same bytes), else what it was made into."""
    keepers = _keepers(runner, sha256)
    for keeper in keepers:
        asked = asked_cloud_policy(runner, keeper.ref)
        if asked is not None and _stricter(asked, to):
            return Stricter(Holds.CONFLICT, asked)
        if keeper.default is not None and keeper.default.only_by_conflict(to):
            return Stricter(Holds.COURSE_CONFLICT, keeper.default.policy)
    for keeper in keepers:
        if keeper.policy is not None and _stricter(keeper.policy, to):
            return Stricter(keeper.holds if keeper.capture_id == capture_id else Holds.ANOTHER_CAPTURE, keeper.policy, keeper.with_files)
    return Stricter(Holds.MADE_INTO, None)
