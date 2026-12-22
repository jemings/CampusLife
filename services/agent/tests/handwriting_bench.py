"""What the handwriting tests share (#17): a Hub's database and Blob store, Devices that write on synthetic PDFs, and strokes whose
points say which ink they are."""

from __future__ import annotations

import json
import uuid
from dataclasses import dataclass, field

from campuslife_contracts import validate

from campuslife_hub import changes, mutations
from campuslife_hub.blobs import BlobStore, has_blob
from campuslife_hub.clock import now_instant
from campuslife_hub.db import Database

PAGE_BOX = {"w": 595.2, "h": 841.8, "rotation": 0}


def new_id() -> str:
    return str(uuid.uuid4())


def drawn(*ink: int, v: int = 1) -> bytes:
    """A strokes file with one stroke for each number of ink, which its point carries, so equal ink is equal bytes."""
    strokes = [{"ink": "pen", "color": "#000000ff", "width": 2, "points": [{"x": 0.5, "y": each / 100_000}]} for each in sorted(ink)]
    return json.dumps({"v": v, "page_box": PAGE_BOX, "strokes": strokes}, separators=(",", ":")).encode()


def ink_of(strokes: bytes) -> frozenset[int]:
    return frozenset(round(stroke["points"][0]["y"] * 100_000) for stroke in json.loads(strokes)["strokes"])


async def add_device(db: Database, platform: str = "ipados") -> str:
    device = new_id()
    await db.write(lambda tx: tx.execute(
        "INSERT INTO devices (id, platform, device_name, app_version, state, created_at) VALUES (?, ?, 'pad', '0.1.0', 'active', ?)", (device, platform, now_instant())))
    return device


def save(layer: str, target: str, strokes: str, drawing: str, base: str | None = None, *, page: int = 1, mutation_id: str | None = None) -> dict:
    return {
        "mutation_id": mutation_id or new_id(), "op": "layer.save", "base_strokes": base,
        "layer": {"id": layer, "target_blob_sha256": target, "page_number": page, "drawing_blob": drawing, "strokes_blob": strokes},
    }


def adopt(source: str, copy: str, *, mutation_id: str | None = None) -> dict:
    return {"mutation_id": mutation_id or new_id(), "op": "layer.adopt", "source_id": source, "id": copy}


def resolve(sibling: dict, original: dict, keep: str) -> dict:
    return {"mutation_id": new_id(), "op": "layer.resolve", "sibling_id": sibling["id"], "sibling_strokes": sibling["strokes_blob"],
            "original_id": original["id"], "original_strokes": original["strokes_blob"], "keep": keep}


@dataclass
class Bench:
    db: Database
    blobs: BlobStore
    stored: dict[str, bytes] = field(default_factory=dict)

    async def put(self, data: bytes) -> str:
        sha256 = (await self.blobs.put_bytes(data)).sha256
        self.stored[sha256] = data
        return sha256

    async def pdf(self, name: str = "slides") -> str:
        return await self.put(b"%PDF-1.7 synthetic " + name.encode())

    async def ink(self, *ink: int) -> tuple[str, str]:
        """The strokes and drawing Blobs of ink, stored."""
        return await self.put(drawn(*ink)), await self.put(b"synthetic drawing " + repr(sorted(ink)).encode())

    async def send(self, device: str, *batch: dict) -> list[dict]:
        for mutation in batch:
            assert validate("mutation/mutation", mutation) == [], mutation
        results = await mutations.apply(self.db, list(batch), device, blobs=self.blobs)
        assert validate("mutation/batch_response", {"results": results}) == []
        return [{name: value for name, value in result.items() if name != "mutation_id"} for result in results]

    async def write(self, device: str, layer: str, target: str, *ink: int, base: tuple[int, ...] | None = None, page: int = 1, mutation_id: str | None = None) -> dict:
        """Save ink over base in layer; the one result."""
        strokes, drawing = await self.ink(*ink)
        over = None if base is None else (await self.ink(*base))[0]
        [result] = await self.send(device, save(layer, target, strokes, drawing, over, page=page, mutation_id=mutation_id))
        return result

    async def feed(self) -> list[dict]:
        page = await self.db.read(lambda snap: changes.page(snap, 0, 500))
        assert validate("sync/changes_page", page) == []
        return [row for row in page["changes"] if row["entity"] == "annotation_layer"]

    async def layers(self) -> dict[str, dict]:
        """The layer rows a client holds, by id, with the ink their strokes hold beside them."""
        return {row["id"]: {**row["data"], "ink": ink_of(self.stored[row["data"]["strokes_blob"]])} for row in await self.feed() if not row["deleted"]}

    async def gone(self) -> set[str]:
        return {row["id"] for row in await self.feed() if row["deleted"]}

    async def holds(self, sha256: str) -> bool:
        return await self.db.read(lambda snap: has_blob(snap, sha256))
