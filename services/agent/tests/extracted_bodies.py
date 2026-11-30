"""What an extractor returned in the child, made into the body the Hub would store: the contract check every
extractor test runs its output through (decision 9: a ref the contract refuses fails the whole body)."""

from __future__ import annotations

import hashlib
import json

from campuslife_hub.extract import bodies
from campuslife_hub.extract.extracted import Extracted
from campuslife_hub.extract.limits import Limits

BLOB = hashlib.sha256(b"synthetic input").hexdigest()


def stored(result: Extracted, *, extractor_id: str = "under_test", params: dict | None = None, limits: Limits = Limits()) -> dict:
    """The extraction body the Hub builds from result; bodies.Rejected when the contract refuses it."""
    child_result = {"blocks": result.blocks, "warnings": [{"code": code} for code in result.warnings]}
    data = bodies.extraction(BLOB, {"id": extractor_id, "version": "1", "params": params or {}}, json.loads(json.dumps(child_result)), limits)
    return json.loads(data)


def rows(result: Extracted) -> list[tuple[str, str | None, dict]]:
    """(block_type, text, the first ref) of each block."""
    return [(block["block_type"], block.get("text"), block["refs"][0]) for block in result.blocks]
