"""The reference of the backup's shape (D54, backup/README.md): what files the owner's rows are, and what a reader takes back or refuses."""

from __future__ import annotations

import hashlib
import json
import re
import shutil
import sqlite3
import tempfile
from collections.abc import Callable, Iterable, Mapping
from functools import cache
from itertools import chain, islice, product
from pathlib import Path

from campuslife_contracts import Contract, canonical_json, contract_root
from campuslife_contracts.jsonio import NotStrictJson, loads_strict

BACKUP = contract_root() / "backup"
LIMITS = json.loads((BACKUP / "limits.json").read_text(encoding="utf-8"))
MANIFEST = "campuslife/backup.json"
ROWS = "campuslife/rows/"
ROW = re.compile(re.escape(ROWS) + r"[a-z][a-z_]{0,63}/([0-9a-f]{2})/\1[0-9a-f]{62}\.json")
"""The path of a row, whoever has it."""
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


def store_of(db: sqlite3.Connection) -> dict:
    """What a backup holds, from the owner's own database: of one moment, whatever is written meanwhile."""

    def rows(select: str) -> list[dict]:
        asked = db.execute(select)
        return [dict(zip([column[0] for column in asked.description], row, strict=True)) for row in asked]

    db.execute("BEGIN")
    try:
        return {
            "change_seq": rows("SELECT change_seq FROM owner")[0]["change_seq"],
            "entity_cache": [{**row, "data": json.loads(row["data"])} for row in rows("SELECT entity, id, rev, data FROM entity_cache ORDER BY rev")],
            "tombstone": rows("SELECT entity, id, rev, purged_at FROM tombstone ORDER BY rev"),
            "created_content": rows("SELECT entity, id, content_sha256 FROM created_content ORDER BY entity, id"),
        }
    finally:
        db.execute("COMMIT")


def files_of(store: Mapping, manifest: Mapping) -> dict[str, bytes]:
    """Every file of the backup, by its path. manifest is what the store does not say of itself."""
    rows = rows_of(store)
    files = {path_of(row["entity"], row["id"]): canonical_json(row) for row in rows}
    if len(files) != len(rows) or max((row["rev"] for row in rows), default=0) != store["change_seq"]:
        raise ValueError("the rows, the records and change_seq are not of one moment: a reader would refuse the commit")
    return {MANIFEST: canonical_json({"format": FORMAT, "change_seq": store["change_seq"], "rows": len(rows), **manifest})} | files


FILE, FOLDER = "100644", "40000"
Entry = tuple[str, str]
"""The mode and the sha of what a folder holds under a name."""
Listing = Callable[[str], Mapping[str, Entry]]
"""What a folder of a commit holds by its name, as GitHub lists one tree."""


def _git_sha(kind: str, body: bytes) -> str:
    return hashlib.sha1(f"{kind} {len(body)}\0".encode() + body, usedforsecurity=False).hexdigest()


def blob_sha(data: bytes) -> str:
    return _git_sha("blob", data)


def tree_sha(entries: Mapping[str, Entry]) -> str:
    """git sorts a folder as if its name ended in a slash."""
    names = sorted(entries, key=lambda name: name.encode("utf-8") + (b"/" if entries[name][0] == FOLDER else b""))
    return _git_sha("tree", b"".join(f"{entries[name][0]} {name}\0".encode() + bytes.fromhex(entries[name][1]) for name in names))


def folders_of(files: Mapping[str, bytes]) -> dict[str, dict[str, Entry]]:
    """Every folder of a commit that has these files, by its path; "" is the top. git knows no empty folder but that."""
    folders: dict[str, dict[str, Entry]] = {"": {}}
    for path, data in files.items():
        folder, _, name = path.rpartition("/")
        folders.setdefault(folder, {})[name] = (FILE, blob_sha(data))
        while folder:
            folder = folder.rpartition("/")[0]
            folders.setdefault(folder, {})
    for path in sorted(folders, key=lambda path: path.count("/"), reverse=True):
        if path:
            above, _, name = path.rpartition("/")
            folders[above][name] = (FOLDER, tree_sha(folders[path]))
    return folders


def changes(listing: Listing, files: Mapping[str, bytes]) -> dict[str, bytes | None]:
    """What makes the rows of a commit those of files: what differs goes in, what is no file of theirs goes out (None), and first, as it may
    stand where something comes. A folder of the same sha is not asked for."""
    mine = folders_of(files)
    changed: dict[str, bytes | None] = {}

    def compare(path: str, there: Entry | None, here: Entry | None) -> None:
        if there == here:
            return
        held = listing(path) if there and there[0] == FOLDER else {}
        holds = mine[path] if here and here[0] == FOLDER else {}
        for name in sorted(held.keys() | holds.keys()):
            compare(f"{path}/{name}", held.get(name), holds.get(name))
        if here and here[0] != FOLDER:
            changed[path] = files[path]
        elif there and there[0] != FOLDER:
            changed[path] = None

    top, _, rows = ROWS.rstrip("/").rpartition("/")
    compare(f"{top}/{rows}", listing(top).get(rows), mine[top].get(rows))
    return dict(sorted(changed.items(), key=lambda change: change[1] is not None))


def _may_write(head: Mapping[str, bytes], store: Mapping, said: Mapping, chosen: bool) -> dict | None:
    """The manifest of the head, None when there is none to go by. Refused when its rows may be worth more than those here: the user is asked."""
    try:
        there = read_manifest(head)
    except Refused as why:
        nothing_there = why.reason == "no_backup" and not any(path.startswith(ROWS) for path in head)
        if why.reason in ("newer_format", "too_large"):
            raise Refused("newer_format", MANIFEST) from why
        if nothing_there or chosen:
            return None
        raise Refused("unreadable_head", MANIFEST) from why
    if not chosen and there["epoch"] != said["epoch"]:
        raise Refused("another_phone", MANIFEST)
    if not chosen and there["change_seq"] > store["change_seq"]:
        raise Refused("behind", MANIFEST)
    return there


def next_backup(commit: str, head: Mapping[str, bytes], store: Mapping, said: Mapping, over: str | None = None) -> dict[str, bytes | None] | None:
    """What the next commit changes of the head, None when there is nothing to commit. over is the one commit this phone may
    write over whatever is in it: the one it was restored from, or the one the user was asked about and chose to go on over."""
    chosen = commit == over
    there = _may_write(head, store, said, chosen)
    files, folders = files_of(store, said), folders_of(head)
    changed = changes(lambda folder: folders.get(folder, {}), files)
    if there and not chosen and (lost := [path for path, data in changed.items() if data is None and ROW.fullmatch(path)]):
        raise Refused("behind", lost[0])
    now = json.loads(files[MANIFEST])
    if not changed and there and all(there.get(member) == now[member] for member in now if member not in ("backed_up_at", "device_name")):
        return None
    return changed | {MANIFEST: files[MANIFEST]}


def bundles(sent: Mapping[str, bytes | None]) -> list[dict[str, bytes | None]]:
    """What is sent, in requests that make a tree each on top of the one before."""
    requests: list[dict[str, bytes | None]] = []
    size = 0
    for path, data in sent.items():
        size += len(data or b"")
        if not requests or len(requests[-1]) == LIMITS["tree_entries"] or size > LIMITS["tree_bytes"]:
            requests.append({})
            size = len(data or b"")
        requests[-1][path] = data
    return requests


def fetched(blobs: Mapping[str, str], archive: Mapping[str, bytes], blob: Callable[[str], bytes]) -> dict[str, bytes]:
    """The files of a commit. blobs: the sha of each by its path, from its tree. archive: what its zipball holds, which .gitattributes may change or leave out."""
    files = {path: archive[path] if path in archive and blob_sha(archive[path]) == sha else blob(sha) for path, sha in blobs.items()}
    if wrong := [path for path, sha in blobs.items() if blob_sha(files[path]) != sha]:
        raise ValueError(f"not what the commit has, to be fetched again: {wrong}")
    return files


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
    rows = [_read_row(path, files[path], manifest["change_seq"]) for path in sorted(files) if path.startswith(ROWS) and path.endswith(".json")]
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
    uploaded = [
        {asset["name"]: asset for asset in release["assets"] if asset["state"] == "uploaded"} for release in releases if RELEASE.fullmatch(release["tag_name"])
    ]
    assets: dict[str, dict[str, Mapping]] = {}
    for release in uploaded:
        for name, asset in release.items():
            assets.setdefault(name, {})[asset["digest"]] = asset
    parts = [match for match in map(PART.fullmatch, assets) if match and match[1] == sha256]
    cuts = {int(match[3]) for match in parts}
    whole = [names for names in ([sha256], *([f"{sha256}.{n}of{count}" for n in range(1, count + 1)] for count in sorted(cuts))) if set(names) <= set(assets)]
    if not whole:
        raise Refused("missing_parts" if parts else "not_there", sha256)
    for names in whole:
        by_release = ([release.get(name) or next(iter(assets[name].values())) for name in names] for release in uploaded)
        for candidate in chain(by_release, islice(product(*(assets[name].values() for name in names)), LIMITS["part_choices"])):
            data = b"".join(bytes_of(asset["bytes"]) for asset in candidate)
            if hashlib.sha256(data).hexdigest() == sha256:
                return data
    raise Refused("wrong_bytes", sha256)
