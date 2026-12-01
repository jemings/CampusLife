"""Wall-clock times in the contract's instant form (E13)."""

from __future__ import annotations

from datetime import UTC, date, datetime
from zoneinfo import ZoneInfo

DISPLAY_ZONE = ZoneInfo("Asia/Seoul")
"""The zone instants are shown and typed in, and local dates are counted in (D11); there is no setting for it yet."""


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
