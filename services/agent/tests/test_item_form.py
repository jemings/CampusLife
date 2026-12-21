"""The Item form of the local UI (#10 PR3), over the admin app as test_review_admin serves it: every form is drawn and
sent as a browser would, and every write goes through the Mutation applier."""

import json
import re
from datetime import UTC, datetime, timedelta
from zoneinfo import ZoneInfo

import pytest

from test_admin import ORIGIN, hub, log_in
from test_review_admin import (
    COURSE, TASK, an_item, counts, drawn, grounds, imported, items, new_id, page_at, proposed, row, sent, suggestion_sent,
)

from campuslife_contracts import contract_root
from campuslife_contracts.review_vectors import discover_late_vectors, discover_moved_vectors
from campuslife_hub import artifacts, item_admin, item_form, jobs, mutations
from campuslife_hub.jobs import JobSpec, Pipeline
from campuslife_hub.item_form import Shape
from campuslife_hub.store import Entity

R1 = "2027-03-15T23:00:00.000Z"
"""08:00 on 2027-03-16 in Seoul."""
R2 = "2027-03-16T00:00:00.000Z"
"""09:00 on 2027-03-16 in Seoul."""


def in_seoul(instant):
    return datetime.fromisoformat(instant.replace("Z", "+00:00")).astimezone(ZoneInfo("Asia/Seoul")).strftime("%Y-%m-%d %H:%M +09:00")


@pytest.mark.parametrize(("kind", "key", "shape"), [
    ("task", "title", Shape.TEXT), ("task", "body", Shape.TEXT), ("event", "starts_at", Shape.DATE_VALUE),
    ("event", "ends_at", Shape.DATE_VALUE), ("task", "all_day", Shape.FLAG), ("task", "fields.reminders", Shape.REMINDERS),
    ("term", "fields.starts_on", Shape.LOCAL_DATE), ("lecture_session", "fields.date", Shape.LOCAL_DATE),
    ("assignment", "fields.course_id", Shape.PICK), ("course", "fields.term_id", Shape.PICK), ("event", "fields.organization_id", Shape.PICK),
    ("task", "fields.priority", Shape.CHOICE), ("term", "fields.semester", Shape.CHOICE), ("course", "fields.credits", Shape.JSON),
    ("course", "fields.schedule_slots", Shape.JSON), ("course", "fields.confirm_each_send", Shape.FLAG),
    ("note", "fields.forked_from_artifact", Shape.TEXT), ("event", "fields.url", Shape.TEXT), ("event", "fields.category", Shape.TEXT),
    ("event", "fields.place_text", Shape.TEXT), ("task", "fields.progress", Shape.CHOICE), ("event", "place_text", Shape.JSON),
    (None, "fields.url", Shape.JSON), ("event", "deleted_at", Shape.INSTANT),
])
def test_a_key_is_drawn_as_the_contract_types_it(kind, key, shape):
    assert item_form.shape(kind, key) is shape


@pytest.mark.parametrize(("item", "change", "key"), [
    ({**COURSE, "fields": {"credits": 3}}, {"fields.credits": {"from": 3, "to": 4}}, "fields.credits"),
    ({**TASK, "fields": {"progress": "inbox", "reminders": [R1]}}, {"fields.reminders": {"from": [R1], "to": [R2]}}, "fields.reminders"),
    ({**TASK, "all_day": True, "due_at": {"date": "2027-03-16", "tz": "Asia/Seoul"}},
     {"due_at": {"from": {"date": "2027-03-16", "tz": "Asia/Seoul"}, "to": {"date": "2027-03-17", "tz": "Asia/Seoul"}}}, "due_at"),
])
async def test_null_typed_into_a_field_clears_nothing(tmp_path, item, change, key):
    """#10 decision 11: no codec makes null, so a typed null is not the way to clear a column (D28)."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        item_id = await an_item(admin, item)
        patched = await proposed(admin, artifact_id, {"entity": "item", "id": item_id, "set": change}, action="patch_item")
        created = await proposed(admin, artifact_id, item)

        answers = [(await suggestion_sent(client, suggestion, **{f"edit.{key}": "null"}))[1] for suggestion in (patched, created)]

        assert [answer.status_code for answer in answers] == [409, 409]
        assert [(await row(admin, Entity.SUGGESTION, suggestion["id"]))["state"] for suggestion in (patched, created)] == ["open", "open"]
        assert await items(admin) == [await row(admin, Entity.ITEM, item_id)]
        assert (await row(admin, Entity.ITEM, item_id))["fields"] == item["fields"]
        assert {name: value for name, value in (await row(admin, Entity.ITEM, item_id)).items() if name in item} == item


async def test_reminders_a_trash_date_and_a_capture_time_are_shown_in_seoul(tmp_path):
    """#10 decision 11: what the contract types as an instant is shown in Asia/Seoul, whatever the key is called."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _ = await imported(admin, tmp_path)
        item_id = await an_item(admin, {**TASK, "fields": {"progress": "inbox", "reminders": [R1, R2]}})
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "delete", "entity": "item", "id": item_id}], admin.core.hub_device)
        deleted_at = (await row(admin, Entity.ITEM, item_id))["deleted_at"]
        created_at = (await row(admin, Entity.CAPTURE, capture_id))["created_at"]

        page = await client.get(f"/items/{item_id}")
        inbox = await client.get("/inbox?show=captures")

    assert f"<dt>reminders</dt><dd>{in_seoul(R1)}, {in_seoul(R2)}</dd>" in page.text
    assert in_seoul(deleted_at) in page.text and deleted_at not in page.text
    assert in_seoul(created_at) in inbox.text and created_at not in inbox.text


async def test_reminders_are_drawn_and_read_as_times_in_seoul_with_room_for_one_more(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        kept = await proposed(admin, artifact_id, {**TASK, "fields": {"progress": "inbox", "reminders": [R1]}})
        added = await proposed(admin, artifact_id, {**TASK, "title": "Another", "fields": {"progress": "inbox", "reminders": [R1]}})

        page, as_drawn = await suggestion_sent(client, kept)
        _, with_one_more = await suggestion_sent(client, added, **{"edit.fields.reminders": ["2027-03-16T08:00", "2027-03-16T09:00"]})
        written = {item["title"]: item["fields"]["reminders"] for item in await items(admin)}

    assert '<input type="datetime-local" name="edit.fields.reminders" value="2027-03-16T08:00">' in page.text
    assert '<input type="datetime-local" name="edit.fields.reminders" value="">' in page.text
    assert as_drawn.status_code == with_one_more.status_code == 303
    assert written == {TASK["title"]: [R1], "Another": [R1, R2]}


async def made(client, kind, all_day=False, **typed):
    """The new Item form of kind and the answer to it sent with what the user typed."""
    return await sent(client, f"/items/new?kind={kind}" + ("&all_day=1" if all_day else ""), "/items", **typed)


@pytest.mark.parametrize(("kind", "typed", "written"), [
    ("task", {"edit.title": "Read chapter 4", "edit.fields.progress": "planned", "edit.fields.priority": "high"},
     {"title": "Read chapter 4", "fields": {"progress": "planned", "priority": "high"}}),
    ("event", {"edit.title": "Club fair", "edit.starts_at": "2027-03-16T09:00", "edit.ends_at": "2027-03-16T18:30", "edit.body": "Hall\r\nRoom 1"},
     {"title": "Club fair", "starts_at": "2027-03-16T00:00:00.000Z", "ends_at": "2027-03-16T09:30:00.000Z", "body": "Hall\nRoom 1", "fields": {}}),
    ("term", {"edit.title": "Spring", "edit.fields.year": "2027", "edit.fields.semester": "first", "edit.fields.starts_on": "2027-03-02",
              "edit.fields.ends_on": '{"date": "2027-06-21", "tz": "America/New_York"}'},
     {"title": "Spring", "fields": {"year": 2027, "semester": "first", "starts_on": {"date": "2027-03-02", "tz": "Asia/Seoul"},
                                    "ends_on": {"date": "2027-06-21", "tz": "America/New_York"}}}),
])
async def test_a_new_item_is_made_of_what_its_form_takes(tmp_path, kind, typed, written):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        page, answer = await made(client, kind, **typed)
        [item] = await items(admin)

    assert 'href="/items/new"' in page.text
    assert answer.status_code == 303 and answer.headers["location"] == f"/items/{item['id']}"
    assert {key: item[key] for key in written} == written and item["kind"] == kind
    assert "all_day" not in item and "fields" in item


async def test_an_all_day_item_takes_its_dates_as_dates(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        page, answer = await made(client, "event", all_day=True, **{"edit.title": "Festival", "edit.starts_at": "2027-05-20",
                                                                     "edit.ends_at": "2027-05-22"})
        [item] = await items(admin)

    assert 'name="repeat.' not in page.text
    assert answer.status_code == 303
    assert (item["all_day"], item["starts_at"], item["ends_at"]) == (
        True, {"date": "2027-05-20", "tz": "Asia/Seoul"}, {"date": "2027-05-22", "tz": "Asia/Seoul"})


async def test_an_item_picks_its_course_among_the_courses(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, {**COURSE, "title": "Algorithms"})
        await an_item(admin, {**COURSE, "title": "Gone"})
        page, answer = await made(client, "assignment", **{"edit.title": "Homework 1", "edit.fields.course_id": course})
        [homework] = [item for item in await items(admin) if item["kind"] == "assignment"]

    assert f'<option value="{course}">Algorithms</option>' in page.text
    assert answer.status_code == 303 and homework["fields"] == {"course_id": course}


@pytest.mark.parametrize(("all_day", "typed"), [
    (False, {"edit.starts_at": "2027-03-16T10:00", "edit.ends_at": "2027-03-16T09:59"}),
    (False, {"edit.ends_at": "2027-03-16T09:59"}),
    (True, {"edit.starts_at": "2027-03-16", "edit.ends_at": "2027-03-15"}),
    (True, {"edit.ends_at": "2027-03-15"}),
])
async def test_an_end_before_its_start_or_without_one_is_refused_before_anything_is_sent(tmp_path, all_day, typed):
    """x-range-order and dependentRequired, checked by the form before the applier sees the Mutation."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        before = await counts(admin)
        _, answer = await made(client, "event", all_day, **{"edit.title": "Seminar", **typed})
        after = await counts(admin)

    assert answer.status_code == 400 and "ends_at" in answer.text
    assert after == before


async def test_a_new_item_form_sent_twice_makes_one_item(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        page, first = await made(client, "task", **{"edit.title": "Once", "edit.fields.progress": "inbox"})
        again = await client.post("/items", data={**drawn(page.text, "/items"), "edit.title": "Twice", "edit.fields.progress": "inbox"},
                                  headers=ORIGIN)
        listed = await items(admin)

    assert first.status_code == 303 and again.status_code == 200 and "sent before" in again.text
    assert [item["title"] for item in listed] == ["Once"]


async def test_a_time_seoul_skipped_is_kept_as_the_clock_read_then_and_said(tmp_path):
    """Asia/Seoul went from 02:00 to 03:00 on 1987-05-10: 02:30 that day is 03:30 (#10 facts)."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, answer = await made(client, "event", **{"edit.title": "Night walk", "edit.starts_at": "1987-05-10T02:30"})
        [item] = await items(admin)

    assert item["starts_at"] == "1987-05-09T17:30:00.000Z"
    assert answer.status_code == 200
    assert "1987-05-10 02:30" in answer.text and "1987-05-10 03:30" in answer.text and f'href="/items/{item["id"]}"' in answer.text


def repeat(weekdays, start, end, first, last):
    return {"repeat.weekday": [str(day) for day in weekdays], "repeat.start": start, "repeat.end": end, "repeat.from": first, "repeat.until": last}


async def test_a_repeating_event_is_one_item_for_each_day_of_its_rule_both_ends_included(tmp_path):
    """#10 decision 3: the form takes a rule and makes each occurrence an Item of its own."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        page, answer = await made(client, "event", **{"edit.title": "Study group", **repeat([1, 3], "19:00", "21:00", "2027-03-01", "2027-03-15")})
        made_ = sorted((item["starts_at"], item["ends_at"], item["title"]) for item in await items(admin))

    assert 'name="repeat.until"' in page.text
    assert answer.status_code == 200 and answer.text.count('href="/items/') >= 5
    assert made_ == [(f"2027-03-{day:02d}T10:00:00.000Z", f"2027-03-{day:02d}T12:00:00.000Z", "Study group") for day in (1, 3, 8, 10, 15)]


@pytest.mark.parametrize(("last", "status", "count"), [("2027-07-19", 200, 200), ("2027-07-20", 400, 0)])
async def test_a_repeat_makes_at_most_two_hundred_items(tmp_path, last, status, count):
    """One create a day from 2027-01-01: 200 days end on 2027-07-19."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, answer = await made(client, "task", **{"edit.title": "Stretch", "edit.fields.progress": "planned",
                                                   **repeat(range(1, 8), "07:00", "07:10", "2027-01-01", last)})
        listed = await items(admin)

    assert answer.status_code == status
    assert len(listed) == count
    if status == 400:
        assert "200" in answer.text


@pytest.mark.parametrize("typed", [
    repeat([1], "19:00", "21:00", "2027-03-01", ""),
    repeat([1], "21:00", "19:00", "2027-03-01", "2027-03-15"),
    repeat([], "19:00", "21:00", "2027-03-01", "2027-03-15"),
    repeat([2], "19:00", "21:00", "2027-03-01", "2027-03-01"),
    {**repeat([1], "19:00", "21:00", "2027-03-01", "2027-03-15"), "edit.starts_at": "2027-03-01T19:00"},
], ids=["no-until", "end-before-start", "no-weekday", "no-day-in-range", "a-start-besides"])
async def test_a_repeat_the_form_cannot_expand_is_refused_with_nothing_written(tmp_path, typed):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        before = await counts(admin)
        _, answer = await made(client, "event", **{"edit.title": "Study group", **typed})
        after = await counts(admin)

    assert answer.status_code == 400
    assert after == before


async def test_a_repeat_on_a_day_seoul_skipped_says_which_occurrence_moved(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, answer = await made(client, "event", **{"edit.title": "Night walk", **repeat([7], "02:30", "04:00", "1987-05-03", "1987-05-10")})
        made_ = sorted(item["starts_at"] for item in await items(admin))

    assert made_ == ["1987-05-02T17:30:00.000Z", "1987-05-09T17:30:00.000Z"]
    assert answer.status_code == 200 and "1987-05-10 02:30 does not exist in Asia/Seoul" in answer.text


DUE_AT = "2027-03-16T14:59:00.000Z"
"""23:59 on 2027-03-16 in Seoul."""


async def edited(client, item_id, query="", **typed):
    return await sent(client, f"/items/{item_id}/edit{query}", f"/items/{item_id}/edit", **typed)


async def test_an_item_is_edited_key_by_key_and_keeps_what_was_left_alone(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {**TASK, "body": "Pages 1-9", "due_at": DUE_AT, "fields": {"progress": "inbox", "priority": "low"}})

        page, answer = await edited(client, item_id, **{"edit.title": "Read chapter 4", "edit.due_at": "2027-03-17T09:00",
                                                         "edit.fields.progress": "in_progress"})
        item = await row(admin, Entity.ITEM, item_id)
        shown = await client.get(f"/items/{item_id}")

    assert '<input type="datetime-local" name="edit.due_at" value="2027-03-16T23:59">' in page.text
    assert answer.status_code == 303 and answer.headers["location"] == f"/items/{item_id}"
    assert (item["title"], item["body"], item["due_at"], item["fields"]) == (
        "Read chapter 4", "Pages 1-9", "2027-03-17T00:00:00.000Z", {"progress": "in_progress", "priority": "low"})
    assert f'href="/items/{item_id}/edit"' in shown.text


async def test_an_edit_compares_with_what_its_page_showed_so_a_change_since_is_kept_as_a_conflict(tmp_path):
    """#10 decision 12: from and from_hash are drawn into the page, so a value changed since loses compare-and-set (D18)."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {**TASK, "body": "Pages 1-9", "due_at": DUE_AT})
        page = await client.get(f"/items/{item_id}/edit")
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "patch", "entity": "item", "id": item_id, "set": {
            "title": {"from": TASK["title"], "to": "Changed elsewhere"}}}], admin.core.hub_device)

        answer = await client.post(f"/items/{item_id}/edit", data={**drawn(page.text, f"/items/{item_id}/edit"), "edit.title": "Mine",
                                                                   "edit.body": "Pages 1-12"}, headers=ORIGIN)
        item = await row(admin, Entity.ITEM, item_id)
        records = (await counts(admin))["conflict_records"]

    assert answer.status_code == 409 and "conflict" in answer.text and 'href="/conflicts' in answer.text
    assert (item["title"], item["body"]) == ("Changed elsewhere", "Pages 1-12")
    assert records == 1


async def test_an_edit_form_sent_twice_is_a_duplicate(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        page, first = await edited(client, item_id, **{"edit.title": "Once"})
        again = await client.post(f"/items/{item_id}/edit", data={**drawn(page.text, f"/items/{item_id}/edit"), "edit.title": "Twice"},
                                  headers=ORIGIN)

        assert first.status_code == 303 and again.status_code == 200 and "sent before" in again.text
        assert (await row(admin, Entity.ITEM, item_id))["title"] == "Once"


@pytest.mark.parametrize(("typed", "due_at"), [
    ({"clear": "due_at"}, None), ({"edit.due_at": ""}, DUE_AT), ({"edit.due_at": "null"}, DUE_AT),
], ids=["clear-box", "emptied", "null"])
async def test_a_column_is_cleared_by_its_clear_box_alone(tmp_path, typed, due_at):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {**TASK, "due_at": DUE_AT})
        page, _ = await edited(client, item_id, **typed)
        item = await row(admin, Entity.ITEM, item_id)

    assert '<input type="checkbox" name="clear" value="due_at">' in page.text
    assert 'name="clear" value="title"' not in page.text and 'name="clear" value="fields.progress"' not in page.text
    assert item.get("due_at") == due_at


@pytest.mark.parametrize("typed", [{"clear": "starts_at"}, {"edit.ends_at": "2027-03-10T09:59"}], ids=["start-cleared", "end-before"])
async def test_an_edit_that_leaves_an_end_before_its_start_or_alone_is_refused_before_anything_is_sent(tmp_path, typed):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {"kind": "event", "title": "Fair", "starts_at": "2027-03-10T01:00:00.000Z",
                                        "ends_at": "2027-03-10T03:00:00.000Z", "fields": {}})
        page = await client.get(f"/items/{item_id}/edit")
        before = await counts(admin)
        answer = await client.post(f"/items/{item_id}/edit", data={**drawn(page.text, f"/items/{item_id}/edit"), **typed}, headers=ORIGIN)
        after = await counts(admin)

    assert answer.status_code == 400 and "ends_at" in answer.text
    assert after == before


async def test_making_an_item_all_day_takes_each_of_its_dates_again(tmp_path):
    """E13: all_day changes what every date column holds, so each one present is typed again or cleared."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {"kind": "event", "title": "Fair", "starts_at": "2027-03-10T01:00:00.000Z", "fields": {}})
        _, untyped = await edited(client, item_id, "?all_day=1")
        page, answer = await edited(client, item_id, "?all_day=1", **{"edit.starts_at": "2027-03-10"})
        item = await row(admin, Entity.ITEM, item_id)
        timed_page, timed = await edited(client, item_id, "?all_day=0", **{"edit.starts_at": "2027-03-10T09:00"})
        timed_item = await row(admin, Entity.ITEM, item_id)

    assert untyped.status_code == 400 and "starts_at" in untyped.text
    assert '<input name="edit.starts_at" value="">' in page.text
    assert answer.status_code == 303 and (item["all_day"], item["starts_at"]) == (True, {"date": "2027-03-10", "tz": "Asia/Seoul"})
    assert timed.status_code == 303 and "all_day" not in timed_item and timed_item["starts_at"] == "2027-03-10T00:00:00.000Z"


async def test_moving_the_due_time_moves_the_reminders_with_it_unless_asked_not_to(tmp_path):
    """#10 decision 1: an edit that moves the deadline offers to move the reminders too."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        moved_id = await an_item(admin, {**TASK, "due_at": DUE_AT, "fields": {"progress": "inbox", "reminders": [R1]}})
        kept_id = await an_item(admin, {**TASK, "due_at": DUE_AT, "fields": {"progress": "inbox", "reminders": [R1]}})
        page, _ = await edited(client, moved_id, **{"edit.due_at": "2027-03-17T23:59"})
        kept_page = await client.get(f"/items/{kept_id}/edit")
        form = {key: value for key, value in drawn(kept_page.text, f"/items/{kept_id}/edit").items() if key != "move_reminders"}
        await client.post(f"/items/{kept_id}/edit", data={**form, "edit.due_at": "2027-03-14T23:59"}, headers=ORIGIN)
        moved, kept = await row(admin, Entity.ITEM, moved_id), await row(admin, Entity.ITEM, kept_id)
        warned = await client.get(f"/items/{kept_id}")

    assert '<input type="checkbox" name="move_reminders" checked>' in page.text
    assert (moved["due_at"], moved["fields"]["reminders"]) == ("2027-03-17T14:59:00.000Z", ["2027-03-16T23:00:00.000Z"])
    assert (kept["due_at"], kept["fields"]["reminders"]) == ("2027-03-14T14:59:00.000Z", [R1])
    assert "after the due time" in warned.text


async def test_an_item_goes_to_the_trash_and_back_from_its_page_and_is_not_edited_there(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        page = await client.get(f"/items/{item_id}")
        _, deleted = await sent(client, f"/items/{item_id}", f"/items/{item_id}/delete")
        trashed = await row(admin, Entity.ITEM, item_id)
        edit_page = await client.get(f"/items/{item_id}/edit")
        _, restored = await sent(client, f"/items/{item_id}", f"/items/{item_id}/restore")
        back = await row(admin, Entity.ITEM, item_id)

    assert f'action="/items/{item_id}/restore"' not in page.text
    assert deleted.status_code == 303 and "deleted_at" in trashed
    assert edit_page.status_code == 409 and f'action="/items/{item_id}/edit"' not in edit_page.text
    assert restored.status_code == 303 and "deleted_at" not in back


async def test_an_accept_with_a_time_seoul_skipped_says_what_it_was_taken_as(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, TASK)

        _, answer = await suggestion_sent(client, suggestion, **{"edit.due_at": "1987-05-10T02:30"})
        [item] = await items(admin)

    assert item["due_at"] == "1987-05-09T17:30:00.000Z"
    assert answer.status_code == 200 and "1987-05-10 03:30" in answer.text and f'href="/items/{item["id"]}"' in answer.text


EVENT_PROPOSAL = {"kind": "event", "title": "Career fair", "starts_at": "2027-04-02T01:00:00.000Z",
                  "fields": {"category": "career", "place_text": "Gym"}}


async def another_kind(admin, client, tmp_path, kind, **typed):
    """An event Suggestion with evidence in an imported PDF, made as an Item of kind from its form."""
    capture_id, attachment, artifact_id = await grounds(admin, tmp_path)
    suggestion = await proposed(admin, artifact_id, EVENT_PROPOSAL, [page_at(attachment["blob_sha256"])])
    offered = await client.get(f"/suggestions/{suggestion['id']}")
    page, answer = await sent(client, f"/items/new?kind={kind}&suggestion={suggestion['id']}", "/items", **typed)
    return capture_id, attachment["blob_sha256"], suggestion, offered, page, answer


async def test_a_suggestion_made_as_another_kind_keeps_its_evidence_and_is_dismissed_after(tmp_path):
    """#9 decision 4 and #10 decision 9: the Item and an evidence Relation to each anchor first, then the dismiss."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, sha, suggestion, offered, page, answer = await another_kind(admin, client, tmp_path, "task", **{"edit.fields.progress": "planned"})
        [item] = await items(admin)
        relation = await row(admin, Entity.RELATION, f"item:{item['id']}|evidence|blob:{sha}")
        state = (await row(admin, Entity.SUGGESTION, suggestion["id"]))["state"]
        inbox = await client.get("/inbox?show=captures")

    assert 'action="/items/new"' in offered.text and f'name="suggestion" value="{suggestion["id"]}"' in offered.text
    assert 'value="Career fair"' in page.text and 'name="repeat.' not in page.text
    assert answer.status_code == 303 and answer.headers["location"] == f"/items/{item['id']}"
    assert (item["kind"], item["title"], item["starts_at"], item["fields"]) == ("task", "Career fair", EVENT_PROPOSAL["starts_at"], {"progress": "planned"})
    assert relation == {"id": f"item:{item['id']}|evidence|blob:{sha}", "from": f"item:{item['id']}", "type": "evidence", "to": f"blob:{sha}",
                        **{key: relation[key] for key in relation if key not in ("id", "from", "type", "to")}}
    assert "locators" not in relation
    assert state == "dismissed"
    assert f'id="capture-{capture_id}"' not in inbox.text


async def test_an_item_the_contract_refuses_is_not_sent_and_the_suggestion_stays_open(tmp_path):
    """A task needs its progress: could_be_created says so before anything is sent."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, attachment, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, EVENT_PROPOSAL, [page_at(attachment["blob_sha256"])])
        before = await counts(admin)
        _, answer = await sent(client, f"/items/new?kind=task&suggestion={suggestion['id']}", "/items")
        after = await counts(admin)

    assert answer.status_code == 400 and "progress" in answer.text
    assert after == before


async def test_a_create_the_applier_refuses_sends_no_dismiss(tmp_path):
    """#10 decision 9: in one batch the dismiss would be applied though the create was refused (E12)."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, attachment, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, EVENT_PROPOSAL, [page_at(attachment["blob_sha256"])])
        page = await client.get(f"/items/new?kind=task&suggestion={suggestion['id']}")
        form = drawn(page.text, "/items")
        taken = item_form.derived(form["seed"], "item", 0)
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": taken, "data": TASK}],
                              admin.core.hub_device)

        answer = await client.post("/items", data={**form, "edit.fields.progress": "planned"}, headers=ORIGIN)
        dismissed = await admin.core.db.read(lambda snap: mutations.first_result(snap, item_form.derived(form["seed"], "dismiss", 0)))
        state = (await row(admin, Entity.SUGGESTION, suggestion["id"]))["state"]

    assert answer.status_code == 409 and "id_reuse" in answer.text
    assert dismissed is None and state == "open"


async def test_a_suggestion_decided_already_is_not_made_as_another_kind(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, attachment, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, EVENT_PROPOSAL, [page_at(attachment["blob_sha256"])])
        page = await client.get(f"/items/new?kind=task&suggestion={suggestion['id']}")
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.dismiss", "suggestion_id": suggestion["id"]}],
                              admin.core.hub_device)

        answer = await client.post("/items", data={**drawn(page.text, "/items"), "edit.fields.progress": "planned"}, headers=ORIGIN)
        listed = await items(admin)

    assert answer.status_code == 409 and listed == []


async def extraction_of(admin, sha, blocks):
    """The extraction of the Blob sha, one block per (page, text)."""
    body = {"v": 1, "blocks": [{"id": f"b{index}", "block_type": "paragraph", "text": text, "refs": [page_at(sha, page)]}
                               for index, (page, text) in enumerate(blocks)]}
    content = (await admin.core.blobs.put_bytes(json.dumps(body, ensure_ascii=False).encode())).sha256
    job = await admin.core.db.write(lambda tx: jobs.enqueue(tx, JobSpec("extract.text", f"blob:{sha}", (sha,), {"n": new_id()}), Pipeline("text-1")))
    await admin.core.db.write(lambda tx: artifacts.record(tx, job, "extraction", content))


async def test_the_item_page_quotes_the_block_each_locator_of_its_evidence_names(tmp_path):
    """#10 decision 7: the extraction block whose refs hold the Locator; without one, where it points and the file."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, attachment, artifact_id = await grounds(admin, tmp_path)
        sha = attachment["blob_sha256"]
        await extraction_of(admin, sha, [(2, "장학금 신청: 3월 16일까지 <b>학과 사무실</b>"), (3, "Unrelated page")])
        suggestion = await proposed(admin, artifact_id, TASK, [page_at(sha, 2), page_at(sha, 5)])
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.accept", "suggestion_id": suggestion["id"]}],
                              admin.core.hub_device)
        item_id = (await row(admin, Entity.SUGGESTION, suggestion["id"]))["created_item_id"]

        page = await client.get(f"/items/{item_id}")

    assert "<blockquote>장학금 신청: 3월 16일까지 &lt;b&gt;학과 사무실&lt;/b&gt;</blockquote>" in page.text
    assert "Unrelated page" not in page.text
    assert "p.5" in page.text and f'href="/attachments/{attachment["id"]}/original"' in page.text


async def test_an_edit_with_a_time_seoul_skipped_says_what_it_was_taken_as(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {**TASK, "due_at": DUE_AT})
        _, answer = await edited(client, item_id, **{"edit.due_at": "1987-05-10T02:30"})
        item = await row(admin, Entity.ITEM, item_id)

    assert item["due_at"] == "1987-05-09T17:30:00.000Z"
    assert answer.status_code == 200 and "1987-05-10 02:30 does not exist in Asia/Seoul" in answer.text


async def test_a_repeat_over_the_whole_calendar_is_refused_without_being_expanded(tmp_path, monkeypatch):
    """PR1 review: expanding 0001-01-01..9999-12-31 weekly takes seconds; its days are counted instead."""
    called = []
    monkeypatch.setattr(item_form, "expand_time_rule", lambda rule: called.append(rule) or [])
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, answer = await made(client, "event", **{"edit.title": "Forever", **repeat([1], "19:00", "21:00", "0001-01-01", "9999-12-31")})

    assert answer.status_code == 400 and "200" in answer.text
    assert called == []


async def test_a_repeat_form_sent_twice_makes_its_items_once(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        page, first = await made(client, "event", **{"edit.title": "Study group", **repeat([1, 3], "19:00", "21:00", "2027-03-01", "2027-03-15")})
        again = await client.post("/items", data={**drawn(page.text, "/items"), "edit.title": "Study group",
                                                  **repeat([1, 3], "19:00", "21:00", "2027-03-01", "2027-03-15")}, headers=ORIGIN)
        listed = await items(admin)

    assert first.status_code == 200 and again.status_code == 200 and "sent before" in again.text
    assert len(listed) == 5


async def test_a_create_sent_before_without_its_dismiss_dismisses_on_the_resend(tmp_path):
    """#10 decision 9: a create applied before, by a send that stopped there, is followed by the dismiss."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, attachment, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, EVENT_PROPOSAL, [page_at(attachment["blob_sha256"])])
        page = await client.get(f"/items/new?kind=task&suggestion={suggestion['id']}")
        form = drawn(page.text, "/items")
        seed = form["seed"]
        data = {"kind": "task", "title": EVENT_PROPOSAL["title"], "starts_at": EVENT_PROPOSAL["starts_at"], "fields": {"progress": "planned"}}
        await mutations.apply(admin.core.db, [{"mutation_id": item_form.derived(seed, "mutation", 0), "op": "create", "entity": "item",
                                               "id": item_form.derived(seed, "item", 0), "data": data}], admin.core.hub_device)
        await client.post("/items", data={**form, "edit.fields.progress": "planned"}, headers=ORIGIN)
        state = (await row(admin, Entity.SUGGESTION, suggestion["id"]))["state"]
        relation = await row(admin, Entity.RELATION, f"item:{item_form.derived(seed, 'item', 0)}|evidence|blob:{attachment['blob_sha256']}")

    assert state == "dismissed"
    assert relation is not None


async def test_a_prefilled_value_can_be_dropped_from_the_new_item_form(tmp_path):
    """Orchestrator decision 2026-12-05: on a new Item form an emptied field is not written; what it shows is what is made."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, attachment, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, EVENT_PROPOSAL, [page_at(attachment["blob_sha256"])])
        await sent(client, f"/items/new?kind=task&suggestion={suggestion['id']}", "/items",
                   **{"edit.fields.progress": "planned", "edit.starts_at": ""})
        [item] = await items(admin)

    assert "starts_at" not in item


async def test_a_reminders_conflict_from_the_edit_form_is_shown_in_seoul(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {**TASK, "due_at": DUE_AT, "fields": {"progress": "inbox", "reminders": [R1]}})
        page = await client.get(f"/items/{item_id}/edit")
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "patch", "entity": "item", "id": item_id, "set": {
            "fields.reminders": {"from": [R1], "to": [R2]}}}], admin.core.hub_device)
        await client.post(f"/items/{item_id}/edit", data={**drawn(page.text, f"/items/{item_id}/edit"),
                                                          "edit.due_at": "2027-03-17T23:59"}, headers=ORIGIN)
        record = re.search(r'href="/conflicts/([^"]+)"', (await client.get("/conflicts")).text).group(1)
        shown = await client.get(f"/conflicts/{record}")

    seen = re.sub(r"<input[^>]*>", "", shown.text)
    assert in_seoul(R2) in seen and R2 not in seen, "the hidden from and to carry the stored instants; what is shown is in Seoul"


ALL_DAY_DUE = {"date": "2027-03-16", "tz": "Asia/Seoul"}


async def test_moving_an_all_day_due_date_moves_the_reminders_as_many_days_in_seoul(tmp_path):
    """Orchestrator decision 2026-12-05: #10 decision 1 for a local_date due, by Asia/Seoul's wall clock."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {**TASK, "all_day": True, "due_at": ALL_DAY_DUE, "fields": {"progress": "inbox", "reminders": [R1]}})
        page, answer = await edited(client, item_id, **{"edit.due_at": "2027-03-18"})
        item = await row(admin, Entity.ITEM, item_id)

    assert '<input type="checkbox" name="move_reminders" checked>' in page.text
    assert answer.status_code == 303
    assert (item["due_at"], item["fields"]["reminders"]) == ({"date": "2027-03-18", "tz": "Asia/Seoul"}, ["2027-03-17T23:00:00.000Z"])


@pytest.mark.parametrize(("reminder", "late"), [("2027-03-16T14:59:00.000Z", False), ("2027-03-16T15:00:00.000Z", True)],
                         ids=["23:59-that-day", "00:00-the-next-day"])
async def test_a_reminder_from_the_day_after_an_all_day_due_date_is_warned_of(tmp_path, reminder, late):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {**TASK, "all_day": True, "due_at": ALL_DAY_DUE, "fields": {"progress": "inbox", "reminders": [reminder]}})
        page = await client.get(f"/items/{item_id}")

    assert ("after the due time" in page.text) is late


async def test_reminders_a_due_change_cannot_move_are_left_and_said_so(tmp_path):
    """Made all day, a timed due has no number of days to move by."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {**TASK, "due_at": DUE_AT, "fields": {"progress": "inbox", "reminders": [R1]}})
        _, answer = await edited(client, item_id, "?all_day=1", **{"edit.due_at": "2027-03-18"})
        item = await row(admin, Entity.ITEM, item_id)

    assert item["due_at"] == {"date": "2027-03-18", "tz": "Asia/Seoul"} and item["fields"]["reminders"] == [R1]
    assert answer.status_code == 200 and "reminders were not moved" in answer.text


async def test_an_item_made_of_a_suggestion_by_a_send_stopped_before_the_dismiss_is_the_one_the_resend_opens(tmp_path, monkeypatch):
    """The resend finds the Item the first send made from the form's seed alone."""
    apply_as_hub = item_admin.apply_as_hub

    async def stopping(admin, batch):
        if batch[0]["op"] == "suggestion.dismiss":
            raise ConnectionResetError("the Hub stopped")
        return await apply_as_hub(admin, batch)

    async with hub(tmp_path, raise_app_exceptions=False) as (client, admin):
        await log_in(client)
        _, attachment, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, EVENT_PROPOSAL, [page_at(attachment["blob_sha256"])])
        page = await client.get(f"/items/new?kind=task&suggestion={suggestion['id']}")
        form = {**drawn(page.text, "/items"), "edit.fields.progress": "planned"}
        monkeypatch.setattr(item_admin, "apply_as_hub", stopping)
        stopped = await client.post("/items", data=form, headers=ORIGIN)
        monkeypatch.setattr(item_admin, "apply_as_hub", apply_as_hub)
        again = await client.post("/items", data=form, headers=ORIGIN)
        [item] = await items(admin)
        state = (await row(admin, Entity.SUGGESTION, suggestion["id"]))["state"]

    assert stopped.status_code == 500
    assert (again.status_code, again.headers["location"], state) == (303, f"/items/{item['id']}", "dismissed")


async def test_a_repeat_form_sent_again_after_its_results_are_forgotten_makes_no_more_items(tmp_path):
    """D18: past RESULT_RETENTION a create is judged again against its first payload, which only the same Item id finds."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        fields = {"edit.title": "Study group", **repeat([1, 3], "19:00", "21:00", "2027-03-01", "2027-03-15")}
        page, _ = await made(client, "event", **fields)
        await mutations.forget_old_results(admin.core.db, datetime.now(UTC) + mutations.RESULT_RETENTION + timedelta(days=1))
        await client.post("/items", data={**drawn(page.text, "/items"), **fields}, headers=ORIGIN)
        listed = await items(admin)

    assert len(listed) == 5


LATE_VECTORS = discover_late_vectors(contract_root())
MOVED_VECTORS = discover_moved_vectors(contract_root())


@pytest.mark.parametrize("vector", LATE_VECTORS, ids=[f"reminders/late/{vector.name}" for vector in LATE_VECTORS])
def test_the_late_reminders_of_the_contract_vector(vector):
    """#117 decision 2: the reminders a client warns of are the ones the Item form warns of."""
    case = json.loads(vector.path.read_text(encoding="utf-8"))

    assert item_form.late_reminders({"due_at": case["due_at"], "fields": {"reminders": case["reminders"]}}) == case["late"]


@pytest.mark.parametrize("vector", MOVED_VECTORS, ids=[f"reminders/moved/{vector.name}" for vector in MOVED_VECTORS])
def test_the_moved_reminders_of_the_contract_vector(vector):
    """#117 decision 2: the reminders a client proposes with a moved due time are the ones the Item form proposes."""
    case = json.loads(vector.path.read_text(encoding="utf-8"))

    assert item_form.moved_with(case["reminders"], case["from"], case["to"]) == case["moved"]


async def test_reminders_a_due_move_makes_one_instant_are_saved_once_and_said_so(tmp_path):
    """#117 PR1 F2: the move keeps the first of two reminders it puts at one instant, so the patch is a valid reminders array."""
    folded = ["1987-10-10T16:30:00.000Z", "1987-10-10T17:30:00.000Z"]
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {**TASK, "all_day": True, "due_at": ALL_DAY_DUE, "fields": {"progress": "inbox", "reminders": folded}})
        _, answer = await edited(client, item_id, **{"edit.due_at": "2027-03-17"})
        item = await row(admin, Entity.ITEM, item_id)

    assert item["due_at"] == {"date": "2027-03-17", "tz": "Asia/Seoul"}
    assert item["fields"]["reminders"] == ["1987-10-11T17:30:00.000Z"]
    assert answer.status_code == 200 and "two the move put at the same time were kept as one" in answer.text
