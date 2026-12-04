"""The Inbox and Suggestion review in the local UI (#9 PR3), over the admin app as test_admin serves it: every form is
submitted as a browser would, Origin and all, and every write goes through the Mutation applier."""

import asyncio
import calendar
import contextlib
import json
import re
import unicodedata
import uuid

import pytest
from html.parser import HTMLParser

from test_admin import ORIGIN, browser_origin, hub, log_in, source, submitted

from campuslife_hub import artifacts, inbox, jobs, mutations, purge, review_admin, store, suggestions
from campuslife_hub.jobs import JobSpec, Pipeline
from campuslife_hub.local_import import import_files
from campuslife_hub.store import Entity, EntityRef

HOMEWORK = "과제"
"""A Korean word, so NFC and NFD differ."""
TASK = {"kind": "task", "title": "Read chapter 3", "fields": {"progress": "inbox"}}
EVENT = {"kind": "event", "title": "Club fair", "starts_at": "2026-03-10T01:00:00.000Z", "fields": {"category": "club"}}
MUTATION_ID = re.compile(r'name="mutation_id" value="([0-9a-f-]{36})"')


def new_id():
    return str(uuid.uuid4())


async def imported(admin, tmp_path, name="handout.pdf", content=b"%PDF synthetic handout"):
    """A Capture the local import took in, and its one Attachment, named as the import form names a file: name need
    not be one the file system allows."""
    done = await import_files(admin.core, [source(tmp_path, f"{new_id()}.bin", content)], names=[name])
    attachment = await admin.core.db.read(
        lambda snap: snap.execute("SELECT data FROM attachments WHERE capture_id = ?", (done.capture_id,)).fetchone()[0])
    return done.capture_id, json.loads(attachment)


async def an_artifact(admin, capture_id, sha, pipeline="suggest-1"):
    content = (await admin.core.blobs.put_bytes(new_id().encode())).sha256
    spec = JobSpec("suggest", f"capture:{capture_id}", (sha,), {})
    job = await admin.core.db.write(lambda tx: jobs.enqueue(tx, spec, Pipeline(pipeline, "local", "m", "1")))
    return (await admin.core.db.write(lambda tx: artifacts.record(tx, job, "suggestions", content)))["id"]


async def proposed(admin, artifact_id, proposal=TASK, evidence=(), action="create_item"):
    return await admin.core.db.write(lambda tx: suggestions.propose(tx, artifact_id, action, proposal, list(evidence)))


async def grounds(admin, tmp_path):
    """An imported PDF and an Artifact made from it to propose from."""
    capture_id, attachment = await imported(admin, tmp_path)
    return capture_id, attachment, await an_artifact(admin, capture_id, attachment["blob_sha256"])


def page_at(sha, page=2):
    return {"v": 1, "kind": "pdf_page", "blob": sha, "page": page}


async def row(admin, entity, identifier):
    return await admin.core.db.read(lambda snap: store.get(snap, EntityRef(entity, identifier)))


async def items(admin):
    return await admin.core.db.read(lambda snap: [json.loads(data) for (data,) in snap.execute("SELECT data FROM items")])


async def test_every_page_links_to_the_inbox(tmp_path):
    async with hub(tmp_path) as (client, _):
        await log_in(client)
        page = await client.get("/")

    assert '<a href="/inbox">Inbox</a>' in page.text


async def test_the_inbox_shows_open_suggestions_with_their_evidence_and_the_unclassified_captures(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, attachment, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, TASK, [page_at(attachment["blob_sha256"], 2)])
        dismissed = await proposed(admin, artifact_id, {**TASK, "title": "Already dismissed"})
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.dismiss", "suggestion_id": dismissed["id"]}],
                              admin.core.hub_device)

        page = await client.get("/inbox")

    assert page.status_code == 200
    assert "Read chapter 3" in page.text and "Already dismissed" not in page.text
    assert "p.2" in page.text and f'href="/attachments/{attachment["id"]}/original"' in page.text
    assert f'href="/suggestions/{suggestion["id"]}"' in page.text
    assert f'id="capture-{capture_id}"' in page.text


async def test_what_a_suggestion_and_a_file_name_carry_is_escaped(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        await imported(admin, tmp_path, name="<img src=x onerror=alert(2)>.txt", content=b"other")
        suggestion = await proposed(admin, artifact_id, {**TASK, "title": "<script>alert(1)</script>", "body": '"><b>bold</b>'})

        listed = await client.get("/inbox")
        detail = await client.get(f"/suggestions/{suggestion['id']}")

    for page in (listed, detail):
        assert "<script>alert(1)</script>" not in page.text and "&lt;script&gt;alert(1)&lt;/script&gt;" in page.text
        assert "<img src=x" not in page.text
    assert '"><b>bold</b>' not in detail.text
    assert "&lt;img src=x onerror=alert(2)&gt;.txt" in listed.text


async def test_accepting_from_the_inbox_makes_the_item_and_leads_to_it(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, attachment, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, TASK, [page_at(attachment["blob_sha256"])])

        _, answer = await submitted(client, "/inbox", "/inbox/decide", data=await chosen_form(client, [suggestion], f"{suggestion['id']}:accept"))
        accepted = await row(admin, Entity.SUGGESTION, suggestion["id"])
        made = await client.get(f"/items/{accepted['created_item_id']}")

    assert answer.status_code == 200 and "applied" in answer.text
    assert accepted["state"] == "accepted"
    assert f'href="/items/{accepted["created_item_id"]}"' in answer.text
    assert "Read chapter 3" in made.text and "p.2" in made.text


async def chosen_form(client, chosen, decide):
    """The Inbox form as a browser sends it: each hidden field as rendered, the boxes ticked for chosen, and the
    button pressed."""
    page = await client.get("/inbox")
    hidden = dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]*)"', page.text))
    return {**hidden, "chosen": [suggestion["id"] for suggestion in chosen], "decide": decide}


async def test_a_batch_decides_each_chosen_suggestion_on_its_own_and_reports_each(tmp_path):
    """Not atomic: one that cannot be accepted any more does not hold back the others."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        first, second, third = [await proposed(admin, artifact_id, {**TASK, "title": title}) for title in ("One", "Two", "Three")]
        form = await chosen_form(client, [first, second, third], "chosen:accept")
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.dismiss", "suggestion_id": second["id"]}],
                              admin.core.hub_device)

        _, answer = await submitted(client, "/inbox", "/inbox/decide", data=form)
        states = [(await row(admin, Entity.SUGGESTION, each["id"]))["state"] for each in (first, second, third)]

    assert states == ["accepted", "dismissed", "accepted"]
    results = re.findall(r'<tr class="result-(\w+)"><td>([^<]+)</td>', answer.text)
    assert results == [("applied", "One"), ("conflict", "Two"), ("applied", "Three")]


async def test_dismissing_chosen_suggestions_makes_no_item(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        first, second = [await proposed(admin, artifact_id, {**TASK, "title": title}) for title in ("One", "Two")]

        _, answer = await submitted(client, "/inbox", "/inbox/decide", data=await chosen_form(client, [first, second], "chosen:dismiss"))

        assert [(await row(admin, Entity.SUGGESTION, each["id"]))["state"] for each in (first, second)] == ["dismissed", "dismissed"]
        assert await items(admin) == []
    assert answer.text.count('class="result-applied"') == 2


async def test_a_form_sent_twice_is_a_duplicate_the_second_time(tmp_path):
    """The mutation_id is fixed when the page is drawn, so a second press of the same form changes nothing."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        form = await chosen_form(client, [suggestion], f"{suggestion['id']}:accept")

        await client.post("/inbox/decide", data=form, headers=ORIGIN)
        again = await client.post("/inbox/decide", data=form, headers=ORIGIN)

        assert 'class="result-duplicate"' in again.text
        assert len(await items(admin)) == 1


async def test_edits_on_the_suggestion_page_are_normalized_and_written_with_the_accept(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, {**TASK, "body": "first line"})
        path = f"/suggestions/{suggestion['id']}"
        page = await client.get(path)
        mutation_id = MUTATION_ID.search(page.text).group(1)

        _, answer = await submitted(client, path, f"{path}/accept", data={
            "mutation_id": mutation_id,
            "edit.title": unicodedata.normalize("NFD", f"{HOMEWORK} 3"),
            "edit.body": "first line\r\nsecond line",
            "edit.fields.progress": "inbox",
        })
        [item] = await items(admin)

    assert answer.status_code == 303 and answer.headers["location"] == f"/items/{item['id']}"
    assert item["title"] == unicodedata.normalize("NFC", f"{HOMEWORK} 3")
    assert item["body"] == "first line\nsecond line"


async def test_an_edit_may_fill_in_what_the_suggestion_left_out(tmp_path):
    """#9 decision 3: a column or a field of the kind the model did not propose; a value that is not text is JSON."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, EVENT)
        path = f"/suggestions/{suggestion['id']}"
        page = await client.get(path)

        assert 'name="edit.fields.place_text"' in page.text and 'name="edit.body"' in page.text
        _, answer = await submitted(client, path, f"{path}/accept", data={
            "mutation_id": MUTATION_ID.search(page.text).group(1), "edit.fields.place_text": "Student hall", "edit.all_day": "false",
        })
        [item] = await items(admin)

    assert answer.status_code == 303
    assert item["fields"] == {"category": "club", "place_text": "Student hall"} and item["all_day"] is False


async def test_an_edit_the_item_cannot_take_is_shown_as_the_answer_and_the_suggestion_stays_open(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        path = f"/suggestions/{suggestion['id']}"
        page = await client.get(path)

        _, answer = await submitted(client, path, f"{path}/accept", data={
            "mutation_id": MUTATION_ID.search(page.text).group(1), "edit.fields.progress": "someday",
        })

        assert answer.status_code == 409 and "rejected" in answer.text and "schema" in answer.text
        assert (await row(admin, Entity.SUGGESTION, suggestion["id"]))["state"] == "open"
        assert await items(admin) == []


async def test_a_patch_item_suggestion_is_edited_by_its_to_and_accepted(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        item_id = new_id()
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id,
                                               "data": {**TASK, "due_at": "2026-03-16T14:59:00.000Z"}}], admin.core.hub_device)
        suggestion = await proposed(admin, artifact_id, {"entity": "item", "id": item_id, "set": {
            "due_at": {"from": "2026-03-16T14:59:00.000Z", "to": "2026-03-23T14:59:00.000Z"}}}, action="patch_item")
        path = f"/suggestions/{suggestion['id']}"
        page = await client.get(path)

        assert "now 2026-03-16 23:59 +09:00" in page.text and 'name="edit.title"' not in page.text
        _, answer = await sent(client, path, f"{path}/accept", **{"edit.due_at": "2026-03-30T23:59"})

        assert answer.status_code == 303 and answer.headers["location"] == f"/items/{item_id}"
        assert (await row(admin, Entity.ITEM, item_id))["due_at"] == "2026-03-30T14:59:00.000Z"


async def test_a_decided_suggestion_page_says_how_it_was_decided_and_offers_no_form(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.dismiss", "suggestion_id": suggestion["id"]}],
                              admin.core.hub_device)

        page = await client.get(f"/suggestions/{suggestion['id']}")
        missing = await client.get(f"/suggestions/{new_id()}")

    assert "dismissed" in page.text and "<form" not in page.text.split("</nav>", 1)[1]
    assert missing.status_code == 404


async def test_the_item_page_adds_a_new_tag_reuses_one_by_name_and_removes_it(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = new_id()
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id, "data": TASK}],
                              admin.core.hub_device)
        path = f"/items/{item_id}"

        page = await client.get(path)
        form = dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]*)"', page.text.split('action="' + path + '/tags"', 1)[1]))
        _, added = await submitted(client, path, f"{path}/tags", data={**form, "name": unicodedata.normalize("NFD", HOMEWORK), "color": "#3366cc"})
        [tag] = await admin.core.db.read(lambda snap: [json.loads(data) for (data,) in snap.execute("SELECT data FROM tags")])
        other_id = new_id()
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": other_id, "data": TASK}],
                              admin.core.hub_device)
        other = await client.get(f"/items/{other_id}")
        reused_form = dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]*)"', other.text.split(f'action="/items/{other_id}/tags"', 1)[1]))
        await submitted(client, f"/items/{other_id}", f"/items/{other_id}/tags", data={**reused_form, "name": HOMEWORK, "color": "#000000"})
        tags = await admin.core.db.read(lambda snap: snap.execute("SELECT count(*) FROM tags").fetchone()[0])
        shown = await client.get(path)
        remove = f"{path}/tags/{tag['id']}/remove"
        _, removed = await submitted(client, path, remove, data={"mutation_id": re.search(
            rf'action="{remove}"><input type="hidden" name="mutation_id" value="([0-9a-f-]+)"', shown.text).group(1)})
        relations = await admin.core.db.read(lambda snap: [row[0] for row in snap.execute("SELECT id FROM relations")])

    assert added.status_code == 303 and removed.status_code == 303
    assert tag["name"] == unicodedata.normalize("NFC", HOMEWORK) and tag["color"] == "#3366cc"
    assert tags == 1
    assert HOMEWORK in shown.text
    assert relations == [f"item:{other_id}|tagged|tag:{tag['id']}"]


async def test_an_item_in_the_trash_says_what_it_rests_on_stays_classified(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, TASK, [{"v": 1, "kind": "document", "blob": (await imported_sha(admin, capture_id))}])
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.accept", "suggestion_id": suggestion["id"]}],
                              admin.core.hub_device)
        item_id = (await row(admin, Entity.SUGGESTION, suggestion["id"]))["created_item_id"]
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "delete", "entity": "item", "id": item_id}], admin.core.hub_device)

        page = await client.get(f"/items/{item_id}")
        listed = await client.get("/inbox")

    assert "in the trash" in page.text and "stay out of the Inbox" in page.text
    assert "it leaves the trash for good 30 days after it was deleted at the earliest" in page.text
    assert "leaves the trash for good, 30 days after it was deleted at the earliest" in listed.text
    assert f'id="capture-{capture_id}"' not in listed.text


async def imported_sha(admin, capture_id):
    return await admin.core.db.read(
        lambda snap: snap.execute("SELECT blob_sha256 FROM attachments WHERE capture_id = ?", (capture_id,)).fetchone()[0])


async def test_making_an_item_of_a_capture_takes_it_out_of_the_inbox(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _ = await imported(admin, tmp_path)
        page = await client.get("/inbox")
        action = f"/captures/{capture_id}/item"
        form = dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]*)"', page.text.split(f'action="{action}"', 1)[1].split("</form>", 1)[0]))

        _, answer = await submitted(client, "/inbox", action, data={**form, "kind": "note", "title": "Handout notes"})
        [item] = await items(admin)
        left = await admin.core.db.read(inbox.compute)

    assert answer.status_code == 303 and answer.headers["location"] == f"/items/{item['id']}"
    assert (item["kind"], item["title"]) == ("note", "Handout notes")
    assert left.captures == []


async def test_a_capture_whose_files_were_purged_comes_back_to_the_inbox_saying_so(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, attachment, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, TASK, [page_at(attachment["blob_sha256"])])
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.accept", "suggestion_id": suggestion["id"]}],
                              admin.core.hub_device)
        assert f'id="capture-{capture_id}"' not in (await client.get("/inbox")).text

        await purge.purge_blob(admin.core.db, admin.core.blobs, attachment["blob_sha256"], hooks=admin.core.purge_hooks)
        page = await client.get("/inbox")

    assert f'id="capture-{capture_id}"' in page.text and "files were purged" in page.text


@pytest.mark.parametrize(("show", "suggestion_shown", "capture_shown"), [
    ("all", True, True), ("suggestions", True, False), ("captures", False, True), ("nonsense", True, True),
])
async def test_the_inbox_shows_one_part_or_both(tmp_path, show, suggestion_shown, capture_shown):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)

        page = await client.get("/inbox", params={"show": show})

    assert (f'href="/suggestions/{suggestion["id"]}"' in page.text, f'id="capture-{capture_id}"' in page.text) == (suggestion_shown, capture_shown)


@pytest.mark.parametrize(("path", "data"), [
    ("/inbox/decide", {"decide": "x:accept"}), ("/suggestions/{id}/accept", {"mutation_id": "not a uuid"}),
    ("/captures/{id}/item", {"kind": "note", "title": "t"}),
])
async def test_a_form_without_the_ids_its_page_gave_is_refused_with_nothing_written(tmp_path, path, data):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)

        answer = await client.post(path.format(id=suggestion["id"] if "suggestions" in path else capture_id), data=data, headers=ORIGIN)

        assert answer.status_code == 400
        assert (await row(admin, Entity.SUGGESTION, suggestion["id"]))["state"] == "open" and await items(admin) == []


async def test_a_form_posted_from_another_origin_is_refused(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        form = await chosen_form(client, [suggestion], f"{suggestion['id']}:accept")

        answer = await client.post("/inbox/decide", data=form, headers={"origin": "http://evil.invalid"})

        assert answer.status_code == 403
        assert (await row(admin, Entity.SUGGESTION, suggestion["id"]))["state"] == "open"


SHA = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"


@pytest.mark.parametrize(("locator", "text"), [
    ({"v": 1, "kind": "pdf_page", "blob": SHA, "page": 2}, "p.2"),
    ({"v": 1, "kind": "pdf_page", "blob": SHA, "page": 2, "box": [0.1, 0.2, 0.3, 0.4]}, "p.2, part of the page"),
    ({"v": 1, "kind": "slide", "blob": SHA, "slide": 5, "shape": 3}, "slide 5, shape 3"),
    ({"v": 1, "kind": "doc_path", "blob": SHA, "heading_path": ["2", "Grading"], "block_index": 3}, "§ 2 › Grading ¶4"),
    ({"v": 1, "kind": "doc_path", "blob": SHA, "heading_path": [], "block_index": 0}, "¶1"),
    ({"v": 1, "kind": "sheet_range", "blob": SHA, "sheet": "Week 3", "a1": "B2:C4"}, "Week 3!B2:C4"),
    ({"v": 1, "kind": "sheet_range", "blob": SHA, "a1": "A1"}, "A1"),
    ({"v": 1, "kind": "media_time", "capture": "0f8fad5b-d9cb-469f-a165-70867728950e", "start_ms": 1930000, "end_ms": 1985000},
     "00:32:10–00:33:05"),
    ({"v": 1, "kind": "media_time", "capture": "0f8fad5b-d9cb-469f-a165-70867728950e", "start_ms": 3723000, "end_ms": 3723400}, "01:02:03"),
    ({"v": 1, "kind": "image_region", "blob": SHA, "box": [0, 0, 1, 1]}, "part of the image"),
    ({"v": 1, "kind": "web_snapshot", "blob": SHA, "url": "https://example.invalid/notice", "anchor": "apply"}, "https://example.invalid/notice#apply"),
    ({"v": 1, "kind": "document", "blob": SHA}, "the whole file"),
    ({"v": 1, "kind": "archive_member", "blob": SHA, "member": ["실습/lab1.zip", "src/main.py"]}, "실습/lab1.zip › src/main.py"),
    ({"v": 1, "kind": "archive_member", "blob": SHA, "member": ["README.md"]}, "README.md"),
    ({"v": 1, "kind": "line_range", "blob": SHA, "start_line": 3, "end_line": 9}, "L3–9"),
    ({"v": 1, "kind": "line_range", "blob": SHA, "start_line": 12, "end_line": 12}, "L12"),
    ({"v": 1, "kind": "media_time", "blob": SHA, "start_ms": 5000, "end_ms": 6000}, "00:00:05–00:00:06"),
    ({"v": 2, "kind": "annotation", "blob": SHA}, "a place of kind annotation this Hub cannot show"),
])
def test_a_locator_reads_as_a_place_in_the_original(locator, text):
    """#9 decision 10: evidence is shown as text, with the original to download beside it."""
    assert review_admin.locator_text(locator) == text


@pytest.mark.parametrize(("method", "path"), [
    ("GET", "/inbox"), ("POST", "/inbox/decide"), ("GET", "/suggestions/x"), ("POST", "/suggestions/x/accept"), ("GET", "/items/x"),
    ("POST", "/items/x/tags"), ("POST", "/items/x/tags/y/remove"), ("POST", "/captures/x/item"),
])
async def test_a_review_page_without_a_session_is_refused(tmp_path, method, path):
    async with hub(tmp_path) as (client, _):
        answer = await client.request(method, path, headers=ORIGIN)

    assert answer.status_code == 401


async def test_an_edit_to_text_stays_text_though_it_reads_as_json(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        path = f"/suggestions/{suggestion['id']}"
        page = await client.get(path)

        await submitted(client, path, f"{path}/accept", data={"mutation_id": MUTATION_ID.search(page.text).group(1), "edit.title": "2026"})
        [item] = await items(admin)

    assert item["title"] == "2026"


@pytest.mark.parametrize("kind", ["task", "assignment", "club_meeting"])
async def test_an_item_of_a_capture_takes_only_a_kind_that_needs_no_field(tmp_path, kind):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _ = await imported(admin, tmp_path)
        page = await client.get("/inbox")
        action = f"/captures/{capture_id}/item"
        form = dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]*)"', page.text.split(f'action="{action}"', 1)[1].split("</form>", 1)[0]))

        _, answer = await submitted(client, "/inbox", action, data={**form, "kind": kind, "title": "Handout"})

        assert answer.status_code == 400 and await items(admin) == []


async def test_a_suggestion_says_which_it_conflicts_with_and_that_the_user_accepted_that_one(tmp_path):
    """#9 decision 9: the Hub does not choose between them; the page shows the pair."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        first = await proposed(admin, artifact_id, {**TASK, "title": "Due Monday"})
        second = await admin.core.db.write(lambda tx: suggestions.propose(
            tx, artifact_id, "create_item", {**TASK, "title": "Due Tuesday"}, [], conflicts_with=[first["id"]]))

        before = await client.get("/inbox")
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.accept", "suggestion_id": first["id"]}],
                              admin.core.hub_device)
        after = await client.get(f"/suggestions/{second['id']}")

    assert f'Conflicts with <a href="/suggestions/{first["id"]}">Due Monday</a></p>' in before.text
    assert f'Conflicts with <a href="/suggestions/{first["id"]}">Due Monday</a> You accepted it.' in after.text



LOCAL_DATE_TIME = re.compile(r"(\d{4,})-(\d\d)-(\d\d)[T ](\d\d):(\d\d)(?::(\d\d)(?:\.(\d{1,3}))?)?")


def local_date_time(value):
    """A datetime-local input's value as a browser sends it: normalized when it is a valid local date and time string,
    else empty (HTML, "Local Date and Time state")."""
    match = LOCAL_DATE_TIME.fullmatch(value)
    if match is None:
        return ""
    year, month, day, hour, minute, second = (int(part or 0) for part in match.groups()[:6])
    fraction = (match.group(7) or "").rstrip("0")
    days = [31, 29 if calendar.isleap(year) else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31]
    if year < 1 or not 1 <= month <= 12 or not 1 <= day <= days[month - 1] or hour > 23 or minute > 59 or second > 59:
        return ""
    seconds = f":{second:02d}" + (f".{fraction}" if fraction else "") if second or fraction else ""
    return f"{year:04d}-{month:02d}-{day:02d}T{hour:02d}:{minute:02d}{seconds}"


class DrawnForm(HTMLParser):
    """The entries a browser sends for the form posting to action when the user changes nothing and presses no button
    (HTML, "constructing the entry list" and the parsing it rests on):

    - CR and CRLF in the markup are LF before it is parsed, and a NUL in an attribute or a textarea is U+FFFD.
    - A text input's value loses its CR and LF, a hidden one is sent as it is, a color one is lowercased or #000000, and
      a datetime-local one is normalized or empty.
    - A textarea's text loses the one LF right after its start tag.
    - A checkbox or a radio is sent only when checked, as "on" when it has no value.
    - A select sends its selected options; one that is not multiple and has none selected sends its first option. An
      option's value is its value attribute, else its text with its whitespace collapsed.
    - A disabled control, a button and a control without a name send nothing.
    - A name drawn more than once sends each value in order, and every line end is sent as CRLF.
    """

    def __init__(self, action):
        super().__init__(convert_charrefs=True)
        self.action, self.inside, self.pairs, self.textarea, self.select, self.option = action, False, [], None, None, None

    def feed(self, data):
        super().feed(data.replace("\r\n", "\n").replace("\r", "\n"))

    def handle_starttag(self, tag, attrs):
        named = {key: value if value is None else value.replace("\0", "\ufffd") for key, value in attrs}
        if tag == "form":
            self.inside = named.get("action") == self.action
        elif tag == "option" and self.select is not None:
            self.option = [named.get("value"), "selected" in named, ""]
            self.select[2].append(self.option)
        elif not self.inside or not named.get("name") or "disabled" in named:
            return
        elif tag == "input":
            self.input(named)
        elif tag == "textarea":
            self.textarea = [named["name"], ""]
        elif tag == "select":
            self.select = (named["name"], "multiple" in named, [])

    def input(self, named):
        kind, value = (named.get("type") or "text").lower(), named.get("value") or ""
        if kind in ("submit", "button", "reset", "image", "file") or kind in ("checkbox", "radio") and "checked" not in named:
            return
        if kind in ("checkbox", "radio"):
            value = value if "value" in named else "on"
        elif kind == "color":
            value = value.lower() if re.fullmatch(r"#[0-9a-fA-F]{6}", value) else "#000000"
        elif kind == "datetime-local":
            value = local_date_time(value)
        elif kind != "hidden":
            value = value.replace("\r", "").replace("\n", "")
        self.pairs.append((named["name"], value))

    def handle_startendtag(self, tag, attrs):
        self.handle_starttag(tag, attrs)

    def handle_data(self, data):
        if self.textarea is not None:
            self.textarea[1] += data.replace("\0", "\ufffd")
        elif self.option is not None:
            self.option[2] += data

    def handle_endtag(self, tag):
        if tag == "form":
            self.inside = False
        elif tag == "textarea" and self.textarea is not None:
            name, text = self.textarea
            self.pairs.append((name, text.removeprefix("\n")))
            self.textarea = None
        elif tag == "option":
            self.option = None
        elif tag == "select" and self.select is not None:
            name, multiple, options = self.select
            chosen = [option for option in options if option[1]]
            for value, _, text in chosen if multiple else chosen[-1:] or options[:1]:
                self.pairs.append((name, " ".join(text.split()) if value is None else value))
            self.select, self.option = None, None

    @classmethod
    def entries(cls, text, action):
        """Each name the form sends with its value, or the list of its values when it sends several."""
        form = cls(action)
        form.feed(text)
        form.close()
        sent = {}
        for name, value in form.pairs:
            sent.setdefault(name, []).append(value.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\r\n"))
        return {name: values[0] if len(values) == 1 else values for name, values in sent.items()}


@pytest.mark.parametrize(("markup", "entries"), [
    ('<input name="a" value="x\ry\r\nz&#13;">', {"a": "xyz"}),
    ('<input type="hidden" name="a" value="x\u0000y&#0;">', {"a": "x\ufffdy\ufffd"}),
    ('<textarea name="a">\nx\ry\u0000</textarea>', {"a": "x\r\ny\ufffd"}),
    ('<textarea name="a">\r\nx&#13;</textarea>', {"a": "x\r\n"}),
    ('<textarea name="a">\n\nx</textarea>', {"a": "\r\nx"}),
    ('<input type="checkbox" name="a"><input type="checkbox" name="b" checked><input type="radio" name="c" value="v" checked>',
     {"b": "on", "c": "v"}),
    ('<select name="a"><option> one\n two </option><option value="2">two</option></select>', {"a": "one two"}),
    ('<select name="a"><option>one</option><option value="2" selected>two</option></select>', {"a": "2"}),
    ('<select name="a" multiple><option>one</option></select>', {}),
    ('<input name="a" value="1"><input name="a" value="2">', {"a": ["1", "2"]}),
    ('<input name="a" value="1" disabled><textarea name="b" disabled>x</textarea><input value="no name"><button name="c">', {}),
    ('<input type="color" name="a" value="#88AAcc"><input type="color" name="b" value="red">', {"a": "#88aacc", "b": "#000000"}),
    ('<input type="datetime-local" name="a" value="2027-03-16 23:59:00.500">', {"a": "2027-03-16T23:59:00.5"}),
    ('<input type="datetime-local" name="a" value="1-01-01T08:27"><input type="datetime-local" name="b" value="2027-02-29T10:00">',
     {"a": "", "b": ""}),
])
def test_a_drawn_form_sends_what_a_browser_sends(markup, entries):
    assert DrawnForm.entries(f'<form action="/f">{markup}</form><input name="outside" value="x">', "/f") == entries


def drawn(text, action):
    entries = DrawnForm.entries(text, action)
    assert entries, f"no form posts to {action}"
    return entries


async def sent(client, page_path, action, **typed):
    """The page at page_path and the answer to its form sent to action as a browser sends it, with what the user
    typed over the drawn values: typed["edit.x"] is a field's new text."""
    page = await client.get(page_path)
    return page, await client.post(action, data={**drawn(page.text, action), **typed}, headers={"origin": browser_origin(page, action)})


async def suggestion_sent(client, suggestion, **typed):
    path = f"/suggestions/{suggestion['id']}"
    return await sent(client, path, f"{path}/accept", **typed)


OPPORTUNITY = {"kind": "opportunity", "title": "Scholarship", "fields": {"eligibility_text": "Undergraduates\nGPA 3.0 or more"}}


@pytest.mark.parametrize("proposal", [
    TASK, EVENT, {**TASK, "body": "first\nsecond", "due_at": "2026-03-16T14:59:30.123Z"}, OPPORTUNITY,
    {**TASK, "title": "A\rB"}, {**TASK, "title": "\rA\r"}, {**EVENT, "fields": {"category": "club", "place_text": "Hall\rRoom 1"}},
    {**TASK, "title": "A\u0000B"}, {**TASK, "title": "A\u0000\rB", "body": "\u0000"},
    {**TASK, "due_at": "0001-01-01T00:00:00.000Z"}, {**TASK, "due_at": "9999-12-31T14:59:59.999Z"},
    {**TASK, "due_at": "9999-12-31T15:00:00.000Z"}, {**TASK, "starts_at": "9999-12-31T23:59:59.999Z"},
    {**EVENT, "all_day": True, "starts_at": {"date": "2027-03-16", "tz": "Asia/Seoul"}},
])
async def test_accepting_the_form_as_drawn_writes_what_was_proposed(tmp_path, proposal):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, proposal)

        _, answer = await suggestion_sent(client, suggestion)
        [item] = await items(admin)

    assert answer.status_code == 303
    assert {key: item[key] for key in proposal} == proposal


async def test_text_of_several_lines_is_drawn_in_a_textarea_that_keeps_its_first_line(tmp_path):
    """An input's value loses its line ends in the browser, and the parser drops the LF right after <textarea>."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, {**OPPORTUNITY, "fields": {"eligibility_text": "\nAfter a blank line"}})

        page = await client.get(f"/suggestions/{suggestion['id']}")
        await suggestion_sent(client, suggestion)
        [item] = await items(admin)

    assert '<textarea name="edit.fields.eligibility_text"' in page.text
    assert item["fields"]["eligibility_text"] == "\nAfter a blank line"


@pytest.mark.parametrize(("proposal", "action", "emptied", "kept"), [
    ({**TASK, "body": "Pages 10-20"}, "create_item", "edit.body", ("body", "Pages 10-20")),
    ({**TASK, "due_at": "2026-03-16T14:59:00.000Z"}, "create_item", "edit.due_at", ("due_at", "2026-03-16T14:59:00.000Z")),
    (None, "patch_item", "edit.due_at", ("due_at", "2026-03-23T14:59:00.000Z")),
])
async def test_an_emptied_field_keeps_what_was_proposed(tmp_path, proposal, action, emptied, kept):
    """Orchestrator decision 2026-11-30: clearing a column is #10's Item editing, not an accept."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        if action == "patch_item":
            item_id = new_id()
            await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id,
                                                   "data": {**TASK, "due_at": "2026-03-16T14:59:00.000Z"}}], admin.core.hub_device)
            proposal = {"entity": "item", "id": item_id, "set": {"due_at": {"from": "2026-03-16T14:59:00.000Z", "to": "2026-03-23T14:59:00.000Z"}}}
        suggestion = await proposed(admin, artifact_id, proposal, action=action)

        _, answer = await suggestion_sent(client, suggestion, **{emptied: ""})
        [item] = await items(admin)

    assert answer.status_code == 303
    assert item[kept[0]] == kept[1]


async def test_an_end_is_offered_shown_and_read_in_asia_seoul_like_the_start(tmp_path):
    """#10 decision 2: ends_at is a date column of the Item beside starts_at."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, {**EVENT, "ends_at": "2026-03-10T03:00:00.000Z"})

        page = await client.get(f"/suggestions/{suggestion['id']}")
        await suggestion_sent(client, suggestion, **{"edit.ends_at": "2026-03-10T12:30"})
        [item] = await items(admin)
        shown = await client.get(f"/items/{item['id']}")

    assert '<input type="datetime-local" name="edit.ends_at" value="2026-03-10T12:00">' in page.text
    assert item["ends_at"] == "2026-03-10T03:30:00.000Z"
    assert "<dt>ends_at</dt><dd>2026-03-10 12:30 +09:00</dd>" in shown.text


async def test_a_time_is_shown_and_read_in_asia_seoul(tmp_path):
    """D11: an instant is kept in UTC and shown in Asia/Seoul; a field left as drawn keeps the instant to the millisecond."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        kept = await proposed(admin, artifact_id, {**TASK, "title": "Kept", "due_at": "2027-03-16T14:59:30.123Z"})
        typed = await proposed(admin, artifact_id, {**TASK, "title": "Typed", "due_at": "2027-03-10T05:00:00.000Z"})

        page = await client.get(f"/suggestions/{kept['id']}")
        await suggestion_sent(client, kept)
        await suggestion_sent(client, typed, **{"edit.due_at": "2027-03-16T23:59"})
        made = {item["title"]: item for item in await items(admin)}
        shown = await client.get(f"/items/{made['Kept']['id']}")

    assert '<input type="datetime-local" name="edit.due_at" value="2027-03-16T23:59">' in page.text and "+09:00" in page.text
    assert made["Kept"]["due_at"] == "2027-03-16T14:59:30.123Z"
    assert made["Typed"]["due_at"] == "2027-03-16T14:59:00.000Z"
    assert "<dt>due_at</dt><dd>2027-03-16 23:59 +09:00</dd>" in shown.text


@pytest.mark.parametrize(("typed", "written"), [
    ({"edit.title": "123"}, ("title", "123")),
    ({"edit.title": "null"}, ("title", "null")),
    ({"edit.fields.place_text": "301"}, ("fields", {"category": "club", "place_text": "301"})),
    ({"edit.fields.place_text": "true"}, ("fields", {"category": "club", "place_text": "true"})),
    ({"edit.body": "42"}, ("body", "42")),
    ({"edit.all_day": "false"}, ("all_day", False)),
])
async def test_a_field_the_contract_types_as_text_takes_what_is_typed_and_another_reads_json(tmp_path, typed, written):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, EVENT)

        _, answer = await suggestion_sent(client, suggestion, **typed)
        [item] = await items(admin)

    assert answer.status_code == 303 and item[written[0]] == written[1]


async def test_a_field_not_of_text_that_reads_as_no_json_is_sent_as_text_and_refused(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, EVENT)

        _, answer = await suggestion_sent(client, suggestion, **{"edit.all_day": "{bad"})

        assert answer.status_code == 409 and "schema" in answer.text and await items(admin) == []


async def test_a_patch_shows_each_key_as_the_item_has_it_now(tmp_path):
    """A text column's change carries a hash, not the old text, so the page reads the Item."""
    from campuslife_contracts import text_hash
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        item_id = new_id()
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id,
                                               "data": {**TASK, "body": "the <b>original</b> body"}}], admin.core.hub_device)
        suggestion = await proposed(admin, artifact_id, {"entity": "item", "id": item_id, "set": {
            "body": {"from_hash": text_hash("the <b>original</b> body"), "to": "new body"}}}, action="patch_item")

        page = await client.get(f"/suggestions/{suggestion['id']}")

    assert "now the &lt;b&gt;original&lt;/b&gt; body" in page.text


async def tag_form(client, item_id):
    page = await client.get(f"/items/{item_id}")
    return drawn(page.text, f"/items/{item_id}/tags")


async def an_item(admin, data=TASK):
    item_id = new_id()
    await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id, "data": data}],
                          admin.core.hub_device)
    return item_id


async def counts(admin):
    def counted(snap):
        tables = [name for (name,) in snap.execute("SELECT name FROM sqlite_master WHERE type = 'table'")]
        return {table: snap.execute(f'SELECT count(*) FROM "{table}"').fetchone()[0] for table in tables}
    return await admin.core.db.read(counted)


async def test_a_form_sent_again_with_other_values_says_it_was_sent_and_changes_nothing(tmp_path):
    """The back button gives the page with the ids it drew; what the second send says is not written."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        item_id = await an_item(admin)
        tags = await tag_form(client, item_id)
        capture = drawn((await client.get("/inbox")).text, f"/captures/{capture_id}/item")
        accept = drawn((await client.get(f"/suggestions/{suggestion['id']}")).text, f"/suggestions/{suggestion['id']}/accept")

        answers = []
        for action, form, first, second in [
            (f"/items/{item_id}/tags", tags, {"name": "alpha", "color": "#000000"}, {"name": "beta", "color": "#000000"}),
            (f"/captures/{capture_id}/item", capture, {"kind": "note", "title": "first"}, {"kind": "event", "title": "second"}),
            (f"/suggestions/{suggestion['id']}/accept", accept, {}, {"edit.title": "Other title"}),
        ]:
            await client.post(action, data={**form, **first}, headers=ORIGIN)
            answers.append(await client.post(action, data={**form, **second}, headers=ORIGIN))
        names = await admin.core.db.read(lambda snap: [json.loads(data)["name"] for (data,) in snap.execute("SELECT data FROM tags")])
        titles = sorted(item["title"] for item in await items(admin))
        created = (await row(admin, Entity.SUGGESTION, suggestion["id"]))["created_item_id"]

    assert [answer.status_code for answer in answers] == [200, 200, 200]
    assert all("sent before" in answer.text for answer in answers)
    assert [re.search(r"The first answer was: ([^.]*)\.", answer.text).group(1) for answer in answers] == ["applied", "applied; applied", "applied"]
    assert f'href="/items/{created}"' in answers[2].text
    assert names == ["alpha"] and titles == ["Read chapter 3", "Read chapter 3", "first"]


@pytest.mark.parametrize(("item_part", "tag_part", "status"), [
    ("nope", "{tag}", 400), ("{item}", "nope", 400), ("{item}", "{other}", 404),
])
async def test_removing_a_tag_the_item_does_not_have_is_refused_with_nothing_written(tmp_path, item_part, tag_part, status):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        await sent(client, f"/items/{item_id}", f"/items/{item_id}/tags", name="exam", color="#000000")
        [tag_id] = await admin.core.db.read(lambda snap: [identifier for (identifier,) in snap.execute("SELECT id FROM tags")])
        before = await counts(admin)

        path = f"/items/{item_part}/tags/{tag_part}/remove".format(item=item_id, tag=tag_id, other=new_id())
        answer = await client.post(path, data={"mutation_id": new_id()}, headers=ORIGIN)
        bad_id = await client.post(f"/items/{item_id}/tags/{tag_id}/remove", data={"mutation_id": "x"}, headers=ORIGIN)

        assert (answer.status_code, bad_id.status_code) == (status, 400)
        assert await counts(admin) == before


async def test_a_tag_form_needs_its_ids_a_name_and_a_color(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        form = await tag_form(client, item_id)
        before = await counts(admin)

        answers = [await client.post(f"/items/{item_id}/tags", data=data, headers=ORIGIN) for data in (
            {**form, "tag_id": "x", "name": "exam", "color": "#000000"},
            {**form, "name": "exam", "color": "red"},
            {**form, "name": "   ", "color": "#000000"},
        )]

        assert [answer.status_code for answer in answers] == [400, 400, 400]
        assert await counts(admin) == before


async def test_a_tag_name_is_stripped_kept_nfc_and_escaped(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)

        await sent(client, f"/items/{item_id}", f"/items/{item_id}/tags", name="  <b>exam</b>  ", color="#000000")
        [tag] = await admin.core.db.read(lambda snap: [json.loads(data) for (data,) in snap.execute("SELECT data FROM tags")])
        page = await client.get(f"/items/{item_id}")

    assert tag["name"] == "<b>exam</b>"
    assert "&lt;b&gt;exam&lt;/b&gt;" in page.text and "<b>exam</b>" not in page.text


async def test_an_item_of_a_capture_takes_a_stripped_nfc_title(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _ = await imported(admin, tmp_path)

        await sent(client, "/inbox", f"/captures/{capture_id}/item", kind="note", title=f"  {unicodedata.normalize('NFD', HOMEWORK)}  ")
        [item] = await items(admin)

    assert item["title"] == HOMEWORK


async def test_an_item_of_a_capture_the_hub_does_not_have_is_not_found(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _ = await imported(admin, tmp_path)
        form = drawn((await client.get("/inbox")).text, f"/captures/{capture_id}/item")
        before = await counts(admin)

        answer = await client.post(f"/captures/{new_id()}/item", data={**form, "kind": "note", "title": "t"}, headers=ORIGIN)

        assert answer.status_code == 404 and await counts(admin) == before


async def test_a_batch_the_applier_refuses_shows_each_answer(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _ = await imported(admin, tmp_path)
        form = drawn((await client.get("/inbox")).text, f"/captures/{capture_id}/item")
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": form["item_id"],
                                               "data": {**TASK, "title": "Taken"}}], admin.core.hub_device)

        answer = await client.post(f"/captures/{capture_id}/item", data={**form, "kind": "note", "title": "Mine"}, headers=ORIGIN)
        again = await client.post(f"/captures/{capture_id}/item", data={**form, "kind": "note", "title": "Mine"}, headers=ORIGIN)

        assert answer.status_code == 409 and "Not done" in answer.text
        assert [item["title"] for item in await items(admin)] == ["Taken"]
        assert again.status_code == 200 and "sent before" in again.text and f'href="/items/{form["item_id"]}"' not in again.text


MARKUP = "<i>x</i>"
SHEET = "<img src=x onerror=1>"
"""Markup a sheet name may carry: it may not hold a slash."""


async def test_what_a_capture_an_item_a_locator_and_a_conflicting_pair_carry_is_escaped(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, attachment, artifact_id = await grounds(admin, tmp_path)
        capture = await row(admin, Entity.CAPTURE, capture_id)
        await admin.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.CAPTURE, capture_id),
                                                         {**capture, "url": f"https://example.invalid/{MARKUP}", "user_note": MARKUP}))
        sha = attachment["blob_sha256"]
        first = await proposed(admin, artifact_id, {**TASK, "title": f"first {MARKUP}"}, [
            {"v": 1, "kind": "doc_path", "blob": sha, "heading_path": [MARKUP], "block_index": 0},
            {"v": 1, "kind": "sheet_range", "blob": sha, "sheet": SHEET, "a1": "A1"},
        ])
        await admin.core.db.write(lambda tx: suggestions.propose(
            tx, artifact_id, "create_item", {**TASK, "title": "second"}, [], conflicts_with=[first["id"]]))
        item_id = await an_item(admin, {**EVENT, "body": MARKUP, "fields": {"category": "club", "place_text": MARKUP}})

        pages = [await client.get("/inbox"), await client.get(f"/items/{item_id}")]
        _, decided = await submitted(client, "/inbox", "/inbox/decide", data=await chosen_form(client, [first], "chosen:accept"))
        pages.append(decided)

    for page in pages:
        assert MARKUP not in page.text and SHEET not in page.text
    assert pages[0].text.count("&lt;i&gt;x&lt;/i&gt;") == 5 and "&lt;img src=x onerror=1&gt;!A1" in pages[0].text
    assert pages[1].text.count("&lt;i&gt;x&lt;/i&gt;") == 2
    assert "first &lt;i&gt;x&lt;/i&gt;" in decided.text


async def test_the_inbox_draws_two_hundred_of_each_part_and_says_how_many_more(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        await admin.core.db.write(lambda tx: [suggestions.propose(tx, artifact_id, "create_item", {**TASK, "title": f"Task {n}"}, [])
                                              for n in range(review_admin.INBOX_ROWS + 1)])

        page = await client.get("/inbox", params={"show": "suggestions"})

    assert page.text.count('name="chosen"') == review_admin.INBOX_ROWS
    assert "1 more" in page.text


async def test_a_suggestion_of_an_action_this_hub_does_not_know_can_only_be_dismissed(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        newer = {**suggestion, "action": "split_item"}
        await admin.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.SUGGESTION, suggestion["id"]), newer))

        page = await client.get("/inbox")

    assert f'value="{suggestion["id"]}:dismiss"' in page.text and f'value="{suggestion["id"]}:accept"' not in page.text
    assert "this Hub can only dismiss it" in page.text


@pytest.mark.parametrize(("kind", "key", "text"), [
    ("event", "title", True), ("event", "body", True), ("event", "all_day", False), ("event", "due_at", False),
    ("event", "fields.place_text", True), ("event", "fields.url", True), ("event", "fields.category", True),
    ("event", "fields.organization_id", True), ("course", "fields.credits", False), ("course", "fields.schedule_slots", False),
    ("task", "fields.progress", True), ("task", "fields.reminders", False), ("event", "place_text", False), (None, "fields.url", False),
])
def test_a_key_is_text_as_the_contract_types_it_through_its_references(kind, key, text):
    assert review_admin.text_keys(kind)(key) is text


async def test_an_all_day_date_is_edited_as_its_json_not_as_a_time(tmp_path):
    """E13: with all_day the date columns are local_dates, which a datetime-local field cannot hold."""
    due = {"date": "2027-03-16", "tz": "Asia/Seoul"}
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, {**TASK, "all_day": True, "due_at": due})

        page = await client.get(f"/suggestions/{suggestion['id']}")
        await suggestion_sent(client, suggestion)
        [item] = await items(admin)

    assert '<input name="edit.due_at" value="{&quot;date&quot;: &quot;2027-03-16&quot;, &quot;tz&quot;: &quot;Asia/Seoul&quot;}">' in page.text
    assert item["due_at"] == due


@pytest.mark.parametrize(("instant", "field", "shown"), [
    ("0001-01-01T00:00:00.000Z", '<input type="datetime-local" name="edit.due_at" value="0001-01-01T08:27">', "0001-01-01 08:27 +08:27:52"),
    ("9999-12-31T14:59:59.999Z", '<input type="datetime-local" name="edit.due_at" value="9999-12-31T23:59">', "9999-12-31 23:59 +09:00"),
    ("9999-12-31T15:00:00.000Z", '<input name="edit.due_at" value="9999-12-31T15:00:00.000Z">', "9999-12-31T15:00:00.000Z"),
    ("9999-12-31T23:59:59.999Z", '<input name="edit.due_at" value="9999-12-31T23:59:59.999Z">', "9999-12-31T23:59:59.999Z"),
])
async def test_an_instant_at_either_end_of_the_contract_is_shown_in_seoul_or_as_it_is(tmp_path, instant, field, shown):
    """D11 shows instants in Asia/Seoul, and from 9999-12-31T15:00Z that is year 10000, which datetime cannot hold."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        created = await proposed(admin, artifact_id, {**TASK, "due_at": instant})
        item_id = await an_item(admin, {**TASK, "due_at": instant})
        patched = await proposed(admin, artifact_id, {"entity": "item", "id": item_id, "set": {
            "due_at": {"from": instant, "to": "2027-03-16T14:59:00.000Z"}}}, action="patch_item")

        pages = [await client.get(path) for path in (f"/suggestions/{created['id']}", f"/suggestions/{patched['id']}", f"/items/{item_id}")]

    assert [page.status_code for page in pages] == [200, 200, 200]
    assert field in pages[0].text
    assert f"now {shown}" in pages[1].text
    assert f"<dt>due_at</dt><dd>{shown}</dd>" in pages[2].text


DUE = "2027-03-16T14:59:00.000Z"


async def a_patch_of_due_at(admin, artifact_id, item=TASK, change=None):
    item_id = await an_item(admin, {**item, "due_at": DUE})
    return item_id, await proposed(admin, artifact_id, {"entity": "item", "id": item_id, "set": change or {
        "due_at": {"from": DUE, "to": "2027-03-23T14:59:00.000Z"}}}, action="patch_item")


@pytest.mark.parametrize("action", ["create_item", "patch_item"])
@pytest.mark.parametrize("typed", [
    "0001-01-01T05:00", "0001-01-01T08:27", "2027-02-30T10:00", "2027-03-16T24:00", "10000-01-01T00:00", "2027-03-16 23:59", "garbage",
])
async def test_a_time_typed_that_makes_no_instant_is_refused_and_clears_nothing(tmp_path, action, typed):
    """Before 0001-01-01T08:27:52 in Seoul's mean time there is no instant, and a date that does not exist is none."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        if action == "create_item":
            item_id, suggestion = None, await proposed(admin, artifact_id, {**TASK, "due_at": DUE})
        else:
            item_id, suggestion = await a_patch_of_due_at(admin, artifact_id)

        _, answer = await suggestion_sent(client, suggestion, **{"edit.due_at": typed})

        assert answer.status_code == 409
        assert (await row(admin, Entity.SUGGESTION, suggestion["id"]))["state"] == "open"
        assert [item["due_at"] for item in await items(admin)] == ([] if item_id is None else [DUE])


@pytest.mark.parametrize(("typed", "written", "shown"), [
    ("2027-03-16T23:59:30", "2027-03-16T14:59:00.000Z", "2027-03-16 23:59 +09:00"),
    ("2027-03-16T23:59:30.5", "2027-03-16T14:59:00.000Z", "2027-03-16 23:59 +09:00"),
    ("1900-01-01T09:00", "1900-01-01T00:32:08.000Z", "1900-01-01 09:00 +08:27:52"),
    ("0500-06-01T12:00", "0500-06-01T03:32:08.000Z", "0500-06-01 12:00 +08:27:52"),
    ("0001-01-01T08:28", "0001-01-01T00:00:08.000Z", "0001-01-01 08:28 +08:27:52"),
    ("9999-12-31T23:59", "9999-12-31T14:59:00.000Z", "9999-12-31 23:59 +09:00"),
])
async def test_a_typed_time_loses_its_seconds_and_reads_back_as_typed(tmp_path, typed, written, shown):
    """The typed minute is the one shown again, also where Seoul's offset had seconds (its mean time before 1908)."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, {**TASK, "due_at": DUE})

        _, answer = await suggestion_sent(client, suggestion, **{"edit.due_at": typed})
        [item] = await items(admin)
        page = await client.get(f"/items/{item['id']}")

    assert answer.status_code == 303 and item["due_at"] == written
    assert f"<dt>due_at</dt><dd>{shown}</dd>" in page.text


MARCH_16, MARCH_20 = {"date": "2027-03-16", "tz": "Asia/Seoul"}, {"date": "2027-03-20", "tz": "Asia/Seoul"}


@pytest.mark.parametrize(("item", "action", "proposal", "typed", "written"), [
    (None, "create_item", {**EVENT, "all_day": True, "starts_at": MARCH_16}, json.dumps(MARCH_20), {"all_day": True, "due_at": MARCH_20}),
    (None, "create_item", {**TASK, "all_day": False}, "2027-03-20T10:00", {"all_day": False, "due_at": "2027-03-20T01:00:00.000Z"}),
    ({**TASK, "all_day": True, "due_at": MARCH_16}, "patch_item", {"due_at": {"from": MARCH_16, "to": None}}, json.dumps(MARCH_20),
     {"all_day": True, "due_at": MARCH_20}),
    ({**TASK, "due_at": DUE}, "patch_item", {"all_day": {"from": None, "to": True}, "due_at": {"from": DUE, "to": None}},
     json.dumps(MARCH_20), {"all_day": True, "due_at": MARCH_20}),
    ({**TASK, "all_day": True, "due_at": MARCH_16}, "patch_item", {"all_day": {"from": True, "to": False}, "due_at": {"from": MARCH_16, "to": None}},
     "2027-03-20T10:00", {"all_day": False, "due_at": "2027-03-20T01:00:00.000Z"}),
])
async def test_a_date_takes_a_local_date_as_json_where_all_day_holds_and_a_seoul_time_where_not(tmp_path, item, action, proposal, typed, written):
    """E13: all_day makes starts_at and due_at local_dates. A create_item is drawn as it proposes all_day; a patch_item as
    it sets all_day, else as the Item has it."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        if item is not None:
            item_id = await an_item(admin, item)
            proposal = {"entity": "item", "id": item_id, "set": proposal}
        suggestion = await proposed(admin, artifact_id, proposal, action=action)

        page, answer = await suggestion_sent(client, suggestion, **{"edit.due_at": typed})
        [made] = await items(admin)

    assert ('type="datetime-local" name="edit.due_at"' in page.text) is (written["all_day"] is False)
    assert ('local_date, as {&quot;date&quot;: &quot;2027-03-16&quot;' in page.text) is written["all_day"]
    assert answer.status_code == 303
    assert {key: made.get(key) for key in written} == written


async def test_a_tag_form_sent_again_after_it_reused_a_tag_makes_no_tag_and_says_so(tmp_path):
    """The first send reused "exam", so it made no Tag; sent again as "beta" it must not make one now."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        first = await an_item(admin)
        await sent(client, f"/items/{first}", f"/items/{first}/tags", name="exam", color="#000000")
        second = await an_item(admin)
        form = await tag_form(client, second)
        reused = await client.post(f"/items/{second}/tags", data={**form, "name": "exam"}, headers=ORIGIN)
        before = await counts(admin)

        again = await client.post(f"/items/{second}/tags", data={**form, "name": "beta"}, headers=ORIGIN)
        names = await admin.core.db.read(lambda snap: [json.loads(data)["name"] for (data,) in snap.execute("SELECT data FROM tags")])

        assert reused.status_code == 303 and again.status_code == 200
        assert "not written" in again.text and "The first answer was: applied." in again.text
        assert f'<a href="/items/{second}">Open the Item</a>' in again.text
        assert names == ["exam"] and await counts(admin) == before


async def test_a_remove_form_sent_again_after_the_tag_was_added_back_leaves_it(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        await sent(client, f"/items/{item_id}", f"/items/{item_id}/tags", name="exam", color="#000000")
        [tag_id] = await admin.core.db.read(lambda snap: [identifier for (identifier,) in snap.execute("SELECT id FROM tags")])
        remove = f"/items/{item_id}/tags/{tag_id}/remove"
        form = drawn((await client.get(f"/items/{item_id}")).text, remove)
        removed = await client.post(remove, data=form, headers=ORIGIN)
        await sent(client, f"/items/{item_id}", f"/items/{item_id}/tags", name="exam", color="#000000")

        again = await client.post(remove, data=form, headers=ORIGIN)

        assert removed.status_code == 303 and again.status_code == 200 and "sent before" in again.text
        assert await row(admin, Entity.RELATION, f"item:{item_id}|tagged|tag:{tag_id}") is not None


async def test_a_capture_form_whose_first_send_stopped_after_the_item_writes_the_rest_and_leads_to_it(tmp_path):
    """Each Mutation of a batch is its own transaction, so a send can stop between the two; sent again, the Item is a
    duplicate and the evidence Relation is new, and the page must not say nothing was written."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _ = await imported(admin, tmp_path)
        form = drawn((await client.get("/inbox")).text, f"/captures/{capture_id}/item")
        typed = {"kind": "note", "title": "Handout notes"}
        await mutations.apply(admin.core.db, [{"mutation_id": form["item_mutation_id"], "op": "create", "entity": "item", "id": form["item_id"],
                                               "data": {**typed, "fields": {}}}], admin.core.hub_device)

        answer = await client.post(f"/captures/{capture_id}/item", data={**form, **typed}, headers=ORIGIN)
        relation = await row(admin, Entity.RELATION, f"item:{form['item_id']}|evidence|capture:{capture_id}")

    assert answer.status_code == 303 and answer.headers["location"] == f"/items/{form['item_id']}"
    assert relation is not None


@pytest.mark.parametrize("proposal", [EVENT, {**TASK, "body": "one line"}])
async def test_the_body_is_drawn_in_a_textarea_so_it_can_take_lines(tmp_path, proposal):
    """An input cannot take a line end: Enter sends the form, and a pasted one is taken out."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, proposal)

        page = await client.get(f"/suggestions/{suggestion['id']}")

    assert '<textarea name="edit.body"' in page.text and '<input name="edit.body"' not in page.text


COURSE = {"kind": "course", "title": "Synthetic course", "fields": {}}


@pytest.mark.parametrize(("proposal", "key", "typed"), [
    (COURSE, "fields.credits", "NaN"), (COURSE, "fields.credits", "Infinity"), (COURSE, "fields.credits", "-Infinity"),
    (COURSE, "fields.credits", "1e999"), (EVENT, "all_day", "NaN"), (EVENT, "all_day", "1e999"), (EVENT, "all_day", '"\\ud800"'),
    ({**EVENT, "all_day": True, "starts_at": MARCH_16}, "starts_at", '{"date": "2027-03-17", "date": "2027-03-18", "tz": "Asia/Seoul"}'),
    (EVENT, "all_day", "[" * 950 + "]" * 950), (EVENT, "all_day", "[" * 980 + "]" * 980), (EVENT, "all_day", "[" * 100000),
])
async def test_json_the_sync_api_would_not_read_is_sent_as_text_and_refused(tmp_path, proposal, key, typed):
    """As sync reads a body: no NaN or Infinity, no number past a double, no lone surrogate, no member twice, and no
    nesting past REVIEW_JSON_DEPTH, which the applier's checks would recurse through."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, proposal)

        _, answer = await suggestion_sent(client, suggestion, **{f"edit.{key}": typed})

        assert answer.status_code == 409 and "schema" in answer.text and await items(admin) == []


async def test_a_patch_takes_a_field_the_item_kind_types_as_text_as_typed(tmp_path):
    """Which fields are text comes from the kind of the Item the patch changes; the Suggestion does not say it."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        item_id = await an_item(admin, {**EVENT, "fields": {"category": "club", "place_text": "Hall"}})
        suggestion = await proposed(admin, artifact_id, {"entity": "item", "id": item_id, "set": {
            "fields.place_text": {"from": "Hall", "to": "Room 2"}}}, action="patch_item")

        _, answer = await suggestion_sent(client, suggestion, **{"edit.fields.place_text": "301"})

        assert answer.status_code == 303
        assert (await row(admin, Entity.ITEM, item_id))["fields"]["place_text"] == "301"


@pytest.mark.parametrize("name", ["exam", "beta"])
async def test_a_tag_form_whose_first_send_stopped_after_the_tag_adds_that_tag(tmp_path, name):
    """Each Mutation of the batch is its own transaction; sent again, the form ties the Item to the Tag it made."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        form = await tag_form(client, item_id)
        await mutations.apply(admin.core.db, [{"mutation_id": form["tag_mutation_id"], "op": "create", "entity": "tag", "id": form["tag_id"],
                                               "data": {"name": "exam", "color": "#000000"}}], admin.core.hub_device)

        answer = await client.post(f"/items/{item_id}/tags", data={**form, "name": name, "color": "#000000"}, headers=ORIGIN)
        names = await admin.core.db.read(lambda snap: [json.loads(data)["name"] for (data,) in snap.execute("SELECT data FROM tags")])

        assert answer.status_code == 303 and answer.headers["location"] == f"/items/{item_id}"
        assert await row(admin, Entity.RELATION, f"item:{item_id}|tagged|tag:{form['tag_id']}") is not None
        assert names == ["exam"]


async def test_two_tabs_adding_a_tag_of_one_name_at_once_make_one_tag(tmp_path, monkeypatch):
    """#10 decision 13: each send finds the name, then writes; held apart only by the lock, both would find none."""
    sending = review_admin.apply_as_hub
    both_found = asyncio.Barrier(2)

    async def after_both_looked(admin, batch):
        with contextlib.suppress(TimeoutError):
            await asyncio.wait_for(both_found.wait(), 0.5)
        return await sending(admin, batch)

    monkeypatch.setattr(review_admin, "apply_as_hub", after_both_looked)
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        first, second = await an_item(admin), await an_item(admin)
        forms = [(item_id, await tag_form(client, item_id)) for item_id in (first, second)]

        answers = await asyncio.gather(*(
            client.post(f"/items/{item_id}/tags", data={**form, "name": "exam", "color": "#000000"}, headers=ORIGIN) for item_id, form in forms
        ))
        tags = await admin.core.db.read(lambda snap: [json.loads(data)["id"] for (data,) in snap.execute("SELECT data FROM tags")])

        assert [answer.status_code for answer in answers] == [303, 303]
        assert len(tags) == 1
        assert all([await row(admin, Entity.RELATION, f"item:{item_id}|tagged|tag:{tags[0]}") for item_id in (first, second)])
