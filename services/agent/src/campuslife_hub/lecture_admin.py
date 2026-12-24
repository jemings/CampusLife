"""Lecture sessions and their AI notes on the admin listener (#8 decisions 22, 23, 24, 25 and 27).

- GET /lectures: the lecture sessions, the latest date first.
- GET /lectures/{id}: the session's AI note, the current lecture_note Artifact about it (decision 4), block by block
  with the places each rests on, played or shown where they are (evidence), and the note's warnings as sentences.
  ?version=<artifact id> shows an older note of the session, read only. Below it: 다시 만들기, or, while the note
  job has yet to finish, where it stands; the older notes; and the Notes forked from any of them.
- POST /lectures/{id}/fork: the note as a Note of the user's own (D9: forking accepts it), one create through the
  Mutation applier named from a seed the page drew, so a second send writes nothing. Its body is the blocks in
  order, each block that rests on something ending in a footnote mark [^k] whose ref in fields.refs holds the
  block's Locators (decision 25).
- POST /lectures/{id}/cards: a flashcard of each question or quiz of the note the user chose (#66 decision 1), one create
  a block named from the seed the page drew and the block's place in the note, so the form sent again makes only what it
  did not make before. A block with a live card (cards.already_made) says already made and is not chosen beforehand;
  chosen on purpose it is made again, but one whose card was made after the form was drawn is skipped, and the page says
  so, as it does of a card the form made before that is in the trash or gone.
- POST /lectures/{id}/regenerate: lectures.regenerate under the nonce the page drew; the runner is woken either way, for
  an input's job it may have queued.
- Held back, on the session's page: the recordings, photos and files a policy keeps from the routed provider of their
  job (a file's page reading, if it has one) or of the note, whose adapter this Hub has; a file whose page reading
  waits for a provider is still offered when the note's provider is kept from its text. Those held back by what
  클라우드 처리 허용 patches (lectures.Target: their own policy, or their Capture's own value) get its form, one for
  each lecture Capture with the others of the session holding the same bytes (lectures.Release, #197 decisions 1 and
  5), naming each Target with the policy shown and each Capture's value under the files as `Capture: <value> (명시값)`;
  one held stricter elsewhere (an open conflict, a Capture outside the session) says why. A lecture Capture's
  web_snapshot Attachment below cloud_allowed gets the form too, named as `링크 스냅샷: <value>` (#203 decision 6).
- A note narrower than the one planning would write now, when that one is not coming: what it was written without, in
  one line, and 다시 만들기 (lectures.lacking, #245 decision 4). Nothing is sent until it is pressed.
- With no note job: why there is none (lectures.why_unplanned, #203 decision 1), 다시 만들기 when nothing holds it back. A job blocked for want of a
  provider or its adapter, or by one kept off the allow-list, points to the Providers page instead (decision 23).
- Awaiting approval, on the session's page: 승인을 기다리는 입력 n개, the inputs the note waits for while their sends
  wait for the user's approval (lectures.awaiting_inputs, #189 decision 6), with the way to the Approvals page.
- POST /lectures/{id}/allow-cloud: lectures.allow_cloud for the Release of one Capture of the session, then 303 to the
  session; a patch that lost its compare-and-set shows the way to the Conflicts page, naming a Capture's value apart
  from the files, and a form naming what is no longer a Target (a Capture's value removed since) is refused.

What a note holds came from a model, and a session's title from a user: each is escaped where it is written.
"""

from __future__ import annotations

import asyncio
import json
from collections import Counter
from collections.abc import Collection, Mapping, Sequence
from dataclasses import dataclass
from html import escape
from typing import TYPE_CHECKING

from campuslife_contracts import validate
from fastapi import APIRouter, Request
from fastapi.responses import RedirectResponse, Response

from . import artifacts, cards, citations, created, evidence, jobs, lectures, mutations, pages_admin, policy, purge, qa, store
from .admin_page import page
from .db import Snapshot
from .item_admin import refused_lines, violation_line
from .item_form import derived, hidden, in_display_zone, new_id
from .jobs import Job, JobState, OutcomeCode
from .listing import LectureSessionSummary, lecture_session, lecture_sessions
from .outcomes import Applied
from .providers import Capability
from .providers import settings as provider_settings
from .review_admin import UUID, answer, applied_or_refused, apply_as_hub, outcome_of, refused
from .search_admin import files_of
from .store import Entity, EntityRef

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()

SESSION_ROWS = 200
ERROR_CHARS = 300
FORKED_TITLE = "{title} 노트"
FROM = "from:"
"""The prefix of a field naming what the allow form patches (lectures.Target), its value the policy the page showed."""
CAPTURE_VALUE = "{n} Capture's own cloud_policy"
CAPTURE_VALUES = "{n} Captures' own cloud_policies"
FILE = "{n} recording, photo or file"
FILES = "{n} recordings, photos and files"
CALLED = {"audio_segment": ("a recording", "recordings"), "photo": ("a photo", "photos")}
"""What an input without a name is called by its Attachment's role, and several of them; any other is a file."""
A_FILE = ("a file", "files")
SNAPSHOT = "{n} link snapshot"
SNAPSHOTS = "{n} link snapshots"


def _admin(request: Request) -> Admin:
    return request.app.state.admin


def _plural(count: int, one: str, many: str) -> str:
    return one.format(n=count) if count == 1 else many.format(n=count)


WARNINGS = {
    "inputs_excluded": lambda n: f"{n}개 제외: " + _plural(
        n, "{n} recording, photo or file whose cloud_policy does not let it go to the note's provider is not in this note.",
        "{n} recordings, photos and files whose cloud_policy does not let them go to the note's provider are not in this note."),
    "inputs_truncated": lambda n: _plural(
        n, "{n} block past what one note's prompt holds is not in this note.", "{n} blocks past what one note's prompt holds are not in this note."),
    "inputs_cut": lambda n: _plural(
        n, "잘린 입력 {n}개: the model that read {n} photo or page did not finish, so what followed is not in this note.",
        "잘린 입력 {n}개: the model that read {n} photos or pages did not finish them, so what followed is not in this note."),
    "inputs_unprocessed": lambda n: _plural(n, "{n} input the Hub could not read is not in this note.", "{n} inputs the Hub could not read are not in this note."),
    "citations_refused": lambda n: _plural(
        n, "{n} citation the Hub could not check was taken out.", "{n} citations the Hub could not check were taken out."),
    "blocks_refused": lambda n: _plural(n, "{n} block the Hub could not read is left out.", "{n} blocks the Hub could not read are left out."),
}
"""The warnings a lecture note carries (lectures.note), each as a sentence of its count."""


def _warning(warning: Mapping) -> str:
    code, payload = warning.get("code"), warning.get("payload")
    count = payload.get("count") if isinstance(payload, Mapping) else None
    if code in WARNINGS and isinstance(count, int) and not isinstance(count, bool):
        return f'<p class="warning">{escape(WARNINGS[code](count))}</p>'
    return f'<p class="warning">The note warns of <code>{escape(str(code))}</code>, which this Hub cannot say in words.</p>'


def _quiz(block: Mapping) -> str:
    payload = block.get("payload") if isinstance(block.get("payload"), Mapping) else {}
    choices = [choice for choice in payload.get("choices", []) if isinstance(choice, str)]
    answer, explanation = payload.get("answer"), payload.get("explanation")
    listed = "".join(f"<li>{escape(choice)}</li>" for choice in choices)
    said = []
    if isinstance(answer, int) and 0 <= answer < len(choices):
        said.append(f"<p>{answer + 1}. {escape(choices[answer])}</p>")
    if isinstance(explanation, str):
        said.append(f"<p>{escape(explanation)}</p>")
    revealed = f"<details><summary>정답</summary>{''.join(said)}</details>" if said else ""
    return f"<p>{escape(block.get('text', ''))}</p><ol>{listed}</ol>{revealed}"


def _block(snap: Snapshot, block: Mapping, quotes: Mapping[str, list[evidence.Quote]]) -> str:
    text = escape(str(block.get("text", "")))
    match block.get("block_type"):
        case "heading":
            written = f"<h3>{text}</h3>"
        case "paragraph":
            written = f"<p>{text}</p>"
        case "question":
            written = f"<p><strong>Q.</strong> {text}</p>"
        case "quiz":
            written = _quiz(block)
        case other:
            written = f"<p><small>{escape(str(other))}</small> {text}</p>"
    refs = [ref for ref in block.get("refs", []) if isinstance(ref, Mapping)]
    rests = (
        f"<details><summary>근거 {len(refs)}</summary>{evidence.html(snap, refs, quotes)}</details>" if refs else "<p><small>근거 없음</small></p>"
    )
    return f'<section class="block">{written}{rests}</section>'


def _quiz_lines(block: Mapping) -> list[str]:
    """A quiz's numbered choices, 정답 and 해설 as its payload gives them; the contract lets a quiz go without one, and
    then none is written."""
    payload = block.get("payload") if isinstance(block.get("payload"), Mapping) else {}
    choices = [citations.unfootnoted(choice)[0] for choice in payload.get("choices", []) if isinstance(choice, str)]
    answer, explanation = payload.get("answer"), payload.get("explanation")
    lines = [f"{number}. {choice}" for number, choice in enumerate(choices, 1)]
    if isinstance(answer, int) and not isinstance(answer, bool) and 0 <= answer < len(choices):
        lines.append(f"정답: {answer + 1}")
    if isinstance(explanation, str):
        lines.append(f"해설: {citations.unfootnoted(explanation)[0]}")
    return lines


def fork_body(blocks: Sequence[Mapping]) -> tuple[str, list[dict]]:
    """A fork's body and refs (decision 25): each block in order, a heading as "## ", a question as "Q. " and a quiz
    with its numbered choices, 정답 and 해설; a block resting on anything ends in [^k], k counting those blocks from 1,
    and its ref k holds its Locators. A footnote mark the model wrote is taken out (citations.unfootnoted)."""
    parts: list[str] = []
    refs: list[dict] = []
    for block in blocks:
        text = citations.unfootnoted(str(block.get("text", "")))[0]
        match block.get("block_type"):
            case "heading":
                lines = [f"## {text}"]
            case "question":
                lines = [f"Q. {text}"]
            case "quiz":
                lines = [text, *_quiz_lines(block)]
            case _:
                lines = [text]
        written = "\n".join(lines)
        if block.get("refs"):
            key = str(len(refs) + 1)
            refs.append({"key": key, "locators": [dict(ref) for ref in block["refs"]]})
            written += f"[^{key}]"
        parts.append(written)
    return "\n\n".join(parts), refs


@dataclass(frozen=True)
class _Seen:
    """What a session's page shows, read in one snapshot."""

    session: LectureSessionSummary
    notes: list[dict]
    """Its lecture notes, the latest first."""
    current: dict | None
    shown: dict | None
    job: Job | None
    forks: list[dict]


def _seen(admin: Admin, snap: Snapshot, session_id: str, version: str | None) -> _Seen | None:
    session = lecture_session(snap, session_id)
    if session is None:
        return None
    subject = f"{Entity.ITEM}:{session_id}"
    notes = [json.loads(data) for (data,) in snap.execute(
        "SELECT data FROM artifacts WHERE artifact_type = ? AND json_extract(data, '$.subject_ref') = ?"
        " ORDER BY json_extract(data, '$.created_at') DESC, id DESC", (lectures.LECTURE_NOTE, subject),
    )]
    current = artifacts.current(snap, subject, lectures.LECTURE_NOTE)
    shown = next((note for note in notes if note["id"] == version), None) if version else current
    forks = [fork for fork in purge.forks_of(snap, [note["id"] for note in notes]) if fork["kind"] == "note"]
    takes = frozenset() if admin.gateway is None else admin.gateway.takes_in(snap, Capability.GENERATE)
    return _Seen(session, notes, current, shown, lectures.note_job(snap, session_id, takes), forks)


async def _body(admin: Admin, note: dict) -> dict | None:
    try:
        return json.loads(await asyncio.to_thread(admin.core.blobs.path_of(note["content_blob"]).read_bytes))
    except (OSError, ValueError):
        return None


REGENERATE = "<button>다시 만들기</button>"


def _regenerate_form(session_id: str, explained: str) -> str:
    return (f'<form method="post" action="/lectures/{escape(session_id)}/regenerate">{hidden("nonce", new_id())}'
            f"<p>{REGENERATE} <small>{explained}</small></p></form>")


def _why_unplanned(admin: Admin, snap: Snapshot, session_id: str) -> lectures.NoNote | None:
    """Why the session has no note job (lectures.why_unplanned); None without a provider gateway, which writes none."""
    gateway = admin.gateway
    if gateway is None:
        return None
    takes = gateway.takes_in(snap, Capability.GENERATE)
    return lectures.why_unplanned(snap, admin.runner.context.registry, session_id, takes=takes, blobs=admin.core.blobs)


def _named(inputs: Sequence[lectures.Input]) -> str:
    """The inputs by their names, linked; one without a name, as phones send photos and recordings, by what it is, and
    several of those by their number (CALLED). Escaped."""
    unnamed = Counter(each.attachment["role"] for each in inputs if not each.attachment.get("original_filename"))
    said = []
    for each in inputs:
        role, name = each.attachment["role"], each.attachment.get("original_filename")
        one, many = CALLED.get(role, A_FILE)
        if name or unnamed[role] == 1:
            said.append(evidence.link({**each.attachment, "original_filename": name or one}))
        elif count := unnamed.pop(role, 0):
            said.append(f"{count} {many}")
    return ", ".join(said)


def _lacking(admin: Admin, snap: Snapshot, session_id: str) -> str:
    """What the current note was written without though the session has it, and no note on its way reads it
    (lectures.lacking), in one sentence; empty when it lacks nothing. Escaped."""
    gateway = admin.gateway
    if gateway is None:
        return ""
    takes = gateway.takes_in(snap, Capability.GENERATE)
    lacks = lectures.lacking(snap, admin.runner.context.registry, session_id, takes=takes, blobs=admin.core.blobs)
    if lacks is None:
        return ""
    without = []
    if lacks.files:
        without.append(f"without {_named(lacks.files)}, which the session has now")
    if lacks.read_again:
        without.append(f"without what was read of {_named(lacks.read_again)} since")
    return f'<p class="warning">The note was written {", and ".join(without)}.</p>'


def _emptied(admin: Admin, snap: Snapshot, session_id: str, *, nothing_else: bool) -> str:
    """The inputs whose text the current note was written from while what was read of them since holds none
    (lectures.emptied), in one sentence, and that no other note can be written with nothing_else; empty when there are
    none. Escaped."""
    gateway = admin.gateway
    if gateway is None:
        return ""
    takes = gateway.takes_in(snap, Capability.GENERATE)
    emptied = lectures.emptied(snap, admin.runner.context.registry, session_id, takes=takes, blobs=admin.core.blobs)
    if not emptied:
        return ""
    read = (f"a reading of {_named(emptied)} that a later one replaced, and the later one holds no text" if len(emptied) == 1
            else f"readings of {_named(emptied)} that later ones replaced, and the later ones hold no text")
    return f'<p class="warning">The note was written from {read}{", so there is nothing to write a new note from" if nothing_else else ""}.</p>'


def _not_read(admin: Admin, snap: Snapshot, left: Sequence[lectures.NotRead], *, button: bool = False) -> str:
    """The inputs nothing was read of and nothing reads (lectures.not_read), why, and what reads them, but for those Held
    back below speaks of; empty when there are none. Those the next plan of the session has read (NotRead.planned) are
    said apart, with an example of what plans it: 다시 만들기 where the page has it (button). Escaped."""
    gateway = admin.gateway
    if gateway is None:
        return ""

    def said_below(job: Job | None) -> bool:
        if job is None or job.state is not JobState.BLOCKED or job.job_type not in lectures.CAPABILITY:
            return False
        route = provider_settings.read(snap).routes.get(lectures.CAPABILITY[job.job_type])
        return job.outcome_code is OutcomeCode.NOT_SET_UP or (
            job.outcome_code is OutcomeCode.POLICY_BLOCKED and route is not None
            and not gateway.route_takes(snap, policy.effective_policy(snap, [job.subject_ref]), route))

    def named(some: Sequence[lectures.NotRead]) -> str:
        return f"Not read: {', '.join(f'{_named([each.input])} ({escape(each.why)})' for each in some)}."

    left = [each for each in left if not said_below(each.job)]
    said = []
    if others := [each for each in left if not each.planned]:
        said.append(named(others))
        if any(each.holds or each.job is not None and not jobs.awaiting_approval(each.job) for each in others):
            said[-1] += ' To have one read, Reprocess its Capture on the <a href="/">Captures page</a>.'
        if any(each.holds for each in others):
            said[-1] += " No new note is written until then."
    if planned := [each for each in left if each.planned]:
        by = "다시 만들기 is pressed" if button else f"{_plural(len(planned), 'its Capture is', 'their Captures are')} reprocessed on the <a href=\"/\">Captures page</a>"
        said.append(f"{named(planned)} {_plural(len(planned), 'Its provider reads it', 'Their providers read them')}, which costs, once anything is "
                    f"planned for this session next (for example, when {by} or another file is sent to it), as far as "
                    f"{_plural(len(planned), 'its', 'their')} cloud_policy and the Providers page allow.")
    return "".join(f'<p class="warning">{each}</p>' for each in said)


def _job_line(admin: Admin, session_id: str, job: Job | None, *, why_none: lectures.NoNote | None = None, lacks: str = "", unwritten: bool = False,
              rerouted: bool = False, first: Sequence[lectures.Input] = (), unread: Collection[lectures.Unread] = ()) -> str:
    """Where the note job stands: 다시 만들기 once it is over, or what it waits for; with no job, why there is none
    (why_none), with 다시 만들기 too when nothing holds the note back any more. With nothing left that holds text it says
    so, and which pages were not read (unread), and offers none, whatever job is over (#263 decision 5). What the note
    there is lacks (lacks, _lacking) comes before 다시 만들기, which is offered beside a job its policy held back too when
    there is any, or when there is no note though one can be written now (unwritten), and beside one that waits for
    another provider than the one set now (rerouted, lectures.waits_for_another). Its cost then counts the inputs it has
    read first (first)."""
    if job is None and why_none is lectures.NoNote.UNPLANNED:
        return ("<p>No note is planned, though nothing it waits for is left: an input left the session's note (it was purged, its "
                "policy changed, or it moved to another session) or its reading was cancelled, which plans nothing by itself.</p>" + lacks
                + _regenerate_form(session_id, "Writes the note from what the session has now, one call to the note's provider."))
    if job is None and why_none is lectures.NoNote.HELD_BY_POLICY:
        return ("<p>No note is planned: what the session has read is held back from the note's provider by its policy, "
                "as Held back below says.</p>")
    failed = (f'<p class="warning">The last note job {escape(job.state)}: {escape(admin.redactor.redact(job.error or "")[:ERROR_CHARS])}</p>'
              if job is not None and job.state not in (JobState.SUCCEEDED, *lectures.WRITING) else "")
    if why_none is lectures.NoNote.NO_TEXT and (job is None or job.state not in lectures.WRITING):
        if not (pages := sum(each.count for each in unread)):
            return failed + ("<p>No note is planned: every recording, photo and file the Hub could read has been read, and none holds any text "
                             "to write a note from.</p>")
        again = sum(len(each.pages) for each in unread)
        return failed + ("<p>No note is planned: nothing the Hub read of the recordings, photos and files holds any text to write a note from, "
                         f"and {_plural(pages, '{n} scanned page was', '{n} scanned pages were')} not read, as Pages not read below says."
                         + (f" 못 읽은 쪽만 다시 읽기 there has {again} read, which costs." if again else "") + "</p>")
    if job is None:
        return ("<p>No note is planned yet: it is written once every recording and photo of the session has been read, "
                'as the <a href="/jobs">Jobs page</a> shows.</p>')
    again = lacks + _regenerate_form(
        session_id,
        "Writes the note again from the transcripts and photo descriptions the session has now, and costs another call to "
        "the note's provider. "
        + (f"Before that, {_named(first)} {_plural(len(first), 'is read by its provider', 'are read by their providers')}, as Not read below says, "
           "which costs as well. The recordings heard before" if first else "The recordings")
        + " are not heard again: to hear them again, Reprocess their Capture on the "
        '<a href="/">Captures page</a>.',
    )
    if job.state is JobState.BLOCKED:
        then = ('Approve it on the <a href="/approvals">Approvals page</a>' if jobs.awaiting_approval(job)
                else 'Retry it on the <a href="/jobs">Jobs page</a> once that is dealt with'
                     + (", or press 다시 만들기, which goes to the provider set now" if rerouted else ""))
        return (f'<p class="warning">The note job is blocked ({escape(job.outcome_code or "")}): '
                f'{escape(admin.redactor.redact(job.error or "")[:ERROR_CHARS])}. {then}.</p>'
                + (again if rerouted or (lacks or unwritten) and jobs.waits(job, {OutcomeCode.POLICY_BLOCKED}) else lacks))
    if job.state in lectures.WRITING:
        return f"<p>A note is being written: its job is {escape(job.state)}.</p>"
    return failed + again


def _awaiting(admin: Admin, snap: Snapshot, session_id: str) -> str:
    """The inputs the note waits for while their sends wait for the user's approval (#189 decision 6)."""
    if admin.gateway is None:
        return ""
    waiting = lectures.awaiting_inputs(snap, session_id, takes=admin.gateway.takes_in(snap, Capability.GENERATE))
    if not waiting:
        return ""
    return (f'<p class="warning">승인을 기다리는 입력 {waiting}개: the note is written once each of '
            f'{_plural(waiting, "this input", "these inputs")} is approved or skipped on the <a href="/approvals">Approvals page</a>.</p>')


def _note_html(snap: Snapshot, seen: _Seen, body: dict | None, quotes: Mapping[str, list[evidence.Quote]]) -> str:
    shown = seen.shown
    if shown is None:
        return "<p>No note yet.</p>"
    parts = [f"<p><small>Written {escape(in_display_zone(shown['created_at']))} by {escape(shown.get('model', 'a model'))}.</small></p>"]
    if seen.current is None or shown["id"] != seen.current["id"]:
        parts.append(f'<p class="warning">An older note, read only. <a href="/lectures/{escape(seen.session.id)}">The current note</a>.</p>')
    if body is None:
        return "".join(parts) + '<p class="warning">The note\'s text is missing from the Blob store.</p>'
    parts += [_warning(warning) for warning in body.get("warnings", []) if isinstance(warning, Mapping)]
    parts += [_block(snap, block, quotes) for block in body.get("blocks", []) if isinstance(block, Mapping)]
    return "".join(parts)


def _fork_form(session_id: str, note: dict) -> str:
    return (
        f'<form method="post" action="/lectures/{escape(session_id)}/fork">{hidden("seed", new_id())}{hidden("artifact", note["id"])}'
        "<p><button>Fork into a Note</button> <small>A Note of your own to edit, with this note's evidence; the AI note "
        "stays as it is.</small></p></form>"
    )


def _cards_of(session: Mapping, note: Mapping, body: Mapping) -> dict[int, dict]:
    """What each block of the note that makes a card makes, by the block's ordinal."""
    blocks = enumerate(body.get("blocks", []))
    made = {ordinal: cards.data_of(block, note["id"], session["fields"].get("course_id")) for ordinal, block in blocks if isinstance(block, Mapping)}
    return {ordinal: data for ordinal, data in made.items() if data is not None}


def _cards_form(snap: Snapshot, session_id: str, note: dict, body: dict) -> str:
    session = store.get(snap, EntityRef(Entity.ITEM, session_id))
    offered = _cards_of(session, note, body) if session is not None else {}
    if not offered:
        return ""
    made, firsts, rows = cards.already_made(snap, note["id"], offered), cards.first_of_each(offered), []
    for ordinal, data in offered.items():
        card = made.get(ordinal)
        said = f' <small><a href="/items/{escape(card["id"])}">already made</a></small>{hidden("made", str(ordinal))}' if card else ""
        rows.append(f'<li><label><input type="checkbox" name="block" value="{ordinal}"{" checked" if card is None and ordinal in firsts else ""}> {escape(data["title"])}</label>{said}</li>')
    return (
        f'<h2 id="cards">Make cards</h2><form method="post" action="/lectures/{escape(session_id)}/cards">{hidden("seed", new_id())}'
        f'{hidden("artifact", note["id"])}<ul>{"".join(rows)}</ul><p><button>Make cards</button> <small>A card of your own for each one '
        'chosen, to review on the <a href="/cards">Cards page</a>.</small></p></form>'
    )


def _is(count: int) -> str:
    return "is" if count == 1 else "are"


@dataclass(frozen=True)
class _Kinds:
    """Targets of 클라우드 처리 허용 by what they are, as the form and its answer name them."""

    files: list[lectures.Target]
    snapshots: list[lectures.Target]
    """The web_snapshot Attachments (#203 decision 6)."""
    owns: list[lectures.Target]

    @classmethod
    def of(cls, targets: Sequence[lectures.Target]) -> _Kinds:
        return cls([target for target in targets if target.ref.entity is Entity.ATTACHMENT and not target.is_snapshot],
                   [target for target in targets if target.is_snapshot], [target for target in targets if target.ref.entity is Entity.CAPTURE])


def _allow_form(session_id: str, release: lectures.Release, targets: Sequence[lectures.Target]) -> str:
    """클라우드 처리 허용 for the targets of one Release below cloud_allowed: the recordings, photos and files counted, and
    each link snapshot and each Capture's own value named apart from them, under them, as the Captures page does
    (#197 decision 1)."""
    kinds = _Kinds.of(targets)
    whose = "a Capture" if len(release.captures) == 1 else "Captures holding the same bytes"
    held = [f"{_plural(len(each), one, many)} of {whose} {_is(len(each))} {', '.join(sorted({target.policy for target in each}))}"
            for each, one, many in ((kinds.files, FILE, FILES), (kinds.snapshots, SNAPSHOT, SNAPSHOTS)) if each]
    if kinds.owns:
        held.append(f"{_plural(len(kinds.owns), CAPTURE_VALUE, CAPTURE_VALUES)} {_is(len(kinds.owns))} "
                    f"{', '.join(sorted({target.policy for target in kinds.owns}))}")
    attachments = len(kinds.files) + len(kinds.snapshots)
    if not kinds.owns:
        goes = "it does not go" if attachments == 1 else "they do not go"
    elif not attachments:
        goes = "what it holds does not go" if len(kinds.owns) == 1 else "what they hold does not go"
    else:
        goes = "they do not go"
    fields = "".join(hidden(f"{FROM}{target.ref.id}", target.policy) for target in targets)
    named = "".join(f"<br><small>링크 스냅샷: {escape(target.policy)}</small>" for target in kinds.snapshots)
    named += "".join(f"<br><small>Capture: {escape(target.policy)} (명시값)</small>" for target in kinds.owns)
    return (
        f'<form method="post" action="/lectures/{escape(session_id)}/allow-cloud">{hidden("capture", release.captures[0])}{hidden("seed", new_id())}{fields}'
        f"<p>{escape(' and '.join(held))}, so {goes} to the provider.{named} <button>클라우드 처리 허용</button> "
        "<small>Makes them cloud_allowed: they and what is made of them may then go to the providers outside this computer "
        "on the allow-list, and what they held back runs again, costing what it costs.</small></p></form>"
    )


def _held_back(admin: Admin, snap: Snapshot, session_id: str) -> str:
    """What keeps the session's recordings, photos and files from their provider (decision 23, read by its intent; files
    since PR6b). An input whose policy is not one a routed provider takes, for its job or for the note: by Release, a
    클라우드 처리 허용 form for those a Target below cloud_allowed holds (#197), and why for those held stricter
    elsewhere. A web_snapshot Attachment of a lecture Capture below cloud_allowed is offered too, whatever it holds
    back: the Captures page refuses its Capture whole, so this form is the one way to let it go (#203 decision 6). A job
    blocked for want of a provider, or by a provider kept off the allow-list, points to the Providers page instead, as
    no cloud permission would let it go; a file's text goes to the note without its page reading, so the file is still
    offered for the note's sake."""
    gateway = admin.gateway
    if gateway is None:
        return ""
    settings = provider_settings.read(snap)
    local = dict(gateway.providers())

    def sendable(capability: Capability) -> bool:
        """Whether capability has a provider routed whose adapter this Hub has; else its job waits for a setting, which
        the gateway judges before the policy, and no cloud permission lets it go."""
        route = settings.routes.get(capability)
        return route is not None and route.provider in local

    def kept_by_policy(capability: Capability, effective: str) -> bool:
        return sendable(capability) and effective not in gateway.takes_in(snap, capability)

    inputs = lectures.session_inputs(snap, session_id)
    releases = lectures.releases(snap, session_id)
    release_of = {capture_id: release for release in releases for capture_id in release.captures}
    allowable: dict[str, tuple[lectures.Release, set[str]]] = {}
    stricter = []
    for each in inputs:
        effective = policy.effective_policy(snap, [f"blob:{each.sha256}"])
        if each.is_file:
            # A file's text goes to the note whether or not a route reads it (its pages, its picture or its sound), so
            # a job of its own waiting for a provider (named below) does not hide it.
            own_job = lectures.input_job(snap, each)
            held = kept_by_policy(Capability.GENERATE, effective) or own_job is not None and kept_by_policy(lectures.CAPABILITY[own_job.job_type], effective)
        else:
            own_capability = lectures.CAPABILITY[each.job_type]
            held = sendable(own_capability) and (kept_by_policy(own_capability, effective) or kept_by_policy(Capability.GENERATE, effective))
        if not held:
            continue
        release = release_of[each.capture["id"]]
        below = {target.ref.id for target in release.holding(each.sha256) if target.policy != lectures.CLOUD}
        if below:
            allowable.setdefault(release.captures[0], (release, set()))[1].update(below)
        else:
            why = policy.held_stricter(snap, each.sha256, each.capture["id"], lectures.CLOUD).said
            stricter.append(f'<p class="warning">{files_of(snap, each.sha256)} is still held back: {escape(why)}.</p>')
    for release in releases:
        snapshots = {target.ref.id for target in release.targets.values() if target.is_snapshot and target.policy != lectures.CLOUD}
        if snapshots:
            allowable.setdefault(release.captures[0], (release, set()))[1].update(snapshots)
    parts = [_allow_form(session_id, release, [target for target in release.targets.values() if target.ref.id in chosen])
             for release, chosen in allowable.values()]
    blocked = [job for job in [*(lectures.input_job(snap, each) for each in inputs), lectures.note_job(snap, session_id, gateway.takes_in(snap, Capability.GENERATE))]
               if job is not None and job.state is JobState.BLOCKED]
    unset: set[str] = set()
    set_since: set[str] = set()
    off_list: set[str] = set()
    for job in blocked:
        capability = lectures.CAPABILITY.get(job.job_type, Capability.GENERATE)
        route = settings.routes.get(capability)
        if job.outcome_code is OutcomeCode.NOT_SET_UP:
            goes = lectures._route_of(job) or route
            if goes is None:
                unset.add(f"No provider is set for {capability}")
            elif local.get(goes.provider) or goes.provider in local and gateway.key_stored(goes.provider):
                set_since.add(f"{goes.provider} was not set up for {capability} when it was tried: "
                              + ("retry it" if local[goes.provider] else "check its key, then retry it"))
            else:
                unset.add(f"{goes.provider} cannot be sent to for {capability}: its adapter or key is missing")
        elif job.outcome_code is OutcomeCode.POLICY_BLOCKED and route is not None and not local.get(route.provider, False) and route.provider not in settings.allowed:
            off_list.add(route.provider)
    parts += [f'<p class="warning">{escape(why)}: set it up on the <a href="/providers">Providers page</a>, then retry there.</p>' for why in sorted(unset)]
    parts += [f'<p class="warning">{escape(why)} on the <a href="/providers">Providers page</a>.</p>' for why in sorted(set_since)]
    parts += [f'<p class="warning">{escape(name)} is not on the provider allow-list, so nothing goes to it: allow it on the '
              '<a href="/providers">Providers page</a>.</p>' for name in sorted(off_list)]
    return ("<h2>Held back</h2>" + "".join(parts + stricter)) if parts or stricter else ""


def _inexact(snap: Snapshot, images: Sequence[lectures.Input]) -> str:
    """시각이 부정확 (PR6c decision 8): the images placed on a recording by a time that comes from their EXIF or a clock
    their device marked low (lectures.placed_inexactly). Only this page says so; the devices do not know."""
    if not images:
        return ""
    names = ", ".join(files_of(snap, each.sha256) for each in images)
    return (f"<p><small>시각이 부정확: {names}. When each was taken comes from its EXIF or a clock its device does not "
            "vouch for, so its place on the recording may be off.</small></p>")


def _session_page(admin: Admin, snap: Snapshot, seen: _Seen, body: dict | None, quotes: Mapping[str, list[evidence.Quote]],
                  inexact: Sequence[lectures.Input] = ()) -> str:
    session = seen.session
    parts = [f"<p>{escape(' · '.join(part for part in (session.date, session.course) if part))}</p>", "<h2>AI note</h2>",
             _note_html(snap, seen, body, quotes), _inexact(snap, inexact)]
    if seen.shown is not None and seen.current is not None and seen.shown["id"] == seen.current["id"] and body is not None:
        parts.append(_fork_form(session.id, seen.shown))
        parts.append(_cards_form(snap, session.id, seen.shown, body))
    why_none = _why_unplanned(admin, snap, session.id)
    writable = admin.gateway is not None and why_none in (None, lectures.NoNote.UNPLANNED)
    left: Sequence[lectures.NotRead] = ()
    if admin.gateway is not None:
        takes = admin.gateway.takes_in(snap, Capability.GENERATE)
        left = lectures.not_read(snap, admin.runner.context.registry, session.id, takes=takes, blobs=admin.core.blobs)
    files = list(dict.fromkeys(each.sha256 for each in lectures.session_inputs(snap, session.id) if each.is_file))
    unread = lectures.unread_of(snap, admin.core.blobs, files)
    stands = _job_line(admin, session.id, seen.job, why_none=why_none, lacks=_lacking(admin, snap, session.id),
                       unwritten=writable and seen.current is None,
                       rerouted=writable and seen.job is not None and lectures.waits_for_another(snap, seen.job),
                       first=[each.input for each in left if each.planned], unread=unread.values())
    parts += [_emptied(admin, snap, session.id, nothing_else=why_none is lectures.NoNote.NO_TEXT), stands, _not_read(admin, snap, left, button=REGENERATE in stands)]
    parts.append(_awaiting(admin, snap, session.id))
    parts.append(_held_back(admin, snap, session.id))
    if unread:
        parts.append("<h2>Pages not read</h2>" + "".join(
            f"<p>{files_of(snap, sha256)}</p>{pages_admin.unread_html(admin, each)}" for sha256, each in unread.items()))
    older = [note for note in seen.notes if seen.current is None or note["id"] != seen.current["id"]]
    if older:
        parts.append("<h2>Older notes</h2><ul>" + "".join(
            f'<li><a href="/lectures/{escape(session.id)}?version={escape(note["id"])}">{escape(in_display_zone(note["created_at"]))}</a></li>'
            for note in older
        ) + "</ul>")
    if seen.forks:
        parts.append("<h2>My notes</h2><ul>" + "".join(
            f'<li><a href="/items/{escape(fork["id"])}">{escape(fork["title"])}</a>{" (in the trash)" if "deleted_at" in fork else ""}</li>'
            for fork in seen.forks
        ) + "</ul>")
    return "".join(parts)


@router.get("/lectures")
async def sessions_page(request: Request) -> Response:
    sessions = await _admin(request).core.db.read(lambda snap: lecture_sessions(snap, SESSION_ROWS))
    if not sessions:
        return page("Lectures", "<p>No lecture sessions yet.</p>")
    rows = "".join(
        f'<tr><td>{escape(session.date)}</td><td>{escape(session.course or "")}</td>'
        f'<td><a href="/lectures/{escape(session.id)}">{escape(session.title)}</a></td></tr>'
        for session in sessions
    )
    return page("Lectures", f"<table><tr><th>Date</th><th>Course</th><th>Session</th></tr>{rows}</table>")


@router.get("/lectures/{session_id}")
async def session_page(request: Request, session_id: str) -> Response:
    admin = _admin(request)
    version = request.query_params.get("version")
    seen = await admin.core.db.read(lambda snap: _seen(admin, snap, session_id, version))
    if seen is None or (version and seen.shown is None):
        return page("Not found", "<p>No such lecture session, or no such note of it.</p>", status=404)
    body = await _body(admin, seen.shown) if seen.shown is not None else None
    locators = [ref for block in (body or {}).get("blocks", []) if isinstance(block, Mapping) for ref in block.get("refs", []) if isinstance(ref, Mapping)]
    quotes = await evidence.quotes(admin.core, locators)
    images, recordings = await admin.core.db.read(
        lambda snap: (lectures.seen_images(snap, session_id), lectures.recordings_of(lectures.session_inputs(snap, session_id))))
    inexact = await asyncio.to_thread(lambda: [each for each in images if lectures.placed_inexactly(admin.core.blobs, each, recordings)])
    return page(seen.session.title, await admin.core.db.read(lambda snap: _session_page(admin, snap, seen, body, quotes, inexact)))


def _forked(snap: Snapshot, session_id: str, artifact_id: str) -> tuple[dict, dict] | None:
    """The session and its note artifact_id, or None when the session or that note of it is not in the Hub."""
    session = store.get(snap, EntityRef(Entity.ITEM, session_id))
    note = store.get(snap, EntityRef(Entity.ARTIFACT, artifact_id))
    if session is None or note is None or note.get("artifact_type") != lectures.LECTURE_NOTE or note["subject_ref"] != f"{Entity.ITEM}:{session_id}":
        return None
    return session, note


@router.post("/lectures/{session_id}/fork")
async def fork_form(request: Request, session_id: str) -> Response:
    admin = _admin(request)
    form = await request.form()
    seed, artifact_id = str(form.get("seed") or ""), str(form.get("artifact") or "")
    if not UUID.fullmatch(seed) or not UUID.fullmatch(artifact_id):
        return refused("Fork from the session's page: it names the note and draws the form.")
    found = await admin.core.db.read(lambda snap: _forked(snap, session_id, artifact_id))
    if found is None:
        return page("Not found", "<p>No such lecture session, or no such note of it.</p>", status=404)
    session, note = found
    body = await _body(admin, note)
    if body is None:
        return page("Missing", "<p>The note's text is missing from the Blob store.</p>", status=404)
    text, refs = fork_body([block for block in body.get("blocks", []) if isinstance(block, Mapping)])
    create = qa.note_create(seed, FORKED_TITLE.format(title=session["title"]), text, refs, forked_from=note["id"])
    violations = validate("mutation/mutation", create)
    if violations:
        return refused_lines([violation_line(violation) for violation in violations])
    return await applied_or_refused(admin, [create], f"/items/{create['id']}")


@dataclass(frozen=True)
class _Chosen:
    """What sending the Make cards form does with each block chosen."""

    creates: dict[int, dict]
    standing: list[int]
    """Made when the form was sent before, and still out of the trash."""
    lost: dict[int, dict | None]
    """Made when the form was sent before; the card, now in the trash, or None when it is gone."""
    skipped: dict[int, dict]
    """The card made otherwise since the form was drawn."""


def _chosen(snap: Snapshot, seed: str, note_id: str, offered: Mapping[int, dict], blocks: Sequence[int], drawn_made: set[int]) -> _Chosen:
    made, chosen = cards.already_made(snap, note_id, offered), _Chosen({}, [], {}, {})
    for ordinal in blocks:
        ref, mutation_id = EntityRef(Entity.ITEM, derived(seed, "card", ordinal)), derived(seed, "card-mutation", ordinal)
        first = mutations.first_result(snap, mutation_id)
        if (first or {}).get("result") == "applied" or created.earlier_create(snap, ref, offered[ordinal]) == Applied():
            card = store.get(snap, ref)
            if card is None or "deleted_at" in card:
                chosen.lost[ordinal] = card
            else:
                chosen.standing.append(ordinal)
        elif ordinal in made and ordinal not in drawn_made:
            chosen.skipped[ordinal] = made[ordinal]
        else:
            chosen.creates[ordinal] = {"mutation_id": mutation_id, "op": "create", "entity": "item", "id": ref.id, "data": offered[ordinal]}
    return chosen


def _cards_answer(session_id: str, offered: Mapping[int, dict], chosen: _Chosen, results: Sequence[dict]) -> Response:
    """Back to the session when every block chosen has its card; else what became of each that has none of this form's."""
    refused_ones = {ordinal: result for ordinal, result in zip(chosen.creates, results, strict=True) if outcome_of(result)["result"] != "applied"}
    made = len(results) - len(refused_ones)
    if not (refused_ones or chosen.lost or chosen.skipped):
        return RedirectResponse(f"/lectures/{session_id}#cards", status_code=303)

    def listed(lines: Mapping[int, str]) -> str:
        return "<ul>" + "".join(f"<li>{escape(offered[ordinal]['title'])}: {line}</li>" for ordinal, line in lines.items()) + "</ul>"

    parts = [f"<p>{_plural(made, '{n} card made.', '{n} cards made.')}</p>" if made else "" if chosen.standing else "<p>No card was made.</p>"]
    if chosen.standing:
        parts.append(f"<p>{_plural(len(chosen.standing), '{n} card was', '{n} cards were')} made when this form was sent before.</p>")
    if chosen.skipped:
        why = _plural(len(chosen.skipped), "{n} skipped: a card of it was made after this form was drawn.",
                      "{n} skipped: a card of each was made after this form was drawn.")
        parts.append(f"<p>{why}</p>" + listed({ordinal: f'<a href="/items/{escape(card["id"])}">the card</a>' for ordinal, card in chosen.skipped.items()}))
    if chosen.lost:
        parts.append("<p>Made when this form was sent before, and not made again:</p>" + listed({
            ordinal: f'<a href="/items/{escape(card["id"])}">its card</a> is in the trash' if card else "its card is gone" for ordinal, card in chosen.lost.items()}))
    if refused_ones:
        parts.append("<p>Refused:</p>" + listed({ordinal: escape(answer(result)) for ordinal, result in refused_ones.items()}))
    parts.append(f'<p><a href="/lectures/{escape(session_id)}#cards">Back to the session</a>, whose form is drawn anew.</p>')
    return page("Make cards", "".join(parts), status=200 if (made or chosen.standing) and not refused_ones else 409)


@router.post("/lectures/{session_id}/cards")
async def cards_form(request: Request, session_id: str) -> Response:
    admin, form = _admin(request), await request.form()
    seed, artifact_id = str(form.get("seed") or ""), str(form.get("artifact") or "")
    if not UUID.fullmatch(seed) or not UUID.fullmatch(artifact_id):
        return refused("Make cards from the session's page: it names the note and draws the form.")
    found = await admin.core.db.read(lambda snap: _forked(snap, session_id, artifact_id))
    if found is None:
        return page("Not found", "<p>No such lecture session, or no such note of it.</p>", status=404)
    session, note = found
    if "deleted_at" in session:
        return page("Make cards", f'<p>No card was made: this lecture session is in the trash. <a href="/items/{escape(session_id)}">Restore it</a> first.</p>', status=409)
    body = await _body(admin, note)
    if body is None:
        return page("Missing", "<p>The note's text is missing from the Blob store.</p>", status=404)
    offered = _cards_of(session, note, body)
    named = {str(ordinal): ordinal for ordinal in offered}
    blocks = list(dict.fromkeys(str(each) for each in form.getlist("block")))
    if not blocks or not set(blocks) <= named.keys():
        return refused("Choose at least one question or quiz of the note.")
    violations = [violation for each in blocks for violation in validate("mutation/mutation", {
        "mutation_id": seed, "op": "create", "entity": "item", "id": seed, "data": offered[named[each]]})]
    if violations:
        return refused_lines([violation_line(violation) for violation in violations])
    drawn_made = {named[str(each)] for each in form.getlist("made") if str(each) in named}
    async with admin.making_cards:
        chosen = await admin.core.db.read(lambda snap: _chosen(snap, seed, note["id"], offered, [named[each] for each in blocks], drawn_made))
        results = await apply_as_hub(admin, list(chosen.creates.values()))
    return _cards_answer(session_id, offered, chosen, results)


@router.post("/lectures/{session_id}/regenerate")
async def regenerate_form(request: Request, session_id: str) -> Response:
    admin = _admin(request)
    nonce = str((await request.form()).get("nonce") or "")
    if not UUID.fullmatch(nonce):
        return refused("Regenerate from the session's page: it draws the form.")
    if await admin.core.db.read(lambda snap: lecture_session(snap, session_id)) is None:
        return page("Not found", "<p>No such lecture session.</p>", status=404)
    gateway = admin.gateway
    if gateway is None:
        return page("Not regenerated", '<p class="warning">This Hub runs without a provider gateway; no note can be written.</p>', status=503)
    registry = admin.runner.context.registry
    done = await admin.core.db.write(
        lambda tx: lectures.regenerate(tx, registry, session_id, nonce, takes=gateway.takes_in(tx, Capability.GENERATE), blobs=admin.core.blobs)
    )
    admin.runner.wake()
    if isinstance(done, lectures.NotRegenerated):
        left = await admin.core.db.read(lambda snap: _not_read(admin, snap, done.not_read))
        return page("Not regenerated", f"<p>The note is not written again: {escape(done.reason)}.</p>{left}"
                    f'<p><a href="/lectures/{escape(session_id)}">Back to the session</a></p>', status=409)
    return RedirectResponse(f"/lectures/{session_id}", status_code=303)


@router.post("/lectures/{session_id}/allow-cloud")
async def allow_cloud_form(request: Request, session_id: str) -> Response:
    admin = _admin(request)
    form = await request.form()
    capture_id, seed = str(form.get("capture") or ""), str(form.get("seed") or "")
    seen = {str(name).removeprefix(FROM): str(value) for name, value in form.multi_items() if str(name).startswith(FROM)}
    if not UUID.fullmatch(capture_id) or not UUID.fullmatch(seed) or not seen or not all(UUID.fullmatch(each) for each in seen):
        return refused("Allow from the session's page: it names the Capture, its recordings, photos and files and what each is now.")
    about = await admin.core.db.read(lambda snap: lectures.sessions_about(snap, lectures.inputs_of(snap, capture_id)))
    if session_id not in about:
        return page("Not found", "<p>No such lecture session, or no such recording of it.</p>", status=404)
    if admin.gateway is None:
        return page("Not allowed", '<p class="warning">This Hub runs without a provider gateway; nothing is sent to a provider.</p>', status=503)
    try:
        done = await lectures.allow_cloud(admin.core, admin.runner.context, session_id, capture_id, seen, seed, now=admin.clock())
    except lectures.NotAllowable as error:
        return refused(str(error))
    admin.runner.wake()
    if done.lost:
        kinds = _Kinds.of(done.lost)
        changed = [_plural(len(each), one, many) for each, one, many in (
            (kinds.files, FILE, FILES), (kinds.snapshots, SNAPSHOT, SNAPSHOTS), (kinds.owns, CAPTURE_VALUE, CAPTURE_VALUES)) if each]
        return page("Not allowed", (
            f'<p class="warning">{escape(" and ".join(changed))} {"was" if len(done.lost) == 1 else "were"} changed since the page '
            'was drawn, so the Hub kept what was there and retried nothing for it: see the <a href="/conflicts">Conflicts page</a>.</p>'
            f'<p><a href="/lectures/{escape(session_id)}">Back to the session</a></p>'
        ), status=409)
    return RedirectResponse(f"/lectures/{session_id}", status_code=303)
