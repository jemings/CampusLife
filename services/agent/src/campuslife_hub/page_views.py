"""Pages of PDFs with their handwriting, for the local UI (#17 decision 3).

What is on a page is the drawn layers of it (handwriting), siblings among them, in the order of their ids. A picture is
drawn by a child (extract/page_view.py) from the PDF and the overlays, one at a time, since each may take a GiB. Pictures
are kept in memory alone, the last looked at, at most KEPT_BYTES of them: a restart or any purge drops them all, so no
picture of what a purge took is kept, and none is on disk but while it is drawn. A page that broke a limit would break it
again and hold every other page up meanwhile, so that it did is kept with them, until the user asks for it again.
"""

from __future__ import annotations

import asyncio
import json
import shutil
import threading
import uuid
from collections import OrderedDict
from collections.abc import Iterable
from dataclasses import dataclass
from pathlib import Path

from campuslife_contracts.material import material

from .blobs import BlobStore
from .db import Snapshot
from .extract import page_view
from .extract.running import Answer, ChildCrashed, run_once
from .jobs import OutcomeCode

KEPT_BYTES = 64 << 20


@dataclass(frozen=True)
class Layer:
    """A drawn layer of a page."""

    id: str
    strokes: str
    has_ink: bool
    conflict_of: str | None
    device: str
    saved_at: str


def layers_of(snap: Snapshot, pdf: str, number: int) -> list[Layer]:
    """The drawn layers of the page, each over the ones before."""
    rows = snap.execute(
        "SELECT layer.data, devices.device_name, (SELECT max(saved_at) FROM annotation_layer_revisions AS revision WHERE revision.id = layer.id)"
        " FROM annotation_layers AS layer LEFT JOIN devices ON devices.id = json_extract(layer.data, '$.author_device_id')"
        " WHERE target_blob_sha256 = ? AND page_number = ? AND json_extract(layer.data, '$.adopted_by') IS NULL ORDER BY layer.id",
        (pdf, number),
    )
    return [
        Layer(row["id"], row["strokes_blob"], row["has_ink"], row.get("conflict_of"), device or row["author_device_id"][:8], saved_at)
        for row, device, saved_at in ((json.loads(data), device, saved_at) for data, device, saved_at in rows)
    ]


def pages_with_ink(snap: Snapshot, pdf: str) -> list[int]:
    rows = snap.execute(
        "SELECT DISTINCT page_number FROM annotation_layers WHERE target_blob_sha256 = ? AND json_extract(data, '$.has_ink')"
        " AND json_extract(data, '$.adopted_by') IS NULL ORDER BY page_number", (pdf,)
    )
    return [number for (number,) in rows]


def is_written_on(snap: Snapshot, pdf: str) -> bool:
    return snap.execute("SELECT 1 FROM annotation_layers WHERE target_blob_sha256 = ? LIMIT 1", (pdf,)).fetchone() is not None


def names_of(snap: Snapshot, pdfs: Iterable[str]) -> dict[str, str]:
    """The file name each PDF, or the document it renders, came under."""
    pdfs = list(pdfs)
    rows = snap.execute(
        "WITH pdfs AS (SELECT value AS pdf FROM json_each(?)), held AS (SELECT pdf, pdf AS blob, 0 AS rendered FROM pdfs"
        " UNION ALL SELECT pdf, substr(json_extract(data, '$.subject_ref'), 6), 1 FROM pdfs JOIN artifacts ON content_blob = pdf AND artifact_type = 'rendition')"
        " SELECT pdf, json_extract(attachments.data, '$.original_filename') AS name FROM held JOIN attachments ON blob_sha256 = blob"
        " WHERE name != '' ORDER BY rendered DESC, attachments.rowid DESC", (json.dumps(pdfs),),
    )
    return {pdf: f"{pdf[:12]}.pdf" for pdf in pdfs} | dict(rows)


@dataclass(frozen=True)
class Written:
    """The PDF an Attachment opens, and its pages with ink."""

    pdf: str
    pages: tuple[int, ...]


def written_on(snap: Snapshot, attachments: Iterable[str]) -> dict[str, Written]:
    """The Attachments, by id, whose PDF as a client opens it (HARNESS "material vector") has ink."""
    held = [json.loads(data) for (data,) in snap.execute("SELECT data FROM attachments WHERE id IN (SELECT value FROM json_each(?))", (json.dumps(list(attachments)),))]
    subjects = json.dumps([f"blob:{each['blob_sha256']}" for each in held])
    renditions: dict[str, list[dict]] = {}
    for (data,) in snap.execute(
        "SELECT data FROM artifacts WHERE artifact_type = 'rendition' AND json_extract(data, '$.subject_ref') IN (SELECT value FROM json_each(?))", (subjects,)
    ):
        artifact = json.loads(data)
        renditions.setdefault(artifact["subject_ref"], []).append(artifact)
    pdfs = {each["blob_sha256"] for each in held} | {artifact["content_blob"] for made in renditions.values() for artifact in made}
    layers: dict[str, list[dict]] = {}
    for (data,) in snap.execute("SELECT data FROM annotation_layers WHERE target_blob_sha256 IN (SELECT value FROM json_each(?))", (json.dumps(sorted(pdfs)),)):
        layer = json.loads(data)
        if layer["has_ink"] and "adopted_by" not in layer:
            layers.setdefault(layer["target_blob_sha256"], []).append(layer)
    found = {}
    for attachment in held:
        made = renditions.get(f"blob:{attachment['blob_sha256']}", [])
        pdf = material(attachment, made, [layer for artifact in made for layer in layers.get(artifact["content_blob"], [])]).get("blob")
        if pdf in layers:
            found[attachment["id"]] = Written(pdf, tuple(sorted({layer["page_number"] for layer in layers[pdf]})))
    return found


@dataclass(frozen=True)
class Picture:
    png: bytes
    page_count: int


@dataclass(frozen=True)
class NoPicture:
    """Why the page could not be drawn."""

    reason: str
    kept: bool = False
    """It broke a limit, and is not tried again until draw_again or forget."""


def _bytes(kept: Picture | NoPicture) -> int:
    return len(kept.png) if isinstance(kept, Picture) else len(kept.reason)


class PageViews:
    def __init__(self, blobs: BlobStore, work: Path):
        self._blobs, self._work = blobs, work
        self._drawing = asyncio.Lock()
        self._held = threading.Lock()
        self._kept: OrderedDict[tuple, Picture | NoPicture] = OrderedDict()
        self._forgotten = 0

    @property
    def forgotten(self) -> int:
        """How many times the pictures were dropped. A caller reads it before it reads what to draw, so that no picture
        of what a purge took since is kept."""
        return self._forgotten

    def forget(self) -> None:
        """Drop every picture, for a purge, from any thread; one asked for before now is not kept either."""
        with self._held:
            self._kept.clear()
            self._forgotten += 1

    def draw_again(self, pdf: str, number: int, overlays: Iterable[str]) -> None:
        """Try the page again the next time it is looked at, if it broke a limit."""
        with self._held:
            if isinstance(self._kept.get(key := (pdf, number, *overlays)), NoPicture):
                del self._kept[key]

    def _look(self, key: tuple) -> Picture | NoPicture | None:
        with self._held:
            if key in self._kept:
                self._kept.move_to_end(key)
            return self._kept.get(key)

    def _keep(self, key: tuple, picture: Picture | NoPicture, forgotten: int) -> None:
        with self._held:
            if forgotten != self._forgotten:
                return
            self._kept[key] = picture
            while sum(map(_bytes, self._kept.values())) > KEPT_BYTES:
                self._kept.popitem(last=False)

    async def picture(self, pdf: str, number: int, overlays: Iterable[str], *, forgotten: int) -> Picture | NoPicture:
        """Page number of the PDF Blob with the overlay Blobs over it, the last on top. forgotten is what it was before the
        caller read which."""
        key = (pdf, number, *overlays)
        picture = self._look(key)
        if picture is not None:
            return picture
        async with self._drawing:
            picture = self._look(key)
            if picture is None:
                picture = await self._draw(pdf, number, key[2:])
                if isinstance(picture, Picture) or picture.kept:
                    self._keep(key, picture, forgotten)
            return picture

    async def _draw(self, pdf: str, number: int, overlays: Iterable[str]) -> Picture | NoPicture:
        path, over = self._blobs.path_of(pdf), [self._blobs.path_of(each) for each in overlays]
        if not all(each.is_file() for each in (path, *over)):
            return NoPicture("a file of it is missing from the Blob store")
        work = self._work / f"page-view-{uuid.uuid4()}"
        request = {
            "op": "pages", "entry": "campuslife_hub.extract.page_view:render", "path": str(path), "out": str(work / "drawn"),
            "params": {"page": number, "overlays": [str(each) for each in over]},
        }
        try:
            judged = await run_once(request, page_view.LIMITS, work)
            if not isinstance(judged, Answer):
                return NoPicture(judged.error, kept=judged.outcome_code is OutcomeCode.UNSAFE_INPUT)
            return await asyncio.to_thread(self._read, work / "drawn" / page_view.IMAGE, judged.result["page_count"])
        except ChildCrashed as error:
            return NoPicture(str(error))
        finally:
            await asyncio.to_thread(shutil.rmtree, work, ignore_errors=True)

    @staticmethod
    def _read(image: Path, page_count: int) -> Picture | NoPicture:
        if image.stat().st_size > page_view.LIMITS.rendition_max_bytes:
            return NoPicture("its picture is too large", kept=True)
        return Picture(image.read_bytes(), page_count)
