"""Immediate purge of one Blob (U2, E16, D2), for a deletion an instructor or participant asks for.

One transaction removes:
- every Attachment of the Blob;
- the Artifacts holding it or made from it, and from those in turn (an input Artifact counts by its
  content Blob, artifact.input_hashes), and the Suggestions they proposed;
- the content Blobs of those Artifacts that nothing it keeps still names; an Artifact made from bytes a
  kept row still names stays, since those bytes stay;
- the handwriting on every PDF among those Blobs, a purged document's renditions included: the layers, every revision of
  them and those a layer.resolve removed (#17 decision 5). Their ids are remembered, so no late save brings them back.
  Handwriting carried from one of them to another edition stays, and so does the policy it had by it (#17 decision 17);
- every device's open upload of those Blobs, so none that is under way brings one back. An app that still has the file to
  send opens a new one, and then the Blob is back;
- every Relation with an end at what it removes;
- the Notes and flashcards written from what goes that the user chose to remove with them, a flashcard with its recalls.
What an Item was written from is read off its fields by sources_of: the Artifact it is a fork of (D9), the Artifacts a
saved answer was sent (#226), and the files and recordings its refs cite, which alone find an answer saved before its
inputs were kept. An Item it does not remove stays, marked with evidence_purged_at, and so does one created later from
an Artifact it removed. What the removed Artifacts were made of goes into the journal (PurgeTarget.made_of), so a purge
of another of their sources reaches the same Items once the Artifacts are gone (#226). Jobs still to run on what it removes end cancelled, and so do a Capture's fetches once
its web snapshot goes; that Capture's page is not fetched again (#63). A job awaiting the user's approval whose input
Blob goes is released, which ends it, and owes its end hooks to the next runner's pass (#189). What the user approved for a provider send
of those jobs goes too (#8 decision 9): the same bytes imported again make the same job_key, and a send of them is
asked about anew. Each removed row leaves its tombstone (E5).

The purge's journal row commits with those deletions. What lives outside the database goes after the
commit: each registered hook drops what it keeps (an index, #9; the work directories of the jobs on what
went), and the Blob files and the chunks of the ended uploads are removed. A purge a crash, a failing hook or a file
in use left unfinished is finished again when the Hub opens and at each maintenance.
"""

from __future__ import annotations

import asyncio
import json
import logging
import uuid
from collections.abc import Callable, Collection, Iterable, Iterator, Mapping, Sequence
from dataclasses import dataclass, field, fields, replace
from typing import Literal

from campuslife_contracts import effective_cloud_policy
from campuslife_contracts.timeline import segment_starts

from . import conflict_records, handwriting, jobs, policy, recalls, store
from .artifacts import WEB_SNAPSHOT
from .blobs import BLOB_REFERENCES, BlobStore, KeptLeftover, end_uploads_of, has_blob
from .clock import now_instant
from .db import Database, Snapshot, Tx
from .ingest import INGEST
from .jobs import JobState
from .store import Entity, EntityRef

log = logging.getLogger(__name__)

WAL_KEPT_REASON = "the write-ahead log could not be emptied (another connection is reading)"
AUDIO_SEGMENT = "audio_segment"
"""The Attachment role of a part of a recording, which refs cite as a place on its Capture."""
UNFINISHED_JOBS = (JobState.PENDING.value, JobState.RETRY_WAIT.value, JobState.RUNNING.value)


class PurgeRefused(Exception):
    pass


@dataclass(frozen=True)
class PurgeTarget:
    """What one purge removed: the Blobs whose files go, and the ids of the rows that went."""

    blobs: tuple[str, ...] = ()
    attachments: tuple[str, ...] = ()
    artifacts: tuple[str, ...] = ()
    suggestions: tuple[str, ...] = ()
    relations: tuple[str, ...] = ()
    items: tuple[str, ...] = ()
    recalls: tuple[str, ...] = ()
    snapshots_of: tuple[str, ...] = ()
    """The Captures whose web snapshot went: their pages are not fetched again (D2, U2; #63)."""
    made_of: tuple[str, ...] = ()
    """`<Artifact id> <sha256>`, for each Artifact this purge took or an earlier one did that was made, over any number of
    steps, from the purged Blob: that Blob, and those the Hub still held after the purge that it was made of too. Ids and
    hashes, no text (#226)."""
    content_left: tuple[str, ...] = ()
    """`<Artifact id> <sha256>`, for each Artifact this purge took whose content Blob stays, as when another Artifact has the
    same content: the next purge that takes that Blob traces it to what this Artifact was made of too (#218)."""
    jobs: tuple[str, ...] = ()
    """The jobs on what went that were not running, but an ingest it leaves to run: what they kept in their work
    directories goes (U2, S15). A running job's goes once its runner stops it (JobRunner.cancel)."""
    layers: tuple[str, ...] = ()
    """The annotation layers that went, those a layer.resolve had removed included (#17)."""
    uploads: tuple[str, ...] = ()
    """The upload sessions that ended with the Blobs, whose chunks go."""
    captures: tuple[str, ...] = ()
    """The Captures whose rows went (purge_capture)."""

    def to_json(self) -> str:
        return json.dumps({member.name: list(getattr(self, member.name)) for member in fields(self)}, sort_keys=True)

    @classmethod
    def from_json(cls, text: str) -> PurgeTarget:
        data = json.loads(text)
        return cls(**{member.name: tuple(data.get(member.name, ())) for member in fields(cls)})


@dataclass(frozen=True)
class Sources:
    """What an Item's fields say its text was written from, each once, as `<entity>:<id>`."""

    inputs: tuple[str, ...]
    """artifact:<id>: the Artifact it is a fork of, and those a saved answer was sent, cited or not."""
    cited: tuple[str, ...]
    """blob:<sha256> or capture:<id>: the files and recordings its refs point to, of handwriting the PDF and the strokes."""


@dataclass(frozen=True)
class Share:
    """How many of an Item's sources a purge takes and purges before it took: of its inputs, or, when it touches none, of
    what it cites."""

    going: int
    gone: int
    total: int
    of_inputs: bool

    @property
    def of(self) -> str:
        return f"{'입력' if self.of_inputs else '인용한 파일과 녹음'} {self.total}개 가운데"


@dataclass(frozen=True)
class Dependent:
    """An Item written from what goes: a fork (D9), a card, or a saved answer."""

    id: str
    kind: str
    title: str
    deleted: bool
    share: Share


@dataclass(frozen=True)
class PurgePlan:
    """What purging `blob` removes, and the Items written from it, kept and marked unless the user chooses them."""

    blob: str
    target: PurgeTarget
    dependents: tuple[Dependent, ...]
    filenames: tuple[str, ...]
    found_by_citation_only: int
    """The Notes that cite evidence and name no input, whatever they cite: one written from what goes without citing it
    is not among the dependents."""
    handwritten_pages: int
    """The pages whose handwriting goes, erased and earlier strokes counted: 필기 N쪽 (#17 decision 5)."""
    carried_policy: str | None
    """The policy that stays on the handwriting of the other editions that what goes was carried to; None when there is none."""
    accepted_kept: int
    """The Items accepted from a Suggestion that goes or losing an evidence Relation, each once, that are no dependents: they
    stay unmarked (E16)."""


@dataclass(frozen=True)
class Finish:
    journal_id: str
    failed_hooks: tuple[str, ...] = ()
    kept: list[KeptLeftover] = field(default_factory=list)
    wal_kept: bool = False
    """The write-ahead log could not be emptied because a reader held it."""

    @property
    def finished(self) -> bool:
        return not self.failed_hooks and not self.kept and not self.wal_kept


@dataclass(frozen=True)
class Purged(Finish):
    target: PurgeTarget = PurgeTarget()
    marked: tuple[str, ...] = ()
    """The Items written from what went, kept and marked with evidence_purged_at."""
    cancelled: tuple[str, ...] = ()
    """The jobs it cancelled. One that was running goes on until its runner stops it (JobRunner.cancel)."""


Hook = Callable[[PurgeTarget], None]


class PurgeHooks:
    def __init__(self) -> None:
        self._hooks: dict[str, Hook] = {}

    def register(self, name: str, fn: Hook) -> None:
        """fn drops what it keeps outside the Hub database for the entities and Blobs of a target.

        It runs on a worker thread after the purge commits, and again after a crash or its own failure, so it
        accepts a target it has already seen."""
        if name in self._hooks:
            raise ValueError(f"a purge hook named {name} is registered already")
        self._hooks[name] = fn

    def items(self) -> list[tuple[str, Hook]]:
        return list(self._hooks.items())


def _listed(values: Iterable[str]) -> str:
    return json.dumps(sorted(values))


def _ids(runner: Tx | Snapshot, sql: str, params: Sequence[object] | dict[str, object]) -> set[str]:
    return {identifier for (identifier,) in runner.execute(sql, params)}


def _relations_at(runner: Tx | Snapshot, ends: Iterable[str]) -> set[str]:
    return _ids(
        runner,
        "SELECT id FROM relations WHERE json_extract(data, '$.from') IN (SELECT value FROM json_each(:ends))"
        " OR json_extract(data, '$.to') IN (SELECT value FROM json_each(:ends))",
        {"ends": _listed(ends)},
    )


@dataclass(frozen=True)
class _Doomed:
    artifacts: set[str]
    blobs: set[str]
    pages: set[handwriting.Page]
    """The pages all of whose handwriting goes."""
    layers: set[str]


def _doomed(runner: Tx | Snapshot, sha256: str, attachments: set[str]) -> _Doomed:
    """The Artifacts and the layers that go with sha256, and the Blobs that go. An Artifact goes when it holds a Blob that
    goes or was made from one, a layer when it is on one; a content Blob or a layer's strokes or drawing goes, with
    sha256, once no row the purge keeps names it. They grow together: a Blob a kept row names stays only until that row
    turns out to go as well. Where sha256 is itself strokes or a drawing, the whole page goes with it."""
    made: dict[str, str] = {}
    blobs: set[str] = set()
    pages = handwriting.pages_holding(runner, sha256)
    frontier = {sha256}
    while frontier:
        blobs |= frontier
        made.update(
            runner.execute(
                "SELECT id, content_blob FROM artifacts WHERE content_blob IN (SELECT value FROM json_each(:frontier))"
                " OR EXISTS (SELECT 1 FROM json_each(artifacts.data, '$.input_hashes') WHERE value IN (SELECT value FROM json_each(:frontier)))",
                {"frontier": _listed(frontier)},
            ).fetchall()
        )
        pages |= handwriting.pages_on(runner, frontier)
        layers = handwriting.layers_on(runner, pages)
        removed = {"attachments": attachments, "artifacts": set(made), "annotation_layer_revisions": layers}
        named = set(made.values()) | handwriting.payloads_of(runner, layers)
        frontier = {each for each in named - blobs if not _named_elsewhere(runner, each, removed)}
    return _Doomed(set(made), blobs, pages, layers)


def _named_elsewhere(runner: Tx | Snapshot, sha256: str, removed: dict[str, set[str]]) -> bool:
    """Whether a row the purge keeps names the Blob through BLOB_REFERENCES. A Relation does not keep it, nor does a
    layer keep the PDF it is on: both go with a Blob the purge removes."""
    return any(
        identifier not in removed.get(table, ())
        for table, column in BLOB_REFERENCES
        if table not in ("relations", "annotation_layers")
        for (identifier,) in runner.execute(f"SELECT id FROM {table} WHERE {column} = ?", (sha256,))
    )


def forks_of(runner: Tx | Snapshot, artifacts: Iterable[str]) -> list[dict]:
    """The Items forked from any of artifacts (D9), in the order they were written."""
    return [
        json.loads(data)
        for (data,) in runner.execute(
            "SELECT data FROM items WHERE json_extract(data, '$.fields.forked_from_artifact') IN (SELECT value FROM json_each(?)) ORDER BY rowid",
            (_listed(artifacts),),
        )
    ]


def input_artifacts(fields: Mapping) -> list[str]:
    """The ids of the Artifacts an Item's fields say it was written from, each once."""
    forked_from = fields.get("forked_from_artifact")
    return list(dict.fromkeys([*([forked_from] if forked_from else []), *fields.get("input_artifacts", ())]))


def sources_of(fields: Mapping) -> Sources:
    locators = [locator for ref in fields.get("refs", ()) for locator in ref["locators"]]
    cited = [
        f"{anchor}:{locator[member]}"
        for locator in locators for member, anchor in (("blob", "blob"), ("strokes", "blob"), ("capture", "capture")) if member in locator
    ]
    return Sources(tuple(f"artifact:{artifact}" for artifact in input_artifacts(fields)), tuple(dict.fromkeys(cited)))


def _rests_on(sources: Sources, goes: Collection[str]) -> bool:
    return any(source in goes for source in (*sources.inputs, *sources.cited))


def _share(sources: Sources, goes: Collection[str], gone: Collection[str]) -> Share:
    """What a purge of goes takes of sources, of which purges before it took gone; goes and gone may overlap, as a
    recording that loses another segment or an Artifact whose other source goes is in both."""
    of_inputs = any(source in goes for source in sources.inputs) or not any(source in goes for source in sources.cited)
    counted = sources.inputs if of_inputs else sources.cited
    return Share(sum(each in goes and each not in gone for each in counted), sum(each in gone for each in counted), len(counted), of_inputs)


def _written_items(runner: Tx | Snapshot) -> Iterator[tuple[dict, Sources]]:
    """Every Item whose fields name a source, in the order they were written, with its sources."""
    rows = runner.execute(
        "SELECT data FROM items WHERE coalesce(json_extract(data, '$.fields.forked_from_artifact'), json_extract(data, '$.fields.input_artifacts'),"
        " json_extract(data, '$.fields.refs')) IS NOT NULL ORDER BY rowid"
    )
    for (data,) in rows:
        item = json.loads(data)
        yield item, sources_of(item["fields"])


def _recording_is_whole(runner: Tx | Snapshot, capture_id: str) -> bool:
    """Whether the Hub holds every segment of a recording placed on its timeline."""
    capture = store.get(runner, EntityRef(Entity.CAPTURE, capture_id))
    (held,) = runner.execute(
        "SELECT count(*) FROM attachments WHERE capture_id = ? AND json_extract(data, '$.role') = ?", (capture_id, AUDIO_SEGMENT)
    ).fetchone()
    return capture is not None and "timeline" in capture and segment_starts(capture["timeline"], held) is not None


def _gone(runner: Tx | Snapshot, sources: Iterable[Sources]) -> set[str]:
    """What purges have taken of sources, read from the rows and tombstones left: an input whose Artifact is tombstoned,
    a file whose Blob is not held, a recording missing a segment."""
    inputs, cited = set(), set()
    for each in sources:
        inputs.update(each.inputs)
        cited.update(each.cited)
    tombstoned = _ids(
        runner, "SELECT id FROM sync_index WHERE entity = ? AND deleted AND id IN (SELECT value FROM json_each(?))",
        (Entity.ARTIFACT.value, _listed(each.removeprefix("artifact:") for each in inputs)),
    )

    def is_gone(source: str) -> bool:
        anchor, _, identifier = source.partition(":")
        return not (has_blob(runner, identifier) if anchor == "blob" else _recording_is_whole(runner, identifier))

    return {f"artifact:{artifact}" for artifact in tombstoned} | {source for source in cited if is_gone(source)}


def purged_share(runner: Tx | Snapshot, fields: Mapping) -> Share:
    """How many of an Item's sources purges have taken."""
    sources = sources_of(fields)
    gone = _gone(runner, [sources])
    return _share(sources, gone, gone)


@dataclass(frozen=True)
class _Lineage:
    made_of: dict[str, set[str]]
    """PurgeTarget.made_of, by Artifact."""
    content_left: set[str]
    """PurgeTarget.content_left."""


def _lineage(runner: Tx | Snapshot, sha256: str, artifacts: set[str], blobs: set[str]) -> _Lineage:
    """What a purge of sha256 that takes artifacts and blobs writes down of the Artifacts it takes, and of those an
    earlier purge took that were made of a Blob going now. An Artifact made of a content Blob that goes was made of what
    that content was made of, by every Artifact that ever had it, and is written down as made of it, since no row will
    say so any more."""
    made_of: dict[str, set[str]] = {}
    content_left: set[str] = set()
    sources_of_content: dict[str, set[str]] = {}
    for artifact_id, content, inputs in runner.execute(
        "SELECT id, content_blob, json_extract(data, '$.input_hashes') FROM artifacts WHERE id IN (SELECT value FROM json_each(?))", (_listed(artifacts),)
    ):
        made_of[artifact_id] = set(json.loads(inputs))
        sources_of_content.setdefault(content, set()).update(made_of[artifact_id])
        if content not in blobs:
            content_left.add(f"{artifact_id} {content}")
    for artifact_id, source in _lines(runner, "made_of", "blob", blobs):
        made_of.setdefault(artifact_id, set()).add(source)
    content_of = dict(_lines(runner, "content_left", "blob", blobs))
    for artifact_id, source in _lines(runner, "made_of", "artifact", content_of):
        sources_of_content.setdefault(content_of[artifact_id], set()).add(source)

    def held_after(sources: set[str]) -> set[str]:
        """What is left of sources, each content Blob that goes replaced by what it was made of."""
        seen, left = set(), list(sources)
        while left:
            source = left.pop()
            if source not in seen:
                seen.add(source)
                left += sources_of_content.get(source, ()) if source in blobs else ()
        return seen - blobs

    return _Lineage({artifact_id: held_after(sources) | {sha256} for artifact_id, sources in made_of.items()}, content_left)


def _lines(
    runner: Tx | Snapshot, member: Literal["made_of", "content_left"], by: Literal["artifact", "blob"], among: Iterable[str]
) -> list[tuple[str, str]]:
    """The `<Artifact id> <sha256>` lines of that member of PurgeTarget every purge wrote, of those Artifacts or those Blobs.
    A later purge that takes a line's Blob ends it, having written down what the Artifact was made of beyond it: the same
    bytes stored later are another file's, or another text."""
    return runner.execute(
        "WITH lines AS (SELECT wrote.rowid AS wrote, substr(line.value, 1, 36) AS artifact, substr(line.value, 38) AS blob"
        f" FROM purge_journal AS wrote, json_each(wrote.target, '$.{member}') AS line)"
        f" SELECT artifact, blob FROM lines WHERE {by} IN (SELECT value FROM json_each(?)) AND NOT EXISTS ("
        "SELECT 1 FROM purge_journal AS later, json_each(later.target, '$.blobs') AS went WHERE later.rowid > lines.wrote AND went.value = lines.blob)",
        (_listed(among),),
    ).fetchall()


@dataclass(frozen=True)
class _Reached:
    target: PurgeTarget
    goes: set[str]
    """The sources (Sources) it takes something of: an Artifact that goes, or that an earlier purge took and was made of
    what goes now; a Blob; a recording that loses a segment."""
    handwritten_pages: int


def _reach(runner: Tx | Snapshot, sha256: str, items: Iterable[str]) -> _Reached:
    """What purging sha256 with items takes."""
    attachments = _ids(runner, "SELECT id FROM attachments WHERE blob_sha256 = ?", (sha256,))
    doomed = _doomed(runner, sha256, attachments)
    artifacts, blobs = doomed.artifacts, doomed.blobs
    if not (attachments or artifacts or has_blob(runner, sha256)):
        raise PurgeRefused(f"the Hub holds no Blob {sha256}")
    suggestions = _ids(runner, "SELECT id FROM suggestions WHERE source_artifact_id IN (SELECT value FROM json_each(?))", (_listed(artifacts),))
    items = set(items)
    ends = (
        {f"blob:{sha}" for sha in blobs} | {f"attachment:{i}" for i in attachments} | {f"artifact:{i}" for i in artifacts}
        | {f"suggestion:{i}" for i in suggestions} | {f"item:{i}" for i in items}
    )
    relations = _relations_at(runner, ends)
    snapshots_of = {
        subject.removeprefix("capture:")
        for (subject,) in runner.execute(
            "SELECT json_extract(data, '$.subject_ref') FROM artifacts WHERE artifact_type = ? AND id IN (SELECT value FROM json_each(?))",
            (WEB_SNAPSHOT, _listed(artifacts)),
        )
    }
    reviews = recalls.ids_of(runner, items)
    lineage = _lineage(runner, sha256, artifacts, blobs)
    made_of = {f"{artifact_id} {source}" for artifact_id, sources in lineage.made_of.items() for source in sources}
    target = PurgeTarget(
        *(tuple(sorted(each)) for each in (blobs, attachments, artifacts, suggestions, relations, items, reviews, snapshots_of, made_of)),
        content_left=tuple(sorted(lineage.content_left)), layers=tuple(sorted(doomed.layers)),
    )
    recordings = _ids(
        runner, "SELECT DISTINCT capture_id FROM attachments WHERE blob_sha256 = ? AND json_extract(data, '$.role') = ?", (sha256, AUDIO_SEGMENT)
    )
    goes = {f"artifact:{i}" for i in lineage.made_of} | {f"blob:{sha}" for sha in blobs} | {f"capture:{i}" for i in recordings}
    return _Reached(target, goes, len(doomed.pages))


def snapshot_purged(runner: Tx | Snapshot, capture_id: str) -> bool:
    """Whether a purge removed a web snapshot of the Capture."""
    return runner.execute(
        "SELECT 1 FROM purge_journal WHERE EXISTS (SELECT 1 FROM json_each(target, '$.snapshots_of') WHERE value = ?)", (capture_id,)
    ).fetchone() is not None


def plan(runner: Tx | Snapshot, sha256: str) -> PurgePlan:
    """What purging sha256 would remove, for the user to confirm; PurgeRefused when the Hub holds nothing of it."""
    reached_by_it = _reach(runner, sha256, ())
    target, goes = reached_by_it.target, reached_by_it.goes
    filenames = [
        name
        for (name,) in runner.execute(
            "SELECT json_extract(data, '$.original_filename') FROM attachments WHERE id IN (SELECT value FROM json_each(?)) ORDER BY rowid",
            (_listed(target.attachments),),
        )
        if name is not None
    ]
    reached, by_citation_only = [], 0
    for item, sources in _written_items(runner):
        if item["kind"] == "note" and sources.cited and not sources.inputs:
            by_citation_only += 1
        if _rests_on(sources, goes):
            reached.append((item, sources))
    gone = _gone(runner, (sources for _, sources in reached))
    dependents = tuple(Dependent(item["id"], item["kind"], item["title"], "deleted_at" in item, _share(sources, goes, gone)) for item, sources in reached)
    accepted = _ids(
        runner,
        "SELECT id FROM items WHERE id IN (SELECT substr(json_extract(data, '$.from'), 6) FROM relations WHERE id IN (SELECT value FROM json_each(:relations))"
        " AND json_extract(data, '$.type') = 'evidence' AND json_extract(data, '$.from') LIKE 'item:%')"
        " OR id IN (SELECT json_extract(data, '$.created_item_id') FROM suggestions WHERE id IN (SELECT value FROM json_each(:suggestions)))",
        {"relations": _listed(target.relations), "suggestions": _listed(target.suggestions)},
    ) - {each.id for each in dependents}
    left = [policy.of_ink_on(runner, pdf) for pdf, onto in handwriting.carried_from(runner, target.blobs).items() if handwriting.pages_on(runner, onto)]
    return PurgePlan(
        sha256, target, dependents, tuple(filenames), by_citation_only, reached_by_it.handwritten_pages,
        effective_cloud_policy(left) if left else None, len(accepted),
    )


def _subjects(target: PurgeTarget) -> list[str]:
    return [
        *(f"attachment:{i}" for i in target.attachments), *(f"artifact:{i}" for i in target.artifacts),
        *(f"capture:{i}" for i in (*target.snapshots_of, *target.captures)),
    ]


_ON_TARGET = (
    "(subject_ref IN (SELECT value FROM json_each(:subjects))"
    " OR EXISTS (SELECT 1 FROM json_each(inputs) WHERE value IN (SELECT value FROM json_each(:blobs))))"
)
"""A job on what the purge removes: its subject goes, or it reads a Blob that goes."""


def _on(target: PurgeTarget) -> dict[str, object]:
    return {
        "subjects": _listed(_subjects(target)), "blobs": _listed(target.blobs), "unfinished": json.dumps(UNFINISHED_JOBS), "ingest": INGEST,
        "running": JobState.RUNNING.value,
    }


def _forget_approvals(tx: Tx, target: PurgeTarget) -> None:
    """Remove the provider approvals of every job on what the purge removes, by subject or by an input Blob, before the
    Blobs go and their finished jobs' job_keys are released."""
    tx.execute(f"DELETE FROM provider_approvals WHERE job_key IN (SELECT job_key FROM processing_jobs WHERE {_ON_TARGET})", _on(target))


def _cancel_jobs_on(tx: Tx, target: PurgeTarget) -> tuple[str, ...]:
    """Cancel the jobs still to run on what the purge removes: those whose subject goes, those reading a Blob that
    goes, and those on a Capture whose web snapshot goes, a fetch that would bring the page back among them. Not an ingest: it
    reads the Capture as it is when it runs, not its inputs, and a Capture left without Attachments still has its link
    or note to plan from."""
    waiting = [
        job_id
        for (job_id,) in tx.execute(
            "SELECT id FROM processing_jobs WHERE state IN (SELECT value FROM json_each(:unfinished)) AND job_type != :ingest"
            f" AND {_ON_TARGET} ORDER BY rowid",
            _on(target),
        )
    ]
    for job_id in waiting:
        jobs.cancel(tx, job_id)
    return tuple(waiting)


def _jobs_on(tx: Tx, target: PurgeTarget) -> tuple[str, ...]:
    """The jobs on what the purge removes whose work directories its hook takes, read before it cancels any: those to
    be cancelled or released and those over. Not a running job: its handler may still hold its directory (ffmpeg's
    working directory, which Windows will not remove), and its runner removes it once it stops the job. Not an ingest
    left to run."""
    return tuple(
        job_id
        for (job_id,) in tx.execute(
            "SELECT id FROM processing_jobs WHERE state != :running"
            " AND NOT (job_type = :ingest AND state IN (SELECT value FROM json_each(:unfinished)))"
            f" AND {_ON_TARGET} ORDER BY id",
            _on(target),
        )
    )


def _waited_for(tx: Tx, target: PurgeTarget) -> list[str]:
    """The jobs on what the purge removes that have yet to end or await the user's approval (jobs.awaiting_approval), and
    the lecture notes (a job about an Item) that have yet to be written, in whatever state they wait. One its Blobs' going
    releases ends there, as an approval or a skip would end it (#189): it owes its end hooks, which plan again what waited
    for it, such as a lecture note, or the note of what is left (#233 decision 16), and which the next runner's pass
    runs."""
    rows = tx.execute(f"SELECT id FROM processing_jobs WHERE state IN (SELECT value FROM json_each(:waiting)) AND {_ON_TARGET} ORDER BY rowid",
                      {**_on(target), "waiting": json.dumps([*UNFINISHED_JOBS, JobState.BLOCKED.value])})
    return [job.id for job in (jobs.get(tx, job_id) for (job_id,) in rows)
            if job.state in jobs.UNFINISHED or jobs.awaiting_approval(job) or job.subject_ref.startswith(f"{Entity.ITEM}:") and not jobs.is_released(job)]


def _purge(tx: Tx, sha256: str, chosen: tuple[str, ...]) -> tuple[str, PurgeTarget, tuple[str, ...], tuple[str, ...]]:
    from .lectures import _sessions_of

    reached = _reach(tx, sha256, chosen)
    target, goes = reached.target, reached.goes
    dependents = [item for item, sources in _written_items(tx) if _rests_on(sources, goes)]
    not_reached = set(chosen) - {item["id"] for item in dependents}
    if not_reached:
        raise PurgeRefused(f"purging {sha256} does not reach the Items {sorted(not_reached)}; only what was written from what goes can go with it")
    now = now_instant()
    left_for_ink = {pdf: policy.of_ink_on(tx, pdf) for pdf in handwriting.pdfs_ever_inked(tx, target.blobs)}
    waited_for, was_about = _waited_for(tx, target), _sessions_of(tx, target.blobs)
    _forget_approvals(tx, target)
    target = replace(target, jobs=_jobs_on(tx, target))
    cancelled = _cancel_jobs_on(tx, target)
    for entity, ids in (
        (Entity.RELATION, target.relations), (Entity.SUGGESTION, target.suggestions), (Entity.ARTIFACT, target.artifacts),
        (Entity.ATTACHMENT, target.attachments), (Entity.RECALL, target.recalls), (Entity.ITEM, target.items),
    ):
        for identifier in ids:
            store.write(tx, EntityRef(entity, identifier), None)
    handwriting.destroy(tx, target.layers)
    handwriting.end_carries(tx, target.blobs, left_for_ink)
    conflict_records.purge_with(
        tx, [*(EntityRef(Entity.ATTACHMENT, identifier) for identifier in target.attachments), *(EntityRef(Entity.ITEM, identifier) for identifier in target.items)]
    )
    marked = {item["id"]: item for item in dependents if item["id"] not in target.items}
    for item_id, item in marked.items():
        store.write(tx, EntityRef(Entity.ITEM, item_id), {**item, "evidence_purged_at": now})
    tx.execute("DELETE FROM blobs WHERE sha256 IN (SELECT value FROM json_each(?))", (_listed(target.blobs),))
    target = replace(target, uploads=tuple(end_uploads_of(tx, target.blobs)))
    for job_id in waited_for:
        if jobs.is_released(jobs.get(tx, job_id)):
            jobs.owe_end_hooks(tx, job_id, was_about=was_about)
    return _journal(tx, target, now), target, tuple(marked), cancelled


def _journal(tx: Tx, target: PurgeTarget, now: str) -> str:
    journal_id = str(uuid.uuid4())
    tx.execute("INSERT INTO purge_journal (id, target, registered_at) VALUES (?, ?, ?)", (journal_id, target.to_json(), now))
    return journal_id


def _purge_capture(tx: Tx, capture_id: str) -> list[tuple[str, PurgeTarget, tuple[str, ...], tuple[str, ...]]]:
    """A purge of each Blob that is a file of this Capture alone, by sha256, and then what is left: the Attachments whose Blobs
    another Capture holds too, the Relations at them and at the Capture, and the Capture."""
    ref = EntityRef(Entity.CAPTURE, capture_id)
    subject = f"{Entity.CAPTURE}:{capture_id}"
    if store.get(tx, ref) is None:
        raise PurgeRefused(f"the Hub holds no Capture {capture_id}")
    if _ids(tx, "SELECT id FROM artifacts WHERE json_extract(data, '$.subject_ref') = ?", (subject,)):
        raise PurgeRefused(f"an Artifact is about the Capture {capture_id}")
    alone = _ids(
        tx, "SELECT blob_sha256 FROM attachments WHERE capture_id = ? AND blob_sha256 NOT IN (SELECT blob_sha256 FROM attachments WHERE capture_id != ?)",
        (capture_id, capture_id),
    )
    purges = [_purge(tx, sha256, ()) for sha256 in sorted(alone)]
    attachments = _ids(tx, "SELECT id FROM attachments WHERE capture_id = ?", (capture_id,))
    relations = _relations_at(tx, {f"attachment:{i}" for i in attachments} | {subject})
    target = PurgeTarget(attachments=tuple(sorted(attachments)), relations=tuple(sorted(relations)), captures=(capture_id,))
    now = now_instant()
    _forget_approvals(tx, target)
    target = replace(target, jobs=_jobs_on(tx, target))
    cancelled = _cancel_jobs_on(tx, target)
    gone = [*(EntityRef(Entity.ATTACHMENT, identifier) for identifier in target.attachments), ref]
    for each in (*(EntityRef(Entity.RELATION, identifier) for identifier in target.relations), *gone):
        store.write(tx, each, None)
    conflict_records.purge_with(tx, gone)
    marked = {item["id"]: item for item, sources in _written_items(tx) if subject in sources.cited and item.get("evidence_purged_at") != now}
    for item_id, item in marked.items():
        store.write(tx, EntityRef(Entity.ITEM, item_id), {**item, "evidence_purged_at": now})
    return [*purges, (_journal(tx, target, now), target, tuple(marked), cancelled)]


async def _finish(db: Database, blobs: BlobStore, hooks: PurgeHooks, journal_id: str, target: PurgeTarget) -> Finish:
    """Run the hooks this purge has not yet run and remove its Blob files; finished once both are done."""
    (done,) = await db.read(lambda snap: snap.execute("SELECT hooks_done FROM purge_journal WHERE id = ?", (journal_id,)).fetchone())
    failed = []
    for name, hook in hooks.items():
        if name in json.loads(done):
            continue
        try:
            await asyncio.to_thread(hook, target)
        except Exception:
            log.exception("purge hook %s failed on purge %s; it runs again at the next maintenance", name, journal_id)
            failed.append(name)
            continue
        await db.write(
            lambda tx, name=name: tx.execute("UPDATE purge_journal SET hooks_done = json_insert(hooks_done, '$[#]', ?) WHERE id = ?", (name, journal_id))
        )
    kept: list[KeptLeftover] = []
    async with blobs.removals:
        for sha256 in target.blobs:
            kept += await blobs.discard(sha256)
    kept += await blobs.discard_uploads(target.uploads)
    emptied = await db.truncate_wal()
    if not failed and not kept and emptied:
        await db.write(lambda tx: tx.execute("UPDATE purge_journal SET finished_at = ? WHERE id = ?", (now_instant(), journal_id)))
    return Finish(journal_id, tuple(failed), kept, not emptied)


async def purge_blob(db: Database, blobs: BlobStore, sha256: str, *, delete_items: Iterable[str] = (), hooks: PurgeHooks) -> Purged:
    """Purge sha256 and what was made from it, with the dependents in delete_items; PurgeRefused, writing nothing,
    when the Hub holds nothing of it or delete_items names an Item it does not reach."""
    from . import page_matches

    chosen = tuple(delete_items)
    journal_id, target, marked, cancelled = await db.write(lambda tx: _purge(tx, sha256, chosen))
    await page_matches.plan(db)
    finish = await _finish(db, blobs, hooks, journal_id, target)
    return Purged(journal_id, finish.failed_hooks, finish.kept, finish.wal_kept, target, marked, cancelled)


async def purge_capture(db: Database, blobs: BlobStore, capture_id: str, *, hooks: PurgeHooks) -> tuple[Purged, ...]:
    """Purge a Capture with what the user typed or shared in it (#311): its row, its files, and the bytes no other Capture holds; an entry
    for each journal row. PurgeRefused, writing nothing, when the Hub has no row of it or an Artifact is about it.

    The phone's rule (D55), which the Hub answers the owner vectors with; no screen of the Hub asks for it."""
    from . import page_matches

    purges = await db.write(lambda tx: _purge_capture(tx, capture_id))
    await page_matches.plan(db)
    finished = [(await _finish(db, blobs, hooks, journal_id, target), target, marked, cancelled) for journal_id, target, marked, cancelled in purges]
    return tuple(Purged(each.journal_id, each.failed_hooks, each.kept, each.wal_kept, target, marked, cancelled) for each, target, marked, cancelled in finished)


_JOURNALED = {
    Entity.CAPTURE: "captures",
    Entity.ATTACHMENT: "attachments",
    Entity.ARTIFACT: "artifacts",
    Entity.SUGGESTION: "suggestions",
    Entity.RELATION: "relations",
    Entity.ITEM: "items",
}
"""The PurgeTarget member that lists the ids of each kind of entity a purge removes, of those purged_at is asked about."""


def purged_at(runner: Tx | Snapshot, ref: EntityRef) -> str | None:
    """When a purge removed the entity; None when none did. Only a purge removes an Artifact, so for one this is when
    its tombstone was written."""
    member = _JOURNALED.get(ref.entity)
    if member is None:
        return None
    (registered_at,) = runner.execute(
        "SELECT min(registered_at) FROM purge_journal WHERE EXISTS (SELECT 1 FROM json_each(target, ?) WHERE value = ?)", (f"$.{member}", ref.id)
    ).fetchone()
    return registered_at


def inputs_purged_at(runner: Tx | Snapshot, fields: Mapping) -> str | None:
    """When a purge last took an Artifact an Item's fields say it was written from, or more of what one already gone was
    made of; None when none did."""
    inputs = input_artifacts(fields)
    if not inputs:
        return None
    (registered_at,) = runner.execute(
        "SELECT max(registered_at) FROM purge_journal"
        " WHERE EXISTS (SELECT 1 FROM json_each(target, '$.artifacts') WHERE value IN (SELECT value FROM json_each(:inputs)))"
        " OR EXISTS (SELECT 1 FROM json_each(target, '$.made_of') WHERE substr(value, 1, 36) IN (SELECT value FROM json_each(:inputs)))",
        {"inputs": _listed(inputs)},
    ).fetchone()
    return registered_at


async def finish_unfinished(db: Database, blobs: BlobStore, hooks: PurgeHooks) -> list[Finish]:
    """Finish the purges left unfinished, oldest first; what each finish did."""
    rows = await db.read(lambda snap: snap.execute("SELECT id, target FROM purge_journal WHERE finished_at IS NULL ORDER BY registered_at, rowid").fetchall())
    return [await _finish(db, blobs, hooks, journal_id, PurgeTarget.from_json(target)) for journal_id, target in rows]
