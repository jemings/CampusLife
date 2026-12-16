"""A course's default cloud_policy on the Hub Item form (#8 decision 32(b), D8): made cloud_allowed only with the box
이 과목은 녹음 처리 허용을 확인함 ticked, which the Hub records once in course_default_policy_saves; made stricter, the
answer says the files already kept are not changed and points to the Captures page. Synthetic courses."""

from test_admin import ORIGIN, hub, log_in
from test_item_form import edited, made
from test_review_admin import COURSE, an_item, drawn, items, row

from campuslife_hub.store import Entity

CONFIRM = "이 과목은 녹음 처리 허용을 확인함"
NOT_APPLIED = "기존 자료에는 적용되지 않습니다(D8). Captures에서 막으세요"
POLICY = "edit.fields.default_cloud_policy"


def a_course(policy):
    return {**COURSE, "fields": {"default_cloud_policy": policy}}


def told(answer):
    """What the Item page says before its own content: the save's lines (its forms draw fresh ids each time)."""
    return answer.text.split("</nav>", 1)[1].split("<form", 1)[0]


async def saves(admin):
    return await admin.core.db.read(lambda snap: snap.execute(
        "SELECT mutation_id, course_id, from_policy, to_policy, confirmed FROM course_default_policy_saves ORDER BY at, mutation_id").fetchall())


async def policy_of(admin, course_id):
    return (await row(admin, Entity.ITEM, course_id))["fields"].get("default_cloud_policy")


async def test_a_course_default_made_cloud_allowed_is_saved_only_with_the_box_ticked_and_recorded_once(tmp_path):
    """Decision 32(b): the Hub refuses cloud_allowed sent without the box, whatever the form; ticked, the confirmation is
    recorded once, however often the form is sent."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("local_only"))
        page = await client.get(f"/items/{course}/edit")
        form = {**drawn(page.text, f"/items/{course}/edit"), POLICY: "cloud_allowed"}
        refused = await client.post(f"/items/{course}/edit", data=form, headers=ORIGIN)
        kept, none_recorded = await policy_of(admin, course), await saves(admin)
        confirmed = await client.post(f"/items/{course}/edit", data={**form, "confirm_cloud": "yes"}, headers=ORIGIN)
        again = await client.post(f"/items/{course}/edit", data={**form, "confirm_cloud": "yes"}, headers=ORIGIN)
        shown = await client.get(confirmed.headers["location"])
        recorded, now = await saves(admin), await policy_of(admin, course)

    assert f'name="confirm_cloud"' in page.text and CONFIRM in page.text
    assert refused.status_code == 400 and kept == "local_only" and none_recorded == []
    assert confirmed.status_code == 303 and again.status_code == 303 and again.headers["location"] == confirmed.headers["location"]
    assert now == "cloud_allowed"
    assert recorded == [(form["mutation_id"], course, "local_only", "cloud_allowed", 1)]
    assert CONFIRM in shown.text


async def test_a_new_course_made_cloud_allowed_needs_the_box_too(tmp_path):
    """Decision 32(b): a course made with cloud_allowed, typed or from a Suggestion, is the same choice."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, refused = await made(client, "course", **{"edit.title": "Synthetic course", POLICY: "cloud_allowed"})
        none_made = [item for item in await items(admin) if item["kind"] == "course"]
        _, confirmed = await made(client, "course", **{"edit.title": "Synthetic course", POLICY: "cloud_allowed", "confirm_cloud": "yes"})
        [course] = [item for item in await items(admin) if item["kind"] == "course"]
        recorded = await saves(admin)

    assert refused.status_code == 400 and none_made == []
    assert confirmed.status_code == 303 and course["fields"]["default_cloud_policy"] == "cloud_allowed"
    assert [(course_id, old, new, sure) for _, course_id, old, new, sure in recorded] == [(course["id"], None, "cloud_allowed", 1)]


async def test_a_course_default_made_stricter_says_the_files_kept_are_not_changed(tmp_path):
    """Decision 32(b): the answer, rebuilt from the save's record, says the default does not reach the files already
    kept and points to the Captures page; reloaded or sent again, it says the same."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("cloud_allowed"))
        page, saved = await edited(client, course, **{POLICY: "local_only"})
        shown = await client.get(saved.headers["location"])
        reloaded = await client.get(saved.headers["location"])
        again = await client.post(f"/items/{course}/edit", data={**drawn(page.text, f"/items/{course}/edit"), POLICY: "local_only"}, headers=ORIGIN)
        now = await policy_of(admin, course)

    assert saved.status_code == 303 and now == "local_only"
    assert NOT_APPLIED in told(shown) and '<a href="/">Captures</a>' in told(shown)
    assert told(reloaded) == told(shown)
    assert again.status_code == 303 and again.headers["location"] == saved.headers["location"]


async def test_a_course_default_loosened_short_of_cloud_allowed_needs_no_box_and_says_nothing_of_captures(tmp_path):
    """Decision 32(b): blocked to local_only is no cloud permission and no tightening."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("blocked"))
        _, saved = await edited(client, course, **{POLICY: "local_only"})
        shown = await client.get(saved.headers["location"])
        now = await policy_of(admin, course)

    assert saved.status_code == 303 and now == "local_only"
    assert NOT_APPLIED not in shown.text


async def test_another_field_of_a_cloud_allowed_course_is_edited_without_the_box(tmp_path):
    """Decision 32(b): the box is asked when the default becomes cloud_allowed, not while it stays so."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("cloud_allowed"))
        _, saved = await edited(client, course, **{"edit.title": "Renamed course"})
        title, recorded = (await row(admin, Entity.ITEM, course))["title"], await saves(admin)

    assert saved.status_code == 303 and title == "Renamed course" and recorded == []
