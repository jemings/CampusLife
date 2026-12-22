"""Immediate purge of one Blob (U2, E16, D2), for a deletion an instructor or participant asks for.

One transaction removes:
- every Attachment of the Blob;
- the Artifacts holding it or made from it, and from those in turn (an input Artifact counts by its
  content Blob, artifact.input_hashes), and the Suggestions they proposed;
- the content Blobs of those Artifacts that nothing it keeps still names; an Artifact made from bytes a
  kept row still names stays, since those bytes stay;
- every Relation with an end at what it removes;
- the forks, Notes and flashcards, the user chose to remove with them, a flashcard with its recalls.
A fork it does not remove stays, marked with evidence_purged_at, and so does one created later
from an Artifact it removed. Jobs still to run on what it removes end cancelled, and so do a Capture's fetches once
its web snapshot goes; that Capture's page is not fetched again (#63). A job awaiting the user's approval whose input
Blob goes is released, which ends it, and owes its end hooks to the next runner's pass (#189). What the user approved for a provider send
of those jobs goes too (#8 decision 9): the same bytes imported again make the same job_key, and a send of them is
asked about anew. Each removed row leaves its tombstone (E5).

The purge's journal row commits with those deletions. What lives outside the database goes after the
commit: each registered hook drops what it keeps (an index, #9; the work directories of the jobs on what
went), and the Blob files are removed. A purge a crash, a failing hook or a file in use left unfinished is
finished again when the Hub opens and at each maintenance.
"""

from __future__ import annotations

import asyncio
import json
import logging
import uuid
from collections.abc import Callable, Iterable, Sequence
from dataclasses import dataclass, field, fields, replace

from . import conflict_records, jobs, recalls, store
from .artifacts import WEB_SNAPSHOT
from .blobs import BLOB_REFERENCES, BlobStore, KeptLeftover, has_blob
from .clock import now_instant
from .db import Database, Snapshot, Tx
from .ingest import INGEST
from .jobs import JobState
from .store import Entity, EntityRef

log = logging.getLogger(__name__)

WAL_KEPT_REASON = "the write-ahead log could not be emptied (another connection is reading)"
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
    jobs: tuple[str, ...] = ()
    """The jobs on what went that were not running, but an ingest it leaves to run: what they kept in their work
    directories goes (U2, S15). A running job's goes once its runner stops it (JobRunner.cancel)."""

    def to_json(self) -> str:
        return json.dumps({member.name: list(getattr(self, member.name)) for member in fields(self)}, sort_keys=True)

    @classmethod
    def from_json(cls, text: str) -> PurgeTarget:
        data = json.loads(text)
        return cls(**{member.name: tuple(data.get(member.name, ())) for member in fields(cls)})


@dataclass(frozen=True)
class Fork:
    """An Item forked from an Artifact (D9): a Note, or a flashcard."""

    id: str
    kind: str
    title: str
    deleted: bool


@dataclass(frozen=True)
class PurgePlan:
    """What purging `blob` removes, and the forks it keeps and marks unless the user chooses them."""

    blob: str
    target: PurgeTarget
    forks: tuple[Fork, ...]
    filenames: tuple[str, ...]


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
    """The forks kept and marked with evidence_purged_at."""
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


def _doomed(runner: Tx | Snapshot, sha256: str, attachments: set[str]) -> tuple[set[str], set[str]]:
    """The Artifacts that go with sha256 and the Blobs that go. An Artifact goes when it holds a Blob that goes or
    was made from one; a content Blob goes, with sha256, once no row the purge keeps names it. The two grow together:
    a Blob a kept Artifact names stays only until that Artifact turns out to go as well."""
    made: dict[str, str] = {}
    blobs: set[str] = set()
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
        removed = {"attachments": attachments, "artifacts": set(made)}
        frontier = {content for content in set(made.values()) - blobs if not _named_elsewhere(runner, content, removed)}
    return set(made), blobs


def _named_elsewhere(runner: Tx | Snapshot, sha256: str, removed: dict[str, set[str]]) -> bool:
    """Whether a row the purge keeps names the Blob through BLOB_REFERENCES. A Relation does not keep it: the
    Relations at a Blob the purge removes go with it."""
    return any(
        runner.execute(
            f"SELECT 1 FROM {table} WHERE {column} = ? AND id NOT IN (SELECT value FROM json_each(?))", (sha256, _listed(removed.get(table, ())))
        ).fetchone()
        for table, column in BLOB_REFERENCES
        if table != "relations"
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


def _reach(runner: Tx | Snapshot, sha256: str, items: Iterable[str]) -> tuple[PurgeTarget, list[dict]]:
    """The target of purging sha256 with the forks in items, and every fork it reaches."""
    attachments = _ids(runner, "SELECT id FROM attachments WHERE blob_sha256 = ?", (sha256,))
    artifacts, blobs = _doomed(runner, sha256, attachments)
    if not (attachments or artifacts or has_blob(runner, sha256)):
        raise PurgeRefused(f"the Hub holds no Blob {sha256}")
    suggestions = _ids(runner, "SELECT id FROM suggestions WHERE source_artifact_id IN (SELECT value FROM json_each(?))", (_listed(artifacts),))
    items = set(items)
    ends = (
        {f"blob:{sha}" for sha in blobs} | {f"attachment:{i}" for i in attachments} | {f"artifact:{i}" for i in artifacts}
        | {f"suggestion:{i}" for i in suggestions} | {f"item:{i}" for i in items}
    )
    relations = _ids(
        runner,
        "SELECT id FROM relations WHERE json_extract(data, '$.from') IN (SELECT value FROM json_each(:ends))"
        " OR json_extract(data, '$.to') IN (SELECT value FROM json_each(:ends))",
        {"ends": _listed(ends)},
    )
    snapshots_of = {
        subject.removeprefix("capture:")
        for (subject,) in runner.execute(
            "SELECT json_extract(data, '$.subject_ref') FROM artifacts WHERE artifact_type = ? AND id IN (SELECT value FROM json_each(?))",
            (WEB_SNAPSHOT, _listed(artifacts)),
        )
    }
    reviews = recalls.ids_of(runner, items)
    target = PurgeTarget(*(tuple(sorted(each)) for each in (blobs, attachments, artifacts, suggestions, relations, items, reviews, snapshots_of)))
    return target, forks_of(runner, artifacts)


def snapshot_purged(runner: Tx | Snapshot, capture_id: str) -> bool:
    """Whether a purge removed a web snapshot of the Capture."""
    return runner.execute(
        "SELECT 1 FROM purge_journal WHERE EXISTS (SELECT 1 FROM json_each(target, '$.snapshots_of') WHERE value = ?)", (capture_id,)
    ).fetchone() is not None


def plan(runner: Tx | Snapshot, sha256: str) -> PurgePlan:
    """What purging sha256 would remove, for the user to confirm; PurgeRefused when the Hub holds nothing of it."""
    target, forks = _reach(runner, sha256, ())
    filenames = [
        name
        for (name,) in runner.execute(
            "SELECT json_extract(data, '$.original_filename') FROM attachments WHERE id IN (SELECT value FROM json_each(?)) ORDER BY rowid",
            (_listed(target.attachments),),
        )
        if name is not None
    ]
    asked = tuple(Fork(fork["id"], fork["kind"], fork["title"], "deleted_at" in fork) for fork in forks)
    return PurgePlan(sha256, target, asked, tuple(filenames))


def _subjects(target: PurgeTarget) -> list[str]:
    return [
        *(f"attachment:{i}" for i in target.attachments), *(f"artifact:{i}" for i in target.artifacts),
        *(f"capture:{i}" for i in target.snapshots_of),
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


def _held_for_approval(tx: Tx, target: PurgeTarget) -> list[str]:
    """The jobs on what the purge removes that await the user's approval (jobs.awaiting_approval). One its Blobs'
    going releases ends there, as an approval or a skip would end it (#189): it owes its end hooks, which plan again
    what waited for it, such as a lecture note, and which the next runner's pass runs."""
    rows = tx.execute(f"SELECT id FROM processing_jobs WHERE state = :blocked AND {_ON_TARGET} ORDER BY rowid", {**_on(target), "blocked": JobState.BLOCKED.value})
    return [job_id for (job_id,) in rows if jobs.awaiting_approval(jobs.get(tx, job_id))]


def _purge(tx: Tx, sha256: str, chosen: tuple[str, ...]) -> tuple[str, PurgeTarget, tuple[str, ...], tuple[str, ...]]:
    target, forks = _reach(tx, sha256, chosen)
    not_reached = set(chosen) - {fork["id"] for fork in forks}
    if not_reached:
        raise PurgeRefused(f"purging {sha256} does not reach the Items {sorted(not_reached)}; only the forks of what goes can go with it")
    now = now_instant()
    held = _held_for_approval(tx, target)
    _forget_approvals(tx, target)
    target = replace(target, jobs=_jobs_on(tx, target))
    cancelled = _cancel_jobs_on(tx, target)
    for entity, ids in (
        (Entity.RELATION, target.relations), (Entity.SUGGESTION, target.suggestions), (Entity.ARTIFACT, target.artifacts),
        (Entity.ATTACHMENT, target.attachments), (Entity.RECALL, target.recalls), (Entity.ITEM, target.items),
    ):
        for identifier in ids:
            store.write(tx, EntityRef(entity, identifier), None)
    conflict_records.purge_with(
        tx, [*(EntityRef(Entity.ATTACHMENT, identifier) for identifier in target.attachments), *(EntityRef(Entity.ITEM, identifier) for identifier in target.items)]
    )
    marked = tuple(fork["id"] for fork in forks if fork["id"] not in target.items)
    for fork in forks:
        if fork["id"] in marked:
            store.write(tx, EntityRef(Entity.ITEM, fork["id"]), {**fork, "evidence_purged_at": now})
    tx.execute("DELETE FROM blobs WHERE sha256 IN (SELECT value FROM json_each(?))", (_listed(target.blobs),))
    for job_id in held:
        if jobs.is_released(jobs.get(tx, job_id)):
            jobs.owe_end_hooks(tx, job_id)
    journal_id = str(uuid.uuid4())
    tx.execute("INSERT INTO purge_journal (id, target, registered_at) VALUES (?, ?, ?)", (journal_id, target.to_json(), now))
    return journal_id, target, marked, cancelled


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
    emptied = await db.truncate_wal()
    if not failed and not kept and emptied:
        await db.write(lambda tx: tx.execute("UPDATE purge_journal SET finished_at = ? WHERE id = ?", (now_instant(), journal_id)))
    return Finish(journal_id, tuple(failed), kept, not emptied)


async def purge_blob(db: Database, blobs: BlobStore, sha256: str, *, delete_forks: Iterable[str] = (), hooks: PurgeHooks) -> Purged:
    """Purge sha256 and what was made from it, with the forks in delete_forks; PurgeRefused, writing nothing,
    when the Hub holds nothing of it or delete_forks names an Item it does not reach."""
    chosen = tuple(delete_forks)
    journal_id, target, marked, cancelled = await db.write(lambda tx: _purge(tx, sha256, chosen))
    finish = await _finish(db, blobs, hooks, journal_id, target)
    return Purged(journal_id, finish.failed_hooks, finish.kept, finish.wal_kept, target, marked, cancelled)


_JOURNALED = {
    Entity.ATTACHMENT: "attachments",
    Entity.ARTIFACT: "artifacts",
    Entity.SUGGESTION: "suggestions",
    Entity.RELATION: "relations",
    Entity.ITEM: "items",
    Entity.RECALL: "recalls",
}
"""The PurgeTarget member that lists the ids of each kind of entity a purge removes."""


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


async def finish_unfinished(db: Database, blobs: BlobStore, hooks: PurgeHooks) -> list[Finish]:
    """Finish the purges left unfinished, oldest first; what each finish did."""
    rows = await db.read(lambda snap: snap.execute("SELECT id, target FROM purge_journal WHERE finished_at IS NULL ORDER BY registered_at, rowid").fetchall())
    return [await _finish(db, blobs, hooks, journal_id, PurgeTarget.from_json(target)) for journal_id, target in rows]
