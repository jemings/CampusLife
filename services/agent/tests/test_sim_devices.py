"""Simulated devices against a Hub (#18 PR5, D24): convergence, conflicts kept and resolved, and a restore, checked
by the "nothing is lost" invariants of the #18 contract.

Every text here is synthetic.
"""

import random

import pytest
from sim_device import SimDevice, outcome_of, sim_hub, value_of

from campuslife_hub import devices, trash


async def paired(hub, *names):
    return [await SimDevice(hub, name).pair() for name in names]


async def settle(*devices, rounds=4):
    """Sync every device, round after round, until none has anything left to send and all are caught up."""
    for _ in range(rounds):
        if all([await device.sync() for device in devices]) and all(not device.outbox for device in devices):
            for device in devices:
                assert await device.pull()
            return
    raise AssertionError(f"the devices did not settle: {[(device.name, device.outbox, device.refused) for device in devices]}")


async def assert_nothing_lost(hub, *devices):
    """The #18 contract's invariants, once every device has settled:
    - every key a device submitted is in exactly one place: the applied_fields of its result, the ConflictRecord whose id
      is its mutation_id, or a rejected result without a record and the device's rejected list;
    - every cache is what since=0 gives, though built change by change;
    - sending again what was answered changes no rev;
    - each key holds the `to` of the last result that applied it.
    """
    feed = await hub.feed()
    for device in devices:
        assert not device.outbox, device.name
        assert device.cache == feed, device.name
        rejected = {mutation["mutation_id"] for mutation, _ in device.rejected}
        for mutation in device.submitted:
            outcome = device.results[mutation["mutation_id"]]
            _assert_kept_once(mutation, outcome, feed, rejected)
    before = await hub.change_seq()
    for device in devices:
        resent = [kept.mutation for kept in device.sent]
        for start in range(0, len(resent), 10):
            batch = resent[start:start + 10]
            response = await device._send("POST", "/v1/mutations", base_epoch=True, json={"mutations": batch})
            assert [result["result"] for result in response.json()["results"]] == ["duplicate"] * len(batch)
    assert await hub.change_seq() == before
    _assert_last_applied_holds(hub, feed)


def _assert_kept_once(mutation, outcome, feed, rejected):
    keys = set(mutation.get("set", {}))
    record = feed.get(("conflict_record", mutation["mutation_id"]))
    named = outcome.get("conflict_record_ids", [])
    match outcome["result"]:
        case "applied":
            assert set(outcome.get("applied_fields", keys)) == keys, (mutation, outcome)
            assert mutation["mutation_id"] not in rejected
        case "conflict":
            applied, conflicted = set(outcome["applied_fields"]), set(outcome["conflicted_fields"])
            assert applied | conflicted == keys and not applied & conflicted, (mutation, outcome)
            assert named == [mutation["mutation_id"]] and record is not None, (mutation, outcome)
            assert "resolved" in record or set(record["set"]) == conflicted, (mutation, record)
        case "rejected" if named:
            assert named == [mutation["mutation_id"]] and record is not None, (mutation, outcome)
            assert mutation["mutation_id"] not in rejected
            assert "resolved" in record or set(record["set"]) == keys, (mutation, record)
        case "rejected":
            assert mutation["mutation_id"] in rejected and record is None, (mutation, outcome, record)
        case _:
            raise AssertionError((mutation, outcome))


def _assert_last_applied_holds(hub, feed):
    last = {}
    for received in hub.received:
        outcome = outcome_of(received.result)
        if received.result["result"] == "duplicate" or outcome["result"] not in ("applied", "conflict"):
            continue
        mutation = received.mutation
        if "set" not in mutation:
            continue
        entity = mutation["entity"]
        identifier = mutation["id"] if mutation["op"] == "patch" else None
        if identifier is None:
            record = feed.get(("conflict_record", mutation["conflict_record_id"]))
            identifier = record["entity_ref"].split(":", 1)[1] if record else None
        for key in outcome.get("applied_fields", []):
            last[(entity, identifier, key)] = mutation["set"][key]["to"]
    for (entity, identifier, key), to in last.items():
        row = feed.get((entity, identifier))
        if row is not None:
            assert value_of(row, key) == to, (entity, identifier, key)


async def test_two_devices_offline_converge_once_both_sync(tmp_path):
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "Fold8", "iPad")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        await settle(phone, tablet)

        notes = tablet.create_item("note", "자료구조 정리", {}, body="트리")
        phone.patch("item", homework, title="과제 1")
        tablet.patch("item", homework, fields__progress="in_progress")
        await settle(phone, tablet)

        await assert_nothing_lost(hub, phone, tablet)
        task = phone.cache[("item", homework)]
        assert (task["title"], task["fields"]["progress"]) == ("과제 1", "in_progress")
        assert phone.cache[("item", notes)]["body"] == "트리"


async def test_the_same_note_body_edited_on_two_devices_keeps_both_texts(tmp_path):
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "Fold8", "iPad")
        notes = phone.create_item("note", "자료구조 정리", {}, body="트리")
        await settle(phone, tablet)

        phone.patch("item", notes, body="이진 트리")
        late = tablet.patch("item", notes, body="균형 트리")
        await settle(phone, tablet)

        await assert_nothing_lost(hub, phone, tablet)
        assert tablet.cache[("item", notes)]["body"] == "이진 트리"
        assert tablet.open_records() == {late["mutation_id"]: {"id": late["mutation_id"], "entity_ref": f"item:{notes}", "set": late["set"]}}


async def test_two_devices_resolving_one_record_converge_and_lose_nothing(tmp_path):
    """D24 decision 3: the first resolution closes the record; the second's set is a compare-and-set like any patch, so
    a different choice waits in a record of its own."""
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "Fold8", "iPad")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        await settle(phone, tablet)
        phone.patch("item", homework, title="과제 1")
        late = tablet.patch("item", homework, title="과제 2")
        await settle(phone, tablet)

        phone.resolve(late["mutation_id"], {"title": "과제 2"})
        second = tablet.resolve(late["mutation_id"], {"title": "과제 3"})
        await settle(phone, tablet)

        await assert_nothing_lost(hub, phone, tablet)
        assert phone.cache[("item", homework)]["title"] == "과제 2"
        assert "resolved" in phone.cache[("conflict_record", late["mutation_id"])]
        assert set(phone.open_records()) == {second["mutation_id"]}


async def test_the_same_choice_resolved_on_two_devices_converges_without_a_new_record(tmp_path):
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "Fold8", "iPad")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        await settle(phone, tablet)
        phone.patch("item", homework, title="과제 1")
        late = tablet.patch("item", homework, title="과제 2")
        await settle(phone, tablet)

        phone.resolve(late["mutation_id"], {"title": "과제 2"})
        tablet.resolve(late["mutation_id"], {"title": "과제 2"})
        await settle(phone, tablet)

        await assert_nothing_lost(hub, phone, tablet)
        assert phone.open_records() == {}


async def restored_and_approved(hub, *devices, restored=None):
    """Restore the Hub from its backup, unless `restored` says it was, and approve the devices again in the order given,
    each syncing right after: a restored Hub refuses them as dormant until then (#19), and they keep what they show
    meanwhile."""
    restored = restored or await hub.restore()
    for device in devices:
        shown = dict(device.cache)
        assert not await device.sync()
        assert (device.refused, device.cache) == ("device_dormant", shown)
    for device in devices:
        await hub.approve(device)
        await settle(device)
    return restored


async def test_what_devices_sent_after_the_backup_comes_back_to_the_restored_hub(tmp_path):
    """D24 decisions 4 and 5: once approved, each device's first request meets 409 epoch_changed; it starts again from
    since=0 and sends again what it kept, so an edit and a Capture acknowledged after the backup come back, its Blob
    uploaded again; what it kept goes ahead of an edit made since, in the order it was first sent."""
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "Fold8", "iPad")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        await settle(phone, tablet)
        await hub.back_up()
        old_epoch = phone.base_epoch

        phone.patch("item", homework, title="과제 1")
        photo = phone.capture(b"synthetic whiteboard photo")
        tablet.patch("item", homework, fields__progress="in_progress")
        await settle(phone, tablet)

        restored = await hub.restore()
        newer = phone.patch("item", homework, title="과제 1 최종")
        await restored_and_approved(hub, phone, tablet, restored=restored)
        await settle(phone, tablet)

        assert phone.base_epoch == tablet.base_epoch == restored.epoch != old_epoch
        await assert_nothing_lost(hub, phone, tablet)
        task = tablet.cache[("item", homework)]
        assert (task["title"], task["fields"]["progress"]) == ("과제 1 최종", "in_progress")
        assert phone.results[newer["mutation_id"]]["result"] == "applied" and tablet.open_records() == {}
        assert ("capture", photo["capture"]["id"]) in tablet.cache
        sha = photo["capture"]["attachments"][0]["blob_sha256"]
        assert hub.core.blobs.path_of(sha).read_bytes() == b"synthetic whiteboard photo"


async def test_a_record_made_after_the_backup_comes_back_open_when_its_resolution_is_sent_again_first(tmp_path):
    """#18 PR3: the resolution reaches the restored Hub before the patch that made the record, so it is refused as
    deleted and goes to the phone's rejected list; the record comes back open for the user, and nothing is lost."""
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "Fold8", "iPad")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        await settle(phone, tablet)
        await hub.back_up()
        phone.patch("item", homework, title="과제 1")
        late = tablet.patch("item", homework, title="과제 2")
        await settle(phone, tablet)
        resolution = phone.resolve(late["mutation_id"])
        await settle(phone, tablet)

        await restored_and_approved(hub, phone, tablet)
        await settle(phone, tablet)

        await assert_nothing_lost(hub, phone, tablet)
        assert [(mutation["mutation_id"], outcome["reason"]) for mutation, outcome in phone.rejected] == [(resolution["mutation_id"], "deleted")]
        assert set(phone.open_records()) == {late["mutation_id"]}


async def test_an_item_a_device_took_out_of_the_trash_after_the_backup_comes_back_though_maintenance_ran_first(tmp_path):
    """#18 PR4: the restored Hub holds the Item in the trash with its old deleted_at; maintenance that runs before the
    device is approved again keeps it, so the restore the device sends again applies."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        notes = phone.create_item("note", "자료구조 정리", {}, body="트리")
        phone.delete("item", notes)
        await settle(phone)
        await hub.back_up()
        undo = phone.restore("item", notes)
        await settle(phone)

        restored = await hub.restore()
        hub.clock.advance(days=31)
        assert await trash.expire(hub.core.db, now=hub.clock(), trash_after=trash.DEFAULT_TRASH_AFTER) == []
        await hub.approve(phone)
        await settle(phone)

        assert restored.beyond_resend is False
        assert phone.results[undo["mutation_id"]]["result"] == "applied"
        assert "deleted_at" not in phone.cache[("item", notes)]
        await assert_nothing_lost(hub, phone)


async def test_an_edit_sent_longer_ago_than_devices_keep_what_they_sent_does_not_come_back(tmp_path):
    """D24 decision 5, accepted loss: the device forgot the edit SENT_RETENTION_DAYS after its ACK, and the restore said
    so (beyond_resend)."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        await settle(phone)
        await hub.back_up()
        phone.patch("item", homework, title="과제 1")
        later = phone.create_item("note", "자료구조 정리", {}, body="트리")
        await settle(phone)
        hub.clock.advance(days=61)

        restored = await restored_and_approved(hub, phone)

        assert restored.beyond_resend is True
        assert phone.cache == await hub.feed()
        assert phone.cache[("item", homework)]["title"] == "과제 제출" and ("item", later) not in phone.cache
        assert phone.sent == []


async def test_a_capture_whose_originals_are_gone_goes_to_the_rejected_list_and_the_outbox_goes_on(tmp_path):
    """D24 decision 5c."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        photo = phone.capture(b"synthetic photo the phone cleaned up")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        phone.originals.clear()

        await settle(phone)

        assert [mutation for mutation, _ in phone.rejected] == [photo]
        assert ("item", homework) in phone.cache
        status = await hub.core.db.read(lambda snap: devices.device(snap, phone.device_id))
        assert status.last_status["rejected_mutation_count"] == 1


SEEDS = list(range(32))
"""Fixed, so a failing seed fails again. In local runs of 300 seeds each, synthetic, every kind of result came up by
seed 14 but a resolve whose set lost, first at seed 28 of the restore runs (#18 PR5)."""
STEPS = 30
TITLES = ("과제 1", "과제 2", "과제 3")
PROGRESS = ("planned", "in_progress", "completed")
BODIES = ("트리", "그래프", "해시 표")


def items_seen(device):
    keys = {identifier for entity, identifier in device.cache if entity == "item"}
    keys |= {mutation["id"] for mutation in device.outbox if mutation["op"] == "create"}
    return sorted(identifier for identifier in keys if device.view("item", identifier) is not None)


def step(rng, device):
    """One thing a user does on `device`, drawn by rng, or a sync."""
    items = items_seen(device)
    action = rng.choices(["patch", "create", "delete", "restore", "resolve", "sync", "pull"], weights=[30, 8, 6, 6, 12, 30, 8])[0]
    if action == "create" or not items:
        if rng.random() < 0.5:
            device.create_item("task", rng.choice(TITLES), {"progress": rng.choice(PROGRESS)})
        else:
            device.create_item("note", rng.choice(TITLES), {}, body=rng.choice(BODIES))
        return None
    identifier = rng.choice(items)
    row = device.view("item", identifier)
    match action:
        case "patch":
            key = rng.choice(["title", "fields.progress" if row["kind"] == "task" else "body"])
            pool = {"title": TITLES, "fields.progress": PROGRESS, "body": BODIES}[key]
            device.patch("item", identifier, **{key.replace(".", "__"): rng.choice(pool)})
        case "delete":
            device.delete("item", identifier)
        case "restore":
            device.restore("item", identifier)
        case "resolve" if device.open_records():
            record_id = rng.choice(sorted(device.open_records()))
            record = device.open_records()[record_id]
            keep = rng.random() < 0.5
            device.resolve(record_id, None if keep else {key: change["to"] for key, change in record["set"].items()})
        case "sync" | "resolve":
            return device.sync()
        case "pull":
            return device.pull()
    return None


@pytest.mark.parametrize("seed", SEEDS)
async def test_devices_editing_offline_in_any_order_lose_nothing(tmp_path, seed):
    """Two or three devices edit, delete, restore and resolve in an order the seed draws, syncing now and then; once
    all have settled, nothing they submitted is lost and every cache is the Hub's (the #18 invariants)."""
    rng = random.Random(seed)
    async with sim_hub(tmp_path) as hub:
        devices_ = await paired(hub, *[f"device-{n}" for n in range(rng.choice([2, 3]))])
        try:
            for _ in range(STEPS):
                pending = step(rng, rng.choice(devices_))
                if pending is not None:
                    await pending
            await settle(*devices_, rounds=6)
            await assert_nothing_lost(hub, *devices_)
        except AssertionError as failed:
            raise AssertionError(f"seed {seed}: {failed}") from failed


@pytest.mark.parametrize("seed", SEEDS)
async def test_devices_lose_nothing_across_a_restore_at_any_point(tmp_path, seed):
    """As above, with a backup and then a restore at steps the seed draws, the devices approved again right after: what
    they sent after the backup comes back, and the invariants hold of the restored Hub."""
    rng = random.Random(seed)
    backed_up, restored = sorted(rng.sample(range(STEPS), 2))
    async with sim_hub(tmp_path) as hub:
        devices_ = await paired(hub, *[f"device-{n}" for n in range(rng.choice([2, 3]))])
        try:
            for number in range(STEPS):
                if number == backed_up:
                    await hub.back_up()
                if number == restored:
                    await hub.restore()
                    for device in devices_:
                        await hub.approve(device)
                pending = step(rng, rng.choice(devices_))
                if pending is not None:
                    await pending
            await settle(*devices_, rounds=6)
            await assert_nothing_lost(hub, *devices_)
        except AssertionError as failed:
            raise AssertionError(f"seed {seed}: {failed}") from failed
