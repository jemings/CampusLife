"""#8 PR6c: an imported image (role file, a JPEG or a PNG by identify) about a lecture session is seen as a photo is
and read by its note (decision 7), without its metadata; and an image is placed on the session's recording by when
it was taken, worked out as the note is written (decision 8). Synthetic JPEGs, PNGs and EXIF, the fake provider."""

import threading
from decimal import Decimal

import pytest
from exif_files import GPS_TEXT, exif_jpeg, taken
from jpeg_files import APP0, DHT, DQT, SOF0, camera_photo, jpeg, segment
from fake_provider import FakeProvider
from lecture_harness import BOOT_NS, PHOTO_AT_NS, PHOTO_TEXT, WALL_MS, WHOLE_IMAGE, admin_client, answering, form_of, lecture_hub
from png_files import PLACE, picture, with_metadata
from test_admin import ORIGIN

from campuslife_hub import jobs, lectures
from campuslife_hub.image_time import image_time
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import IMAGE_DESCRIPTION, LECTURE_NOTE, NOTE, SEE
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.providers.approvals import ApprovalKind, approve

CITY = b"City Gwanak-gu, Seoul"
HEIC = b"\x00\x00\x00\x18ftypheic\x00\x00\x00\x00mif1heic" + b"\x00" * 32


def media_time(start_ms, end_ms, capture):
    return {"v": 1, "kind": "media_time", "capture": capture, "start_ms": start_ms, "end_ms": end_ms}


def whole(sha):
    return {"v": 1, "kind": "image_region", "blob": sha, "box": WHOLE_IMAGE}


def sha_of(capture, index=0):
    return capture["attachments"][index]["blob_sha256"]


def note_prompts(hub) -> list[str]:
    return [payload.text for payload in hub.sent(Capability.GENERATE)]


async def image(hub, session, data, *, name="board.jpg", mime="image/jpeg", policy="cloud_allowed"):
    return await hub.document(session, data, name=name, mime=mime, policy=policy)


async def test_an_imported_jpeg_is_seen_without_its_exif_and_read_by_the_note_as_a_file(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session)
        imported = await image(hub, session, exif_jpeg(taken()))
        await hub.settle()
        [seen] = await hub.jobs(SEE)
        [sent] = hub.sent(Capability.SEE)
        sends = await hub.sends(Capability.SEE)
        [described] = await hub.artifacts(IMAGE_DESCRIPTION)
        [note_job] = await hub.jobs(NOTE)
        [prompt] = note_prompts(hub)

    sha = sha_of(imported)
    assert (seen.subject_ref, seen.state) == (f"blob:{sha}", JobState.SUCCEEDED)
    assert sent.media_type == "image/jpeg" and GPS_TEXT not in sent.data and b"Exif" not in sent.data
    assert [send["inputs"] for send in sends] == [[f"blob:{sha}"]]
    assert described["subject_ref"] == f"blob:{sha}" and described["id"] in note_job.params["inputs"]
    assert f"(file board.jpg) {PHOTO_TEXT}" in prompt


async def test_an_imported_jpeg_goes_without_its_iptc_comments_and_colour_profile(tmp_path):
    """Row 5 of the PR6c review: of the segments before the picture only JFIF (APP0) and Adobe's colour transform
    (APP14), which a decoder reads, go; IPTC (APP13) naming a city, a comment, an ICC profile (APP2) and the rest stay."""
    adobe = segment(0xEE, b"Adobe\x00\x64\x00\x00\x00\x00\x01")
    data = jpeg(segment(0xE1, b"Exif\x00\x00" + taken()), APP0, segment(0xE2, b"ICC_PROFILE\x00\x01\x01" + bytes(16)),
                segment(0xED, b"Photoshop 3.0\x00" + CITY), segment(0xFE, b"made by " + CITY), segment(0xEF, b"vendor" + CITY), adobe, DQT, SOF0, DHT)
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session)
        await image(hub, session, data)
        await hub.settle()
        [sent] = hub.sent(Capability.SEE)

    assert sent.data == jpeg(APP0, adobe, DQT, SOF0, DHT)


async def test_an_image_is_stripped_off_the_hubs_event_loop(tmp_path, monkeypatch):
    """Row 3 of the PR6c review: reading a 20 MiB image whole is CPU work, so it runs in a thread, as a drawn page's
    check does (_page_image)."""
    threads = []

    def watched(strip):
        def run(data):
            threads.append(threading.current_thread() is threading.main_thread())
            return strip(data)
        return run

    monkeypatch.setattr(lectures.jpeg, "without_metadata", watched(lectures.jpeg.without_metadata))
    monkeypatch.setattr(lectures.png_meta, "without_metadata", watched(lectures.png_meta.without_metadata))
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session)
        await image(hub, session, camera_photo())
        await image(hub, session, with_metadata(), name="board.png", mime="image/png")
        await hub.settle()
        sent = hub.sent(Capability.SEE)

    assert len(sent) == 2 and threads == [False, False]


async def test_an_imported_png_is_seen_without_its_text_time_and_exif_chunks(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await image(hub, session, with_metadata(), name="diagram.png", mime="image/png")
        await hub.settle()
        [seen] = await hub.jobs(SEE)
        [sent] = hub.sent(Capability.SEE)
        [prompt] = note_prompts(hub)

    assert seen.state is JobState.SUCCEEDED
    assert (sent.media_type, sent.data) == ("image/png", picture())
    assert PLACE not in sent.data
    assert f"(file diagram.png) {PHOTO_TEXT}" in prompt


async def test_a_png_photo_is_seen_too(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        await hub.photos(await hub.session(), with_metadata())
        await hub.settle()
        [seen] = await hub.jobs(SEE)
        [sent] = hub.sent(Capability.SEE)

    assert seen.state is JobState.SUCCEEDED and (sent.media_type, sent.data) == ("image/png", picture())


@pytest.mark.parametrize(("data", "name"), [(with_metadata()[:-20], "cut.png"), (camera_photo()[:-30], "cut.jpg")])
async def test_an_image_that_is_not_whole_fails_as_corrupt_and_is_not_sent(tmp_path, data, name):
    async with lecture_hub(tmp_path) as hub:
        await image(hub, await hub.session(), data, name=name)
        await hub.settle()
        [seen] = await hub.jobs(SEE)

    assert (seen.state, seen.outcome_code) == (JobState.FAILED, OutcomeCode.CORRUPT)
    assert hub.sent(Capability.SEE) == []


async def test_a_photo_and_an_imported_file_of_the_same_bytes_are_seen_once(tmp_path):
    """D2: the same bytes are seen once, whichever role brought them."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        photo = camera_photo()
        recording = await hub.recording(session, photos=[(photo, PHOTO_AT_NS)])
        await image(hub, session, photo)
        await hub.settle()
        seen = await hub.jobs(SEE)
        sent = hub.sent(Capability.SEE)

    assert [job.subject_ref for job in seen] == [f"blob:{sha_of(recording, 2)}"]
    assert len(sent) == 1


async def test_an_imported_image_seen_first_and_the_same_photo_later_share_the_job(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        photo = camera_photo()
        await image(hub, session, photo)
        await hub.settle()
        await hub.recording(session, photos=[(photo, PHOTO_AT_NS)])
        await hub.settle()
        seen = await hub.jobs(SEE)

    assert len(seen) == 1 and len(hub.sent(Capability.SEE)) == 1


async def test_a_photo_of_one_session_and_the_same_bytes_imported_into_another_are_seen_once(tmp_path):
    """Within a session an input is a Blob once; across sessions the photo's and the file's SEE specs are the same."""
    async with lecture_hub(tmp_path) as hub:
        photo = camera_photo()
        await hub.recording(await hub.session(), photos=[(photo, PHOTO_AT_NS)])
        await hub.settle()
        await image(hub, await hub.session(title="4주차", date="2026-03-09"), photo)
        await hub.settle()
        seen = await hub.jobs(SEE)
        notes = await hub.jobs(NOTE)

    assert len(seen) == 1 and len(hub.sent(Capability.SEE)) == 1
    assert len(notes) == 2 and all(job.state is JobState.SUCCEEDED for job in notes)


async def test_the_same_bytes_allowed_as_a_photo_in_one_session_and_blocked_as_a_file_in_another_are_not_sent(tmp_path):
    """The reviewer's counterexample (PR6c review): one SEE job per Blob takes the strictest policy of its
    Attachments, so the allowing session does not decide for the blocking one."""
    async with lecture_hub(tmp_path) as hub:
        await hub.photos(await hub.session(), camera_photo())
        await image(hub, await hub.session(title="4주차", date="2026-03-09"), camera_photo(), name="same.jpg", policy="blocked")
        await hub.settle()
        [seen] = await hub.jobs(SEE)

    assert (seen.state, seen.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert hub.sent(Capability.SEE) == []


async def test_a_heic_file_is_not_seen_and_is_counted_as_unread(tmp_path):
    """Decision 7: HEIC and WEBP stay as they were; only a JPEG or a PNG is seen."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session)
        await image(hub, session, HEIC, name="board.heic", mime="image/heic")
        await hub.settle()
        seen = await hub.jobs(SEE)
        [note_job] = await hub.jobs(NOTE)
        left_out = await hub.left_out(note_job)

    assert seen == [] and left_out == (0, 1)


async def test_a_file_with_an_image_name_that_is_not_an_image_is_not_seen(tmp_path):
    """The bytes decide (identify), not the name or the declared type."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await image(hub, session, "판서 내용\n".encode(), name="board.jpg")
        await hub.settle()
        seen = await hub.jobs(SEE)

    assert seen == []


async def test_a_photo_of_text_role_is_not_seen(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.document(session, camera_photo(), name="board.jpg", mime="image/jpeg", role="text")
        await hub.settle()
        seen = await hub.jobs(SEE)

    assert seen == []


async def test_a_blocked_image_is_never_sent_and_the_note_leaves_it_out(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session)
        await image(hub, session, camera_photo(), policy="blocked")
        await hub.settle()
        [seen] = await hub.jobs(SEE)
        [note_job] = await hub.jobs(NOTE)
        left_out = await hub.left_out(note_job)
        sends = await hub.sends(Capability.SEE)

    assert (seen.state, seen.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert hub.sent(Capability.SEE) == [] and sends == []
    assert left_out == (1, 0)


async def test_a_local_only_image_let_go_from_the_session_page_is_seen_and_the_note_written_again(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session)
        imported = await image(hub, session, camera_photo(), policy="local_only")
        await hub.settle()
        [blocked] = await hub.jobs(SEE)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/allow-cloud")
            await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
        await hub.settle()
        [seen] = await hub.jobs(SEE)
        notes = await hub.artifacts(LECTURE_NOTE)
        prompt = note_prompts(hub)[-1]

    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert form[f"from:{imported['attachments'][0]['id']}"] == "local_only"
    assert (seen.id, seen.state) == (blocked.id, JobState.SUCCEEDED)
    assert len(notes) == 2 and f"(file board.jpg) {PHOTO_TEXT}" in prompt


async def test_a_local_only_image_is_offered_for_the_cloud_though_the_note_is_written_on_this_computer(tmp_path):
    """The note's provider takes the image's description, but the cloud route that sees it does not take the image."""
    async with lecture_hub(tmp_path, others=[FakeProvider(name="local", local=True, answer=answering())]) as hub:
        await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, Route("local", "fake-local-llm")))
        session = await hub.session()
        imported = await image(hub, session, camera_photo(), policy="local_only")
        await hub.settle()
        [held] = await hub.jobs(SEE)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/allow-cloud")

    assert (held.state, held.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert form[f"from:{imported['attachments'][0]['id']}"] == "local_only"


async def test_an_image_the_budget_held_back_is_seen_once_approved(tmp_path):
    async with lecture_hub(tmp_path, monthly_usd=Decimal("0")) as hub:
        session = await hub.session()
        await image(hub, session, camera_photo())
        await hub.settle()
        [blocked] = await hub.jobs(SEE)
        await hub.core.db.write(lambda tx: approve(tx, blocked.job_key, ApprovalKind.BUDGET, Decimal(blocked.estimate["approve_usd"]), at=hub.clock()))
        await hub.core.db.write(lambda tx: jobs.retry(tx, blocked.id, now=hub.clock()))
        await hub.settle()
        [seen] = await hub.jobs(SEE)

    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, OutcomeCode.BUDGET_BLOCKED)
    assert seen.state is JobState.SUCCEEDED
    assert len(hub.sent(Capability.SEE)) == 1


async def placed(tmp_path, data, *, photos=()):
    """The refs of the note's paragraph (NOTE_REPLY cites B:3 and B:5) in a session of a recording (from 00:30:00Z,
    170 s) and an image imported about it, the image's Blob and the recording's Capture id."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session, photos=photos)
        imported = await image(hub, session, data) if data is not None else None
        await hub.settle()
        [note] = await hub.artifacts(LECTURE_NOTE)
        body = await hub.body(note)
    return body["blocks"][1]["refs"], (sha_of(imported) if imported else sha_of(recording, 2)), recording["id"]


async def test_an_image_taken_during_the_recording_is_placed_on_it_by_its_exif_time(tmp_path):
    """09:31 in Seoul is 00:31Z, 60 s into the recording."""
    refs, sha, capture = await placed(tmp_path, exif_jpeg(taken("2026:03:02 09:31:00", "+09:00")))

    assert refs == [media_time(100_000, 140_000, capture), whole(sha), media_time(60_000, 60_000, capture)]


async def test_an_exif_time_without_an_offset_is_read_in_seoul(tmp_path):
    refs, sha, capture = await placed(tmp_path, exif_jpeg(taken("2026:03:02 09:30:30", None)))

    assert refs[-1] == media_time(30_000, 30_000, capture)


@pytest.mark.parametrize("at", ["2026:03:02 09:29:59", "2026:03:02 09:32:51", "2026:03:03 09:31:00"])
async def test_an_image_taken_outside_the_recording_is_not_placed_on_it(tmp_path, at):
    refs, sha, capture = await placed(tmp_path, exif_jpeg(taken(at, "+09:00")))

    assert refs == [media_time(100_000, 140_000, capture), whole(sha)]


async def test_an_image_without_a_time_is_not_placed(tmp_path):
    refs, sha, capture = await placed(tmp_path, picture())

    assert refs == [media_time(100_000, 140_000, capture), whole(sha)]


async def test_the_shutter_on_the_recording_wins_over_the_exif_time(tmp_path):
    """A photo taken during the recording carries its shutter's monotonic time (90 s in); its captured_at says 120 s
    and its EXIF 60 s."""
    refs, sha, capture = await placed(tmp_path, None, photos=[(exif_jpeg(taken("2026:03:02 09:31:00", "+09:00")), BOOT_NS + 90 * 10**9)])

    assert refs == [media_time(100_000, 140_000, capture), whole(sha), media_time(90_000, 90_000, capture)]


async def test_a_photo_taken_without_a_recording_is_placed_by_its_captured_at(tmp_path):
    """A camera Capture of its own: no shutter time on a recording, so its captured_at (00:32Z, 120 s in) places it."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session)
        camera = await hub.photos(session, camera_photo())
        await hub.settle()
        [note] = await hub.artifacts(LECTURE_NOTE)
        body = await hub.body(note)

    assert body["blocks"][1]["refs"][-1] == media_time(120_000, 120_000, recording["id"])
    assert whole(sha_of(camera)) in body["blocks"][1]["refs"]


async def test_the_session_page_says_when_an_images_time_is_not_exact(tmp_path):
    """Decision 8: the Hub's page alone says a place came from a time that is not exact (EXIF); a photo whose device
    stated an exact captured_at is not named, though its EXIF holds a time too, and neither is an image of a low time
    that has no place on a recording (row 6 of the PR6c review)."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session)
        camera = await hub.photos(session, exif_jpeg(taken("2026:03:02 09:31:30", "+09:00")))
        await image(hub, session, exif_jpeg(taken("2026:03:02 09:31:00", "+09:00")), name="exif.jpg")
        await image(hub, session, exif_jpeg(taken("2026:03:02 09:40:00", "+09:00")), name="after.jpg")
        await image(hub, session, camera_photo(), name="untimed.jpg")
        await hub.settle()
        async with admin_client(hub) as client:
            main = (await client.get(f"/lectures/{session}")).text.split("<main>")[1]

    said = main.split("시각이 부정확", 1)[1].split("</p>", 1)[0]
    assert "exif.jpg" in said and "after.jpg" not in said and "untimed.jpg" not in said and sha_of(camera)[:12] not in said


async def test_a_session_without_a_recording_says_nothing_of_inexact_times(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await image(hub, session, exif_jpeg(taken("2026:03:02 09:31:00", "+09:00")), name="exif.jpg")
        await hub.settle()
        async with admin_client(hub) as client:
            main = (await client.get(f"/lectures/{session}")).text.split("<main>")[1]

    assert "시각이 부정확" not in main


@pytest.mark.parametrize(("at", "offset"), [("0001:01:01 00:00:00", "+09:00"), ("0001:01:01 00:00:00", None), ("9999:12:31 23:59:59", "-05:00")])
async def test_an_exif_time_that_is_no_instant_leaves_the_image_untimed_and_the_note_written(tmp_path, at, offset):
    """Row 1 of the PR6c review (its counterexample): such an image is still seen, has no place, and neither the note
    nor the session page fails over it."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session)
        imported = await image(hub, session, exif_jpeg(taken(at, offset)), name="odd.jpg")
        await hub.settle()
        notes = await hub.jobs(NOTE)
        [made] = await hub.artifacts(LECTURE_NOTE)
        body = await hub.body(made)
        async with admin_client(hub) as client:
            status = (await client.get(f"/lectures/{session}")).status_code

    assert [job.state for job in notes] == [JobState.SUCCEEDED] and status == 200
    assert body["blocks"][1]["refs"][-1] == whole(sha_of(imported))


async def test_a_recording_anchored_past_any_instant_leaves_its_photo_placed_by_the_shutter(tmp_path):
    """An anchor's wall_ms may be any int64 (the schema's bound); a shutter is placed by the recording's own clock
    and the page still answers."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session, photos=[(camera_photo(), PHOTO_AT_NS)], anchors=[{"wall_ms": 2**62, "mono_ns": BOOT_NS}])
        await image(hub, session, exif_jpeg(taken("2026:03:02 09:31:00", "+09:00")), name="exif.jpg")
        await hub.settle()
        notes = await hub.jobs(NOTE)
        [made] = await hub.artifacts(LECTURE_NOTE)
        body = await hub.body(made)
        async with admin_client(hub) as client:
            status = (await client.get(f"/lectures/{session}")).status_code

    assert [job.state for job in notes] == [JobState.SUCCEEDED] and status == 200
    assert media_time(120_000, 120_000, recording["id"]) in body["blocks"][1]["refs"]


DRIFTED = {
    "boot_id": "b-1",
    "anchors": [{"wall_ms": WALL_MS, "mono_ns": BOOT_NS}, {"wall_ms": WALL_MS + 400_000, "mono_ns": BOOT_NS + 410_040 * 10**6}],
    "events": [{"type": kind, "mono_ns": BOOT_NS + ms * 10**6, "media_pos_ms": position} for kind, ms, position in (
        ("start", 0, 0), ("segment_open", 40, 0), ("pause", 100_040, 100_000), ("resume", 160_040, 100_000),
        ("segment_close", 360_040, 300_000), ("segment_open", 360_040, 300_000), ("interrupted", 400_040, 340_000),
        ("resume", 410_040, 350_000), ("stop", 500_040, 440_000), ("segment_close", 500_050, 440_000))],
}
"""The contracts' ANDROID timeline (test_timeline.py) with its wall clock set back 10.04 s at 410.04 s, as NTP may."""


def test_a_shutter_is_placed_by_its_recordings_own_clock_though_the_wall_clock_was_set_back():
    """Row 2 of the PR6c review: the shutter 210 s in is 149960 ms into the recording (position_at); read as a wall
    time and back through the anchor nearest that, it would be 139920."""
    capture = {"id": "capture-1", "timeline": DRIFTED}
    photo = lectures.Input({"role": "photo", "blob_sha256": "a" * 64, "captured_mono_ns": BOOT_NS + 210_000 * 10**6}, capture)

    assert lectures.image_places(photo, image_time(photo.attachment, b"", DRIFTED), [capture]) == [media_time(149_960, 149_960, "capture-1")]


async def test_an_exif_after_a_large_segment_is_still_read(tmp_path):
    """The head read for an image's time (IMAGE_HEAD_BYTES) holds an APP1 that 60 KB of colour profile come before."""
    data = jpeg(APP0, segment(0xE2, b"ICC_PROFILE\x00\x01\x01" + bytes(60_000)), segment(0xE1, b"Exif\x00\x00" + taken("2026:03:02 09:31:00", "+09:00")),
                DQT, SOF0, DHT)
    refs, _, capture = await placed(tmp_path, data)

    assert media_time(60_000, 60_000, capture) in refs
