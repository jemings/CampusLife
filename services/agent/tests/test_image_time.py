"""#8 PR6c decision 8: when an image was taken, worked out as a note is written and not stored. The shutter's
monotonic time on its own Capture's recording first, then the Attachment's captured_at, then the EXIF time; none
of them, no time. Synthetic EXIF only."""

from datetime import UTC, datetime

from exif_files import exif_jpeg, taken
from lecture_harness import BOOT_NS, WALL_MS, timeline
from jpeg_files import camera_photo
from png_files import picture

from campuslife_hub.image_time import EXACT, LOW, image_time

RECORDING = timeline([100_000, 70_000])
START = datetime.fromtimestamp(WALL_MS / 1000, UTC)
EXIF_0932 = datetime(2026, 3, 2, 0, 32, tzinfo=UTC)


def test_the_shutter_on_its_captures_recording_comes_first():
    photo = {"captured_mono_ns": BOOT_NS + 61 * 10**9, "captured_at": "2026-03-02T05:00:00.000Z", "captured_at_precision": "exact"}

    assert image_time(photo, exif_jpeg(taken("2026:03:02 09:32:00")), RECORDING) == (datetime(2026, 3, 2, 0, 31, 1, tzinfo=UTC), EXACT)


def test_without_its_captures_recording_the_shutter_is_not_read():
    photo = {"captured_mono_ns": BOOT_NS + 61 * 10**9, "captured_at": "2026-03-02T05:00:00.000Z"}

    assert image_time(photo, b"", None) == (datetime(2026, 3, 2, 5, 0, tzinfo=UTC), EXACT)


def test_captured_at_comes_before_the_exif_and_keeps_its_precision():
    data = exif_jpeg(taken("2026:03:02 09:32:00"))

    assert image_time({"captured_at": "2026-03-02T05:00:00.000Z", "captured_at_precision": "low"}, data) == (
        datetime(2026, 3, 2, 5, 0, tzinfo=UTC), LOW)


def test_the_exif_time_is_low():
    assert image_time({}, exif_jpeg(taken("2026:03:02 09:32:00"))) == (EXIF_0932, LOW)


def test_an_image_with_no_time_has_none():
    assert image_time({}, camera_photo()) is None
    assert image_time({}, picture()) is None
    assert image_time({}, b"") is None


def test_a_captured_at_that_does_not_read_as_an_instant_is_passed_over():
    assert image_time({"captured_at": "yesterday"}, exif_jpeg(taken("2026:03:02 09:32:00"))) == (EXIF_0932, LOW)


def test_a_shutter_on_a_recording_whose_anchor_is_past_any_instant_has_no_time():
    """The schema lets an anchor's wall_ms be any int64; a shutter read through one past year 9999 is no time."""
    far = {**RECORDING, "anchors": [{"wall_ms": 2**62, "mono_ns": BOOT_NS}]}
    photo = {"captured_mono_ns": BOOT_NS + 61 * 10**9, "captured_at": "2026-03-02T05:00:00.000Z", "captured_at_precision": "exact"}

    assert image_time(photo, exif_jpeg(taken("2026:03:02 09:32:00")), far) is None


def test_a_captured_at_that_is_no_instant_in_utc_is_passed_over():
    assert image_time({"captured_at": "0001-01-01T00:00:00+09:00"}, exif_jpeg(taken("2026:03:02 09:32:00"))) == (EXIF_0932, LOW)
