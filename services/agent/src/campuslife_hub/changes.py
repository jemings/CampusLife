"""The changes feed body (D3, E18): current state of every row above a cursor."""

from __future__ import annotations

import json

from .db import Snapshot
from .identity import read_identity
from .store import Entity, EntityRef, get


PAGE_MAX_BYTES = 16 * 1024 * 1024


def _serialized_size(change: dict) -> int:
    return len(json.dumps(change, ensure_ascii=False, separators=(",", ":")).encode())


def page(snap: Snapshot, since: int, limit: int) -> dict:
    identity = read_identity(snap)
    rows = snap.execute(
        "SELECT entity, id, rev, deleted FROM sync_index WHERE rev > ? ORDER BY rev LIMIT ?",
        (since, limit + 1),
    ).fetchall()
    changes = []
    total = 0
    for entity, identifier, rev, deleted in rows[:limit]:
        change = {"entity": entity, "id": identifier, "rev": rev, "deleted": bool(deleted)}
        if not deleted:
            change["data"] = get(snap, EntityRef(Entity(entity), identifier))
        total += _serialized_size(change)
        if changes and total > PAGE_MAX_BYTES:
            break
        changes.append(change)
    return {
        "hub_id": identity.hub_id,
        "epoch": identity.epoch,
        "changes": changes,
        "next_since": changes[-1]["rev"] if changes else since,
        "has_more": len(rows) > len(changes),
    }
