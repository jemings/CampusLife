"""N, how many times a Blob's bytes went out to a provider outside the Hub (#8 decisions 30 and 31, D8 "이미 N회
전송됨(회수 불가)").

A Blob counts every external send whose inputs reached it: its own bytes and what was made of them (a transcript, a
photo's description, an AI note, an extraction), whatever the send's result, since a send that failed or never
answered may have gone out all the same. A send to a provider on this computer is not counted: nothing left. The
gateway records the Blobs in its send transaction, from the trace that judged the send (record), and the pages read
them here (of_blobs); so N never shrinks when what a send read is purged, and bytes imported again bring theirs back
(D2). The record is the Hub's own and no device syncs it (decision 29).
"""

from __future__ import annotations

from collections.abc import Iterable
from dataclasses import dataclass

from ..db import Snapshot, Tx

CHUNK = 500
"""Blobs read per query, well inside SQLite's limit on bound parameters."""


@dataclass(frozen=True)
class Sent:
    count: int
    """The external sends that reached the Blob."""
    providers: tuple[str, ...]
    """The providers they went to, by name, sorted."""
    last_at: str
    """When the last of them was written, an instant."""


def record(tx: Tx, call_id: str, blobs: Iterable[str]) -> None:
    """The Blobs an external send of call_id reached; written with its provider_send, in the same transaction."""
    for sha in sorted(set(blobs)):
        tx.execute("INSERT INTO provider_send_blobs (call_id, sha256) VALUES (?, ?)", (call_id, sha))


def of_blobs(runner: Tx | Snapshot, shas: Iterable[str]) -> dict[str, Sent]:
    """N of each of shas that any external send reached; a Blob none reached is left out."""
    wanted = sorted(set(shas))
    found: dict[str, Sent] = {}
    # From the Blob's rows to their sends, each found through an index: CROSS JOIN keeps that order, and the unary +
    # takes call_id's affinity off so audit_log_provider_sends_by_call (an index on an expression) can be searched.
    for start in range(0, len(wanted), CHUNK):
        part = wanted[start:start + CHUNK]
        rows = runner.execute(
            "SELECT reached.sha256, count(*), group_concat(DISTINCT json_extract(sends.details_json, '$.provider')), max(sends.at) "
            "FROM provider_send_blobs AS reached CROSS JOIN audit_log AS sends "
            "ON sends.event = 'provider_send' AND json_extract(sends.details_json, '$.call_id') = +reached.call_id "
            f"WHERE reached.sha256 IN ({', '.join('?' * len(part))}) GROUP BY reached.sha256",
            part,
        )
        for sha, count, providers, last_at in rows:
            found[sha] = Sent(count, tuple(sorted(providers.split(","))), last_at)
    return found
