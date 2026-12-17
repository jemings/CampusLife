"""What of a JPEG photo leaves the Hub (#8 decision 14, widened by PR6c's review row 5): of the APPn and COM segments
only JFIF (APP0) and Adobe's colour transform (APP14), which a decoder reads, are kept. Every APP1 (EXIF and XMP, the
place and device they name), APP2 (an ICC colour profile), APP13 (IPTC: a city, a byline), comments and every other
APPn are taken out before a cloud send, and every other byte up to the end of the image is kept as it is, so the
picture the provider sees is the one taken; colours are read as sRGB without a profile.

The Hub does not decode the photo. It walks the markers: a segment is a marker and a length, and a scan's
entropy-coded bytes run until a marker that is neither a stuffed 0xFF nor a restart. Anything that does not walk to
an end of image is refused, so a photo is never sent with metadata that was not read past. exif_of walks the same
markers to read, not send, the EXIF of a photo (#8 PR6c decision 8).
"""

from __future__ import annotations

SOI = b"\xff\xd8"
APP1 = 0xE1
SOS = 0xDA
EOI = 0xD9
RESTARTS = range(0xD0, 0xD8)
APPS = range(0xE0, 0xF0)
COM = 0xFE
DECODED_APPS = frozenset({0xE0, 0xEE})
"""The APPn a decoder reads: JFIF (APP0) and Adobe's colour transform (APP14)."""
STANDALONE = frozenset({0x01, *RESTARTS})


class NotJpeg(ValueError):
    """Bytes that are not a whole JPEG image."""


def is_jpeg(data: bytes) -> bool:
    return data[:3] == b"\xff\xd8\xff"


def _scan_end(data: bytes, at: int) -> int:
    """Where the entropy-coded bytes that start at at end: the 0xFF of the marker after them."""
    while True:
        at = data.find(b"\xff", at)
        if at < 0 or at + 1 >= len(data):
            raise NotJpeg("the image ends inside a scan")
        following = data[at + 1]
        if following == 0x00 or following in RESTARTS:
            at += 2
        elif following == 0xFF:
            at += 1
        else:
            return at


def without_metadata(data: bytes) -> bytes:
    """data, a JPEG, with only the APPn a decoder reads (DECODED_APPS), no comment and nothing after its end of image;
    NotJpeg when it does not read as one."""
    if not is_jpeg(data):
        raise NotJpeg("not a JPEG: no start of image")
    kept = [SOI]
    at = len(SOI)
    while True:
        if at >= len(data) or data[at] != 0xFF:
            raise NotJpeg(f"no marker at byte {at}")
        while at + 1 < len(data) and data[at + 1] == 0xFF:
            at += 1
        if at + 1 >= len(data):
            raise NotJpeg("the image ends inside a marker")
        marker = data[at + 1]
        if marker == EOI:
            kept.append(data[at:at + 2])
            return b"".join(kept)
        if marker in STANDALONE:
            kept.append(data[at:at + 2])
            at += 2
            continue
        if marker == SOI[1]:
            raise NotJpeg("a second start of image before the end of the first")
        if at + 4 > len(data):
            raise NotJpeg("the image ends inside a segment's length")
        length = int.from_bytes(data[at + 2:at + 4], "big")
        end = at + 2 + length
        if length < 2 or end > len(data):
            raise NotJpeg(f"a segment at byte {at} runs past the image or has a length under 2")
        if marker != COM and (marker not in APPS or marker in DECODED_APPS):
            kept.append(data[at:end])
        at = end
        if marker == SOS:
            scan_end = _scan_end(data, at)
            kept.append(data[at:scan_end])
            at = scan_end


EXIF_HEADER = b"Exif\x00\x00"


def exif_of(data: bytes) -> bytes | None:
    """The TIFF bytes of data's first APP1 that holds EXIF, before its first scan (#8 PR6c decision 8); None when
    there is none, or when the markers do not walk to it."""
    if not is_jpeg(data):
        return None
    at = len(SOI)
    while at + 4 <= len(data) and data[at] == 0xFF:
        while at + 1 < len(data) and data[at + 1] == 0xFF:
            at += 1
        if at + 4 > len(data):
            return None
        marker = data[at + 1]
        if marker in STANDALONE:
            at += 2
            continue
        if marker in (SOS, EOI, SOI[1]):
            return None
        length = int.from_bytes(data[at + 2:at + 4], "big")
        end = at + 2 + length
        if length < 2 or end > len(data):
            return None
        if marker == APP1 and data[at + 4:at + 4 + len(EXIF_HEADER)] == EXIF_HEADER:
            return data[at + 4 + len(EXIF_HEADER):end]
        at = end
    return None
