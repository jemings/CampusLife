"""The Item form of the local UI (#10 PR3), over the admin app as test_review_admin serves it: every form is drawn and
sent as a browser would, and every write goes through the Mutation applier."""

from datetime import UTC, datetime
from zoneinfo import ZoneInfo

import pytest

from test_admin import hub, log_in
from test_review_admin import COURSE, TASK, an_item, grounds, imported, items, new_id, proposed, row, suggestion_sent

from campuslife_hub import item_form, mutations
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
