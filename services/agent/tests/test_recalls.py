"""Recalls, the reviews of flashcards (#66 decisions 2 and 6): created once, never changed, and gone with their card."""

from datetime import date

import pytest
from campuslife_contracts import schedule, validate
from sim_device import sim_hub
from test_agenda import entries
from test_capture_commit import apply, blob_store, device, feed, new_id
from test_sim_devices import paired, settle
from test_trash import THIRTY_DAYS, later, tombstoned
from test_user_data import ITEM, OTHER_ITEM, op, outcome, rows, task

from campuslife_hub import audit, backup, mutations, trash, user_data
from campuslife_hub.core import open_core

__all__ = ["blob_store", "device"]

HUB_NOW = "2026-03-02T00:30:00.000Z"


def card(item_id=ITEM, title="연결 리스트 맨 앞에 삽입하는 시간은?", **data):
    return {"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id,
            "data": {"kind": "flashcard", "title": title, "fields": {}, **data}}


def recall(item_id=ITEM, rating="good", at="2026-03-02T00:30:00.000Z"):
    return {"mutation_id": new_id(), "op": "create", "entity": "recall", "id": new_id(), "data": {"item_id": item_id, "rating": rating, "at": at}}


APPLIED, MISSING, REFUSED = {"result": "applied"}, {"result": "rejected", "reason": "link_target_missing"}, {"result": "rejected", "reason": "schema"}


async def test_a_recall_reaches_the_feed_as_the_contracts_row(db, device):
    await apply(db, device, card())
    sent = recall()

    assert [outcome(result) for result in await apply(db, device, sent)] == [APPLIED]

    [row] = rows(await feed(db), "recall").values()
    assert row["data"] == {"id": sent["id"], **sent["data"]}
    assert validate("recall/recall", row["data"]) == []


async def test_a_recall_sent_again_writes_nothing_under_its_own_or_another_mutation_id(db, device):
    sent = recall()
    await apply(db, device, card(), sent)
    before = await feed(db)

    duplicate, again = await apply(db, device, sent, {**sent, "mutation_id": new_id()})

    assert duplicate["result"] == "duplicate" and duplicate["original"]["result"] == "applied"
    assert outcome(again) == APPLIED
    assert await feed(db) == before


async def test_a_recall_id_used_for_another_review_is_id_reuse(db, device):
    sent = recall()
    await apply(db, device, card(), sent)

    [other] = await apply(db, device, {**recall(rating="again"), "id": sent["id"]})

    assert outcome(other) == {"result": "rejected", "reason": "id_reuse"}
    assert rows(await feed(db), "recall")[sent["id"]]["data"]["rating"] == "good"


@pytest.mark.parametrize("held", [None, task()], ids=["no-item", "an-item-that-is-no-card"])
async def test_a_recall_of_no_card_is_refused_and_the_rest_of_its_batch_applies(db, device, held):
    if held:
        await apply(db, device, held)

    results = await apply(db, device, recall(), card(OTHER_ITEM), recall(OTHER_ITEM))

    assert [outcome(result) for result in results] == [MISSING, APPLIED, APPLIED]
    assert [row["data"]["item_id"] for row in rows(await feed(db), "recall").values()] == [OTHER_ITEM]


async def test_a_card_in_the_trash_takes_recalls_and_has_them_when_it_is_restored(db, device):
    sent = recall()

    results = await apply(db, device, card(), op("delete", "item", ITEM), sent, op("restore", "item", ITEM))

    assert [result["result"] for result in results] == ["applied"] * 4
    assert set(rows(await feed(db), "recall")) == {sent["id"]}


@pytest.mark.parametrize(("at", "expected"), [
    ("0001-01-01T00:00:00.000Z", APPLIED),
    ("2026-03-03T00:30:00.000Z", APPLIED),
    ("2026-03-03T00:30:00.001Z", REFUSED),
    ("9999-12-31T23:59:59.999Z", REFUSED),
], ids=["far-past", "24-hours-ahead", "a-millisecond-more", "the-last-instant"])
async def test_a_recall_dated_more_than_24_hours_past_the_hubs_clock_is_refused(db, device, monkeypatch, at, expected):
    """It would keep the card from being due until that day, and no op removes a recall."""
    monkeypatch.setattr(user_data, "now_instant", lambda: HUB_NOW)
    await apply(db, device, card())

    [result] = await apply(db, device, recall(at=at))

    assert outcome(result) == expected
    assert len(rows(await feed(db), "recall")) == (expected == APPLIED)


async def test_a_recall_of_no_card_says_so_though_it_is_dated_too_far_ahead_as_well(db, device):
    """HARNESS gives the order: a client is told of the card, which no correct clock would bring back."""
    [result] = await apply(db, device, recall(at="9999-12-31T23:59:59.999Z"))

    assert outcome(result) == MISSING


async def test_a_recall_the_hub_holds_stays_applied_though_its_clock_was_set_back(db, device, monkeypatch):
    sent = recall()
    await apply(db, device, card(), sent)
    monkeypatch.setattr(user_data, "now_instant", lambda: "2020-01-01T00:00:00.000Z")

    [again] = await apply(db, device, {**sent, "mutation_id": new_id()})

    assert outcome(again) == APPLIED


async def test_a_card_that_leaves_the_trash_takes_its_recalls_and_no_other_cards(db, device):
    gone, other = [recall(), recall(rating="again", at="2026-03-05T00:30:00.000Z")], recall(OTHER_ITEM)
    await apply(db, device, card(), card(OTHER_ITEM), *gone, other, op("delete", "item", ITEM))
    seen = len(await db.read(audit.entries))

    [expired] = await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS)

    ids = tuple(sorted(each["id"] for each in gone))
    assert expired == trash.Expired(ITEM, (), (), ids)
    changes = await feed(db)
    assert (tombstoned(changes, "item"), tombstoned(changes, "recall")) == ({ITEM}, set(ids))
    assert not rows(changes, "recall")[other["id"]]["deleted"]
    [entry] = await db.read(lambda snap: audit.entries(snap, after=seen))
    assert entry.details == {"relation_ids": [], "conflict_record_ids": [], "recall_ids": list(ids)}


async def test_a_card_that_left_the_trash_takes_no_more_recalls_and_its_old_ones_do_not_come_back(db, device):
    sent = recall()
    await apply(db, device, card(), sent, op("delete", "item", ITEM))
    await trash.expire(db, now=later(31), trash_after=THIRTY_DAYS)
    before = await feed(db)

    late, again = await apply(db, device, recall(), {**sent, "mutation_id": new_id()})

    assert (outcome(late), outcome(again)) == (MISSING, APPLIED)
    assert await feed(db) == before


async def test_the_day_of_the_next_review_is_not_on_the_agenda_but_a_date_the_user_gave_the_card_is(db, device):
    dated = card(OTHER_ITEM, due_at="2026-03-03T03:00:00.000Z")
    await apply(db, device, card(), dated, recall(), recall(OTHER_ITEM, "again"))
    recalls = [row["data"] for row in rows(await feed(db), "recall").values()]
    assert schedule(each for each in recalls if each["item_id"] == ITEM).next_on == "2026-03-03"

    on_the_day = await entries(db, date(2026, 3, 3))

    assert [entry.item["id"] for entry in on_the_day] == [OTHER_ITEM]


async def test_two_devices_reviewing_one_card_offline_keep_both_recalls_and_no_conflict(tmp_path):
    async with sim_hub(tmp_path) as hub:
        phone, tablet = await paired(hub, "phone", "tablet")
        reviewed = phone.create_item("flashcard", "연결 리스트", {})
        await settle(phone, tablet)

        phone.recall(reviewed, "good", "2026-03-02T00:30:00.000Z")
        tablet.recall(reviewed, "again", "2026-03-02T00:31:00.000Z")
        await settle(phone, tablet)

        assert phone.cache == tablet.cache == await hub.feed()
        kept = [row for (entity, _), row in phone.cache.items() if entity == "recall"]
        assert sorted(row["rating"] for row in kept) == ["again", "good"]
        assert [entity for entity, _ in phone.cache if entity == "conflict_record"] == []
        assert schedule(kept).lapses == 1


async def test_recalls_sent_after_the_backup_come_back_to_the_restored_hub_once(tmp_path):
    async with sim_hub(tmp_path) as hub:
        [phone] = await paired(hub, "phone")
        reviewed = phone.create_item("flashcard", "연결 리스트", {})
        phone.recall(reviewed, "good", "2026-03-02T00:30:00.000Z")
        await settle(phone)
        await hub.back_up()
        phone.recall(reviewed, "easy", "2026-03-03T00:30:00.000Z")
        later_card = phone.create_item("flashcard", "스택", {})
        phone.recall(later_card, "hard", "2026-03-03T00:31:00.000Z")
        await settle(phone)
        before = await hub.feed()

        await hub.restore()
        backed_up = {row["rating"] for (entity, _), row in (await hub.feed()).items() if entity == "recall"}
        await hub.approve(phone)
        await settle(phone)

        assert backed_up == {"good"}
        assert {key: row for key, row in (await hub.feed()).items() if key[0] == "recall"} == {key: row for key, row in before.items() if key[0] == "recall"}
        assert phone.cache == await hub.feed()


async def test_a_backup_holds_the_recalls_and_the_tombstones_of_those_that_went(tmp_path):
    kept, gone = recall(OTHER_ITEM), recall()
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        await mutations.apply(core.db, [card(), card(OTHER_ITEM), gone, kept, op("delete", "item", ITEM)], core.hub_device)
        await trash.expire(core.db, now=later(31), trash_after=THIRTY_DAYS)
        before = await feed(core.db)
        await backup.back_up(core, tmp_path / "drive")
    await backup.restore(tmp_path / "drive", tmp_path / "restored", sync_roots=[])

    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        after = await feed(core.db)

    assert rows(after, "recall") == rows(before, "recall")
    assert tombstoned(after, "recall") == {gone["id"]}


def test_the_hub_makes_every_entity_the_contract_creates():
    assert {entity.value for entity in user_data.CREATES} == set(user_data.MUTATION_DEFS["create"]["properties"]["entity"]["enum"])
