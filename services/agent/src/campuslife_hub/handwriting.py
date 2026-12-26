"""layer.save, layer.adopt, layer.resolve and the carry of carry_ink (#17 decisions 1, 13, 14 and 17, D42): the one place
that writes annotation layers.

The rules, their table and what must hold in any order are HARNESS.md "레이어 op의 적용 규칙" and "필기 이월". Handwriting cannot be made
again, so no answer here drops a stroke: a save that fits no layer of its Device is kept as a sibling of the root. A layer
is drawn when its row has no adopted_by; a root is a drawn layer without conflict_of, and conflict_of only names roots.
"""

from __future__ import annotations

import hashlib
import json
import uuid
from collections.abc import Collection, Iterable, Mapping
from dataclasses import dataclass

from campuslife_contracts import effective_cloud_policy
from campuslife_contracts.material import material

from . import store
from .blobs import has_blob, was_purged
from .clock import now_instant
from .db import Snapshot, Tx
from .devices import DeviceId
from .outcomes import Applied, Outcome, Reason, Rejected, Retry
from .store import Entity, EntityRef
from .strokes import Ink, NoInk


ANNOTATION = "annotation"
"""The kind of a Locator that names strokes (#17 decision 11)."""


@dataclass(frozen=True)
class Page:
    """What handwriting is on: a layer never moves to another."""

    target_blob_sha256: str
    number: int


def _listed(values: Iterable[str]) -> str:
    return json.dumps(sorted(values))


def _get(tx: Tx, layer_id: str) -> dict | None:
    return store.get(tx, EntityRef(Entity.ANNOTATION_LAYER, layer_id))


def _was_purged(tx: Tx | Snapshot, layer_id: str) -> bool:
    return tx.execute("SELECT 1 FROM purged_annotation_layers WHERE id = ?", (layer_id,)).fetchone() is not None


def _page_of(tx: Tx, layer_id: str) -> Page | None:
    """The page of a layer the Hub holds or a layer.resolve removed; None for any other id."""
    row = tx.execute(
        "SELECT target_blob_sha256, page_number FROM annotation_layers WHERE id = :id"
        " UNION ALL SELECT target_blob_sha256, page_number FROM lost_annotation_layers WHERE id = :id", {"id": layer_id}
    ).fetchone()
    return None if row is None else Page(*row)


def _was_held(tx: Tx | Snapshot, layer_id: str) -> bool:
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


def _refused(tx: Tx, sent: dict, ink: Ink | NoInk, no_file: Collection[str]) -> Outcome | None:
    """Why a save is not applied, in the order HARNESS gives; None when it is."""
    if _was_purged(tx, sent["id"]):
        return Rejected(Reason.DELETED)
    target = sent["target_blob_sha256"]
    page = _page_of(tx, sent["id"])
    if page is not None and page != Page(target, sent["page_number"]):
        return Rejected(Reason.ID_REUSE)
    if not has_blob(tx, target) and was_purged(tx, target):
        return Rejected(Reason.LINK_TARGET_MISSING)
    missing = {sha256 for sha256 in (target, sent["drawing_blob"], sent["strokes_blob"]) if sha256 in no_file or not has_blob(tx, sha256)}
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


def save(tx: Tx, mutation: dict, device: DeviceId, ink: Ink | NoInk, no_file: Collection[str]) -> Outcome:
    """layer.save: a new layer for an id the Hub never held, the revision after base_strokes of a layer of the Device's, or
    else a sibling of the root. ink is what strokes.look read before this transaction, and no_file the Blobs that had no
    file then; one that came since is asked for again."""
    sent = mutation["layer"]
    refused = _refused(tx, sent, ink, no_file)
    if refused is not None:
        return refused
    revision = {"drawing_blob": sent["drawing_blob"], "strokes_blob": sent["strokes_blob"], "has_ink": ink.any}
    if _page_of(tx, sent["id"]) is None:
        _write_revision(tx, {**sent, **revision, "author_device_id": device})
        _tie_to_its_source(tx, sent["id"], sent["target_blob_sha256"])
        _tie_its_copies(tx, [sent["id"]], sent["target_blob_sha256"])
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
    _tie_its_copies(tx, [sibling], sent["target_blob_sha256"])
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
        tx.execute(
            "INSERT INTO purged_annotation_layers (id, target_blob_sha256, kept_policy)"
            " SELECT ?, target_blob_sha256, kept_policy FROM purged_annotation_layers WHERE id = ?", (copy_id, source_id),
        )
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
    _tie_its_copies(tx, [copy_id], _page_of(tx, copy_id).target_blob_sha256)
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


@dataclass(frozen=True)
class Carry:
    """The PDF whose handwriting is copied and the other edition it is copied to: two different Blobs."""

    source: str
    target: str


def _carried_id(layer_id: str, target: str) -> str:
    """The UUIDv4 of the copy of a layer on target. It comes from nothing the accept brings, so that every accept, of
    another Suggestion or by a Hub restored from before the first, makes the same one."""
    digest = hashlib.sha256(f"carry_ink {layer_id} {target}".encode()).digest()
    return str(uuid.UUID(bytes=digest[:16], version=4))


def _tie(tx: Tx, source: str, target: str, left: str | None = None) -> None:
    """Have the ink on the target take the source's policy from now on, and left, what a purge of the source left, made no
    looser by what an earlier one did. A PDF is not tied to itself."""
    if source == target:
        return
    row = tx.execute("SELECT kept_policy FROM carried_ink WHERE source = ? AND target = ?", (source, target)).fetchone()
    policies = [each for each in (left, *(row or ())) if each is not None]
    kept = effective_cloud_policy(policies) if policies else None
    tx.execute("INSERT OR REPLACE INTO carried_ink (source, target, kept_policy) VALUES (?, ?, ?)", (source, target, kept))


_EVER_HELD = (
    "SELECT id, target_blob_sha256, NULL, 0 FROM annotation_layers UNION ALL SELECT id, target_blob_sha256, NULL, 0 FROM lost_annotation_layers"
    " UNION ALL SELECT id, target_blob_sha256, kept_policy, 1 FROM purged_annotation_layers WHERE target_blob_sha256 IS NOT NULL"
)


def _tie_to_its_source(tx: Tx, layer_id: str, pdf: str) -> None:
    """A new layer whose id is that of a copy is one, whether or not an accept made it: a Hub restored from before the accept
    gets the save on the copy without it. It is tied to the PDF of the layer it is of and, as a purge ended the ties of a
    copy between, to those of all that one came from."""
    held = tx.execute(_EVER_HELD).fetchall()
    of, on = layer_id, pdf
    source = pdf
    while True:
        found = next((row for row in held if _carried_id(row[0], on) == of), None)
        if found is None:
            return
        of, on, left, _ = found
        if on != pdf:
            source = on
        # ink that is back on the PDF it was once purged from: what that purge left holds by the tie it came through
        _tie(tx, source, pdf, left)


def _tie_its_copies(tx: Tx, layers: Collection[str], pdf: str) -> None:
    """The other order: the copies of new layers of the PDF that are here already. Where one was purged, what its PDF was
    carried on to is tied, as the purge would have done."""
    held = {layer_id: (on, bool(is_purged)) for layer_id, on, _, is_purged in tx.execute(_EVER_HELD)}
    pdfs = {on for on, _ in held.values()}
    copies = {held[copy_id] for of in layers for target in pdfs if (copy_id := _carried_id(of, target)) in held}
    for target, is_purged in copies:
        onto = tx.execute("SELECT target FROM carried_ink WHERE source = ?", (target,)).fetchall() if is_purged else [(target,)]
        for (each,) in onto:
            _tie(tx, pdf, each)


def _drawn_with_ink(runner: Tx | Snapshot, pdf: str) -> list[dict]:
    """The layers a carry from the PDF copies, erased ones left out: the roots first, as a sibling's copy names its root's."""
    rows = runner.execute(
        "SELECT data FROM annotation_layers WHERE target_blob_sha256 = ? AND json_extract(data, '$.has_ink')"
        " AND json_extract(data, '$.adopted_by') IS NULL ORDER BY conflict_of IS NOT NULL, page_number, id", (pdf,)
    )
    return [json.loads(data) for (data,) in rows.fetchall()]


def carry(tx: Tx, asked: Carry) -> None:
    """Copy each layer drawn with ink on the source to its page of the target, as its author's own, and tie the ink on the
    target to the source's policy (carried_onto), whatever was copied. A copy the Hub ever held is left as it is now, gone
    included."""
    layers = _drawn_with_ink(tx, asked.source)
    if layers:
        _tie(tx, asked.source, asked.target)
    copies: list[str] = []
    for layer in layers:
        copy_id = _carried_id(layer["id"], asked.target)
        if _was_held(tx, copy_id):
            continue
        links = {}
        if "conflict_of" in layer:
            root = _carried_id(layer["conflict_of"], asked.target)
            links = {"conflict_of": _root_of(tx, root)} if _was_held(tx, root) and not _was_purged(tx, root) else {}
        _write_revision(tx, {**_without(layer, "conflict_of"), "id": copy_id, "target_blob_sha256": asked.target, **links})
        copies.append(copy_id)
    _tie_its_copies(tx, copies, asked.target)


@dataclass(frozen=True)
class ToCarry:
    """What a carry would do now, by page number."""

    copies: tuple[int, ...]
    skips: tuple[int, ...]
    """The pages with ink none of which it copies: the Hub held each copy before."""


def to_carry(runner: Tx | Snapshot, asked: Carry) -> ToCarry:
    drawn = [(layer["page_number"], _was_held(runner, _carried_id(layer["id"], asked.target))) for layer in _drawn_with_ink(runner, asked.source)]
    copies = {page for page, held in drawn if not held}
    return ToCarry(tuple(sorted(copies)), tuple(sorted({page for page, _ in drawn} - copies)))


def carried_pages(runner: Tx | Snapshot, asked: Carry) -> set[int]:
    """The pages of the target that got a copy from the source and still have a layer, whatever became of the copy."""
    sources = runner.execute("SELECT id FROM annotation_layers WHERE target_blob_sha256 = ?", (asked.source,)).fetchall()
    rows = runner.execute("SELECT DISTINCT page_number FROM annotation_layers WHERE id IN (SELECT value FROM json_each(?))",
                          (_listed(_carried_id(layer_id, asked.target) for (layer_id,) in sources),))
    return {page for (page,) in rows}


def carried_onto(runner: Tx | Snapshot, pdfs: Iterable[str]) -> list[tuple[str, str | None]]:
    """The PDFs ink was carried from onto any of the PDFs, theirs too and so on to the first, each with the policy a purge of
    it left."""
    return runner.execute(
        "WITH RECURSIVE behind (source, kept) AS ("
        "SELECT source, kept_policy FROM carried_ink WHERE target IN (SELECT value FROM json_each(?))"
        " UNION SELECT carried_ink.source, kept_policy FROM behind JOIN carried_ink ON target = behind.source"
        ") SELECT source, kept FROM behind ORDER BY source, kept", (_listed(pdfs),),
    ).fetchall()


def carried_from(runner: Tx | Snapshot, pdfs: Collection[str]) -> dict[str, set[str]]:
    """Which other PDFs ink was carried to straight from each of the PDFs, those carried nowhere left out."""
    found: dict[str, set[str]] = {}
    rows = runner.execute("SELECT source, target FROM carried_ink WHERE source IN (SELECT value FROM json_each(:pdfs))"
                          " AND target NOT IN (SELECT value FROM json_each(:pdfs))", {"pdfs": _listed(pdfs)})
    for source, target in rows:
        found.setdefault(source, set()).add(target)
    return found


def pdfs_ever_inked(runner: Tx | Snapshot, pdfs: Collection[str]) -> set[str]:
    """Those of the PDFs a layer was ever on, purged ones too, so every one ink was carried from."""
    rows = runner.execute(f"SELECT DISTINCT target_blob_sha256 FROM ({_EVER_HELD}) WHERE target_blob_sha256 IN (SELECT value FROM json_each(?))",
                          (_listed(pdfs),))
    return {pdf for (pdf,) in rows}


def end_carries(tx: Tx, purged: Collection[str], left: Mapping[str, str]) -> None:
    """For a purge, once the layers are gone: the carries onto a purged PDF are over, those from one hold by left, the policy
    each source leaves, and what came through it holds what it went on to straight."""
    through = tx.execute(
        "WITH RECURSIVE behind (source, kept, target) AS ("
        "SELECT source, kept_policy, target FROM carried_ink WHERE source IN (SELECT value FROM json_each(?))"
        " UNION SELECT carried_ink.source, kept_policy, behind.target FROM behind JOIN carried_ink ON carried_ink.target = behind.source"
        ") SELECT source, target, kept FROM behind", (_listed(purged),),
    ).fetchall()
    for source, target, kept in through:
        _tie(tx, source, target, kept)
    tx.execute("DELETE FROM carried_ink WHERE target IN (SELECT value FROM json_each(?))", (_listed(purged),))
    for source, policy in left.items():
        for (target,) in tx.execute("SELECT target FROM carried_ink WHERE source = ?", (source,)).fetchall():
            _tie(tx, source, target, policy)
        for (kept,) in tx.execute("SELECT DISTINCT kept_policy FROM purged_annotation_layers WHERE target_blob_sha256 = ?", (source,)).fetchall():
            tx.execute("UPDATE purged_annotation_layers SET kept_policy = ? WHERE target_blob_sha256 = ? AND kept_policy IS ?",
                       (effective_cloud_policy([each for each in (policy, kept) if each is not None]), source, kept))


_ON_PAGES = "SELECT id, target_blob_sha256, page_number FROM annotation_layers UNION ALL SELECT id, target_blob_sha256, page_number FROM lost_annotation_layers"


def _of_both(where: str) -> str:
    """SQL for the pages of the drawn and the lost layers where holds of. It goes into each table's own query: SQLite reads
    the whole table when it is put on _ON_PAGES."""
    each = f"SELECT target_blob_sha256, page_number FROM {{}} WHERE {where}"
    return " UNION ".join(each.format(table) for table in ("annotation_layers", "lost_annotation_layers"))


def pages_on(runner: Tx | Snapshot, targets: Iterable[str]) -> set[Page]:
    """The pages of the PDFs that have, or had, handwriting."""
    rows = runner.execute(_of_both("target_blob_sha256 IN (SELECT value FROM json_each(:targets))"), {"targets": _listed(targets)})
    return {Page(*row) for row in rows}


def inked(runner: Tx | Snapshot, pdfs: Iterable[str]) -> dict[str, tuple[int, ...]]:
    """Those of the PDFs a layer is drawn on with ink, each with the pages it is on."""
    rows = runner.execute(
        "SELECT DISTINCT target_blob_sha256, page_number FROM annotation_layers WHERE target_blob_sha256 IN (SELECT value FROM json_each(?))"
        " AND json_extract(data, '$.has_ink') AND json_extract(data, '$.adopted_by') IS NULL ORDER BY page_number", (_listed(pdfs),)
    )
    found: dict[str, tuple[int, ...]] = {}
    for pdf, number in rows:
        found[pdf] = (*found.get(pdf, ()), number)
    return found


def pages_holding(runner: Tx | Snapshot, sha256: str) -> set[Page]:
    """The pages a layer of which had the Blob as its strokes or drawing."""
    held = "SELECT id FROM annotation_layer_revisions WHERE strokes_blob = :sha256 UNION SELECT id FROM annotation_layer_revisions WHERE drawing_blob = :sha256"
    rows = runner.execute(_of_both(f"id IN ({held})"), {"sha256": sha256})
    return {Page(*row) for row in rows}


def documents_of(runner: Tx | Snapshot, pdfs: Iterable[str]) -> dict[str, tuple[str, ...]]:
    """The Blobs whose Attachments open each PDF: itself, and the documents it is a rendition of."""
    found = {pdf: [pdf] for pdf in pdfs}
    rows = runner.execute(
        "SELECT DISTINCT content_blob, substr(json_extract(data, '$.subject_ref'), 6) AS document FROM artifacts"
        " WHERE artifact_type = 'rendition' AND content_blob IN (SELECT value FROM json_each(?)) ORDER BY document", (_listed(found),),
    )
    for pdf, document in rows:
        found[pdf].append(document)
    return {pdf: tuple(documents) for pdf, documents in found.items()}


def opened(runner: Tx | Snapshot, attachments: Iterable[dict]) -> dict[str, str]:
    """The PDF each of the Attachments opens as a client opens it (HARNESS "material vector"), by its id; one that opens none is
    left out."""
    held = list(attachments)
    subjects = json.dumps([f"blob:{each['blob_sha256']}" for each in held])
    renditions: dict[str, list[dict]] = {}
    for (data,) in runner.execute(
        "SELECT data FROM artifacts WHERE artifact_type = 'rendition' AND json_extract(data, '$.subject_ref') IN (SELECT value FROM json_each(?))", (subjects,)
    ):
        artifact = json.loads(data)
        renditions.setdefault(artifact["subject_ref"], []).append(artifact)
    written = inked(runner, {artifact["content_blob"] for made in renditions.values() for artifact in made})
    layers = [{"target_blob_sha256": pdf, "has_ink": True} for pdf in written]
    pdfs = {each["id"]: material(each, renditions.get(f"blob:{each['blob_sha256']}", []), layers).get("blob") for each in held}
    return {attachment: pdf for attachment, pdf in pdfs.items() if pdf is not None}


@dataclass(frozen=True)
class Place:
    """Where strokes are drawn."""

    strokes: str
    page: Page
    layer: str
    documents: tuple[str, ...]
    """documents_of the PDF."""

    @property
    def locator(self) -> dict:
        return {"v": 1, "kind": ANNOTATION, "blob": self.page.target_blob_sha256, "page": self.page.number, "layer": self.layer, "strokes": self.strokes}


def drawn_at(runner: Tx | Snapshot, strokes: Iterable[str] | None = None) -> dict[str, list[Place]]:
    """Where each of the strokes Blobs is drawn, or every one that is: the pages of the drawn layers with ink that hold it now.
    One that was erased, written on, chosen against or is no strokes is left out. What was read of strokes belongs to these
    pages and to no others: the search, evidence and questions go by this alone."""
    named = "" if strokes is None else (
        " AND id IN (SELECT id FROM annotation_layer_revisions WHERE strokes_blob IN (SELECT value FROM json_each(:strokes)))"
        " AND strokes IN (SELECT value FROM json_each(:strokes))"
    )
    rows = runner.execute(
        "SELECT json_extract(data, '$.strokes_blob') AS strokes, target_blob_sha256, page_number, id FROM annotation_layers"
        f" WHERE json_extract(data, '$.has_ink') AND json_extract(data, '$.adopted_by') IS NULL{named} ORDER BY strokes, target_blob_sha256, page_number, id",
        {} if strokes is None else {"strokes": _listed(set(strokes))},
    ).fetchall()
    documents = documents_of(runner, {pdf for _, pdf, _, _ in rows})
    found: dict[str, list[Place]] = {}
    for held, pdf, number, layer in rows:
        found.setdefault(held, []).append(Place(held, Page(pdf, number), layer, documents[pdf]))
    return found


def refs_now(runner: Tx | Snapshot, refs: Iterable[Mapping]) -> list[dict]:
    """The Locators with each that names strokes given for every page they are drawn on now: an adopted layer has another id,
    and a page more may show the same strokes. Strokes drawn nowhere keep the Locator they had."""
    refs = [dict(ref) for ref in refs]
    places = drawn_at(runner, {ref["strokes"] for ref in refs if ref.get("kind") == ANNOTATION})
    now = [each for ref in refs for each in ([place.locator for place in places.get(ref.get("strokes"), ())] or [ref])]
    return [each for index, each in enumerate(now) if each not in now[:index]]


@dataclass(frozen=True)
class Written:
    """A PDF with handwriting, for a list of them."""

    pdf: str
    pages: int
    first_page: int
    last_saved_at: str


def summaries(runner: Tx | Snapshot, pdfs: Iterable[str]) -> list[Written]:
    """The PDFs, the one last written on first."""
    found = []
    for pdf in pdfs:
        pages = pages_on(runner, [pdf])
        (last,) = runner.execute(
            "SELECT max(saved_at) FROM annotation_layer_revisions WHERE id IN (SELECT value FROM json_each(?))", (_listed(layers_on(runner, pages)),)
        ).fetchone()
        found.append(Written(pdf, len(pages), min(page.number for page in pages), last))
    return sorted(found, key=lambda each: (each.last_saved_at, each.pdf), reverse=True)


def with_ink(runner: Tx | Snapshot, limit: int, after: tuple[str, str] | None = None) -> list[Written]:
    """The PDFs with ink a drawn layer holds, with the pages that ink is on, the one last saved on first; after is the
    last_saved_at and pdf of the one before them, so that no save or purge of a PDF passes over another."""
    ink = "CASE WHEN json_extract(data, '$.has_ink') AND json_extract(data, '$.adopted_by') IS NULL THEN page_number END"
    rows = runner.execute(
        f"SELECT target_blob_sha256 AS pdf, count(DISTINCT {ink}) AS pages, min({ink}),"
        " max((SELECT max(saved_at) FROM annotation_layer_revisions AS revision WHERE revision.id = layer.id)) AS last"
        " FROM annotation_layers AS layer GROUP BY pdf HAVING pages > 0 AND (? IS NULL OR (last, pdf) < (?, ?)) ORDER BY last DESC, pdf DESC LIMIT ?",
        (*([None] * 3 if after is None else [1, *after]), limit),
    )
    return [Written(*row) for row in rows]


def unkept_pdfs(runner: Tx | Snapshot) -> set[str]:
    """The PDFs handwriting is on that no Attachment and no Artifact holds: an app brought them back after a restore."""
    rows = runner.execute(
        "SELECT DISTINCT target_blob_sha256 FROM annotation_layers AS layer"
        " WHERE NOT EXISTS (SELECT 1 FROM attachments WHERE blob_sha256 = layer.target_blob_sha256)"
        " AND NOT EXISTS (SELECT 1 FROM artifacts WHERE content_blob = layer.target_blob_sha256)"
    )
    return {sha256 for (sha256,) in rows}


def hidden_pdfs(runner: Tx | Snapshot) -> set[str]:
    """The renditions with ink that no document opens: where two of a document have ink, a client opens the newer (HARNESS
    "material vector")."""
    rows = runner.execute(
        "SELECT json_extract(data, '$.subject_ref'), content_blob FROM artifacts WHERE artifact_type = 'rendition' AND content_blob IN"
        " (SELECT target_blob_sha256 FROM annotation_layers WHERE json_extract(data, '$.has_ink') AND json_extract(data, '$.adopted_by') IS NULL)"
        " ORDER BY json_extract(data, '$.created_at'), id"
    ).fetchall()
    opened = set(dict(rows).values())
    return {
        pdf for _, pdf in rows
        if pdf not in opened and runner.execute("SELECT 1 FROM attachments WHERE blob_sha256 = ?", (pdf,)).fetchone() is None
    }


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


def strokes_on(runner: Tx | Snapshot, pdfs: Iterable[str]) -> dict[str, set[str]]:
    """The strokes Blobs of every revision of every layer ever kept on each PDF."""
    found: dict[str, set[str]] = {pdf: set() for pdf in pdfs}
    for pdf, strokes in runner.execute(
        " UNION ".join(
            f"SELECT target_blob_sha256, strokes_blob FROM {table} JOIN annotation_layer_revisions AS revisions ON revisions.id = {table}.id"
            " WHERE target_blob_sha256 IN (SELECT value FROM json_each(:pdfs))" for table in ("annotation_layers", "lost_annotation_layers")
        ), {"pdfs": _listed(found)},
    ):
        found[pdf].add(strokes)
    return found


def strokes_under(runner: Tx | Snapshot, documents: Mapping[str, Iterable[str]]) -> dict[str, set[str]]:
    """strokes_on the Blobs of each group and the PDFs rendered from them, together."""
    found = {}
    for key, blobs in documents.items():
        rendered = runner.execute(
            "SELECT content_blob FROM artifacts WHERE artifact_type = 'rendition' AND json_extract(data, '$.subject_ref') IN (SELECT value FROM json_each(?))",
            (_listed([f"blob:{sha256}" for sha256 in blobs]),),
        )
        found[key] = set().union(*strokes_on(runner, [*blobs, *(pdf for (pdf,) in rendered)]).values())
    return found


def destroy(tx: Tx, layers: Iterable[str]) -> None:
    """Remove the layers with their history, for a purge, and remember their ids, so that no late op brings them back."""
    for layer_id in sorted(layers):
        page = _page_of(tx, layer_id)
        if _get(tx, layer_id) is not None:
            store.write(tx, EntityRef(Entity.ANNOTATION_LAYER, layer_id), None)
        tx.execute("DELETE FROM lost_annotation_layers WHERE id = ?", (layer_id,))
        tx.execute("DELETE FROM annotation_layer_revisions WHERE id = ?", (layer_id,))
        tx.execute("INSERT INTO purged_annotation_layers (id, target_blob_sha256) VALUES (?, ?)", (layer_id, page.target_blob_sha256))
