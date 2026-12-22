"""The one place a provider call's cloud_policy is computed (D8, #8 decision 8): the minimum over what its inputs
trace back to, read at the call."""

import uuid

import pytest
from fake_provider import imported

from campuslife_hub import artifacts, jobs, policy, store
from campuslife_hub.artifacts import WEB_SNAPSHOT
from campuslife_hub.core import open_core
from campuslife_hub.jobs import JobSpec, Pipeline
from campuslife_hub.store import Entity, EntityRef

COURSE = "6f1e8a52-3b7c-4d2e-9a10-5c4b3a291801"
SESSION = "6f1e8a52-3b7c-4d2e-9a10-5c4b3a291802"


def course(policy_value=None, confirm=None):
    fields = {"default_cloud_policy": policy_value} if policy_value else {}
    if confirm is not None:
        fields["confirm_each_send"] = confirm
    return {"id": COURSE, "kind": "course", "schema_version": 1, "title": "자료구조", "fields": fields, "rev": 0}


def session():
    return {
        "id": SESSION, "kind": "lecture_session", "schema_version": 1, "title": "3주차",
        "fields": {"course_id": COURSE, "date": {"date": "2026-03-24", "tz": "Asia/Seoul"}}, "rev": 0,
    }


async def items(core, *rows):
    await core.db.write(lambda tx: [store.write(tx, EntityRef(Entity.ITEM, row["id"]), row) for row in rows])


async def effective(core, inputs):
    return await core.db.read(lambda snap: policy.effective_policy(snap, inputs))


async def test_the_strictest_input_decides(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        loose = await imported(core, tmp_path, b"handout", "cloud_allowed")
        middle = await imported(core, tmp_path, b"recording", "local_only")
        strict = await imported(core, tmp_path, b"private", "blocked")

        assert await effective(core, [loose]) == "cloud_allowed"
        assert await effective(core, [loose, middle]) == "local_only"
        assert await effective(core, [middle, strict, loose]) == "blocked"


async def test_one_blob_under_two_attachments_takes_the_stricter(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        once = await imported(core, tmp_path, b"same bytes", "cloud_allowed")
        again = await imported(core, tmp_path, b"same bytes", "local_only")

        assert once == again
        assert await effective(core, [once]) == "local_only"


async def test_no_input_and_an_input_without_a_policy_are_refused(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        with pytest.raises(ValueError):
            await effective(core, [])
        with pytest.raises(ValueError):
            await effective(core, [f"blob:{'9' * 64}"])
        with pytest.raises(ValueError):
            await effective(core, ["item:" + COURSE])
        with pytest.raises(ValueError):
            await effective(core, ["a" * 64])


async def test_a_blob_an_attachment_holds_and_an_artifact_made_from_a_stricter_input_takes_the_stricter(tmp_path):
    """D8's derived rule: the same bytes imported again under cloud_allowed do not loosen what they were made from."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        strict = (await imported(core, tmp_path, b"recording", "local_only")).removeprefix("blob:")
        note = await made(core, tmp_path, "note", (strict,), b"note text")
        again = await imported(core, tmp_path, b"note text", "cloud_allowed")

        assert again == f"blob:{note['content_blob']}"
        assert await effective(core, [again]) == "local_only"


async def test_one_input_without_a_policy_refuses_the_call_beside_inputs_with_one(tmp_path):
    """An input that reaches no policy is not left out: what it holds would go out under the others' policy."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        loose = await imported(core, tmp_path, b"handout", "cloud_allowed")

        with pytest.raises(ValueError):
            await effective(core, [loose, f"blob:{'9' * 64}"])
        with pytest.raises(ValueError):
            await effective(core, [f"artifact:{uuid.uuid4()}", loose])


async def test_a_stricter_policy_an_open_conflict_record_submitted_wins(tmp_path):
    """#18 decision 11: while a stricter wish waits in an open record, the Hub's own value may be too loose."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        [attachment_id] = await core.db.read(
            lambda snap: [row[0] for row in snap.execute("SELECT id FROM attachments WHERE blob_sha256 = ?", (handout.removeprefix("blob:"),))]
        )
        record = {"id": str(uuid.uuid4()), "entity_ref": f"attachment:{attachment_id}", "set": {"cloud_policy": {"from": "local_only", "to": "blocked"}}}
        await core.db.write(lambda tx: store.write(tx, EntityRef(Entity.CONFLICT_RECORD, record["id"]), record))

        assert await effective(core, [handout]) == "blocked"
        assert await effective(core, [f"attachment:{attachment_id}"]) == "blocked"


async def test_what_was_made_from_inputs_takes_their_strictest_policy(tmp_path):
    """D8's derived rule: an Artifact is as strict as the strictest of its inputs, through every step."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        loose = (await imported(core, tmp_path, b"handout", "cloud_allowed")).removeprefix("blob:")
        strict = (await imported(core, tmp_path, b"recording", "local_only")).removeprefix("blob:")
        first = await made(core, tmp_path, "transcribe", (strict,), b"transcript text")
        note = await made(core, tmp_path, "note", (loose, first["content_blob"]), b"note text")

        assert await effective(core, [f"blob:{first['content_blob']}"]) == "local_only"
        assert await effective(core, [f"artifact:{note['id']}"]) == "local_only"
        assert await effective(core, [f"blob:{note['content_blob']}"]) == "local_only"


async def made(core, tmp_path, job_type, inputs, content):
    path = tmp_path / f"{job_type}.out"
    path.write_bytes(content)
    blob = await core.blobs.put_file(path)
    job = await core.db.write(lambda tx: jobs.enqueue(tx, JobSpec(job_type, f"blob:{inputs[0]}", inputs), Pipeline(f"{job_type}-1")))
    return await core.db.write(lambda tx: artifacts.record(tx, job, job_type, blob.sha256))


@pytest.mark.parametrize(("course_default", "expected"), [("cloud_allowed", "cloud_allowed"), ("blocked", "blocked"), (None, "local_only")])
async def test_a_page_snapshot_takes_its_captures_course_default_else_the_global_one(tmp_path, course_default, expected):
    """#63: a snapshot's Blob has no Attachment; its policy input is the link Capture, which D8 resolves through the
    linked course's default, else local_only."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        await items(core, course(course_default), session())
        capture_id = str(uuid.uuid4())
        await core.db.write(lambda tx: link_capture(tx, capture_id))
        page = tmp_path / "page.html"
        page.write_bytes(b"<p>notice</p>")
        blob = await core.blobs.put_file(page)
        job = await core.db.write(lambda tx: jobs.enqueue(tx, JobSpec("web.snapshot", f"capture:{capture_id}", ()), Pipeline("web-1")))
        snapshot = await core.db.write(lambda tx: artifacts.record(tx, job, WEB_SNAPSHOT, blob.sha256, fetched={"final_url": "https://school.test/n", "media_type": "text/html"}))

        assert await effective(core, [f"capture:{capture_id}"]) == expected
        assert await effective(core, [f"blob:{snapshot['content_blob']}"]) == expected


def link_capture(tx, capture_id):
    store.write(tx, EntityRef(Entity.CAPTURE, capture_id), {"id": capture_id, "created_at": "2026-03-24T01:00:00.000Z", "origin": {"type": "import"}, "url": "https://school.test/n"})
    relation = str(uuid.uuid4())
    store.write(tx, EntityRef(Entity.RELATION, relation), {"id": relation, "type": "about", "from": f"capture:{capture_id}", "to": f"item:{SESSION}"})


async def test_the_courses_an_input_is_about_are_found_through_its_capture_and_session(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        await items(core, course(confirm=True), session())
        of_session = await imported(core, tmp_path, b"session handout", "cloud_allowed", links=[f"item:{SESSION}"])
        of_course = await imported(core, tmp_path, b"course handout", "cloud_allowed", links=[f"item:{COURSE}"])
        alone = await imported(core, tmp_path, b"club notice", "cloud_allowed")

        reached = await core.db.read(lambda snap: [[row["id"] for row in policy.courses_of(snap, [ref])] for ref in (of_session, of_course, alone)])

    assert reached == [[COURSE], [COURSE], []]


async def test_the_course_default_import_reads_is_the_one_policy_module_computes(tmp_path):
    """local_import resolves a new Attachment's policy through the same lookup (D8's resolution order)."""
    from campuslife_hub import local_import

    assert local_import.course_default_policy is policy.course_default_policy
    assert local_import.GLOBAL_DEFAULT_CLOUD_POLICY == policy.GLOBAL_DEFAULT_CLOUD_POLICY == "local_only"


def asks_for(tx, target, key, value):
    """An open ConflictRecord of target that asks for value under key (None: that it be removed)."""
    record = {"id": str(uuid.uuid4()), "entity_ref": target, "set": {key: {"from": None, "to": value}}}
    store.write(tx, EntityRef(Entity.CONFLICT_RECORD, record["id"]), record)
    return record


@pytest.mark.parametrize(("stored", "asked", "expected"), [
    ("cloud_allowed", ["blocked"], "blocked"), ("cloud_allowed", ["local_only"], "local_only"), ("cloud_allowed", [None], "local_only"),
    ("cloud_allowed", ["local_only", "blocked"], "blocked"), ("local_only", ["blocked"], "blocked"), (None, ["blocked"], "blocked"),
    ("local_only", ["cloud_allowed"], "local_only"), ("blocked", ["cloud_allowed"], "blocked"), ("blocked", [None], "blocked"),
    ("cloud_allowed", ["cloud_allowed"], "cloud_allowed"), (None, ["cloud_allowed"], None), (None, [], None),
])
async def test_a_course_default_is_made_no_looser_by_what_its_open_conflicts_ask_for(tmp_path, stored, asked, expected):
    """#228 decision 2, the rule of #187: a stricter value counts, a looser one does not, and a removal asks for the
    global default."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        await items(core, course(stored), session())
        records = await core.db.write(lambda tx: [asks_for(tx, f"item:{COURSE}", "fields.default_cloud_policy", each) for each in asked])
        capture_id = str(uuid.uuid4())
        await core.db.write(lambda tx: link_capture(tx, capture_id))

        for link in (COURSE, SESSION):
            assert await core.db.read(lambda snap: policy.course_default_policy(snap, [f"item:{link}"])) == expected
        assert await effective(core, [f"capture:{capture_id}"]) == (expected or "local_only")
        assert await effective(core, [f"item:{COURSE}"]) == (expected or "local_only")

        for record in records:
            settled = {"id": record["id"], "entity_ref": record["entity_ref"], "resolved": {"at": "2026-03-24T01:00:00.000Z", "mutation_id": record["id"]}}
            await core.db.write(lambda tx: store.write(tx, EntityRef(Entity.CONFLICT_RECORD, record["id"]), settled))
        assert await core.db.read(lambda snap: policy.course_default_policy(snap, [f"item:{COURSE}"])) == stored


async def test_an_open_conflict_over_another_field_of_a_course_does_not_change_its_default(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        await items(core, course("cloud_allowed"), session())
        await core.db.write(lambda tx: asks_for(tx, f"item:{COURSE}", "title", "blocked"))
        assert await core.db.read(lambda snap: policy.course_default_policy(snap, [f"item:{COURSE}"])) == "cloud_allowed"


@pytest.mark.parametrize(("asked", "expected"), [("blocked", "blocked"), (None, "local_only"), ("local_only", "local_only"), ("cloud_allowed", "cloud_allowed")])
async def test_a_conflict_over_a_course_with_no_default_counts_beside_a_course_that_allows(tmp_path, asked, expected):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        allowing = {**course("cloud_allowed"), "id": str(uuid.uuid4())}
        await items(core, course(None), allowing)
        await core.db.write(lambda tx: asks_for(tx, f"item:{COURSE}", "fields.default_cloud_policy", asked))
        links = [f"item:{COURSE}", f"item:{allowing['id']}"]
        assert await core.db.read(lambda snap: policy.course_default_policy(snap, links)) == expected


async def test_a_course_is_judged_with_the_files_a_call_names_and_asks_first_when_it_does(tmp_path):
    """#228 decision 3: item:<id> of a course is an input whose policy is the course's default, and of a lecture_session
    that of the course it is in; no other Item is one."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        await items(core, course("local_only", confirm=True), session())
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        assert await effective(core, [handout, f"item:{COURSE}"]) == "local_only"
        reached = await core.db.read(lambda snap: policy.traced(snap, [handout, f"item:{COURSE}"]))
        assert reached.blobs == {handout.removeprefix("blob:")}
        assert [each["id"] for each in await core.db.read(lambda snap: policy.courses_of(snap, [handout, f"item:{COURSE}"]))] == [COURSE]
        assert await effective(core, [handout, f"item:{SESSION}"]) == "local_only"
        shut = {**course("blocked"), "id": str(uuid.uuid4())}
        await items(core, shut, {**session(), "fields": {**session()["fields"], "course_id": shut["id"]}})
        assert await effective(core, [handout, f"item:{SESSION}"]) == "blocked"
        note = {"id": str(uuid.uuid4()), "kind": "note", "schema_version": 1, "title": "메모", "fields": {}, "rev": 0}
        await items(core, note)
        with pytest.raises(ValueError):
            await effective(core, [handout, f"item:{note['id']}"])


@pytest.mark.parametrize("gone", [COURSE, SESSION])
async def test_a_lecture_session_whose_course_or_itself_is_gone_reaches_no_policy(tmp_path, gone):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        await items(core, course("cloud_allowed"), session())
        await core.db.write(lambda tx: store.write(tx, EntityRef(Entity.ITEM, gone), None))
        with pytest.raises(policy.Untraced):
            await effective(core, [f"item:{SESSION}"])


async def snapshot_of(core, tmp_path, capture_id, page=b"<p>notice</p>"):
    path = tmp_path / f"page-{capture_id}.html"
    path.write_bytes(page)
    blob = await core.blobs.put_file(path)
    job = await core.db.write(lambda tx: jobs.enqueue(tx, JobSpec("web.snapshot", f"capture:{capture_id}", ()), Pipeline("web-1")))
    return await core.db.write(lambda tx: artifacts.record(tx, job, WEB_SNAPSHOT, blob.sha256, fetched={"final_url": "https://school.test/n", "media_type": "text/html"}))


def with_policy(tx, capture_id, value):
    ref = EntityRef(Entity.CAPTURE, capture_id)
    store.write(tx, ref, {**store.get(tx, ref), "cloud_policy": value})


def a_file(tx, capture_id, value, sha="ab" * 32):
    attachment = str(uuid.uuid4())
    store.write(tx, EntityRef(Entity.ATTACHMENT, attachment), {"id": attachment, "capture_id": capture_id, "blob_sha256": sha, "role": "file", "cloud_policy": value})
    return attachment


@pytest.mark.parametrize(("course_default", "explicit"), [
    (None, "cloud_allowed"), ("blocked", "cloud_allowed"), ("cloud_allowed", "blocked"), ("cloud_allowed", "local_only"),
])
async def test_a_link_captures_own_cloud_policy_is_its_policy_over_the_course_default(tmp_path, course_default, explicit):
    """#187 decision 1: the user's value on a Capture without Attachments is D8's explicit value, which wins over the
    course default either way (fixtures/policy/resolve); its snapshot takes it."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        await items(core, course(course_default), session())
        capture_id = str(uuid.uuid4())
        await core.db.write(lambda tx: link_capture(tx, capture_id))
        snapshot = await snapshot_of(core, tmp_path, capture_id)
        await core.db.write(lambda tx: with_policy(tx, capture_id, explicit))

        assert await effective(core, [f"capture:{capture_id}"]) == explicit
        assert await effective(core, [f"blob:{snapshot['content_blob']}"]) == explicit


@pytest.mark.parametrize(("files", "explicit", "expected"), [
    ("cloud_allowed", "local_only", "local_only"), ("local_only", "cloud_allowed", "local_only"), ("cloud_allowed", None, "cloud_allowed"),
])
async def test_a_capture_with_files_takes_the_strictest_of_them_and_its_own_value(tmp_path, files, explicit, expected):
    """#187 decision 2: the Capture, its snapshot and its file's own bytes all take min(Attachments, the Capture's value)."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        capture_id = str(uuid.uuid4())
        await core.db.write(lambda tx: link_capture(tx, capture_id))
        await core.db.write(lambda tx: a_file(tx, capture_id, files))
        snapshot = await snapshot_of(core, tmp_path, capture_id)
        if explicit:
            await core.db.write(lambda tx: with_policy(tx, capture_id, explicit))

        assert await effective(core, [f"capture:{capture_id}"]) == expected
        assert await effective(core, [f"blob:{snapshot['content_blob']}"]) == expected
        assert await effective(core, [f"blob:{'ab' * 32}"]) == expected


async def test_a_stricter_policy_an_open_record_of_a_capture_submitted_wins(tmp_path):
    """#187 decision 3, as #18 decision 11 for a file: the Capture's value may be looser than one the user asked for."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        capture_id = str(uuid.uuid4())
        await core.db.write(lambda tx: link_capture(tx, capture_id))
        await core.db.write(lambda tx: with_policy(tx, capture_id, "cloud_allowed"))
        record = {"id": str(uuid.uuid4()), "entity_ref": f"capture:{capture_id}", "set": {"cloud_policy": {"from": None, "to": "blocked"}}}
        await core.db.write(lambda tx: store.write(tx, EntityRef(Entity.CONFLICT_RECORD, record["id"]), record))

        assert await effective(core, [f"capture:{capture_id}"]) == "blocked"
