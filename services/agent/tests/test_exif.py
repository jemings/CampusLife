"""#8 PR6c decision 8: the time a photo was taken, read from its EXIF by walking the TIFF IFDs; every offset is checked
against the bytes, an IFD is read once, and a value that does not read as the tag says is no time. Synthetic EXIF only."""

import struct
from datetime import UTC, datetime

import pytest
from exif_files import (
    ASCII, DATE_TIME_ORIGINAL, EXIF_IFD, IMAGE_DESCRIPTION, LONG, SHORT, ascii_, exif_jpeg, taken, tiff,
)
from jpeg_files import APP0, DHT, DQT, EXIF, SOF0, SOS, XMP, camera_photo, jpeg, segment

from campuslife_hub import exif
from campuslife_hub.jpeg import exif_of

SEOUL_0932 = datetime(2026, 3, 2, 0, 32, tzinfo=UTC)


def at(value: str, offset: str | None = None):
    entries = [(DATE_TIME_ORIGINAL, ASCII, len(ascii_(value)), ascii_(value))]
    if offset is not None:
        entries.append((OFFSET_TIME_ORIGINAL, ASCII, len(ascii_(offset)), ascii_(offset)))
    return tiff([], entries)


@pytest.mark.parametrize("little", [False, True])
def test_the_time_taken_is_read_with_its_offset_in_either_byte_order(little):
    assert exif.original_time(taken("2026:03:02 09:32:00", "+09:00", little=little)) == SEOUL_0932


def test_another_offset_moves_the_instant():
    assert exif.original_time(taken("2026:03:02 09:32:00", "-05:00")) == datetime(2026, 3, 2, 14, 32, tzinfo=UTC)


def test_a_time_without_an_offset_is_read_in_asia_seoul():
    """D11: a wall-clock time with no zone is read in the display zone."""
    assert exif.original_time(taken("2026:03:02 09:32:00", None)) == SEOUL_0932


def test_an_offset_that_does_not_read_as_one_is_left_out():
    assert exif.original_time(taken("2026:03:02 09:32:00", "+9")) == SEOUL_0932
    assert exif.original_time(taken("2026:03:02 09:32:00", "+24:00")) == SEOUL_0932


@pytest.mark.parametrize("value", ["0000:00:00 00:00:00", "2026:13:02 09:32:00", "2026:03:02 25:00:00", "2026-03-02 09:32:00", "    :  :     :  :  ", "2026:03:02"])
def test_a_time_that_does_not_read_as_one_is_none(value):
    assert exif.original_time(at(value)) is None


@pytest.mark.parametrize(("value", "offset"), [("0001:01:01 00:00:00", "+09:00"), ("0001:01:01 00:00:00", None), ("9999:12:31 23:59:59", "-05:00")])
def test_a_time_that_is_no_instant_in_utc_is_none(value, offset):
    """A calendar time at the edge of what a datetime holds whose offset moves it past that edge is no time."""
    assert exif.original_time(taken(value, offset)) is None


def test_the_edges_of_the_calendar_that_are_instants_are_read():
    assert exif.original_time(taken("0001:01:01 09:00:00", "+09:00")) == datetime(1, 1, 1, tzinfo=UTC)
    assert exif.original_time(taken("9999:12:31 18:59:59", "-05:00")) == datetime(9999, 12, 31, 23, 59, 59, tzinfo=UTC)


def test_no_exif_ifd_or_no_time_in_it_is_none():
    assert exif.original_time(tiff([(IMAGE_DESCRIPTION, ASCII, 3, b"ab\x00")])) is None
    assert exif.original_time(tiff([], [(IMAGE_DESCRIPTION, ASCII, 3, b"ab\x00")])) is None


def test_the_time_must_be_ascii_of_its_length():
    value = ascii_("2026:03:02 09:32:00")
    assert exif.original_time(tiff([], [(DATE_TIME_ORIGINAL, SHORT, len(value), value)])) is None
    assert exif.original_time(tiff([], [(DATE_TIME_ORIGINAL, ASCII, 4, value)])) is None
    unended = value[:-1] + b"!"
    assert exif.original_time(tiff([], [(DATE_TIME_ORIGINAL, ASCII, len(unended), unended)])) is None


def test_an_ifd_after_the_exif_ifd_is_not_read_as_exif():
    """The Exif IFD has no next IFD; one it points to holds no EXIF tags."""
    value = ascii_("2026:03:02 09:32:00")
    end = len(tiff([], [(IMAGE_DESCRIPTION, ASCII, 3, b"ab\x00")]))
    following = struct.pack(">H", 1) + struct.pack(">HHII", DATE_TIME_ORIGINAL, ASCII, len(value), end + 2 + 12 + 4) + struct.pack(">I", 0) + value
    after = tiff([], [(IMAGE_DESCRIPTION, ASCII, 3, b"ab\x00")], exif_next=end) + following
    in_it = tiff([], [(IMAGE_DESCRIPTION, ASCII, 3, b"ab\x00")], ifd0_next=end) + following
    assert exif.original_time(after) is None
    assert exif.original_time(in_it) is None


def test_an_exif_pointer_in_an_ifd_after_the_exif_ifd_is_not_followed():
    """Only IFD0 and the IFDs it chains to point to an Exif IFD; the Exif IFD's own chain is not walked."""
    value = ascii_("2026:03:02 09:32:00")
    end = len(tiff([], [(IMAGE_DESCRIPTION, ASCII, 3, b"ab\x00")]))
    pointing = struct.pack(">H", 1) + struct.pack(">HHII", EXIF_IFD, LONG, 1, end + 18) + struct.pack(">I", 0)
    holding = struct.pack(">H", 1) + struct.pack(">HHII", DATE_TIME_ORIGINAL, ASCII, len(value), end + 36) + struct.pack(">I", 0) + value
    via_ifd0 = tiff([], [(IMAGE_DESCRIPTION, ASCII, 3, b"ab\x00")], ifd0_next=end) + pointing + holding
    via_exif = tiff([], [(IMAGE_DESCRIPTION, ASCII, 3, b"ab\x00")], exif_next=end) + pointing + holding
    assert exif.original_time(via_ifd0) == SEOUL_0932
    assert exif.original_time(via_exif) is None


def test_a_value_whose_offset_runs_past_the_tiff_is_none():
    good = at("2026:03:02 09:32:00")
    cut = good[:-4]
    assert exif.original_time(cut) is None
    far = bytearray(good)
    entry = good.index(struct.pack(">H", DATE_TIME_ORIGINAL))
    far[entry + 8:entry + 12] = struct.pack(">I", 0xFFFFFFF0)
    assert exif.original_time(bytes(far)) is None


def test_an_ifd_whose_offset_is_past_the_tiff_is_none():
    assert exif.original_time(tiff([], [], exif_at=10_000)) is None
    assert exif.original_time(b"MM\x00\x2a" + struct.pack(">I", 10_000)) is None


def test_an_exif_ifd_that_points_back_to_ifd0_ends():
    """An IFD loop (the Exif IFD is IFD0 itself) is read once and ends with no time."""
    assert exif.original_time(tiff([], [(DATE_TIME_ORIGINAL, ASCII, 20, ascii_("2026:03:02 09:32:00"))], exif_at=8)) is None


def test_ifds_that_chain_back_to_themselves_end_and_the_time_is_still_read():
    looped = tiff([], [(DATE_TIME_ORIGINAL, ASCII, 20, ascii_("2026:03:02 09:32:00"))], ifd0_next=8)
    assert exif.original_time(looped) is not None
    self_exif = tiff([], [(DATE_TIME_ORIGINAL, ASCII, 20, ascii_("2026:03:02 09:32:00"))], exif_next=8 + 2 + 12 + 4)
    assert exif.original_time(self_exif) is not None


def test_an_ifd_of_more_entries_than_the_bound_is_not_read():
    many = [(IMAGE_DESCRIPTION, SHORT, 1, b"\x00\x01")] * (exif.MAX_ENTRIES + 1)
    assert exif.original_time(tiff(many, [(DATE_TIME_ORIGINAL, ASCII, 20, ascii_("2026:03:02 09:32:00"))])) is None


@pytest.mark.parametrize("claimed", [0xFFFF, 100])
def test_an_ifd_that_claims_more_entries_than_the_bytes_hold_is_not_read(claimed):
    good = bytearray(at("2026:03:02 09:32:00"))
    good[8:10] = struct.pack(">H", claimed)
    assert exif.original_time(bytes(good)) is None


def test_ifds_past_the_bound_of_a_chain_are_not_read():
    """IFD0 chains to empty IFDs; the one that points to the Exif IFD is read only within MAX_IFDS."""

    def chained(links: int) -> bytes:
        time = ascii_("2026:03:02 09:32:00")
        head = b"MM\x00\x2a" + struct.pack(">I", 8)
        ifds, at = b"", 8
        for _ in range(links):
            ifds += struct.pack(">HI", 0, at + 6)
            at += 6
        exif_at = at + 2 + 12 + 4
        ifds += struct.pack(">H", 1) + struct.pack(">HHII", EXIF_IFD, LONG, 1, exif_at) + struct.pack(">I", 0)
        data_at = exif_at + 2 + 12 + 4
        ifds += struct.pack(">H", 1) + struct.pack(">HHII", DATE_TIME_ORIGINAL, ASCII, 20, data_at) + struct.pack(">I", 0)
        return head + ifds + time

    assert exif.original_time(chained(exif.MAX_IFDS - 2)) == SEOUL_0932
    assert exif.original_time(chained(exif.MAX_IFDS - 1)) is None


@pytest.mark.parametrize("head", [b"", b"MM", b"XX\x00\x2a\x00\x00\x00\x08", b"MM\x00\x2b\x00\x00\x00\x08", b"II\x2a\x00\x08\x00"])
def test_bytes_that_are_not_a_tiff_are_none(head):
    assert exif.original_time(head) is None


def test_an_exif_ifd_pointer_of_the_wrong_type_or_count_is_not_followed():
    good = at("2026:03:02 09:32:00")
    assert good[10:12] == struct.pack(">H", EXIF_IFD) and exif.original_time(good) == SEOUL_0932
    as_text = good[:12] + struct.pack(">H", ASCII) + good[14:]
    as_two = good[:14] + struct.pack(">I", 2) + good[18:]
    assert exif.original_time(as_text) is None
    assert exif.original_time(as_two) is None


def test_the_exif_of_a_jpeg_is_its_first_app1_that_holds_exif():
    tiff_bytes = taken()
    assert exif_of(exif_jpeg(tiff_bytes)) == tiff_bytes
    assert exif_of(jpeg(XMP, APP0, DQT, SOF0, DHT)) is None
    assert exif_of(jpeg(APP0, DQT, SOF0, DHT)) is None


def test_an_app1_after_the_picture_starts_is_not_read():
    """EXIF comes before the first scan; an APP1 between scans or after them is not the photo's EXIF."""
    tiff_bytes = taken()
    exif_segment = segment(0xE1, b"Exif\x00\x00" + tiff_bytes)
    assert exif_of(jpeg(APP0, DQT, SOF0, DHT, SOS, exif_segment)) is None
    assert exif_of(jpeg(exif_segment, APP0, DQT, SOF0, DHT)) == tiff_bytes


def test_a_jpeg_that_does_not_walk_to_its_exif_has_none():
    photo = exif_jpeg(taken())
    assert exif_of(b"not a jpeg") is None
    assert exif_of(photo[:10]) is None
    assert exif_of(photo[:2] + b"\x00" + photo[3:]) is None


def test_the_tests_camera_photo_holds_no_tiff_time():
    """jpeg_files.EXIF is GPS text after a TIFF header: an IFD0 at 8 that does not read."""
    assert exif_of(camera_photo()) == EXIF[10:]
    assert exif.original_time(exif_of(camera_photo())) is None
