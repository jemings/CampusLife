"""The local UI's planner (#10 PR4): a week, a month or a list of dated Items, the coming deadlines and reminders, and
the trash."""

import json
import re
import time
from datetime import UTC, datetime

import pytest
from test_admin import ORIGIN, Clock, hub, log_in
from test_review_admin import TASK, an_item, drawn, row

from campuslife_contracts import contract_root
from campuslife_contracts.review_vectors import discover_done_vectors
from campuslife_hub import mutations, planner_admin
from campuslife_hub.item_form import new_id
from campuslife_hub.store import Entity

NOW = datetime(2027, 3, 15, 0, 30, tzinfo=UTC)
"""Monday 2027-03-15 09:30 in Asia/Seoul."""

EVENT = {"kind": "event", "title": "Club fair", "fields": {"category": "club"}}


def at(now=NOW):
    clock = Clock()
    clock.now = now
    return clock


def day(page, iso):
    """The part of a planner page under one local date, or None when the page does not show that date."""
    found = re.search(rf'<section class="day" id="d{iso}">(.*?)</section>', page.text, re.S)
    return None if found is None else found.group(1)


def part(page, name):
    found = re.search(rf'<section id="{name}">(.*?)</section>', page.text, re.S)
    return None if found is None else found.group(1)


async def planner(tmp_path, made, path, now=NOW):
    async with hub(tmp_path, clock=at(now)) as (client, admin):
        await log_in(client)
        ids = [await an_item(admin, data) for data in made]
        return await client.get(path), ids


async def test_every_page_links_to_the_planner(tmp_path):
    shown, _ = await planner(tmp_path, [], "/inbox")

    assert '<a href="/planner">Planner</a>' in shown.text


async def test_the_planner_opens_on_this_week_in_seoul(tmp_path):
    shown, _ = await planner(tmp_path, [{**EVENT, "starts_at": "2027-03-17T10:00:00.000Z", "ends_at": "2027-03-17T12:00:00.000Z"},
                                        {**EVENT, "title": "Next week", "starts_at": "2027-03-22T01:00:00.000Z"}], "/planner")

    assert shown.status_code == 200
    assert [iso for iso in re.findall(r'id="d(\d{4}-\d\d-\d\d)"', shown.text)] == [f"2027-03-{n}" for n in range(15, 22)]
    assert "Club fair" in day(shown, "2027-03-17") and "19:00–21:00" in day(shown, "2027-03-17")
    assert "Next week" not in shown.text.split('id="upcoming"')[0]


async def test_a_week_is_the_monday_to_sunday_holding_the_date_with_links_to_its_neighbours(tmp_path):
    shown, _ = await planner(tmp_path, [], "/planner?view=week&date=2027-03-18")

    assert day(shown, "2027-03-15") is not None and day(shown, "2027-03-21") is not None and day(shown, "2027-03-22") is None
    assert 'href="/planner?view=week&amp;date=2027-03-08"' in shown.text and 'href="/planner?view=week&amp;date=2027-03-22"' in shown.text


@pytest.mark.parametrize(("due", "on"), [("2027-03-16T14:59:59.999Z", "2027-03-16"), ("2027-03-16T15:00:00.000Z", "2027-03-17")],
                         ids=["23:59:59.999", "00:00"])
async def test_a_due_time_falls_on_its_day_in_seoul(tmp_path, due, on):
    shown, _ = await planner(tmp_path, [{**TASK, "due_at": due}], "/planner")

    assert "Read chapter 3" in day(shown, on)
    assert sum("Read chapter 3" in (day(shown, f"2027-03-{n}") or "") for n in range(15, 22)) == 1


async def test_an_all_day_date_of_another_zone_falls_on_that_date(tmp_path):
    shown, _ = await planner(tmp_path, [{**EVENT, "all_day": True, "starts_at": {"date": "2027-03-17", "tz": "America/New_York"}}], "/planner")

    assert "Club fair" in day(shown, "2027-03-17") and "all day" in day(shown, "2027-03-17")


async def test_a_month_shows_its_days_and_an_event_over_several_only_on_them(tmp_path):
    shown, _ = await planner(tmp_path, [{**EVENT, "all_day": True, "starts_at": {"date": "2027-03-30", "tz": "Asia/Seoul"},
                                         "ends_at": {"date": "2027-04-02", "tz": "Asia/Seoul"}}], "/planner?view=month&date=2027-03-09")

    assert [iso for iso in re.findall(r'id="d(\d{4}-\d\d-\d\d)"', shown.text)] == [f"2027-03-{n:02d}" for n in range(1, 32)]
    assert "Club fair" in day(shown, "2027-03-30") and "Club fair" in day(shown, "2027-03-31")
    assert 'href="/planner?view=month&amp;date=2027-02-01"' in shown.text and 'href="/planner?view=month&amp;date=2027-04-01"' in shown.text


async def test_a_course_timetable_puts_its_classes_on_the_week(tmp_path):
    slot = {"weekdays": [1, 3], "start": "09:00", "end": "10:15", "tz": "Asia/Seoul", "from_date": "2027-03-02", "until_date": "2027-06-15"}
    shown, _ = await planner(tmp_path, [{"kind": "course", "title": "Data structures", "fields": {"schedule_slots": [slot]}}], "/planner")

    assert ["Data structures" in (day(shown, f"2027-03-{n}") or "") for n in range(15, 22)] == [True, False, True, False, False, False, False]
    assert "09:00–10:15" in day(shown, "2027-03-15")


async def test_a_list_shows_the_days_that_hold_something_from_one_date_to_another(tmp_path):
    shown, _ = await planner(tmp_path, [{**EVENT, "starts_at": "2027-03-20T01:00:00.000Z"}, {**TASK, "due_at": "2027-04-20T01:00:00.000Z"}],
                             "/planner?view=list&from=2027-03-15&to=2027-03-31")

    assert re.findall(r'id="d(\d{4}-\d\d-\d\d)"', shown.text) == ["2027-03-20"]
    assert "Read chapter 3" not in shown.text.split('id="upcoming"')[0]


async def test_a_list_opens_on_the_next_four_weeks(tmp_path):
    shown, _ = await planner(tmp_path, [{**EVENT, "starts_at": "2027-04-11T01:00:00.000Z"}, {**EVENT, "title": "Later", "starts_at": "2027-04-12T01:00:00.000Z"}],
                             "/planner?view=list")

    assert re.findall(r'id="d(\d{4}-\d\d-\d\d)"', shown.text) == ["2027-04-11"]


@pytest.mark.parametrize("query", [
    "view=list&from=2027-03-15&to=2028-03-15", "view=list&from=2027-03-15&to=2027-03-14", "view=list&from=2027-02-30&to=2027-03-14",
    "view=week&date=someday", "view=year",
], ids=["over-366-days", "backwards", "no-such-date", "not-a-date", "no-such-view"])
async def test_a_planner_it_cannot_draw_is_refused(tmp_path, query):
    shown, _ = await planner(tmp_path, [], f"/planner?{query}")

    assert shown.status_code == 400


@pytest.mark.parametrize(("path", "first", "missing"), [
    ("/planner?view=week&date=9999-12-31", "9999-12-27", 'date=10000'),
    ("/planner?view=week&date=0001-01-01", "0001-01-01", 'date=0000'),
    ("/planner?view=month&date=9999-12-31", "9999-12-01", 'date=10000'),
], ids=["last-week", "first-week", "last-month"])
async def test_the_ends_of_the_calendar_are_drawn_without_a_link_past_them(tmp_path, path, first, missing):
    shown, _ = await planner(tmp_path, [], path)

    assert shown.status_code == 200 and day(shown, first) is not None and missing not in shown.text


async def test_the_coming_deadlines_are_those_of_the_next_14_days_from_now(tmp_path):
    shown, _ = await planner(tmp_path, [
        {**TASK, "title": "Past an hour ago", "due_at": "2027-03-14T23:30:00.000Z"},
        {**TASK, "title": "Later today", "due_at": "2027-03-15T05:00:00.000Z"},
        {**TASK, "title": "All day today", "all_day": True, "due_at": {"date": "2027-03-15", "tz": "Asia/Seoul"}},
        {**TASK, "title": "Last of the 14 days", "due_at": "2027-03-28T14:59:00.000Z"},
        {**TASK, "title": "The 15th day", "due_at": "2027-03-28T15:00:00.000Z"},
        {**TASK, "title": "Done already", "due_at": "2027-03-16T05:00:00.000Z", "fields": {"progress": "completed"}},
        {"kind": "opportunity", "title": "Internship", "due_at": "2027-03-20T05:00:00.000Z", "fields": {}},
    ], "/planner?view=month&date=2026-01-01")
    upcoming = part(shown, "upcoming")

    assert [title in upcoming for title in ("Past an hour ago", "Later today", "All day today", "Last of the 14 days", "The 15th day",
                                            "Done already", "Internship")] == [False, True, True, True, False, False, True]
    assert upcoming.index("All day today") < upcoming.index("Later today") < upcoming.index("Internship") < upcoming.index("Last of the 14")
    assert "2027-03-15 14:00" in upcoming


async def test_the_coming_reminders_of_any_kind_are_shown_in_seoul(tmp_path):
    shown, _ = await planner(tmp_path, [
        {**TASK, "title": "Essay", "fields": {"progress": "planned", "reminders": ["2027-03-14T23:00:00.000Z", "2027-03-16T00:00:00.000Z"]}},
        {**EVENT, "starts_at": "2027-04-20T01:00:00.000Z", "fields": {"category": "club", "reminders": ["2027-03-20T09:00:00.000Z"]}},
        {**TASK, "title": "Far off", "fields": {"progress": "planned", "reminders": ["2027-04-20T00:00:00.000Z"]}},
    ], "/planner")
    reminders = part(shown, "reminders")

    assert "2027-03-16 09:00" in reminders and "2027-03-15 08:00" not in reminders
    assert "Club fair" in reminders and "2027-03-20 18:00" in reminders and "Far off" not in reminders
    assert reminders.index("Essay") < reminders.index("Club fair")
    assert "synced" in reminders


async def test_an_item_in_the_trash_is_off_the_planner_and_on_its_trash(tmp_path):
    async with hub(tmp_path, clock=at()) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {**TASK, "title": "Thrown away", "due_at": "2027-03-16T05:00:00.000Z"})
        kept = await an_item(admin, {**TASK, "title": "Kept", "due_at": "2027-03-16T05:00:00.000Z"})
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "patch", "entity": "item", "id": item_id, "set": {
            "fields.reminders": {"from": None, "to": ["2027-03-16T01:00:00.000Z"]}}}], admin.core.hub_device)
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "delete", "entity": "item", "id": item_id}], admin.core.hub_device)
        week = await client.get("/planner")
        trash = await client.get("/planner?trash=1")
        restored = await client.post(f"/items/{item_id}/restore", data=drawn(trash.text, f"/items/{item_id}/restore"), headers=ORIGIN)
        item = await row(admin, Entity.ITEM, item_id)

    assert "Thrown away" not in week.text and "Kept" in week.text
    assert trash.status_code == 200 and "Thrown away" in trash.text and "Kept" not in trash.text and kept not in trash.text
    assert restored.status_code == 303 and "deleted_at" not in item and item["fields"]["reminders"] == ["2027-03-16T01:00:00.000Z"]


async def test_the_other_views_open_on_the_week_shown(tmp_path):
    shown, _ = await planner(tmp_path, [], "/planner?view=week&date=2027-03-18")

    assert 'href="/planner?view=month&amp;date=2027-03-15"' in shown.text and 'href="/planner?view=list&amp;from=2027-03-15"' in shown.text


async def test_a_list_shows_an_event_over_several_days_only_on_its_days_in_the_range(tmp_path):
    shown, _ = await planner(tmp_path, [{**EVENT, "all_day": True, "starts_at": {"date": "2027-03-30", "tz": "Asia/Seoul"},
                                         "ends_at": {"date": "2027-04-02", "tz": "Asia/Seoul"}},
                                        {**EVENT, "title": "Without an end", "starts_at": "2027-03-31T01:00:00.000Z", "ends_at": "9999-12-31T23:59:59.999Z"}],
                             "/planner?view=list&from=2027-03-15&to=2027-03-31")

    assert re.findall(r'id="d(\d{4}-\d\d-\d\d)"', shown.text) == ["2027-03-30", "2027-03-31"]
    assert "10:00–…" in day(shown, "2027-03-31")


async def test_a_list_shows_an_event_begun_before_its_range_only_from_its_first_day(tmp_path):
    shown, _ = await planner(tmp_path, [{**EVENT, "all_day": True, "starts_at": {"date": "2027-03-30", "tz": "Asia/Seoul"},
                                         "ends_at": {"date": "2027-04-02", "tz": "Asia/Seoul"}},
                                        {**EVENT, "title": "Since ever", "starts_at": "0001-01-01T00:00:00.000Z", "ends_at": "2027-04-01T01:00:00.000Z"}],
                             "/planner?view=list&from=2027-04-01&to=2027-04-30")

    assert re.findall(r'id="d(\d{4}-\d\d-\d\d)"', shown.text) == ["2027-04-01", "2027-04-02"]
    assert "…–10:00" in day(shown, "2027-04-01")


async def test_the_coming_deadlines_and_reminders_leave_out_completed_and_cancelled_items(tmp_path):
    shown, _ = await planner(tmp_path, [
        {**TASK, "title": "Finished", "due_at": "2027-03-16T05:00:00.000Z", "fields": {"progress": "completed", "reminders": ["2027-03-16T00:00:00.000Z"]}},
        {**TASK, "title": "Dropped", "due_at": "2027-03-16T05:00:00.000Z", "fields": {"progress": "cancelled", "reminders": ["2027-03-16T00:00:00.000Z"]}},
        {**TASK, "title": "Going", "due_at": "2027-03-16T05:00:00.000Z", "fields": {"progress": "planned", "reminders": ["2027-03-16T00:00:00.000Z"]}},
    ], "/planner")

    for name in ("upcoming", "reminders"):
        assert "Going" in part(shown, name) and "Finished" not in part(shown, name) and "Dropped" not in part(shown, name)


async def test_the_coming_deadlines_hold_only_what_is_due(tmp_path):
    shown, _ = await planner(tmp_path, [{**EVENT, "title": "Exam day", "starts_at": "2027-03-16T01:00:00.000Z"}], "/planner")

    assert "Exam day" not in part(shown, "upcoming")


async def test_the_coming_reminders_are_in_time_order_whatever_order_the_items_were_made_in(tmp_path):
    shown, _ = await planner(tmp_path, [
        {**TASK, "title": "Made first", "fields": {"progress": "planned", "reminders": ["2027-03-20T00:00:00.000Z"]}},
        {**TASK, "title": "Made second", "fields": {"progress": "planned", "reminders": ["2027-03-16T00:00:00.000Z"]}},
    ], "/planner")
    reminders = part(shown, "reminders")

    assert reminders.index("Made second") < reminders.index("Made first")


async def test_a_month_starting_on_a_sunday_puts_its_first_day_under_sunday(tmp_path):
    shown, _ = await planner(tmp_path, [], "/planner?view=month&date=2026-11-10")
    table = shown.text.split('<table class="calendar">', 1)[1]
    head, first_week = re.findall(r"<tr>(.*?)</tr>", table, re.S)[:2]

    assert re.findall(r"<th>(\w+)</th>", head) == ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"]
    assert first_week.split("<td><section")[0].count("<td></td>") == 6 and 'id="d2026-11-01"' in first_week


async def test_the_first_month_of_the_calendar_is_drawn_without_a_link_before_it(tmp_path):
    shown, _ = await planner(tmp_path, [], "/planner?view=month&date=0001-01-15")

    assert shown.status_code == 200 and 'id="d0001-01-01"' in shown.text and "date=0000" not in shown.text


async def test_the_other_views_open_on_the_week_shown_not_on_today(tmp_path):
    shown, _ = await planner(tmp_path, [], "/planner?view=week&date=2027-04-08")

    assert 'href="/planner?view=month&amp;date=2027-04-05"' in shown.text and 'href="/planner?view=list&amp;from=2027-04-05"' in shown.text


async def test_the_trash_lists_the_items_deleted_last_first(tmp_path):
    async with hub(tmp_path, clock=at()) as (client, admin):
        await log_in(client)
        ids = [await an_item(admin, {**TASK, "title": f"Deleted {n}"}) for n in range(3)]
        for item_id in ids:
            await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "delete", "entity": "item", "id": item_id}], admin.core.hub_device)
            time.sleep(0.005)
        trash = await client.get("/planner?trash=1")

    assert trash.text.index("Deleted 2") < trash.text.index("Deleted 1") < trash.text.index("Deleted 0")


async def test_a_trash_query_other_than_1_is_the_planner(tmp_path):
    shown, _ = await planner(tmp_path, [{**TASK, "title": "Kept", "due_at": "2027-03-16T05:00:00.000Z"}], "/planner?trash=0")

    assert shown.status_code == 200 and "Kept" in day(shown, "2027-03-16") and "<strong>Trash</strong>" not in shown.text


async def test_a_time_ending_at_00_00_in_seoul_is_not_on_the_day_it_ends(tmp_path):
    """Orchestrator decision 2026-12-05: an end at 00:00 in Asia/Seoul after the start ends the day before."""
    shown, _ = await planner(tmp_path, [{**EVENT, "starts_at": "2027-03-16T13:00:00.000Z", "ends_at": "2027-03-16T15:00:00.000Z"}], "/planner")

    assert "Club fair" in day(shown, "2027-03-16") and "22:00–00:00" in day(shown, "2027-03-16")
    assert "Club fair" not in day(shown, "2027-03-17")


def test_done_is_the_contract_vector():
    """#117 decision 1: the done progress the planner leaves out is the one the clients' reminder paths leave out."""
    (vector,) = discover_done_vectors(contract_root())

    assert planner_admin.DONE == frozenset(json.loads(vector.path.read_text(encoding="utf-8"))["progress"])
