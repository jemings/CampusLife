"""ConflictRecords (D18, D24 decisions 1, 2, 6 and 11): what a patch or a conflict.resolve submitted and the Hub did
not write.

One record per Mutation, its id the Mutation's mutation_id, holding the submitted changes of the keys that were not
written as its set sent them. A conflict.resolve refused as deleted keeps none. Open while it carries set, resolved
once it carries resolved instead. Every write goes through store.write, so records reach the changes feed as entity
conflict_record.
"""

from __future__ import annotations

import json
from collections.abc import Iterable
from datetime import UTC, datetime

from campuslife_contracts import effective_cloud_policy

from . import audit, store
from .audit import AuditEvent
from .clock import instant
from .db import Snapshot, Tx
from .devices import DeviceId
from .store import Entity, EntityRef


def keep(tx: Tx, mutation_id: str, target: EntityRef, changes: dict[str, dict], keys: Iterable[str]) -> tuple[str, ...]:
    """Keep the changes of `keys` under mutation_id and return the ids a result names in conflict_record_ids.

    A Mutation has one record for good: when a resend is judged again after its result was forgotten, the record it
    made, open or resolved, stays as it is and is named again; one its entity took with it when it left the trash
    stays a tombstone and is not named.
    """
    kept = {key: changes[key] for key in keys}
    if not kept:
        return ()
    record = EntityRef(Entity.CONFLICT_RECORD, mutation_id)
    if store.ever_written(tx, record):
        return () if store.get(tx, record) is None else (mutation_id,)
    store.write(tx, record, {"id": mutation_id, "entity_ref": f"{target.entity.value}:{target.id}", "set": kept})
    return (mutation_id,)


def target(record: dict) -> EntityRef:
    """The entity the record's changes were sent to."""
    entity, identifier = record["entity_ref"].split(":", 1)
    return EntityRef(Entity(entity), identifier)


def resolve(tx: Tx, record: dict, mutation_id: str, device: DeviceId) -> None:
    """Resolve an open record by mutation_id, sent by device, and audit it; a resolved one stays as the first
    resolution left it."""
    if "set" not in record:
        return
    now = datetime.now(UTC)
    resolved = {"at": instant(now), "mutation_id": mutation_id}
    store.write(tx, EntityRef(Entity.CONFLICT_RECORD, record["id"]), {"id": record["id"], "entity_ref": record["entity_ref"], "resolved": resolved})
    details = {"conflict_record_id": record["id"], "entity_ref": record["entity_ref"], "mutation_id": mutation_id}
    audit.record(tx, AuditEvent.CONFLICT_RESOLVED, at=now, subject=device, details=details)


def _of(runner: Tx | Snapshot, entity_refs: Iterable[str]) -> list[dict]:
    rows = runner.execute(
        "SELECT data FROM conflict_records WHERE json_extract(data, '$.entity_ref') IN (SELECT value FROM json_each(?)) ORDER BY id",
        (json.dumps(list(entity_refs)),),
    ).fetchall()
    return [json.loads(data) for (data,) in rows]


def purge_with(tx: Tx, targets: Iterable[EntityRef]) -> None:
    """A purge of an entity takes its records with it, open or not: the user chose to destroy it (D24 decision 2)."""
    for record in _of(tx, (f"{target.entity.value}:{target.id}" for target in targets)):
        store.write(tx, EntityRef(Entity.CONFLICT_RECORD, record["id"]), None)


def expire_with(tx: Tx, target: EntityRef) -> tuple[str, ...] | None:
    """Tombstone the records of an entity leaving the trash and return their ids; None, writing nothing, while one of
    them is open: a record the user has not settled keeps its entity in the trash (D24 decision 2)."""
    held = _of(tx, [f"{target.entity.value}:{target.id}"])
    if any("set" in record for record in held):
        return None
    for record in held:
        store.write(tx, EntityRef(Entity.CONFLICT_RECORD, record["id"]), None)
    return tuple(record["id"] for record in held)


def open_count(runner: Tx | Snapshot) -> int:
    (count,) = runner.execute("SELECT count(*) FROM conflict_records WHERE json_type(data, '$.set') IS NOT NULL").fetchone()
    return count


def strictest_submitted_cloud_policy(runner: Tx | Snapshot, holder: EntityRef) -> str | None:
    """The strictest cloud_policy an open record of the Attachment or Capture submitted, or None. A submitted null (a
    Capture's value removed) asks for nothing stricter.

    While such a record is open the Hub's value may be looser than one the user asked for, so a provider call takes
    the minimum of the two (D8, D24 decision 11, #187 decision 3).
    """
    submitted = [
        record["set"]["cloud_policy"]["to"] for record in _of(runner, [f"{holder.entity.value}:{holder.id}"])
        if record.get("set", {}).get("cloud_policy", {}).get("to") is not None
    ]
    return effective_cloud_policy(submitted) if submitted else None
