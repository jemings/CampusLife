"""Wall-clock times in the contract's instant form (E13)."""

from __future__ import annotations

from datetime import UTC, date, datetime, timedelta
from zoneinfo import ZoneInfo

DISPLAY_ZONE = ZoneInfo("Asia/Seoul")
"""The zone instants are shown and typed in, and local dates are counted in (D11); there is no setting for it yet."""


EPOCH = datetime(1970, 1, 1, tzinfo=UTC)


def in_utc(moment: datetime) -> datetime | None:
    """moment, an aware wall-clock time, as an instant in UTC; None when that falls past what datetime holds (years 1
    to 9999), as 0001-01-01T00:00:00+09:00 does. For times read from outside (EXIF, a device's captured_at)."""
    try:
        return moment.astimezone(UTC)
    except OverflowError:
        return None


def from_unix_ms(ms: int) -> datetime | None:
    """The instant ms milliseconds from the Unix epoch; None past what datetime holds (a timeline anchor's wall_ms may
    be any int64)."""
    try:
        return EPOCH + timedelta(milliseconds=ms)
    except OverflowError:
        return None


def instant(moment: datetime) -> str:
    """YYYY-MM-DDTHH:MM:SS.sssZ in UTC."""
    return moment.astimezone(UTC).strftime("%Y-%m-%dT%H:%M:%S.") + f"{moment.microsecond // 1000:03d}Z"


def now_instant() -> str:
    return instant(datetime.now(UTC))


def display_day(value: str) -> date | None:
    """The day in DISPLAY_ZONE an instant falls on; None for what is not an instant, and for one past what datetime holds
    there, as Seoul's 9999-12-31T15:00:00.000Z, which falls in year 10000."""
    try:
        return datetime.strptime(value, "%Y-%m-%dT%H:%M:%S.%fZ").replace(tzinfo=UTC).astimezone(DISPLAY_ZONE).date()
    except (ValueError, OverflowError):
        return None
