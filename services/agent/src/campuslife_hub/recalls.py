"""The recalls of flashcards (#66 decision 2). A recall is only created; it goes with its card, when that leaves the
trash or a purge takes it."""

from __future__ import annotations

import json
from collections.abc import Iterable

from .db import Snapshot, Tx


def ids_of(runner: Tx | Snapshot, item_ids: Iterable[str]) -> tuple[str, ...]:
    rows = runner.execute("SELECT id FROM recalls WHERE item_id IN (SELECT value FROM json_each(?)) ORDER BY id", (json.dumps(list(item_ids)),))
    return tuple(recall_id for (recall_id,) in rows)
