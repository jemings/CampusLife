"""Conflicting dates as pairs (#8 "PR6·PR7 계약" decision 10): propose groups the open create_item Suggestions of one
item (suggestions.identity: kind, course, title key) on different dates and writes each one's conflicts_with as the
others' ids, moves a superseded one's place to the Suggestion that superseded it, refuses an id the Hub does not hold,
and proposes a patch_item of the Item the user already accepted rather than a pair with it. Only dated kinds pair:
assignment, exam, event and opportunity; a conflict of instructions on the same date is not a pair (decision 5 keeps
one open).
"""

from datetime import timedelta

import pytest
from test_capture_commit import blob_store, device  # noqa: F401
from test_suggestions import ASSIGNMENT, LATER, accepting, decide, dismissing, grounds, page_at, propose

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

    a_again = await propose(db, third_id, proposal=on(D1), evidence=[page_at(pdf), page_at(pdf, 4)])

    assert (await row(db, a))["state"] == "superseded"
    assert (await row(db, b))["conflicts_with"] == [a_again["id"]]
    assert (await row(db, a_again))["conflicts_with"] == [b["id"]]


async def test_an_explicit_partner_that_is_superseded_moves_to_the_one_that_superseded_it(db, blob_store, tmp_path):  # noqa: F811
    (first_id, pdf), (second_id, _), (third_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER, LATEST)
    a = await propose(db, first_id, proposal=on(D1), evidence=[page_at(pdf)])
    task = {"kind": "task", "title": "보고서 양식 확인", "due_at": D1, "fields": {"progress": "inbox"}}
    other = await db.write(lambda tx: suggestions.propose(tx, second_id, "create_item", task, [page_at(pdf)], conflicts_with=[a["id"]]))

    a_again = await propose(db, third_id, proposal=on(D1), evidence=[page_at(pdf), page_at(pdf, 4)])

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
async def test_a_decided_partner_leaves_the_pair_the_next_time_the_item_is_proposed(db, device, blob_store, tmp_path, decision):  # noqa: F811
    """The decision itself dismisses nothing and rewrites nothing (D28): the producer's next proposal of the item does."""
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
        assert c["action"] == "patch_item" and "conflicts_with" not in await row(db, a)


async def test_another_instruction_on_the_same_date_is_no_pair(db, blob_store, tmp_path):  # noqa: F811
    """A conflict of instructions, not dates, is left out: the same date is the same proposal (decision 5)."""
    (older_id, pdf), (newer_id, _) = await notes(db, blob_store, tmp_path, LATER - timedelta(minutes=5), LATER)
    a = await propose(db, older_id, proposal=on(D1), evidence=[page_at(pdf)])
    b = await propose(db, newer_id, proposal={**on(D1), "fields": {**ASSIGNMENT["fields"], "due_text": "종이로 제출"}},
                      evidence=[page_at(pdf, 3)])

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
