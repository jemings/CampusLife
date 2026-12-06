"""The changes feed body (D3, E18): current state of every row above a cursor."""

from __future__ import annotations

import json

from . import jobs
from .db import Snapshot
from .identity import read_identity
from .store import Entity, EntityRef, get


PAGE_MAX_BYTES = 16 * 1024 * 1024


def _serialized_size(change: dict) -> int:
    return len(json.dumps(change, ensure_ascii=False, separators=(",", ":")).encode())


def _subjects(snap: Snapshot, entity: Entity, data: dict) -> list[str]:
    """The subjects of the jobs about a row (#8 decision 13): an Attachment's Blob; a Capture itself and its
    Attachments' Blobs; an Item itself. Other rows have none."""
    if entity is Entity.ATTACHMENT:
        return [f"blob:{data['blob_sha256']}"]
    if entity is Entity.CAPTURE:
        held = snap.execute("SELECT blob_sha256 FROM attachments WHERE capture_id = ? ORDER BY id", (data["id"],))
        return [f"capture:{data['id']}", *(f"blob:{sha256}" for (sha256,) in held)]
    if entity is Entity.ITEM:
        return [f"item:{data['id']}"]
    return []


def _with_summary(snap: Snapshot, entity: Entity, data: dict) -> dict:
    """data with the processing_summary the Hub computes as it sends the row, which is stored nowhere."""
    subjects = _subjects(snap, entity, data)
    summary = jobs.summary(snap, subjects) if subjects else None
    return data if summary is None else {**data, "processing_summary": summary}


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
            change["data"] = _with_summary(snap, Entity(entity), get(snap, EntityRef(Entity(entity), identifier)))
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
