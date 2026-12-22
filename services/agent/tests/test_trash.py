"""Trash expiry (D24 decision 9): an Item in the trash past its period goes for good, with the Relations at either end
of it and its resolved ConflictRecords; one with an open record waits for the user."""

from datetime import UTC, datetime, timedelta

import pytest

from test_capture_commit import apply, blob_store, device, feed, text_capture
from test_conflict_records import lost_title, records
from test_conflict_resolve import resolving
from test_inbox import committed, relate, unclassified
from test_search_index import index
from test_user_data import ITEM, OTHER_ITEM, TAG, create_item, mutation, op, outcome, patch_item, relation, rows, task

from campuslife_hub import audit, backup, identity, mutations, trash, user_data
from campuslife_hub.audit import AuditEvent
from campuslife_hub.clock import instant
from campuslife_hub.core import open_core
from campuslife_hub.search.index import Query

__all__ = ["blob_store", "device", "index"]

THIRTY_DAYS = timedelta(days=30)


def later(days):
    """A time `days` after now: Items are put in the trash at the wall-clock time a delete is applied."""
    return datetime.now(UTC) + timedelta(days=days)


def tombstoned(changes, entity):
    return {identifier for identifier, row in rows(changes, entity).items() if row["deleted"]}


async def item_with_its_relations_and_a_resolved_record(db, device):
    """ITEM linked from OTHER_ITEM and tagged with TAG, its lost title resolved, in the trash; and a Relation that is
    not ITEM's."""
    late = await lost_title(db, device)
    await apply(db, device, resolving(late["mutation_id"]), create_item(OTHER_ITEM), mutation("create_tag"))
    linking, tagging = relation(f"item:{OTHER_ITEM}", "about", f"item:{ITEM}"), relation(f"item:{ITEM}", "tagged", f"tag:{TAG}")
    other = relation(f"item:{OTHER_ITEM}", "tagged", f"tag:{TAG}")
    await apply(db, device, linking, tagging, other, op("delete", "item", ITEM))
    return late, linking, tagging, other


async def test_an_item_past_its_period_in_the_trash_goes_with_its_relations_at_either_end_and_its_resolved_records(db, device):
    late, linking, tagging, other = await item_with_its_relations_and_a_resolved_record(db, device)

    [expired] = await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS)

    assert expired == trash.Expired(ITEM, tuple(sorted([linking["id"], tagging["id"]])), (late["mutation_id"],))
    changes = await feed(db)
    assert tombstoned(changes, "item") == {ITEM}
    assert tombstoned(changes, "relation") == {linking["id"], tagging["id"]}
    assert tombstoned(changes, "conflict_record") == {late["mutation_id"]}
    assert not rows(changes, "relation")[other["id"]]["deleted"]
    assert not rows(changes, "item")[OTHER_ITEM]["deleted"]


async def test_an_item_goes_whole_or_not_at_all(db, device, monkeypatch):
    """Everything an Item takes with it goes in one transaction: a failure on the way leaves the Item, its Relations
    and its records as they were, and the next round takes them all."""
    await item_with_its_relations_and_a_resolved_record(db, device)
    before = await feed(db)

    def failing(*args, **kwargs):
        raise OSError("disk unplugged")

    with monkeypatch.context() as patched, pytest.raises(OSError):
        patched.setattr(trash.audit, "record", failing)
        await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS)

    assert await feed(db) == before
    assert [gone.item for gone in await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS)] == [ITEM]


async def test_an_item_with_an_open_record_waits_in_the_trash_and_goes_once_the_record_is_resolved(db, device):
    late = await lost_title(db, device)
    await apply(db, device, op("delete", "item", ITEM))
    before = await feed(db)

    assert await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS) == []
    assert await feed(db) == before

    await apply(db, device, resolving(late["mutation_id"]))
    [expired] = await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS)

    assert expired == trash.Expired(ITEM, (), (late["mutation_id"],))
    assert tombstoned(await feed(db), "conflict_record") == {late["mutation_id"]}


async def test_an_item_in_the_trash_for_less_than_the_period_stays_and_can_still_be_restored(db, device):
    await apply(db, device, task(), op("delete", "item", ITEM), create_item(OTHER_ITEM))
    before = await feed(db)

    assert await trash.expire(db, now=later(29), trash_after=THIRTY_DAYS) == []
    assert await feed(db) == before

    [restored] = await apply(db, device, op("restore", "item", ITEM))
    assert outcome(restored) == {"result": "applied"}
    assert await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS) == []
    assert "deleted_at" not in rows(await feed(db), "item")[ITEM]["data"]


class LandingMidRound:
    """The Hub database, with `batch` applied just after a round of expiry has looked for what is due."""

    def __init__(self, db, device, *batch):
        self.db, self.device, self.batch = db, device, batch

    async def read(self, fn):
        found = await self.db.read(fn)
        await apply(self.db, self.device, *self.batch)
        return found

    async def write(self, fn):
        return await self.db.write(fn)


async def test_an_item_restored_while_a_round_runs_stays(db, device):
    await apply(db, device, task(), op("delete", "item", ITEM))

    assert await trash.expire(LandingMidRound(db, device, op("restore", "item", ITEM)), now=later(31), trash_after=THIRTY_DAYS) == []
    assert not rows(await feed(db), "item")[ITEM]["deleted"]


async def test_an_item_restored_and_deleted_again_while_a_round_runs_stays_for_a_new_period(db, device, monkeypatch):
    """The round judges the Item by the time it is in the trash since when it lets it go, not when it found it."""
    await apply(db, device, task(), op("delete", "item", ITEM))
    now = later(31)
    monkeypatch.setattr(user_data, "now_instant", lambda: instant(now))

    landing = LandingMidRound(db, device, op("restore", "item", ITEM), op("delete", "item", ITEM))
    assert await trash.expire(landing, now=now, trash_after=THIRTY_DAYS) == []

    [item] = [row for row in await feed(db) if row["entity"] == "item"]
    assert (item["deleted"], item["data"]["deleted_at"]) == (False, instant(now))


async def test_the_period_is_the_one_given(db, device):
    await apply(db, device, task(), op("delete", "item", ITEM))

    assert await trash.expire(db, now=later(6), trash_after=timedelta(days=7)) == []
    assert [gone.item for gone in await trash.expire(db, now=later(8), trash_after=timedelta(days=7))] == [ITEM]


async def test_a_second_round_finds_nothing_left_to_let_go(db, device):
    await item_with_its_relations_and_a_resolved_record(db, device)
    await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS)
    after_the_first = await feed(db)

    assert await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS) == []
    assert await feed(db) == after_the_first


async def test_letting_an_item_go_is_audited_by_reference_only(db, device):
    """D3: the entry names what went and holds none of its values; the delete that put it in the trash is not audited."""
    late, linking, tagging, _ = await item_with_its_relations_and_a_resolved_record(db, device)
    seen = len(await db.read(audit.entries))
    now = later(31)

    await trash.expire(db, now=now, trash_after=THIRTY_DAYS)

    assert [entry.event for entry in (await db.read(audit.entries))[:seen]] == [AuditEvent.CONFLICT_RESOLVED]
    [entry] = await db.read(lambda snap: audit.entries(snap, after=seen))
    assert (entry.at, entry.event, entry.subject, entry.details) == (
        instant(now), AuditEvent.TRASH_EXPIRED, f"item:{ITEM}",
        {"relation_ids": sorted([linking["id"], tagging["id"]]), "conflict_record_ids": [late["mutation_id"]], "recall_ids": []},
    )


async def test_a_capture_classified_only_by_the_item_returns_to_the_inbox_once_the_item_leaves_the_trash(db, device, blob_store, tmp_path):
    """#9: in the trash the Item still classifies the Capture; once it goes, so does the Relation that did."""
    await apply(db, device, task())
    capture = await committed(db, device, await text_capture(blob_store, tmp_path))
    await relate(db, f"capture:{capture['id']}", f"item:{ITEM}")
    await apply(db, device, op("delete", "item", ITEM))
    assert await unclassified(db) == []

    await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS)

    assert await unclassified(db) == [capture["id"]]


async def expired_with_a_resolved_record(db, device):
    """ITEM let go with the record of its lost title, resolved by `keep`; the Hub's results forgotten as after ninety days."""
    late = await lost_title(db, device)
    keep = resolving(late["mutation_id"])
    await apply(db, device, keep, op("delete", "item", ITEM))
    await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS)
    await mutations.forget_old_results(db, later(91))
    return late, keep


async def test_a_patch_resent_after_its_record_went_with_the_item_names_no_record_and_writes_nothing(db, device):
    """The record went with its Item, so the resend neither names a tombstone nor brings the record back."""
    late, _ = await expired_with_a_resolved_record(db, device)
    before = await feed(db)

    [again] = await apply(db, device, late)

    assert outcome(again) == {"result": "rejected", "reason": "deleted"}
    assert await feed(db) == before


async def test_a_resolve_resent_after_its_record_went_with_the_item_is_refused_as_deleted(db, device):
    """#18 PR3: harmless, the record was resolved before it went."""
    _, keep = await expired_with_a_resolved_record(db, device)
    before = await feed(db)

    [again] = await apply(db, device, keep)

    assert outcome(again) == {"result": "rejected", "reason": "deleted"}
    assert await feed(db) == before


async def test_a_new_patch_of_an_item_that_left_the_trash_is_kept_in_a_record_the_user_can_close(db, device):
    """D24 decision 2: an edit made offline is not lost because its Item left the trash meanwhile; unlike a purge, the
    user did not ask for the Item's text to be destroyed. A resolve without set closes the record."""
    await apply(db, device, task(), op("delete", "item", ITEM))
    await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS)
    offline = patch_item(title={"from": "과제 제출", "to": "과제 1"})

    [result] = await apply(db, device, offline)
    [closed] = await apply(db, device, resolving(offline["mutation_id"]))

    assert outcome(result) == {"result": "rejected", "reason": "deleted", "conflict_record_ids": [offline["mutation_id"]]}
    assert outcome(closed) == {"result": "applied"}
    assert "resolved" in records(await feed(db))[offline["mutation_id"]]


async def test_the_search_follower_reads_the_tombstone_of_an_item_that_left_the_trash(db, device, blob_store, index):
    """#11: the delete takes the Item out of the index already; the tombstone expiry writes reaches the feed the follower
    reads, so its cursor passes it and the Item stays out."""
    await apply(db, device, create_item(ITEM, "그래프 탐색"))
    await index.catch_up(db, blob_store)
    assert [hit.source for hit in await index.find("그래프")] == [f"item:{ITEM}"]
    await apply(db, device, op("delete", "item", ITEM))
    await index.catch_up(db, blob_store)
    assert await index.documents() == []

    await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS)

    assert await index.catch_up(db, blob_store) == 1
    assert await index.find("그래프") == []
    assert (await index.query(db, Query.parse("그래프"))).hits == ()
    assert await index.documents() == []


async def restored_hub(tmp_path, *batch_after_the_backup, restored_at=None):
    """A Hub where ITEM went in the trash before a backup and `batch_after_the_backup` was applied after it, then that
    backup restored, by the restore's clock at restored_at (default now), into tmp_path / "restored"."""
    drive = tmp_path / "drive"
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        await mutations.apply(core.db, [task(), op("delete", "item", ITEM)], core.hub_device)
        deleted_at = rows(await feed(core.db), "item")[ITEM]["data"]["deleted_at"]
        await backup.back_up(core, drive)
        sent = await mutations.apply(core.db, list(batch_after_the_backup), core.hub_device)
        assert all(result["result"] == "applied" for result in sent)
    at = restored_at(deleted_at) if restored_at else datetime.now(UTC)
    await backup.restore(drive, tmp_path / "restored", sync_roots=[], clock=lambda: at)
    return tmp_path / "restored", at


async def test_an_edit_resent_to_a_restored_hub_finds_an_item_the_trash_held_before_the_restore(tmp_path):
    """D24 decision 5: the restore a device sent after the backup is sent again once the device is approved, within
    SENT_RETENTION_DAYS of the restore; the first rounds of maintenance must not let the Item go before that."""
    undo = op("restore", "item", ITEM)
    root, restored_at = await restored_hub(tmp_path, undo)

    async with open_core(root, create=False, sync_roots=[]) as core:
        assert await trash.expire(core.db, now=restored_at + timedelta(days=59), trash_after=THIRTY_DAYS) == []
        [again] = await mutations.apply(core.db, [undo], core.hub_device)

    assert outcome(again) == {"result": "applied"}


async def test_an_item_the_trash_held_before_the_restore_goes_once_devices_no_longer_keep_what_they_sent(tmp_path):
    root, restored_at = await restored_hub(tmp_path)

    async with open_core(root, create=False, sync_roots=[]) as core:
        assert await trash.expire(core.db, now=restored_at + backup.RESEND_WINDOW, trash_after=THIRTY_DAYS) == []
        gone = await trash.expire(core.db, now=restored_at + backup.RESEND_WINDOW + timedelta(days=1), trash_after=THIRTY_DAYS)

    assert [expired.item for expired in gone] == [ITEM]


async def test_an_item_deleted_the_moment_the_hub_was_restored_waits_as_one_deleted_before(tmp_path):
    root, restored_at = await restored_hub(tmp_path, restored_at=lambda deleted_at: datetime.fromisoformat(deleted_at))

    async with open_core(root, create=False, sync_roots=[]) as core:
        assert await trash.expire(core.db, now=restored_at + timedelta(days=59), trash_after=THIRTY_DAYS) == []


async def test_an_item_deleted_after_the_restore_goes_after_the_trash_period_alone(tmp_path):
    root, restored_at = await restored_hub(tmp_path)

    async with open_core(root, create=False, sync_roots=[]) as core:
        await mutations.apply(core.db, [create_item(OTHER_ITEM), op("delete", "item", OTHER_ITEM)], core.hub_device)
        gone = await trash.expire(core.db, now=later(31), trash_after=THIRTY_DAYS)

    assert [expired.item for expired in gone] == [OTHER_ITEM]


async def test_a_hub_never_restored_lets_an_item_go_after_the_trash_period_alone(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        await mutations.apply(core.db, [task(), op("delete", "item", ITEM)], core.hub_device)
        assert await core.db.read(identity.restored_at) is None
        gone = await trash.expire(core.db, now=later(31), trash_after=THIRTY_DAYS)

    assert [expired.item for expired in gone] == [ITEM]
