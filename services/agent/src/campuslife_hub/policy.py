"""The cloud_policy of what a provider call sends (D8, #8 decision 8), computed here and nowhere else.

A call names its inputs as entity refs: blob:<sha256>, attachment:<id>, artifact:<id> or capture:<id>. Each is traced
back to where a policy is kept, at the call, so a policy made stricter stops the next call:
- an Attachment holds its own, made no looser by a stricter one an open ConflictRecord submitted (#18 decision 11);
- a Blob takes those of the Attachments that hold it, and when it is an Artifact's content, that Artifact's;
- an Artifact takes those of its inputs (D8's derived rule); a web_snapshot reads no Blob and takes its Capture's;
- a Capture takes its Attachments' and its own value, the user's (#187 decision 2); a link Capture without an Attachment
  takes D8's resolution: its own value, else the default of the courses it is about, else GLOBAL_DEFAULT_CLOUD_POLICY
  (#63, #187 decision 1). A stricter value an open ConflictRecord of the Capture submitted counts as for an Attachment.
The effective policy is the strictest of everything reached. No input, or an input that reaches no policy, is a
ValueError: the closed side. traced also names the Blobs and Captures reached, which a send records it went out of
(#8 decision 30), so judging a send and recording it read the one trace.
"""

from __future__ import annotations

import json
from collections.abc import Iterable
from dataclasses import dataclass

from campuslife_contracts import effective_cloud_policy

from . import store
from .artifacts import WEB_SNAPSHOT
from .conflict_records import submitted_cloud_policies
from .db import Snapshot, Tx
from .store import Entity, EntityRef

GLOBAL_DEFAULT_CLOUD_POLICY = "local_only"
"""D8: what a new Attachment gets when neither the client nor a linked course names one."""
TRACED = frozenset({"blob", Entity.ATTACHMENT.value, Entity.ARTIFACT.value, Entity.CAPTURE.value})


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


def course_default_policy(snap: Tx | Snapshot, links: Iterable[str]) -> str | None:
    """default_cloud_policy of the courses the links reach, the strictest when they differ (D8)."""
    defaults = [course["fields"]["default_cloud_policy"] for course in _courses(snap, links) if "default_cloud_policy" in course["fields"]]
    return effective_cloud_policy(defaults) if defaults else None


class _Reached:
    """What a call's inputs trace back to: the Attachments, the Captures reached themselves (through a capture: input or
    a snapshot), and which of those hold no Attachment."""

    def __init__(self) -> None:
        self.attachments: dict[str, dict] = {}
        self.captures: dict[str, dict] = {}
        self.bare_captures: set[str] = set()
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
        raise ValueError(f"{ref!r} names nothing a provider call can send: use blob:, attachment:, artifact: or capture:")
    if kind == "blob":
        holders = _rows(runner, "SELECT data FROM attachments WHERE blob_sha256 = ?", identifier)
        made = _rows(runner, "SELECT data FROM artifacts WHERE content_blob = ?", identifier)
        for attachment in holders:
            reached.attachments[attachment["id"]] = attachment
        return bool(holders or made) and all([_trace(runner, f"{Entity.ARTIFACT}:{artifact['id']}", reached) for artifact in made])
    entity = Entity(kind)
    data = store.get(runner, EntityRef(entity, identifier))
    if data is None:
        return False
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


def _reach(runner: Tx | Snapshot, inputs: Iterable[str]) -> _Reached:
    inputs = list(inputs)
    if not inputs:
        raise ValueError("a provider call has at least one input")
    reached = _Reached()
    for ref in inputs:
        if not _trace(runner, ref, reached):
            raise ValueError(f"{ref} reaches no cloud_policy the Hub holds")
    return reached


@dataclass(frozen=True)
class Traced:
    """What a call's inputs trace back to, read once: the effective policy, and what a send of them reaches (#8 decision
    30), the Blobs and the Captures. The gateway judges a send by the one and records it by the other, so what was sent
    is what was judged."""

    policy: str
    blobs: frozenset[str]
    """Every Blob on the way: a blob: input, the Blobs an Artifact was made of, those of an Attachment or a Capture."""
    captures: frozenset[str]


def traced(runner: Tx | Snapshot, inputs: Iterable[str]) -> Traced:
    """The strictest cloud_policy over everything the inputs trace back to, read now, with the Blobs and Captures reached."""
    reached = _reach(runner, inputs)
    blobs = {ref.removeprefix("blob:") for ref in reached.traced if ref.startswith("blob:")}
    blobs |= {attachment["blob_sha256"] for attachment in reached.attachments.values()}
    captures = {attachment["capture_id"] for attachment in reached.attachments.values()} | reached.bare_captures
    return Traced(_strictest(runner, reached), frozenset(blobs), frozenset(captures))


def effective_policy(runner: Tx | Snapshot, inputs: Iterable[str]) -> str:
    """The strictest cloud_policy over everything the inputs trace back to, read now."""
    return traced(runner, inputs).policy


def default_policies(runner: Tx | Snapshot, capture_ids: Iterable[str]) -> dict[str, str]:
    """What each link Capture takes without a value of its own (D8): the default of the courses it is about, else
    GLOBAL_DEFAULT_CLOUD_POLICY. One query of the Relations however many there are (the Captures page asks for a page
    of them)."""
    sources = {f"{Entity.CAPTURE}:{capture_id}": capture_id for capture_id in capture_ids}
    about: dict[str, list[str]] = {capture_id: [] for capture_id in sources.values()}
    for source, target in runner.execute(
        "SELECT json_extract(data, '$.from'), json_extract(data, '$.to') FROM relations WHERE json_extract(data, '$.type') = 'about'"
        " AND json_extract(data, '$.from') IN (SELECT value FROM json_each(?))",
        (json.dumps(sorted(sources)),),
    ):
        about[sources[source]].append(target)
    return {capture_id: course_default_policy(runner, links) or GLOBAL_DEFAULT_CLOUD_POLICY for capture_id, links in about.items()}


def default_policy(runner: Tx | Snapshot, capture_id: str) -> str:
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
    for submitted in submitted_cloud_policies(runner, holder):
        if submitted is not None:
            asked.append(submitted)
        elif holder.entity is Entity.CAPTURE and not _holds_files(runner, holder.id):
            asked.append(default_policy(runner, holder.id))
    return effective_cloud_policy(asked) if asked else None


def _strictest(runner: Tx | Snapshot, reached: _Reached) -> str:
    """min over every Attachment reached and every Capture reached or holding one of them (#187 decision 2): a Capture
    with files adds its own value, a link without one its default."""
    policies = []
    captures = dict(reached.captures)
    for attachment_id, attachment in reached.attachments.items():
        policies.append(attachment["cloud_policy"])
        policies.append(asked_cloud_policy(runner, EntityRef(Entity.ATTACHMENT, attachment_id)))
        if attachment["capture_id"] not in captures:
            captures[attachment["capture_id"]] = store.get(runner, EntityRef(Entity.CAPTURE, attachment["capture_id"]))
    for capture_id, capture in captures.items():
        own = capture.get("cloud_policy")
        if own is None and capture_id in reached.bare_captures:
            own = default_policy(runner, capture_id)
        policies.append(own)
        policies.append(asked_cloud_policy(runner, EntityRef(Entity.CAPTURE, capture_id)))
    return effective_cloud_policy([each for each in policies if each is not None])


def courses_of(runner: Tx | Snapshot, inputs: Iterable[str]) -> list[dict]:
    """The course Items the inputs' Attachments and Captures are about, directly or through a lecture_session (D8's
    per-course confirm_each_send is read from them)."""
    reached = _reach(runner, inputs)
    captures = {attachment["capture_id"] for attachment in reached.attachments.values()} | reached.bare_captures
    sources = sorted({f"{Entity.ATTACHMENT}:{attachment_id}" for attachment_id in reached.attachments} | {f"{Entity.CAPTURE}:{capture_id}" for capture_id in captures})
    return _courses(runner, [link for source in sources for link in _about(runner, source)])
