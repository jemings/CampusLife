"""클라우드 전송 막기 (#8 decision 28, D8): a Capture's files made stricter from the Captures page.

Each file whose own cloud_policy is looser than the choice (local_only or blocked) is patched through the applier from
the policy the page showed (D18), so a file changed since loses its compare-and-set and keeps what it has (the page
sends the user to the Conflicts page). Nothing else changes: the gateway reads the policy at each call, so the next
send of the file, or of anything made of it, is refused, and the jobs are left as they are. What already went out
cannot be taken back; the answer says how many times each file's bytes did (decision 31). Making a file looser is
not done here: a lecture's recordings and photos are let go from their session's page (lectures.allow_cloud).
"""

from __future__ import annotations

import json
from collections.abc import Mapping
from dataclasses import dataclass
from typing import TYPE_CHECKING

from campuslife_contracts.policy import CLOUD_POLICIES

from . import mutations
from .db import Snapshot, Tx
from .item_form import derived
from .providers.sent import Sent, of_blobs

if TYPE_CHECKING:
    from .core import Core

RESTRICTED_TO = ("local_only", "blocked")
"""What a file can be made: never looser than it is (cloud_allowed is not a choice)."""


class NotRestrictable(ValueError):
    """The form names no file, a file that is not the Capture's, a policy that is not one, or a choice that is not
    stricter than cloud_allowed."""


@dataclass(frozen=True)
class Restricted:
    results: tuple[dict, ...]
    """The applier's result of each patch, in the order of patched(seen, to)."""
    sent: Mapping[str, Sent]
    """N of each patched file's Blob that went out at least once (none: the Blob never went out)."""


def files_of(runner: Tx | Snapshot, capture_id: str) -> list[dict]:
    """The Attachments of a Capture, in the order they were committed."""
    return [json.loads(data) for (data,) in runner.execute("SELECT data FROM attachments WHERE capture_id = ? ORDER BY rowid", (capture_id,))]


def patched(seen: Mapping[str, str], to: str) -> list[str]:
    """The ids of the files in seen a restrict to `to` changes: those the page showed looser than it, sorted."""
    return sorted(attachment_id for attachment_id, shown in seen.items() if CLOUD_POLICIES.index(shown) > CLOUD_POLICIES.index(to))


async def restrict(core: Core, capture_id: str, seen: Mapping[str, str], to: str, seed: str) -> Restricted:
    """The Capture's files in seen (each id with the policy the page showed) looser than `to`, each patched to it.

    Sent again, the same seed makes the patches duplicates. N is read after the patches, in the transaction after them."""
    held = {attachment["id"]: attachment for attachment in await core.db.read(lambda snap: files_of(snap, capture_id))}
    if to not in RESTRICTED_TO or not seen or any(each not in held for each in seen) or any(shown not in CLOUD_POLICIES for shown in seen.values()):
        raise NotRestrictable("Restrict from the Captures page: it names the files of one Capture, what each is now, and local_only or blocked.")
    order = patched(seen, to)
    patches = [
        {"mutation_id": derived(seed, "restrict", index), "op": "patch", "entity": "attachment", "id": attachment_id,
         "set": {"cloud_policy": {"from": seen[attachment_id], "to": to}}}
        for index, attachment_id in enumerate(order)
    ]
    results = await mutations.apply(core.db, patches, core.hub_device) if patches else []
    shas = [held[attachment_id]["blob_sha256"] for attachment_id in order]
    sent = await core.db.read(lambda snap: of_blobs(snap, shas))
    return Restricted(tuple(results), sent)
