"""클라우드 전송 막기 (#8 decision 28, D8): a Capture's files made stricter from the Captures page.

Every file of the Capture whose policy, as the page showed it or as it is now, is looser than the choice (local_only
or blocked) is patched through the applier to it, from the policy the page showed (D18). A file that changed since the
page was drawn therefore loses its compare-and-set, also when it was let go since and the page showed it as strict as
the choice: the applier keeps the patch in a ConflictRecord, whose stricter value the gateway reads (#18 decision 11),
and the answer sends the user to the Conflicts page. Patching from the policy as it is now would overwrite another
device's change without a compare-and-set, so it is not done.

A patch's id is made of the page's seed, the file and the choice: the form sent again with the same choice repeats its
patches, and sent again with another choice makes new ones, which lose to the first. What a restrict did is read back
(outcome) from what the applier recorded for those ids and from the files as they are, so the answer, reloaded or
reached by sending the form again, says the same.

Nothing else changes: the gateway reads the policy at each call, so the next send of a file, or of anything made of it,
is refused, and the jobs are left as they are. What already went out cannot be taken back; the answer says how many
times each file made stricter went out (decision 31). Making a file looser is not done here: a lecture's recordings and
photos are let go from their session's page (lectures.allow_cloud).
"""

from __future__ import annotations

import enum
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
    """The applier's result of each patch, in the order of patched()."""
    sent: Mapping[str, Sent]
    """N of each patched file's Blob that went out at least once (none: the Blob never went out)."""


class Change(enum.StrEnum):
    MADE = "made"
    """The applier made the file the choice."""
    LOST = "lost"
    """The file changed since the page was drawn: its patch is kept in a ConflictRecord."""
    REFUSED = "refused"
    """The applier refused the patch (such as a file purged since)."""
    UNCHANGED = "unchanged"
    """No patch: the page showed it, and it is, as strict as the choice or stricter."""


@dataclass(frozen=True)
class FileOutcome:
    attachment: dict
    """The file as it is now."""
    change: Change
    result: dict | None
    """What the applier recorded for its patch, when there was one."""
    sent: Sent | None
    """N of its Blob, for a file made stricter that went out at least once."""


def files_of(runner: Tx | Snapshot, capture_id: str) -> list[dict]:
    """The Attachments of a Capture, in the order they were committed."""
    return [json.loads(data) for (data,) in runner.execute("SELECT data FROM attachments WHERE capture_id = ? ORDER BY rowid", (capture_id,))]


def mutation_id(seed: str, attachment_id: str, to: str) -> str:
    """The id of the patch of one file to `to` from the page that drew seed."""
    return derived(seed, f"restrict:{attachment_id}:{to}", 0)


def _looser(policy: str, to: str) -> bool:
    return CLOUD_POLICIES.index(policy) > CLOUD_POLICIES.index(to)


def patched(seen: Mapping[str, str], now: Mapping[str, str], to: str) -> list[str]:
    """The ids of the files in seen a restrict to `to` patches: those the page showed, or that now are, looser than
    it, sorted. now holds each file's policy as it is."""
    return sorted(attachment_id for attachment_id, shown in seen.items() if _looser(shown, to) or _looser(now.get(attachment_id, shown), to))


async def restrict(core: Core, capture_id: str, seen: Mapping[str, str], to: str, seed: str) -> Restricted:
    """The Capture's files in seen (each id with the policy the page showed) looser than `to`, as shown or now, each
    patched to it from what the page showed. Sent again, the same seed and choice make the patches duplicates."""
    held = {attachment["id"]: attachment for attachment in await core.db.read(lambda snap: files_of(snap, capture_id))}
    if to not in RESTRICTED_TO or not seen or any(each not in held for each in seen) or any(shown not in CLOUD_POLICIES for shown in seen.values()):
        raise NotRestrictable("Restrict from the Captures page: it names the files of one Capture, what each is now, and local_only or blocked.")
    order = patched(seen, {attachment_id: attachment["cloud_policy"] for attachment_id, attachment in held.items()}, to)
    patches = [
        {"mutation_id": mutation_id(seed, attachment_id, to), "op": "patch", "entity": "attachment", "id": attachment_id,
         "set": {"cloud_policy": {"from": seen[attachment_id], "to": to}}}
        for attachment_id in order
    ]
    results = await mutations.apply(core.db, patches, core.hub_device) if patches else []
    shas = [held[attachment_id]["blob_sha256"] for attachment_id in order]
    sent = await core.db.read(lambda snap: of_blobs(snap, shas))
    return Restricted(tuple(results), sent)


def outcome(runner: Tx | Snapshot, capture_id: str, seed: str, to: str) -> list[FileOutcome]:
    """What the restrict of the page that drew seed to `to` did to each file of the Capture, read back from what the
    applier recorded for its patches and from the files as they are. A result the applier has forgotten
    (mutations.RESULT_RETENTION) reads as no patch."""
    files = files_of(runner, capture_id)
    results = {attachment["id"]: mutations.first_result(runner, mutation_id(seed, attachment["id"], to)) for attachment in files}
    change = {
        "applied": Change.MADE, "conflict": Change.LOST, "rejected": Change.REFUSED,
    }
    changes = {attachment_id: Change.UNCHANGED if result is None else change.get(result["result"], Change.REFUSED) for attachment_id, result in results.items()}
    sent = of_blobs(runner, [attachment["blob_sha256"] for attachment in files if changes[attachment["id"]] is Change.MADE])
    return [
        FileOutcome(attachment, changes[attachment["id"]], results[attachment["id"]],
                    sent.get(attachment["blob_sha256"]) if changes[attachment["id"]] is Change.MADE else None)
        for attachment in files
    ]
