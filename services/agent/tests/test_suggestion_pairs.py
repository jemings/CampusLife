"""Conflicting dates as pairs (#8 "PR6·PR7 계약" decision 10): propose groups the open create_item Suggestions of one
item (suggestions.identity: kind, course, title key) on different dates and writes each one's conflicts_with as the
others' ids, moves a superseded one's place to the Suggestion that superseded it, refuses an id the Hub does not hold,
and proposes a patch_item of the Item the user already accepted rather than a pair with it. Only dated kinds pair:
assignment, exam, event and opportunity; a conflict of instructions on the same date is not a pair (decision 5 keeps
one open).
"""

import json
from datetime import timedelta

import pytest
from test_capture_commit import blob_store, device, new_id  # noqa: F401
from test_suggestions import ASSIGNMENT, LATER, SPOKEN, accepting, decide, dismissing, grounds, page_at, propose

from campuslife_hub import store, suggestions
from campuslife_hub.store import Entity, EntityRef

D1 = "2026-03-16T14:59:00.000Z"
D2 = "2026-03-23T14:59:00.000Z"
D3 = "2026-03-30T14:59:00.000Z"
LATEST = LATER + timedelta(minutes=5)
EVENT = {"kind": "event", "title": "AI 특강", "starts_at": "2026-03-20T06:00:00.000Z", "fields": {"category": "special_lecture"}}


def on(day, proposal=ASSIGNMENT):
    key = "due_at" if "due_at" in proposal else "starts_at"
    return {**proposal, key: day}


async def row(db, suggestion):
    return await db.read(lambda snap: store.get(snap, EntityRef(Entity.SUGGESTION, suggestion["id"])))


async def notes(db, blob_store, tmp_path, *recorded):  # noqa: F811
    """An Artifact for each time in recorded, oldest first: notes written again from more inputs."""
    return [(await grounds(db, blob_store, tmp_path, pipeline=f"suggest-{index}", recorded_at=at)) for index, at in enumerate(recorded)]


@pytest.mark.parametrize("proposal", [ASSIGNMENT, EVENT], ids=["assignment", "event"])
async def test_an_older_notes_item_and_a_newer_notes_other_date_for_it_point_at_each_other(db, blob_store, tmp_path, proposal):  # noqa: F811
    """The old note's A and the new material's B: neither supersedes the other (other dates), so both stay open as a pair."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    a = await propose(db, older_id, proposal=on(D1, proposal), evidence=[page_at(pdf)])
    b = await propose(db, newer_id, proposal=on(D2, proposal), evidence=[page_at(pdf, 3)])

    a_now, b_now = await row(db, a), await row(db, b)

    assert (a_now["state"], a_now["conflicts_with"]) == ("open", [b["id"]])
    assert (b_now["state"], b_now["conflicts_with"]) == ("open", [a["id"]])


async def test_three_dates_for_one_item_each_point_at_the_other_two(db, blob_store, tmp_path):  # noqa: F811
    (first_id, pdf), (second_id, _), (third_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER, LATEST)
    proposed = [await propose(db, artifact_id, proposal=on(day), evidence=[page_at(pdf)])
                for artifact_id, day in ((first_id, D1), (second_id, D2), (third_id, D3))]

    pairs = [(await row(db, each))["conflicts_with"] for each in proposed]

    ids = [each["id"] for each in proposed]
    assert pairs == [[ids[1], ids[2]], [ids[0], ids[2]], [ids[0], ids[1]]]


async def test_a_superseded_suggestions_place_in_a_pair_moves_to_the_one_that_superseded_it(db, blob_store, tmp_path):  # noqa: F811
    (first_id, pdf), (second_id, _), (third_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER, LATEST)
    a = await propose(db, first_id, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, second_id, proposal=on(D2), evidence=[page_at(pdf, 3)])

    a_again = await propose(db, third_id, proposal=on(D1), evidence=[page_at(pdf), SPOKEN])

    assert (await row(db, a))["state"] == "superseded"
    assert (await row(db, b))["conflicts_with"] == [a_again["id"]]
    assert (await row(db, a_again))["conflicts_with"] == [b["id"]]


async def test_an_explicit_partner_that_is_superseded_moves_to_the_one_that_superseded_it(db, blob_store, tmp_path):  # noqa: F811
    (first_id, pdf), (second_id, _), (third_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER, LATEST)
    a = await propose(db, first_id, proposal=on(D1), evidence=[page_at(pdf)])
    task = {"kind": "task", "title": "보고서 양식 확인", "due_at": D1, "fields": {"progress": "inbox"}}
    other = await db.write(lambda tx: suggestions.propose(tx, second_id, "create_item", task, [page_at(pdf)], conflicts_with=[a["id"]]))

    a_again = await propose(db, third_id, proposal=on(D1), evidence=[page_at(pdf), SPOKEN])

    assert (await row(db, other))["conflicts_with"] == [a_again["id"]]


async def test_a_partner_named_outside_the_item_stays_when_the_items_pairs_are_written_again(db, blob_store, tmp_path):  # noqa: F811
    (first_id, pdf), (second_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    task = await propose(db, first_id, proposal={"kind": "task", "title": "보고서 양식 확인", "due_at": D1, "fields": {"progress": "inbox"}},
                         evidence=[page_at(pdf)])
    a = await db.write(lambda tx: suggestions.propose(tx, first_id, "create_item", on(D1), [page_at(pdf)], conflicts_with=[task["id"]]))

    b = await propose(db, second_id, proposal=on(D2), evidence=[page_at(pdf, 3)])

    assert (await row(db, a))["conflicts_with"] == [task["id"], b["id"]]
    assert (await row(db, b))["conflicts_with"] == [a["id"]]


@pytest.mark.parametrize("decision", ["accept", "dismiss"])
async def test_a_dismissed_partner_leaves_the_pair_the_next_time_the_item_is_proposed_and_an_accepted_one_stays(db, device, blob_store, tmp_path, decision):  # noqa: F811
    """The decision itself dismisses nothing and rewrites nothing (D28): the producer's next proposal of the item does.
    An accepted partner stays, so a device still shows the open one's partner was accepted (pairAccepted)."""
    (first_id, pdf), (second_id, _), (third_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER, LATEST)
    a = await propose(db, first_id, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, second_id, proposal=on(D2), evidence=[page_at(pdf, 3)])
    await decide(db, device, dismissing(b) if decision == "dismiss" else accepting(b))
    a_after_decision = await row(db, a)

    c = await propose(db, third_id, proposal=on(D3), evidence=[page_at(pdf, 4)])

    assert a_after_decision["conflicts_with"] == [b["id"]] and a_after_decision["state"] == "open"
    if decision == "dismiss":
        assert (await row(db, a))["conflicts_with"] == [c["id"]] and (await row(db, c))["conflicts_with"] == [a["id"]]
    else:
        assert c["action"] == "patch_item" and (await row(db, a))["conflicts_with"] == [b["id"]]


async def test_another_instruction_on_the_same_date_is_no_pair(db, blob_store, tmp_path):  # noqa: F811
    """A conflict of instructions, not dates, is left out: the same date is the same proposal (decision 5)."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    a = await propose(db, older_id, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, newer_id, proposal={**on(D1), "fields": {**ASSIGNMENT["fields"], "due_text": "종이로 제출"}},
                      evidence=[SPOKEN])

    assert (await row(db, a))["state"] == "superseded"
    assert "conflicts_with" not in await row(db, b)


async def test_an_undated_kind_proposed_on_two_dates_is_no_pair(db, blob_store, tmp_path):  # noqa: F811
    """Only assignment, exam, event and opportunity pair: a task's two due dates are two tasks to the review."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    task = {"kind": "task", "title": "보고서 양식 확인", "fields": {"progress": "inbox"}}
    a = await propose(db, older_id, proposal={**task, "due_at": D1}, evidence=[page_at(pdf)])
    b = await propose(db, newer_id, proposal={**task, "due_at": D2}, evidence=[page_at(pdf, 3)])

    assert "conflicts_with" not in await row(db, a) and "conflicts_with" not in await row(db, b)


async def test_a_conflicts_with_id_the_hub_does_not_hold_is_refused(db, blob_store, tmp_path):  # noqa: F811
    artifact_id, pdf = await grounds(db, blob_store, tmp_path)

    with pytest.raises(suggestions.InvalidSuggestion, match="no Suggestion"):
        await db.write(lambda tx: suggestions.propose(tx, artifact_id, "create_item", ASSIGNMENT, [page_at(pdf)],
                                                      conflicts_with=["7ba7b810-9dad-41d1-80b4-00c04fd430c8"]))
    assert await db.read(lambda snap: snap.execute("SELECT count(*) FROM suggestions").fetchone()[0]) == 0


async def test_another_date_for_an_item_the_user_accepted_is_proposed_as_a_patch_of_that_item(db, device, blob_store, tmp_path):  # noqa: F811
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    a = await propose(db, older_id, proposal=on(D1), evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))
    item_id = (await row(db, a))["created_item_id"]

    patch = await propose(db, newer_id, proposal=on(D2), evidence=[page_at(pdf, 3)])

    assert patch["action"] == "patch_item" and patch["state"] == "open"
    assert patch["proposed"] == {"entity": "item", "id": item_id, "set": {"due_at": {"from": D1, "to": D2}}}
    assert patch["evidence"] == [page_at(pdf, 3)] and "conflicts_with" not in patch
    opened = await db.read(lambda snap: snap.execute(
        "SELECT count(*) FROM suggestions WHERE json_extract(data, '$.action') = 'create_item' AND json_extract(data, '$.state') = 'open'").fetchone()[0])
    assert opened == 0


async def test_the_date_the_user_already_gave_an_accepted_item_is_not_proposed_again(db, device, blob_store, tmp_path):  # noqa: F811
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    a = await propose(db, older_id, proposal=on(D1), evidence=[page_at(pdf)])
    await decide(db, device, accepting(a, {"due_at": D2}))

    assert await propose(db, newer_id, proposal=on(D2), evidence=[page_at(pdf, 3)]) is None


TASK = {"kind": "task", "title": "보고서 양식 확인", "fields": {"progress": "inbox"}}


def undated(proposal=ASSIGNMENT):
    return {key: value for key, value in proposal.items() if key not in ("due_at", "starts_at", "ends_at", "all_day")}


async def item_of(db, suggestion):
    created = (await row(db, suggestion))["created_item_id"]
    return await db.read(lambda snap: store.get(snap, EntityRef(Entity.ITEM, created)))


async def open_of(db, title):
    """The open Suggestions that would make or change an Item titled so: create_items of it and patch_items."""
    rows = await db.read(lambda snap: [json.loads(data) for (data,) in snap.execute(
        "SELECT data FROM suggestions WHERE json_extract(data, '$.state') = 'open' ORDER BY rowid")])
    return [each for each in rows if each["action"] == "patch_item" or each["proposed"].get("title") == title]


async def rev_of(db, suggestion):
    return await db.read(lambda snap: snap.execute(
        "SELECT rev FROM sync_index WHERE entity = ? AND id = ?", (Entity.SUGGESTION.value, suggestion["id"])).fetchone()[0])


async def test_an_undated_proposal_of_an_item_the_user_accepted_opens_nothing(db, device, blob_store, tmp_path):  # noqa: F811
    """Rule A (PR7a Fix 1): "another date" needs a date on both sides; an undated proposal is never a patch."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    a = await propose(db, older_id, proposal=on(D1), evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))

    assert await propose(db, newer_id, proposal=undated(), evidence=[page_at(pdf, 3)]) is None
    assert await open_of(db, ASSIGNMENT["title"]) == []


async def test_an_undated_proposal_beside_an_open_dated_one_opens_nothing_and_pairs_nothing(db, blob_store, tmp_path):  # noqa: F811
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    a = await propose(db, older_id, proposal=on(D1), evidence=[page_at(pdf)])

    assert await propose(db, newer_id, proposal=undated(), evidence=[page_at(pdf, 3)]) is None
    assert [each["id"] for each in await open_of(db, ASSIGNMENT["title"])] == [a["id"]]
    assert "conflicts_with" not in await row(db, a)


async def test_an_undated_proposal_is_never_a_pair(db, blob_store, tmp_path):  # noqa: F811
    (first_id, pdf), (second_id, _), (third_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER, LATEST)
    plain = await propose(db, first_id, proposal=undated(), evidence=[page_at(pdf)])
    a = await propose(db, second_id, proposal=on(D1), evidence=[page_at(pdf, 3)])
    b = await propose(db, third_id, proposal=on(D2), evidence=[page_at(pdf, 4)])

    assert "conflicts_with" not in await row(db, plain)
    assert ((await row(db, a))["conflicts_with"], (await row(db, b))["conflicts_with"]) == ([b["id"]], [a["id"]])


async def test_an_undated_proposal_of_a_newer_note_supersedes_the_older_notes_undated_one(db, blob_store, tmp_path):  # noqa: F811
    """With no date anywhere, the item follows #8 decision 5 as before."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    a = await propose(db, older_id, proposal=undated(), evidence=[page_at(pdf)])
    b = await propose(db, newer_id, proposal=undated(), evidence=[SPOKEN])

    assert a["fingerprint"] != b["fingerprint"]
    assert (await row(db, a))["state"] == "superseded" and b["state"] == "open"


async def test_an_event_moved_with_its_end_is_a_patch_of_both_that_the_user_can_accept(db, device, blob_store, tmp_path):  # noqa: F811
    """Rule B: the patch moves the proposal's whole time shape, each from the Item's value (D18)."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    first = {**EVENT, "starts_at": "2026-03-20T06:00:00.000Z", "ends_at": "2026-03-20T08:00:00.000Z"}
    moved = {**EVENT, "starts_at": "2026-03-27T06:00:00.000Z", "ends_at": "2026-03-27T08:00:00.000Z"}
    a = await propose(db, older_id, proposal=first, evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))

    patch = await propose(db, newer_id, proposal=moved, evidence=[page_at(pdf, 3)])
    result = await decide(db, device, accepting(patch))

    assert patch["proposed"]["set"] == {"starts_at": {"from": first["starts_at"], "to": moved["starts_at"]},
                                        "ends_at": {"from": first["ends_at"], "to": moved["ends_at"]}}
    assert result["result"] == "applied"
    item = await item_of(db, a)
    assert (item["starts_at"], item["ends_at"]) == (moved["starts_at"], moved["ends_at"])


async def test_a_time_the_proposal_lacks_is_cleared_by_the_patch(db, device, blob_store, tmp_path):  # noqa: F811
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    first = {**EVENT, "starts_at": "2026-03-20T06:00:00.000Z", "ends_at": "2026-03-20T08:00:00.000Z"}
    a = await propose(db, older_id, proposal=first, evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))

    patch = await propose(db, newer_id, proposal=on("2026-03-27T06:00:00.000Z", EVENT), evidence=[page_at(pdf, 3)])
    result = await decide(db, device, accepting(patch))

    assert patch["proposed"]["set"]["ends_at"] == {"from": first["ends_at"], "to": None}
    assert result["result"] == "applied"
    item = await item_of(db, a)
    assert item["starts_at"] == "2026-03-27T06:00:00.000Z" and "ends_at" not in item


async def test_an_all_day_date_for_a_timed_item_is_a_patch_of_its_shape_that_the_user_can_accept(db, device, blob_store, tmp_path):  # noqa: F811
    """A note that read "3/23" after one that read "3/23 23:59": all_day and the date move together."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    timed = {key: value for key, value in ASSIGNMENT.items() if key != "starts_at"}
    all_day = {**timed, "all_day": True, "due_at": {"date": "2026-03-23", "tz": "Asia/Seoul"}}
    a = await propose(db, older_id, proposal=timed, evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))

    patch = await propose(db, newer_id, proposal=all_day, evidence=[page_at(pdf, 3)])
    result = await decide(db, device, accepting(patch))

    assert result["result"] == "applied"
    item = await item_of(db, a)
    assert (item["all_day"], item["due_at"]) == (True, all_day["due_at"])


async def test_an_open_proposal_whose_partner_the_user_accepted_keeps_naming_it(db, device, blob_store, tmp_path):  # noqa: F811
    """Rule C: the device shows "the other was accepted" from conflicts_with; a later date for the item does not drop it."""
    (first_id, pdf), (second_id, _), (third_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER, LATEST)
    a = await propose(db, first_id, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, second_id, proposal=on(D2), evidence=[page_at(pdf, 3)])
    await decide(db, device, accepting(b))

    c = await propose(db, third_id, proposal=on(D3), evidence=[page_at(pdf, 4)])

    assert c["action"] == "patch_item"
    assert (await row(db, a))["conflicts_with"] == [b["id"]]


async def test_an_open_proposal_of_the_date_a_patch_moves_to_is_superseded_by_the_patch(db, device, blob_store, tmp_path):  # noqa: F811
    """Rule D: one Suggestion to act on per item and date. a (D1) accepted, b (D2) open, a newer note says D2 again."""
    (first_id, pdf), (second_id, _), (third_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER, LATEST)
    a = await propose(db, first_id, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, second_id, proposal=on(D2), evidence=[page_at(pdf, 3)])
    await decide(db, device, accepting(a))

    patch = await propose(db, third_id, proposal=on(D2), evidence=[page_at(pdf, 3), SPOKEN])

    assert patch["action"] == "patch_item" and (await row(db, b))["state"] == "superseded"
    assert (await row(db, a))["conflicts_with"] == [patch["id"]]
    assert [each["id"] for each in await open_of(db, ASSIGNMENT["title"])] == [patch["id"]]
    assert (await decide(db, device, accepting(patch)))["result"] == "applied"
    assert (await item_of(db, a))["due_at"] == D2 and await open_of(db, ASSIGNMENT["title"]) == []


async def test_a_partner_the_hub_no_longer_holds_leaves_the_pair_when_it_is_written_again(db, blob_store, tmp_path):  # noqa: F811
    """Rule E: a purge removes the row (purge._purge writes its tombstone); the ids written again are only rows the Hub holds."""
    (first_id, pdf), (second_id, _), (third_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER, LATEST)
    a = await propose(db, first_id, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, second_id, proposal=on(D2), evidence=[page_at(pdf, 3)])
    await db.write(lambda tx: store.write(tx, EntityRef(Entity.SUGGESTION, a["id"]), None))

    c = await propose(db, third_id, proposal=on(D3), evidence=[page_at(pdf, 4)])

    assert (await row(db, b))["conflicts_with"] == [c["id"]]


async def test_two_open_proposals_of_one_date_are_no_pair(db, blob_store, tmp_path):  # noqa: F811
    """Rule F: a Hub before #8 PR6a could leave two open rows of one item and date (its fingerprint had the anchors);
    they are not partners of each other."""
    (first_id, pdf), (second_id, _), (third_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER, LATEST)
    a = await propose(db, first_id, proposal=on(D1), evidence=[page_at(pdf)])
    twin = {**a, "id": "3f2504e0-4f89-41d3-9a0c-0305e82c3301", "source_artifact_id": second_id, "evidence": [page_at(pdf, 5)], "fingerprint": "0" * 64}
    await db.write(lambda tx: store.write(tx, EntityRef(Entity.SUGGESTION, twin["id"]), twin))

    c = await propose(db, third_id, proposal=on(D2), evidence=[page_at(pdf, 4)])

    assert (await row(db, a))["conflicts_with"] == [c["id"]]
    assert (await row(db, twin))["conflicts_with"] == [c["id"]]


async def test_a_patch_moves_the_item_the_user_accepted_last(db, device, blob_store, tmp_path):  # noqa: F811
    (first_id, pdf), (second_id, _), (third_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER, LATEST)
    a = await propose(db, first_id, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, second_id, proposal=on(D2), evidence=[page_at(pdf, 3)])
    await decide(db, device, accepting(a))
    await decide(db, device, accepting(b))

    patch = await propose(db, third_id, proposal=on(D3), evidence=[page_at(pdf, 4)])

    assert patch["proposed"]["id"] == (await row(db, b))["created_item_id"]
    assert patch["proposed"]["set"] == {"due_at": {"from": D2, "to": D3}}


async def test_another_date_for_an_accepted_task_is_a_task_of_its_own_not_a_patch(db, device, blob_store, tmp_path):  # noqa: F811
    """Only the paired kinds become a patch of the accepted Item."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    a = await propose(db, older_id, proposal={**TASK, "due_at": D1}, evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))

    b = await propose(db, newer_id, proposal={**TASK, "due_at": D2}, evidence=[page_at(pdf, 3)])

    assert (b["action"], b["state"]) == ("create_item", "open") and "conflicts_with" not in b


async def test_a_suggestion_never_names_itself_when_the_one_it_named_is_superseded_by_it(db, blob_store, tmp_path):  # noqa: F811
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    first = await propose(db, older_id, proposal={**TASK, "due_at": D1}, evidence=[page_at(pdf)])

    again = await db.write(lambda tx: suggestions.propose(tx, newer_id, "create_item", {**TASK, "due_at": D1}, [SPOKEN],
                                                          conflicts_with=[first["id"]]))

    assert (await row(db, first))["state"] == "superseded" and "conflicts_with" not in await row(db, again)


async def test_a_dismissed_suggestion_naming_one_superseded_names_the_one_that_superseded_it(db, device, blob_store, tmp_path):  # noqa: F811
    (first_id, pdf), (second_id, _), (third_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER, LATEST)
    a = await propose(db, first_id, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, second_id, proposal=on(D2), evidence=[page_at(pdf, 3)])
    await decide(db, device, dismissing(a))

    b_again = await propose(db, third_id, proposal=on(D2), evidence=[page_at(pdf, 3), SPOKEN])

    assert (await row(db, b))["state"] == "superseded" and (await row(db, a))["conflicts_with"] == [b_again["id"]]


async def test_a_proposal_that_opens_nothing_writes_no_pair_again(db, blob_store, tmp_path):  # noqa: F811
    """The pairs are written only when they change: a row's rev moves only then, so the changes feed does not resend
    every Suggestion of the item on every note."""
    (first_id, pdf), (second_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    a = await propose(db, first_id, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, second_id, proposal=on(D2), evidence=[page_at(pdf, 3)])
    revs = [await rev_of(db, a), await rev_of(db, b)]

    assert await propose(db, first_id, proposal=on(D2), evidence=[SPOKEN]) is None

    assert [await rev_of(db, a), await rev_of(db, b)] == revs


D4 = "2026-04-06T14:59:00.000Z"
TIMES = [LATER - timedelta(minutes=5), LATER, LATEST, LATEST + timedelta(minutes=5), LATEST + timedelta(minutes=10)]


async def test_a_dated_proposal_supersedes_the_open_undated_one_of_the_item(db, device, blob_store, tmp_path):  # noqa: F811
    """Rule I (PR7a Fix 2): a date tells more of the same item, so one Suggestion to act on is left."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    plain = await propose(db, older_id, proposal=undated(), evidence=[page_at(pdf)])

    dated = await propose(db, newer_id, proposal=on(D1), evidence=[page_at(pdf, 3)])

    assert ((await row(db, plain))["state"], dated["state"]) == ("superseded", "open")
    assert [each["id"] for each in await open_of(db, ASSIGNMENT["title"])] == [dated["id"]]


@pytest.mark.parametrize("evidence", ["same_source", "other_source"])
async def test_a_date_moved_back_after_an_accepted_patch_is_proposed_as_a_patch(db, device, blob_store, tmp_path, evidence):  # noqa: F811
    """Rule J: with an accepted Item its time now is what a proposal is compared with; the accepted D1 is history."""
    (n1, pdf), (n2, _), (n3, _) = await notes(db, blob_store, tmp_path, *TIMES[:3])
    a = await propose(db, n1, proposal=on(D1), evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))
    moved = await propose(db, n2, proposal=on(D2), evidence=[page_at(pdf, 3)])
    assert (await decide(db, device, accepting(moved)))["result"] == "applied"

    back = await propose(db, n3, proposal=on(D1), evidence=[page_at(pdf, 5)] if evidence == "same_source" else [SPOKEN])

    assert back["action"] == "patch_item" and back["proposed"]["set"] == {"due_at": {"from": D2, "to": D1}}
    assert (await decide(db, device, accepting(back)))["result"] == "applied" and (await item_of(db, a))["due_at"] == D1


async def test_a_date_moved_to_twice_is_proposed_again_after_the_item_moved_away(db, device, blob_store, tmp_path):  # noqa: F811
    """Rule J: an accepted patch of a date is history too, not a no."""
    (n1, pdf), (n2, _), (n3, _), (n4, _) = await notes(db, blob_store, tmp_path, *TIMES[:4])
    a = await propose(db, n1, proposal=on(D1), evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))
    for artifact_id, day in ((n2, D2), (n3, D1)):
        moved = await propose(db, artifact_id, proposal=on(day), evidence=[page_at(pdf, 3)])
        assert (await decide(db, device, accepting(moved)))["result"] == "applied"

    again = await propose(db, n4, proposal=on(D2), evidence=[SPOKEN])

    assert again["action"] == "patch_item" and again["proposed"]["set"] == {"due_at": {"from": D1, "to": D2}}


async def test_a_dismissed_date_is_not_proposed_for_the_accepted_item(db, device, blob_store, tmp_path):  # noqa: F811
    """Rule J: a dismissed create_item of that date is the user's no."""
    (n1, pdf), (n2, _), (n3, _) = await notes(db, blob_store, tmp_path, *TIMES[:3])
    a = await propose(db, n1, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, n2, proposal=on(D2), evidence=[page_at(pdf, 3)])
    await decide(db, device, accepting(a))
    await decide(db, device, dismissing(b))

    assert await propose(db, n3, proposal=on(D2), evidence=[page_at(pdf, 4)]) is None


async def test_a_dismissed_patch_to_a_date_is_a_no_to_that_date_whatever_else_it_moved(db, device, blob_store, tmp_path):  # noqa: F811
    """Rule J: a dismissed patch_item of the Item to that date is a no as well; this one moves the start too."""
    (n1, pdf), (n2, _), (n3, _) = await notes(db, blob_store, tmp_path, *TIMES[:3])
    a = await propose(db, n1, proposal=on(D1), evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))
    patch = await propose(db, n2, proposal=on(D2), evidence=[page_at(pdf, 3)])
    await decide(db, device, dismissing(patch))

    assert await propose(db, n3, proposal={**on(D2), "starts_at": "2026-03-10T00:00:00.000Z"}, evidence=[SPOKEN]) is None


async def test_a_patch_whose_from_the_user_changed_since_is_not_applied(db, device, blob_store, tmp_path):  # noqa: F811
    """D18: the patch's from is the Item's value when it was proposed (re-review rr2)."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, *TIMES[:2])
    a = await propose(db, older_id, proposal=on(D1), evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))
    item = await item_of(db, a)
    patch = await propose(db, newer_id, proposal=on(D2), evidence=[page_at(pdf, 3)])
    moved = await decide(db, device, {"mutation_id": new_id(), "op": "patch", "entity": "item", "id": item["id"],
                                      "set": {"due_at": {"from": D1, "to": D3}}})
    assert moved["result"] == "applied"

    assert (await decide(db, device, accepting(patch)))["result"] != "applied"
    assert (await item_of(db, a))["due_at"] == D3


async def test_a_dated_proposal_for_an_undated_accepted_item_is_a_patch_the_user_can_accept(db, device, blob_store, tmp_path):  # noqa: F811
    """Re-review rr8: the patch fills in the date and keeps the rest."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, *TIMES[:2])
    plain = await propose(db, older_id, proposal=undated(), evidence=[page_at(pdf)])
    await decide(db, device, accepting(plain))

    patch = await propose(db, newer_id, proposal=on(D1), evidence=[page_at(pdf, 3)])

    assert (await decide(db, device, accepting(patch)))["result"] == "applied"
    item = await item_of(db, plain)
    assert (item.get("due_at"), item.get("starts_at")) == (D1, ASSIGNMENT["starts_at"])


async def test_two_open_patches_of_one_item_to_other_dates_name_each_other(db, device, blob_store, tmp_path):  # noqa: F811
    """Rule K: compare-and-set keeps the Item safe (D18); the pair tells the user, and an accepted one stays named."""
    (n1, pdf), (n2, _), (n3, _) = await notes(db, blob_store, tmp_path, *TIMES[:3])
    a = await propose(db, n1, proposal=on(D1), evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))
    p2 = await propose(db, n2, proposal=on(D2), evidence=[page_at(pdf, 3)])

    p3 = await propose(db, n3, proposal=on(D3), evidence=[page_at(pdf, 4)])

    assert ((await row(db, p2))["conflicts_with"], (await row(db, p3))["conflicts_with"]) == ([p3["id"]], [p2["id"]])
    await decide(db, device, accepting(p2))
    await propose(db, n3, proposal=on(D4), evidence=[SPOKEN])
    assert p2["id"] in (await row(db, p3))["conflicts_with"]


async def test_a_dismissed_patch_leaves_the_pair_it_was_moved_into(db, device, blob_store, tmp_path):  # noqa: F811
    """Rule L: rule C holds for every id conflicts_with keeps, the patch rule D moved in among them."""
    (n1, pdf), (n2, _), (n3, _), (n4, _), (n5, _) = await notes(db, blob_store, tmp_path, *TIMES)
    a = await propose(db, n1, proposal=on(D1), evidence=[page_at(pdf)])
    await propose(db, n2, proposal=on(D2), evidence=[page_at(pdf, 3)])
    c = await propose(db, n3, proposal=on(D3), evidence=[page_at(pdf, 4)])
    await decide(db, device, accepting(a))
    patch = await propose(db, n4, proposal=on(D2), evidence=[page_at(pdf, 3), SPOKEN])
    assert patch["action"] == "patch_item" and patch["id"] in (await row(db, c))["conflicts_with"]
    await decide(db, device, dismissing(patch))

    await propose(db, n5, proposal=on(D4), evidence=[page_at(pdf, 7)])

    assert patch["id"] not in (await row(db, c))["conflicts_with"]


@pytest.mark.parametrize("evidence", ["same_source", "other_source"])
async def test_a_proposal_that_opens_nothing_still_drops_a_dismissed_partner(db, device, blob_store, tmp_path, evidence):  # noqa: F811
    """Rule M: the pairs are written again on every proposal of the item, a decided fingerprint's included."""
    (n1, pdf), (n2, _), (n3, _) = await notes(db, blob_store, tmp_path, *TIMES[:3])
    a = await propose(db, n1, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, n2, proposal=on(D2), evidence=[page_at(pdf, 3)])
    await decide(db, device, dismissing(b))

    assert await propose(db, n3, proposal=on(D2), evidence=[page_at(pdf, 4)] if evidence == "same_source" else [SPOKEN]) is None

    assert "conflicts_with" not in await row(db, a)


async def test_an_accepted_task_is_not_proposed_again_on_its_date_from_other_evidence(db, device, blob_store, tmp_path):  # noqa: F811
    """Decision 5 for a kind that is never a patch: the decided row of the date stands (re-review rr9)."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, *TIMES[:2])
    a = await propose(db, older_id, proposal={**TASK, "due_at": D1}, evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))

    assert await propose(db, newer_id, proposal={**TASK, "due_at": D1}, evidence=[SPOKEN]) is None


async def test_an_explicit_all_day_false_is_no_change_of_shape(db, device, blob_store, tmp_path):  # noqa: F811
    """all_day false is the same as none (re-review rr10)."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, *TIMES[:2])
    a = await propose(db, older_id, proposal={**on(D1), "all_day": False}, evidence=[page_at(pdf)])
    await decide(db, device, accepting(a))
    assert (await item_of(db, a)).get("all_day") is False

    patch = await propose(db, newer_id, proposal=on(D2), evidence=[page_at(pdf, 3)])

    assert patch["proposed"]["set"] == {"due_at": {"from": D1, "to": D2}}


async def test_an_open_undated_row_an_older_hub_left_is_never_a_partner(db, blob_store, tmp_path):  # noqa: F811
    """Rule A for what a Hub before PR7a left: an open undated row beside open dated ones, which no proposal now
    leaves (rule I). A proposal that opens nothing writes the pairs again without it."""
    (n1, pdf), (n2, _), (n3, _) = await notes(db, blob_store, tmp_path, *TIMES[:3])
    a = await propose(db, n1, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, n2, proposal=on(D2), evidence=[page_at(pdf, 3)])
    plain = {**a, "id": "3f2504e0-4f89-41d3-9a0c-0305e82c3302", "source_artifact_id": n3, "proposed": undated(),
             "evidence": [SPOKEN], "fingerprint": "1" * 64}
    plain.pop("conflicts_with", None)
    await db.write(lambda tx: store.write(tx, EntityRef(Entity.SUGGESTION, plain["id"]), plain))

    assert await propose(db, n1, proposal=on(D3), evidence=[page_at(pdf, 4)]) is None

    assert "conflicts_with" not in await row(db, plain)
    assert ((await row(db, a))["conflicts_with"], (await row(db, b))["conflicts_with"]) == ([b["id"]], [a["id"]])
