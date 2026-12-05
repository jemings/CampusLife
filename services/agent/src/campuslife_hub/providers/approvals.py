"""What the user approved before a send (#8 decision 9): Hub-local rows in provider_approvals, never synced.

An approval is for one job_key, or for a request outside the job runner under a key of its own (#11's questions), and
covers that key's sends while what they cost in all stays within the estimate approved: a denial's
Estimate.approve_usd, the key's sends so far and the one denied. A NULL estimate approves sends the Hub cannot price,
and only those; an amount covers priced sends up to it, and never an unknown cost.
"""

from __future__ import annotations

import enum
from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal

from ..clock import instant
from ..db import Snapshot, Tx
from .settings import amount


class ApprovalKind(enum.StrEnum):
    CONFIRMATION = "confirmation"
    """A cloud send the user is asked about first: confirm_each_send, or a price the Hub does not know."""
    BUDGET = "budget"
    """A send past the monthly budget or the cap of one job."""


@dataclass(frozen=True)
class Approval:
    estimate_usd: Decimal | None
    approved_at: str

    def covers(self, total_usd: Decimal | None) -> bool:
        """Whether sends costing total_usd in all (None: not known) are within what was approved."""
        if total_usd is None:
            return self.estimate_usd is None
        return self.estimate_usd is not None and total_usd <= self.estimate_usd


def approve(tx: Tx, job_key: str, kind: ApprovalKind, estimate_usd: Decimal | None, *, at: datetime) -> None:
    """Approve kind for job_key up to estimate_usd; a later approval of the same kind replaces it."""
    if estimate_usd is not None and (not Decimal(estimate_usd).is_finite() or estimate_usd < 0):
        raise ValueError("an approved estimate is a finite amount of at least 0 USD")
    tx.execute(
        "INSERT INTO provider_approvals (job_key, kind, estimate, approved_at) VALUES (?, ?, ?, ?)"
        " ON CONFLICT (job_key, kind) DO UPDATE SET estimate = excluded.estimate, approved_at = excluded.approved_at",
        (job_key, ApprovalKind(kind).value, None if estimate_usd is None else str(estimate_usd), instant(at)),
    )


def approval(runner: Tx | Snapshot, job_key: str | None, kind: ApprovalKind) -> Approval | None:
    if job_key is None:
        return None
    row = runner.execute("SELECT estimate, approved_at FROM provider_approvals WHERE job_key = ? AND kind = ?", (job_key, ApprovalKind(kind).value)).fetchone()
    return None if row is None else Approval(amount(row[0]), row[1])
