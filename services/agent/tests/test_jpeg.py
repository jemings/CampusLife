"""What of a photo leaves the Hub (#8 decision 14, and PR6c's review row 5): every APP1 segment, EXIF and XMP with the
GPS they carry, and every other segment a decoder does not read (IPTC, comments, colour profiles) is taken out before a
cloud send, and every byte that draws the picture is kept as it is. Synthetic JPEGs only."""

import pytest
from jpeg_files import APP0, DHT, DQT, EOI, EXIF, GPS_TEXT, SCAN, SECOND_SCAN, SOF0, SOF2, SOI, SOS, XMP, camera_photo, jpeg, pixels_of, segment

from campuslife_hub.jpeg import NotJpeg, is_jpeg, without_metadata


def app1_segments(data: bytes) -> int:
    return data.count(b"\xff\xe1")


def test_every_app1_is_taken_out_and_every_other_byte_is_kept_in_its_order():
    photo = camera_photo()

    sent = without_metadata(photo)

    assert app1_segments(photo) == 2 and GPS_TEXT in photo
    assert app1_segments(sent) == 0 and GPS_TEXT not in sent
    assert sent == SOI + APP0 + DQT + SOF0 + DHT + SOS + SCAN + EOI
    assert pixels_of(sent) == pixels_of(photo)


def test_an_app1_between_the_scans_of_a_progressive_jpeg_is_taken_out_and_both_scans_are_kept():
    photo = SOI + APP0 + DQT + SOF2 + DHT + SOS + SCAN + XMP + DHT + SOS + SECOND_SCAN + EOI

    sent = without_metadata(photo)

    assert sent == SOI + APP0 + DQT + SOF2 + DHT + SOS + SCAN + DHT + SOS + SECOND_SCAN + EOI


def test_only_the_segments_a_decoder_reads_are_kept():
    """JFIF (APP0) and Adobe's colour transform (APP14) are read by decoders; IPTC (APP13) with its city, comments
    (COM), an ICC profile (APP2) and every other APPn are not, and go nowhere."""
    adobe = segment(0xEE, b"Adobe\x00\x64\x00\x00\x00\x00\x01")
    others = [segment(marker, b"place " + bytes([marker])) for marker in range(0xE2, 0xEE)] + [segment(0xEF, b"vendor"), segment(0xFE, b"comment")]
    photo = jpeg(APP0, *others, adobe, DQT, SOF0, DHT)

    assert without_metadata(photo) == jpeg(APP0, adobe, DQT, SOF0, DHT)


def test_a_segment_between_the_scans_a_decoder_does_not_read_is_taken_out():
    photo = SOI + APP0 + DQT + SOF2 + DHT + SOS + SCAN + segment(0xFE, b"comment") + segment(0xED, b"IPTC") + DHT + SOS + SECOND_SCAN + EOI

    assert without_metadata(photo) == SOI + APP0 + DQT + SOF2 + DHT + SOS + SCAN + DHT + SOS + SECOND_SCAN + EOI


def test_what_follows_the_end_of_the_image_is_not_sent():
    """A phone may append more pictures after EOI (a multi-picture file), each with its own EXIF."""
    photo = jpeg(APP0, DQT, SOF0, DHT, trailer=camera_photo())

    sent = without_metadata(photo)

    assert sent == jpeg(APP0, DQT, SOF0, DHT)
    assert GPS_TEXT not in sent


def test_a_photo_without_metadata_goes_as_it_is():
    photo = jpeg(APP0, DQT, SOF0, DHT)

    assert without_metadata(photo) == photo


@pytest.mark.parametrize("data", [
    b"\x89PNG\r\n\x1a\n" + b"\x00" * 16,
    b"",
    SOI,
    SOI + APP0[:3],
    SOI + segment(0xE0, b"JFIF")[:-2],
    SOI + APP0 + DQT + SOF0 + DHT + SOS + SCAN,
    SOI + b"\x00\x00" + APP0 + DQT + SOS + SCAN + EOI,
    SOI + b"\xff\xe0\x00\x01" + DQT + SOS + SCAN + EOI,
], ids=["png", "empty", "only SOI", "a cut marker", "a cut segment", "no EOI", "junk between segments", "a length under 2"])
def test_what_is_not_a_whole_jpeg_is_refused_rather_than_sent_unread(data):
    with pytest.raises(NotJpeg):
        without_metadata(data)


def test_a_jpeg_is_known_by_its_first_marker():
    assert is_jpeg(camera_photo())
    assert not is_jpeg(b"\x00\x00\x00\x18ftypheic")
    assert not is_jpeg(b"")
