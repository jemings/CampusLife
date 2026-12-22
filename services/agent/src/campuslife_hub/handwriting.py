"""layer.save, layer.adopt and layer.resolve (#17 decisions 1, 13 and 14, D42): the one place that writes annotation layers.

The rules, their table and what must hold in any order are HARNESS.md "레이어 op의 적용 규칙". Handwriting cannot be made
again, so no answer here drops a stroke: a save that fits no layer of its Device is kept as a sibling of the root. A layer
is drawn when its row has no adopted_by; a root is a drawn layer without conflict_of, and conflict_of only names roots.
"""

from __future__ import annotations

import json
from collections.abc import Iterable
from dataclasses import dataclass

from . import store
from .blobs import has_blob, was_purged
from .clock import now_instant
from .db import Snapshot, Tx
from .devices import DeviceId
from .outcomes import Applied, Outcome, Reason, Rejected, Retry
from .store import Entity, EntityRef
from .strokes import Ink, NoInk


@dataclass(frozen=True)
class Page:
    """What handwriting is on: a layer never moves to another."""

    target_blob_sha256: str
    number: int


def _listed(values: Iterable[str]) -> str:
    return json.dumps(sorted(values))


def _get(tx: Tx, layer_id: str) -> dict | None:
    return store.get(tx, EntityRef(Entity.ANNOTATION_LAYER, layer_id))


def _was_purged(tx: Tx, layer_id: str) -> bool:
    return tx.execute("SELECT 1 FROM purged_annotation_layers WHERE id = ?", (layer_id,)).fetchone() is not None


def _page_of(tx: Tx, layer_id: str) -> Page | None:
    """The page of a layer the Hub holds or a layer.resolve removed; None for any other id."""
    row = tx.execute(
        "SELECT target_blob_sha256, page_number FROM annotation_layers WHERE id = :id"
        " UNION ALL SELECT target_blob_sha256, page_number FROM lost_annotation_layers WHERE id = :id", {"id": layer_id}
    ).fetchone()
    return None if row is None else Page(*row)


def _was_held(tx: Tx, layer_id: str) -> bool:
    return _page_of(tx, layer_id) is not None or _was_purged(tx, layer_id)


def _root_of(tx: Tx, layer_id: str) -> str:
    """The root a held or lost layer leads to: what it lost to, what adopted it, what it is a sibling of, to the end."""
    while True:
        lost = tx.execute("SELECT lost_to FROM lost_annotation_layers WHERE id = ?", (layer_id,)).fetchone()
        if lost is not None:
            [layer_id] = lost
            continue
        row = _get(tx, layer_id)
        onward = row.get("adopted_by") or row.get("conflict_of")
        if onward is None:
            return layer_id
        layer_id = onward


def _write_revision(tx: Tx, layer: dict) -> None:
    """Store a layer with a revision of its own: a new layer, or new strokes or a new drawing of one."""
    rev = store.write(tx, EntityRef(Entity.ANNOTATION_LAYER, layer["id"]), layer)
    tx.execute(
        "INSERT INTO annotation_layer_revisions (id, rev, strokes_blob, drawing_blob, has_ink, saved_at) VALUES (?, ?, ?, ?, ?, ?)",
        (layer["id"], rev, layer["strokes_blob"], layer["drawing_blob"], layer["has_ink"], now_instant()),
    )


def _refused(tx: Tx, sent: dict, ink: Ink | NoInk) -> Outcome | None:
    """Why a save is not applied, in the order HARNESS gives; None when it is."""
    if _was_purged(tx, sent["id"]):
        return Rejected(Reason.DELETED)
    target = sent["target_blob_sha256"]
    page = _page_of(tx, sent["id"])
    if page is not None and page != Page(target, sent["page_number"]):
        return Rejected(Reason.ID_REUSE)
    if not has_blob(tx, target) and was_purged(tx, target):
        return Rejected(Reason.LINK_TARGET_MISSING)
    missing = {sha256 for sha256 in (target, sent["drawing_blob"], sent["strokes_blob"]) if not has_blob(tx, sha256)}
    if ink is NoInk.ABSENT:
        missing.add(sent["strokes_blob"])
    if missing:
        return Retry(tuple(sorted(missing)))
    return Rejected(Reason.SCHEMA) if ink is NoInk.UNREADABLE else None


def _continued(tx: Tx, layer_id: str, root: str, device: DeviceId, base_strokes: str | None) -> dict | None:
    """The layer a save of layer_id goes on in: that layer, or of the root and its siblings the one with the smallest id,
    drawn, the Device's own and holding the strokes the save was written over."""
    def goes_on(layer: dict) -> bool:
        return "adopted_by" not in layer and layer["author_device_id"] == device and layer["strokes_blob"] == base_strokes

    named = _get(tx, layer_id)
    if named is not None and goes_on(named):
        return named
    rows = tx.execute("SELECT data FROM annotation_layers WHERE id = :root OR conflict_of = :root ORDER BY id", {"root": root})
    return next((layer for (data,) in rows if goes_on(layer := json.loads(data))), None)


def save(tx: Tx, mutation: dict, device: DeviceId, ink: Ink | NoInk) -> Outcome:
    """layer.save: a new layer for an id the Hub never held, the revision after base_strokes of a layer of the Device's, or
    else a sibling of the root. ink is what strokes.look read before this transaction; a strokes_blob that came after it
    looked is asked for again."""
    sent = mutation["layer"]
    refused = _refused(tx, sent, ink)
    if refused is not None:
        return refused
    revision = {"drawing_blob": sent["drawing_blob"], "strokes_blob": sent["strokes_blob"], "has_ink": ink.any}
    if _page_of(tx, sent["id"]) is None:
        _write_revision(tx, {**sent, **revision, "author_device_id": device})
        return Applied()
    root = _root_of(tx, sent["id"])
    layer = _continued(tx, sent["id"], root, device, mutation["base_strokes"])
    if layer is not None:
        _write_revision(tx, {**layer, **revision})
        return Applied()
    sibling = mutation["mutation_id"]
    if _was_held(tx, sibling):
        return Rejected(Reason.ID_REUSE)
    _write_revision(tx, {**sent, **revision, "id": sibling, "author_device_id": device, "conflict_of": root})
    return Applied()


def _without(layer: dict, member: str) -> dict:
    return {name: value for name, value in layer.items() if name != member}


def _put(tx: Tx, layer: dict) -> None:
    """Store a layer whose links to other layers alone changed."""
    store.write(tx, EntityRef(Entity.ANNOTATION_LAYER, layer["id"]), layer)


def _move_siblings(tx: Tx, old_root: str, root: str) -> None:
    for (data,) in tx.execute("SELECT data FROM annotation_layers WHERE conflict_of = ? ORDER BY id", (old_root,)).fetchall():
        _put(tx, {**json.loads(data), "conflict_of": root})


def _last_of_lost(tx: Tx, layer_id: str) -> dict:
    """A layer a layer.resolve removed as it last was, without its author and links."""
    page = _page_of(tx, layer_id)
    strokes, drawing, has_ink = tx.execute(
        "SELECT strokes_blob, drawing_blob, has_ink FROM annotation_layer_revisions WHERE id = ? ORDER BY rev DESC LIMIT 1", (layer_id,)
    ).fetchone()
    return {
        "target_blob_sha256": page.target_blob_sha256, "page_number": page.number, "drawing_blob": drawing, "strokes_blob": strokes, "has_ink": bool(has_ink),
    }


def adopt(tx: Tx, mutation: dict, device: DeviceId) -> Outcome:
    """layer.adopt: a copy of the source as the caller's own, which goes on in its place. A source no longer drawn is
    copied beside the root it leads to. The copy of a purged one is refused, and its id with it, so that no later save of
    the copy brings the destroyed ink back."""
    source_id, copy_id = mutation["source_id"], mutation["id"]
    if _was_held(tx, copy_id):
        return Rejected(Reason.ID_REUSE)
    if _was_purged(tx, source_id):
        tx.execute("INSERT INTO purged_annotation_layers (id) VALUES (?)", (copy_id,))
        return Rejected(Reason.DELETED)
    if _page_of(tx, source_id) is None:
        return Rejected(Reason.LINK_TARGET_MISSING)
    source = _get(tx, source_id)
    own = {"id": copy_id, "author_device_id": device}
    if source is None:
        _write_revision(tx, {**_last_of_lost(tx, source_id), **own, "conflict_of": _root_of(tx, source_id)})
    elif "adopted_by" in source:
        _write_revision(tx, {**_without(source, "adopted_by"), **own, "conflict_of": _root_of(tx, source_id)})
    else:
        _write_revision(tx, {**source, **own})
        _put(tx, {**_without(source, "conflict_of"), "adopted_by": copy_id})
        _move_siblings(tx, source_id, copy_id)
    return Applied()


def resolve(tx: Tx, mutation: dict, device: DeviceId) -> Outcome:
    """layer.resolve: the user's answer, when the two layers are still the conflict the user saw. Otherwise nothing
    changes, and the conflict that is left asks again."""
    sibling, original = _get(tx, mutation["sibling_id"]), _get(tx, mutation["original_id"])
    if sibling is None or original is None or sibling.get("conflict_of") != original["id"]:
        return Applied()
    if (sibling["strokes_blob"], original["strokes_blob"]) != (mutation["sibling_strokes"], mutation["original_strokes"]):
        return Applied()
    if mutation["keep"] != "original":
        _put(tx, _without(sibling, "conflict_of"))
    if mutation["keep"] != "both":
        stays, lost = (sibling, original) if mutation["keep"] == "sibling" else (original, sibling)
        _move_siblings(tx, lost["id"], stays["id"])
        tx.execute(
            "INSERT INTO lost_annotation_layers (id, lost_to, target_blob_sha256, page_number) VALUES (?, ?, ?, ?)",
            (lost["id"], stays["id"], lost["target_blob_sha256"], lost["page_number"]),
        )
        store.write(tx, EntityRef(Entity.ANNOTATION_LAYER, lost["id"]), None)
    return Applied()


_ON_PAGES = "SELECT id, target_blob_sha256, page_number FROM annotation_layers UNION ALL SELECT id, target_blob_sha256, page_number FROM lost_annotation_layers"


def pages_on(runner: Tx | Snapshot, targets: Iterable[str]) -> set[Page]:
    """The pages of the PDFs that have, or had, handwriting."""
    rows = runner.execute(
        f"SELECT DISTINCT target_blob_sha256, page_number FROM ({_ON_PAGES}) WHERE target_blob_sha256 IN (SELECT value FROM json_each(?))", (_listed(targets),)
    )
    return {Page(*row) for row in rows}


def pages_holding(runner: Tx | Snapshot, sha256: str) -> set[Page]:
    """The pages a layer of which had the Blob as its strokes or drawing."""
    rows = runner.execute(
        f"SELECT DISTINCT target_blob_sha256, page_number FROM ({_ON_PAGES}) WHERE id IN"
        " (SELECT id FROM annotation_layer_revisions WHERE strokes_blob = :sha256 OR drawing_blob = :sha256)", {"sha256": sha256}
    )
    return {Page(*row) for row in rows}


@dataclass(frozen=True)
class Unkept:
    pdf: str
    pages: int
    last_saved_at: str


def unkept_summaries(runner: Tx | Snapshot) -> list[Unkept]:
    """The unkept_pdfs, the one last written on first."""
    found = []
    for pdf in unkept_pdfs(runner):
        pages = pages_on(runner, [pdf])
        (last,) = runner.execute(
            "SELECT max(saved_at) FROM annotation_layer_revisions WHERE id IN (SELECT value FROM json_each(?))", (_listed(layers_on(runner, pages)),)
        ).fetchone()
        found.append(Unkept(pdf, len(pages), last))
    return sorted(found, key=lambda each: (each.last_saved_at, each.pdf), reverse=True)


def unkept_pdfs(runner: Tx | Snapshot) -> set[str]:
    """The PDFs handwriting is on that no Attachment and no Artifact holds: an app brought them back after a restore."""
    rows = runner.execute(
        "SELECT DISTINCT target_blob_sha256 FROM annotation_layers AS layer"
        " WHERE NOT EXISTS (SELECT 1 FROM attachments WHERE blob_sha256 = layer.target_blob_sha256)"
        " AND NOT EXISTS (SELECT 1 FROM artifacts WHERE content_blob = layer.target_blob_sha256)"
    )
    return {sha256 for (sha256,) in rows}


def pdfs_under(runner: Tx | Snapshot, sha256: str) -> set[str]:
    """The PDFs a layer that had the Blob as its strokes or drawing is on, for what holds of a PDF and so of its ink."""
    return {page.target_blob_sha256 for page in pages_holding(runner, sha256)}


def layers_on(runner: Tx | Snapshot, pages: Iterable[Page]) -> set[str]:
    """Every layer ever kept on the pages, drawn or not. Layers only lead to layers of their own page, so what is left
    elsewhere leads to none of these."""
    return {
        layer_id
        for page in pages
        for (layer_id,) in runner.execute(f"SELECT id FROM ({_ON_PAGES}) WHERE target_blob_sha256 = ? AND page_number = ?", (page.target_blob_sha256, page.number))
    }


def payloads_of(runner: Tx | Snapshot, layers: Iterable[str]) -> set[str]:
    """The strokes and drawing Blobs of every revision of the layers."""
    rows = runner.execute("SELECT strokes_blob, drawing_blob FROM annotation_layer_revisions WHERE id IN (SELECT value FROM json_each(?))", (_listed(layers),))
    return {sha256 for row in rows for sha256 in row}


def destroy(tx: Tx, layers: Iterable[str]) -> None:
    """Remove the layers with their history, for a purge, and remember their ids, so that no late op brings them back."""
    for layer_id in sorted(layers):
        if _get(tx, layer_id) is not None:
            store.write(tx, EntityRef(Entity.ANNOTATION_LAYER, layer_id), None)
        tx.execute("DELETE FROM lost_annotation_layers WHERE id = ?", (layer_id,))
        tx.execute("DELETE FROM annotation_layer_revisions WHERE id = ?", (layer_id,))
        tx.execute("INSERT INTO purged_annotation_layers (id) VALUES (?)", (layer_id,))
