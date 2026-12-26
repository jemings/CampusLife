"""The Mutation applier (D1, D18, E6): the only write path for user data.

Sync, the local UI and local import all call `apply`. Every Mutation is checked
by `campuslife_contracts.validate()` here and nowhere else; each runs in its own
transaction, and a result other than retry is remembered under its mutation_id
for RESULT_RETENTION, so a resend gets the first answer back.
"""

from __future__ import annotations

import json
from collections.abc import Callable, Iterable, Sequence
from dataclasses import dataclass
from datetime import datetime, timedelta

from campuslife_contracts import Rule, RuleViolation, Violation, contract_root, validate

from . import handwriting, page_matches, strokes
from .blobs import BlobStore
from .capture_commit import commit_capture
from .clock import instant, now_instant
from .db import Database, Snapshot, Tx
from .devices import DeviceId
from .outcomes import Outcome, Reason, Rejected, outcome_json
from .suggestions import accept, dismiss
from .user_data import create, delete, patch, resolve, restore

REASON_BY_RULE: dict[Rule, Reason] = {Rule.NFC: Reason.NOT_CANONICAL, Rule.OWNER: Reason.OWNER}
"""Rules with a reason of their own; every other violation, and any rule added later, is schema."""

REASON_PRECEDENCE = (Reason.SCHEMA, Reason.OWNER, Reason.NOT_CANONICAL)
"""When violations map to several reasons, the first of these that occurs is the answer."""

RESULT_RETENTION = timedelta(days=90)


class NoMutationId(ValueError):
    """A batch entry has no mutation_id a result could carry; the whole batch is malformed."""


class UnsupportedOp(ValueError):
    """A batch entry names a contract op this Hub does not apply yet; the batch is refused untouched."""


def reason_for(violations: Iterable[Violation]) -> Reason:
    reasons = {
        REASON_BY_RULE.get(violation.rule, Reason.SCHEMA) if isinstance(violation, RuleViolation) else Reason.SCHEMA
        for violation in violations
    }
    return next(reason for reason in REASON_PRECEDENCE if reason in reasons)


Handler = Callable[[Tx, dict, DeviceId], Outcome]

HANDLERS: dict[str, Handler] = {
    "create": create,
    "patch": patch,
    "delete": delete,
    "restore": restore,
    "suggestion.accept": accept,
    "suggestion.dismiss": dismiss,
    "conflict.resolve": resolve,
    "layer.adopt": handwriting.adopt,
    "layer.resolve": handwriting.resolve,
}
"""The ops that need nothing but the database. LAYER_SAVE and CAPTURE_COMMIT take what _look saw of their Blobs too."""

LAYER_SAVE = "layer.save"
LAYER_OPS = (LAYER_SAVE, "layer.adopt", "layer.resolve")
CAPTURE_COMMIT = "capture.commit"


def applied_ops() -> list[str]:
    """The ops this Hub applies, which GET /v1/hub lists."""
    return sorted([*HANDLERS, LAYER_SAVE, CAPTURE_COMMIT])


CONTRACT_OPS = frozenset(
    json.loads((contract_root() / "schemas" / "mutation" / "mutation.json").read_text(encoding="utf-8"))["properties"]["op"]["enum"]
)


def _mutation_id(mutation: object) -> str:
    identifier = mutation.get("mutation_id") if isinstance(mutation, dict) else None
    if not isinstance(identifier, str) or validate("common/uuid", identifier):
        raise NoMutationId(f"no UUIDv4 mutation_id in {mutation!r:.200}")
    return identifier


def _refuse_unapplied_op(raw_mutation: dict, blobs: BlobStore | None) -> None:
    op = raw_mutation.get("op")
    if isinstance(op, str) and op in CONTRACT_OPS and op not in applied_ops():
        raise UnsupportedOp(f"this Hub does not apply op {op} yet")
    if op == LAYER_SAVE and blobs is None:
        raise UnsupportedOp(f"this caller of apply gave no Blob store to read the strokes of a {op} from")


@dataclass(frozen=True)
class _Looked:
    """What the Blob store held of a Mutation's Blobs before its transaction."""

    no_file: frozenset[str] = frozenset()
    ink: strokes.Ink | strokes.NoInk | None = None
    """Of a layer.save alone."""


def _blobs_of(mutation: dict) -> list[str]:
    if mutation["op"] == LAYER_SAVE:
        return [mutation["layer"][member] for member in ("target_blob_sha256", "drawing_blob", "strokes_blob")]
    if mutation["op"] == CAPTURE_COMMIT:
        return [attachment["blob_sha256"] for attachment in mutation["capture"]["attachments"]]
    return []


def _decide(tx: Tx, mutation: dict, violations: list[Violation], device: DeviceId, looked: _Looked) -> Outcome:
    if violations:
        return Rejected(reason_for(violations))
    if mutation["op"] == LAYER_SAVE:
        return handwriting.save(tx, mutation, device, looked.ink, looked.no_file)
    if mutation["op"] == CAPTURE_COMMIT:
        return commit_capture(tx, mutation["capture"], device, looked.no_file)
    return HANDLERS[mutation["op"]](tx, mutation, device)


def first_result(at: Snapshot | Tx, mutation_id: str) -> dict | None:
    """The result remembered for mutation_id; None when it was never applied, ended in retry, or was forgotten after
    RESULT_RETENTION."""
    recorded = at.execute("SELECT result FROM applied_mutations WHERE mutation_id = ?", (mutation_id,)).fetchone()
    return None if recorded is None else json.loads(recorded[0])


def _duplicate(mutation_id: str, original: dict) -> dict:
    return {"mutation_id": mutation_id, "result": "duplicate", "original": original}


def _apply_one(tx: Tx, mutation_id: str, mutation: dict, violations: list[Violation], device: DeviceId, looked: _Looked) -> dict:
    original = first_result(tx, mutation_id)
    if original is not None:
        return _duplicate(mutation_id, original)
    result = {"mutation_id": mutation_id, **outcome_json(_decide(tx, mutation, violations, device, looked))}
    if result["result"] != "retry":
        tx.execute(
            "INSERT INTO applied_mutations (mutation_id, device_id, result, applied_at) VALUES (?, ?, ?, ?)",
            (mutation_id, device, json.dumps(result, ensure_ascii=False), now_instant()),
        )
    return result


async def apply(db: Database, batch: Sequence[object], device: DeviceId, *, blobs: BlobStore | None = None) -> list[dict]:
    """One result per Mutation in order; after the first retry the rest are not_attempted.

    A batch with an entry no result can describe raises before anything is written. blobs is where the files of a
    layer.save and a capture.commit are looked for; a caller that sends no layer.save and stored the files itself leaves it
    out. Strokes are read before the save's transaction, not in it: they may be 32 MiB of a device's own, and the Hub has
    one writer. Each strokes Blob is read once for the whole batch, which may name one 200 times. A Mutation with a
    remembered result reads nothing, so a batch that outlasts the app's patience gets further each time it is sent.
    """
    mutation_ids = [_mutation_id(mutation) for mutation in batch]
    for mutation in batch:
        _refuse_unapplied_op(mutation, blobs)
    results: list[dict] = []
    read: dict[str, strokes.Ink | strokes.NoInk] = {}

    async def look(mutation: dict) -> _Looked:
        if blobs is None:
            return _Looked()
        no_file = await blobs.without_file(_blobs_of(mutation))
        if mutation["op"] != LAYER_SAVE:
            return _Looked(no_file)
        named = mutation["layer"]["strokes_blob"]
        if named not in read:
            read[named] = await strokes.look(blobs, named)
        return _Looked(no_file, read[named])

    for mutation_id, mutation in zip(mutation_ids, batch, strict=True):
        if results and results[-1]["result"] in ("retry", "not_attempted"):
            results.append({"mutation_id": mutation_id, "result": "not_attempted"})
            continue
        original = await db.read(lambda snap: first_result(snap, mutation_id))
        if original is not None:
            results.append(_duplicate(mutation_id, original))
            continue
        violations = validate("mutation/mutation", mutation)
        looked = _Looked() if violations else await look(mutation)
        results.append(await db.write(lambda tx: _apply_one(tx, mutation_id, mutation, violations, device, looked)))
    if any(result["result"] == "applied" for result in results):
        await page_matches.plan(db)
    return results


async def forget_old_results(db: Database, now: datetime) -> None:
    """Drop the results recorded more than RESULT_RETENTION before `now` (D18).

    An older resend is judged again. A create of an Item, a Tag or a recall compares with its first payload
    and a patch with the row, so neither applies twice; a delete, a restore and a Relation create
    have nothing to compare with and apply again. A layer.save that made or changed its layer is judged by the layer as it
    is by then, which as a rule keeps the same strokes once more, as a sibling. One that became a sibling is refused with
    id_reuse, as its mutation_id is that layer's id, and so is a layer.adopt, whose copy exists: the app shows a refusal
    although the Hub has the handwriting. None takes ink away. Accepted: on a single-user Hub an Outbox that could not
    send for that long is rare.
    """
    cutoff = instant(now - RESULT_RETENTION)
    await db.write(lambda tx: tx.execute("DELETE FROM applied_mutations WHERE applied_at < ?", (cutoff,)))
