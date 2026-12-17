"""When a photo was taken, as its EXIF says (#8 PR6c decision 8): DateTimeOriginal and OffsetTimeOriginal of the Exif
IFD of a TIFF, the bytes a JPEG's APP1 holds after "Exif\\0\\0" (jpeg.exif_of).

The bytes come from outside, so the walk is bounded (boundary): every offset and length is checked against the
TIFF before it is read, an IFD is read at most once (a pointer back to one read before ends the walk there, so an
IFD loop ends), at most MAX_IFDS IFDs are read, and an IFD of more than MAX_ENTRIES entries is not read. A value
that does not read as its tag says (type, count, digits, calendar) is no value: a broken time is no time, and a
broken offset is no offset. Nothing here is stored; the time is worked out as a note is written.
"""

from __future__ import annotations

import re
import struct
from datetime import datetime, timedelta, timezone

from .clock import DISPLAY_ZONE, in_utc

ASCII = 2
LONG = 4
IFD = 13
EXIF_IFD = 0x8769
DATE_TIME_ORIGINAL = 0x9003
OFFSET_TIME_ORIGINAL = 0x9011
MAX_ENTRIES = 512
"""Not measured (측정하지 않은 값): a camera's IFDs hold tens of entries; past this an IFD is not read."""
MAX_IFDS = 8
"""IFD0, the IFDs it chains to and the Exif IFD: a camera's TIFF has three or four."""
TIME = re.compile(rb"([0-9]{4}):([0-9]{2}):([0-9]{2}) ([0-9]{2}):([0-9]{2}):([0-9]{2})")
OFFSET = re.compile(rb"([+-])([0-9]{2}):([0-9]{2})")
TYPE_SIZES = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 6: 1, 7: 1, 8: 2, 9: 4, 10: 8, 11: 4, 12: 8, 13: 4}


class _Tiff:
    def __init__(self, data: bytes) -> None:
        self.data = data
        self.order = {b"II": "<", b"MM": ">"}.get(data[:2])

    def unpack(self, form: str, at: int) -> tuple | None:
        if self.order is None:
            return None
        size = struct.calcsize(self.order + form)
        if at < 0 or at + size > len(self.data):
            return None
        return struct.unpack(self.order + form, self.data[at:at + size])

    def entries(self, at: int) -> tuple[list[tuple[int, int, int, int]], int] | None:
        """The (tag, type, count, where its value is) of the IFD at at, and the offset of the next IFD; None when the
        IFD is past the bound or the bytes."""
        counted = self.unpack("H", at)
        if counted is None or counted[0] > MAX_ENTRIES or at + 2 + 12 * counted[0] + 4 > len(self.data):
            return None
        found = []
        for index in range(counted[0]):
            here = at + 2 + 12 * index
            tag, kind, count = self.unpack("HHI", here)
            size = TYPE_SIZES.get(kind, 0) * count
            value_at = here + 8 if size <= 4 else self.unpack("I", here + 8)[0]
            found.append((tag, kind, count, value_at))
        (following,) = self.unpack("I", at + 2 + 12 * counted[0])
        return found, following

    def ascii(self, kind: int, count: int, value_at: int, length: int) -> bytes | None:
        """An ASCII value of length characters and its NUL, as the entry says; None when it is not one."""
        value = self.data[value_at:value_at + count]
        if kind != ASCII or count != length + 1 or len(value) != count or value[-1:] != b"\x00":
            return None
        return value[:-1]


def _exif_entries(tiff: _Tiff) -> dict[int, tuple[int, int, int]]:
    """The entries of the Exif IFDs reached from IFD0 and the IFDs it chains to, each IFD read once."""
    start = tiff.unpack("HI", 2)
    if start is None or start[0] != 42:
        return {}
    pending, seen, found = [(start[1], False)], set(), {}
    while pending and len(seen) < MAX_IFDS:
        at, is_exif = pending.pop(0)
        if at in seen:
            continue
        seen.add(at)
        read = tiff.entries(at)
        if read is None:
            continue
        entries, following = read
        for tag, kind, count, value_at in entries:
            if is_exif:
                found.setdefault(tag, (kind, count, value_at))
            elif tag == EXIF_IFD and kind in (LONG, IFD) and count == 1:
                pending.append((tiff.unpack("I", value_at)[0], True))
        if following and not is_exif:
            pending.append((following, False))
    return found


def _offset(tiff: _Tiff, entry: tuple[int, int, int] | None) -> timezone | None:
    value = None if entry is None else tiff.ascii(*entry, length=6)
    matched = None if value is None else OFFSET.fullmatch(value)
    if matched is None:
        return None
    sign, hours, minutes = matched.groups()
    if int(hours) > 23 or int(minutes) > 59:
        return None
    moved = timedelta(hours=int(hours), minutes=int(minutes))
    return timezone(-moved if sign == b"-" else moved)


def original_time(data: bytes) -> datetime | None:
    """When the photo was taken (DateTimeOriginal), as an instant in UTC: read at OffsetTimeOriginal when it has one,
    else in the display zone (D11, Asia/Seoul); None when the TIFF holds no time that reads as one, or one that is no
    instant in UTC (year 1 or 9999 moved past the calendar by its offset)."""
    tiff = _Tiff(data)
    if tiff.order is None:
        return None
    found = _exif_entries(tiff)
    taken = found.get(DATE_TIME_ORIGINAL)
    value = None if taken is None else tiff.ascii(*taken, length=19)
    matched = None if value is None else TIME.fullmatch(value)
    if matched is None:
        return None
    try:
        local = datetime(*(int(part) for part in matched.groups()))
    except ValueError:
        return None
    zone = _offset(tiff, found.get(OFFSET_TIME_ORIGINAL)) or DISPLAY_ZONE
    return in_utc(local.replace(tzinfo=zone))
