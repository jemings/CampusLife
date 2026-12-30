"""클라우드 전송 막기 and 클라우드 전송 허용 (#8 decisions 28 and 32(a), D8, #187): a Capture's policy made stricter,
or looser, from the Captures page.

What a change patches are the Capture's holders (holders_of, #187 decision 5): each of its files, and the Capture
itself when it has no file or has a cloud_policy of its own (#195 decision 1). A link Capture without a file has no
value of its own until the user sets it, and its policy then is the default it takes (policy.default_policies); a
Capture with files is a holder only while it has one, set through the Mutation API, so the same form lets it go with
the files. Below, a file stands for any holder; the page and the patches read a Capture only through its holders, so
neither knows a link from a file. One difference: a Capture the page showed at its default, or that is at its default
now, is patched whatever that default is now, so the user's choice is kept as its own value and a course default that changes later does not change it
(#187 Fix 1). A restrict then keeps the stricter of the choice and of the default (kept_default): an open conflict
over the course may be what makes the default the stricter one, and to store nothing would let the link go once that is
settled, as to store the choice would loosen it at once (#228 decision 2). A form drawn while the Capture had a value of
its own names it; once that value is removed the Capture is no holder, and the form is refused like one naming a file
that is not the Capture's.

Restrict: every file of the Capture whose policy, as the page showed it or as it is now, is looser than the choice
(local_only or blocked) is patched through the applier to it, from the policy the page showed (D18). A file that changed
since the page was drawn therefore loses its compare-and-set, also when it was let go since and the page showed it as
strict as the choice: the applier keeps the patch in a ConflictRecord, whose stricter value the gateway reads (#18
decision 11), and the answer sends the user to the Conflicts page. Patching from the policy as it is now would
overwrite another device's change without a compare-and-set, so it is not done. Nothing else changes: the gateway reads
the policy at each call, so the next send of a file, or of anything made of it, is refused, and the jobs are left as
they are. What already went out cannot be taken back; the answer says how many times each file made stricter went out
(decision 31), and the page of a Capture with files, every snapshot it was given (page_outcome).

Loosen (decision 32(a)): the same, the other way (local_only or cloud_allowed), for a Capture holding no input of a
lecture session (holding_lecture_inputs, #200), a link without a file about one too: then, once the applier let any of
its holders go, for every Blob the Capture's policy covers (covered: its files' and its page's, since the Capture's own
value is in the minimum over each), the jobs its policy held back (BLOCKED policy_blocked) are retried, each only when
nothing still holds the Blob back from that job's provider: a stricter policy on the same bytes (another Attachment, D2,
or an open conflict) or a provider that does not take the policy. Such a Capture feeds no note, and no note is retried
or planned here; a lecture's recordings, photos and files are let go from their session's page (lectures.allow_cloud),
which plans the note again. The jobs held back on the Capture's current snapshot are retried the same way, whatever was
patched: the snapshot's policy is the Capture's, which its files decide (#187 decisions 2 and 6), and the answer says
why they still wait (page_outcome).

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
from collections.abc import Callable, Collection, Iterable, Mapping
from dataclasses import dataclass, replace
from datetime import datetime
from typing import TYPE_CHECKING

from campuslife_contracts.policy import CLOUD_POLICIES

from . import artifacts, conflict_records, handwriting, jobs, lectures, mutations, policy, purge, store
from .artifacts import WEB_SNAPSHOT
from .db import Snapshot, Tx
from .item_form import derived
from .jobs import Job, JobState, OutcomeCode
from .providers import Capability
from .providers import settings as provider_settings
from .providers.gateway import policy_refusal
from .providers.sent import Sent, of_blobs, of_groups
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
    """As NotRestrictable, the other way, or the Capture holds an input of a lecture session (its page lets it go)."""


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
class Holder:
    """What one change of a Capture's policy patches: one of its files, or the Capture itself (holders_of). Made by
    file, link or own_value, so that one without a column of its own always has a default."""

    ref: EntityRef
    stored: str | None
    """The column as the applier compares it: the file's policy, or the Capture's own value, None while it has none."""
    default: policy.Default | None
    """What a link Capture without a file or a value of its own takes (D8); None for a holder that always has a
    value: a file, or a Capture with files, which is a holder only while it has its own."""
    blobs: tuple[str, ...]
    """The Blobs whose sends it decides and N counts: the file's; for a link without a file, every snapshot content it
    was given, its current one first, none before its page was fetched; none for a Capture with files, whose page
    page_outcome counts."""
    name: str | None
    """What the pages call it; None for a file, which has the name they show every file under (names.shown_name)."""
    asked: str | None = None
    """The strictest policy its own open ConflictRecords ask for, which holds it back while they are open
    (policy.asked_cloud_policy); None without one."""

    def __post_init__(self) -> None:
        if self.stored is None and self.default is None:
            raise ValueError(f"{self.ref} holds no policy: it has no value of its own and no default")

    @classmethod
    def file(cls, attachment: dict) -> Holder:
        return cls(EntityRef(Entity.ATTACHMENT, attachment["id"]), attachment["cloud_policy"], None, (attachment["blob_sha256"],), None)

    @classmethod
    def link(cls, capture: dict, default: policy.Default, snapshots: tuple[str, ...]) -> Holder:
        """A Capture without a file: its own value, or the default it takes."""
        return cls(EntityRef(Entity.CAPTURE, capture["id"]), capture.get("cloud_policy"), default, snapshots, capture.get("url") or capture["id"])

    @classmethod
    def own_value(cls, capture_id: str, own: str) -> Holder:
        """A Capture with files that has a value of its own (#195 decision 1)."""
        return cls(EntityRef(Entity.CAPTURE, capture_id), own, None, (), "Capture")

    def could_have(self, stored: str | None) -> bool:
        """Whether stored is a column it can have had: a policy, or none for a holder with a default."""
        return stored in CLOUD_POLICIES or (stored is None and self.default is not None)

    @property
    def current(self) -> str | None:
        """The Blob its jobs run on: the file's, or the Capture's current snapshot content."""
        return self.blobs[0] if self.blobs else None

    @property
    def borrowed(self) -> bool:
        """Whether it is as strict as shown only while a conflict over its course's default is open."""
        return self.stored is None and self.default.by_conflict

    @property
    def past_default(self) -> bool:
        """Whether its own value lets it go further than the default it would take without it."""
        return self.stored is not None and self.default is not None and _looser(self.stored, self.default.policy)

    @property
    def shown(self) -> str:
        """The policy it holds in effect."""
        return self.in_effect(self.stored)

    @property
    def held_at(self) -> str:
        """The policy its content goes by now: the one shown, or a stricter one its own open conflict asks for."""
        return self.asked if self.asked is not None and _stricter(self.asked, self.shown) else self.shown

    def in_effect(self, stored: str | None) -> str:
        """The policy it would hold with stored as its column."""
        return stored if stored is not None else self.default.policy


@dataclass(frozen=True)
class FileOutcome:
    ref: EntityRef
    holder: Holder | None
    """The holder as it is now; None for one a purge removed (change gone)."""
    change: Change
    result: dict | None
    """What the applier recorded for its patch, when there was one."""
    sent: Sent | None
    """N of its Blobs, for a file made stricter that went out at least once."""
    open_records: tuple[str, ...] = ()
    """For a lost file, the ConflictRecords of its patch still open now; none once they are settled."""
    held: tuple[str, ...] = ()
    """After a loosen, why each job its policy held back still waits, read now; none when nothing does."""
    kept: Kept | None = None
    """Why its patch asks for blocked in place of the choice (kept_default); None when it asks for the choice."""
    ink_sent: Sent | None = None
    """N of the handwriting on it, for a file made stricter whose handwriting went out at least once."""


@dataclass(frozen=True)
class PageOutcome:
    """The page of a Capture with files: its policy is the Capture's, which its files decide (#187 decisions 2 and 6)."""

    name: str
    sent: Sent | None
    """After a restrict that made a file stricter, N of every snapshot the Capture was given."""
    held: tuple[str, ...]
    """After a loosen, why each job its policy held back on the current snapshot still waits, read now."""


def holders_by_capture(runner: Tx | Snapshot, capture_ids: Collection[str]) -> dict[str, list[Holder]]:
    """The holders of each Capture of capture_ids (holders_of), in a fixed number of queries however many there are;
    a Capture the Hub does not hold is left out."""
    wanted = json.dumps(sorted(set(capture_ids)))
    files: dict[str, list[Holder]] = {}
    for (data,) in runner.execute("SELECT data FROM attachments WHERE capture_id IN (SELECT value FROM json_each(?)) ORDER BY rowid", (wanted,)):
        attachment = json.loads(data)
        files.setdefault(attachment["capture_id"], []).append(Holder.file(attachment))
    captures = [json.loads(data) for (data,) in runner.execute("SELECT data FROM captures WHERE id IN (SELECT value FROM json_each(?)) ORDER BY rowid", (wanted,))]
    links = [capture for capture in captures if capture["id"] not in files]
    snapshots = snapshot_blobs(runner, [capture["id"] for capture in links])
    defaults = policy.default_policies(runner, [capture["id"] for capture in links])
    for capture in captures:
        if capture["id"] not in files:
            files[capture["id"]] = [Holder.link(capture, defaults[capture["id"]], snapshots.get(capture["id"], ()))]
        elif (own := capture.get("cloud_policy")) is not None:
            files[capture["id"]].append(Holder.own_value(capture["id"], own))
    asked = conflict_records.submitted(runner, [_ref(holder) for held in files.values() for holder in held], "cloud_policy")
    return {capture_id: [replace(holder, asked=_asked(holder, asked.get(_ref(holder), ()))) for holder in held] for capture_id, held in files.items()}


def _ref(holder: Holder) -> str:
    return f"{holder.ref.entity.value}:{holder.ref.id}"


def _asked(holder: Holder, submitted: Iterable[str | None]) -> str | None:
    """The strictest of what the holder's open records submitted, as policy.asked_cloud_policy reads them: one that
    removed a link's value asks for the default it then takes."""
    asked = [value if value is not None else holder.default.policy for value in submitted if value is not None or holder.default is not None]
    return min(asked, key=CLOUD_POLICIES.index, default=None)


def snapshot_blobs(runner: Tx | Snapshot, capture_ids: Collection[str]) -> dict[str, tuple[str, ...]]:
    """Every snapshot content each Capture was given that was not purged, its current one first, in two queries
    however many there are; a Capture without one is left out."""
    subjects = [f"{Entity.CAPTURE}:{capture_id}" for capture_id in sorted(set(capture_ids))]
    current = artifacts.current_of(runner, subjects, WEB_SNAPSHOT)
    given: dict[str, list[str]] = {}
    for subject, blob in runner.execute(
        "SELECT json_extract(data, '$.subject_ref'), content_blob FROM artifacts WHERE artifact_type = ?"
        " AND json_extract(data, '$.subject_ref') IN (SELECT value FROM json_each(?)) ORDER BY rowid",
        (WEB_SNAPSHOT, json.dumps(subjects)),
    ):
        given.setdefault(subject, []).append(blob)
    return {subject.removeprefix(f"{Entity.CAPTURE}:"): tuple(dict.fromkeys([current[subject]["content_blob"], *blobs]))
            for subject, blobs in given.items() if subject in current}


def holders_of(runner: Tx | Snapshot, capture_id: str) -> list[Holder]:
    """What a change of the Capture's policy patches: its files in the order they were committed, then the Capture
    itself when it has no file (#187 decision 5) or has a value of its own (#195 decision 1); none for a Capture the
    Hub does not hold."""
    return holders_by_capture(runner, [capture_id]).get(capture_id, [])


def covered(runner: Tx | Snapshot, capture_id: str) -> list[str]:
    """Every Blob the Capture's policy is in the minimum of, now, each once: what each of its holders' jobs run on
    (Holder.current: its files' Blobs, a link's current snapshot) and its current snapshot."""
    holders = [holder.current for holder in holders_of(runner, capture_id)]
    return [blob for blob in dict.fromkeys([*holders, snapshot_blob(runner, capture_id)]) if blob is not None]


def snapshot_blob(runner: Tx | Snapshot, capture_id: str) -> str | None:
    """The content of the Capture's current snapshot, None before its page was fetched or without a url."""
    snapshot = artifacts.current(runner, f"{Entity.CAPTURE}:{capture_id}", WEB_SNAPSHOT)
    return None if snapshot is None else snapshot["content_blob"]


class Kept(enum.StrEnum):
    """Why a restrict stored a stricter value than the choice: the default the link took then, blocked, was its course's
    or what an open conflict asked for as its course's."""

    BY_DEFAULT = "default"
    BY_CONFLICT = "conflict"


def kept_default(holder: Holder, to: str, way: Way) -> Kept | None:
    """Why a change to `to` stores blocked for the holder in place of the choice; None when it stores the choice."""
    if way is not RESTRICT or holder.stored is not None or holder.default is None or not _stricter(holder.default.policy, to):
        return None
    return Kept.BY_CONFLICT if holder.default.only_by_conflict(to) else Kept.BY_DEFAULT


def stored_as(to: str, kept: Kept | None) -> str:
    """The value a patch stores: blocked, the only one stricter than a choice of a restrict, when it keeps the default."""
    return to if kept is None else "blocked"


def mutation_id(seed: str, holder_id: str, to: str, way: Way = RESTRICT, kept: Kept | None = None) -> str:
    """The id of the patch of one holder to `to` by way from the page that drew seed; it says what was kept in place of
    the choice, so the outcome is read back as it was."""
    return derived(seed, f"{way.name}:{holder_id}:{to}" + (f":{kept}" if kept is not None else ""), 0)


def _recorded(runner: Tx | Snapshot, seed: str, holder_id: str, to: str, way: Way) -> tuple[Kept | None, dict] | None:
    """What the applier recorded for the patch of the holder from the page that drew seed, with what it kept."""
    for kept in (None, *Kept):
        result = mutations.first_result(runner, mutation_id(seed, holder_id, to, way, kept))
        if result is not None:
            return kept, result
    return None


def patched(seen: Mapping[str, str], now: Mapping[str, str], to: str, way: Way = RESTRICT) -> list[str]:
    """The ids of the holders in seen a change to `to` patches: those the page showed, or that now are, beyond it,
    sorted. Both hold each one's policy in effect."""
    return sorted(holder_id for holder_id, shown in seen.items() if way.beyond(shown, to) or way.beyond(now.get(holder_id, shown), to))


@dataclass(frozen=True)
class _Patched:
    results: list[dict]
    held: dict[str, Holder]
    order: list[str]
    gone: list[str]


@dataclass(frozen=True)
class _Looked:
    """What a change finds before it patches."""

    held: dict[str, Holder]
    gone: list[str]
    lecture: bool
    kept: dict[str, Kept | None]
    """For each holder, what its patch keeps in place of the choice: for a form sent again, what its first patch did."""


def holding_lecture_inputs(runner: Tx | Snapshot, capture_ids: Collection[str]) -> set[str]:
    """The Captures of capture_ids that hold an input of a lecture session not in the trash: an Attachment the session
    reads (lectures.INPUT_ROLES) about it by a link of its own or of its Capture. They are the Captures the session's
    page lets go (lectures.releases); a Capture holding no input feeds no note, so it is let go here whatever it is
    about. In three queries however many there are (the Captures page asks for a page of them). A session in the trash
    has no page to let its Capture go and its planner plans nothing (lectures.plan_session), so it does not count."""
    inputs = runner.execute(
        "SELECT id, capture_id FROM attachments WHERE capture_id IN (SELECT value FROM json_each(?))"
        " AND json_extract(data, '$.role') IN (SELECT value FROM json_each(?))",
        (json.dumps(sorted(set(capture_ids))), json.dumps(sorted(lectures.INPUT_ROLES))),
    ).fetchall()
    sources = {f"attachment:{attachment_id}": capture_id for attachment_id, capture_id in inputs}
    sources |= {f"capture:{capture_id}": capture_id for _, capture_id in inputs}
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


def holds_lecture_input(runner: Tx | Snapshot, capture_id: str) -> bool:
    """Whether the Capture holds an input of a lecture session not in the trash (holding_lecture_inputs)."""
    return capture_id in holding_lecture_inputs(runner, [capture_id])


async def _patch(core: Core, capture_id: str, seen: Mapping[str, str | None], to: str, seed: str, way: Way, refused: ValueError) -> _Patched:
    def look(snap: Snapshot) -> _Looked:
        holders = {holder.ref.id: holder for holder in holders_of(snap, capture_id)}
        gone = sorted(each for each in seen if each not in holders and purge.purged_at(snap, EntityRef(Entity.ATTACHMENT, each)) is not None)
        first = {each: _recorded(snap, seed, each, to, way) for each in holders}
        kept = {each: kept_default(holder, to, way) if first[each] is None else first[each][0] for each, holder in holders.items()}
        return _Looked(holders, gone, way is LOOSEN and holds_lecture_input(snap, capture_id), kept)

    looked = await core.db.read(look)
    held, gone = looked.held, looked.gone
    if (to not in way.choices or not seen or any(each not in held and each not in gone for each in seen)
            or any(not (stored in CLOUD_POLICIES if each in gone else held[each].could_have(stored)) for each, stored in seen.items()) or looked.lecture):
        raise refused
    shown = {each: held[each].in_effect(stored) for each, stored in seen.items() if each in held}
    chosen = [each for each, stored in seen.items() if each in held and None in (stored, held[each].stored)]
    order = sorted({*patched(shown, {each: holder.shown for each, holder in held.items()}, to, way), *chosen})
    patches = [
        {"mutation_id": mutation_id(seed, each, to, way, looked.kept.get(each)), "op": "patch",
         "entity": (held[each].ref.entity if each in held else Entity.ATTACHMENT).value, "id": each,
         "set": {"cloud_policy": {"from": seen[each], "to": stored_as(to, looked.kept.get(each))}}}
        for each in [*order, *gone]
    ]
    results = await mutations.apply(core.db, patches, core.hub_device) if patches else []
    return _Patched(results, held, order, gone)


async def restrict(core: Core, capture_id: str, seen: Mapping[str, str | None], to: str, seed: str) -> Restricted:
    """The Capture's holders in seen (each id with the column the page showed, None for a Capture without a value of
    its own) looser than `to`, as shown or now, each patched to it from what the page showed. Sent again, the same seed
    and choice make the patches duplicates."""
    done = await _patch(core, capture_id, seen, to, seed, RESTRICT, NotRestrictable(
        "Restrict from the Captures page: it names the files of one Capture, what each is now, and local_only or blocked."))
    def went(snap: Snapshot) -> dict[str, Sent]:
        shas = [blob for holder_id in done.order for blob in done.held[holder_id].blobs]
        return of_blobs(snap, [*shas, *(snapshot_blobs(snap, [capture_id]).get(capture_id, ()) if done.order else ())])

    sent = await core.db.read(went)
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
        return policy.held_stricter(runner, sha256, capture_id, to).said
    settings = provider_settings.read(runner)
    route = lectures._route_of(job) or settings.routes.get(lectures.CAPABILITY.get(job.job_type, Capability.GENERATE))
    local = None if gateway is None or route is None else gateway.adapter_local(route.provider)
    if local is None:
        return None
    refused = policy_refusal(effective, route, local, settings.allowed)
    if refused is None:
        return None
    return f"planned for {route.provider}, which needs {refused.needs}" if refused.needs else refused.reason


async def loosen(core: Core, gateway: ProviderGateway | None, capture_id: str, seen: Mapping[str, str | None], to: str, seed: str, *,
                 now: datetime) -> Loosened:
    """클라우드 전송 허용: the holders of a Capture holding no lecture input stricter than `to`, as shown or now, each
    patched to it from what the page showed; then, in one transaction, each job their policy held back is retried when
    nothing holds it back now (why_held): on every Blob the Capture's policy covers (covered) once the applier let any
    holder go, since the Capture's own value is in the minimum over all of them, and on its current snapshot whatever
    was patched. The caller wakes the runner. Sent again, the patches are duplicates and a job still held back is
    retried then."""
    done = await _patch(core, capture_id, seen, to, seed, LOOSEN, NotLoosenable(
        "Loosen from the Captures page a Capture holding no recording, photo or file of a lecture session: it names the Capture's files, "
        "what each is now, and local_only or cloud_allowed. A lecture's recordings, photos and files are let go from their session's page."))
    let_go = any(result["result"] in LET_GO for result in done.results)

    def run_again(tx: Tx) -> list[str]:
        retried = []
        candidates = covered(tx, capture_id) if let_go else [blob for blob in (snapshot_blob(tx, capture_id),) if blob is not None]
        for sha256 in candidates:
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
    purge removed, is listed after the others as gone. After a restrict, a file made stricter carries N and
    that of its handwriting; after a loosen, each file carries why the jobs its policy holds back still wait (why_held)."""
    found = []
    for holder in holders_of(runner, capture_id):
        kept, result = _recorded(runner, seed, holder.ref.id, to, way) or (None, None)
        change = _change(result, holder.shown, to, way)
        records = _open(runner, result.get("conflict_record_ids", [])) if change is Change.LOST else ()
        found.append((holder, change, result, records, kept))
    made = {holder.ref.id: holder.blobs for holder, change, *_ in found if change is Change.MADE}
    sent = of_groups(runner, made) if way is RESTRICT else {}
    ink_sent = of_groups(runner, handwriting.strokes_under(runner, made)) if way is RESTRICT else {}
    outcomes = []
    for holder, change, result, records, kept in found:
        held = () if way is not LOOSEN else _why_held(runner, gateway, holder.current, capture_id, to)
        outcomes.append(FileOutcome(holder.ref, holder, change, result, sent.get(holder.ref.id), records, held, kept, ink_sent.get(holder.ref.id)))
    held_ids = {holder.ref.id for holder, *_ in found}
    for attachment_id in sorted(set(gone) - held_ids):
        ref = EntityRef(Entity.ATTACHMENT, attachment_id)
        result = mutations.first_result(runner, mutation_id(seed, attachment_id, to, way))
        if result is not None and result["result"] == "rejected" and purge.purged_at(runner, ref) is not None:
            outcomes.append(FileOutcome(ref, None, Change.GONE, result, None))
    return outcomes


def _why_held(runner: Tx | Snapshot, gateway: ProviderGateway | None, sha256: str | None, capture_id: str, to: str) -> tuple[str, ...]:
    return () if sha256 is None else tuple(
        why_held(runner, gateway, job, sha256, capture_id, to) or "nothing holds it back now; retry it on the Jobs page"
        for job in held_back(runner, sha256))


def page_outcome(runner: Tx | Snapshot, capture_id: str, to: str, way: Way, gateway: ProviderGateway | None,
                 files: list[FileOutcome]) -> PageOutcome | None:
    """What the change of a Capture's files did to its page, beside outcome's files: after a restrict that made a file
    stricter, N of the page; after a loosen, why its classification still waits. None for a Capture without both a
    file and a page, or when there is nothing to say."""
    capture = store.get(runner, EntityRef(Entity.CAPTURE, capture_id))
    blobs = snapshot_blobs(runner, [capture_id]).get(capture_id, ())
    if capture is None or not blobs or not any(each.ref.entity is Entity.ATTACHMENT for each in files):
        return None
    made = way is RESTRICT and any(each.change is Change.MADE for each in files)
    sent = of_groups(runner, {capture_id: blobs}).get(capture_id) if made else None
    held = _why_held(runner, gateway, blobs[0], capture_id, to) if way is LOOSEN else ()
    return PageOutcome(capture.get("url") or capture_id, sent, held) if sent is not None or held else None
