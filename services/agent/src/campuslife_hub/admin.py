"""The admin listener's app (E17, E18): the local UI and the admin API, behind AdminGuard.

The app is FastAPI (D16) with its OpenAPI document and /docs and /redoc turned off: the contract
is packages/api-contracts, and nothing here describes the admin surface to whoever asks. Bodies
are read as they come; no request model stands beside validate() (D17).

The local UI is server-rendered HTML: Captures and their Attachments, each original as a download, and 보기 for one a
browser shows as a picture, with where its processing stands (S13) and how many times its bytes went out to a provider outside the Hub (D8, #8
decision 31), a reprocess of one Capture or of all, and 클라우드 전송 막기 that makes one Capture's files stricter
(capture_policy); the import form files are dropped on,
with the lecture session to link them to; and the jobs with retry and cancel (MVP-5); backups to a drive
with the overdue warning (U3); and the purge of one Blob, after a page that shows what goes, asks
about the Notes and cards written from it and says the backup generations still hold it (U2). An original is sent as an
attachment, as octet-stream, nosniff and in a sandbox, so nothing a file holds runs in this origin; the same
bytes are played or shown inline at /attachments/{id}/media only as a type media.shown_type allows, under the
same nosniff and sandbox (#8 decision 21). The admin API under /api/ is what the CLI uses while the Hub runs: login links, imports of
local paths, reprocess, backups, retry, cancel, status and stop (E11).
"""

from __future__ import annotations

import asyncio
import json
import re
import sqlite3
from collections.abc import Callable, Mapping, Sequence
from dataclasses import asdict, dataclass, field
from datetime import UTC, datetime, timedelta
from html import escape
from pathlib import Path

from fastapi import APIRouter, FastAPI, Request
from fastapi.responses import FileResponse, JSONResponse, RedirectResponse, Response

from . import approvals_admin, backup, capture_policy, cards_admin, conflict_records, conflicts_admin, costs_admin, device_admin, handwriting, handwriting_admin, ingest, item_admin, jobs, lecture_admin, lectures, media, names, overlays, page_views, pages_admin, phone_admin, planner_admin, provider_admin, purge, qa_admin, review_admin, search_admin, store, summary_admin
from .admin_auth import HELLO_PATH, LISTENER_SCOPE_KEY, OPEN_AGAIN, SESSION_COOKIE, SESSION_LIFETIME, AdminAuth, AdminGuard, session_cookie
from .admin_page import page
from .backup import BackupRefused, BackupSettings
from .blobs import BlobStore
from .capture_policy import LOOSENED_TO, NotLoosenable, NotRestrictable, RESTRICTED_TO
from .core import Core
from .db import Snapshot
from .devices import DeviceSettings
from .ingest import FileStatus, NoSuchCapture
from .item_form import hidden, in_display_zone, new_id
from .job_runner import JobRegistry, JobRunner
from .jobs import Job, JobState, NoSuchJob, NotRetryable
from .listing import CaptureSummary, latest_captures, lecture_session, lecture_sessions
from .local_import import UnimportableFile, import_files
from .phone_setup import Phone
from .providers.gateway import ProviderGateway
from .providers.sent import Sent, of_blobs, of_groups
from .purge import PurgePlan, PurgeRefused, Share
from .redaction import Redactor
from .review_admin import UUID
from .staged_form import FormRefused, stage_form
from .store import Entity, EntityRef
from .trash import DEFAULT_TRASH_AFTER

PAGE_ROWS = 200
STATUS_ERROR_CHARS = 200
CLOUD_POLICIES = ("blocked", "local_only", "cloud_allowed")
RETRYABLE = frozenset({JobState.FAILED, JobState.BLOCKED})
CANCELLABLE = frozenset({JobState.PENDING, JobState.RETRY_WAIT, JobState.RUNNING})
SHA256 = re.compile(r"[0-9a-f]{64}")
FROM = "from:"
"""The prefix of a restrict form's fields: from:<attachment id> holds the policy the page showed (D18)."""
BACKUP_FAILURES = (BackupRefused, OSError, sqlite3.Error)
NO_TELEMETRY = {"tracing": False, "metrics": False, "logs": False, "operation_spans": False, "auto_configure": False}
"""Request paths carry login codes; nothing about a request leaves the Hub but its redacted log."""

router = APIRouter()

STYLESHEET = """\
body { font: 15px/1.5 system-ui, sans-serif; margin: 0; color: #1d1d1f; background: #fafafa; }
nav { display: flex; flex-wrap: wrap; gap: .25rem 1rem; align-items: center; padding: .75rem 1rem; background: #fff; border-bottom: 1px solid #ddd; }
nav form { margin-left: auto; }
main { max-width: 64rem; margin: 0 auto; padding: 1rem; }
table { border-collapse: collapse; width: 100%; background: #fff; }
th, td { text-align: left; padding: .4rem .5rem; border-bottom: 1px solid #eee; vertical-align: top; overflow-wrap: anywhere; }
code { font-size: .85em; overflow-wrap: anywhere; }
.address { font-size: 1.25rem; }
.notice { padding: .5rem .75rem; background: #eef6ee; border: 1px solid #cde5cd; }
.answer { white-space: pre-wrap; }
.warning { padding: .5rem .75rem; background: #fff4e5; border: 1px solid #f0c890; }
input[name=target] { width: 100%; box-sizing: border-box; }
.drop { display: block; width: 100%; box-sizing: border-box; padding: 3rem 1rem; border: 2px dashed #999; background: #fff; }
.drop:hover { border-color: #333; }
td form { display: inline; }
.fact { color: #8a5300; }
.page { display: block; max-width: 100%; height: auto; border: 1px solid #ddd; background: #fff; }
pre { margin: 0; white-space: pre-wrap; overflow-wrap: anywhere; font: inherit; }
textarea { display: block; width: 100%; box-sizing: border-box; font: inherit; }
.calendar { table-layout: fixed; }
.day h2 { font-size: .85rem; margin: 0; }
.day ul, #upcoming ul, #reminders ul { margin: .25rem 0; padding-left: 1rem; }
li form { display: inline; }
"""


@dataclass
class Admin:
    """What the admin listener works with; the host makes it. Only what says so changes afterwards."""

    core: Core
    runner: JobRunner
    auth: AdminAuth
    redactor: Redactor
    status: Callable[[], Mapping[str, object]] = field(default=dict)
    """The host's report on itself, shown by /api/status."""
    stop: Callable[[], None] = field(default=lambda: None)
    """Ask the host to stop, as a signal would."""
    backup_settings: BackupSettings = BackupSettings()
    device_settings: DeviceSettings = DeviceSettings()
    """Replaced when 휴대폰 연결 has kept another public_url (phone_admin)."""
    admin_port: int = 0
    sync_port: int = 0
    """The ports the Hub listens on, once it does."""
    phone: Phone = field(default_factory=Phone)
    trash_after: timedelta = DEFAULT_TRASH_AFTER
    """How long an Item stays in the trash at least before maintenance lets it go (serve --trash-days)."""
    clock: Callable[[], datetime] = field(default=lambda: datetime.now(UTC))
    gateway: ProviderGateway | None = None
    """What a question in the local UI is asked through (#11 decision 8); none, and nothing is asked."""
    tag_names: asyncio.Lock = field(default_factory=asyncio.Lock)
    """Held while the local UI finds a Tag by name and makes one when there is none, so two sends of one name make one
    Tag (#10 decision 13)."""
    making_cards: asyncio.Lock = field(default_factory=asyncio.Lock)
    """Held while the local UI looks for the cards a note has and makes those it lacks, so two tabs make one of each."""
    summarizing: dict[str, asyncio.Task] = field(default_factory=dict)
    """The summaries of a period being sent, by request key, so a second send of a form waits for the first one's answer."""


def _admin(request: Request) -> Admin:
    return request.app.state.admin


@router.get("/static/admin.css")
async def stylesheet() -> Response:
    return Response(STYLESHEET, media_type="text/css")


def _period(span: timedelta) -> str:
    return f"{span.days} days" if span == timedelta(days=span.days) else str(span)


async def _backup_warning(admin: Admin) -> str:
    """The overdue warning (U3), or nothing while the last backup is recent enough."""
    last = await admin.core.db.read(backup.last_backup)
    if not backup.is_overdue(last, now=admin.clock(), warn_after=admin.backup_settings.warn_after):
        return ""
    said = "No backup yet." if last is None else f"No backup for more than {_period(admin.backup_settings.warn_after)}; the last one finished {escape(in_display_zone(last.finished_at))}."
    return f'<p class="warning">{said} <a href="/backup">Back up to a drive</a>.</p>'


def _missing_tools(registry: JobRegistry) -> str:
    """A line for each converter the Hub runs without, and why (#59 decision 2)."""
    return "".join(f'<p class="fact">{escape(tool.said)}</p>' for tool in registry.tools.values() if not tool.ready)


@dataclass(frozen=True)
class _Shown:
    captures: list[CaptureSummary]
    names: dict[str, str]
    """Each Attachment's name as it is shown, by its id."""
    pictures: set[str]
    """The Attachments a browser shows as a picture (media.STILL), by id."""
    statuses: dict[str, list[FileStatus]]
    """Each Capture's FileStatus by its id (its link's fetch), and each Attachment's by its id."""
    holders: dict[str, list[capture_policy.Holder]]
    """What a change of each Capture's policy patches."""
    sent: dict[str, Sent]
    """N of the files' Blobs."""
    pages: dict[str, Sent]
    """N of every snapshot each Capture was given, by Capture."""
    lecture_inputs: set[str]
    """The Captures holding an input of a lecture session, which their session's page lets go."""
    snapshots: dict[str, str]
    """The content of each Capture's current snapshot."""
    unread: dict[str, lectures.Unread]
    """The pages not read of the files and snapshots, by Blob."""
    written: dict[str, page_views.Written]
    """The PDF of each Attachment that has handwriting."""
    ink_sent: dict[str, Sent]
    """The sends of the handwriting on each PDF of written."""


def _captures_and_statuses(snap: Snapshot, registry: JobRegistry, blobs: BlobStore) -> _Shown:
    """What the Captures page shows, read in a fixed number of queries of the Relations however many Captures."""
    captures = latest_captures(snap, PAGE_ROWS)
    statuses = {
        attachment.id: [found for _, status in registry.statuses if (found := status(snap, attachment.id)) is not None]
        for capture in captures
        for attachment in capture.attachments
    }
    statuses |= {
        capture.id: [found for _, status in registry.capture_statuses if (found := status(snap, capture.id)) is not None]
        for capture in captures
    }
    files = [json.loads(data) for (data,) in snap.execute(
        "SELECT data FROM attachments WHERE id IN (SELECT value FROM json_each(?))", (json.dumps(list(statuses)),))]
    holders = capture_policy.holders_by_capture(snap, [capture.id for capture in captures])
    sent = of_blobs(snap, [attachment.blob_sha256 for capture in captures for attachment in capture.attachments])
    given = capture_policy.snapshot_blobs(snap, [capture.id for capture in captures])
    pages = of_groups(snap, given)
    snapshots = {capture_id: contents[0] for capture_id, contents in given.items()}
    unread = lectures.unread_of(snap, blobs, [*(attachment.blob_sha256 for capture in captures for attachment in capture.attachments), *snapshots.values()])
    lecture_inputs = capture_policy.holding_lecture_inputs(snap, [capture.id for capture in captures])
    written = page_views.written_on(snap, [attachment.id for capture in captures for attachment in capture.attachments])
    ink_sent = of_groups(snap, handwriting.strokes_on(snap, {each.pdf for each in written.values()}))
    called = {each["id"]: names.shown_name(snap, each) for each in files}
    pictures = {each["id"] for each in files if media.shown_type(each) in media.STILL}
    return _Shown(captures, called, pictures, statuses, holders, sent, pages, lecture_inputs, snapshots, unread, written, ink_sent)


def sent_times(sent: Sent | None) -> str:
    """N beside a file's policy (D8, #8 decision 31): nothing when its bytes never went out."""
    return "" if sent is None else f" · {sent.count}회 전송됨"


def already_sent(sent: Sent | None) -> str:
    """What a restrict, a purge or an import cannot undo: the times the bytes already went out, or nothing."""
    return "" if sent is None else f"이미 {sent.count}회 전송됨(회수 불가)"


def _seen_fields(holders: Sequence[capture_policy.Holder]) -> str:
    """Each holder's column as the page shows it, the from of its patch: empty for a Capture without a value of its own."""
    return "".join(hidden(f"{FROM}{holder.ref.id}", holder.stored or "") for holder in holders)


def _restrict_form(capture_id: str, holders: Sequence[capture_policy.Holder]) -> str:
    """클라우드 전송 막기 for one Capture, when what it holds is looser than blocked, or is blocked only while a conflict
    over its course's default is open: a restrict is what keeps it from going once that is settled (#228 decision 2)."""
    if not holders or all(holder.shown == "blocked" and not holder.borrowed for holder in holders):
        return ""
    choices = "".join(f"<option>{choice}</option>" for choice in RESTRICTED_TO)
    return (
        f'<form method="post" action="/captures/{escape(capture_id)}/restrict">{hidden("seed", new_id())}{_seen_fields(holders)}'
        f'<select name="to" aria-label="Make it">{choices}</select> <button>클라우드 전송 막기</button></form>'
    )


def _loosen_form(capture_id: str, holders: Sequence[capture_policy.Holder], lecture_inputs: set[str]) -> str:
    """클라우드 전송 허용 for one Capture holding no input of a lecture session, when what it holds is stricter than
    cloud_allowed."""
    if not holders or capture_id in lecture_inputs or all(holder.shown == "cloud_allowed" for holder in holders):
        return ""
    choices = "".join(f"<option>{choice}</option>" for choice in reversed(LOOSENED_TO))
    return (
        f'<form method="post" action="/captures/{escape(capture_id)}/loosen">{hidden("seed", new_id())}{_seen_fields(holders)}'
        f'<select name="to" aria-label="Let it be">{choices}</select> <button>클라우드 전송 허용</button> '
        "<small>cloud_allowed lets it, and what is made of it, go to the providers outside this computer on the allow-list; "
        "the jobs its policy held back run again, costing what they cost.</small></form>"
    )


def _view(attachment_id: str, name: str) -> str:
    return f' <a href="/attachments/{escape(attachment_id)}/media" aria-label="{escape(name)} 보기">보기</a>'


def _held_by_conflict(holder: capture_policy.Holder | None) -> str:
    """The stricter policy an open conflict over the holder's own value holds it to, or nothing. Escaped."""
    return "" if holder is None or holder.held_at == holder.shown else f" · 열린 충돌이 {escape(holder.held_at)}로 막는 중"


def _own_policy(holders: Sequence[capture_policy.Holder], page_sent: Sent | None) -> str:
    """A Capture that holds its policy itself (a link without a file): the policy in effect, whether it is the user's
    value (명시값) or the default it takes (기본값), and N of its snapshots. A default an open conflict over a course's
    asks for says so, as the course's page shows another."""
    def whose(holder: capture_policy.Holder) -> str:
        if holder.stored is not None:
            return "명시값"
        return "기본값, 과목 기본값의 열린 충돌" if holder.borrowed else "기본값"

    return "".join(
        f"<small>{escape(holder.shown)} ({whose(holder)}){_held_by_conflict(holder)}{sent_times(page_sent)}</small><br>"
        for holder in holders if holder.ref.entity is Entity.CAPTURE
    )


def _own_value_beside_files(holders: Sequence[capture_policy.Holder]) -> str:
    """A Capture with files that has a value of its own (#195 decision 1): that value, under the files."""
    return "".join(f"<br><small>Capture: {escape(holder.shown)} (명시값){_held_by_conflict(holder)}</small>" for holder in holders if holder.ref.entity is Entity.CAPTURE)


def _job_status(job: Job, redactor: Redactor) -> str:
    said = f"{job.job_type} {job.state}" + (f" ({job.outcome_code})" if job.outcome_code else "")
    if job.state in RETRYABLE or job.state is JobState.RETRY_WAIT:
        said += f": {redactor.redact(job.error or '')[:STATUS_ERROR_CHARS]}"
    return escape(said)


def _not_identified(identify_jobs: Sequence[Job]) -> str:
    """"yet" only while identify has still to run: one that failed or was cancelled waits for a retry or a reprocess."""
    return "not identified yet" if all(job.state in CANCELLABLE for job in identify_jobs) else "not identified"


def _file_status(statuses: Sequence[FileStatus], redactor: Redactor, unknown: Callable[[Sequence[Job]], str] = _not_identified) -> str:
    """Where an Attachment's processing stands, or a link Capture's page's: its media type (unknown, until refine
    finds it) and jobs on one line, and what refine found under it."""
    lines = []
    for status in statuses:
        parts = [escape(status.detected_mime or unknown(status.jobs)), *(_job_status(job, redactor) for job in status.jobs)]
        lines.append(f"<small>{' · '.join(parts)}</small>")
        lines += [f'<small class="fact">{escape(fact)}</small>' for fact in status.facts]
    return "".join(f"<br>{line}" for line in lines)


@router.get("/")
async def captures_page(request: Request) -> Response:
    admin = _admin(request)
    registry = admin.runner.context.registry
    shown = await admin.core.db.read(lambda snap: _captures_and_statuses(snap, registry, admin.core.blobs))
    captures, statuses, sent = shown.captures, shown.statuses, shown.sent
    imported, reprocessed = request.query_params.get("imported"), request.query_params.get("reprocessed")
    rows = []
    for capture in captures:
        holders = shown.holders.get(capture.id, [])
        by_id = {holder.ref.id: holder for holder in holders}
        files = "<br>".join(
            f'<a href="/attachments/{escape(attachment.id)}/original">{escape(shown.names[attachment.id])}</a>'
            f'{_view(attachment.id, shown.names[attachment.id]) if attachment.id in shown.pictures else ""}'
            f' <small>{escape(attachment.cloud_policy)}{_held_by_conflict(by_id.get(attachment.id))}{sent_times(sent.get(attachment.blob_sha256))}</small>'
            f' <small><a href="/blobs/{escape(attachment.blob_sha256)}/purge">purge</a></small>'
            + handwriting_admin.link(shown.written.get(attachment.id), shown.ink_sent)
            + _file_status(statuses[attachment.id], admin.redactor) + pages_admin.unread_html(admin, shown.unread.get(attachment.blob_sha256))
            for attachment in capture.attachments
        )
        link = _file_status(statuses[capture.id], admin.redactor, unknown=lambda _: "page")
        link += pages_admin.unread_html(admin, shown.unread.get(shown.snapshots.get(capture.id, "")))
        page_sent = shown.pages.get(capture.id)
        if files:
            files += _own_value_beside_files(holders)
            files += f"<br><small>page{sent_times(page_sent)}</small>" if page_sent is not None else ""
        files = f"{files}{link}" if files else _own_policy(holders, page_sent) + link.removeprefix("<br>")
        again = (f'<form method="post" action="/captures/{escape(capture.id)}/reprocess"><button>Reprocess</button></form>'
                 + _restrict_form(capture.id, holders) + _loosen_form(capture.id, holders, shown.lecture_inputs))
        rows.append(f"<tr><td>{escape(in_display_zone(capture.created_at))}</td><td>{escape(capture.origin_type)}</td><td>{files or '-'}</td><td>{again}</td></tr>")
    notice = f'<p class="notice">Imported as Capture <code>{escape(imported)}</code>.</p>' if imported else ""
    for capture in captures:
        if capture.id == imported:
            notice += "".join(
                f'<p class="warning">{escape(shown.names[attachment.id])}: {already_sent(sent[attachment.blob_sha256])}. '
                "These bytes went to a provider outside this computer before; making the new file stricter does not take that back.</p>"
                for attachment in capture.attachments if attachment.blob_sha256 in sent
            )
    if reprocessed:
        notice += f'<p class="notice">Reprocessing {escape(reprocessed)} Captures; the jobs page shows them.</p>'
    table = (
        "<table><tr><th>Taken <small>(Asia/Seoul)</small></th><th>From</th><th>Files</th><th></th></tr>" + "".join(rows) + "</table>"
        '<form method="post" action="/captures/reprocess"><p><button>Reprocess every Capture</button> '
        "<small>Reads every file again with the extractors this Hub runs now; the originals stay as they are.</small></p></form>"
        if rows
        else "<p>No Captures yet.</p>"
    )
    phone = "" if admin.device_settings.public_url is not None else f'<p class="notice" lang="ko">휴대폰이나 태블릿을 쓰려면 <a href="{phone_admin.PATH}">휴대폰 연결</a>에서 준비를 마쳐 주세요.</p>'
    return page("Captures", phone + await _backup_warning(admin) + _missing_tools(registry) + await handwriting_admin.notice(admin) + notice + table)


async def _reprocess(admin: Admin, capture_ids: Sequence[str] | None) -> ingest.Reprocessed:
    done = await admin.core.db.write(lambda tx: ingest.reprocess(tx, capture_ids))
    admin.runner.wake()
    return done


@router.post("/captures/reprocess")
async def reprocess_all_form(request: Request) -> Response:
    done = await _reprocess(_admin(request), None)
    return RedirectResponse(f"/?reprocessed={len(done.captures)}", status_code=303)


@router.post("/captures/{capture_id}/reprocess")
async def reprocess_form(request: Request, capture_id: str) -> Response:
    try:
        done = await _reprocess(_admin(request), [capture_id])
    except NoSuchCapture:
        return page("Not found", "<p>No such Capture.</p>", status=404)
    return RedirectResponse(f"/?reprocessed={len(done.captures)}", status_code=303)


@dataclass(frozen=True)
class _Words:
    """What the pages of one way say."""
    done: str
    refused: str
    beyond: str
    made: str


WORDS = {
    capture_policy.RESTRICT: _Words("Restricted", "Not restricted", "looser",
                                    "the next send of these files, or of anything made of them, is refused; the jobs are left as they are."),
    capture_policy.LOOSEN: _Words("Loosened", "Not loosened", "stricter",
                                  "what their policy held back runs again where its provider takes it; each file says what still waits."),
}


async def _changed_form(request: Request, capture_id: str, way: capture_policy.Way) -> Response:
    """클라우드 전송 막기 (#8 decision 28) or 클라우드 전송 허용 (decision 32(a)): the Capture's files beyond the choice
    patched to it, then 303 to what it did (Post/Redirect/Get), so reloading the answer sends nothing again."""
    admin = _admin(request)
    words = WORDS[way]
    form = await request.form()
    to, seed = str(form.get("to") or ""), str(form.get("seed") or "")
    seen = {str(name).removeprefix(FROM): str(value) or None for name, value in form.multi_items() if str(name).startswith(FROM)}
    if not UUID.fullmatch(capture_id) or not UUID.fullmatch(seed) or not seen or not all(UUID.fullmatch(each) for each in seen):
        return _refused(words.refused, f"{way.name.capitalize()} from the Captures page: it names the Capture, its files and what each is now.")
    if not await admin.core.db.read(lambda snap: capture_policy.holders_of(snap, capture_id)):
        return page("Not found", "<p>No such Capture.</p>", status=404)
    try:
        if way is capture_policy.LOOSEN:
            done = await capture_policy.loosen(admin.core, admin.gateway, capture_id, seen, to, seed, now=admin.clock())
            admin.runner.wake()
        else:
            done = await capture_policy.restrict(admin.core, capture_id, seen, to, seed)
    except (NotRestrictable, NotLoosenable) as error:
        return _refused(words.refused, str(error))
    gone = "".join(f"&gone={each}" for each in done.gone)
    return RedirectResponse(f"/captures/{capture_id}/{way.name}ed?to={to}&seed={seed}{gone}", status_code=303)


@router.post("/captures/{capture_id}/restrict")
async def restrict_form(request: Request, capture_id: str) -> Response:
    return await _changed_form(request, capture_id, capture_policy.RESTRICT)


@router.post("/captures/{capture_id}/loosen")
async def loosen_form(request: Request, capture_id: str) -> Response:
    return await _changed_form(request, capture_id, capture_policy.LOOSEN)


def _page_row(each: capture_policy.PageOutcome) -> str:
    went = already_sent(each.sent)
    said = [f"<strong>{went}</strong>"] if went else []
    said += [f"held back: {escape(why)}" for why in each.held]
    return f"<li>page {escape(each.name)}: {'; '.join(said)}</li>"


def _kept_why(kept: capture_policy.Kept, to: str) -> str:
    whose = "an open conflict over its course's default asked for" if kept is capture_policy.Kept.BY_CONFLICT else "its course's default was"
    return f"stricter than the {escape(to)} chosen: {whose} blocked, and {escape(to)} would have loosened it"


def _past_default(holder: capture_policy.Holder) -> str:
    """A link let go further than its course's default: the default may have become stricter since the page was drawn,
    and the link's own value goes over it from now on (#187)."""
    if not holder.past_default:
        return ""
    whose = " (an open conflict over its course's default asks for that)" if holder.default.by_conflict else ""
    return f"; the default it would take is {escape(holder.default.policy)} now{whose}, and it keeps {escape(holder.shown)} of its own until you restrict it"


def _outcome_row(each: capture_policy.FileOutcome, to: str, way: capture_policy.Way, called: Mapping[str, str]) -> str:
    """called names the files, by Attachment."""
    holder = each.holder
    if holder is None:
        return f"<li>file {escape(each.ref.id[:8])}: 사라짐 (purged after the page was drawn)</li>"
    name = escape(called[holder.ref.id] if holder.name is None else holder.name)
    now = escape(holder.shown)
    waits = "".join(f"; held back: {escape(why)}" for why in each.held)
    if each.change is capture_policy.Change.MADE:
        went = [already_sent(each.sent)] if each.sent else []
        went += [f"필기는 {already_sent(each.ink_sent)}"] if each.ink_sent else []
        made = escape(capture_policy.stored_as(to, each.kept))
        if each.kept is not None:
            made += f" ({_kept_why(each.kept, to)}; it stays blocked until you let it go)"
        if way is capture_policy.LOOSEN:
            made += _past_default(holder)
        return f"<li>{name}: made {made}" + "".join(f" <strong>{said}</strong>" for said in went) + f"{waits}</li>"
    if each.change is capture_policy.Change.LOST and each.open_records:
        records = "".join(f' <a href="/conflicts/{escape(record)}">its conflict</a>' for record in each.open_records)
        if each.kept is not None:
            records += f" asks for {escape(capture_policy.stored_as(to, each.kept))} ({_kept_why(each.kept, to)})"
        if holder.held_at != holder.shown:
            return f"<li>{name}: changed since the page was drawn;{records}; while that conflict is open it is held back at {escape(holder.held_at)}{waits}</li>"
        return f"<li>{name}: changed since the page was drawn, so it stays {now};{records}{waits}</li>"
    if each.change is capture_policy.Change.LOST:
        return f"<li>{name}: changed since the page was drawn; its conflict was settled since, and it is {now}{waits}</li>"
    if each.change is capture_policy.Change.NO_RECORD:
        return f"<li>{name}: 기록 없음 (no {way.name} of this page is on record for it); it is {now}{waits}</li>"
    return f"<li>{name}: already {now}{waits}</li>"


async def _changed_page(request: Request, capture_id: str, way: capture_policy.Way) -> Response:
    """What a 클라우드 전송 막기 or 클라우드 전송 허용 did, read back from what the applier recorded for its patches and
    from the files and jobs as they are: made (after a restrict with 이미 N회 전송됨(회수 불가), after a loosen with why
    a job still waits), lost to a change since the page was drawn (its conflict open or settled), gone to a purge,
    already as far, or with no record (another page's seed, or older than mutations.RESULT_RETENTION)."""
    admin = _admin(request)
    words = WORDS[way]
    to, seed = request.query_params.get("to", ""), request.query_params.get("seed", "")
    gone = tuple(each for each in request.query_params.getlist("gone") if UUID.fullmatch(each))
    if not UUID.fullmatch(capture_id) or not UUID.fullmatch(seed) or to not in way.choices:
        return _refused(words.refused, f"{way.name.capitalize()} from the Captures page.")
    def read(snap: Snapshot) -> tuple[list[capture_policy.FileOutcome], capture_policy.PageOutcome | None, dict[str, str]]:
        files = capture_policy.outcome(snap, capture_id, seed, to, gone, way, admin.gateway)
        held = [store.get(snap, each.ref) for each in files if each.holder is not None and each.holder.name is None]
        called = {attachment["id"]: names.shown_name(snap, attachment) for attachment in held}
        return files, capture_policy.page_outcome(snap, capture_id, to, way, admin.gateway, files), called

    found, page_of, called = await admin.core.db.read(read)
    if not found:
        return page("Not found", "<p>No such Capture.</p>", status=404)
    changes = {each.change for each in found}
    said = []
    if any(each.open_records for each in found):
        said.append('<p class="warning">Files of the Capture changed since the page was drawn, so the Hub kept what they have; their patches '
                    'wait as conflicts: see the <a href="/conflicts">Conflicts page</a>.</p>')
    if capture_policy.Change.NO_RECORD in changes:
        said.append(f'<p class="warning">기록 없음: no {way.name} of this page is on record for files still {words.beyond} than {escape(to)} (the link is '
                    f"another page's, or older than the time results are kept). {way.name.capitalize()} them from the <a href=\"/\">Captures page</a>.</p>")
    if capture_policy.Change.GONE in changes:
        said.append(f"<p>Files purged after the page was drawn are gone; the others were {words.done.lower()}.</p>")
    if capture_policy.Change.MADE in changes:
        stored = dict.fromkeys(capture_policy.stored_as(to, each.kept) for each in found if each.change is capture_policy.Change.MADE)
        said.append(f"<p>Made {escape(', '.join(stored))}: {words.made}</p>")
    if changes == {capture_policy.Change.UNCHANGED}:
        said.append(f"<p>No file of the Capture was {words.beyond} than {escape(to)}; nothing changed.</p>")
    rows = "".join(_outcome_row(each, to, way, called) for each in found) + (_page_row(page_of) if page_of is not None else "")
    return page(words.done, "".join(said) + f"<ul>{rows}</ul>" + '<p><a href="/">Back to the Captures</a></p>')


@router.get("/captures/{capture_id}/restricted")
async def restricted_page(request: Request, capture_id: str) -> Response:
    return await _changed_page(request, capture_id, capture_policy.RESTRICT)


@router.get("/captures/{capture_id}/loosened")
async def loosened_page(request: Request, capture_id: str) -> Response:
    return await _changed_page(request, capture_id, capture_policy.LOOSEN)


ORIGINAL_HEADERS = {"x-content-type-options": "nosniff", "content-security-policy": "sandbox"}
"""What an original is sent with, as a download or to play: nothing in it runs in this origin."""


async def _attachment(core: Core, attachment_id: str) -> dict | None:
    row = await core.db.read(lambda snap: snap.execute("SELECT data FROM attachments WHERE id = ?", (attachment_id,)).fetchone())
    return None if row is None else json.loads(row[0])


def _held(core: Core, attachment: dict) -> Path | None:
    path = core.blobs.path_of(attachment["blob_sha256"])
    return path if path.is_file() else None


@router.get("/attachments/{attachment_id}/original")
async def original(request: Request, attachment_id: str) -> Response:
    core = _admin(request).core

    def read(snap: Snapshot) -> tuple[dict, str] | None:
        found = store.get(snap, EntityRef(Entity.ATTACHMENT, attachment_id))
        return None if found is None else (found, names.shown_name(snap, found))

    found = await core.db.read(read)
    if found is None:
        return page("Not found", "<p>No such Attachment.</p>", status=404)
    attachment, name = found
    path = _held(core, attachment)
    if path is None:
        return page("Missing", "<p>The original is missing from the Blob store.</p>", status=404)
    return FileResponse(path, media_type="application/octet-stream", filename=name, headers=ORIGINAL_HEADERS)


@router.get("/attachments/{attachment_id}/media")
async def played(request: Request, attachment_id: str) -> Response:
    """The original inline, for an <audio> or <img> of a page; FileResponse answers its byte ranges."""
    core = _admin(request).core
    attachment = await _attachment(core, attachment_id)
    if attachment is None:
        return page("Not found", "<p>No such Attachment.</p>", status=404)
    media_type = media.shown_type(attachment)
    if media_type is None:
        return page("Not playable", "<p>This file is not of a type the Hub plays or shows; download its original.</p>", status=415)
    path = _held(core, attachment)
    if path is None:
        return page("Missing", "<p>The original is missing from the Blob store.</p>", status=404)
    return FileResponse(path, media_type=media_type, headers=ORIGINAL_HEADERS)


@router.get("/import")
async def import_page(request: Request) -> Response:
    sessions = await _admin(request).core.db.read(lambda snap: lecture_sessions(snap, PAGE_ROWS))
    options = '<option value="">the course or global default</option>' + "".join(f"<option>{policy}</option>" for policy in CLOUD_POLICIES)
    choices = '<option value="">none</option>' + "".join(
        f'<option value="{escape(session.id)}">{escape(" · ".join(part for part in (session.date, session.course, session.title) if part))}</option>'
        for session in sessions
    )
    return page(
        "Import",
        '<form method="post" action="/import" enctype="multipart/form-data">'
        '<p><input class="drop" type="file" name="files" multiple required aria-label="Drop files here or choose them"></p>'
        f'<p><label>Lecture session <select name="lecture_session">{choices}</select></label></p>'
        f'<p><label>cloud_policy <select name="cloud_policy">{options}</select></label></p>'
        "<p><button>Import as one Capture</button></p></form>",
    )


def _refused(title: str, reason: str) -> Response:
    return page(title, f"<p>{escape(reason)}</p>", status=400)


@router.post("/import")
async def import_form(request: Request) -> Response:
    admin = _admin(request)
    try:
        form = await stage_form(request.headers.get("content-type", ""), request.stream(), admin.core.layout.staging)
    except FormRefused as error:
        return _refused("Import refused", str(error))
    try:
        policy, session = form.fields.get("cloud_policy") or None, form.fields.get("lecture_session") or None
        if not form.files:
            return _refused("Import refused", "choose or drop at least one file")
        if policy is not None and policy not in CLOUD_POLICIES:
            return _refused("Import refused", f"cloud_policy is one of {', '.join(CLOUD_POLICIES)}")
        if session is not None and await admin.core.db.read(lambda snap: lecture_session(snap, session)) is None:
            return _refused("Import refused", "the lecture session chosen is not in the Hub, or is in the trash")
        links = [f"item:{session}"] if session else []
        imported = await import_files(
            admin.core, [staged.path for staged in form.files], names=[staged.name for staged in form.files], links=links, cloud_policy=policy,
        )
    except UnimportableFile as error:
        return _refused("Import refused", str(error))
    finally:
        form.discard()
    admin.runner.wake()
    if imported.result["result"] != "applied":
        return _refused("Import refused", f"the Hub answered {imported.result['result']}: {imported.result.get('reason', '')}")
    return RedirectResponse(f"/?imported={imported.capture_id}", status_code=303)


def _job_row(job: Job, redactor: Redactor, unread: str) -> str:
    """unread names the pages the job's reading left unread, escaped, or is empty."""
    actions = [unread]
    if job.state in RETRYABLE and not jobs.is_released(job):
        actions.append(f'<form method="post" action="/jobs/{escape(job.id)}/retry"><button>Retry</button></form>')
    if job.state in CANCELLABLE:
        actions.append(f'<form method="post" action="/jobs/{escape(job.id)}/cancel"><button>Cancel</button></form>')
    error = redactor.redact(job.error or "")[:300]
    return (
        f"<tr><td>{escape(job.job_type)}</td><td>{escape(job.state)}</td><td>{job.attempts}</td><td>{escape(job.subject_ref)}</td>"
        f"<td>{escape(job.outcome_code or '')}</td><td>{escape(error)}</td><td>{escape(job.updated_at)}</td><td>{''.join(actions)}</td></tr>"
    )


@router.get("/jobs")
async def jobs_page(request: Request) -> Response:
    admin = _admin(request)

    def listed(snap: Snapshot) -> tuple[list[Job], dict[str, lectures.Unread]]:
        found = jobs.latest(snap, PAGE_ROWS, quiet=(overlays.OVERLAY,))
        read = [job.subject_ref.removeprefix("blob:") for job in found if job.job_type == lectures.OCR]
        return found, {each.artifact["job_key"]: each for each in lectures.unread_of(snap, admin.core.blobs, read).values()}

    latest, unread = await admin.core.db.read(listed)
    quiet = '<p><small>A job that draws handwriting is listed only when it failed. The page the ink is on, under <a href="/handwriting">Handwriting</a>, says what is not drawn yet and why.</small></p>'
    if not latest:
        return page("Jobs", f"<p>No jobs to show.</p>{quiet}")
    head = "<tr><th>Type</th><th>State</th><th>Attempts</th><th>Subject</th><th>Outcome</th><th>Error</th><th>Changed</th><th></th></tr>"
    return page("Jobs", "<table>" + head + "".join(_job_row(job, admin.redactor, pages_admin.unread_html(admin, unread.get(job.job_key))) for job in latest) + f"</table>{quiet}")


async def _retry(admin: Admin, job_id: str) -> Job:
    job = await admin.core.db.write(lambda tx: jobs.retry(tx, job_id, now=datetime.now(UTC)))
    admin.runner.wake()
    return job


async def _cancel(admin: Admin, job_id: str) -> Job:
    return await admin.runner.cancel(job_id)


def _job_change(change: Callable[[Admin, str], object], *, api: bool) -> Callable[[Request, str], object]:
    async def endpoint(request: Request, job_id: str) -> Response:
        try:
            job = await change(_admin(request), job_id)
        except NoSuchJob:
            return JSONResponse({"error": "no such job"}, status_code=404) if api else page("Not found", "<p>No such job.</p>", status=404)
        except NotRetryable as error:
            return JSONResponse({"error": str(error)}, status_code=409) if api else page("Not retried", f"<p>{escape(str(error))}</p>", status=409)
        return JSONResponse({"id": job.id, "state": job.state}) if api else RedirectResponse("/jobs", status_code=303)

    return endpoint


@router.get("/backup")
async def backup_page(request: Request) -> Response:
    admin = _admin(request)
    last = await admin.core.db.read(backup.last_backup)
    done = (
        f"<p>The last backup, generation <code>{escape(last.generation)}</code>, finished {escape(last.finished_at)} in <code>{escape(last.target)}</code>.</p>"
        if last is not None
        else ""
    )
    return page(
        "Backup",
        await _backup_warning(admin) + done
        + '<form method="post" action="/backup"><p><label>Folder on the backup drive '
        f'<input name="target" value="{escape(last.target) if last else ""}" required></label></p>'
        "<p><button>Back up now</button></p></form>"
        f"<p>The drive keeps the newest {admin.backup_settings.keep} generations. Backups are not encrypted: keep the drive safe.</p>",
    )


def _generation_report(made: backup.Generation) -> str:
    missing = (
        f'<p class="warning">{len(made.missing)} Blobs were missing from the Hub and are not in it; run <code>campuslife-hub fsck</code>.</p>'
        if made.missing
        else ""
    )
    pruned = f"<p>Removed the older generations {escape(', '.join(made.pruned))}.</p>" if made.pruned else ""
    return (
        f"<p>Generation <code>{escape(made.name)}</code> in <code>{escape(str(made.target))}</code>: {made.blobs} Blobs, {made.copied} copied.</p>"
        + missing + pruned
    )


@router.post("/backup")
async def backup_form(request: Request) -> Response:
    admin = _admin(request)
    target = str((await request.form()).get("target") or "").strip()
    if not target:
        return _refused("Backup refused", "name the folder on the backup drive")
    try:
        made = await backup.back_up(admin.core, Path(target), keep=admin.backup_settings.keep)
    except BACKUP_FAILURES as error:
        return _refused("Backup failed", str(error))
    return page("Backed up", _generation_report(made))


def _share_line(share: Share) -> str:
    if not share.going:
        return f"{share.of} {share.gone}개는 앞서 지워졌고, 남은 자료가 더 지워집니다"
    return f"{share.of} {share.going}개가 지워집니다" + (f". {share.gone}개는 앞서 지워졌습니다" if share.gone else "")


def _purge_plan_page(plan: PurgePlan, keep: int, sent: Sent | None, ink_sent: Sent | None) -> Response:
    target = plan.target
    files = escape(", ".join(plan.filenames)) or "no file names"
    gone = (
        f"<li>{len(target.attachments)} Attachments: {files}</li>"
        f"<li>{len(target.artifacts)} Artifacts made from it, such as transcripts, summaries and renditions</li>"
        f"<li>{len(target.suggestions)} Suggestions</li><li>{len(target.relations)} Relations</li>"
        + (f"<li>필기 {plan.handwritten_pages}쪽: what every device wrote on it, and all its earlier strokes. Handwriting cannot be made again</li>" if plan.handwritten_pages else "")
    )
    notes = ""
    if plan.dependents:
        boxes = "".join(
            f'<li><label><input type="checkbox" name="delete_item" value="{escape(each.id)}"> {escape(each.title)}'
            f"{' (card)' if each.kind == 'flashcard' else ''}{' (in the trash)' if each.deleted else ''}</label> <small>{_share_line(each.share)}</small></li>"
            for each in plan.dependents
        )
        notes = (
            "<fieldset><legend>Delete these Notes and cards too?</legend><p>Each was forked from what goes, or is an answer saved from it. A card takes its recalls with it. "
            f"Those not chosen stay, marked as having lost their evidence.</p><ul>{boxes}</ul></fieldset>"
        )
    if plan.found_by_citation_only:
        notes += (
            f'<p class="warning">저장한 답 {plan.found_by_citation_only}개는 인용한 근거로만 찾습니다: they do not say everything they were written '
            "from, so one written from this file without citing it is not listed.</p>"
        )
    if plan.carried_policy is not None:
        notes += (
            f'<p class="warning">이 파일의 필기를 이월받은 다른 판의 필기는 남고, 지울 때의 정책({plan.carried_policy})을 계속 따릅니다. 그 판에 새로 쓰는 필기도 그렇습니다. '
            "지운 뒤에는 이 정책을 나중에 느슨하게 할 수 없습니다.</p>"
        )
    if plan.accepted_kept:
        notes += f"<p>수락해 만든 Item {plan.accepted_kept}개는 남습니다: what they were accepted from goes, and nothing marks them.</p>"
    return page(
        "Purge",
        f"<p>Purging removes this file at once, without the trash, with everything made from it:</p><ul>{gone}</ul>"
        + (f'<p class="warning">{already_sent(sent)}: the purge removes it from this computer, not from the providers it went to.</p>' if sent else "")
        + (f'<p class="warning">필기는 {already_sent(ink_sent)}: the purge removes the handwriting from this computer, not from the providers it went to.</p>' if ink_sent else "")
        + f'<form method="post" action="/blobs/{escape(plan.blob)}/purge">{notes}'
        '<p class="notice">이 파일을 담은 휴대폰과 iPad의 원본도 다음 동기화 때 지워집니다. 사용자가 따로 저장한 파일과 아직 보내지 않은 Capture는 남습니다. '
        '동기화하지 않는 기기와 다른 Hub로 옮긴 기기의 원본도 남습니다.</p>'
        '<p class="notice">Backup generations on the backup drive still hold it and what was made from it; they leave the drive '
        f"as newer backups replace them (the newest {keep} are kept).</p><p><button>Purge now</button></p></form>",
    )


async def _plan(admin: Admin, blob: str) -> PurgePlan | None:
    if not SHA256.fullmatch(blob):
        return None
    try:
        return await admin.core.db.read(lambda snap: purge.plan(snap, blob))
    except PurgeRefused:
        return None


@router.get("/blobs/{blob}/purge")
async def purge_page(request: Request, blob: str) -> Response:
    admin = _admin(request)
    plan = await _plan(admin, blob)
    if plan is None:
        return page("Not found", "<p>The Hub holds nothing of that Blob.</p>", status=404)
    sent, ink_sent = await admin.core.db.read(
        lambda snap: (of_blobs(snap, [blob]), of_groups(snap, {blob: handwriting.payloads_of(snap, plan.target.layers) - {blob}})))
    return _purge_plan_page(plan, admin.backup_settings.keep, sent.get(blob), ink_sent.get(blob))


@router.post("/blobs/{blob}/purge")
async def purge_form(request: Request, blob: str) -> Response:
    admin = _admin(request)
    if await _plan(admin, blob) is None:
        return page("Not found", "<p>The Hub holds nothing of that Blob.</p>", status=404)
    form = await request.form()
    if "delete_fork" in form:
        return page(
            "Purge refused",
            "<p>This page was drawn before the Hub was updated, so what was chosen on it cannot be read. Nothing was purged. "
            f'<a href="/blobs/{escape(blob)}/purge">Open the page again</a>.</p>',
            status=400,
        )
    chosen = [str(item_id) for item_id in form.getlist("delete_item")]
    try:
        purged = await purge.purge_blob(admin.core.db, admin.core.blobs, blob, delete_items=chosen, hooks=admin.core.purge_hooks)
    except PurgeRefused as error:
        return _refused("Purge refused", str(error))
    for job_id in purged.cancelled:
        await admin.runner.cancel(job_id)
    admin.runner.wake()
    target = purged.target
    left = (
        '<p class="warning">Part of the clean-up is left for the next maintenance: '
        + escape("; ".join([*(f"hook {name} failed" for name in purged.failed_hooks), *(f"{kept.path}: {kept.reason}" for kept in purged.kept), *([purge.WAL_KEPT_REASON] if purged.wal_kept else [])]))
        + "</p>"
        if not purged.finished
        else ""
    )
    return page(
        "Purged",
        f"<p>Removed {len(target.attachments)} Attachments, {len(target.artifacts)} Artifacts, {len(target.suggestions)} Suggestions, "
        f"{len(target.relations)} Relations, {len(target.items)} Notes and cards and {len(target.recalls)} recalls.</p>"
        + (f"<p>{len(target.layers)} layers of handwriting went with it.</p>" if target.layers else "")
        + (f"<p>{len(purged.marked)} Notes and cards stay, marked as having lost their evidence.</p>" if purged.marked else "")
        + left,
    )


@router.get("/login")
async def login(request: Request) -> Response:
    code = request.query_params.get("code")
    session = _admin(request).auth.start_session(code) if code else None
    if session is None:
        return page(
            "로그인 링크가 끝났습니다",
            f"<p>이 링크는 이미 쓰였거나 시간이 지났습니다.</p>{OPEN_AGAIN}",
            status=401,
            signed_in=False,
            lang="ko",
        )
    response = RedirectResponse("/", status_code=303)
    response.set_cookie(SESSION_COOKIE, session, max_age=int(SESSION_LIFETIME.total_seconds()), path="/", httponly=True, samesite="strict")
    return response


@router.post("/logout")
async def logout(request: Request) -> Response:
    session = session_cookie(request.headers)
    if session is not None:
        _admin(request).auth.end_session(session)
    response = page("로그아웃했습니다", OPEN_AGAIN, signed_in=False, lang="ko")
    response.delete_cookie(SESSION_COOKIE, path="/", httponly=True, samesite="strict")
    return response


@router.post(HELLO_PATH)
async def api_hello(request: Request) -> Response:
    try:
        body = await request.json()
    except ValueError:
        body = None
    fields = body if isinstance(body, dict) else {}
    answer = _admin(request).auth.hello(request.scope[LISTENER_SCOPE_KEY], fields.get("nonce"), fields.get("mac"))
    if answer is None:
        return JSONResponse({"error": "a hello is {nonce: 64 hex digits, mac: their HMAC under the admin token}"}, status_code=401)
    hub_nonce, proof = answer
    return JSONResponse({"nonce": hub_nonce, "proof": proof})


@router.post("/api/login")
async def api_login(request: Request) -> Response:
    code = _admin(request).auth.issue_login_code()
    return JSONResponse({"url": f"http://{request.scope[LISTENER_SCOPE_KEY]}/login?code={code}"})


def _strings(value: object) -> list[str] | None:
    return value if isinstance(value, list) and all(isinstance(item, str) for item in value) else None


@router.post("/api/import")
async def api_import(request: Request) -> Response:
    admin = _admin(request)
    try:
        body = await request.json()
    except ValueError:
        body = None
    if not isinstance(body, dict):
        body = {}
    paths, links, policy = _strings(body.get("paths")), _strings(body.get("links", [])), body.get("cloud_policy")
    if not paths or links is None or policy not in (None, *CLOUD_POLICIES):
        return JSONResponse({"error": "the body is {paths: [str, ...], links?: [str, ...], cloud_policy?: str}"}, status_code=400)
    try:
        imported = await import_files(admin.core, [Path(path) for path in paths], links=links, cloud_policy=policy)
    except (UnimportableFile, OSError) as error:
        return JSONResponse({"error": str(error)}, status_code=400)
    admin.runner.wake()
    return JSONResponse({"capture_id": imported.capture_id, "result": imported.result})


@router.post("/api/reprocess")
async def api_reprocess(request: Request) -> Response:
    try:
        body = await request.json()
    except ValueError:
        body = None
    body = body if isinstance(body, dict) else {}
    capture_id, every = body.get("capture_id"), body.get("all")
    if not ((isinstance(capture_id, str) and every is None) or (capture_id is None and every is True)):
        return JSONResponse({"error": "the body is {capture_id: str} or {all: true}"}, status_code=400)
    try:
        done = await _reprocess(_admin(request), None if every else [capture_id])
    except NoSuchCapture:
        return JSONResponse({"error": f"no Capture {capture_id}"}, status_code=404)
    return JSONResponse({"nonce": done.nonce, "captures": list(done.captures)})


@router.post("/api/backup")
async def api_backup(request: Request) -> Response:
    admin = _admin(request)
    try:
        body = await request.json()
    except ValueError:
        body = None
    body = body if isinstance(body, dict) else {}
    target, keep = body.get("target"), body.get("keep", admin.backup_settings.keep)
    if not isinstance(target, str) or not target.strip() or type(keep) is not int or keep < 1:
        return JSONResponse({"error": "the body is {target: a folder on the backup drive, keep?: generations to keep, at least 1}"}, status_code=400)
    try:
        made = await backup.back_up(admin.core, Path(target), keep=keep)
    except BACKUP_FAILURES as error:
        return JSONResponse({"error": str(error)}, status_code=400)
    return JSONResponse(
        {"generation": made.name, "target": str(made.target), "finished_at": made.finished_at, "blobs": made.blobs, "copied": made.copied,
         "missing": list(made.missing), "pruned": list(made.pruned)}
    )


@router.get("/api/status")
async def api_status(request: Request) -> Response:
    admin = _admin(request)
    counts = await admin.core.db.read(jobs.counts)
    open_conflicts = await admin.core.db.read(conflict_records.open_count)
    last = await admin.core.db.read(backup.last_backup)
    settings = admin.backup_settings
    return JSONResponse(
        {
            "hub_id": admin.core.identity.hub_id,
            "data_root": str(admin.core.layout.root),
            "jobs": {state.value: count for state, count in counts.items()},
            "backup": {
                "last": None if last is None else asdict(last),
                "overdue": backup.is_overdue(last, now=admin.clock(), warn_after=settings.warn_after),
                "warn_after_days": settings.warn_after.days,
                "keep": settings.keep,
            },
            "ports": {"admin": admin.admin_port, "sync": admin.sync_port},
            "devices": {"public_url": admin.device_settings.public_url, "dormant_after_days": admin.device_settings.dormant_after.days},
            "conflicts": {"open": open_conflicts},
            "tools": {name: asdict(tool) for name, tool in admin.runner.context.registry.tools.items()},
            **admin.status(),
        }
    )


@router.post("/api/stop")
async def api_stop(request: Request) -> Response:
    _admin(request).stop()
    return JSONResponse({"stopping": True})


for action, change in (("retry", _retry), ("cancel", _cancel)):
    router.add_api_route(f"/jobs/{{job_id}}/{action}", _job_change(change, api=False), methods=["POST"])
    router.add_api_route(f"/api/jobs/{{job_id}}/{action}", _job_change(change, api=True), methods=["POST"])


def create_app(admin: Admin, *, port: int, routers: Sequence[APIRouter] = ()) -> AdminGuard:
    """The admin app for the listener on 127.0.0.1:port, its device, review, conflict, search, question, lecture, card, summary, approval, provider, cost and handwriting routes included; routers
    are added behind the same guard."""
    app = FastAPI(openapi_url=None, docs_url=None, redoc_url=None, telemetry=NO_TELEMETRY)
    for added in (
        router, device_admin.router, phone_admin.router, item_admin.router, planner_admin.router, review_admin.router, conflicts_admin.router, search_admin.router, qa_admin.router,
        lecture_admin.router, cards_admin.router, summary_admin.router, approvals_admin.router, provider_admin.router, costs_admin.router, pages_admin.router, handwriting_admin.router, *routers,
    ):
        app.include_router(added)
    app.state.admin = admin
    return AdminGuard(approvals_admin.counting(conflicts_admin.counting(app, admin), admin), admin.auth, port)
