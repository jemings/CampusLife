"""When an image was taken (#8 PR6c decision 8), worked out as a note is written and never stored: the time of the
shutter on its own Capture's recording (captured_mono_ns read through that recording's anchors), else the
Attachment's captured_at at the precision it states, else the time its JPEG's EXIF holds (DateTimeOriginal, low);
else none. The shutter wins over everything else since it is read off the same clock as the recording; a shutter
read through an anchor whose wall-clock time is past what an instant holds is no time, rather than another source's.
A time that is no instant in UTC (clock.in_utc, clock.from_unix_ms) is none.
"""

from __future__ import annotations

from datetime import datetime

from campuslife_contracts.timeline import wall_at

from . import exif
from .clock import from_unix_ms, in_utc
from .jpeg import exif_of

EXACT = "exact"
LOW = "low"


def _instant(value: object) -> datetime | None:
    if not isinstance(value, str):
        return None
    try:
        moment = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    return in_utc(moment) if moment.tzinfo is not None else None


def image_time(attachment: dict, data: bytes, timeline: dict | None = None) -> tuple[datetime, str] | None:
    """When the image of attachment (its bytes data) was taken, and how exact that is: (instant in UTC, EXACT or
    LOW), or None. timeline is the recording timeline of the Attachment's own Capture, if it has one."""
    taken = attachment.get("captured_mono_ns")
    if isinstance(taken, int) and timeline is not None:
        at = from_unix_ms(wall_at(timeline, taken))
        return None if at is None else (at, EXACT)
    stated = _instant(attachment.get("captured_at"))
    if stated is not None:
        return stated, LOW if attachment.get("captured_at_precision") == LOW else EXACT
    tiff = exif_of(data)
    read = None if tiff is None else exif.original_time(tiff)
    return None if read is None else (read, LOW)
