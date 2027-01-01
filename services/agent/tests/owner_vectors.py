"""Writes the owner vectors, packages/api-contracts/owner/vectors (HARNESS.md "주인 기기 vector", D50).

    uv run python tests/owner_vectors.py

The Hub answers what owner_scenarios.py asks. The files are the same bytes each time; test_owner_vectors.py says when they
are not what this writes. A vector is changed here and never by hand.
"""

from __future__ import annotations

import json
import re
import tempfile
import unicodedata
from collections.abc import Iterator, Sequence
from pathlib import Path

import owner_scenarios as scenarios
from campuslife_contracts import contract_root
from owner_hub import EMPTY, Hub

VECTORS = contract_root() / "owner" / "vectors"
LINE = 180
"""A value that fits on a line of this length stands on one."""


def on_disk(directory: Path = VECTORS) -> list[Path]:
    return sorted(path for path in directory.rglob("*") if path.is_file())


def answered(hub: Hub, operation: str, vector: dict) -> dict:
    """The vector with the Hub's answer to its inputs in place of the one it has."""
    return vector | getattr(hub, operation)(vector)


def _without(blobs: Sequence[str], gone: Sequence[str]) -> list[str]:
    return [blob for blob in blobs if blob not in gone]


def _blobs_in(steps: Sequence[object]) -> list[str]:
    said = json.dumps([step for step in steps if isinstance(step, dict)])
    return [blob for blob in scenarios.BLOBS if blob in said]


def _after(hub: Hub, given: Sequence[dict | scenarios.At | scenarios.Purge | scenarios.PurgeCapture], stored: list[str]) -> tuple[dict, list[str], list[dict]]:
    """The rows, the Blobs and the answers of an owner that did what was given."""
    rows, answers = EMPTY, []
    for step in given:
        if isinstance(step, scenarios.Purge | scenarios.PurgeCapture):
            asked = {"now": scenarios.GIVEN_AT, "stored_blobs": stored, "before": rows}
            said = hub.purge(asked | {"purge": _purge(step)}) if isinstance(step, scenarios.Purge) else hub.purge_capture(asked | {"capture_id": step.capture})
            stored = _without(stored, said["removed_blobs"])
        else:
            now, step = (step.now, step.mutation) if isinstance(step, scenarios.At) else (scenarios.GIVEN_AT, step)
            said = hub.apply({"now": now, "device_id": scenarios.PHONE, "stored_blobs": stored, "answered": answers, "before": rows, "batch": [step]})
            if said["results"][0]["result"] not in ("applied", "conflict"):
                raise ValueError(f"what was given is refused: {step} {said['results'][0]}")
            answers = said["after"].pop("answered")
        rows = said["after"]
    return rows, stored, answers


def _purge(purge: scenarios.Purge) -> dict:
    return {"blob_sha256": purge.blob, "item_ids": list(purge.items)}


def _apply_vector(hub: Hub, asked: scenarios.Apply) -> dict:
    rows, stored, answers = _after(hub, asked.given, _blobs_in((*asked.given, *asked.batch)))
    sent = {mutation["mutation_id"] for mutation in asked.batch}
    return {
        "about": asked.about, "now": scenarios.NOW, "device_id": scenarios.PHONE, "stored_blobs": _without(stored, asked.lost),
        "answered": [] if asked.forgotten else [answer for answer in answers if answer["mutation_id"] in sent],
        "before": rows if asked.rows is None else dict(asked.rows), "batch": list(asked.batch),
    }


def _purge_vector(hub: Hub, asked: scenarios.PurgeOf) -> dict:
    rows, stored, _ = _after(hub, asked.given, [*_blobs_in(asked.given), *asked.held])
    return {"about": asked.about, "now": scenarios.NOW, "stored_blobs": _without(stored, asked.lost), "before": rows, "purge": _purge(asked.purge)}


def _purge_capture_vector(hub: Hub, asked: scenarios.PurgeOfCapture) -> dict:
    rows, stored, _ = _after(hub, asked.given, _blobs_in(asked.given))
    return {"about": asked.about, "now": scenarios.NOW, "stored_blobs": _without(stored, asked.lost), "before": rows, "capture_id": asked.capture}


def _expire_vector(hub: Hub, asked: scenarios.Expire) -> dict:
    rows, _, _ = _after(hub, asked.given, _blobs_in(asked.given))
    return {"about": asked.about, "now": asked.now, "before": rows} | ({} if asked.items is None else {"item_ids": list(asked.items)})


def _asked(hub: Hub) -> Iterator[tuple[str, str, dict]]:
    for name, apply in scenarios.APPLY.items():
        yield "apply", name, _apply_vector(hub, apply)
    for name, purge in scenarios.PURGE.items():
        yield "purge", name, _purge_vector(hub, purge)
    for name, purge in scenarios.PURGE_CAPTURE.items():
        yield "purge_capture", name, _purge_capture_vector(hub, purge)
    for name, expire in scenarios.EXPIRE.items():
        yield "expire", name, _expire_vector(hub, expire)
    for name, file in scenarios.MEDIA_TYPE.items():
        yield "media_type", name, {"about": file.about, "bytes": list(file.parts), "original_filename": file.name, "declared_mime": file.declared}
    for name, value in scenarios.CANONICAL_JSON.items():
        yield "canonical_json", name, {"about": value.about, "json": value.text}


def _on_one_line(value: object) -> str:
    """JSON; a string whose letters do not show what it is (decomposed, or with a character nobody sees) is escaped."""
    if isinstance(value, dict):
        return "{" + ", ".join(f"{_on_one_line(name)}: {_on_one_line(member)}" for name, member in value.items()) + "}"
    if isinstance(value, list):
        return "[" + ", ".join(map(_on_one_line, value)) + "]"
    shows = isinstance(value, str) and re.sub(r"[\n\r\t]", "", value).isprintable() and unicodedata.is_normalized("NFC", value)
    return json.dumps(value, ensure_ascii=not shows)


def _text_of(value: object, indent: str = "") -> str:
    """JSON, broken into lines only where it does not fit on one."""
    line = _on_one_line(value)
    if not isinstance(value, dict | list) or not value or indent and len(indent) + len(line) <= LINE:
        return line
    inner = indent + "  "
    if isinstance(value, dict):
        return "{\n" + ",\n".join(f"{inner}{_on_one_line(name)}: {_text_of(member, inner)}" for name, member in value.items()) + f"\n{indent}}}"
    return "[\n" + ",\n".join(inner + _text_of(member, inner) for member in value) + f"\n{indent}]"


def generated(hub: Hub) -> Iterator[tuple[str, str]]:
    """Every vector file, by its path below VECTORS, with its text."""
    for operation, name, vector in _asked(hub):
        yield f"{operation}/{name}.json", _text_of(answered(hub, operation, vector)) + "\n"


def write(directory: Path = VECTORS) -> list[str]:
    """Write every vector under directory and remove what is none; the paths written."""
    with tempfile.TemporaryDirectory() as scratch:
        texts = dict(generated(Hub(Path(scratch))))
    for path in on_disk(directory):
        if path.relative_to(directory).as_posix() not in texts:
            path.unlink()
    for name, text in texts.items():
        path = directory / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8", newline="\n")
    return list(texts)


if __name__ == "__main__":
    print(f"{len(write())} vectors in {VECTORS}")
