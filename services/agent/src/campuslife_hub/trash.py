"""Trash expiry (D18, D24 decision 9): an Item deleted longer ago than the trash period goes for good.

A delete only puts an Item in the trash (deleted_at), where a restore takes it back out. Once the period has passed,
the Item, every Relation with it at either end, its ConflictRecords and a flashcard's recalls are tombstoned in one transaction, and the
audit log gets a trash_expired entry naming them. An Item with an open record stays in the trash until the user
resolves it (D24 decision 2). On a Hub restored from a backup, an Item the trash held before the restore also stays
until RESEND_WINDOW after the restore: until then a device may send again a restore of it it sent after the backup
(D24 decision 5). Each Item goes in a transaction of its own, which alone judges whether it goes, so a round that
stops partway leaves whole Items behind, and the next round finds just those still in the trash.
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timedelta
from functools import partial

from . import audit, conflict_records, identity, recalls, store
from .audit import AuditEvent
from .backup import RESEND_WINDOW
from .clock import instant
from .db import Database, Snapshot, Tx
from .store import Entity, EntityRef

DEFAULT_TRASH_AFTER = timedelta(days=30)
MAX_TRASH_AFTER = timedelta(days=3650)


@dataclass(frozen=True)
class Expired:
    """An Item that left the trash for good, with the Relations, ConflictRecords and recalls that went with it."""

    item: str
    relations: tuple[str, ...]
    conflict_records: tuple[str, ...]
    recalls: tuple[str, ...] = ()


@dataclass(frozen=True)
class _Due:
    """When an Item in the trash may go: deleted before cutoff, and, if the Hub was restored at restored_at and the
    Item was deleted by then, only once restored_at is before resend_cutoff."""

    cutoff: str
    restored_at: str | None
    resend_cutoff: str

    @classmethod
    def at(cls, runner: Tx | Snapshot, now: datetime, trash_after: timedelta) -> _Due:
        return cls(instant(now - trash_after), identity.restored_at(runner), instant(now - RESEND_WINDOW))

    def lets_go(self, row: dict | None) -> bool:
        if row is None or "deleted_at" not in row or row["deleted_at"] >= self.cutoff:
            return False
        held_before_the_restore = self.restored_at is not None and row["deleted_at"] <= self.restored_at
        return not held_before_the_restore or self.restored_at < self.resend_cutoff


def _candidates(snap: Snapshot, cutoff: str) -> list[str]:
    """The Items deleted before cutoff, every one _Due may let go among them."""
    return [
        item_id
        for (item_id,) in snap.execute(
            "SELECT id FROM items WHERE json_extract(data, '$.deleted_at') < ? ORDER BY json_extract(data, '$.deleted_at'), id", (cutoff,)
        )
    ]


def _relations_at(tx: Tx, end: str) -> tuple[str, ...]:
    rows = tx.execute("SELECT id FROM relations WHERE json_extract(data, '$.from') = ? OR json_extract(data, '$.to') = ? ORDER BY id", (end, end))
    return tuple(relation_id for (relation_id,) in rows)


def _expire(tx: Tx, item_id: str, now: datetime, trash_after: timedelta) -> Expired | None:
    """Tombstone the Item and what goes with it, if it is due to go and has no open record."""
    item = EntityRef(Entity.ITEM, item_id)
    if not _Due.at(tx, now, trash_after).lets_go(store.get(tx, item)):
        return None
    records = conflict_records.expire_with(tx, item)
    if records is None:
        return None
    end = f"{Entity.ITEM.value}:{item_id}"
    relations = _relations_at(tx, end)
    reviews = recalls.ids_of(tx, [item_id])
    for entity, ids in ((Entity.RELATION, relations), (Entity.RECALL, reviews)):
        for identifier in ids:
            store.write(tx, EntityRef(entity, identifier), None)
    store.write(tx, item, None)
    details = {"relation_ids": list(relations), "conflict_record_ids": list(records), "recall_ids": list(reviews)}
    audit.record(tx, AuditEvent.TRASH_EXPIRED, at=now, subject=end, details=details)
    return Expired(item_id, relations, records, reviews)


async def expire(db: Database, *, now: datetime, trash_after: timedelta = DEFAULT_TRASH_AFTER) -> list[Expired]:
    """Let go of every Item deleted more than trash_after before now that has no open ConflictRecord and that a restore
    of the Hub does not keep; what went."""
    expired = []
    for item_id in await db.read(partial(_candidates, cutoff=instant(now - trash_after))):
        gone = await db.write(partial(_expire, item_id=item_id, now=now, trash_after=trash_after))
        if gone is not None:
            expired.append(gone)
    return expired
