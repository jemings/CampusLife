"""Synthetic EXIF for the tests: TIFF bytes with real IFDs (#8 PR6c decision 8), laid out as a camera writes them, and
JPEGs that carry them in APP1. Every value is made up, the GPS text included.

tiff() lays out IFD0 at byte 8, then the Exif IFD when there is one, then the values longer than four bytes; IFD0
points to the Exif IFD through tag 0x8769 unless exif_at names another offset.
"""

from __future__ import annotations

import struct

from jpeg_files import APP0, DHT, DQT, SOF0, jpeg, segment

ASCII, SHORT, LONG = 2, 3, 4
IMAGE_DESCRIPTION = 0x010E
EXIF_IFD = 0x8769
GPS_IFD = 0x8825
DATE_TIME_ORIGINAL = 0x9003
OFFSET_TIME_ORIGINAL = 0x9011
GPS_TEXT = b"GPSLatitude 37.0000N GPSLongitude 127.0000E"


def ascii_(text: str | bytes) -> bytes:
    return (text.encode() if isinstance(text, str) else text) + b"\x00"


def tiff(ifd0: list[tuple[int, int, int, bytes]], exif: list[tuple[int, int, int, bytes]] | None = None, *, little=False,
         exif_at: int | None = None, ifd0_next: int = 0, exif_next: int = 0) -> bytes:
    """A TIFF of IFD0's entries and, when given, an Exif IFD's: each entry (tag, type, count, value)."""
    order = "<" if little else ">"
    head = (b"II" if little else b"MM") + struct.pack(order + "HI", 42, 8)
    first = list(ifd0) + ([(EXIF_IFD, LONG, 1, None)] if exif is not None else [])
    exif_offset = 8 + 2 + 12 * len(first) + 4
    data_offset = exif_offset + (2 + 12 * len(exif) + 4 if exif is not None else 0)
    data = bytearray()

    def entry(tag: int, kind: int, count: int, value: bytes | None) -> bytes:
        if value is None:
            value = struct.pack(order + "I", exif_offset if exif_at is None else exif_at)
        if len(value) <= 4:
            field = value.ljust(4, b"\x00")
        else:
            field = struct.pack(order + "I", data_offset + len(data))
            data.extend(value + (b"\x00" if len(value) % 2 else b""))
        return struct.pack(order + "HHI", tag, kind, count) + field

    def ifd(entries, next_offset: int) -> bytes:
        return struct.pack(order + "H", len(entries)) + b"".join(entry(*each) for each in entries) + struct.pack(order + "I", next_offset)

    body = ifd(first, ifd0_next) + (ifd(exif, exif_next) if exif is not None else b"")
    return head + body + bytes(data)


def taken(at: str = "2026:03:02 09:32:00", offset: str | None = "+09:00", *, little=False) -> bytes:
    """A camera's TIFF: GPS text in IFD0, and the time the photo was taken (and its offset) in the Exif IFD."""
    exif = [(DATE_TIME_ORIGINAL, ASCII, len(ascii_(at)), ascii_(at))]
    if offset is not None:
        exif.append((OFFSET_TIME_ORIGINAL, ASCII, len(ascii_(offset)), ascii_(offset)))
    return tiff([(IMAGE_DESCRIPTION, ASCII, len(ascii_(GPS_TEXT)), ascii_(GPS_TEXT))], exif, little=little)


def exif_jpeg(tiff_bytes: bytes) -> bytes:
    """A photo whose APP1 holds tiff_bytes as its EXIF, before the image's own segments."""
    return jpeg(segment(0xE1, b"Exif\x00\x00" + tiff_bytes), APP0, DQT, SOF0, DHT)
