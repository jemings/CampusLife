"""What the local UI calls a file that came without a name, as a phone's photo does (#288): a Hub that received it from
a paired phone over the sync API, and the pages of its admin listener."""

import contextlib
import hashlib
import json
import re
import sqlite3
from contextlib import asynccontextmanager
from urllib.parse import unquote

import httpx
import pytest

from jpeg_files import camera_photo
from lecture_harness import admin_client, form_of, lecture_hub
from lecture_harness import new_id as hub_id
from media_files import box, ftyp, movie, wav
from png_files import picture
from sim_device import SimDevice, sim_hub
from test_admin import BASE, ORIGIN, PORT, TOKEN, log_in

from campuslife_hub import changes, mutations
from campuslife_hub.admin import Admin, create_app
from campuslife_hub.admin_auth import AdminAuth
from campuslife_hub.job_runner import JobContext, JobRunner
from campuslife_hub.pipelines import default_registry
from campuslife_hub.providers import Capability
from campuslife_hub.redaction import Redactor

PHOTO = "사진 2026-12-30 14.12.33.png"
HEIC = box(b"ftyp", b"heic", bytes(4))
AVIF = box(b"ftyp", b"avif", bytes(4), b"avif", b"mif1")


class Received:
    """A Hub, a phone paired with it, and a browser at its local UI."""

    def __init__(self, hub, phone, admin, browser):
        self.hub, self.phone, self.admin, self.browser = hub, phone, admin, browser

    async def sent(self, *files, created_at="2026-12-30T05:12:40.000Z", origin="camera", about=None) -> list[str]:
        """One Capture of files, each its bytes and the members that differ from a camera photo's, sent over the wire and read
        by the Hub's jobs; the Attachments' ids."""
        attachments = [
            {"id": self.hub.new_id(), "blob_sha256": hashlib.sha256(data).hexdigest(), "role": "photo", "declared_mime": "image/jpeg",
             "captured_at": "2026-12-30T05:12:33.123Z", "captured_at_precision": "exact", "cloud_policy": "local_only"} | members
            for data, members in files
        ]
        attachments = [{name: value for name, value in each.items() if value is not None} for each in attachments]
        self.phone.originals.update((hashlib.sha256(data).hexdigest(), data) for data, _ in files)
        self.phone._queue({"mutation_id": self.hub.new_id(), "op": "capture.commit", "capture": {
            "id": self.hub.new_id(), "created_at": created_at, "origin": {"type": origin},
            "links": [{"type": "about", "to": about}] if about else [], "attachments": attachments}})
        for _ in range(4):
            await self.phone.sync()
        assert not self.phone.outbox and not self.phone.rejected
        await self.admin.runner.run_due()
        return [each["id"] for each in attachments]

    async def page(self, path: str) -> str:
        response = await self.browser.get(path)
        assert response.status_code == 200, (path, response.status_code, response.text)
        return response.text

    async def downloaded_as(self, attachment: str) -> str:
        said = (await self.browser.get(f"/attachments/{attachment}/original")).headers["content-disposition"]
        return unquote(re.fullmatch(r"attachment; filename(?:\*=utf-8''(.+)|=\"(.+)\")", said).expand(r"\1\2"))

    async def called(self, path: str = "/") -> dict[str, str]:
        """The text of each link to an original on the page, by Attachment."""
        return dict(re.findall(r'<a href="/attachments/([^/"]+)/original">([^<]*)</a>', await self.page(path)))


@asynccontextmanager
async def receiving(tmp_path):
    async with sim_hub(tmp_path) as hub:
        phone = await SimDevice(hub, "phone").pair()
        core, redactor = hub.core, Redactor()
        runner = JobRunner(JobContext(core.db, core.blobs, default_registry(), core.layout.work))
        admin = Admin(core, runner, AdminAuth(TOKEN, redactor), redactor)
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=create_app(admin, port=PORT)), base_url=BASE) as browser:
            await log_in(browser)
            yield Received(hub, phone, admin, browser)


async def test_a_phones_photo_is_shown_and_downloaded_as_what_it_is_when_it_was_taken_in_seoul_and_the_type_of_its_bytes(tmp_path):
    async with receiving(tmp_path) as hub:
        [photo] = await hub.sent((picture(), {}))

        assert await hub.called() == {photo: PHOTO}
        assert await hub.downloaded_as(photo) == PHOTO


WINDOWS_FORBIDS = re.compile(r'[<>:"/\\|?*\x00-\x1f]|[ .]$')
UNNAMED = (
    (camera_photo(), {"declared_mime": "image/png"}, "사진 {}.jpg"),
    (HEIC, {}, "사진 {}.heic"),
    (AVIF, {"declared_mime": "image/avif"}, "사진 {}"),
    (b"\x00\x01 no picture", {}, "사진 {}"),
    (ftyp() + movie(), {"role": "audio_segment", "seq": 0, "declared_mime": "audio/mp4"}, "녹음 {}.m4a"),
    (b"synthetic shared text", {"role": "text", "declared_mime": "text/plain"}, "글 {}.txt"),
    (b"WScript.Echo('synthetic')", {"role": "file", "declared_mime": "text/javascript"}, "파일 {}.txt"),
    (b"%PDF-1.7 synthetic", {"role": "file", "declared_mime": "application/x-msdownload"}, "파일 {}.pdf"),
    (picture(5, 5), {"role": "file", "declared_mime": None}, "파일 {}.png"),
    (wav(), {"role": "file"}, "파일 {}.wav"),
    (ftyp(b"mp42") + movie(), {"role": "file", "declared_mime": "video/mp4"}, "파일 {}.mp4"),
    (b"\x00\x02 no known type", {"role": "file", "declared_mime": "application/x-msdownload"}, "파일 {}"),
)


async def test_a_made_name_says_what_the_file_is_and_the_type_its_bytes_are_of_whatever_the_client_declared(tmp_path):
    files = [(data, {"captured_at": f"2026-12-30T05:12:{second:02d}.000Z"} | members) for second, (data, members, _) in enumerate(UNNAMED)]
    expected = [name.format(f"2026-12-30 14.12.{second:02d}") for second, (*_, name) in enumerate(UNNAMED)]
    async with receiving(tmp_path) as hub:
        sent = await hub.sent(*files)

        assert await hub.called() == dict(zip(sent, expected, strict=True))
        assert [await hub.downloaded_as(each) for each in sent] == expected
    assert not [name for name in expected if WINDOWS_FORBIDS.search(name)]


async def test_a_file_the_hub_has_not_read_yet_has_no_extension_rather_than_the_one_its_client_declared(tmp_path):
    async with receiving(tmp_path) as hub:
        hub.admin.runner.run_due = nothing
        [file] = await hub.sent((b"%PDF-1.7 synthetic", {"role": "file", "declared_mime": "application/pdf"}))

        assert await hub.called() == {file: "파일 2026-12-30 14.12.33"}


async def test_a_photo_whose_original_is_missing_is_still_listed_without_an_extension(tmp_path):
    async with receiving(tmp_path) as hub:
        [photo] = await hub.sent((picture(), {}))
        original = hub.admin.core.blobs.path_of(hashlib.sha256(picture()).hexdigest())
        original.chmod(0o600)
        original.unlink()

        assert await hub.called() == {photo: "사진 2026-12-30 14.12.33"}


async def test_an_original_that_cannot_be_opened_leaves_the_page_up(tmp_path):
    async with receiving(tmp_path) as hub:
        [photo] = await hub.sent((picture(), {}))
        original = hub.admin.core.blobs.path_of(hashlib.sha256(picture()).hexdigest())
        original.chmod(0o600)
        original.unlink()
        original.mkdir()

        assert await hub.called() == {photo: "사진 2026-12-30 14.12.33"}


async def nothing():
    pass


@pytest.mark.parametrize(("captured_at", "name"), [
    ("2026-12-30T15:00:00.999Z", "사진 2026-12-31 00.00.00.png"),
    (None, "사진 2026-12-30 14.12.40.png"),
    ("9999-12-31T15:00:00.000Z", "사진 시각 모름.png"),
])
async def test_the_time_is_seouls_and_the_captures_where_the_file_has_none_and_said_to_be_unknown_past_what_a_date_holds(tmp_path, captured_at, name):
    async with receiving(tmp_path) as hub:
        [photo] = await hub.sent((picture(), {"captured_at": captured_at} | ({} if captured_at else {"captured_at_precision": None})))

        assert await hub.called() == {photo: name}


async def test_files_of_one_kind_and_second_are_numbered_in_the_order_they_were_taken(tmp_path):
    async with receiving(tmp_path) as hub:
        [third] = await hub.sent((picture(3), {"captured_at": "2026-12-30T05:12:33.900Z"}))
        first, second = await hub.sent((picture(1), {"captured_at": "2026-12-30T05:12:33.100Z"}), (picture(2), {"captured_at": "2026-12-30T05:12:33.500Z"}))
        [heard] = await hub.sent((wav(), {"role": "audio_segment", "seq": 0}))
        [named] = await hub.sent((picture(4), {"original_filename": "칠판.png"}))
        parts = await hub.sent(*((wav(seconds), {"role": "audio_segment", "seq": seq, "captured_at": None, "captured_at_precision": None}) for seq, seconds in enumerate((3, 4))),
                               created_at="2026-12-30T06:00:00.000Z", origin="record")

        assert await hub.called() == {
            first: "사진 2026-12-30 14.12.33.png", second: "사진 2026-12-30 14.12.33 (2).png", third: "사진 2026-12-30 14.12.33 (3).png",
            heard: "녹음 2026-12-30 14.12.33.wav", named: "칠판.png",
            parts[0]: "녹음 2026-12-30 15.00.00.wav", parts[1]: "녹음 2026-12-30 15.00.00 (2).wav"}
        assert await hub.downloaded_as(second) == "사진 2026-12-30 14.12.33 (2).png"


async def test_files_called_by_one_word_share_their_numbers_whatever_type_they_are_of(tmp_path):
    async with receiving(tmp_path) as hub:
        sent = await hub.sent((picture(), {"role": "file", "seq": 0}), (b"%PDF-1.7 synthetic", {"role": "file", "seq": 1}), (picture(2), {}))
        called = await hub.called()

        assert [called[each] for each in sent] == ["파일 2026-12-30 14.12.33.png", "파일 2026-12-30 14.12.33 (2).pdf", PHOTO]


async def test_files_without_a_time_of_their_own_are_numbered_by_their_captures_second(tmp_path):
    async with receiving(tmp_path) as hub:
        untimed = {"captured_at": None, "captured_at_precision": None}
        [first] = await hub.sent((picture(1), untimed), created_at="2026-12-30T05:12:40.000Z")
        [second] = await hub.sent((picture(2), untimed), created_at="2026-12-30T06:00:00.000Z")

        assert await hub.called() == {first: "사진 2026-12-30 14.12.40.png", second: "사진 2026-12-30 15.00.00.png"}


async def test_a_name_the_file_came_with_is_left_as_it_is(tmp_path):
    async with receiving(tmp_path) as hub:
        [file] = await hub.sent((picture(), {"original_filename": "3주차: 정렬?.jpeg"}))

        assert await hub.called() == {file: "3주차: 정렬?.jpeg"}
        assert await hub.downloaded_as(file) == "3주차: 정렬?.jpeg"


async def test_captures_shows_a_picture_in_the_browser_and_only_offers_the_download_of_what_it_does_not_show(tmp_path):
    async with receiving(tmp_path) as hub:
        photo, heic, page = await hub.sent((picture(), {"declared_mime": "image/png"}), (HEIC, {"declared_mime": "image/heic"}), (b"<script>alert(1)</script>", {"role": "file", "declared_mime": "text/html"}))
        captures = await hub.page("/")
        [(seen, named)] = re.findall(r'<a href="(/attachments/[^"]+/media)" aria-label="([^"]+) 보기">보기</a>', captures)
        shown = await hub.browser.get(seen)

        assert (seen, named) == (f"/attachments/{photo}/media", PHOTO) and set(await hub.called()) == {photo, heic, page}
        assert (shown.status_code, shown.headers["content-type"], shown.content) == (200, "image/png", picture())
        assert (shown.headers["content-security-policy"], shown.headers["x-content-type-options"]) == ("sandbox", "nosniff")
        assert [(await hub.browser.get(f"/attachments/{each}/media")).status_code for each in (heic, page)] == [415, 415]


async def test_captures_offers_no_look_at_a_recording(tmp_path):
    async with receiving(tmp_path) as hub:
        [heard] = await hub.sent((wav(), {"role": "audio_segment", "seq": 0, "declared_mime": "audio/wav"}))

        assert (await hub.browser.get(f"/attachments/{heard}/media")).status_code == 200
        assert "보기</a>" not in await hub.page("/")


async def test_captures_says_when_each_capture_was_taken_in_seoul(tmp_path):
    async with receiving(tmp_path) as hub:
        await hub.sent((picture(), {}), created_at="2026-12-30T15:04:05.678Z")
        captures = await hub.page("/")

    assert "<td>2026-12-31 00:04 +09:00</td>" in captures and "Asia/Seoul" in captures
    assert "15:04" not in captures


async def test_the_inbox_and_a_change_of_its_policy_name_a_photo_as_captures_does(tmp_path):
    async with receiving(tmp_path) as hub:
        [photo] = await hub.sent((picture(), {}))
        captures = await hub.browser.get("/")
        [action] = re.findall(r'action="(/captures/[^"]+/restrict)"', captures.text)
        changed = await hub.browser.post(action, data=form_of(captures, action) | {"to": "blocked"}, headers=ORIGIN)

        assert await hub.called("/inbox") == {photo: PHOTO}
        assert f"<li>{PHOTO}: made blocked" in await hub.page(changed.headers["location"])


async def test_an_items_evidence_and_a_search_name_the_files_they_rest_on_as_captures_does(tmp_path):
    async with receiving(tmp_path) as hub:
        photo, text = await hub.sent((picture(), {}), (b"synthetic shared text", {"role": "text", "declared_mime": "text/plain"}))
        note, blob = hub.hub.new_id(), f"blob:{hashlib.sha256(picture()).hexdigest()}"
        [made, *linked] = await mutations.apply(hub.hub.core.db, [
            {"mutation_id": hub.hub.new_id(), "op": "create", "entity": "item", "id": note, "data": {"kind": "note", "title": "합성 노트", "body": "", "fields": {}}},
            {"mutation_id": hub.hub.new_id(), "op": "create", "entity": "relation", "id": f"item:{note}|evidence|{blob}",
             "data": {"from": f"item:{note}", "type": "evidence", "to": blob}},
        ], hub.hub.core.hub_device)
        assert [made["result"], *(each["result"] for each in linked)] == ["applied", "applied"], linked

        await hub.admin.core.search.catch_up(hub.admin.core.db, hub.admin.core.blobs)

        assert await hub.called(f"/items/{note}") == {photo: PHOTO}
        assert await hub.called("/search?q=shared") == {text: "글 2026-12-30 14.12.33.txt"}


async def test_a_conflict_over_a_photo_names_it_as_captures_does(tmp_path):
    async with receiving(tmp_path) as hub:
        [photo] = await hub.sent((picture(), {}))
        [lost] = await mutations.apply(hub.hub.core.db, [
            {"mutation_id": hub.hub.new_id(), "op": "patch", "entity": "attachment", "id": photo, "set": {"cloud_policy": {"from": "cloud_allowed", "to": "blocked"}}},
        ], hub.hub.core.hub_device)
        assert lost["result"] == "conflict", lost

        assert f"attachment “{PHOTO}”" in await hub.page("/conflicts")


MADE = re.compile(r"(사진|녹음|글|파일) (\d{4}-\d\d-\d\d \d\d\.\d\d\.\d\d|시각 모름)")


async def test_a_made_name_is_on_the_pages_only_and_goes_to_no_provider_device_index_or_row(tmp_path):
    async with lecture_hub(tmp_path, inbox=True) as hub:
        session = await hub.session()
        recorded = await hub.recording(session, photos=[(camera_photo(), None)])
        texts = [{"id": hub_id(), "blob_sha256": await hub._put(data), "role": "file", "declared_mime": "text/plain", "cloud_policy": "cloud_allowed"}
                 for data in (b"synthetic handout", b"synthetic notice: the quiz is on 2026-03-09")]
        for text, links in zip(texts, ([{"type": "about", "to": f"item:{session}"}], []), strict=True):
            await hub._committed({"id": hub_id(), "created_at": "2026-03-02T00:20:00.000Z", "origin": {"type": "share"}, "links": links, "attachments": [text]})
        await hub.settle()
        async with admin_client(hub) as browser:
            pages = [(await browser.get(path)).text for path in ("/", "/inbox", f"/lectures/{session}")]
            await browser.post("/captures/reprocess", headers=ORIGIN)
            await hub.settle()
            await hub.core.search.catch_up(hub.core.db, hub.core.blobs)
            pages.append((await browser.get("/search?q=synthetic")).text)

        assert [len(MADE.findall(page)) > 0 for page in pages] == [True] * 4
        [note] = [payload for payload in hub.sent(Capability.GENERATE) if "(photo) " in str(payload)][:1]
        assert "(file) synthetic handout" in str(note)
        feed = await hub.core.db.read(lambda snap: changes.page(snap, 0, 500))
        assert recorded["attachments"][-1]["id"] in str(feed) and not MADE.search(json.dumps(feed, ensure_ascii=False))
        assert len(hub.provider.calls) > 4 and not MADE.search(str(hub.provider.calls))
        databases = list(hub.core.layout.root.rglob("*.sqlite3"))
        for database in databases:
            with contextlib.closing(sqlite3.connect(database)) as opened:
                tables = [name for (name,) in opened.execute("SELECT name FROM sqlite_master WHERE type = 'table' AND sql NOT LIKE '%VIRTUAL%'")]
                held = "".join(str(opened.execute(f'SELECT * FROM "{name}"').fetchall()) for name in tables)
            assert "synthetic" in held or "2026-03-02" in held
            assert not MADE.search(held), database

    # Only now: while the Hub runs, Windows lets nobody else read the files it holds locked.
    kept = {path: path.read_bytes() for path in hub.core.layout.root.rglob("*") if path.is_file()}
    assert databases and {*databases} <= kept.keys() and {camera_photo(), b"synthetic handout"} <= {*kept.values()}
    assert [path for path, data in kept.items() if MADE.search(data.decode("utf-8", "replace"))] == []
