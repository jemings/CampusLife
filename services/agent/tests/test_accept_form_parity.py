"""The edits the Android accept form judges (#64 decision 2), judged by this Hub's suggestion.accept.

Each case is one the form's tests (apps/android/wire/src/test/kotlin/campuslife/wire/AcceptFormTest.kt) name, with the
proposal, the cached Item of a patch and the edits written there: the ones the form sends are applied, and the ones it
holds Invalid are refused as schema. The edits are copied here by hand, so this guards against drift on the Hub's or
the contract's side; AcceptFormTest guards the form's.
"""

import pytest
from test_capture_commit import apply, feed
from test_suggestions import accepting, blob_store, created_item, decide, device, grounds, propose, rows

__all__ = ["blob_store", "device"]

SEOUL = "Asia/Seoul"
NEW_YORK = "America/New_York"
COURSE = "6ba7b810-9dad-41d1-80b4-00c04fd430c8"
EVENT = {"kind": "event", "title": "동아리 박람회", "body": "학생회관 앞", "starts_at": "2026-03-09T01:00:00.000Z", "fields": {"place_text": "학생회관"}}
EVENT_WITH_END = {"kind": "event", "title": "동아리 박람회", "starts_at": "2026-03-09T01:00:00.000Z", "ends_at": "2026-03-09T03:00:00.000Z", "fields": {}}
ASSIGNMENT = {
    "kind": "assignment",
    "title": "과제 2",
    "starts_at": "2026-03-09T00:00:00.000Z",
    "due_at": "2026-03-16T14:59:00.000Z",
    "fields": {"course_id": COURSE, "due_text": "3월 16일 23:59까지"},
}
NOTE = {"kind": "note", "title": "메모", "fields": {}}
HOLIDAY = {"kind": "event", "title": "개교기념일", "starts_at": {"date": "2026-05-15", "tz": SEOUL}, "all_day": True, "fields": {}}
ONE_DAY = {**HOLIDAY, "ends_at": {"date": "2026-05-15", "tz": SEOUL}}
CONFERENCE = {"kind": "event", "title": "학회", "starts_at": {"date": "2026-05-15", "tz": NEW_YORK}, "all_day": True, "fields": {}}
TWO_ZONES = {**CONFERENCE, "ends_at": {"date": "2026-05-15", "tz": SEOUL}}
TWO_ZONES_TWO_DAYS = {**CONFERENCE, "ends_at": {"date": "2026-05-16", "tz": SEOUL}}
FAIR = {"starts_at": "2026-03-09T01:00:00.000Z", "ends_at": "2026-03-09T03:00:00.000Z"}
"""The cached Item AcceptFormTest's FAIR is, as columns over the task a created_item makes."""
CLUB = {"kind": "event", "title": "로봇 동아리 모임", "fields": {"category": "robotics_club"}}


def day(date, tz=SEOUL):
    return {"date": date, "tz": tz}


SENT_ON_CREATE = {
    "a changed title": (EVENT, {"title": "동아리 박람회 2부"}),
    "changed text NFC": (EVENT, {"fields.place_text": "Café 2층"}),
    "choice fields": (ASSIGNMENT, {"fields.progress": "in_progress", "fields.priority": "high"}),
    "a time in the display zone": (ASSIGNMENT, {"due_at": "2026-03-17T00:30:00.000Z"}),
    "all-day turned on": (ASSIGNMENT, {"all_day": True, "starts_at": day("2026-03-09"), "due_at": day("2026-03-18")}),
    "an all-day date moved": (HOLIDAY, {"starts_at": day("2026-05-16")}),
    "an all-day date in its proposal's zone": (CONFERENCE, {"starts_at": day("2026-05-16", NEW_YORK)}),
    "all-day turned off": (HOLIDAY, {"all_day": False, "starts_at": "2026-05-14T15:00:00.000Z"}),
    "all-day turned off, two zones": (
        TWO_ZONES,
        {"all_day": False, "starts_at": "2026-05-15T04:00:00.000Z", "ends_at": "2026-05-16T04:00:00.000Z"},
    ),
    "all-day turned off, one day": (
        ONE_DAY,
        {"all_day": False, "starts_at": "2026-05-14T15:00:00.000Z", "ends_at": "2026-05-15T15:00:00.000Z"},
    ),
    "a body with LF line ends": (EVENT, {"body": "첫 줄\n둘째 줄\n셋째 줄"}),
    "a url trimmed": (EVENT, {"fields.url": "https://club.example.invalid/fair"}),
    "an end at its start": (EVENT_WITH_END, {"ends_at": "2026-03-09T01:00:00.000Z"}),
    "an all-day end on its start's date": (TWO_ZONES_TWO_DAYS, {"ends_at": day("2026-05-15")}),
    "a category": (CLUB, {"fields.category": "seminar"}),
}

HELD_INVALID = {
    "a url with no scheme": (EVENT, {"fields.url": "example.com"}),
    "a url with a space": (EVENT, {"fields.url": "https://club.example.invalid/a b"}),
    "a url with an ideographic space": (EVENT, {"fields.url": "https://club.example.invalid/가　나"}),
    "an end without a start": (NOTE, {"ends_at": "2026-03-10T09:00:00.000Z"}),
    "a start moved past its end": (EVENT_WITH_END, {"starts_at": "2026-03-16T01:00:00.000Z"}),
    "an end before its start": (EVENT_WITH_END, {"ends_at": "2026-03-09T00:00:00.000Z"}),
    "an all-day end before its start's date": (TWO_ZONES_TWO_DAYS, {"ends_at": day("2026-05-14")}),
    "a category not a slug": (CLUB, {"fields.category": "세미나"}),
    "a category in capitals": (CLUB, {"fields.category": "Seminar"}),
}


@pytest.mark.parametrize(("proposal", "edits"), SENT_ON_CREATE.values(), ids=SENT_ON_CREATE.keys())
async def test_what_the_form_sends_on_a_create_is_applied(db, device, blob_store, tmp_path, proposal, edits):
    artifact_id, _ = await grounds(db, blob_store, tmp_path)
    suggestion = await propose(db, artifact_id, "create_item", proposal)

    assert await decide(db, device, accepting(suggestion, edits)) == {"result": "applied"}
    [item] = rows(await feed(db), "item").values()
    for key, value in edits.items():
        column, _, field = key.partition(".")
        assert (item["fields"][field] if field else item[column]) == value


@pytest.mark.parametrize(("proposal", "edits"), HELD_INVALID.values(), ids=HELD_INVALID.keys())
async def test_what_the_form_holds_invalid_the_hub_refuses(db, device, blob_store, tmp_path, proposal, edits):
    artifact_id, _ = await grounds(db, blob_store, tmp_path)
    suggestion = await propose(db, artifact_id, "create_item", proposal)

    assert await decide(db, device, accepting(suggestion, edits)) == {"result": "rejected", "reason": "schema"}


SENT_ON_PATCH = {
    "a time": (
        {"due_at": "2026-03-16T14:59:00.000Z"},
        {"due_at": {"from": "2026-03-16T14:59:00.000Z", "to": "2026-03-23T14:59:00.000Z"}},
        {"due_at": "2026-03-30T14:59:00.000Z"},
    ),
    "an all-day date": (
        {"all_day": True, "due_at": day("2026-03-16"), "fields": {"progress": "planned"}},
        {"due_at": {"from": day("2026-03-16"), "to": day("2026-03-23")}},
        {"due_at": day("2026-03-30")},
    ),
    "all-day turned off, back to the instant before": (
        {},
        {"all_day": {"from": None, "to": True}, "due_at": {"from": "2026-03-09T14:59:00.000Z", "to": day("2026-03-09")}},
        {"all_day": False, "due_at": "2026-03-09T14:59:00.000Z"},
    ),
    "all-day turned off, the day moved, at the time before": (
        {"due_at": "2026-03-16T14:59:00.000Z"},
        {"all_day": {"from": None, "to": True}, "due_at": {"from": "2026-03-16T14:59:00.000Z", "to": day("2026-03-23")}},
        {"all_day": False, "due_at": "2026-03-23T14:59:00.000Z"},
    ),
    "an end, the Item's start before it": (
        FAIR,
        {"ends_at": {"from": "2026-03-09T03:00:00.000Z", "to": "2026-03-09T04:00:00.000Z"}},
        {"ends_at": "2026-03-09T03:00:00.000Z"},
    ),
}

HELD_INVALID_ON_PATCH = {
    "a start past the Item's end": (
        FAIR,
        {"starts_at": {"from": "2026-03-09T01:00:00.000Z", "to": "2026-03-09T01:30:00.000Z"}},
        {"starts_at": "2026-03-09T04:00:00.000Z"},
    ),
    "an end before the Item's start": (
        FAIR,
        {"ends_at": {"from": "2026-03-09T03:00:00.000Z", "to": "2026-03-09T04:00:00.000Z"}},
        {"ends_at": "2026-03-09T00:00:00.000Z"},
    ),
    "an end on an Item with no start, nothing changed": ({}, {"ends_at": {"from": None, "to": "2026-03-09T04:00:00.000Z"}}, None),
    "all-day turned on, a date outside set an instant, nothing changed": (
        FAIR,
        {"all_day": {"from": None, "to": True}, "ends_at": {"from": "2026-03-09T03:00:00.000Z", "to": day("2026-03-09")}},
        None,
    ),
}


@pytest.mark.parametrize(("item", "proposed", "edits"), SENT_ON_PATCH.values(), ids=SENT_ON_PATCH.keys())
async def test_what_the_form_sends_on_a_patch_is_applied(db, device, blob_store, tmp_path, item, proposed, edits):
    artifact_id, _ = await grounds(db, blob_store, tmp_path)
    item_id, create = created_item(**item)
    [made] = await apply(db, device, create)
    assert made["result"] == "applied", made
    suggestion = await propose(db, artifact_id, "patch_item", {"entity": "item", "id": item_id, "set": proposed})

    result = await decide(db, device, accepting(suggestion, edits))

    assert result == {"result": "applied", "applied_fields": sorted(edits)}
    stored = rows(await feed(db), "item")[item_id]
    assert {key: stored.get(key) for key in edits} == edits


@pytest.mark.parametrize(("item", "proposed", "edits"), HELD_INVALID_ON_PATCH.values(), ids=HELD_INVALID_ON_PATCH.keys())
async def test_what_the_form_holds_invalid_on_a_patch_the_hub_refuses(db, device, blob_store, tmp_path, item, proposed, edits):
    artifact_id, _ = await grounds(db, blob_store, tmp_path)
    item_id, create = created_item(**item)
    [made] = await apply(db, device, create)
    assert made["result"] == "applied", made
    suggestion = await propose(db, artifact_id, "patch_item", {"entity": "item", "id": item_id, "set": proposed})

    assert await decide(db, device, accepting(suggestion, edits)) == {"result": "rejected", "reason": "schema"}
