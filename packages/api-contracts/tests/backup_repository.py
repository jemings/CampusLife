"""The reference of the backup's shape (D54, backup/README.md): what files the owner's rows are, and what a reader takes back or refuses."""

from __future__ import annotations

import hashlib
import json
import re
import shutil
import tempfile
from collections.abc import Iterable, Mapping
from functools import cache
from pathlib import Path

from campuslife_contracts import Contract, canonical_json, contract_root
from campuslife_contracts.jsonio import NotStrictJson, loads_strict

BACKUP = contract_root() / "backup"
LIMITS = json.loads((BACKUP / "limits.json").read_text(encoding="utf-8"))
MANIFEST = "campuslife/backup.json"
ROWS = "campuslife/rows/"
FORMAT = 1


class Refused(Exception):
    def __init__(self, reason: str, path: str):
        super().__init__(f"{reason}: {path}")
        self.reason, self.path = reason, path


@cache
def contract() -> Contract:
    """backup/schemas is laid over schemas/, as every reader does: a $ref between the two is relative."""
    with tempfile.TemporaryDirectory() as merged:
        for schemas in (contract_root() / "schemas", BACKUP / "schemas"):
            shutil.copytree(schemas, Path(merged) / "schemas", dirs_exist_ok=True)
        return Contract.load(Path(merged))


def path_of(entity: str, id: str) -> str:
    name = hashlib.sha256(id.encode("utf-8")).hexdigest()
    return f"{ROWS}{entity}/{name[:2]}/{name}.json"


def rows_of(store: Mapping) -> list[dict]:
    """The rows of a backup, from entity_cache, tombstone and created_content, in the order of their rev."""
    created = {(row["entity"], row["id"]): row["content_sha256"] for row in store["created_content"]}
    there = [{"entity": row["entity"], "id": row["id"], "rev": row["rev"], "deleted": False, "data": row["data"]} for row in store["entity_cache"]]
    gone = [
        {"entity": row["entity"], "id": row["id"], "rev": row["rev"], "deleted": True} | ({"purged_at": row["purged_at"]} if row["purged_at"] else {})
        for row in store["tombstone"]
    ]
    for row in there + gone:
        if (row["entity"], row["id"]) in created:
            row["content_sha256"] = created[row["entity"], row["id"]]
    return sorted(there + gone, key=lambda row: row["rev"])


def files_of(store: Mapping, manifest: Mapping) -> dict[str, bytes]:
    """Every file of the backup, by its path. manifest is what the store does not say of itself."""
    rows = rows_of(store)
    whole = {"format": FORMAT, "change_seq": store["change_seq"], "rows": len(rows), **manifest}
    return {MANIFEST: canonical_json(whole)} | {path_of(row["entity"], row["id"]): canonical_json(row) for row in rows}


def _json(data: bytes, limit: str, path: str, broken: str) -> object:
    if len(data) > LIMITS[limit]:
        raise Refused("too_large", path)
    try:
        return loads_strict(data.decode("utf-8"))
    except (UnicodeDecodeError, NotStrictJson) as error:
        raise Refused(broken, path) from error


def read_manifest(files: Mapping[str, bytes]) -> dict:
    if MANIFEST not in files:
        raise Refused("no_backup", MANIFEST)
    manifest = _json(files[MANIFEST], "manifest_bytes", MANIFEST, "broken_manifest")
    said = manifest.get("format") if isinstance(manifest, dict) else None
    if type(said) is int and said > FORMAT:
        raise Refused("newer_format", MANIFEST)
    if contract().validate("backup/manifest", manifest):
        raise Refused("broken_manifest", MANIFEST)
    return manifest


def _read_row(path: str, data: bytes, change_seq: int) -> dict:
    row = _json(data, "row_bytes", path, "broken_row")
    if contract().validate("backup/row", row):
        raise Refused("broken_row", path)
    held = row.get("data", {})
    if len(canonical_json(held)) > LIMITS["data_bytes"]:
        raise Refused("too_large", path)
    if not row["deleted"] and (held.get("id") != row["id"] or held.get("rev", row["rev"]) != row["rev"]):
        raise Refused("broken_row", path)
    if path != path_of(row["entity"], row["id"]):
        raise Refused("wrong_path", path)
    if row["rev"] > change_seq:
        raise Refused("newer_row", path)
    return row


def read(files: Mapping[str, bytes]) -> dict:
    """The rows a restore writes into an empty owner. files is the tree of one commit; what is not a backup's is passed over."""
    manifest = read_manifest(files)
    rows = [_read_row(path, files[path], manifest["change_seq"]) for path in sorted(files) if path.startswith(ROWS)]
    revs = [row["rev"] for row in rows]
    if len(rows) != manifest["rows"] or len(set(revs)) != len(revs) or max(revs, default=0) != manifest["change_seq"]:
        raise Refused("not_whole", MANIFEST)
    rows.sort(key=lambda row: row["rev"])
    created = [{"entity": row["entity"], "id": row["id"], "content_sha256": row["content_sha256"]} for row in rows if "content_sha256" in row]
    return {
        "change_seq": manifest["change_seq"],
        "entity_cache": [{"entity": row["entity"], "id": row["id"], "rev": row["rev"], "data": row["data"]} for row in rows if not row["deleted"]],
        "tombstone": [{"entity": row["entity"], "id": row["id"], "rev": row["rev"], "purged_at": row.get("purged_at")} for row in rows if row["deleted"]],
        "created_content": sorted(created, key=lambda row: (row["entity"], row["id"])),
    }


def made_by_app(manifest: Mapping, repository_id: int) -> bool:
    """Whether the app made the repository the manifest was read from: only there is its history the app's to erase."""
    return manifest.get("made_repository_id") == repository_id


RELEASE = re.compile(r"campuslife-originals-[1-9][0-9]*")
PART = re.compile(r"([0-9a-f]{64})\.([1-9][0-9]{0,2})of([1-9][0-9]{0,2})")


def bytes_of(pieces: Iterable[Mapping]) -> bytes:
    """The bytes a fixture spells, as an owner vector of media_type does."""
    return b"".join((piece["text"].encode("utf-8") if "text" in piece else bytes.fromhex(piece["hex"])) * piece.get("times", 1) for piece in pieces)


def read_original(sha256: str, releases: Iterable[Mapping]) -> bytes:
    """The original, from the releases as GitHub lists them. Refused is about this one: the rows are restored without it."""
    ours = [asset for release in releases if RELEASE.fullmatch(release["tag_name"]) for asset in release["assets"] if asset["state"] == "uploaded"]
    assets = {asset["name"]: asset for asset in ours}
    parts = [match for match in map(PART.fullmatch, assets) if match and match[1] == sha256]
    cuts = {int(match[3]) for match in parts}
    whole = [names for names in ([f"{sha256}.{n}of{count}" for n in range(1, count + 1)] for count in sorted(cuts)) if set(names) <= set(assets)]
    if sha256 in assets:
        whole.insert(0, [sha256])
    if not whole:
        raise Refused("missing_parts" if parts else "not_there", sha256)
    for names in whole:
        data = b"".join(bytes_of(assets[name]["bytes"]) for name in names)
        if hashlib.sha256(data).hexdigest() == sha256:
            return data
    raise Refused("wrong_bytes", sha256)
