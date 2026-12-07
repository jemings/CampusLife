"""Synthetic JPEG files for the tests: the marker structure of a camera photo, with made-up tables and scan bytes.

A decoder would not draw them; the Hub never decodes a photo, it only walks the markers (#8 decision 14). Every
value here is made up, the GPS text included.
"""

from __future__ import annotations

SOI = b"\xff\xd8"
EOI = b"\xff\xd9"


def segment(marker: int, payload: bytes) -> bytes:
    return bytes([0xFF, marker]) + (len(payload) + 2).to_bytes(2, "big") + payload


APP0 = segment(0xE0, b"JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00")
EXIF = segment(0xE1, b"Exif\x00\x00MM\x00\x2a\x00\x00\x00\x08GPSLatitude 37.0000N GPSLongitude 127.0000E" + b"\x00" * 8)
XMP = segment(0xE1, b"http://ns.adobe.com/xap/1.0/\x00<x:xmpmeta>exif:GPSLatitude 37,0.0N</x:xmpmeta>")
DQT = segment(0xDB, b"\x00" + bytes(range(1, 65)))
SOF0 = segment(0xC0, b"\x08\x00\x10\x00\x10\x01\x01\x11\x00")
SOF2 = segment(0xC2, b"\x08\x00\x10\x00\x10\x01\x01\x11\x00")
DHT = segment(0xC4, b"\x00" + bytes([0, 1] + [0] * 14) + b"\x05")
SOS = segment(0xDA, b"\x01\x01\x00\x00\x3f\x00")
SCAN = b"\x12\x34\xff\x00\x56\xff\xd0\x78\x9a\xff\x00\xbc\xff\xd7\xde"
"""Entropy-coded bytes with a stuffed 0xFF and two restart markers, as a scan holds them."""
SECOND_SCAN = b"\x21\x43\xff\x00\x65\x87"
GPS_TEXT = b"GPSLatitude"


def jpeg(*segments: bytes, scan: bytes = SCAN, trailer: bytes = b"") -> bytes:
    """A baseline JPEG: SOI, the segments given, one scan and EOI, then trailer."""
    return SOI + b"".join(segments) + SOS + scan + EOI + trailer


def camera_photo() -> bytes:
    """A photo as a phone writes it: EXIF with GPS and XMP before the image's own segments."""
    return jpeg(EXIF, APP0, XMP, DQT, SOF0, DHT)


def pixels_of(photo: bytes) -> bytes:
    """What draws the picture: the tables and the scan, from the first DQT to EOI."""
    return photo[photo.index(DQT): photo.index(EOI) + len(EOI)]
