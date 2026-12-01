"""Trash expiry (D18, D24 decision 9): an Item deleted longer ago than the trash period goes for good.

A delete only puts an Item in the trash (deleted_at), where a restore takes it back out. Once the period has passed,
the Item, every Relation with it at either end and its ConflictRecords are tombstoned in one transaction, and the
audit log gets a trash_expired entry naming them. An Item with an open record stays in the trash until the user
resolves it (D24 decision 2). Each Item goes in a transaction of its own, so a round that stops partway leaves whole
Items behind, and the next round finds just those still in the trash.
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timedelta
from functools import partial

from . import audit, conflict_records, store
from .audit import AuditEvent
from .clock import instant
from .db import Database, Snapshot, Tx
from .store import Entity, EntityRef

DEFAULT_TRASH_AFTER = timedelta(days=30)
MAX_TRASH_AFTER = timedelta(days=3650)


@dataclass(frozen=True)
class Expired:
    """An Item that left the trash for good, with the Relations and ConflictRecords that went with it."""

    item: str
    relations: tuple[str, ...]
    conflict_records: tuple[str, ...]


def _in_the_trash_since_before(row: dict | None, cutoff: str) -> bool:
    return row is not None and "deleted_at" in row and row["deleted_at"] < cutoff


def _due(snap: Snapshot, cutoff: str) -> list[str]:
    return [
        item_id
        for (item_id,) in snap.execute(
            "SELECT id FROM items WHERE json_extract(data, '$.deleted_at') < ? ORDER BY json_extract(data, '$.deleted_at'), id", (cutoff,)
        )
    ]


def _relations_at(tx: Tx, end: str) -> tuple[str, ...]:
    rows = tx.execute("SELECT id FROM relations WHERE json_extract(data, '$.from') = ? OR json_extract(data, '$.to') = ? ORDER BY id", (end, end))
    return tuple(relation_id for (relation_id,) in rows)


def _expire(tx: Tx, item_id: str, cutoff: str, now: datetime) -> Expired | None:
    """Tombstone the Item and what goes with it, if it is still in the trash since before cutoff and has no open record."""
    item = EntityRef(Entity.ITEM, item_id)
    if not _in_the_trash_since_before(store.get(tx, item), cutoff):
        return None
    records = conflict_records.expire_with(tx, item)
    if records is None:
        return None
    end = f"{Entity.ITEM.value}:{item_id}"
    relations = _relations_at(tx, end)
    for relation_id in relations:
        store.write(tx, EntityRef(Entity.RELATION, relation_id), None)
    store.write(tx, item, None)
    audit.record(tx, AuditEvent.TRASH_EXPIRED, at=now, subject=end, details={"relation_ids": list(relations), "conflict_record_ids": list(records)})
    return Expired(item_id, relations, records)


async def expire(db: Database, *, now: datetime, trash_after: timedelta = DEFAULT_TRASH_AFTER) -> list[Expired]:
    """Let go of every Item deleted more than trash_after before now that has no open ConflictRecord; what went."""
    cutoff = instant(now - trash_after)
    expired = []
    for item_id in await db.read(partial(_due, cutoff=cutoff)):
        gone = await db.write(partial(_expire, item_id=item_id, cutoff=cutoff, now=now))
        if gone is not None:
            expired.append(gone)
    return expired
