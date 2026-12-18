"""클라우드 전송 막기 and 클라우드 전송 허용 (#8 decisions 28 and 32(a), D8): a Capture's files made stricter, or
looser, from the Captures page.

Restrict: every file of the Capture whose policy, as the page showed it or as it is now, is looser than the choice
(local_only or blocked) is patched through the applier to it, from the policy the page showed (D18). A file that changed
since the page was drawn therefore loses its compare-and-set, also when it was let go since and the page showed it as
strict as the choice: the applier keeps the patch in a ConflictRecord, whose stricter value the gateway reads (#18
decision 11), and the answer sends the user to the Conflicts page. Patching from the policy as it is now would
overwrite another device's change without a compare-and-set, so it is not done. Nothing else changes: the gateway reads
the policy at each call, so the next send of a file, or of anything made of it, is refused, and the jobs are left as
they are. What already went out cannot be taken back; the answer says how many times each file made stricter went out
(decision 31).

Loosen (decision 32(a)): the same, the other way (local_only or cloud_allowed), for a Capture about no lecture session:
then, for the Blob of each file the applier let go, the jobs its policy held back (BLOCKED policy_blocked) are retried,
each only when nothing still holds the Blob back from that job's provider: a stricter policy on the same bytes
(another Attachment, D2, or an open conflict) or a provider that does not take the policy. Such a Capture has no note
planner; a lecture's recordings, photos and files are let go from their session's page (lectures.allow_cloud), which plans the
note again.

A patch's id is made of the way, the page's seed, the file and the choice: the form sent again with the same choice
repeats its patches, and sent again with another choice makes new ones, which lose to the first; a later page has
another seed, so its change is new too. What a change did is read back (outcome) from what the applier recorded for
those ids and from the files and jobs as they are, so the answer, reloaded or reached by sending the form again, says
the same. A file with no record (another page's seed, or a result older than mutations.RESULT_RETENTION) is read from
what it is now only: "already" when it is as far as the choice, otherwise "no record". A file purged between the page
and the POST does not stop the others: its patch is sent too, the applier refuses it as deleted, and the answer names
it as gone.
"""

from __future__ import annotations

import enum
import json
from collections.abc import Callable, Collection, Mapping
from dataclasses import dataclass
from datetime import datetime
from typing import TYPE_CHECKING

from campuslife_contracts.policy import CLOUD_POLICIES

from . import jobs, lectures, mutations, policy, purge
from .conflict_records import strictest_submitted_cloud_policy
from .db import Snapshot, Tx
from .item_form import derived
from .jobs import Job, JobState, OutcomeCode
from .providers import Capability
from .providers import settings as provider_settings
from .providers.gateway import policy_refusal
from .providers.sent import Sent, of_blobs
from .store import Entity, EntityRef

if TYPE_CHECKING:
    from .core import Core
    from .providers.gateway import ProviderGateway

RESTRICTED_TO = ("local_only", "blocked")
"""What a file can be made: never looser than it is (cloud_allowed is not a choice)."""
LOOSENED_TO = ("local_only", "cloud_allowed")
"""What 클라우드 전송 허용 can make a file: never stricter than it is (blocked is not a choice)."""
LET_GO = ("applied", "duplicate")


class NotRestrictable(ValueError):
    """The form names no file, a file that is not the Capture's (and was not purged), a policy that is not one, or a
    choice that is not stricter than cloud_allowed."""


class NotLoosenable(ValueError):
    """As NotRestrictable, the other way, or the Capture is about a lecture session (its page lets it go)."""


def _looser(policy: str, to: str) -> bool:
    return CLOUD_POLICIES.index(policy) > CLOUD_POLICIES.index(to)


def _stricter(policy: str, to: str) -> bool:
    return CLOUD_POLICIES.index(policy) < CLOUD_POLICIES.index(to)


@dataclass(frozen=True)
class Way:
    name: str
    """What a patch's id begins with, and the page's path: restrict, or loosen."""
    choices: tuple[str, ...]
    beyond: Callable[[str, str], bool]
    """Whether a file of policy is on the far side of the choice, so that the change patches it."""


RESTRICT = Way("restrict", RESTRICTED_TO, _looser)
LOOSEN = Way("loosen", LOOSENED_TO, _stricter)


@dataclass(frozen=True)
class Loosened:
    results: tuple[dict, ...]
    """The applier's result of each patch, in the order of patched() and then the files gone."""
    retried: tuple[str, ...]
    """The jobs the files' policy held back that run again."""
    gone: tuple[str, ...] = ()
    """The files the form named that a purge removed since the page was drawn, sorted."""


@dataclass(frozen=True)
class Restricted:
    results: tuple[dict, ...]
    """The applier's result of each patch, in the order of patched()."""
    sent: Mapping[str, Sent]
    """N of each patched file's Blob that went out at least once (none: the Blob never went out)."""
    gone: tuple[str, ...] = ()
    """The files the form named that a purge removed since the page was drawn, sorted."""


class Change(enum.StrEnum):
    MADE = "made"
    """The applier made the file the choice."""
    LOST = "lost"
    """The file changed since the page was drawn: its patch is kept in a ConflictRecord."""
    GONE = "gone"
    """A purge removed the file between the page and the POST: the applier refused its patch as deleted."""
    UNCHANGED = "unchanged"
    """No patch on record, and the file is as strict as the choice or stricter."""
    NO_RECORD = "no_record"
    """No patch on record, and the file is looser than the choice."""


@dataclass(frozen=True)
class FileOutcome:
    attachment: dict
    """The file as it is now."""
    change: Change
    result: dict | None
    """What the applier recorded for its patch, when there was one."""
    sent: Sent | None
    """N of its Blob, for a file made stricter that went out at least once."""
    open_records: tuple[str, ...] = ()
    """For a lost file, the ConflictRecords of its patch still open now; none once they are settled."""
    held: tuple[str, ...] = ()
    """After a loosen, why each job its policy held back still waits, read now; none when nothing does."""


def files_of(runner: Tx | Snapshot, capture_id: str) -> list[dict]:
    """The Attachments of a Capture, in the order they were committed."""
    return [json.loads(data) for (data,) in runner.execute("SELECT data FROM attachments WHERE capture_id = ? ORDER BY rowid", (capture_id,))]


def mutation_id(seed: str, attachment_id: str, to: str, way: Way = RESTRICT) -> str:
    """The id of the patch of one file to `to` by way from the page that drew seed."""
    return derived(seed, f"{way.name}:{attachment_id}:{to}", 0)


def patched(seen: Mapping[str, str], now: Mapping[str, str], to: str, way: Way = RESTRICT) -> list[str]:
    """The ids of the files in seen a change to `to` patches: those the page showed, or that now are, beyond it, sorted.
    now holds each file's policy as it is."""
    return sorted(attachment_id for attachment_id, shown in seen.items() if way.beyond(shown, to) or way.beyond(now.get(attachment_id, shown), to))


@dataclass(frozen=True)
class _Patched:
    results: list[dict]
    held: dict[str, dict]
    order: list[str]
    gone: list[str]


def about_lectures(runner: Tx | Snapshot, capture_ids: Collection[str]) -> set[str]:
    """The Captures of capture_ids that, or one of whose files, are about a lecture session not in the trash, in three
    queries however many there are (the Captures page asks for a page of them). A session in the trash has no page to
    let its Capture go and its planner plans nothing (lectures.plan_session), so it does not count."""
    wanted = json.dumps(sorted(set(capture_ids)))
    sources = {f"capture:{capture_id}": capture_id for capture_id in set(capture_ids)}
    sources |= {f"attachment:{attachment_id}": capture_id for attachment_id, capture_id in runner.execute(
        "SELECT id, capture_id FROM attachments WHERE capture_id IN (SELECT value FROM json_each(?))", (wanted,))}
    about = runner.execute(
        "SELECT json_extract(data, '$.from'), json_extract(data, '$.to') FROM relations WHERE json_extract(data, '$.type') = 'about'"
        " AND json_extract(data, '$.from') IN (SELECT value FROM json_each(?))",
        (json.dumps(sorted(sources)),),
    ).fetchall()
    items = sorted({target.removeprefix("item:") for _, target in about if target.startswith("item:")})
    live = {item_id for (item_id,) in runner.execute(
        "SELECT id FROM items WHERE id IN (SELECT value FROM json_each(?)) AND json_extract(data, '$.kind') = ?"
        " AND json_extract(data, '$.deleted_at') IS NULL",
        (json.dumps(items), lectures.LECTURE_SESSION),
    )}
    return {sources[source] for source, target in about if target.removeprefix("item:") in live}


def about_a_lecture(runner: Tx | Snapshot, capture_id: str) -> bool:
    """Whether the Capture, or one of its files, is about a lecture session not in the trash."""
    return capture_id in about_lectures(runner, [capture_id])


async def _patch(core: Core, capture_id: str, seen: Mapping[str, str], to: str, seed: str, way: Way, refused: ValueError) -> _Patched:
    def look(snap: Snapshot) -> tuple[dict[str, dict], list[str], bool]:
        files = {attachment["id"]: attachment for attachment in files_of(snap, capture_id)}
        gone = sorted(each for each in seen if each not in files and purge.purged_at(snap, EntityRef(Entity.ATTACHMENT, each)) is not None)
        return files, gone, way is LOOSEN and about_a_lecture(snap, capture_id)

    held, gone, lecture = await core.db.read(look)
    if (to not in way.choices or not seen or any(each not in held and each not in gone for each in seen)
            or any(shown not in CLOUD_POLICIES for shown in seen.values()) or lecture):
        raise refused
    order = patched({each: shown for each, shown in seen.items() if each in held}, {attachment_id: attachment["cloud_policy"] for attachment_id, attachment in held.items()}, to, way)
    patches = [
        {"mutation_id": mutation_id(seed, attachment_id, to, way), "op": "patch", "entity": "attachment", "id": attachment_id,
         "set": {"cloud_policy": {"from": seen[attachment_id], "to": to}}}
        for attachment_id in [*order, *gone]
    ]
    results = await mutations.apply(core.db, patches, core.hub_device) if patches else []
    return _Patched(results, held, order, gone)


async def restrict(core: Core, capture_id: str, seen: Mapping[str, str], to: str, seed: str) -> Restricted:
    """The Capture's files in seen (each id with the policy the page showed) looser than `to`, as shown or now, each
    patched to it from what the page showed. Sent again, the same seed and choice make the patches duplicates."""
    done = await _patch(core, capture_id, seen, to, seed, RESTRICT, NotRestrictable(
        "Restrict from the Captures page: it names the files of one Capture, what each is now, and local_only or blocked."))
    shas = [done.held[attachment_id]["blob_sha256"] for attachment_id in done.order]
    sent = await core.db.read(lambda snap: of_blobs(snap, shas))
    return Restricted(tuple(done.results), sent, tuple(done.gone))


def held_back(runner: Tx | Snapshot, sha256: str) -> list[Job]:
    """The jobs on a Blob its policy holds back now."""
    return [job for job in jobs.of_subject(runner, f"blob:{sha256}")
            if job.state is JobState.BLOCKED and job.outcome_code is OutcomeCode.POLICY_BLOCKED and not jobs.is_released(job)]


def why_held(runner: Tx | Snapshot, gateway: ProviderGateway | None, job: Job, sha256: str, capture_id: str, to: str) -> str | None:
    """Why the policy would hold the job on a file loosened to `to` back again, read now; None when it would not, so
    the job may run again. Judged as the gateway judges the call the job makes (gateway.policy_refusal), on the route
    the job was planned for (its params, else the one set now): a stricter policy on the same bytes, a provider that
    does not take the policy, or a provider off the allow-list. What is not the policy's (a key, the budget, a
    confirmation, a provider not set up) is the gateway's to judge when the job runs."""
    effective = policy.effective_policy(runner, [f"blob:{sha256}"])
    if _stricter(effective, to):
        return _held_stricter(runner, sha256, capture_id, to)
    settings = provider_settings.read(runner)
    route = lectures._route_of(job) or settings.routes.get(lectures.CAPABILITY.get(job.job_type, Capability.GENERATE))
    local = None if gateway is None or route is None else gateway.adapter_local(route.provider)
    if local is None:
        return None
    refused = policy_refusal(effective, route, local, settings.allowed)
    if refused is None:
        return None
    return f"planned for {route.provider}, which needs {refused.needs}" if refused.needs else refused.reason


def _held_stricter(runner: Tx | Snapshot, sha256: str, capture_id: str, to: str) -> str:
    holders = [json.loads(data) for (data,) in runner.execute("SELECT data FROM attachments WHERE blob_sha256 = ? ORDER BY rowid", (sha256,))]
    for attachment in holders:
        asked = strictest_submitted_cloud_policy(runner, EntityRef(Entity.ATTACHMENT, attachment["id"]))
        if asked is not None and _stricter(asked, to):
            return f"an open conflict asks for {asked}; settle it on the Conflicts page"
    for attachment in holders:
        if _stricter(attachment["cloud_policy"], to):
            if attachment["capture_id"] == capture_id:
                return f"it is still {attachment['cloud_policy']}"
            return f"another Capture holds the same file as {attachment['cloud_policy']}"
    return "what it was made into is held stricter"


async def loosen(core: Core, gateway: ProviderGateway | None, capture_id: str, seen: Mapping[str, str], to: str, seed: str, *, now: datetime) -> Loosened:
    """클라우드 전송 허용: the files of a Capture about no lecture session stricter than `to`, as shown or now, each
    patched to it from what the page showed; then, in one transaction, each job their policy held back on a Blob the
    applier let go is retried when nothing holds it back now (why_held). The caller wakes the runner. Sent again, the
    patches are duplicates and a job still held back is retried then."""
    done = await _patch(core, capture_id, seen, to, seed, LOOSEN, NotLoosenable(
        "Loosen from the Captures page a Capture about no lecture session: it names the Capture's files, what each is now, and local_only or "
        "cloud_allowed. A lecture's recordings, photos and files are let go from their session's page."))
    let_go = [done.held[attachment_id] for attachment_id, result in zip(done.order, done.results) if result["result"] in LET_GO]

    def run_again(tx: Tx) -> list[str]:
        retried = []
        for sha256 in dict.fromkeys(attachment["blob_sha256"] for attachment in let_go):
            for job in held_back(tx, sha256):
                if why_held(tx, gateway, job, sha256, capture_id, to) is None:
                    retried.append(jobs.retry(tx, job.id, now=now).id)
        return retried

    retried = await core.db.write(run_again)
    return Loosened(tuple(done.results), tuple(retried), tuple(done.gone))


def _open(runner: Tx | Snapshot, record_ids: list[str]) -> tuple[str, ...]:
    rows = runner.execute(
        "SELECT id FROM conflict_records WHERE id IN (SELECT value FROM json_each(?)) AND json_type(data, '$.set') IS NOT NULL ORDER BY id",
        (json.dumps(record_ids),),
    ).fetchall()
    return tuple(record for (record,) in rows)


def _change(result: dict | None, now: str, to: str, way: Way) -> Change:
    match result:
        case {"result": "applied"}:
            return Change.MADE
        case {"result": "conflict"}:
            return Change.LOST
        case _:
            return Change.NO_RECORD if way.beyond(now, to) else Change.UNCHANGED


def outcome(runner: Tx | Snapshot, capture_id: str, seed: str, to: str, gone: tuple[str, ...] = (), way: Way = RESTRICT,
            gateway: ProviderGateway | None = None) -> list[FileOutcome]:
    """What the change by way of the page that drew seed to `to` did to each file of the Capture, read back from what
    the applier recorded for its patches and from the files as they are. A file with no record is read from what it is
    now. gone names files the change found purged; each one whose patch the applier refused as deleted, and that a
    purge removed, is listed after the others as gone. After a restrict, a file made stricter carries N; after a
    loosen, each file carries why the jobs its policy holds back still wait (why_held)."""
    found = []
    for attachment in files_of(runner, capture_id):
        result = mutations.first_result(runner, mutation_id(seed, attachment["id"], to, way))
        change = _change(result, attachment["cloud_policy"], to, way)
        records = _open(runner, result.get("conflict_record_ids", [])) if change is Change.LOST else ()
        found.append((attachment, change, result, records))
    made = [attachment["blob_sha256"] for attachment, change, _, _ in found if change is Change.MADE]
    sent = of_blobs(runner, made) if way is RESTRICT else {}
    outcomes = []
    for attachment, change, result, records in found:
        sha256 = attachment["blob_sha256"]
        held = () if way is not LOOSEN else tuple(
            why_held(runner, gateway, job, sha256, capture_id, to) or "nothing holds it back now; retry it on the Jobs page"
            for job in held_back(runner, sha256))
        outcomes.append(FileOutcome(attachment, change, result, sent.get(sha256) if change is Change.MADE else None, records, held))
    held_ids = {attachment["id"] for attachment, _, _, _ in found}
    for attachment_id in sorted(set(gone) - held_ids):
        result = mutations.first_result(runner, mutation_id(seed, attachment_id, to, way))
        if result is not None and result["result"] == "rejected" and purge.purged_at(runner, EntityRef(Entity.ATTACHMENT, attachment_id)) is not None:
            outcomes.append(FileOutcome({"id": attachment_id}, Change.GONE, result, None))
    return outcomes
