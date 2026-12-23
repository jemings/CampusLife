"""Simulated devices (#18, D24): clients that sync with a Hub through its sync app, as the contract asks of a client.

A SimDevice keeps what a client keeps (D24 decisions 4 to 6, MULTI-DEVICE-ARCHITECTURE §3):
- `cache`: the rows the changes feed sent, by (entity, id), with the `cursor` and the base epoch they belong to;
- `outbox`: the Mutations not answered yet, sent first in, first out;
- `sent`: the Mutations the Hub answered, each kept SENT_RETENTION_DAYS after its answer, a capture.commit as long as
  the device keeps any of its originals, to send again to a restored Hub;
- `originals`: the bytes of its Captures, by sha256;
- `rejected`: the rejected list, Mutations moved aside for the user. A create of a Relation or a capture.commit that the
  Hub refused for a target it did not hold (link_target_missing) leaves it by itself, once the feed has every target.
It merges nothing (D18): what its user sees is the cache with the Outbox laid over it, and the Hub's rows replace the
cache. Every GET /v1/changes and POST /v1/mutations carries the base epoch; a 409 epoch_changed is taken in one step
that ends in the same state however often it runs. A 401 leaves everything as it is, so an offline view survives a
dormant device.

SimHub serves one Hub, data root by data root: a restore opens the restored root and serves it from then on, to the
same devices. Every response passes sync_contract.check, and SimHub logs every result a device received in the order
the Hub gave them, for checks that need the Hub's order of writes; a restore drops what came after the backup.
"""

from __future__ import annotations

import contextlib
import hashlib
import random
import uuid
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from pathlib import Path

import httpx
from campuslife_contracts import SENT_RETENTION_DAYS, text_hash, validate
from device_bench import Clock
from sync_client import CONTRACT, Waking
from sync_contract import checked

from campuslife_hub import backup, changes, devices, purge
from campuslife_hub.core import Core, open_core
from campuslife_hub.devices import DeviceSettings
from campuslife_hub.host import Hosted
from campuslife_hub.redaction import Redactor
from campuslife_hub.store import Entity
from campuslife_hub.sync import create_sync_app
from campuslife_hub.sync_devices import DeviceSync
from campuslife_hub.user_data import TEXT_COLUMNS

PUBLIC_URL = "https://campus-laptop.tail0a1b2c.ts.net"
BATCH = 10
RETRIES = 3
"""How many retry answers in a row a capture.commit gets, its uploads made, before the device gives up on it."""
SENT_RETENTION = timedelta(days=SENT_RETENTION_DAYS)
FIELDS_PREFIX = "fields."


def value_of(row: dict, key: str) -> object:
    """A patch key's value in a row: `fields.<name>` names a member of fields; an absent column is None (A3)."""
    if key.startswith(FIELDS_PREFIX):
        return row.get("fields", {}).get(key.removeprefix(FIELDS_PREFIX))
    return row.get(key)


def with_value(row: dict, key: str, value: object) -> dict:
    if key.startswith(FIELDS_PREFIX):
        name = key.removeprefix(FIELDS_PREFIX)
        kept = {member: held for member, held in row.get("fields", {}).items() if member != name}
        return {**row, "fields": kept if value is None else {**kept, name: value}}
    kept = {column: held for column, held in row.items() if column != key}
    return kept if value is None else {**kept, key: value}


def outcome_of(result: dict) -> dict:
    """What the Hub decided for a Mutation: a duplicate repeats the first answer (D4)."""
    return result["original"] if result["result"] == "duplicate" else result


def kept_by_hub(outcome: dict) -> bool:
    """Whether the Hub holds what the Mutation carried: applied, or kept in a ConflictRecord, a rejected{deleted}
    patch's included. The device keeps such a Mutation as sent, to send again to a restored Hub that lost it; any other
    rejected one goes to its rejected list, the one place its user still sees it (the #18 "nothing is lost" invariant)."""
    return outcome["result"] in ("applied", "conflict") or bool(outcome.get("conflict_record_ids"))


def row_of(mutation: dict) -> tuple[str, str]:
    """The row a Mutation is of, by (entity, id)."""
    return ("capture", mutation["capture"]["id"]) if mutation["op"] == "capture.commit" else (mutation.get("entity"), mutation.get("id"))


def targets_of(mutation: dict) -> list[tuple[str, str]]:
    """The rows the Hub looks up before it takes a capture.commit or a create of a Relation; none for any other."""
    match mutation:
        case {"op": "capture.commit", "capture": capture}:
            refs = [link["to"] for link in capture["links"]]
        case {"op": "create", "entity": "relation", "data": data}:
            refs = [data["from"], data["to"]]
        case _:
            refs = []
    return [tuple(ref.split(":", 1)) for ref in refs]


@dataclass
class Sent:
    mutation: dict
    answered_at: datetime


@dataclass
class Received:
    """One result a device got from the Hub, in the order the Hub answered."""

    device: str
    mutation: dict
    result: dict


@dataclass
class SimHub:
    """A Hub served at tmp_path / <root> through the sync app serve runs, on a clock the test moves."""

    tmp_path: Path
    clock: Clock
    root: Path | None = None
    core: Core | None = None
    app: object = None
    ids: random.Random = field(default_factory=lambda: random.Random(0))
    """Where every id a device makes comes from, so that a seed gives the same run again."""
    received: list[Received] = field(default_factory=list)
    submitted: list[tuple[str, dict]] = field(default_factory=list)
    """Every Mutation a device queued, with its device's name, in the order they were queued."""
    restores: int = 0
    _backed_up: int = 0
    """How many of `received` the newest backup holds."""
    _stack: contextlib.AsyncExitStack | None = None

    def new_id(self) -> str:
        return str(uuid.UUID(int=self.ids.getrandbits(128), version=4))

    async def open(self) -> SimHub:
        self.root = self.root or self.tmp_path / "root"
        self._stack = contextlib.AsyncExitStack()
        self.core = await self._stack.enter_async_context(open_core(self.root, create=True, sync_roots=[]))
        hosted = Hosted(self.core, Waking(), Redactor(), DeviceSettings())
        device_sync = DeviceSync(hosted, clock=self.clock)
        self.app = create_sync_app(hosted, device_sync.authenticate, [device_sync.router])
        return self

    @property
    def drive(self) -> Path:
        return self.tmp_path / "drive"

    async def close(self) -> None:
        await self._stack.aclose()

    async def send(self, method: str, path: str, *, headers: dict, **request) -> httpx.Response:
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=self.app), base_url="http://hub.tailnet.test", headers={**CONTRACT, **headers},
            event_hooks={"response": [checked]},
        ) as client:
            return await client.request(method, path, **request)

    async def offer(self) -> str:
        return (await devices.offer(self.core, now=self.clock(), public_url=PUBLIC_URL, redactor=Redactor())).secret

    async def approve(self, device: SimDevice) -> None:
        assert await devices.approve(self.core, device.device_id, now=self.clock())

    async def back_up(self) -> None:
        """Write a generation dated by this clock, as restore reads its age by it."""
        await backup.back_up(self.core, self.drive, clock=self.clock)
        self._backed_up = len(self.received)

    async def restore(self, generation: str | None = None) -> backup.Restored:
        """Stop serving, restore the newest generation, or the one named, into a new root and serve that: what a user
        does after losing the laptop's disk. A delete's deleted_at is the Hub's wall clock, not this clock (#18), hence
        set_wall. `received` drops what came after the newest backup, whichever was restored."""
        await self.close()
        self.clock.set_wall(max(self.clock(), datetime.now(UTC)))
        self.restores += 1
        self.root = self.tmp_path / f"restored-{self.restores}"
        restored = await backup.restore(self.drive, self.root, generation=generation, sync_roots=[], clock=self.clock)
        del self.received[self._backed_up:]
        await self.open()
        return restored

    async def purge(self, sha256: str) -> None:
        purged = await purge.purge_blob(self.core.db, self.core.blobs, sha256, hooks=self.core.purge_hooks)
        assert purged.finished

    async def feed(self) -> dict[tuple[str, str], dict]:
        """Every row since=0 gives, as a client that starts from nothing caches it."""
        cache: dict[tuple[str, str], dict] = {}
        since, has_more = 0, True
        while has_more:
            page = await self.core.db.read(lambda snap, since=since: changes.page(snap, since, 500))
            cache.update({(row["entity"], row["id"]): row["data"] for row in page["changes"] if not row["deleted"]})
            since, has_more = page["next_since"], page["has_more"]
        return cache

    async def change_seq(self) -> int:
        (seq,) = await self.core.db.read(lambda snap: snap.execute("SELECT change_seq FROM hub_state").fetchone())
        return seq


@contextlib.asynccontextmanager
async def sim_hub(tmp_path: Path, clock: Clock | None = None, *, seed: int = 0):
    hub = await SimHub(tmp_path, clock or Clock(datetime.now(UTC)), ids=random.Random(seed)).open()
    try:
        yield hub
    finally:
        await hub.close()


class SimDevice:
    """A paired client of a SimHub: see the module's docstring for what it keeps."""

    def __init__(self, hub: SimHub, name: str, platform: str = "android"):
        self.hub, self.name, self.platform = hub, name, platform
        self.token: str | None = None
        self.device_id: str | None = None
        self.base_epoch: str | None = None
        self.cursor = 0
        self.cache: dict[tuple[str, str], dict] = {}
        self.outbox: list[dict] = []
        self.sent: list[Sent] = []
        self.originals: dict[str, bytes] = {}
        self.rejected: list[tuple[dict, dict]] = []
        self.results: dict[str, dict] = {}
        """The last answer to each Mutation this device submitted, by mutation_id."""
        self.answered_at: dict[str, datetime] = {}
        """Where each Mutation's retention starts (D24 decision 5): the last answer the Hub decided, applied, conflict or
        rejected, or the first duplicate when no answer came before."""
        self.taken: set[str] = set()
        """The capture.commits a Hub took, itself or the one each was made of (#218 decision 7)."""
        self.retries: dict[str, int] = {}
        self.held: dict[str, list[str]] = {}
        """The Blobs each capture.commit that was answered retry waits for, by its mutation_id."""
        self.owed: set[str] = set()
        """Mutations kept as sent when a 409 came, not answered since."""
        self.forgotten: set[str] = set()
        """Mutations dropped from `sent` once their retention ended."""
        self.submitted: list[dict] = []
        self.refused: str | None = None
        """The code of the last 401, until a request goes through again."""

    # The wire.

    async def pair(self) -> SimDevice:
        """Pair, or pair again: the base epoch is set only when there is none yet (D24 decision 4)."""
        body = {"secret": await self.hub.offer(), "platform": self.platform, "device_name": self.name, "app_version": "0.1.0"}
        paired = (await self.hub.send("POST", "/v1/pair", headers={}, json=body)).json()
        self.token, self.device_id = paired["token"], paired["device_id"]
        if self.base_epoch is None:
            self.base_epoch = (await self._send("GET", "/v1/hub")).json()["epoch"]
        return self

    async def _send(self, method: str, path: str, *, base_epoch: bool = False, **request) -> httpx.Response:
        headers = {"Authorization": f"Bearer {self.token}"} | ({"CampusLife-Epoch": self.base_epoch} if base_epoch else {})
        return await self.hub.send(method, path, headers=headers, **request)

    async def _synced(self, method: str, path: str, **request) -> httpx.Response | None:
        """A request of the sync contract that carries the base epoch; None when it was refused, after taking the
        refusal: a 409 epoch_changed starts over from since=0, a 401 leaves everything as it is."""
        response = await self._send(method, path, base_epoch=True, **request)
        if response.status_code == 409 and response.json()["code"] == "epoch_changed":
            self._epoch_changed(response.json()["details"]["epoch"])
            return None
        if response.status_code == 401:
            self.refused = response.json()["code"]
            return None
        assert response.status_code == 200, (self.name, response.status_code, response.text)
        self.refused = None
        return response

    def _epoch_changed(self, epoch: str) -> None:
        """D24 decision 5, one local transaction: the cache goes, the cursor starts at 0 under the Hub's epoch, and
        every Mutation kept as sent goes back in front of the Outbox in the order it was first sent. The retry answers
        counted were of the Hub before the restore."""
        self.owed |= {kept.mutation["mutation_id"] for kept in self.sent}
        self.retries.clear()
        self.cache, self.cursor, self.base_epoch, self.outbox, self.sent = {}, 0, epoch, [kept.mutation for kept in self.sent] + self.outbox, []

    async def pull(self) -> bool:
        """Read the changes feed to its end; False when the Hub refused."""
        while True:
            response = await self._synced("GET", "/v1/changes", params={"since": str(self.cursor)})
            if response is None:
                return False
            page = response.json()
            for row in page["changes"]:
                key = (row["entity"], row["id"])
                if row["deleted"]:
                    self.cache.pop(key, None)
                else:
                    self.cache[key] = row["data"]
            self.cursor = page["next_since"]
            if not page["has_more"]:
                self._send_again_what_found_its_targets()
                return True

    def _send_again_what_found_its_targets(self) -> None:
        """A Mutation refused for a target the Hub did not hold goes again once the cache, the whole feed, has every
        target: in its old place, ahead of what was made since, and under a new mutation_id, as the Hub remembers its
        refusal of the old one (#253). One whose row the user deleted since stays where it is."""
        back = [
            mutation for mutation, outcome in self.rejected
            if outcome.get("reason") == "link_target_missing" and (targets := targets_of(mutation))
            and all(target in self.cache for target in targets) and self._last_of(row_of(mutation))["op"] != "delete"
        ]
        self.rejected = [(mutation, outcome) for mutation, outcome in self.rejected if mutation not in back]
        back.sort(key=self.submitted.index)
        self.outbox[:0] = back
        for mutation in back:
            self._replaced(mutation)

    def _last_of(self, row: tuple[str, str]) -> dict:
        return [mutation for mutation in self.submitted if row_of(mutation) == row][-1]

    async def push(self) -> bool:
        """Send the Outbox first in, first out, until it is empty; False when the Hub refused. What follows a commit
        that waits for its Blobs is sent before they go up, as the apps send it."""
        while self.outbox:
            batch = [mutation for mutation in self.outbox if mutation["mutation_id"] not in self.held][:BATCH]
            if not batch:
                for sha in dict.fromkeys(sha for missing in self.held.values() for sha in missing):
                    await self._upload(sha, self.originals[sha])
                self.held.clear()
                continue
            response = await self._synced("POST", "/v1/mutations", json={"mutations": batch})
            if response is None:
                return False
            if not await self._take(batch, response.json()["results"]):
                return False
        return True

    async def _take(self, batch: list[dict], results: list[dict]) -> bool:
        for mutation, result in zip(batch, results, strict=True):
            if result["result"] == "not_attempted":
                return True
            self.hub.received.append(Received(self.name, mutation, result))
            outcome = outcome_of(result)
            self.results[mutation["mutation_id"]] = outcome
            if outcome["result"] == "retry":
                return await self._upload_or_give_up(mutation, outcome["missing_blobs"])
            taken = kept_by_hub(outcome) or self._taken_before(mutation, outcome)
            self._answered(mutation)
            if result["result"] == "duplicate":
                answered_at = self.answered_at.setdefault(mutation["mutation_id"], self.hub.clock())
            else:
                answered_at = self.answered_at[mutation["mutation_id"]] = self.hub.clock()
            if taken:
                self.sent.append(Sent(mutation, answered_at))
                if mutation["op"] == "capture.commit":
                    self.taken.add(mutation["mutation_id"])
            else:
                self.rejected.append((mutation, outcome))
        return True

    def _taken_before(self, mutation: dict, outcome: dict) -> bool:
        """Whether an id_reuse says that the Hub has the Capture: from an earlier commit of this device, which named at
        least the originals this one does (#218)."""
        return mutation["op"] == "capture.commit" and outcome.get("reason") == "id_reuse" and mutation["mutation_id"] in self.taken

    def _answered(self, mutation: dict) -> None:
        self.outbox.remove(mutation)
        self.owed.discard(mutation["mutation_id"])
        self.retries.pop(mutation["mutation_id"], None)

    async def _upload_or_give_up(self, commit: dict, missing: list[str]) -> bool:
        """Hold a capture.commit until what it lacks is uploaded; what another Mutation lacks goes up at once. A commit
        that a Hub took before goes on without the originals that are gone, while any is left (#218 decision 7). Any
        other whose originals are gone, or that got RETRIES retry answers in a row, goes to the rejected list (D24
        decision 5c)."""
        if commit["mutation_id"] in self.taken:
            capture = commit["capture"]
            left = [attachment for attachment in capture["attachments"] if attachment["blob_sha256"] in self.originals]
            if 0 < len(left) < len(capture["attachments"]):
                answered_at = self.answered_at[commit["mutation_id"]]
                commit = self._replaced(commit, capture={**capture, "attachments": left})
                self.answered_at[commit["mutation_id"]] = answered_at
                missing = [sha for sha in missing if sha in self.originals]
        tries = self.retries[commit["mutation_id"]] = self.retries.get(commit["mutation_id"], 0) + 1
        if tries >= RETRIES or not all(sha in self.originals for sha in missing):
            self._answered(commit)
            self.rejected.append((commit, {"result": "retry", "missing_blobs": missing}))
            return True
        if commit["op"] == "capture.commit":
            if missing:
                self.held[commit["mutation_id"]] = missing
            return True
        for sha in missing:
            await self._upload(sha, self.originals[sha])
        return True

    def _replaced(self, mutation: dict, **changes) -> dict:
        """The Mutation with changes, under a new mutation_id and never answered, in the place of the one before, which is
        sent no more. That a Hub took a commit before stays."""
        old, new = mutation["mutation_id"], {**mutation, "mutation_id": self.hub.new_id(), **changes}
        self.retries.pop(old, None)
        self.answered_at.pop(old, None)
        self.outbox[self.outbox.index(mutation)] = new
        self.submitted[self.submitted.index(mutation)] = new
        self.hub.submitted[self.hub.submitted.index((self.name, mutation))] = (self.name, new)
        self.taken = {new["mutation_id"] if taken == old else taken for taken in self.taken}
        self.owed = {new["mutation_id"] if owed == old else owed for owed in self.owed}
        return new

    async def _upload(self, sha: str, data: bytes) -> None:
        opened = await self._send("POST", "/v1/blobs/uploads", json={"sha256": sha, "size": len(data)})
        if opened.status_code == 200:
            return
        session = opened.json()
        size = session["chunk_size"]
        for index in range(max(1, -(-len(data) // size))):
            put = await self._send("PUT", f"/v1/blobs/uploads/{sha}/chunks/{index}", content=data[index * size:(index + 1) * size])
            assert put.status_code == 204, put.text
        assert (await self._send("POST", f"/v1/blobs/uploads/{sha}/finalize")).status_code == 200

    def forget_sent(self) -> None:
        """Drop what was kept as sent longer than its retention: SENT_RETENTION_DAYS after its answer, which came no
        earlier than the Hub applied it, so a restore from a backup younger than that loses nothing kept here; and
        within 30 days of that unless every answer was lost meanwhile, so the Hub, which keeps a result 90 days, still
        remembers it (D24 decision 5); and a capture.commit once all its originals are gone."""
        now = self.hub.clock()
        self.forgotten |= {kept.mutation["mutation_id"] for kept in self.sent if not self._still_kept(kept, now)}
        self.sent = [kept for kept in self.sent if self._still_kept(kept, now)]

    def _still_kept(self, kept: Sent, now: datetime) -> bool:
        if kept.mutation["op"] == "capture.commit":
            attachments = kept.mutation["capture"]["attachments"]
            return not attachments or any(attachment["blob_sha256"] in self.originals for attachment in attachments)
        return now - kept.answered_at <= SENT_RETENTION

    async def sync(self, *, rounds: int = 4) -> bool:
        """Push, then pull, again while a refusal or an upload asks for it; whether it ended caught up."""
        for _ in range(rounds):
            self.forget_sent()
            if await self.push() and await self.pull() and not self.outbox:
                await self.report_status()
                return True
            if self.refused is not None:
                return False
        return False

    async def report_status(self) -> None:
        status = {
            "app_version": "0.1.0", "pending_upload_count": sum(mutation["op"] == "capture.commit" for mutation in self.outbox),
            "pending_mutation_count": len(self.outbox), "rejected_mutation_count": len(self.rejected),
        }
        assert (await self._send("POST", "/v1/devices/me/status", json=status)).status_code == 204

    # What its user does.

    def view(self, entity: str, identifier: str) -> dict | None:
        """The row as its user sees it: the cache with the Outbox laid over it; None when there is none."""
        row = self.cache.get((entity, identifier))
        for mutation in self.outbox:
            if mutation.get("entity") != entity or mutation.get("id") != identifier:
                continue
            match mutation["op"]:
                case "create":
                    row = {"id": identifier, **mutation["data"]}
                case "patch" if row is not None:
                    for key, change in mutation["set"].items():
                        row = with_value(row, key, change["to"])
                case "delete" if row is not None:
                    row = {**row, "deleted_at": "pending"}
                case "restore" if row is not None:
                    row = {column: value for column, value in row.items() if column != "deleted_at"}
        return row

    def _queue(self, mutation: dict) -> dict:
        assert validate("mutation/mutation", mutation) == [], mutation
        self.outbox.append(mutation)
        self.submitted.append(mutation)
        self.hub.submitted.append((self.name, mutation))
        return mutation

    def changes_to(self, entity: str, identifier: str, values: dict[str, object]) -> dict[str, dict]:
        """A patch's set from what the user sees now: from, or from_hash for an x-text column, then the new value."""
        row = self.view(entity, identifier) or {}
        texts = TEXT_COLUMNS[Entity(entity)]
        made = {}
        for key, to in values.items():
            current = value_of(row, key)
            if key in texts:
                made[key] = {"from_hash": None if current is None else text_hash(current), "to": to}
            else:
                made[key] = {"from": current, "to": to}
        return made

    def create_item(self, kind: str, title: str, fields: dict, **columns) -> str:
        identifier = self.hub.new_id()
        self._queue({"mutation_id": self.hub.new_id(), "op": "create", "entity": "item", "id": identifier, "data": {"kind": kind, "title": title, "fields": fields, **columns}})
        return identifier

    def recall(self, item_id: str, rating: str, at: str) -> dict:
        data = {"item_id": item_id, "rating": rating, "at": at}
        return self._queue({"mutation_id": self.hub.new_id(), "op": "create", "entity": "recall", "id": self.hub.new_id(), "data": data})

    def patch(self, entity: str, identifier: str, **values) -> dict:
        values = {key.replace("__", "."): value for key, value in values.items()}
        return self._queue({"mutation_id": self.hub.new_id(), "op": "patch", "entity": entity, "id": identifier, "set": self.changes_to(entity, identifier, values)})

    def relate(self, source: str, kind: str, to: str) -> dict:
        data = {"from": source, "type": kind, "to": to}
        return self._queue({"mutation_id": self.hub.new_id(), "op": "create", "entity": "relation", "id": f"{source}|{kind}|{to}", "data": data})

    def delete(self, entity: str, identifier: str) -> dict:
        return self._queue({"mutation_id": self.hub.new_id(), "op": "delete", "entity": entity, "id": identifier})

    def restore(self, entity: str, identifier: str) -> dict:
        return self._queue({"mutation_id": self.hub.new_id(), "op": "restore", "entity": entity, "id": identifier})

    def resolve(self, record_id: str, values: dict[str, object] | None = None) -> dict:
        """Close a ConflictRecord: keep the Hub's values, or write `values` by compare-and-set from what the user sees."""
        record = self.cache[("conflict_record", record_id)]
        entity, identifier = record["entity_ref"].split(":", 1)
        mutation = {"mutation_id": self.hub.new_id(), "op": "conflict.resolve", "conflict_record_id": record_id, "entity": entity}
        if values:
            mutation["set"] = self.changes_to(entity, identifier, values)
        return self._queue(mutation)

    def capture(self, *files: bytes, timeline: dict | None = None, about: str | None = None) -> dict:
        """Queue the commit of a Capture of files, about an Item if given: photos, or the segments of the recording that
        timeline is of."""
        shas = [hashlib.sha256(data).hexdigest() for data in files]
        self.originals.update(zip(shas, files, strict=True))
        attachments = [
            {"id": self.hub.new_id(), "blob_sha256": sha, "cloud_policy": "local_only"}
            | ({"role": "photo", "declared_mime": "image/jpeg"} if timeline is None else {"role": "audio_segment", "seq": seq, "declared_mime": "audio/mp4"})
            for seq, sha in enumerate(shas)
        ]
        capture = {
            "id": self.hub.new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "camera" if timeline is None else "record"},
            "links": [{"type": "about", "to": f"item:{about}"}] if about else [], "attachments": attachments,
        } | ({} if timeline is None else {"timeline": timeline})
        return self._queue({"mutation_id": self.hub.new_id(), "op": "capture.commit", "capture": capture})

    def open_records(self) -> dict[str, dict]:
        return {identifier: row for (entity, identifier), row in self.cache.items() if entity == "conflict_record" and "set" in row}
