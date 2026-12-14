"""What the provider sends cost (#8 decisions 9 and 26), read from the audit log: the one rule the gateway judges a
budget by and the costs page adds up. A send costs what its result says, else its estimate, since a send whose result
is missing (the Hub stopped during the call) may have been billed; one with neither costs nothing known.
"""

from __future__ import annotations

import json
from decimal import Decimal

from ..audit import AuditEvent
from ..db import Snapshot, Tx

SENDS = (
    "SELECT sent.details_json, (SELECT result.details_json FROM audit_log AS result"
    f" WHERE result.event = '{AuditEvent.PROVIDER_RESULT.value}'"
    "   AND json_extract(result.details_json, '$.call_id') = json_extract(sent.details_json, '$.call_id'))"
    f" FROM audit_log AS sent WHERE sent.event = '{AuditEvent.PROVIDER_SEND.value}' AND "
)
"""The sends and each one's result. The events are written into the statement, not bound, so the planner can take the
partial indexes migration 0014 put on audit_log for them; every call reads this in the one write transaction."""


def cost(sent: dict, result: dict | None) -> Decimal | None:
    """What one send cost: its result's cost, else its estimate; None when it has neither."""
    named = (result or {}).get("cost_usd") or sent.get("estimate_usd")
    return None if named is None else Decimal(named)


def spent(runner: Tx | Snapshot, *, since: str | None = None, job_key: str | None = None) -> Decimal:
    """What the sends since that instant, or of that job_key, cost."""
    if (since is None) == (job_key is None):
        raise TypeError("spending is read since an instant or for a job_key")
    if since is not None:
        rows = runner.execute(SENDS + "sent.at >= ?", (since,))
    else:
        rows = runner.execute(SENDS + "json_extract(sent.details_json, '$.job_key') = ?", (job_key,))
    total = Decimal(0)
    for sent, result in rows:
        each = cost(json.loads(sent), None if result is None else json.loads(result))
        total += each if each is not None else 0
    return total
