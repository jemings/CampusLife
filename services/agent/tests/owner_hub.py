"""The Hub as the reference of the device that owns the data (D50): it answers an owner vector from the vector's inputs.

Every input is in the vector: the owner's rows, the Blobs it has a file of, the answers it gave before, the clock, the
device and the ids. Each answer is given by a database of its own, seeded with those rows at their revs.

The Hub queues a capture.ingest job in the transaction of a capture.commit, which sends the Capture out again at a new
rev. That is the Hub's own work and no rule of the applier, so here a commit queues nothing.
"""

from __future__ import annotations

import asyncio
import hashlib
import itertools
import json
import shutil
from collections.abc import Awaitable, Callable, Iterator, Sequence
from contextlib import contextmanager
from datetime import UTC, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from campuslife_contracts import canonical_json
from campuslife_contracts.jsonio import loads_strict

from campuslife_hub import capture_commit, clock, conflict_records, mutations, purge, store, trash
from campuslife_hub.blobs import BlobStore
from campuslife_hub.data_root import Layout
from campuslife_hub.db import Database, Snapshot, Tx
from campuslife_hub.extract import formats, sniff
from campuslife_hub.extract.limits import IDENTIFY_LIMITS
from campuslife_hub.extract.protocol import Refused
from campuslife_hub.identity import ensure_identity
from campuslife_hub.lock import HubLock
from campuslife_hub.store import Entity, EntityRef

EMPTY = {"change_seq": 0, "entity_cache": [], "tombstone": [], "created_content": []}
"""The rows of an owner that has none yet: a member for each table of owner.sql, and entity_cache of client.sql."""

JOURNAL_MEMBERS = {
    "attachment": "attachments", "artifact": "artifacts", "suggestion": "suggestions", "relation": "relations", "item": "items", "recall": "recalls",
    "capture": "captures",
}
"""The member of the Hub's purge_journal that names a purged row; it names no ConflictRecord."""

END_OF_TIME = datetime.max.replace(microsecond=999_000, tzinfo=UTC)
"""When every day in the trash is over."""

NOBODY = "00000000-0000-4000-8000-000000000000"
"""The device of a vector that names none, as no Mutation comes with it."""

Purging = Callable[[Database, BlobStore], Awaitable[Sequence[purge.Purged]]]


@contextmanager
def _clock_at(now: str) -> Iterator[None]:
    class Stopped(datetime):
        @classmethod
        def now(cls, tz=None):
            return datetime.fromisoformat(now).astimezone(tz)

    with patch.object(clock, "datetime", Stopped), patch.object(conflict_records, "datetime", Stopped):
        yield


@contextmanager
def _no_jobs() -> Iterator[None]:
    with patch.object(capture_commit, "jobs", SimpleNamespace(enqueue=lambda tx, spec, pipeline: None)):
        yield


def _seed(tx: Tx, vector: dict, device_id: str) -> None:
    """Rows go in by id: the Hub marks the Items of a purge in the order it stored them, and the owner in that of their ids."""
    before, now = vector["before"], vector["now"]
    tx.execute("UPDATE hub_state SET change_seq = ?", (before["change_seq"],))
    tx.execute(
        "INSERT INTO devices (id, platform, device_name, app_version, state, created_at) VALUES (?, 'android', '', '', 'active', ?)", (device_id, now)
    )
    for sha256 in vector["stored_blobs"]:
        tx.execute("INSERT INTO blobs (sha256, size, stored_at) VALUES (?, 1, ?)", (sha256, now))
    for row in sorted(before["entity_cache"], key=lambda row: row["id"]):
        tx.execute(f"INSERT INTO {store.TABLES[Entity(row['entity'])]} (id, data) VALUES (?, ?)", (row["id"], json.dumps(row["data"], ensure_ascii=False)))
        tx.execute("INSERT INTO sync_index (entity, id, rev, deleted) VALUES (?, ?, ?, 0)", (row["entity"], row["id"], row["rev"]))
    for number, row in enumerate(before["tombstone"]):
        tx.execute("INSERT INTO sync_index (entity, id, rev, deleted) VALUES (?, ?, ?, 1)", (row["entity"], row["id"], row["rev"]))
        if row["purged_at"] is not None and row["entity"] in JOURNAL_MEMBERS:
            target = json.dumps({JOURNAL_MEMBERS[row["entity"]]: [row["id"]]})
            tx.execute(
                "INSERT INTO purge_journal (id, target, registered_at, finished_at) VALUES (?, ?, ?, ?)",
                (str(number), target, row["purged_at"], row["purged_at"]),
            )
    for row in before["created_content"]:
        tx.execute("INSERT INTO created_content (entity, id, content_sha256) VALUES (?, ?, ?)", (row["entity"], row["id"], row["content_sha256"]))


def _remember(tx: Tx, answers: Sequence[dict], device_id: str, now: str) -> None:
    for answer in answers:
        tx.execute(
            "INSERT INTO applied_mutations (mutation_id, device_id, result, applied_at) VALUES (?, ?, ?, ?)",
            (answer["mutation_id"], device_id, json.dumps(answer, ensure_ascii=False), now),
        )


def _answered(snap: Snapshot) -> list[dict]:
    return [json.loads(result) for (result,) in snap.execute("SELECT result FROM applied_mutations ORDER BY mutation_id")]


def _rows(snap: Snapshot, purged_at: dict[tuple[str, str], str]) -> dict:
    (change_seq,) = snap.execute("SELECT change_seq FROM hub_state").fetchone()
    index = snap.execute("SELECT entity, id, rev, deleted FROM sync_index ORDER BY rev").fetchall()
    tombstones = [{"entity": entity, "id": id, "rev": rev, "purged_at": purged_at.get((entity, id))} for entity, id, rev, deleted in index if deleted]
    for row in tombstones:
        if Entity(row["entity"]) in purge._JOURNALED:
            assert purge.purged_at(snap, EntityRef(Entity(row["entity"]), row["id"])) == row["purged_at"]
    return {
        "change_seq": change_seq,
        "entity_cache": [
            {"entity": entity, "id": id, "rev": rev, "data": store.get(snap, EntityRef(Entity(entity), id))} for entity, id, rev, deleted in index if not deleted
        ],
        "tombstone": tombstones,
        "created_content": [
            {"entity": entity, "id": id, "content_sha256": sha256}
            for entity, id, sha256 in snap.execute("SELECT entity, id, content_sha256 FROM created_content ORDER BY entity, id")
        ],
    }


def _purged_at(state: dict) -> dict[tuple[str, str], str]:
    return {(row["entity"], row["id"]): row["purged_at"] for row in state["tombstone"] if row["purged_at"] is not None}


def bytes_of(parts: Sequence[dict]) -> bytes:
    """The bytes a media_type vector spells: text in UTF-8 or hex, each as often as times says, once without it."""
    return b"".join((part["text"].encode("utf-8") if "text" in part else bytes.fromhex(part["hex"])) * part.get("times", 1) for part in parts)


class Hub:
    """Answers vectors; directory is its own to fill."""

    def __init__(self, directory: Path):
        self._directory = Path(directory)
        self._numbers = itertools.count()
        self._empty = self._directory / "empty"
        self._empty.mkdir()
        asyncio.run(self._create_empty())

    async def _create_empty(self) -> None:
        layout = Layout(self._empty)
        with HubLock.acquire(layout.lock_file) as lock:
            db = await Database.open(layout, lock=lock, create=True)
            await db.write(ensure_identity)
            await db.close()

    def _with_database[T](self, use: Callable[[Database, BlobStore], Awaitable[T]]) -> T:
        root = self._directory / str(next(self._numbers))
        shutil.copytree(self._empty, root)
        layout = Layout(root)

        async def run() -> T:
            with HubLock.acquire(layout.lock_file) as lock:
                db = await Database.open(layout, lock=lock, create=False)
                try:
                    return await use(db, BlobStore(db, blobs_dir=layout.blobs, staging_dir=layout.staging, uploads_dir=layout.uploads))
                finally:
                    await db.close()

        try:
            return asyncio.run(run())
        finally:
            shutil.rmtree(root)

    def apply(self, vector: dict) -> dict:
        """results and after of an apply vector."""
        device_id, now = vector["device_id"], vector["now"]

        async def use(db: Database, blobs: BlobStore) -> dict:
            await db.write(lambda tx: _seed(tx, vector, device_id))
            await db.write(lambda tx: _remember(tx, vector["answered"], device_id, now))
            results = await mutations.apply(db, vector["batch"], device_id)
            after = await db.read(lambda snap: _rows(snap, _purged_at(vector["before"])))
            return {"results": results, "after": {**after, "answered": await db.read(_answered)}}

        with _clock_at(now), _no_jobs():
            return self._with_database(use)

    def purge(self, vector: dict) -> dict:
        """result, removed_blobs and after of a purge vector. One with a batch (owner_cases.py) has it applied first: then also
        results, the answers beside the rows of after, and why the purge was refused, null when it was not."""
        chosen = vector["purge"]

        async def of_blob(db: Database, blobs: BlobStore) -> list[purge.Purged]:
            return [await purge.purge_blob(db, blobs, chosen["blob_sha256"], delete_items=chosen["item_ids"], hooks=purge.PurgeHooks())]

        return self._purged(vector, of_blob)

    def purge_capture(self, vector: dict) -> dict:
        """What purge gives, of a purge_capture vector."""
        return self._purged(vector, lambda db, blobs: purge.purge_capture(db, blobs, vector["capture_id"], hooks=purge.PurgeHooks()))

    def _purged(self, vector: dict, ask: Purging) -> dict:
        if "batch" not in vector:
            return self._purge(vector, ask)[0]
        applied = self.apply(vector)
        answered = applied["after"].pop("answered")
        purged, why = self._purge({**vector, "before": applied["after"]}, ask)
        return {**purged, "results": applied["results"], "why": why, "after": {**purged["after"], "answered": answered}}

    def _purge(self, vector: dict, ask: Purging) -> tuple[dict, str | None]:
        before = vector["before"]

        async def use(db: Database, blobs: BlobStore) -> tuple[dict, str | None]:
            await db.write(lambda tx: _seed(tx, vector, NOBODY))
            try:
                purged = await ask(db, blobs)
            except purge.PurgeRefused as refused:
                why = "item_not_reached" if "does not reach" in str(refused) else "nothing_held"
                return {"result": "refused", "removed_blobs": [], "after": await db.read(lambda snap: _rows(snap, _purged_at(before)))}, why
            gone = await db.read(lambda snap: snap.execute("SELECT entity, id FROM sync_index WHERE deleted AND rev > ?", (before["change_seq"],)).fetchall())
            purged_at = {**_purged_at(before), **dict.fromkeys(gone, vector["now"])}
            return {"result": "purged", "removed_blobs": [blob for each in purged for blob in each.target.blobs], "after": await db.read(lambda snap: _rows(snap, purged_at))}, None

        with _clock_at(vector["now"]):
            return self._with_database(use)

    def expire(self, vector: dict) -> dict:
        """expired and after of an expire vector: the ids of the Items that left the trash for good, in order. One with item_ids has
        the user let those go, by id, whatever the time is. One with a batch (owner_cases.py) has it applied first, at applied_at:
        then also results, and the answers beside the rows of after."""
        if "batch" not in vector:
            return self._expire(vector)
        applied = self.apply({**vector, "now": vector["applied_at"]})
        answered = applied["after"].pop("answered")
        expired = self._expire({**vector, "before": applied["after"]})
        return {**expired, "results": applied["results"], "after": {**expired["after"], "answered": answered}}

    def _expire(self, vector: dict) -> dict:
        async def use(db: Database, blobs: BlobStore) -> dict:
            await db.write(lambda tx: _seed(tx, {"stored_blobs": [], **vector}, NOBODY))
            if "item_ids" in vector:
                gone = await db.write(lambda tx: [trash._expire(tx, item, END_OF_TIME, timedelta()) for item in sorted(vector["item_ids"])])
                expired = [each for each in gone if each is not None]
            else:
                expired = await trash.expire(db, now=datetime.fromisoformat(vector["now"]))
            return {"expired": [each.item for each in expired], "after": await db.read(lambda snap: _rows(snap, _purged_at(vector["before"])))}

        return self._with_database(use)

    def media_type(self, vector: dict) -> dict:
        """detected_mime of a media_type vector: null when identify refuses the file, or runs out of memory on it, which ends the
        process it has to itself in the Hub (extract/cfb.py)."""
        path = self._directory / f"{next(self._numbers)}.bin"
        path.write_bytes(bytes_of(vector["bytes"]))
        try:
            family = sniff.identify(path, IDENTIFY_LIMITS)
        except (Refused, MemoryError):
            return {"detected_mime": None}
        finally:
            path.unlink()
        return {"detected_mime": formats.refine(family, vector["original_filename"], vector["declared_mime"], ()).detected_mime}

    def canonical_json(self, vector: dict) -> dict:
        """canonical and sha256 of a canonical_json vector, its json read as the Hub reads a request."""
        canonical = canonical_json(loads_strict(vector["json"]))
        return {"canonical": canonical.decode("utf-8"), "sha256": hashlib.sha256(canonical).hexdigest()}
