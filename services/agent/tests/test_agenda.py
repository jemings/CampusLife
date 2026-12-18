"""The agenda: what a range of local dates holds, read from a database snapshot (#10 decision 11).

Every value here is synthetic.
"""

import json
from datetime import date

import pytest

from test_capture_commit import apply, device, new_id

from campuslife_contracts import contract_root
from campuslife_contracts.review_vectors import discover_entries_vectors
from campuslife_hub import agenda, store
from campuslife_hub.agenda import DateRange, Entry, Role
from campuslife_hub.store import Entity, EntityRef

__all__ = ["device"]


def seoul_day(day, tz="Asia/Seoul"):
    return {"date": day, "tz": tz}


def item(kind, title, fields=None, **columns):
    item_id = new_id()
    data = {"kind": kind, "title": title, "fields": fields or {}, **columns}
    return item_id, {"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id, "data": data}


async def made(db, device, *created):
    results = await apply(db, device, *(mutation for _, mutation in created))
    assert all(result["result"] == "applied" for result in results), results
    return [item_id for item_id, _ in created]


async def entries(db, first, last=None):
    return await db.read(lambda snap: agenda.entries(snap, DateRange(first, last or first)))


def seen(found):
    """(item id, role, start, end, all_day) of each entry, in the agenda's order."""
    return [(entry.item["id"], entry.role, entry.start, entry.end, entry.all_day) for entry in found]


async def test_an_instant_falls_on_its_day_in_seoul_and_15_00_utc_is_the_next_day(db, device):
    before, after = await made(db, device, item("task", "자정 전", {"progress": "inbox"}, due_at="2026-04-01T14:59:59.999Z"),
                               item("task", "자정", {"progress": "inbox"}, due_at="2026-04-01T15:00:00.000Z"))

    assert seen(await entries(db, date(2026, 4, 1))) == [(before, Role.DUE, "2026-04-01T14:59:59.999Z", None, False)]
    assert seen(await entries(db, date(2026, 4, 2))) == [(after, Role.DUE, "2026-04-01T15:00:00.000Z", None, False)]


async def test_a_local_date_falls_on_its_own_date_whatever_its_zone(db, device):
    [due] = await made(db, device, item("assignment", "뉴욕 마감", {"course_id": new_id()}, all_day=True,
                                        due_at=seoul_day("2026-03-16", "America/New_York")))

    assert seen(await entries(db, date(2026, 3, 16))) == [(due, Role.DUE, date(2026, 3, 16), None, True)]
    assert await entries(db, date(2026, 3, 15)) == [] and await entries(db, date(2026, 3, 17)) == []


async def test_an_all_day_event_over_several_days_is_on_each_of_them_its_last_day_included(db, device):
    [festival] = await made(db, device, item("event", "대동제", all_day=True, starts_at=seoul_day("2026-05-20"), ends_at=seoul_day("2026-05-22")))
    whole = (festival, Role.HAPPENS, date(2026, 5, 20), date(2026, 5, 22), True)

    for day in (20, 21, 22):
        assert seen(await entries(db, date(2026, 5, day))) == [whole]
    assert await entries(db, date(2026, 5, 19)) == [] and await entries(db, date(2026, 5, 23)) == []
    [entry] = await entries(db, date(2026, 5, 21))
    assert entry.days == DateRange(date(2026, 5, 20), date(2026, 5, 22))


async def test_a_timed_event_spans_the_seoul_days_from_its_start_to_its_end(db, device):
    """22:00 to 01:00 Seoul crosses midnight there, although both instants are on 03-20 in UTC."""
    [late] = await made(db, device, item("event", "야간 관측", starts_at="2026-03-20T13:00:00.000Z", ends_at="2026-03-20T16:00:00.000Z"))

    for day in (20, 21):
        assert seen(await entries(db, date(2026, 3, day))) == [(late, Role.HAPPENS, "2026-03-20T13:00:00.000Z", "2026-03-20T16:00:00.000Z", False)]
    assert await entries(db, date(2026, 3, 22)) == []


async def test_each_kind_gives_its_dates_their_roles(db, device):
    """An opportunity's starts_at is when applications open, not when something takes place (#10 boundary)."""
    course = new_id()
    opportunity, exam, session, notice = await made(
        db, device,
        item("opportunity", "장학금", starts_at="2026-03-02T00:00:00.000Z", due_at="2026-03-02T09:00:00.000Z"),
        item("exam", "중간고사", {"course_id": course}, starts_at="2026-03-02T01:00:00.000Z", ends_at="2026-03-02T02:15:00.000Z"),
        item("lecture_session", "1주차", {"course_id": course, "date": seoul_day("2026-03-02")}),
        item("announcement", "설명회 공지", starts_at="2026-03-02T03:00:00.000Z"),
    )

    assert seen(await entries(db, date(2026, 3, 2))) == [
        (session, Role.SESSION, date(2026, 3, 2), None, True),
        (opportunity, Role.OPENS, "2026-03-02T00:00:00.000Z", None, False),
        (exam, Role.HAPPENS, "2026-03-02T01:00:00.000Z", "2026-03-02T02:15:00.000Z", False),
        (notice, Role.HAPPENS, "2026-03-02T03:00:00.000Z", None, False),
        (opportunity, Role.DUE, "2026-03-02T09:00:00.000Z", None, False),
    ]


async def test_an_item_in_the_trash_is_not_on_the_agenda(db, device):
    [gone] = await made(db, device, item("task", "지운 일", {"progress": "inbox"}, due_at="2026-03-02T09:00:00.000Z"))
    await apply(db, device, {"mutation_id": new_id(), "op": "delete", "entity": "item", "id": gone})

    assert await entries(db, date(2026, 3, 2)) == []


def slot(weekdays, start, end, from_date, until_date, tz="Asia/Seoul"):
    return {"weekdays": weekdays, "start": start, "end": end, "tz": tz, "from_date": from_date, "until_date": until_date}


async def test_a_timetable_has_a_class_on_its_first_and_last_days(db, device):
    [course] = await made(db, device, item("course", "자료구조", {"schedule_slots": [slot([1, 3], "09:00", "10:15", "2026-03-02", "2026-06-15")]}))

    found = seen(await entries(db, date(2026, 3, 1), date(2026, 3, 8)))
    last = seen(await entries(db, date(2026, 6, 15), date(2026, 6, 21)))

    assert found == [(course, Role.CLASS, "2026-03-02T00:00:00.000Z", "2026-03-02T01:15:00.000Z", False),
                     (course, Role.CLASS, "2026-03-04T00:00:00.000Z", "2026-03-04T01:15:00.000Z", False)]
    assert last == [(course, Role.CLASS, "2026-06-15T00:00:00.000Z", "2026-06-15T01:15:00.000Z", False)]


async def test_a_class_in_another_zone_falls_on_its_day_in_seoul(db, device):
    """Monday 18:00 in New York, just after the spring change: 22:00Z, Tuesday 07:00 in Seoul."""
    [course] = await made(db, device, item("course", "원격 수업", {"schedule_slots": [slot([1], "18:00", "19:00", "2026-03-09", "2026-03-09", "America/New_York")]}))

    assert await entries(db, date(2026, 3, 9)) == []
    assert seen(await entries(db, date(2026, 3, 10))) == [(course, Role.CLASS, "2026-03-09T22:00:00.000Z", "2026-03-09T23:00:00.000Z", False)]


async def test_a_class_at_a_wall_time_the_clocks_skip_moves_on_by_the_gap(db, device):
    [course] = await made(db, device, item("course", "새벽 수업", {"schedule_slots": [slot([7], "02:30", "04:00", "2026-03-08", "2026-03-08", "America/New_York")]}))

    assert seen(await entries(db, date(2026, 3, 8))) == [(course, Role.CLASS, "2026-03-08T07:30:00.000Z", "2026-03-08T08:00:00.000Z", False)]


async def test_a_timetable_is_expanded_only_around_the_range_asked_for(db, device, monkeypatch):
    """A weekly rule over the whole calendar has 521,723 classes; a week's agenda expands the few days around it."""
    [course] = await made(db, device, item("course", "영원한 수업", {"schedule_slots": [slot([1], "09:00", "10:00", "0001-01-01", "9999-12-31")]}))
    expanded = []
    expand = agenda.expand_time_rule
    monkeypatch.setattr(agenda, "expand_time_rule", lambda rule: expanded.append(rule) or expand(rule))

    found = seen(await entries(db, date(2026, 3, 2), date(2026, 3, 8)))

    assert found == [(course, Role.CLASS, "2026-03-02T00:00:00.000Z", "2026-03-02T01:00:00.000Z", False)]
    [rule] = expanded
    assert date(2026, 2, 28) <= date.fromisoformat(rule["from_date"]) and date.fromisoformat(rule["until_date"]) <= date(2026, 3, 10)


async def test_an_all_day_entry_comes_before_a_timed_one_early_in_the_seoul_day(db, device):
    """01:00 Seoul on 03-02 is 2026-03-01T16:00Z, whose text sorts before the all-day date 2026-03-02."""
    early, festival = await made(db, device,
                                 item("task", "새벽 마감", {"progress": "inbox"}, due_at="2026-03-01T16:00:00.000Z"),
                                 item("event", "종일 행사", all_day=True, starts_at=seoul_day("2026-03-02")))
    assert [entry.item["id"] for entry in await entries(db, date(2026, 3, 2))] == [festival, early]


async def test_a_class_two_days_after_its_rule_date_in_seoul_is_kept(db, device):
    """Manila kept American dates until 1844 (LMT -15:56:08): Monday 1800-01-06 23:40 there is 1800-01-07T15:36:08Z,
    Wednesday 01-08 00:04 in Seoul (LMT +8:27:52), two days after the rule's own date."""
    [course] = await made(db, device, item("course", "마닐라", {"schedule_slots": [slot([1], "23:40", "23:59", "1800-01-06", "1800-01-06", "Asia/Manila")]}))
    assert seen(await entries(db, date(1800, 1, 8))) == [(course, Role.CLASS, "1800-01-07T15:36:08.000Z", "1800-01-07T15:55:08.000Z", False)]


async def test_an_event_ending_past_the_seoul_years_is_still_on_its_first_day(db, device):
    [late] = await made(db, device, item("event", "끝", starts_at="9999-12-31T10:00:00.000Z", ends_at="9999-12-31T16:00:00.000Z"))
    assert [entry.item["id"] for entry in await entries(db, date(9999, 12, 31))] == [late]


@pytest.mark.parametrize("window", [DateRange(None, date(2026, 3, 8)), DateRange(date(2026, 3, 2), None), DateRange()],
                         ids=["open-start", "open-end", "open-both"])
async def test_the_agenda_takes_only_a_range_closed_at_both_ends(db, device, window):
    """Orchestrator decision 2026-12-02: an open end over a timetable of the whole calendar would expand hundreds of
    thousands of classes, and cutting it short unasked would hide some."""
    with pytest.raises(ValueError):
        await db.read(lambda snap: agenda.entries(snap, window))


async def test_a_timetable_at_either_end_of_the_calendar_is_cut_without_overflow(db, device):
    [course] = await made(db, device, item("course", "끝의 수업", {"schedule_slots": [slot([1, 2, 3, 4, 5, 6, 7], "09:00", "10:00", "0001-01-01", "9999-12-31")]}))

    first = seen(await entries(db, date(1, 1, 1)))
    last = seen(await entries(db, date(9999, 12, 31)))

    assert first == [(course, Role.CLASS, "0001-01-01T00:32:08.000Z", "0001-01-01T01:32:08.000Z", False)]
    assert last == [(course, Role.CLASS, "9999-12-31T00:00:00.000Z", "9999-12-31T01:00:00.000Z", False)]


@pytest.mark.parametrize(("data", "days"), [
    ({"kind": "task", "due_at": "2026-04-01T15:00:00.000Z"}, [DateRange(date(2026, 4, 2), date(2026, 4, 2))]),
    ({"kind": "event", "all_day": True, "starts_at": seoul_day("2026-05-20"), "ends_at": seoul_day("2026-05-22")},
     [DateRange(date(2026, 5, 20), date(2026, 5, 22))]),
    ({"kind": "opportunity", "starts_at": "2026-03-01T15:00:00.000Z", "due_at": "2026-03-16T09:00:00.000Z"},
     [DateRange(date(2026, 3, 2), date(2026, 3, 2)), DateRange(date(2026, 3, 16), date(2026, 3, 16))]),
    ({"kind": "lecture_session", "fields": {"date": seoul_day("2026-03-16")}}, [DateRange(date(2026, 3, 16), date(2026, 3, 16))]),
    ({"kind": "course", "fields": {"schedule_slots": [slot([1], "09:00", "10:00", "2026-03-02", "2026-06-15")]}}, []),
    ({"kind": "task", "due_at": "9999-12-31T15:00:00.000Z"}, []),
    ({"kind": "event", "starts_at": "9999-12-31T10:00:00.000Z", "ends_at": "9999-12-31T16:00:00.000Z"},
     [DateRange(date(9999, 12, 31), date(9999, 12, 31))]),
    ({"kind": "event", "starts_at": "2026-05-20T13:00:00.000Z", "ends_at": "2026-05-20T15:00:00.000Z"},
     [DateRange(date(2026, 5, 20), date(2026, 5, 20))]),
    ({"kind": "event", "starts_at": "2026-05-20T15:00:00.000Z", "ends_at": "2026-05-20T15:00:00.000Z"},
     [DateRange(date(2026, 5, 21), date(2026, 5, 21))]),
    ({"kind": "event", "starts_at": "2026-05-20T13:00:00.000Z", "ends_at": "2026-05-22T15:00:00.000Z"},
     [DateRange(date(2026, 5, 20), date(2026, 5, 22))]),
    ({"kind": "event", "starts_at": "2026-05-20T13:00:00.000Z", "ends_at": "2026-05-20T15:00:00.001Z"},
     [DateRange(date(2026, 5, 20), date(2026, 5, 21))]),
], ids=["instant", "all-day-span", "two-dates", "lecture-date", "timetable-is-not-a-date", "past-seoul-years",
        "end-past-seoul-years", "end-at-seoul-midnight", "zero-length-at-midnight", "days-to-midnight", "just-past-midnight"])
def test_the_days_of_an_item_are_those_of_its_own_dates(data, days):
    assert agenda.days_of({"id": "x", "title": "t", "fields": {}, **data}) == days


def test_an_entry_is_a_value():
    entry = Entry({"id": "x"}, Role.DUE, date(2026, 3, 2), None, True)
    assert entry.days == DateRange(date(2026, 3, 2), date(2026, 3, 2))


ENTRIES_VECTORS = discover_entries_vectors(contract_root())


def vector_entry(entry: Entry) -> dict:
    """An entry as the agenda vectors write it: its last day only when its date has an end."""
    return {"id": entry.item["id"], "role": entry.role.value, "first": entry.days.first.isoformat(),
            "last": entry.days.last.isoformat() if entry.end is not None else None}


@pytest.mark.parametrize("vector", ENTRIES_VECTORS, ids=[f"agenda/entries/{vector.name}" for vector in ENTRIES_VECTORS])
async def test_the_entries_of_the_contract_vector(db, vector):
    """#117 decision 2: the Items a client caches give, over a window, the entries the Hub places."""
    case = json.loads(vector.path.read_text(encoding="utf-8"))

    def stored(tx):
        for data in case["items"]:
            store.write(tx, EntityRef(Entity.ITEM, data["id"]), data)

    await db.write(stored)
    window = DateRange(*(date.fromisoformat(case["window"][end]) for end in ("first", "last")))

    assert [vector_entry(entry) for entry in await db.read(lambda snap: agenda.entries(snap, window))] == case["entries"]
