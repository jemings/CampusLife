"""What a page asking the user to approve a provider send shows and takes back (#8 decisions 9 and 20), shared by a
question's confirmation page (#11) and the Approvals page: the rows of an Estimate, the approval each denial takes,
and the amount a form names.
"""

from __future__ import annotations

from collections.abc import Mapping
from decimal import Decimal, InvalidOperation
from html import escape

from .providers.approvals import ApprovalKind
from .providers.gateway import DenyReason

APPROVED_BY = {DenyReason.CONFIRMATION_REQUIRED: ApprovalKind.CONFIRMATION, DenyReason.BUDGET_BLOCKED: ApprovalKind.BUDGET}
"""The denials a confirmation page approves, and the approval each takes."""


def estimate_rows(of: str) -> tuple[tuple[str, str], ...]:
    """The Estimate.to_json fields a page shows, with their labels, for a send of a question or a job."""
    return (
        ("provider", "Provider"), ("model", "Model"), ("bytes", "Bytes sent"), ("cost_usd", "This send, USD"),
        ("job_spent_usd", f"This {of} so far, USD"), ("month_spent_usd", "This month, USD"), ("monthly_budget_usd", "Monthly budget, USD"),
        ("job_cap_usd", f"Cap of one {of}, USD"),
    )


def estimate_table(shown: Mapping, of: str, extra: str = "") -> str:
    """An Estimate.to_json as a table, extra rows (HTML) after it."""
    rows = "".join(f"<tr><th>{label}</th><td>{escape(str(shown[name]) if shown.get(name) is not None else 'not set')}</td></tr>" for name, label in estimate_rows(of))
    return f"<table>{rows}{extra}</table>"


def form_amount(text: str) -> Decimal | None:
    """What the confirmation page drew to approve: an amount of at least 0 USD, or empty for a price not known."""
    if not text:
        return None
    try:
        amount = Decimal(text)
    except InvalidOperation:
        raise ValueError("not an amount") from None
    if not amount.is_finite() or amount < 0:
        raise ValueError("not an amount")
    return amount
