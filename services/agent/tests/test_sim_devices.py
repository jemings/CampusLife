"""Simulated devices against a Hub (#18 PR5, D24): convergence, conflicts kept and resolved, and a restore, checked
by the "nothing is lost" invariants of the #18 contract.

Every text here is synthetic.
"""

import random
from datetime import timedelta

import httpx
import pytest
from lecture_harness import timeline
from sim_device import RETRIES, SimDevice, kept_by_hub, outcome_of, sim_hub, value_of

from campuslife_hub import devices, evidence, mutations, trash
from campuslife_hub.backup import generations
from campuslife_hub.blobs import has_blob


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
    - the Hub remembers the result of every Mutation the device holds as kept by the Hub, unless the device forgot it
      after its retention, and every Mutation it kept when a 409 came was sent again and answered;
    - every cache is what since=0 gives, though built change by change;
    - sending again what was answered changes no rev;
    - each key holds the `to` of the last result that applied it.
    """
    feed = await hub.feed()
    for device in devices:
        assert not device.outbox, device.name
        assert device.cache == feed, device.name
        assert device.owed == set(), (device.name, device.owed)
        rejected = {mutation["mutation_id"] for mutation, _ in device.rejected}
        for mutation in device.submitted:
            outcome = device.results[mutation["mutation_id"]]
            _assert_kept_once(mutation, outcome, feed, rejected)
        held = [
            mutation["mutation_id"] for mutation in device.submitted
            if kept_by_hub(device.results[mutation["mutation_id"]]) and mutation["mutation_id"] not in device.forgotten
        ]
        remembered = await hub.core.db.read(lambda snap, held=held: {held_id: mutations.first_result(snap, held_id) for held_id in held})
        assert [held_id for held_id, result in remembered.items() if result is None] == [], device.name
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
            assert mutation["mutation_id"] not in rejected
        case "rejected" if named:
            assert named == [mutation["mutation_id"]] and record is not None, (mutation, outcome)
            assert mutation["mutation_id"] not in rejected
            assert "resolved" in record or set(record["set"]) == keys, (mutation, record)
        case "rejected" | "retry":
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
    """D24 decision 5, accepted loss: the device forgot the edit SENT_RETENTION_DAYS after its first answer, and the restore
    said so (beyond_resend)."""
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
        await assert_nothing_lost(hub, phone)


@pytest.mark.parametrize(("since_sent", "comes_back"), [(timedelta(days=60), True), (timedelta(days=60, seconds=1), False)])
async def test_an_edit_comes_back_while_the_device_keeps_it_sixty_days_and_not_a_second_longer(tmp_path, since_sent, comes_back):
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        await settle(phone)
        await hub.back_up()
        phone.patch("item", homework, title="과제 1")
        await settle(phone)
        hub.clock.advance(seconds=since_sent.total_seconds())

        await restored_and_approved(hub, phone)

        assert phone.cache[("item", homework)]["title"] == ("과제 1" if comes_back else "과제 제출")
        await assert_nothing_lost(hub, phone)


async def test_a_device_sends_again_what_it_kept_in_the_order_it_first_sent_it(tmp_path):
    """Two edits of one key after the backup: sent again in the first order, the second's from holds, so it applies and
    no record opens."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        await settle(phone)
        await hub.back_up()
        for title in ("과제 1", "과제 1 최종"):
            phone.patch("item", homework, title=title)
            await settle(phone)

        await restored_and_approved(hub, phone)

        assert phone.cache[("item", homework)]["title"] == "과제 1 최종" and phone.open_records() == {}
        await assert_nothing_lost(hub, phone)


@pytest.mark.parametrize("originals_kept", [True, False])
async def test_a_capture_is_kept_as_long_as_its_originals_not_sixty_days(tmp_path, originals_kept):
    """D24 decision 5: a capture.commit is kept while the device keeps its originals, however old; once they are
    gone it is dropped, so it is not sent again only to be given up on."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        await settle(phone)
        await hub.back_up()
        photo = phone.capture(b"synthetic lecture slide photo")
        await settle(phone)
        hub.clock.advance(days=61)
        if not originals_kept:
            phone.originals.clear()

        await restored_and_approved(hub, phone)

        assert (("capture", photo["capture"]["id"]) in phone.cache) is originals_kept
        assert phone.rejected == []
        await assert_nothing_lost(hub, phone)


async def test_a_device_paired_again_after_a_restore_keeps_its_base_epoch_and_sends_again(tmp_path):
    """D24 decision 4: pairing again leaves the base epoch alone. A device paired after the backup is unknown to the
    restored Hub; paired again, its first sync still meets 409, and what it sent after the backup comes back."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        await settle(phone)
        await hub.back_up()
        late, = await paired(hub, "iPad")
        await settle(phone, late)
        late.patch("item", homework, title="과제 1")
        notes = late.create_item("note", "자료구조 정리", {}, body="트리")
        await settle(phone, late)
        old_epoch = late.base_epoch

        await hub.restore()
        assert not await late.sync() and late.refused == "unauthorized"
        await late.pair()
        assert late.base_epoch == old_epoch
        await hub.approve(phone)
        await settle(phone, late)

        assert late.cache[("item", homework)]["title"] == "과제 1" and ("item", notes) in late.cache
        await assert_nothing_lost(hub, phone, late)


async def test_a_resend_answered_duplicate_keeps_counting_from_the_first_answer(tmp_path):
    """D24 decision 5: kept by the device means remembered by the Hub, since 60 days from the first answer end before
    the Hub's 90 from applying it. A resend after a restore answered duplicate starts nothing new."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        notes = phone.create_item("note", "자료구조 정리", {}, body="트리")
        await settle(phone)
        phone.delete("item", notes)
        await settle(phone)
        answered = {kept.mutation["mutation_id"]: kept.answered_at for kept in phone.sent}
        await hub.back_up()
        hub.clock.advance(days=59)

        await restored_and_approved(hub, phone)
        assert {kept.mutation["mutation_id"]: kept.answered_at for kept in phone.sent} == answered

        hub.clock.advance(days=32)
        await mutations.forget_old_results(hub.core.db, hub.clock())
        phone.forget_sent()
        assert phone.sent == []


async def test_a_mutation_whose_answer_was_lost_is_kept_sixty_days_from_the_answer_it_got(tmp_path, monkeypatch):
    """#3 PR #114 review: the answer to the first sending is lost and the resend 40 days later gets duplicate. The
    retention starts at that answer, the first this device got, never before the Hub applied it. Only when every answer
    is lost for more than 30 days after the Hub applied it may the device keep it past the Hub's 90 days."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})

        async def answer_lost(batch, results):
            return False

        with monkeypatch.context() as lost:
            lost.setattr(phone, "_take", answer_lost)
            assert await phone.push() is False
        hub.clock.advance(days=40)
        first_answer = hub.clock()
        await settle(phone)
        assert [received.result["result"] for received in hub.received] == ["duplicate"]
        assert [(kept.mutation["id"], kept.answered_at) for kept in phone.sent] == [(homework, first_answer)]

        hub.clock.advance(days=60)
        phone.forget_sent()
        assert len(phone.sent) == 1
        hub.clock.advance(seconds=1)
        phone.forget_sent()
        assert phone.sent == [] and phone.forgotten == {phone.submitted[0]["mutation_id"]}
        await assert_nothing_lost(hub, phone)


async def test_an_edit_a_restored_hub_lost_and_applied_again_comes_back_from_a_backup_younger_than_sixty_days(tmp_path):
    """#3 PR #114 re-review: a restored Hub that lost an edit applies it again when it comes back after the 409, and
    answers applied, not duplicate. The retention starts again at that answer, so a second restore from a backup taken
    in between, younger than SENT_RETENTION_DAYS, still gets the edit back."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        await hub.back_up()
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        await settle(phone)
        mutation_id = phone.submitted[0]["mutation_id"]
        hub.clock.advance(days=50)
        restored = await hub.restore()
        assert not restored.beyond_resend
        await hub.back_up()
        await restored_and_approved(hub, phone, restored=restored)
        assert phone.results[mutation_id]["result"] == "applied"
        hub.clock.advance(days=11)

        restored = await restored_and_approved(hub, phone)

        assert not restored.beyond_resend
        assert ("item", homework) in await hub.feed()
        await assert_nothing_lost(hub, phone)


async def test_a_sending_that_never_reached_the_hub_does_not_start_the_retention(tmp_path, monkeypatch):
    """#3 PR #114 review: the Hub sleeps through the first sending and applies the edit 61 days later. Kept from that
    answer, the edit still goes again to a Hub restored from a backup younger than SENT_RETENTION_DAYS."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})

        async def unreached(method, path, **request):
            raise httpx.ConnectError("connection refused")

        with monkeypatch.context() as asleep:
            asleep.setattr(hub, "send", unreached)
            with pytest.raises(httpx.ConnectError):
                await phone.push()
        hub.clock.advance(days=61)
        applied = hub.clock()
        await settle(phone)
        phone.forget_sent()

        assert [(kept.mutation["id"], kept.answered_at) for kept in phone.sent] == [(homework, applied)]
        await assert_nothing_lost(hub, phone)


async def test_a_delete_sent_again_after_a_second_restore_does_not_undo_a_later_restore_from_the_trash(tmp_path):
    """What a retention restarted by a resend would cost: the delete, kept past the Hub's memory of it, would apply
    again."""
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "Fold8", "iPad")
        notes = phone.create_item("note", "자료구조 정리", {}, body="트리")
        await settle(phone, tablet)
        phone.delete("item", notes)
        await settle(phone, tablet)
        await hub.back_up()
        hub.clock.advance(days=59)
        await restored_and_approved(hub, phone, tablet)
        tablet.restore("item", notes)
        await settle(phone, tablet)

        hub.clock.advance(days=33)
        await mutations.forget_old_results(hub.core.db, hub.clock())
        await hub.back_up()
        await restored_and_approved(hub, tablet, phone)
        await settle(phone, tablet)

        assert "deleted_at" not in phone.cache[("item", notes)]
        await assert_nothing_lost(hub, phone, tablet)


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
        await assert_nothing_lost(hub, phone)


def shas_of(photo):
    return [attachment["blob_sha256"] for attachment in photo["capture"]["attachments"]]


async def held_of(hub, shas):
    return [sha for sha in shas if await hub.core.db.read(lambda snap, sha=sha: has_blob(snap, sha))]


async def test_a_capture_never_taken_goes_to_the_rejected_list_whole_when_one_of_its_originals_is_gone(tmp_path):
    """#218 decision 7: no Hub took it, so an original lost before that is an accident the user is told of."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        photos = phone.capture(b"synthetic photo 1", b"synthetic photo 2")
        del phone.originals[shas_of(photos)[0]]

        await settle(phone)

        assert [mutation for mutation, _ in phone.rejected] == [photos]
        assert ("capture", photos["capture"]["id"]) not in phone.cache
        await assert_nothing_lost(hub, phone)


@pytest.mark.parametrize("purged", [True, False], ids=["purged", "freed on the device"])
async def test_a_capture_some_of_whose_originals_are_gone_comes_back_with_the_rest_after_a_restore(tmp_path, purged):
    """#218 decision 7: the Hub took it before, so the new commit names only what is left; the original that is gone is
    not asked for, and does not come back."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        await settle(phone)
        await hub.back_up()
        photos = phone.capture(b"synthetic photo 1", b"synthetic photo 2", b"synthetic photo 3")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        await settle(phone)
        gone, *left = shas_of(photos)
        if purged:
            await hub.purge(gone)
            await settle(phone)
        del phone.originals[gone]

        await restored_and_approved(hub, phone)

        feed = await hub.feed()
        assert [identifier for entity, identifier in feed if entity == "capture"] == [photos["capture"]["id"]]
        assert {row["blob_sha256"] for (entity, _), row in feed.items() if entity == "attachment"} == set(left)
        assert await held_of(hub, shas_of(photos)) == left
        assert phone.rejected == [] and ("item", homework) in feed
        [commit] = [kept.mutation for kept in phone.sent if kept.mutation["op"] == "capture.commit"]
        assert commit["mutation_id"] != photos["mutation_id"]
        assert commit["capture"] == {**photos["capture"], "attachments": photos["capture"]["attachments"][1:]}
        await assert_nothing_lost(hub, phone)

        await restored_and_approved(hub, phone)

        assert [kept.mutation for kept in phone.sent if kept.mutation["op"] == "capture.commit"] == [commit]
        assert await held_of(hub, shas_of(photos)) == left and phone.rejected == []
        await assert_nothing_lost(hub, phone)


@pytest.mark.parametrize("purged", [0, 1, 2])
async def test_a_recording_that_comes_back_without_a_segment_is_what_the_purge_of_that_segment_left(tmp_path, purged):
    """#218 decision 7: the timeline stays whole, as after the purge, so what reads it finds the same segment missing."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        course = phone.create_item("course", "자료구조", {})
        await settle(phone)
        await hub.back_up()
        recording = phone.capture(b"segment 0", b"segment 1", b"segment 2", timeline=timeline([60_000, 60_000, 60_000]), about=course)
        await settle(phone)
        gone = shas_of(recording)[purged]
        await hub.purge(gone)
        await settle(phone)
        del phone.originals[gone]
        of_the_recording = ("capture", "attachment", "relation")
        after_the_purge = {key: row for key, row in (await hub.feed()).items() if key[0] in of_the_recording}

        await restored_and_approved(hub, phone)

        assert {key: row for key, row in (await hub.feed()).items() if key[0] in of_the_recording} == after_the_purge
        assert len(after_the_purge) == 1 + 2 + 2
        places = [
            await hub.core.db.read(lambda snap, at=at: evidence.place(
                snap, {"v": 1, "kind": "media_time", "capture": recording["capture"]["id"], "start_ms": at, "end_ms": at + 1_000}
            ))
            for at in (30_000, 90_000, 150_000)
        ]
        assert isinstance(places[purged], evidence.Unplaceable) and "purged" in places[purged].reason
        await assert_nothing_lost(hub, phone)


async def test_what_was_sent_of_an_attachment_that_did_not_come_back_is_refused_and_the_rest_comes_back(tmp_path):
    """#218 decision 7: an edit of the Attachment that is gone goes to a ConflictRecord, as of any row the Hub does not
    hold, and its Relation stays refused. The Relation of the one that came back is refused too at first, as the apps send
    what follows a commit that waits for its originals before it, and goes again once its Attachment is back (#253)."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        course = phone.create_item("course", "자료구조", {})
        await settle(phone)
        await hub.back_up()
        photos = phone.capture(b"synthetic photo 1", b"synthetic photo 2")
        gone, left = [attachment["id"] for attachment in photos["capture"]["attachments"]]
        await settle(phone)
        about = [phone.relate(f"attachment:{identifier}", "about", f"item:{course}") for identifier in (gone, left)]
        edits = [phone.patch("attachment", identifier, cloud_policy="blocked") for identifier in (gone, left)]
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})
        await settle(phone)
        assert phone.rejected == []
        await hub.purge(shas_of(photos)[0])
        await settle(phone)
        del phone.originals[shas_of(photos)[0]]

        await restored_and_approved(hub, phone)

        assert [(mutation, refusal["reason"]) for mutation, refusal in phone.rejected] == [(about[0], "link_target_missing")]
        assert ("relation", about[1]["id"]) in phone.cache and ("relation", about[0]["id"]) not in phone.cache
        assert sorted(phone.open_records()) == sorted(edit["mutation_id"] for edit in edits)
        assert ("attachment", left) in phone.cache and ("item", homework) in phone.cache
        await assert_nothing_lost(hub, phone)


async def test_a_capture_comes_back_each_time_though_a_hub_that_has_all_of_it_got_the_rest_between(tmp_path):
    """#218: a Hub restored to before the Capture took the rest of it. One restored from a later backup, from before the
    purge, holds the whole and answers id_reuse to the rest, which counts as taken: the commit stays among those sent, and
    goes again to a Hub restored to before the Capture once more."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        await settle(phone)
        await hub.back_up()
        photos = phone.capture(b"synthetic photo 1", b"synthetic photo 2")
        await settle(phone)
        await hub.back_up()
        before, whole = generations(hub.drive)
        gone, left = shas_of(photos)
        await hub.purge(gone)
        await settle(phone)
        del phone.originals[gone]

        for _ in range(2):
            await restored_and_approved(hub, phone, restored=await hub.restore(before))

            assert await held_of(hub, shas_of(photos)) == [left] and phone.rejected == []

            await restored_and_approved(hub, phone, restored=await hub.restore(whole))

            assert await held_of(hub, shas_of(photos)) == [gone, left] and phone.rejected == []
            assert phone.results[phone.sent[-1].mutation["mutation_id"]]["reason"] == "id_reuse"
            assert {row["blob_sha256"] for (entity, _), row in phone.cache.items() if entity == "attachment"} == {gone, left}
            assert list(phone.originals) == [left]


def note_of(device, capture_id):
    """What a user does in the Inbox: a note, and the evidence Relation from it to the Capture it is made of."""
    note = device.create_item("note", "칠판 정리", {})
    return device.relate(f"item:{note}", "evidence", f"capture:{capture_id}")["id"]


def lecture_of(device):
    fields = {"course_id": device.hub.new_id(), "date": {"date": "2026-03-02", "tz": "Asia/Seoul"}}
    return device.create_item("lecture_session", "자료구조 3주차", fields)


async def restored_all_dormant(hub, *devices):
    """Restore the Hub and approve every device at once, so that the test says who syncs first."""
    await hub.restore()
    for device in devices:
        await hub.approve(device)


async def test_a_note_of_a_capture_keeps_its_evidence_when_the_hub_is_restored_to_before_both(tmp_path):
    """#253: the commit waits for its original, so the Relation reaches the Hub before its Capture and is refused. That is
    "not yet": it goes again, under a new mutation_id, once the feed has the Capture."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        await hub.back_up()
        photo = phone.capture(b"synthetic whiteboard photo")
        await settle(phone)
        evidence_of_note = note_of(phone, photo["capture"]["id"])
        await settle(phone)

        for _ in range(2):
            await restored_all_dormant(hub, phone)
            await settle(phone)

            assert ("relation", evidence_of_note) in await hub.feed()
            assert phone.rejected == []
            await assert_nothing_lost(hub, phone)


async def test_a_note_of_another_devices_capture_and_a_capture_of_its_lecture_come_back_whoever_syncs_first(tmp_path):
    """#253: the phone made the lecture and took the photo; the tablet made the note of the photo and recorded the lecture.
    The tablet is back first, so the Hub knows neither: the Relation and the capture.commit stay refused, and are not sent
    over and over, until the phone has been back."""
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "Fold8", "iPad")
        await hub.back_up()
        lecture = lecture_of(phone)
        photo = phone.capture(b"synthetic whiteboard photo")["capture"]["id"]
        await settle(phone, tablet)
        evidence_of_note = note_of(tablet, photo)
        recording = tablet.capture(b"synthetic recording", about=lecture)["capture"]
        note_of_recording = note_of(tablet, recording["id"])
        await settle(tablet, phone)

        await restored_all_dormant(hub, phone, tablet)
        await settle(tablet)
        refused = [(mutation.get("id", recording["id"]), refusal["reason"]) for mutation, refusal in tablet.rejected]
        assert sorted(refused) == sorted((each, "link_target_missing") for each in (evidence_of_note, recording["id"], note_of_recording))
        received = len(hub.received)
        for _ in range(3):
            await settle(tablet)
        assert len(hub.received) == received

        await settle(phone)
        await settle(tablet, phone)

        feed = await hub.feed()
        assert {("relation", evidence_of_note), ("capture", recording["id"]), ("relation", note_of_recording)} <= set(feed)
        assert ("relation", f"attachment:{recording['attachments'][0]['id']}|about|item:{lecture}") in feed
        assert tablet.rejected == []
        await assert_nothing_lost(hub, phone, tablet)


async def test_a_relation_goes_again_only_once_both_its_ends_are_back(tmp_path):
    """#253: the note is the phone's, the photo the tablet's, the Relation between them the Watch's."""
    async with sim_hub(tmp_path) as hub:
        phone, tablet, watch = await paired(hub, "Fold8", "iPad", "Watch")
        await hub.back_up()
        note = phone.create_item("note", "칠판 정리", {})
        photo = tablet.capture(b"synthetic whiteboard photo")["capture"]["id"]
        await settle(phone, tablet, watch)
        relation = watch.relate(f"item:{note}", "evidence", f"capture:{photo}")
        await settle(watch)

        await restored_all_dormant(hub, phone, tablet, watch)
        await settle(watch)
        await settle(phone)
        await settle(watch)
        assert [mutation for mutation, _ in watch.rejected] == [relation]
        await settle(tablet)
        await settle(watch, phone, tablet)

        assert watch.rejected == [] and ("relation", relation["id"]) in await hub.feed()
        await assert_nothing_lost(hub, phone, tablet, watch)


async def test_a_target_in_the_trash_takes_the_relation_again_and_one_purged_does_not(tmp_path):
    """#253: the Hub takes a Relation to an Item in the trash, and none to what a purge took."""
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "Fold8", "iPad")
        await hub.back_up()
        trashed = phone.create_item("note", "휴지통에 갈 노트", {})
        photo = phone.capture(b"synthetic photo to purge")
        await settle(phone, tablet)
        purged = photo["capture"]["attachments"][0]
        course = tablet.create_item("course", "자료구조", {})
        to_trashed = tablet.relate(f"item:{trashed}", "about", f"item:{course}")
        to_purged = tablet.relate(f"attachment:{purged['id']}", "about", f"item:{course}")
        await settle(tablet, phone)
        phone.delete("item", trashed)
        await settle(phone)

        await restored_all_dormant(hub, phone, tablet)
        await settle(tablet)
        assert [mutation for mutation, _ in tablet.rejected] == [to_trashed, to_purged]
        await settle(phone)
        await hub.purge(purged["blob_sha256"])
        await settle(tablet)

        feed = await hub.feed()
        assert "deleted_at" in feed[("item", trashed)] and ("relation", to_trashed["id"]) in feed
        assert [mutation for mutation, _ in tablet.rejected] == [to_purged]
        received = len(hub.received)
        await settle(tablet)
        assert len(hub.received) == received
        await assert_nothing_lost(hub, tablet)


async def test_a_relation_sent_again_whose_target_was_purged_meanwhile_is_refused_again_and_stays(tmp_path):
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "Fold8", "iPad")
        await hub.back_up()
        photo = phone.capture(b"synthetic photo to purge")
        await settle(phone, tablet)
        attachment = photo["capture"]["attachments"][0]
        course = tablet.create_item("course", "자료구조", {})
        relation = tablet.relate(f"attachment:{attachment['id']}", "about", f"item:{course}")
        await settle(tablet)
        await restored_all_dormant(hub, phone, tablet)
        await settle(tablet)
        await settle(phone)
        assert await tablet.pull()
        assert [mutation["id"] for mutation in tablet.outbox] == [relation["id"]]

        await hub.purge(attachment["blob_sha256"])
        await settle(tablet)

        assert [(mutation["id"], refusal["reason"]) for mutation, refusal in tablet.rejected] == [(relation["id"], "link_target_missing")]
        received = len(hub.received)
        await settle(tablet)
        assert len(hub.received) == received
        await assert_nothing_lost(hub, tablet)


async def test_a_relation_the_user_deleted_after_it_was_made_is_not_made_again(tmp_path):
    """#253: after a restore the create is refused and the delete applied; the Capture's return revives nothing."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        await hub.back_up()
        photo = phone.capture(b"synthetic whiteboard photo")
        await settle(phone)
        relation = note_of(phone, photo["capture"]["id"])
        await settle(phone)
        phone.delete("relation", relation)
        await settle(phone)

        await restored_all_dormant(hub, phone)
        await settle(phone)

        feed = await hub.feed()
        assert ("capture", photo["capture"]["id"]) in feed and ("relation", relation) not in feed


async def test_a_capture_is_not_refused_however_often_a_restore_comes_before_its_commit_ends(tmp_path, monkeypatch):
    """#253: each time the original goes up and the connection is cut before the commit goes again. The retry answers of
    the Hubs before the last restore say nothing of the uploads to the one there is now."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        await hub.back_up()
        photo = phone.capture(b"synthetic whiteboard photo")
        await settle(phone)
        send, upload, uploads = phone._synced, phone._upload, []

        async def uploading(sha, data):
            await upload(sha, data)
            uploads.append(hub.restores)

        async def cut_after_the_upload(method, path, **request):
            if hub.restores in uploads:
                raise httpx.ConnectError("synthetic: the phone left coverage")
            return await send(method, path, **request)

        monkeypatch.setattr(phone, "_upload", uploading)
        monkeypatch.setattr(phone, "_synced", cut_after_the_upload)
        for _ in range(RETRIES + 1):
            await restored_all_dormant(hub, phone)
            with pytest.raises(httpx.ConnectError):
                await phone.sync()
        assert uploads == list(range(1, RETRIES + 2))
        monkeypatch.setattr(phone, "_synced", send)
        await settle(phone)

        assert phone.rejected == [] and ("capture", photo["capture"]["id"]) in await hub.feed()


async def test_a_capture_a_hub_took_before_its_lecture_was_lost_is_still_known_as_taken_when_it_goes_again(tmp_path):
    """#253 with #218 decision 7: the Hub took the whole Capture, an original was purged, and a Hub restored to before the
    lecture refused the rest. A later backup holds the whole Capture and answers id_reuse to the rest sent again, which is
    the Capture it has: a refusal in between does not make it a commit no Hub took."""
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "Fold8", "iPad")
        await hub.back_up()
        lecture = lecture_of(phone)
        await settle(phone, tablet)
        photos = tablet.capture(b"synthetic photo 1", b"synthetic photo 2", about=lecture)
        await settle(tablet, phone)
        await hub.back_up()
        before, whole = generations(hub.drive)
        gone, left = shas_of(photos)
        await hub.purge(gone)
        await settle(tablet, phone)
        del tablet.originals[gone]
        await hub.restore(before)
        for device in (phone, tablet):
            await hub.approve(device)
        await settle(tablet)
        [(rest, refusal)] = tablet.rejected
        assert (len(rest["capture"]["attachments"]), refusal["reason"]) == (1, "link_target_missing")

        await hub.restore(whole)
        for device in (phone, tablet):
            await hub.approve(device)
        await settle(tablet)

        assert tablet.rejected == []
        [kept] = [kept.mutation for kept in tablet.sent if kept.mutation["op"] == "capture.commit"]
        assert tablet.results[kept["mutation_id"]]["reason"] == "id_reuse" and kept["capture"] == rest["capture"]


async def test_a_capture_no_hub_took_is_not_known_as_taken_for_having_been_refused(tmp_path):
    """The other half: its refusal is an answer of the Hub, but no Hub has it. An original lost after it is an accident."""
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "Fold8", "iPad")
        await hub.back_up()
        lecture = lecture_of(phone)
        await settle(phone, tablet)
        await restored_all_dormant(hub, phone, tablet)
        photos = tablet.capture(b"synthetic photo 1", b"synthetic photo 2", about=lecture)
        await settle(tablet)
        assert [refusal["reason"] for _, refusal in tablet.rejected] == ["link_target_missing"]
        await settle(phone)
        await tablet.pull()
        [again] = tablet.outbox
        assert again["mutation_id"] != photos["mutation_id"] and again["capture"] == photos["capture"]
        del tablet.originals[shas_of(photos)[0]]

        await tablet._take([again], [{"mutation_id": again["mutation_id"], "result": "retry", "missing_blobs": shas_of(photos)}])

        assert [mutation for mutation, _ in tablet.rejected] == [again]


async def test_a_capture_that_reuses_the_id_of_another_is_refused_when_no_hub_took_it(tmp_path):
    """The other half of the rule above (#218): nothing says that the Hub has it."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        photo = phone.capture(b"synthetic photo 1")
        await settle(phone)
        other = phone.capture(b"synthetic photo 2")
        other["capture"]["id"] = photo["capture"]["id"]

        await settle(phone)

        assert [(mutation, refusal["reason"]) for mutation, refusal in phone.rejected] == [(other, "id_reuse")]


async def test_a_capture_the_hub_keeps_answering_retry_goes_to_the_rejected_list_after_a_few(tmp_path):
    """An upload that never lands: the device gives up on the commit after RETRIES retry answers in a row, as in 5c,
    rather than sending it for ever."""
    async with sim_hub(tmp_path) as hub:
        phone, = await paired(hub, "Fold8")
        uploads = []

        async def lost_upload(sha, data):
            uploads.append(sha)

        phone._upload = lost_upload
        photo = phone.capture(b"synthetic photo whose upload never lands")
        homework = phone.create_item("task", "과제 제출", {"progress": "planned"})

        await settle(phone)

        assert [mutation for mutation, _ in phone.rejected] == [photo]
        assert len(uploads) == RETRIES - 1
        assert ("item", homework) in phone.cache
        await assert_nothing_lost(hub, phone)


SEEDS = list(range(40))
"""Fixed, and a seed gives the same run again. In local runs of seeds 0-299, synthetic, every kind of first answer came
up by seed 14, and a duplicate of a rejected patch kept in a record, the rarest resend but one, first at seed 37 (#18
PR5)."""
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


async def run_seed(tmp_path, seed, *, restoring):
    """Two or three devices edit, delete, restore and resolve in an order the seed draws, syncing now and then, and,
    when restoring, the Hub backed up and then restored at steps the seed draws, the devices approved again right
    after; then all settle and the #18 invariants are checked. The Mutations queued, in order, by device."""
    rng = random.Random(seed)
    backed_up, restored = sorted(rng.sample(range(STEPS), 2)) if restoring else (None, None)
    async with sim_hub(tmp_path, seed=seed) as hub:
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
        return hub.submitted


@pytest.mark.parametrize("seed", SEEDS)
async def test_devices_editing_offline_in_any_order_lose_nothing(tmp_path, seed):
    await run_seed(tmp_path, seed, restoring=False)


@pytest.mark.parametrize("seed", SEEDS)
async def test_devices_lose_nothing_across_a_restore_at_any_point(tmp_path, seed):
    """What the devices sent after the backup comes back, and the invariants hold of the restored Hub."""
    await run_seed(tmp_path, seed, restoring=True)


class Cut(httpx.ConnectError):
    """The connection a synthetic device loses."""


def cutting(send, rng):
    """send, cut before one of the next requests reaches the Hub, or after it with the answer lost."""
    left, reached = rng.randrange(6), rng.random() < 0.5

    async def cut(method, path, **request):
        nonlocal left
        left -= 1
        if left < 0:
            if reached:
                await send(method, path, **request)
            raise Cut("synthetic: the phone left coverage")
        return await send(method, path, **request)

    return cut


async def a_cut_sync(rng, device):
    send = device._send
    device._send = cutting(send, rng)
    try:
        await device.sync()
    except Cut:
        pass
    finally:
        device._send = send


@pytest.mark.parametrize("seed", range(80))
async def test_devices_lose_no_capture_and_no_link_across_restores_in_any_order(tmp_path, seed):
    """#253: two devices take photos, some of them about a lecture either made, and make notes of the Captures they see,
    while the Hub is backed up and restored to any of its generations, syncs are cut and answers lost. Once both have
    synced a few times more, all they made is on the Hub, nothing is refused and nothing waits to be sent."""
    rng = random.Random(seed)
    made = set()
    async with sim_hub(tmp_path, seed=seed) as hub:
        both = await paired(hub, "Fold8", "iPad")
        await hub.back_up()
        for number in range(30):
            device = rng.choice(both)
            match rng.choices(["capture", "lecture", "note", "sync", "cut", "back up", "restore"], weights=[5, 2, 6, 12, 6, 2, 3])[0]:
                case "capture":
                    lectures = sorted(identifier for (entity, identifier), row in device.cache.items() if entity == "item" and row["kind"] == "lecture_session")
                    about = rng.choice(lectures) if lectures and rng.random() < 0.5 else None
                    made.add(("capture", device.capture(b"synthetic photo %d" % number, about=about)["capture"]["id"]))
                case "lecture":
                    made.add(("item", lecture_of(device)))
                case "note":
                    noted = {relation.rsplit("|", 1)[1] for entity, relation in made if entity == "relation"}
                    captures = sorted(identifier for entity, identifier in device.cache if entity == "capture" and f"capture:{identifier}" not in noted)
                    if captures:
                        made.add(("relation", note_of(device, rng.choice(captures))))
                case "sync":
                    await device.sync()
                case "cut":
                    await a_cut_sync(rng, device)
                case "back up":
                    hub.clock.advance(minutes=1)
                    await hub.back_up()
                case "restore":
                    await hub.restore(rng.choice(generations(hub.drive)))
                    for each in both:
                        await hub.approve(each)
        for _ in range(3):
            await settle(*rng.sample(both, 2), rounds=6)

        assert made - set(await hub.feed()) == set()
        for device in both:
            assert device.rejected == [] and device.outbox == [], device.name
        await assert_nothing_lost(hub, *both)


@pytest.mark.parametrize("restoring", [False, True])
async def test_a_seed_queues_the_same_mutations_every_run(tmp_path, restoring):
    """A failing seed shows the same run again."""
    first = await run_seed(tmp_path / "first", 7, restoring=restoring)
    assert await run_seed(tmp_path / "second", 7, restoring=restoring) == first
