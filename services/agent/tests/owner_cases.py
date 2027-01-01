"""Random questions for the device that owns the data, answered by the Hub (D50): what the owner vectors, being examples, leave out.

    uv run python tests/owner_cases.py <directory> [--seed N] [--cases N] [--processes N]

Writes <operation>.jsonl under directory, a vector a line, in the form of packages/api-contracts/owner/vectors, and prints the
seed and how often each answer came. The android workflow has apps/android/owner replay the lines (OwnerComparisonTest).
The seed is SEED unless another is given: the same cases on every run of the workflow, so a red one is of the change it ran on.
Another is tried by hand, here or as owner_seed of a run of the workflow by hand.
A case is made from the seed and its number alone, so `--only apply/123` with the same seed writes that one again.

A line that is answered otherwise is a rule no vector shows: cut it down and add it to owner_scenarios.py.
"""

from __future__ import annotations

import argparse
import asyncio
import io
import json
import random
import struct
import tempfile
import time
import warnings
import zipfile
import zlib
from collections import Counter
from collections.abc import Callable, Iterator, Sequence
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import cfb_writer
import owner_scenarios as scenarios
from campuslife_contracts import canonical_json, contract_root, text_hash, validate
from campuslife_contracts.jsonio import loads_strict
from owner_hub import Hub

from campuslife_hub import store
from campuslife_hub.blobs import BlobStore
from campuslife_hub.created import content_sha256
from campuslife_hub.data_root import Layout
from campuslife_hub.db import Database, Tx
from campuslife_hub.extract import formats
from campuslife_hub.lock import HubLock

SCHEMAS = contract_root() / "schemas"
SEED = 311_006
"""Of the cases a pull request and main are held to. Take another when the rules change, after trying some hundred."""

SHARES = {"apply": 0.5, "purge": 0.15, "media_type": 0.3, "canonical_json": 0.05, "expire": 0.15, "purge_capture": 0.15}
"""How many of each operation there are to every one of --cases."""

NOW = scenarios.NOW
INSTANTS = (NOW, scenarios.GIVEN_AT, scenarios.LATER, "2026-03-03T01:00:00.000Z", "2026-03-03T01:00:00.001Z", "0001-01-01T00:00:00.000Z", "9999-12-31T23:59:59.999Z",
            "2024-02-29T12:00:00.500Z")
DATES = ("2026-03-02", "2026-03-03", "2026-02-28", "2024-02-29", "0001-01-01", "9999-12-31")
TEXTS = ("메모", "강의 1주차", "a", " ", "0", "null", "\U0001f4d3 공책", "\ue000", "줄\n바꿈", "\"\\/\b\f\t", "\u2028", "é", "x" * 65, "item", "true")
IDS = {kind: tuple(scenarios._id(prefix, number) for number in range(1, count + 1)) for kind, prefix, count in (
    ("item", "10", 7), ("capture", "c0", 3), ("attachment", "a0", 5), ("tag", "70", 3), ("recall", "e0", 3), ("artifact", "b0", 3), ("annotation_layer", "90", 1),
    ("conflict_record", "f1", 4))}
BLOBS = scenarios.BLOBS
KINDS = ("term", "course", "lecture_session", "note", "task", "assignment", "exam", "event", "announcement", "opportunity", "organization", "flashcard")
UNKNOWN_KINDS = ("document", "later_kind")
DATE_KEYS = ("starts_at", "due_at", "ends_at", "all_day")

FORMS = {
    "instant.json": INSTANTS, "calendar_date": DATES, "local_date.json": tuple({"date": date, "tz": "Asia/Seoul"} for date in DATES), "sha256.json": BLOBS,
    "tz.json": ("Asia/Seoul", "Europe/Paris", "America/Argentina/Buenos_Aires"),
    "wall_time": ("00:00", "09:00", "10:15", "23:59"),
}
"""The values of a definition whose rule is more than its type, by the last part of its name."""

PATTERNS = {
    "^[a-z][a-z_]*$": ("lab", "about", "x", "later_name"),
    "^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$": ("image/jpeg", "application/pdf", "audio/mp4", "x/y"),
    "^https?://": ("https://example.invalid/a", "http://example.invalid/?q=1#b", "https://example.invalid/강의"),
    "^#[0-9a-f]{6}$": ("#00ff00", "#123456"),
    "^[^\\s\\]^]*$": ("p1", "ref-2", "그림"),
    "^[^#\\s\\u0000-\\u001f\\u007f-\\u009f]+$": ("top", "s-1"),
    "^(?:[A-Z]{1,2}|": ("A1", "A1:B2", "XFD1048576", "C3:C3"),
    "^([^'\\\\/?*": ("Sheet1", "성적", "a'b"),
    "^[^\\u0000-\\u001f\\u007f-\\u009f]*$": ("src/main.py", "과제.txt"),
}
"""Texts that match a pattern of the schemas, by how the pattern begins."""

WRONG = {
    **{date: "2026-02-30" for date in DATES}, **{instant: "2026-02-30T00:00:00.000Z" for instant in INSTANTS}, "Asia/Seoul": "Asia/Nowhere",
    "Europe/Paris": "Europe/paris", "A1:B2": "B2:A1", "C3:C3": "C3:B9", "09:00": "24:00",
}
"""For a text above, one a rule of the contract refuses though most of them match its pattern."""


class Schemas:
    """Makes values a schema takes. It reads what a value is made of (types, members, limits); what a rule asks of two members
    together is left to chance, as the Hub answers either way."""

    _files: dict[Path, dict] = {}

    def __init__(self, rng: random.Random):
        self._rng = rng

    @classmethod
    def at(cls, name: str) -> tuple[Path, object]:
        file, _, pointer = name.partition("#")
        path = (SCHEMAS / file).resolve()
        if path not in cls._files:
            cls._files[path] = json.loads(path.read_text(encoding="utf-8"))
        node: object = cls._files[path]
        for part in pointer.strip("/").split("/") if pointer else ():
            node = node[int(part)] if isinstance(node, list) else node[part.replace("~1", "/").replace("~0", "~")]
        return path, node

    def _parts(self, path: Path, node: object) -> Iterator[tuple[Path, dict]]:
        """The schemas that say something of the same value: itself, what it refers to, and one of the ways it leaves open."""
        if not isinstance(node, dict):
            return
        yield path, node
        if "$ref" in node:
            file, _, pointer = node["$ref"].partition("#")
            yield from self._parts(*self.at(f"{(path.parent / file).resolve() if file else path}#{pointer}"))
        for each in node.get("allOf", ()):
            yield from self._parts(path, each)
        for choice in ("oneOf", "anyOf"):
            if choice in node:
                yield from self._parts(path, self._rng.choice(node[choice]))

    def value(self, name: str) -> object:
        return self._value([self.at(name)], 0)

    def _value(self, nodes: Sequence[tuple[Path, object]], depth: int) -> object:
        rng = self._rng
        parts = [part for path, node in nodes for part in self._parts(path, node)]
        for path, node in parts:
            named = (path.name, *(node.get("$ref", "").rsplit("/", 1)[-1:]))
            form = next((form for form in FORMS if form in named), None)
            if form is not None:
                return rng.choice(FORMS[form])
            if path.name == "uuid.json":
                return rng.choice(IDS[rng.choice(("item", "capture", "artifact", "annotation_layer"))])
        said = {name: node[name] for _, node in reversed(parts) for name in node if name not in ("properties", "required")}
        if "const" in said:
            return said["const"]
        if "enum" in said:
            return rng.choice(min((node["enum"] for _, node in parts if "enum" in node), key=len))
        kind = said.get("type") or ("object" if any("properties" in node for _, node in parts) else rng.choice(("string", "integer", "boolean", "null")))
        return getattr(self, f"_{rng.choice(kind) if isinstance(kind, list) else kind}")(parts, said, depth)

    def _object(self, parts: Sequence[tuple[Path, dict]], said: dict, depth: int) -> dict:
        members: dict[str, list] = {}
        for path, node in parts:
            for name, member in node.get("properties", {}).items():
                members.setdefault(name, []).append((path, member))
        required = {name for _, node in parts for name in node.get("required", ())}
        taken = [name for name in members if name in required or self._rng.random() < 0.4]
        return {name: self._value(members[name], depth + 1) for name in taken if any(isinstance(node, dict) for _, node in members[name])}

    def _array(self, parts: Sequence[tuple[Path, dict]], said: dict, depth: int) -> list:
        if "prefixItems" in said:
            return [round(self._rng.random() / 2, self._rng.randrange(1, 17)) for _ in said["prefixItems"]]
        items = [(path, node["items"]) for path, node in parts if "items" in node]
        least = said.get("minItems", 0)
        return [self._value(items, depth + 1) for _ in range(self._rng.randint(least, least + (2 if depth < 5 else 0)))]

    def _string(self, parts: Sequence[tuple[Path, dict]], said: dict, depth: int) -> str:
        for beginning, texts in PATTERNS.items():
            if str(said.get("pattern", "")).startswith(beginning):
                return self._rng.choice(texts)
        return self._rng.choice([text for text in TEXTS if said.get("minLength", 0) <= len(text) <= said.get("maxLength", 99)])

    def _integer(self, parts: Sequence[tuple[Path, dict]], said: dict, depth: int) -> int:
        least, most = said.get("minimum", -(2**63)), said.get("maximum", 2**63 - 1)
        return self._rng.choice([number for number in (least, most, 0, 1, 2, 3, 7, 2026, 2**53 + 1, 2**63 - 1) if least <= number <= most])

    def _number(self, parts: Sequence[tuple[Path, dict]], said: dict, depth: int) -> float:
        return self._rng.choice((0, 1, 3, 1.0, 0.1, 1.5, 3.0000000000000004, self._rng.random()))

    def _boolean(self, parts: Sequence[tuple[Path, dict]], said: dict, depth: int) -> bool:
        return self._rng.random() < 0.5

    def _null(self, parts: Sequence[tuple[Path, dict]], said: dict, depth: int) -> None:
        return None


class Case:
    """What one case draws from: a few ids and Blobs, so that what it asks reaches into what it has."""

    def __init__(self, rng: random.Random):
        self.rng = rng
        self.schemas = Schemas(rng)
        self.rows: dict[tuple[str, str], dict] = {}
        self.gone: dict[tuple[str, str], str | None] = {}
        self.created: dict[tuple[str, str], str] = {}
        self.stored = [blob for blob in BLOBS if rng.random() < 0.7]
        self._count = 0

    def chance(self, share: float) -> bool:
        return self.rng.random() < share

    # What a client sends

    def dates(self) -> dict:
        all_day = self.chance(0.4)

        def moment() -> object:
            of_day = all_day if self.chance(0.97) else not all_day
            return {"date": self.rng.choice(DATES), "tz": self.schemas.value("common/tz.json")} if of_day else self.rng.choice(INSTANTS)

        said = {key: moment() for key in ("starts_at", "due_at", "ends_at") if self.chance(0.4)}
        if "ends_at" in said and self.chance(0.9):
            said["starts_at"], said["ends_at"] = sorted((said.get("starts_at", moment()), said["ends_at"]), key=json.dumps)
        return said | ({"all_day": all_day} if all_day or self.chance(0.3) else {})

    def fields(self, kind: str) -> dict:
        if kind not in KINDS:
            return {}
        said = self.schemas.value(f"mutation/mutation.json#/$defs/closed_fields/{kind}")
        if kind == "term" and self.chance(0.9):
            said["starts_on"], said["ends_on"] = sorted((said["starts_on"], said["ends_on"]), key=json.dumps)
        if kind in ("note", "flashcard") and self.chance(0.6):
            said["refs"] = [{"key": f"r{number}", "locators": [self.locator() for _ in range(self.rng.randint(1, 2))]} for number in range(self.rng.randint(1, 2))]
        if "mcq" in said and self.chance(0.9):
            said["mcq"]["answer"] = self.rng.randrange(len(said["mcq"]["choices"]))
        for name in ("forked_from_artifact", "input_artifacts"):
            if name in said:
                said[name] = self.id("artifact") if name.startswith("forked") else self.some(IDS["artifact"])
        return said

    def locator(self) -> dict:
        kind = self.rng.choice(list(self.schemas.at("mutation/mutation.json#/$defs/closed_locators")[1]))
        said = self.schemas.value(f"locator/locator.json#/$defs/{kind}") | {"v": 1, "kind": kind}
        if kind == "media_time":
            said.pop(self.rng.choice(("capture", "blob")), None)
            if not said.keys() & {"capture", "blob"}:
                said["capture"] = ""
            said["start_ms"], said["end_ms"] = sorted((said["start_ms"], said["end_ms"]))
        if kind == "line_range":
            said["start_line"], said["end_line"] = sorted((said["start_line"], said["end_line"]))
        if "capture" in said:
            said["capture"] = self.id("capture")
        return said

    def item_data(self, kind: str | None = None) -> dict:
        kind = kind or (self.rng.choice(KINDS) if self.chance(0.97) else self.rng.choice(UNKNOWN_KINDS))
        said: dict = {}
        for _ in range(8):
            said = {"kind": kind, "title": self.text()} | self.dates() | ({"body": self.text()} if self.chance(0.4) else {}) | {"fields": self.fields(kind)}
            if not validate("mutation/mutation", {"mutation_id": scenarios.m(1), "op": "create", "entity": "item", "id": self.id("item"), "data": said}):
                break
        return said

    def text(self) -> str:
        return self.rng.choice(TEXTS)

    def id(self, entity: str) -> str:
        return self.rng.choice(IDS[entity])

    def there(self, entity: str) -> str:
        """The id of a row, of one that is living more often than not."""
        living = [id for (kind, id), row in self.rows.items() if kind == entity and ("deleted_at" not in row or self.chance(0.3))]
        return self.rng.choice(living) if living and self.chance(0.7) else self.id(entity)

    def some(self, of: Sequence, least: int = 1) -> list:
        return self.rng.sample(list(of), self.rng.randint(least, min(len(of), least + 2)))

    def capture_data(self, id: str) -> dict:
        said = {"id": id, "created_at": self.rng.choice(INSTANTS), "origin": self.schemas.value("capture/commit.json#/$defs/closed_origin")}
        for name in ("category_hint", "user_note", "url"):
            if self.chance(0.4):
                said[name] = self.schemas.value(f"capture/capture.json#/properties/{name}")
        if self.chance(0.2):
            said["timeline"] = self.schemas.value("capture/commit.json#/$defs/closed_timeline")
        return said

    def attachment_data(self, id: str) -> dict:
        said = self.schemas.value("capture/commit_attachment.json") | {"id": id, "blob_sha256": self.rng.choice(BLOBS), "cloud_policy": self.policy()}
        said.pop("original_filename_raw", None)
        if self.chance(0.1):
            said["original_filename"] = "é.txt"
            said["original_filename_raw"] = "e\u0301.txt" if self.chance(0.7) else self.rng.choice(("é.txt", "e.txt"))
        if self.chance(0.9):  # what goes together (consistency)
            said.pop("captured_at_precision", None)
            said.pop("captured_mono_ns", None)
            said.pop("seq", None)
            if said["role"] == "audio_segment":
                said["seq"] = self.rng.randrange(4)
            if "captured_at" in said:
                said["captured_at_precision"] = self.schemas.value("capture/attachment.json#/properties/captured_at_precision")
        return said

    def policy(self) -> str:
        return self.rng.choice(("blocked", "local_only", "cloud_allowed"))

    def end(self) -> str:
        if self.chance(0.2):
            return f"blob:{self.rng.choice(BLOBS)}"
        entity = self.rng.choice(("item", "item", "attachment", "tag", "capture", "artifact"))
        return f"{entity}:{self.there(entity)}"

    def relation_data(self) -> dict:
        types = self.schemas.at("relation/relation.json#/properties/type")[1].get("examples", ["about"])
        type = self.rng.choice(types) if self.chance(0.95) else "later_type"
        from_, to = self.end(), self.end()
        if type == "about" and self.chance(0.8):
            to = f"item:{self.id('item')}"
        if type.startswith("tag") and self.chance(0.8):
            to = f"tag:{self.id('tag')}"
        return {"from": from_, "type": type, "to": to}

    def tag_data(self) -> dict:
        return {"name": self.text(), "color": self.rng.choice(("#00ff00", "#123456"))}

    def recall_data(self) -> dict:
        cards = [id for (entity, id), row in self.rows.items() if entity == "item" and row["kind"] == "flashcard"]
        card = self.rng.choice(cards) if cards and self.chance(0.7) else self.id("item")
        return {"item_id": card, "rating": self.schemas.value("recall/recall.json#/properties/rating"), "at": self.rng.choice(INSTANTS)}

    # What the owner has

    def has(self, entity: str, id: str, row: dict, created: dict | None = None) -> None:
        """The row, or that it is gone; the content it was created with, or that nobody knows it."""
        self.rows.pop((entity, id), None)
        self.gone.pop((entity, id), None)
        if self.chance(0.25):
            self.gone[entity, id] = self.rng.choice((None, scenarios.GIVEN_AT, scenarios.LATER))
        else:
            self.rows[entity, id] = row
        if created is not None and self.chance(0.9):
            self.created[entity, id] = content_sha256(created)

    def seed(self) -> None:
        for id in self.some(IDS["item"], 2):
            data = self.item_data("flashcard" if self.chance(0.2) else None)
            row = {"id": id, "schema_version": 1, **data}
            if self.chance(0.2):
                row["deleted_at"] = scenarios.GIVEN_AT
            if self.chance(0.1):
                row["evidence_purged_at"] = scenarios.GIVEN_AT
            if self.chance(0.1):  # a member of a later version, kept as it came
                row["later_member"] = {"n": 2**60 + 1, "x": [1.5, None]}
            self.has("item", id, row, data)
        for id in self.some(IDS["tag"], 0):
            data = self.tag_data()
            self.has("tag", id, {"id": id, **data}, data)
        for id in self.some(IDS["capture"], 0):
            data = self.capture_data(id)
            self.has("capture", id, data | {"device_id": scenarios.PHONE} | ({"cloud_policy": self.policy()} if self.chance(0.3) else {}), {**data, "links": [], "attachments": []})
        for id in self.some(IDS["attachment"], 0):
            row = self.attachment_data(id) | {"capture_id": self.id("capture")}
            self.has("attachment", id, row | ({"detected_mime": "image/png"} if self.chance(0.3) else {}))
        for _ in range(self.rng.randrange(5)):
            data = self.relation_data()
            id = f"{data['from']}|{data['type']}|{data['to']}"
            self.has("relation", id, {"id": id, **data})
        for id in self.some(IDS["recall"], 0):
            data = self.recall_data()
            self.has("recall", id, {"id": id, **data}, data)
        for id in self.some(IDS["conflict_record"], 0):
            entity = self.rng.choice(("item", "item", "tag", "attachment", "capture"))
            target = self.there(entity)
            kept = {"set": self.changes(entity, target)} if self.chance(0.7) else {"resolved": {"at": scenarios.GIVEN_AT, "mutation_id": scenarios.m(90)}}
            self.has("conflict_record", id, {"id": id, "entity_ref": f"{entity}:{target}", **kept})
        for id in self.some(IDS["artifact"], 0):
            self.gone["artifact", id] = self.rng.choice((None, scenarios.GIVEN_AT, scenarios.LATER))

    def before(self) -> dict:
        """The rows, each at a rev of its own."""
        revs = self.rng.sample(range(1, 200), len(self.rows) + len(self.gone))
        carries = ("item", "annotation_layer")
        cache = [
            {"entity": entity, "id": id, "rev": rev, "data": data | ({"rev": rev} if entity in carries else {})}
            for ((entity, id), data), rev in zip(self.rows.items(), revs, strict=False)
        ]
        gone = [{"entity": entity, "id": id, "rev": rev, "purged_at": at} for ((entity, id), at), rev in zip(self.gone.items(), revs[len(cache):], strict=True)]
        for row in gone:  # the Hub has no journal of these
            if row["entity"] in ("capture", "tag", "conflict_record"):
                row["purged_at"] = None
        created = [{"entity": entity, "id": id, "content_sha256": sha256} for (entity, id), sha256 in self.created.items()]
        return {"change_seq": 200, "entity_cache": cache, "tombstone": gone, "created_content": created}

    # Mutations

    def changes(self, entity: str, id: str) -> dict:
        row = self.rows.get((entity, id), {})
        columns = f"{'capture' if entity == 'attachment' else entity}/{entity}.json#/properties"
        properties = self.schemas.at(columns)[1]
        user = [name for name, node in properties.items() if node.get("x-owner") == "user" and name != "fields"]
        said: dict[str, object] = {}
        if entity == "item":
            kind = row.get("kind") if row.get("kind") in KINDS and self.chance(0.95) else self.rng.choice(KINDS)
            if self.chance(0.4):
                dates = self.dates()
                keys = DATE_KEYS if self.chance(0.7) else self.some(DATE_KEYS)
                said |= {key: dates.get(key) for key in keys if key in dates or key in row}
            if self.chance(0.6):
                fields = self.fields(kind)
                keys = set(self.schemas.at(f"mutation/mutation.json#/$defs/closed_fields/{kind}")[1]["properties"])
                said |= {f"fields.{name}": fields.get(name) for name in self.some(sorted(keys))}
            user = ["title", "body"]
        if not said or self.chance(0.4):
            for name in self.some(user) if user else ("type",):
                said[name] = None if self.chance(0.1) else self.schemas.value(f"{columns}/{name}")
        if self.chance(0.05):  # a column the owner writes
            name = self.rng.choice([name for name, node in properties.items() if node.get("x-owner") != "user"])
            said[name] = row.get(name) or self.schemas.value(f"{columns}/{name}")
        keys = list(said)
        self.rng.shuffle(keys)
        return {key: self.change(row, key, said[key]) for key in keys}

    def change(self, row: dict, key: str, to: object) -> dict:
        current = row.get("fields", {}).get(key[7:]) if key.startswith("fields.") else row.get(key)
        seen = current
        if self.chance(0.2):
            seen = self.rng.choice((None, to, self.text(), 0))
        if self.chance(0.12):
            to = current
        if key == "body":
            if isinstance(to, str) and self.chance(0.15):
                to += "\r\n"
            return {"from_hash": text_hash(seen) if isinstance(seen, str) else None, "to": to}
        return {"from": seen, "to": to}

    def mutation(self) -> dict:
        op = self.rng.choices(("create", "patch", "delete", "restore", "conflict.resolve", "capture.commit"), (30, 32, 12, 8, 14, 14))[0]
        self._count += 1
        sent: dict = {"mutation_id": scenarios.m(self._count), "op": op}
        any_entity = lambda: self.rng.choices(("item", "attachment", "tag", "capture", "relation"), (55, 13, 13, 13, 6))[0]
        if op == "capture.commit":
            capture = self.capture_data(self.id("capture"))
            files = [self.attachment_data(id) for id in self.some(IDS["attachment"], 0)]
            if len(files) > 1 and self.chance(0.15):
                files[0]["id"] = files[1]["id"]
            links = [{"type": "about", "to": f"item:{self.there('item')}"} for _ in range(self.rng.choice((0, 0, 1, 2)))]
            return sent | {"capture": capture | {"links": links, "attachments": files}}
        if op == "conflict.resolve":
            id = self.there("conflict_record")
            target = self.rows.get(("conflict_record", id), {}).get("entity_ref", f"item:{self.id('item')}")
            entity, _, name = target.partition(":")
            if self.chance(0.08):
                entity = any_entity()
            sent |= {"conflict_record_id": id, "entity": entity}
            return sent | ({"set": self.changes(entity, name)} if self.chance(0.65) else {})
        entity = self.rng.choices(("item", "relation", "tag", "recall"), (55, 20, 10, 15))[0] if op == "create" else any_entity()
        data = getattr(self, f"{entity}_data")() if op == "create" else {}
        if entity == "relation":
            known = [id for (kind, id) in self.rows if kind == "relation"]
            if known and self.chance(0.3 if op == "create" else 0.7):
                id = self.rng.choice(known)
                data = data and {name: self.rows["relation", id][name] for name in ("from", "type", "to")}
            else:
                said = data or self.relation_data()
                id = f"{said['from']}|{said['type']}|{said['to']}"
        else:
            id = self.id(entity) if op == "create" else self.there(entity)
        sent |= {"entity": entity, "id": id}
        if op == "create":
            if "body" in data and self.chance(0.1):
                data["body"] += "\r\n"
            return sent | {"data": data}
        return sent | ({"set": self.changes(entity, id)} if op == "patch" else {})

    def damage(self, mutation: dict) -> dict:
        """The Mutation with one thing in it that the contract may refuse; its id and its op stay."""
        places: list[tuple[dict | list, object]] = []

        def walk(value: object) -> None:
            for key, member in (value.items() if isinstance(value, dict) else enumerate(value) if isinstance(value, list) else ()):
                if value is not mutation or key not in ("mutation_id", "op"):
                    places.append((value, key))
                    walk(member)

        damaged = json.loads(json.dumps(mutation))
        mutation = damaged
        walk(damaged)
        holder, key = self.rng.choice(places)
        way = self.rng.randrange(7)
        texts = [(holder, key) for holder, key in places if isinstance(holder[key], str)]
        ruled = [(holder, key) for holder, key in places if WRONG.get(str(holder[key])) or key in ("box", "answer")]
        if ruled and self.chance(0.4):
            holder, key = self.rng.choice(ruled)
            holder[key] = [0.5, 0.75, 0.5, 0.5] if key == "box" else 99 if key == "answer" else WRONG[holder[key]]
            return damaged
        if way > 4 and texts:
            holder, key = self.rng.choice(texts)
            holder[key] += self.rng.choice(("e\u0301", "\u1100\u1161"))
        elif way == 0:
            del holder[key]
        elif way == 1:
            holder[key] = self.rng.choice((None, True, 0, -1, 1.5, 1.0, 2**63, "", "e\u0301", [], {}))
        elif way == 2 and isinstance(holder, dict):
            holder[self.rng.choice(("later_member", "id", "rev", "deleted_at", "fields.title", "fields"))] = self.rng.choice((1, "a", {"from": None, "to": 1}))
        elif isinstance(holder[key], str):
            holder[key] += self.rng.choice(("\r", "e\u0301", "\u0000", " ", "Z"))
        return damaged

    def batch(self) -> list[dict]:
        batch: list[dict] = []
        for _ in range(self.rng.randint(1, 7)):
            mutation = self.mutation()
            if self.chance(0.12):
                mutation = self.damage(mutation)
            if batch and self.chance(0.1):
                earlier = self.rng.choice(batch)
                mutation = self.rng.choice((earlier, {**mutation, "mutation_id": earlier["mutation_id"]}, {**earlier, "mutation_id": mutation["mutation_id"]}))
            batch.append(mutation)
        return batch


def apply_case(rng: random.Random) -> dict:
    case = Case(rng)
    case.seed()
    batch = case.batch()
    answered = []
    if case.chance(0.15):  # what the owner answered before, and one a conflict of which it still has
        id = rng.choice(batch)["mutation_id"]
        answered.append(rng.choice((
            {"mutation_id": id, "result": "applied"}, {"mutation_id": id, "result": "rejected", "reason": "schema"},
            {"mutation_id": id, "result": "conflict", "applied_fields": [], "conflicted_fields": ["title"], "conflict_record_ids": [id]},
        )))
    if case.chance(0.2):  # judged before, and its answer forgotten
        id = rng.choice([mutation for mutation in batch if mutation["op"] == "patch"] or batch)["mutation_id"]
        case.has("conflict_record", id, {"id": id, "entity_ref": f"item:{case.id('item')}", "set": {"title": {"from": "a", "to": "b"}}})
    return {"now": NOW, "device_id": scenarios.PHONE, "stored_blobs": case.stored, "answered": answered, "before": case.before(), "batch": batch}


def purge_case(rng: random.Random) -> dict:
    case = Case(rng)
    blob = rng.choice(BLOBS[:3])
    case.seed()
    for (entity, _), row in case.rows.items():  # more of them reach the Blob than chance would have
        if entity == "attachment" and case.chance(0.5):
            row["blob_sha256"] = blob
        for ref in row.get("fields", {}).get("refs", ()) if entity == "item" else ():
            for locator in ref["locators"]:
                for name in sorted(locator.keys() & {"blob", "strokes"}):  # a set has another order in each process
                    if case.chance(0.5):
                        locator[name] = blob
    reached = [id for (entity, id), row in case.rows.items() if entity == "item" and (blob in json.dumps(row) or "capture" in json.dumps(row))]
    items = case.some(reached, 0) if reached else []
    if case.chance(0.15):
        items.append(case.id("item"))
    before = case.before()
    return {"now": NOW, "device_id": scenarios.PHONE, "stored_blobs": case.stored, "answered": [], "before": before, "batch": case.batch(), "purge": {"blob_sha256": blob, "item_ids": sorted(set(items))}}


def purge_capture_case(rng: random.Random) -> dict:
    case = Case(rng)
    case.seed()
    captures = sorted(id for entity, id in case.rows if entity == "capture")
    capture = rng.choice(captures) if captures and case.chance(0.9) else case.id("capture")
    for (entity, _), row in case.rows.items():  # more of them reach the Capture, and its Blobs stay with another, than chance would have
        if entity == "attachment" and case.chance(0.4):
            row["capture_id"] = capture
        if entity == "attachment" and case.chance(0.4):
            row["blob_sha256"] = rng.choice(BLOBS[:2])
        for ref in row.get("fields", {}).get("refs", ()) if entity == "item" else ():
            for locator in ref["locators"]:
                if "capture" in locator and case.chance(0.6):
                    locator["capture"] = capture
    return {"now": NOW, "device_id": scenarios.PHONE, "stored_blobs": case.stored, "answered": [], "before": case.before(), "batch": case.batch(), "capture_id": capture}


OVER = (
    scenarios.THIRTY_DAYS, scenarios.OVER_THIRTY_DAYS, "2026-04-01T00:30:00.000Z", "2026-04-01T00:30:00.001Z", "2026-04-01T01:00:00.000Z", "2026-04-01T01:00:00.001Z",
    "2026-04-02T00:00:00.000Z", NOW,
)
"""When the trash is looked at: about thirty days after each of the times something was deleted at."""


def expire_case(rng: random.Random) -> dict:
    case = Case(rng)
    case.seed()
    for (entity, _), row in case.rows.items():
        if entity == "item" and case.chance(0.6):
            row["deleted_at"] = rng.choice((scenarios.GIVEN_AT, scenarios.LATER, NOW, "2025-12-31T23:59:59.999Z", "2027-01-01T00:00:00.000Z"))
    for (entity, _), row in case.rows.items():  # an open record keeps its Item: some are resolved
        if entity == "conflict_record" and case.chance(0.5) and row.pop("set", None):
            row["resolved"] = {"at": scenarios.GIVEN_AT, "mutation_id": scenarios.m(90)}
    before = case.before()
    asked = {"now": rng.choice(OVER), "applied_at": NOW, "device_id": scenarios.PHONE, "stored_blobs": case.stored, "answered": [], "before": before, "batch": case.batch()}
    return asked | ({"item_ids": case.some(IDS["item"])} if case.chance(0.3) else {})


HEADS = (
    b"%PDF-", b"%PDF-1.7\n", b"PK\x03\x04", b"PK\x05\x06", cfb_writer.MAGIC, b"\x89PNG\r\n\x1a\n", b"\xff\xd8\xff", b"RIFF\0\0\0\0WEBP", b"RIFF\0\0\0\0WAVE", b"RIFF",
    b"\0\0\0\x18ftypheic", b"\0\0\0\x18ftypmp42", b"\0\0\0\x18ftypmsf1", b"\0\0\0\x18ftyp", b"\xff\xf1", b"\xff\xf1\x50\x80", b"\xff\xf9", b"\xff\xf0", b"\xff\xfb", b"\xff\xe0", b"\xff", b"ID3",
    b"\xef\xbb\xbf", b"\xff\xfe", b"\xfe\xff", b"\xef\xbb\xbf%PDF-", b"\xff\xfe%PDF-1.7\n1", b"\xfe\xff%PDF-1.7\n\xd8\x00", b"",
)
NAMES = ("a", "노트", "a.b", ".hidden", "a/b", "a\\b.pdf/c", "", "e\u0301", "a.")
PARTS = ("x", "[Content_Types].xml", "word/document.xml", "ppt/presentation.xml", "xl/workbook.xml", "mimetype", "a.txt", "A.txt", "dir/", "../a", "/a", "C:x", "a\\..\\b", "강의.txt",
         "a\u202eb", "", "a\0b", "e\u0301", "é")
ROOTS = ("WordDocument", "worddocument", "Workbook", "Book", "PowerPoint Document", "FileHeader", "EncryptedPackage", "\x06DataSpaces", "Other", "강의")


def _unicode_name(name: str) -> bytes:
    """The extra field that gives a member listed as x another name."""
    said = struct.pack("<BL", 1, zlib.crc32(b"x")) + name.encode()
    return struct.pack("<HH", 0x7075, len(said)) + said


def _member(rng: random.Random, name: str, compression: int) -> tuple[zipfile.ZipInfo, str]:
    entry = zipfile.ZipInfo("a", (2026, 3, 2, 0, 0, 0))
    entry.filename = name
    entry.create_system = 3  # as everywhere but on Windows
    entry.compress_type = compression
    if rng.random() < 0.02:
        entry.external_attr = 0o120777 << 16
    if name == "x":
        entry.extra = _unicode_name(rng.choice(("a.txt", "mimetype", "../b", "word/document.xml", "")))
    elif rng.random() < 0.08:
        entry.extra = rng.choice((b"\x01\x00\x08\x00" + bytes(8), b"\x75\x70\x05\x00\x01" + bytes(4), _unicode_name("a"), b"\x55\x54\x01\x00\x00", b"\x01\x00\xff\x00", b"\x01"))
    if name != "mimetype":
        return entry, rng.choice(("", "x"))
    if rng.random() < 0.15:
        entry.compress_type = rng.choice((zipfile.ZIP_BZIP2, zipfile.ZIP_LZMA))
    return entry, "application/hwp+zip" + rng.choice(("", "", "\n", " ", "x", " " * 230, " " * 9000))


IN_CP949 = {"name.txt": "과제.txt", "dir/one.txt": "과제/가.txt", "two.txt": "똠.txt"}
"""Members named so are listed under these names in CP949, which zipfile does not write. None is among PARTS: there the Hub refuses
what the phone takes (ZipNames.shownName)."""


def _in_cp949(whole: bytes) -> bytes:
    for name, korean in IN_CP949.items():
        spelled = korean.encode("cp949")
        whole = whole.replace(name.encode(), spelled + b"_" * (len(name) - len(spelled)))
    return whole


def _with_large_numbers(rng: random.Random, whole: bytes) -> bytes:
    """The ZIP with numbers of its list in an extra field, or with the end record of a ZIP past 4 GiB: most of them right."""
    end, at = whole.rfind(b"PK\x05\x06"), whole.find(b"PK\x01\x02")
    if at < 0 or end < at or len(whole) != end + 22:  # an empty one, or one with a comment
        return whole
    listed_at, entries = at, []
    while whole[at : at + 4] == b"PK\x01\x02":
        name, extra, comment = struct.unpack_from("<HHH", whole, at + 28)
        entry = bytearray(whole[at : at + 46 + name + extra + comment])
        at += len(entry)
        if rng.random() < 0.5:
            left = [place for place in (24, 20, 42) if rng.random() < 0.6]  # size, compressed size, place: in this order in the field
            numbers = [struct.unpack_from("<L", entry, place)[0] for place in left]
            if numbers and rng.random() < 0.2:
                numbers[rng.randrange(len(numbers))] = rng.choice((0, 1, 2**32, 2**63 - 1, 2**63, 2**64 - 1))
            field = b"".join(struct.pack("<Q", number) for number in numbers)
            field = rng.choice((field, field, field, field, field[:-8], field[:-1], field + bytes(4)))
            for place in left:
                entry[place : place + 4] = b"\xff" * 4
            entry[46 + name : 46 + name] = struct.pack("<HH", 1, len(field)) + field
            struct.pack_into("<H", entry, 30, extra + 4 + len(field))
        entries.append(bytes(entry))
    listed, count = b"".join(entries), len(entries)
    if rng.random() < 0.5:
        return whole[:listed_at] + listed + struct.pack("<4sHHHHLLH", b"PK\x05\x06", 0, 0, count, count, len(listed), listed_at, 0)
    record = [b"PK\x06\x06", 44, 45, 45, 0, 0, count, count, len(listed), listed_at]
    locator = [b"PK\x06\x07", 0, listed_at + len(listed), 1]
    if rng.random() < 0.4:
        said, place = rng.choice(((record, 1), (record, 8), (record, 9), (locator, 1), (locator, 2), (locator, 3)))
        said[place] = rng.choice((0, 1, 2, said[place] + 1, max(said[place] - 1, 0), 2**32 - 1))
    large = struct.pack("<4sQHHLLQQQQ", *record) + struct.pack("<4sLQL", *locator)
    return whole[:listed_at] + listed + large + b"PK\x05\x06" + bytes(4) + b"\xff" * 12 + bytes(2)


def _zip(rng: random.Random) -> bytes:
    held = io.BytesIO()
    names = rng.sample(PARTS, rng.randint(0, 5)) if rng.random() < 0.25 else rng.sample(PARTS[:9], rng.randint(1, 7))
    if rng.random() < 0.2:
        names += rng.sample(sorted(IN_CP949), rng.randint(1, 2))
    if names and rng.random() < 0.05:
        names.append(rng.choice(names))
    with warnings.catch_warnings(), zipfile.ZipFile(held, "w", rng.choice((zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED))) as archive:
        warnings.simplefilter("ignore")  # of a name that is there twice
        for name in names:
            archive.writestr(*_member(rng, name, archive.compression), compresslevel=9)
        if rng.random() < 0.1:
            archive.comment = rng.choice((b"c", b"PK\x05\x06", b"c" * 300))
    whole = bytearray(_in_cp949(held.getvalue()))
    way, listed = rng.random(), whole.find(b"PK\x01\x02")
    if listed >= 0 and way < 0.06:  # encrypted, or another flag
        whole[listed + 8] = rng.choice((1, 1, 1, 9, 0x20, 0x40))
    elif listed >= 0 and way < 0.12:  # the version it needs, its flags, its method
        whole[listed + rng.choice((6, 9, 10))] = rng.choice((0, 1, 8, 12, 20, 63, 64, 255))
    content = whole.find(b"application/hwp+zip")
    if content >= 0 and way > 0.8:  # what does not agree with its CRC, or with what the list says of its size
        of_it = max((at for at in range(listed, content + len(whole)) if whole[at : at + 4] == b"PK\x01\x02" and whole[at + 46 : at + 54] == b"mimetype"), default=listed)
        at, byte = rng.choice(((content, 0), (of_it + 24, 0), (of_it + 24, 250), (of_it + 20, 1), (of_it + 20, 250), (of_it + 16, 0), (of_it + 42, 1)))
        whole[at] = byte
        if byte == 1:
            whole[of_it + 24] = 250
    if rng.random() < 0.2:
        whole = bytearray(_with_large_numbers(rng, bytes(whole)))
    if rng.random() < 0.1:
        whole[:0] = rng.choice((b"MZ" * rng.randint(1, 40), b"PK\x03\x04"))
    return bytes(whole)


def _compound(rng: random.Random) -> bytes:
    tree = {name: {"WordDocument": b"x"} if rng.random() < 0.15 else b"x" * rng.choice((0, 10, 5000)) for name in rng.sample(ROOTS, rng.randint(0, 4))}
    with tempfile.TemporaryDirectory() as directory:
        return cfb_writer.write(Path(directory) / "file", tree).read_bytes()


def _text(rng: random.Random) -> bytes:
    letters = "".join(rng.choice(("강", "a", "\n", "뷁", "\U0001f4d3", "é", "\ue000", "\u0080", "똠", "漢")) for _ in range(rng.randint(1, 12)))
    encoding = rng.choice(("utf-8", "cp949", "utf-16", "utf-16-le", "utf-16-be", "utf-8-sig"))
    return letters.encode(encoding, "ignore")


def _bytes(rng: random.Random) -> list[bytes | tuple[bytes, int]]:
    way = rng.choice((0, 0, 0, 0, 1, 1, 2, 3, 4, 5))
    if way == 0:
        whole = _zip(rng)
    elif way == 1:
        whole = _compound(rng)
    elif way == 2:
        whole = _text(rng)
    elif way == 3:
        whole = rng.choice(HEADS) + rng.choice((b"", _text(rng), rng.randbytes(rng.randint(1, 12))))
    elif way == 4:  # two bytes of CP949, or of nothing
        whole = b"a" + bytes((rng.randrange(0x80, 0x100), rng.randrange(0x40, 0x100))) * rng.randint(1, 3)
    else:  # the sample ends in it
        end = rng.choice((_text(rng), b"%PDF-1.7", rng.randbytes(3), b"\0"))
        return [(b"a", rng.choice((64 * 1024, 1024, 1019)) - rng.randint(0, 6)), end, rng.choice((b"", b"a", _text(rng)))]
    if way < 4 and whole and rng.random() < 0.25:  # damaged
        cut = bytearray(whole)
        for _ in range(rng.randint(1, 3)):
            at = rng.randrange(min(len(cut), rng.choice((80, 600, len(cut)))))
            cut[at] = rng.choice((0, 1, 0xFF, cut[at] ^ 1, rng.randrange(256)))
        whole = bytes(cut[: rng.randrange(len(cut))] if rng.random() < 0.3 else cut)
    return [whole]


def media_type_case(rng: random.Random) -> dict:
    parts = [part if isinstance(part, tuple) else (part, 1) for part in _bytes(rng)]
    extension = rng.choice((*formats.BY_EXTENSION, "bin", "PDF", "Csv", ""))
    name = rng.choice(NAMES) + rng.choice((".", "", "..")) + extension
    declared = rng.choice((*formats.BY_MEDIA_TYPE, formats.XLS, formats.XLS, "x/y"))
    return {
        "bytes": [{"hex": part.hex()} | ({"times": times} if times != 1 else {}) for part, times in parts if part],
        "original_filename": name if rng.random() < 0.8 else None, "declared_mime": declared if rng.random() < 0.5 else None,
    }


def _number(rng: random.Random) -> str:
    way = rng.randrange(5)
    if way == 0:
        return repr(struct.unpack("<d", rng.randbytes(8))[0])
    if way == 1:
        return repr(rng.random() * 10 ** rng.randint(-20, 25))
    if way == 2:
        return str(rng.randint(-(10**30), 10**30) if rng.random() < 0.5 else rng.choice((2**53 + 1, 2**63, -(2**63) - 1, 0)))
    if way == 3:
        return f"{rng.choice(('', '-'))}{rng.randrange(1000)}.{rng.randrange(10**6)}{rng.choice(('', 'e5', 'E-7', 'e+22', 'e-320'))}"
    return rng.choice(("-0", "-0.0", "0.0", "1e16", "1e15", "123456789012345680.0", "1e-4", "0.00001", "5e-324", "1.7976931348623157e308", "1E2"))


def canonical_json_case(rng: random.Random) -> dict:
    def value(depth: int) -> str:
        way = rng.randrange(7 if depth < 3 else 4)
        if way < 2:
            return _number(rng)
        if way == 2:
            return json.dumps(rng.choice(TEXTS) + rng.choice(("", "\u007f", "\u0000", "\u001f", "e\u0301", "\uffff")), ensure_ascii=rng.random() < 0.5)
        if way == 3:
            return rng.choice(("true", "false", "null"))
        if way == 4:
            return "[" + ", ".join(value(depth + 1) for _ in range(rng.randrange(4))) + "]"
        names = rng.sample((*TEXTS, "b", "B", "\uffff", "\U00010000", ""), rng.randrange(5))
        return "{" + ",".join(f"{json.dumps(name)}:{value(depth + 1)}" for name in names) + "}"

    while True:
        said = value(0)
        try:
            canonical_json(loads_strict(said))
        except ValueError:
            continue
        return {"json": said}


CASES: dict[str, Callable[[random.Random], dict]] = {
    "apply": apply_case, "purge": purge_case, "media_type": media_type_case, "canonical_json": canonical_json_case, "expire": expire_case,
    "purge_capture": purge_capture_case,
}


class OneDatabase(Hub):
    """A Hub that answers every case from one open database, emptied before each: opening one takes longer than the answer."""

    def __init__(self, directory: Path):
        super().__init__(directory)
        self._loop = asyncio.Runner()
        layout = Layout(self._empty)
        self._lock = HubLock.acquire(layout.lock_file)
        self._lock.__enter__()
        self._db = self._loop.run(Database.open(layout, lock=self._lock, create=False))
        self._blobs = BlobStore(self._db, blobs_dir=layout.blobs, staging_dir=layout.staging, uploads_dir=layout.uploads)
        self._filled = ("devices", "blobs", "sync_index", "purge_journal", "created_content", "applied_mutations", *store.TABLES.values())

    def close(self) -> None:
        self._loop.run(self._db.close())
        self._lock.__exit__(None, None, None)
        self._loop.close()

    def _with_database(self, use):
        def empty(tx: Tx) -> None:
            tx.execute("PRAGMA defer_foreign_keys = ON")
            for table in self._filled:
                tx.execute(f"DELETE FROM {table}")

        async def run():
            await self._db.write(empty)
            return await use(self._db, self._blobs)

        return self._loop.run(run())


def numbers(cases: int) -> list[tuple[str, int]]:
    return [(operation, number) for operation, share in SHARES.items() for number in range(round(cases * share))]


def answers_of(operation: str, vector: dict) -> Iterator[tuple[str, ...]]:
    """What the Hub said, to be counted."""
    if operation == "apply":
        for mutation, result in zip(vector["batch"], vector["results"], strict=True):
            entity = mutation.get("entity")
            yield operation, mutation["op"], entity if entity in list(store.Entity) else "-", result["result"], result.get("reason", "")
    elif operation in ("purge", "purge_capture"):
        yield operation, vector["result"], vector["why"] or ""
    elif operation == "expire":
        yield operation, "chosen" if "item_ids" in vector else "over", str(min(len(vector["expired"]), 3))
    elif operation == "media_type":
        yield operation, str(vector["detected_mime"])
    else:
        yield (operation,)


def written(seed: int, asked: Sequence[tuple[str, int]]) -> tuple[list[tuple[str, str]], Counter[tuple[str, ...]]]:
    """Each case with the Hub's answer, a line, and how often each answer came."""
    lines, counts = [], Counter()
    with tempfile.TemporaryDirectory() as scratch, warnings.catch_warnings():
        warnings.filterwarnings("ignore", "Empty unicode path extra field")  # of zipfile, on a file made so
        hub = OneDatabase(Path(scratch))
        try:
            for operation, number in asked:
                vector = {"about": f"seed {seed}, {operation}/{number}"} | CASES[operation](random.Random(f"{seed}/{operation}/{number}"))
                try:
                    vector |= getattr(hub, operation)(vector)
                except Exception as error:
                    raise RuntimeError(f"the Hub gave no answer to {operation}/{number} of seed {seed}") from error
                counts.update(answers_of(operation, vector))
                lines.append((operation, json.dumps(vector, ensure_ascii=False, separators=(",", ":"))))
        finally:
            hub.close()
    return lines, counts


def main(arguments: Sequence[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__.partition("\n")[0])
    parser.add_argument("directory", type=Path)
    parser.add_argument("--seed", type=int, default=SEED)
    parser.add_argument("--cases", type=int, default=6000)
    parser.add_argument("--processes", type=int, default=4)
    parser.add_argument("--only", help="one case, as apply/123")
    said = parser.parse_args(arguments)
    seed = said.seed
    print(f"seed {seed}", flush=True)
    asked = numbers(said.cases)
    if said.only:
        operation, _, number = said.only.partition("/")
        asked = [(operation, int(number))]
    started, counts = time.monotonic(), Counter()
    said.directory.mkdir(parents=True, exist_ok=True)
    files = {operation: (said.directory / f"{operation}.jsonl").open("w", encoding="utf-8", newline="\n") for operation in {operation for operation, _ in asked}}
    shares = [asked[start::said.processes * 4] for start in range(said.processes * 4)]
    with ProcessPoolExecutor(said.processes) as pool:
        for lines, share in pool.map(written, [seed] * len(shares), shares):
            counts += share
            for operation, line in lines:
                files[operation].write(line + "\n")
    for file in files.values():
        file.close()
    for answer, times in sorted(counts.items()):
        print(f"{times:7} {' '.join(answer)}")
    print(f"{len(asked)} cases of seed {seed} in {time.monotonic() - started:.0f} s")


if __name__ == "__main__":
    main()
