"""A course's default cloud_policy saved from the Hub Item form (#8 decision 32(b), D8).

A save that makes the default cloud_allowed, where it was not, needs the box 이 과목은 녹음 처리 허용을 확인함: the Hub
refuses it unticked, whatever the form sends. Every save that changes the default is recorded in
course_default_policy_saves under its Mutation's id before the applier takes it, the confirmation with it, so the record
holds one row a form however often it is sent, and a default made cloud_allowed through the form always has its
confirmation. The page after the save reads that row and the applier's result of the same id: what changed, the
confirmation, and, when the default was made stricter, that the files already kept are not changed (D8: a course
default is what a new Attachment resolves to) with the way to the Captures page, where they are restricted.

A link Capture with no file takes the course default at each call (policy, #63), so for it a stricter default holds
at once; the warning is about files. A default a client device sets through sync does not pass this form and has no
row; the Item page says so for a cloud_allowed default without one.
"""

from __future__ import annotations

from dataclasses import dataclass
from html import escape

from campuslife_contracts.policy import CLOUD_POLICIES

from . import mutations
from .db import Snapshot, Tx
from .policy import GLOBAL_DEFAULT_CLOUD_POLICY

KEY = "fields.default_cloud_policy"
CONFIRM = "confirm_cloud"
"""The form's box; its value is yes."""
CONFIRM_LABEL = "이 과목은 녹음 처리 허용을 확인함"
NOT_APPLIED = "기존 자료에는 적용되지 않습니다(D8). Captures에서 막으세요"
CLOUD = "cloud_allowed"


class Unconfirmed(ValueError):
    """cloud_allowed sent without the box ticked."""


@dataclass(frozen=True)
class Save:
    mutation_id: str
    course_id: str
    from_policy: str | None
    """The default the page showed; None when the course had none (the global default, local_only)."""
    to_policy: str | None
    confirmed: bool
    at: str


def needs_confirmation(old: str | None, new: str | None) -> bool:
    return new == CLOUD and old != CLOUD


def tightened(old: str | None, new: str | None) -> bool:
    """Whether the default is now stricter, an absent one counting as the global default."""
    return CLOUD_POLICIES.index(new or GLOBAL_DEFAULT_CLOUD_POLICY) < CLOUD_POLICIES.index(old or GLOBAL_DEFAULT_CLOUD_POLICY)


def save_of(mutation_id: str, course_id: str, old: str | None, new: str | None, confirmed: bool, at: str) -> Save:
    """The save of one form; Unconfirmed when it makes the default cloud_allowed without the box."""
    if needs_confirmation(old, new) and not confirmed:
        raise Unconfirmed(f"{KEY}: cloud_allowed is saved only with the box {CONFIRM_LABEL} ticked; nothing was written.")
    return Save(mutation_id, course_id, old, new, needs_confirmation(old, new), at)


def record(tx: Tx, save: Save) -> None:
    """Keep the save once: the same form sent again keeps the first row."""
    tx.execute(
        "INSERT OR IGNORE INTO course_default_policy_saves (mutation_id, course_id, from_policy, to_policy, confirmed, at) VALUES (?, ?, ?, ?, ?, ?)",
        (save.mutation_id, save.course_id, save.from_policy, save.to_policy, int(save.confirmed), save.at),
    )


def _save(row: tuple) -> Save:
    mutation_id, course_id, old, new, confirmed, at = row
    return Save(mutation_id, course_id, old, new, bool(confirmed), at)


COLUMNS = "mutation_id, course_id, from_policy, to_policy, confirmed, at"


def saved(runner: Tx | Snapshot, mutation_id: str) -> Save | None:
    row = runner.execute(f"SELECT {COLUMNS} FROM course_default_policy_saves WHERE mutation_id = ?", (mutation_id,)).fetchone()
    return None if row is None else _save(row)


def last_confirmation(runner: Tx | Snapshot, course_id: str) -> Save | None:
    row = runner.execute(
        f"SELECT {COLUMNS} FROM course_default_policy_saves WHERE course_id = ? AND confirmed = 1 ORDER BY at DESC, mutation_id DESC LIMIT 1",
        (course_id,),
    ).fetchone()
    return None if row is None else _save(row)


def _shown(policy: str | None) -> str:
    return policy or f"unset ({GLOBAL_DEFAULT_CLOUD_POLICY})"


def lines(runner: Tx | Snapshot, course: dict, mutation_id: str | None) -> str:
    """What the course's page says of its default: the save of mutation_id when it is this course's, read from its row
    and the applier's result; and for a cloud_allowed default, its last confirmation on this Hub."""
    now = course.get("fields", {}).get("default_cloud_policy")
    said = []
    save = saved(runner, mutation_id) if mutation_id else None
    if save is not None and save.course_id == course["id"]:
        result = mutations.first_result(runner, save.mutation_id)
        if result is None:
            said.append(f"<p>No result is on record for this save; the default is now {escape(_shown(now))}.</p>")
        elif KEY in result.get("applied_fields", []):
            said.append(f"<p>Saved: default_cloud_policy {escape(_shown(save.from_policy))} → {escape(_shown(save.to_policy))}.</p>")
            if tightened(save.from_policy, save.to_policy):
                said.append(f'<p class="warning">{NOT_APPLIED}: <a href="/">Captures</a></p>')
        elif KEY in result.get("conflicted_fields", []):
            said.append(f"<p>This save's default_cloud_policy ({escape(_shown(save.to_policy))}) lost to a change since the page was drawn and is "
                        f'kept as a conflict: settle it on the <a href="/conflicts">Conflicts page</a>. The default is now {escape(_shown(now))}.</p>')
        else:
            said.append(f"<p>This save was not written ({escape(result.get('reason') or result['result'])}); the default is now {escape(_shown(now))}.</p>")
    if now == CLOUD:
        confirmation = last_confirmation(runner, course["id"])
        said.append(f"<p>{CONFIRM_LABEL}: {escape(confirmation.at)}.</p>" if confirmation is not None else
                    "<p>cloud_allowed with no confirmation on this Hub: it was set by another device, or before the Hub asked.</p>")
    return "".join(said)


def box() -> str:
    """The box beside the default on a course's form."""
    return (f'<p><label><input type="checkbox" name="{CONFIRM}" value="yes"> {CONFIRM_LABEL}</label> '
            "<small>Needed to make the default cloud_allowed: a new file of this course that names no policy is then cloud_allowed, and "
            "it and what is made of it may go to the providers outside this computer on the allow-list. Kept on this Hub.</small></p>")
