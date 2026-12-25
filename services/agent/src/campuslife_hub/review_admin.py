"""The Inbox and Suggestion review on the admin listener (#9): the local UI's pages, beside the admin routes.

- GET /inbox: the open Suggestions with their evidence, and the unclassified Captures (#9 decision 1), each part alone
  with ?show=suggestions or ?show=captures. One form holds every Suggestion: a box to choose it, Accept and Dismiss for
  it alone, and the two for every chosen one.
- POST /inbox/decide: those decisions, each its own Mutation, so one the Hub refuses does not hold back the others; a
  page then gives each one's answer.
- GET /suggestions/{id} and POST /suggestions/{id}/accept: one Suggestion, its evidence quoted as on an Item's page,
  accepted with edits (#9 decision 3); a carry_ink one says instead what of the handwriting goes where (#17 decision 17),
  and leads to the new edition once accepted; a create_item one also opens the new Item form of another kind (item_admin,
  #10 decision 9).
- GET /items/{id}: an Item with its evidence and, for a Note or a flashcard, the places its refs cite, each quoted from the blocks of
  its file that rest on it (evidence.quotes, #10 decision 7), and its Tags; one a purge marked says how much of what it
  was written from is gone (#226); a Note forked from a note that was written
  again since says 새 버전 있음 (D9). POST /items/{id}/tags adds a Tag, a new one or one of the same name, and
  POST /items/{id}/tags/{tag_id}/remove takes it off. Editing and the trash are item_admin's.
- POST /captures/{id}/item: makes an Item of an unclassified Capture, with an evidence Relation to it.

Every write is a Mutation through the applier, sent as the Hub's own Device. Each mutation_id, and the id of an Item or
Tag a form makes, is drawn into the page when it is rendered, so a form sent twice is a duplicate the second time, and
the page says so instead of what the second send asked. What a Suggestion or a Capture carries came from a model or a
file and is escaped like anything else shown. An instant is shown and typed in DISPLAY_ZONE and kept in UTC (D11).
"""

from __future__ import annotations

import json
import re
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from datetime import timedelta
from html import escape
from typing import TYPE_CHECKING

from fastapi import APIRouter, Request
from fastapi.responses import RedirectResponse, Response
from starlette.datastructures import FormData

from . import artifacts, course_policy, evidence, handwriting, inbox, item_form, mutations, page_views, purge, store
from .admin_page import page
from .clock import instant
from .db import Snapshot
from .item_form import ItemForm, displayed, hidden, in_display_zone, new_id, normalized, required_fields, skipped_line
from .store import Entity, EntityRef
from .suggestions import ACTIONS, KIND_FIELDS, accepted_write

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()

INBOX_ROWS = 200
"""Of each part of the Inbox, the most one page shows."""
SHOWN = ("all", "suggestions", "captures")
DECISIONS = ("accept", "dismiss")
UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
COLOR = re.compile(r"#[0-9a-f]{6}")
MADE_FROM_A_CAPTURE = tuple(sorted(kind for kind in KIND_FIELDS if not required_fields(kind)))
"""The kinds an Item made of a Capture may take: those whose fields need nothing this form does not ask."""
HOW_EDITS_READ = (
    "A field left empty keeps what was proposed. A field the contract types as text is written as typed; any other is "
    "read as JSON (a number, true, false, an object or a list) when it reads as one. Times are Asia/Seoul; with all_day, "
    "starts_at, ends_at and due_at are dates."
)


def _admin(request: Request) -> Admin:
    return request.app.state.admin


def _evidence_locators(snap: Snapshot, item: dict) -> list[dict]:
    """The Locators an Item's evidence Relations hold, and those of a Note's or a flashcard's refs."""
    item_ref = f"item:{item['id']}"
    held = [locator for relation in _relations(snap, item_ref) if relation["type"] == "evidence" and relation["from"] == item_ref
            for locator in relation.get("locators", [])]
    return held + [locator for ref in refs_of(item) for locator in ref["locators"]]


def refs_of(item: dict) -> list[dict]:
    """The refs of a Note or a flashcard (#8 decision 5, #66), as the contract shaped them when it was written."""
    refs = item["fields"].get("refs") if item["kind"] in ("note", "flashcard") else None
    return refs if isinstance(refs, list) else []


def _newer_version(snap: Snapshot, item: dict) -> str:
    """D9: a Note or a flashcard forked from an Artifact that is no longer its subject's current one says so, with a link to the
    lecture session whose note it was."""
    forked_from = item["fields"].get("forked_from_artifact")
    source = store.get(snap, EntityRef(Entity.ARTIFACT, forked_from)) if isinstance(forked_from, str) else None
    if source is None:
        return ""
    current = artifacts.current(snap, source["subject_ref"], source["artifact_type"])
    if current is None or current["id"] == source["id"]:
        return ""
    kind, _, subject_id = source["subject_ref"].partition(":")
    link = f' <a href="/lectures/{escape(subject_id)}">Open the current note</a>.' if kind == "item" and source["artifact_type"] == "lecture_note" else ""
    return f'<p class="warning">새 버전 있음: the note this was forked from has been written again since.{link}</p>'


def _purged_line(snap: Snapshot, item: dict) -> str:
    """What a purge took of what the Item was written from, for one it marked (U2)."""
    if "evidence_purged_at" not in item:
        return ""
    share = purge.purged_share(snap, item["fields"])
    counted = f" {share.of} {share.gone}개입니다." if share.gone else ""
    return f'<p class="warning">근거가 purge됐습니다({escape(in_display_zone(item["evidence_purged_at"]))}).{counted} 글은 남아 있습니다.</p>'


def _item_title(snap: Snapshot, item_id: str) -> str:
    item = store.get(snap, EntityRef(Entity.ITEM, item_id))
    return item["title"] if item else item_id


def label(snap: Snapshot, suggestion: dict) -> str:
    """What a Suggestion proposes, in a line. Not escaped."""
    proposed = suggestion["proposed"]
    match suggestion["action"]:
        case "create_item":
            return proposed["title"]
        case "patch_item":
            return f"Change {', '.join(proposed['set'])} of {_item_title(snap, proposed['id'])}"
        case "add_relation":
            return f"{proposed['from']} {proposed['type']} {proposed['to']}"
        case "carry_ink":
            names = page_views.names_of(snap, [proposed["from"], proposed["to"]])
            return f"필기 이월: 옛 판 {names[proposed['from']]} → 새 판 {names[proposed['to']]}"
        case action:
            return f"{action} (this Hub can only dismiss it)"


def _carry_html(snap: Snapshot, proposed: dict) -> str:
    """What accepting a carry_ink does, by the ink drawn now (HARNESS "필기 이월")."""
    will = handwriting.to_carry(snap, handwriting.Carry(proposed["from"], proposed["to"]))
    skipped = f"<p>전에 새 판에 복사했거나 새 판과 함께 지운 필기 {len(will.skips)}쪽은 건너뜁니다.</p>" if will.skips else ""
    held = ("<p>수락하면 새 판의 필기는 전부터 있던 것까지 옛 판의 정책도 따릅니다. 옛 판을 완전히 지워도 그때의 정책이 남고, 나중에 느슨하게 할 수 없습니다.</p>"
            if will.copies or will.skips else "")
    if not will.copies:
        none = "지금 새로 옮길 필기가 없습니다" if will.skips else "지금 옛 판에는 옮길 필기가 없습니다"
        return f"<p>{none}. 수락해도 옮기는 것이 없고, 이 제안은 다시 나오지 않습니다.</p>{skipped}{held}"
    met = [page for page in page_views.pages_with_ink(snap, proposed["to"]) if page in will.copies]
    said = (f'<p>옛 판의 <a href="{_drawn_at(proposed["from"], will.copies)}">필기 {len(will.copies)}쪽</a>을 새 판의 같은 쪽에 복사합니다. '
            f"옛 판의 필기는 그대로 남습니다.</p>{skipped}")
    if met:
        said += (f'<p class="warning">그 가운데 {len(met)}쪽은 <a href="{_drawn_at(proposed["to"], met)}">새 판에 이미 필기가 있습니다</a>. '
                 "그 필기는 바뀌지 않고, 두 필기가 함께 보입니다.</p>")
    return said + held + ("<p><small>쪽 번호만 맞춥니다. 쪽 안에서 내용이 밀린 것은 알아차리지 못하므로, 수락한 뒤 새 판에서 자리가 맞는지 보세요. "
                   "수락한 뒤 옛 판에 쓰는 필기는 새 판으로 가지 않습니다.</small></p>")


def _drawn_at(pdf: str, pages: Sequence[int]) -> str:
    return f"/handwriting/{escape(pdf)}/pages/{pages[0]}"


def _conflicts(snap: Snapshot, suggestion: dict) -> str:
    """#9 decision 9: the Hub does not pick between conflicting Suggestions, it shows them."""
    notes = []
    for other_id in suggestion.get("conflicts_with", []):
        other = store.get(snap, EntityRef(Entity.SUGGESTION, other_id))
        if other is None:
            continue
        said = " You accepted it." if other["state"] == "accepted" else ""
        notes.append(f'<a href="/suggestions/{escape(other_id)}">{escape(label(snap, other))}</a>{said}')
    return f'<p class="warning">Conflicts with {"; ".join(notes)}</p>' if notes else ""


def _suggestion_card(snap: Snapshot, suggestion: dict) -> str:
    sid = escape(suggestion["id"])
    accept, carry = suggestion["action"] in ACTIONS, suggestion["action"] == "carry_ink"
    buttons = (f'<button name="decide" value="{sid}:accept">Accept</button>' if accept else "") + (
        f'<button name="decide" value="{sid}:dismiss">Dismiss</button> <a href="/suggestions/{sid}">{"Open it" if carry else "Edit and accept"}</a>'
    )
    kind = f" <small>{escape(suggestion['proposed'].get('kind', ''))}</small>" if suggestion["action"] == "create_item" else ""
    return (
        f'<section class="card"><label><input type="checkbox" name="chosen" value="{sid}"> '
        f'<a href="/suggestions/{sid}">{escape(label(snap, suggestion))}</a></label>{kind}'
        f"{_conflicts(snap, suggestion)}{_carry_html(snap, suggestion['proposed']) if carry else ''}{evidence.html(snap, suggestion['evidence'])}"
        + "".join(hidden(f"mutation_id.{suggestion['id']}.{decision}", new_id()) for decision in DECISIONS)
        + f"<p>{buttons}</p></section>"
    )


def _emptied(capture: dict, attachments: list[dict]) -> bool:
    """A Capture is committed with a file, a url or a note, so one with none of them had its files purged."""
    return not attachments and "url" not in capture and "user_note" not in capture


def _capture_card(snap: Snapshot, capture: dict) -> str:
    cid = capture["id"]
    attachments = [json.loads(data) for (data,) in snap.execute("SELECT data FROM attachments WHERE capture_id = ? ORDER BY id", (cid,))]
    files = ", ".join(
        f'<a href="/attachments/{escape(attachment["id"])}/original">{escape(attachment.get("original_filename") or attachment["blob_sha256"][:12])}</a>'
        for attachment in attachments
    )
    said = [f"<small>{escape(in_display_zone(capture['created_at']))} · {escape(capture['origin']['type'])}</small>"]
    if files:
        said.append(files)
    if "url" in capture:
        said.append(f"<code>{escape(capture['url'])}</code>")
    if "user_note" in capture:
        said.append(f"<q>{escape(capture['user_note'])}</q>")
    if _emptied(capture, attachments):
        said.append(
            '<span class="warning">Its files were purged; only the record of taking it is left. It is back in the Inbox '
            "because what classified it rested on those files.</span>"
        )
    kinds = "".join(f"<option>{kind}</option>" for kind in MADE_FROM_A_CAPTURE)
    action = f"/captures/{escape(cid)}/item"
    form = (
        f'<form method="post" action="{action}">'
        + hidden("item_id", new_id()) + hidden("item_mutation_id", new_id()) + hidden("relation_mutation_id", new_id())
        + f'<label>Kind <select name="kind">{kinds}</select></label> <label>Title <input name="title" required></label> '
        "<button>Make an Item of it</button></form>"
    )
    return f'<section class="card" id="capture-{escape(cid)}"><p>{"<br>".join(said)}</p>{form}</section>'


@dataclass(frozen=True)
class InboxPage:
    box: inbox.Inbox
    suggestions: str
    captures: str


def _inbox_page(snap: Snapshot) -> InboxPage:
    box = inbox.compute(snap)
    return InboxPage(
        box,
        "".join(_suggestion_card(snap, suggestion) for suggestion in box.suggestions[:INBOX_ROWS]),
        "".join(_capture_card(snap, capture) for capture in box.captures[:INBOX_ROWS]),
    )


def _more(total: int) -> str:
    return f"<p><small>{total - INBOX_ROWS} more; they show as these are decided.</small></p>" if total > INBOX_ROWS else ""


@router.get("/inbox")
async def inbox_page(request: Request) -> Response:
    shown = request.query_params.get("show")
    shown = shown if shown in SHOWN else "all"
    admin = _admin(request)
    drawn = await admin.core.db.read(_inbox_page)
    filters = " · ".join(
        f"<strong>{name}</strong>" if name == shown else f'<a href="/inbox?show={name}">{name}</a>' for name in SHOWN
    )
    parts = [f"<p>{filters}</p>"]
    if shown != "captures":
        suggestions = (
            '<form method="post" action="/inbox/decide">' + drawn.suggestions
            + '<p><button name="decide" value="chosen:accept">Accept the chosen</button> '
            '<button name="decide" value="chosen:dismiss">Dismiss the chosen</button> '
            "<small>Each is decided on its own; the next page gives each one's answer.</small></p></form>"
            if drawn.suggestions
            else "<p>No Suggestion is waiting.</p>"
        )
        parts.append(f"<h2>Suggestions ({len(drawn.box.suggestions)})</h2>{suggestions}{_more(len(drawn.box.suggestions))}")
    if shown != "suggestions":
        captures = drawn.captures or "<p>Every Capture is classified.</p>"
        parts.append(
            f"<h2>Unclassified Captures ({len(drawn.box.captures)})</h2>"
            "<p><small>A Capture leaves the Inbox once a Relation reaches it, one of its files or their Blob: accepting a "
            "Suggestion with evidence in it, or making an Item of it. An Item in the trash keeps its Relations, so what it "
            f"rests on stays out of the Inbox until the Item leaves the trash for good, {admin.trash_after.days} days after it was "
            f"deleted at the earliest.</small></p>{captures}{_more(len(drawn.box.captures))}"
        )
    return page("Inbox", "".join(parts))


def refused(reason: str, status: int = 400) -> Response:
    return page("Refused", f"<p>{escape(reason)}</p>", status=status)


def answer(result: dict) -> str:
    """A Mutation's result in words. Not escaped."""
    match result["result"]:
        case "applied":
            return "applied"
        case "conflict":
            return f"conflict: {', '.join(result['conflicted_fields'])} changed since; kept: {', '.join(result['applied_fields']) or 'nothing'}"
        case "rejected":
            return f"rejected: {result['reason']}"
        case "duplicate":
            return f"sent before; the first answer was {answer(result['original'])}"
        case other:
            return other


def outcome_of(result: dict) -> dict:
    return result["original"] if result["result"] == "duplicate" else result


@dataclass(frozen=True)
class Went:
    """Where to see what an accepted Suggestion made or changed: an Item, or the ink on the new edition."""

    href: str
    says: str = "Open the Item"
    item: str | None = None

    @property
    def link(self) -> str:
        return f'<a href="{escape(self.href)}">{escape(self.says)}</a>'


def _where_it_went(snap: Snapshot, suggestion_id: str) -> Went | None:
    suggestion = store.get(snap, EntityRef(Entity.SUGGESTION, suggestion_id))
    if suggestion is None or suggestion["state"] != "accepted":
        return None
    if suggestion["action"] == "carry_ink":
        pdf = suggestion["proposed"]["to"]
        carried = handwriting.carried_pages(snap, handwriting.Carry(suggestion["proposed"]["from"], pdf))
        pages = [page for page in page_views.pages_with_ink(snap, pdf) if page in carried]
        return Went(_drawn_at(pdf, pages), "새 판의 필기 보기") if pages else None
    item = suggestion.get("created_item_id") or (suggestion["proposed"]["id"] if suggestion["action"] == "patch_item" else None)
    return None if item is None else Went(f"/items/{item}", item=item)


async def apply_as_hub(admin: Admin, batch: list[dict]) -> list[dict]:
    return await mutations.apply(admin.core.db, batch, admin.core.hub_device)


def _decisions(form: FormData) -> list[tuple[str, str, str]] | None:
    """(suggestion id, decision, mutation_id) for what the pressed button decides, or None for a form its page did not draw."""
    target, _, decision = str(form.get("decide") or "").rpartition(":")
    if decision not in DECISIONS:
        return None
    chosen = [str(each) for each in form.getlist("chosen")] if target == "chosen" else [target]
    decided = [(sid, decision, str(form.get(f"mutation_id.{sid}.{decision}") or "")) for sid in chosen]
    return decided if decided and all(UUID.fullmatch(sid) and UUID.fullmatch(mid) for sid, _, mid in decided) else None


@router.post("/inbox/decide")
async def decide_form(request: Request) -> Response:
    admin = _admin(request)
    decided = _decisions(await request.form())
    if decided is None:
        return refused("Choose at least one Suggestion from the Inbox page, and send its form as the page drew it.")
    labels = await admin.core.db.read(
        lambda snap: {sid: label(snap, row) if (row := store.get(snap, EntityRef(Entity.SUGGESTION, sid))) else sid for sid, _, _ in decided}
    )
    left = await admin.core.db.read(lambda snap: {sid for sid, decision, mid in decided if decision == "accept" and _needs_its_page(snap, sid, mid)})
    rows = [
        f'<tr class="result-left"><td>{escape(labels[sid])}</td><td>{decision}</td><td>Not accepted here: it makes a course\u2019s default '
        f'cloud_allowed, which needs the box {course_policy.CONFIRM_LABEL}: <a href="/suggestions/{escape(sid)}">accept it on its page</a></td></tr>'
        for sid, decision, _ in decided if sid in left
    ]
    decided = [each for each in decided if each[0] not in left]
    results = await apply_as_hub(admin, [
        {"mutation_id": mid, "op": f"suggestion.{decision}", "suggestion_id": sid} for sid, decision, mid in decided
    ]) if decided else []
    went = await admin.core.db.read(lambda snap: {sid: _where_it_went(snap, sid) for sid, _, _ in decided})
    for (sid, decision, _), result in zip(decided, results, strict=True):
        link = f" {went[sid].link}" if decision == "accept" and went[sid] else ""
        rows.append(
            f'<tr class="result-{escape(result["result"])}"><td>{escape(labels[sid])}</td><td>{decision}</td>'
            f"<td>{escape(answer(result))}{link}</td></tr>"
        )
    return page("Decided", "<table><tr><th>Suggestion</th><th>Decision</th><th>Answer</th></tr>" + "".join(rows) + "</table>"
                '<p><a href="/inbox">Back to the Inbox</a></p>')


def _edit_field(key: str, surface: ItemForm, now: str | None = None) -> str:
    was = "" if now is None else f" <small>now {escape(now or 'empty')}</small>"
    return f"<p><label>{escape(key)} {surface.control(key)}</label>{was}</p>"


def _now_at(item: dict, key: str) -> object:
    return item["fields"].get(key.removeprefix("fields.")) if key.startswith("fields.") else item.get(key)


def _suggestion_page(snap: Snapshot, suggestion: dict, quotes: Mapping[str, list[evidence.Quote]]) -> str:
    sid = suggestion["id"]
    parts = [f"<p>{escape(suggestion['action'])} · {escape(suggestion['state'])}</p>", _conflicts(snap, suggestion),
             "<h2>Evidence</h2>", evidence.html(snap, suggestion["evidence"], quotes)]
    if suggestion["state"] != "open":
        went = _where_it_went(snap, sid)
        parts.append(f"<p>{went.link}</p>" if went else "")
        return "".join(parts)
    proposed, surface = suggestion["proposed"], item_form.accept(snap, suggestion)
    if suggestion["action"] == "create_item":
        fields = [f"<p>kind <strong>{escape(proposed['kind'])}</strong></p>"] + [_edit_field(key, surface) for key in surface.held]
    elif suggestion["action"] == "patch_item":
        item = store.get(snap, EntityRef(Entity.ITEM, proposed["id"]))
        fields = [
            _edit_field(key, surface, displayed(key, _now_at(item, key), item["kind"]) if item else "unknown: this Hub does not have the Item")
            for key in surface.held
        ]
    elif suggestion["action"] == "carry_ink":
        fields = [_carry_html(snap, proposed)]
    else:
        fields = [f"<p>{escape(label(snap, suggestion))}</p>"]
    box = course_policy.box() if course_policy.has_control(surface.kind, surface.held) else ""
    accept = (
        f'<form method="post" action="/suggestions/{escape(sid)}/accept">{hidden("mutation_id", new_id())}{"".join(fields)}{box}'
        + (f"<p><small>{HOW_EDITS_READ}</small></p>" if suggestion["action"] != "carry_ink" else "")
        + "<p><button>Accept</button></p></form>"
        if surface.held or suggestion["action"] in ("add_relation", "carry_ink")
        else ""
    )
    dismiss = (
        f'<form method="post" action="/inbox/decide">{hidden(f"mutation_id.{sid}.dismiss", new_id())}'
        f'<p><button name="decide" value="{escape(sid)}:dismiss">Dismiss</button></p></form>'
    )
    another = ""
    if suggestion["action"] == "create_item":
        kinds = "".join(f"<option>{kind}</option>" for kind in sorted(KIND_FIELDS) if kind != proposed["kind"])
        another = (f'<form method="get" action="/items/new">{hidden("suggestion", sid)}'
                   f'<p><label>Make it as another kind <select name="kind">{kinds}</select></label> <button>Open its form</button> '
                   "<small>The Suggestion is dismissed once the Item is made, with its evidence.</small></p></form>")
    return "".join(parts) + accept + dismiss + another


def sent_before(firsts: list[dict], to: str | None, says: str = "Open the Item") -> Response:
    """A form whose mutation_ids were used, with the first send's answers: nothing this send asks is written."""
    answers = "; ".join(answer(first) for first in firsts)
    link = f'<p><a href="{escape(to)}">{escape(says)}</a></p>' if to else ""
    return page("Sent before", f"<p>This form was sent before, so what it says now is not written. The first answer was: {escape(answers)}.</p>"
                f"{link}<p><small>To send it again, open its page anew.</small></p>")


async def _suggestion(admin: Admin, suggestion_id: str) -> dict | None:
    return await admin.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.SUGGESTION, suggestion_id)))


@router.get("/suggestions/{suggestion_id}")
async def suggestion_page(request: Request, suggestion_id: str) -> Response:
    admin = _admin(request)
    suggestion = await _suggestion(admin, suggestion_id)
    if suggestion is None:
        return page("Not found", "<p>No such Suggestion.</p>", status=404)
    quotes = await evidence.quotes(admin.core, suggestion["evidence"])
    title, body = await admin.core.db.read(lambda snap: (label(snap, suggestion), _suggestion_page(snap, suggestion, quotes)))
    return page(title, body)


@router.post("/suggestions/{suggestion_id}/accept")
async def accept_form(request: Request, suggestion_id: str) -> Response:
    admin = _admin(request)
    form = await request.form()
    mutation_id = str(form.get("mutation_id") or "")
    if not UUID.fullmatch(mutation_id):
        return refused("Send the form as the Suggestion's page drew it.")
    suggestion = await _suggestion(admin, suggestion_id)
    if suggestion is None:
        return page("Not found", "<p>No such Suggestion.</p>", status=404)
    mutation = {"mutation_id": mutation_id, "op": "suggestion.accept", "suggestion_id": suggestion_id}
    surface = await admin.core.db.read(lambda snap: item_form.accept(snap, suggestion))
    edits = surface.typed(form)
    first = await admin.core.db.read(lambda snap: mutations.first_result(snap, mutation_id))
    if first is None:
        try:
            save = await admin.core.db.read(lambda snap: _course_save(snap, suggestion, edits, mutation_id, form.get(course_policy.CONFIRM) == "yes",
                                                                      instant(admin.clock())))
        except course_policy.Unconfirmed as why:
            return page("Not accepted", f"<p>{escape(str(why))}</p><p><a href=\"/suggestions/{escape(suggestion_id)}\">Back</a></p>", status=400)
        if save is not None:
            await admin.core.db.write(lambda tx: course_policy.record(tx, save))
    [result] = await apply_as_hub(admin, [{**mutation, "edits": edits} if edits else mutation])
    went = await admin.core.db.read(lambda snap: _where_it_went(snap, suggestion_id))
    if result["result"] == "duplicate":
        return sent_before([result["original"]], went.href, went.says) if went else sent_before([result["original"]], None)
    said = [skipped_line(typed, taken) for typed, taken in surface.skipped(form)]
    course = await admin.core.db.read(lambda snap: _saved_course(snap, mutation_id, went.item if went else None))
    if result["result"] == "applied" and said:
        link = f"<p>{went.link}</p>" if went else ""
        told = await admin.core.db.read(lambda snap: course_policy.lines(snap, course, mutation_id)) if course else ""
        return page("Accepted", "".join(f'<p class="warning">{escape(line)}</p>' for line in said) + told + link)
    if result["result"] == "applied":
        return RedirectResponse((f"{went.href}?saved={mutation_id}" if course else went.href) if went else "/inbox", status_code=303)
    link = f" {went.link}" if went else ""
    return page("Not accepted as sent", f"<p>{escape(answer(result))}{link}</p><p><a href=\"/suggestions/{escape(suggestion_id)}\">Back</a></p>",
                status=409)


def _course_save(snap: Snapshot, suggestion: dict, edits: dict, mutation_id: str, confirmed: bool, at: str) -> course_policy.Save | None:
    """What accepting the Suggestion with edits saves of a course's default (course_policy.judged), from the write the
    accept makes; None for one that is no Mutation."""
    write = accepted_write(snap, suggestion["action"], suggestion["proposed"], edits, mutation_id)
    return course_policy.judged(snap, write, mutation_id, confirmed, at) if isinstance(write, dict) else None


def _saved_course(snap: Snapshot, mutation_id: str, went: str | None) -> dict | None:
    """The course the accept saved the default of, whose page says what changed (course_policy.lines)."""
    save = course_policy.saved(snap, mutation_id)
    return store.get(snap, EntityRef(Entity.ITEM, went)) if went and save is not None and save.course_id == went else None


def _needs_its_page(snap: Snapshot, sid: str, mutation_id: str) -> bool:
    """Whether accepting the Suggestion makes a course's default cloud_allowed, which the box on its page confirms."""
    suggestion = store.get(snap, EntityRef(Entity.SUGGESTION, sid))
    if suggestion is None or suggestion["state"] != "open":
        return False
    try:
        _course_save(snap, suggestion, {}, mutation_id, False, "")
    except course_policy.Unconfirmed:
        return True
    return False


def _relations(snap: Snapshot, item_ref: str) -> list[dict]:
    return [json.loads(data) for (data,) in snap.execute(
        "SELECT data FROM relations WHERE json_extract(data, '$.from') = ? OR json_extract(data, '$.to') = ? ORDER BY id", (item_ref, item_ref)
    )]


def _item_page(snap: Snapshot, item: dict, trash_after: timedelta, quotes: Mapping[str, list[evidence.Quote]]) -> str:
    item_id = item["id"]
    path = f"/items/{escape(item_id)}"
    relations = _relations(snap, f"item:{item_id}")
    parts = [f"<p>{escape(item['kind'])}</p>"]
    trash = "restore" if "deleted_at" in item else "delete"
    edit = "" if "deleted_at" in item else f'<a href="{path}/edit">Edit</a> '
    parts.append(f'<p>{edit}<form method="post" action="{path}/{trash}">{hidden("mutation_id", new_id())}'
                 f'<button>{"Restore it" if trash == "restore" else "Move it to the trash"}</button></form></p>')
    parts.append(item_form.late_line(item))
    parts.append(_newer_version(snap, item))
    parts.append(_purged_line(snap, item))
    if "deleted_at" in item:
        parts.append(
            f'<p class="warning">This Item is in the trash since {escape(in_display_zone(item["deleted_at"]))}. Its Relations stay, so the Captures '
            f"it rests on stay out of the Inbox until it is restored, it leaves the trash for good {trash_after.days} days after it "
            "was deleted at the earliest, or they are purged.</p>"
        )
    columns = [(key, key, item[key]) for key in ("starts_at", "ends_at", "due_at", "all_day") if key in item] + [
        (name, f"fields.{name}", value) for name, value in sorted(item["fields"].items()) if name not in item_form.UNSHOWN_FIELDS
    ]
    parts.append("<dl>" + "".join(
        f"<dt>{escape(name)}</dt><dd>{escape(displayed(key, value, item['kind']))}</dd>" for name, key, value in columns
    ) + "</dl>")
    if "body" in item:
        parts.append(f"<pre>{escape(item['body'])}</pre>")
    evidenced = [relation for relation in relations if relation["type"] == "evidence" and relation["from"] == f"item:{item_id}"]
    parts.append("<h2>Evidence</h2>")
    parts.append(
        "".join(
            f"<p><code>{escape(relation['to'])}</code>{evidence.originals(snap, relation['to'])}</p>"
            + (evidence.html(snap, relation["locators"], quotes) if "locators" in relation else "")
            for relation in evidenced
        )
        or "<p><small>No evidence.</small></p>"
    )
    refs = refs_of(item)
    if refs:
        parts.append("<h2>Cited</h2><ul>" + "".join(
            f"<li><code>[^{escape(ref['key'])}]</code>{evidence.html(snap, ref['locators'], quotes)}</li>" for ref in refs
        ) + "</ul>")
    others = [relation for relation in relations if relation["type"] not in ("evidence", "tagged")]
    if others:
        parts.append("<h2>Relations</h2><ul>" + "".join(
            f"<li><code>{escape(relation['from'])}</code> {escape(relation['type'])} <code>{escape(relation['to'])}</code></li>" for relation in others
        ) + "</ul>")
    tags = []
    for relation in relations:
        if relation["type"] != "tagged":
            continue
        tag_id = relation["to"].removeprefix("tag:")
        tag = store.get(snap, EntityRef(Entity.TAG, tag_id))
        name = tag["name"] if tag else tag_id
        remove = f"{path}/tags/{escape(tag_id)}/remove"
        tags.append(f'<li>{escape(name)} <form method="post" action="{remove}">{hidden("mutation_id", new_id())}<button>Remove</button></form></li>')
    parts.append("<h2>Tags</h2>" + (f"<ul>{''.join(tags)}</ul>" if tags else "<p><small>No Tags.</small></p>"))
    parts.append(
        f'<form method="post" action="{path}/tags">'
        + hidden("tag_id", new_id()) + hidden("tag_mutation_id", new_id()) + hidden("relation_mutation_id", new_id())
        + '<label>Tag <input name="name" required></label> <label>Color <input type="color" name="color" value="#888888"></label> '
        "<button>Add</button> <small>A Tag of the same name is reused.</small></form>"
    )
    return "".join(parts)


@router.get("/items/{item_id}")
async def item_page(request: Request, item_id: str) -> Response:
    admin = _admin(request)
    item = await admin.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ITEM, item_id)))
    if item is None:
        return page("Not found", "<p>No such Item.</p>", status=404)
    quotes = await evidence.quotes(admin.core, await admin.core.db.read(lambda snap: _evidence_locators(snap, item)))
    saved, again = request.query_params.get("saved"), request.query_params.get("again") == "1"
    told = await admin.core.db.read(lambda snap: course_policy.lines(snap, item, saved if saved and UUID.fullmatch(saved) else None, again)) \
        if item.get("kind") == "course" else ""
    return page(item["title"], told + await admin.core.db.read(lambda snap: _item_page(snap, item, admin.trash_after, quotes)))


def _tag_named(snap: Snapshot, name: str) -> dict | None:
    return next((tag for (data,) in snap.execute("SELECT data FROM tags ORDER BY id") if normalized((tag := json.loads(data))["name"]) == name), None)


def _ids(form: FormData, *names: str) -> list[str] | None:
    ids = [str(form.get(name) or "") for name in names]
    return ids if all(UUID.fullmatch(each) for each in ids) else None


def _done(outcomes: list[dict]) -> bool:
    return all(outcome["result"] == "applied" for outcome in outcomes)


async def applied_or_refused(admin: Admin, batch: list[dict], to: str) -> Response:
    """A batch whose Mutations were all sent before writes nothing and says so; one that a send stopped part way is
    done once each Mutation, the earlier and the new, is applied."""
    results = await apply_as_hub(admin, batch)
    outcomes = [outcome_of(result) for result in results]
    if all(result["result"] == "duplicate" for result in results):
        return sent_before(outcomes, to if _done(outcomes) else None)
    if _done(outcomes):
        return RedirectResponse(to, status_code=303)
    return page("Not done", "<ul>" + "".join(f"<li>{escape(answer(result))}</li>" for result in results) + "</ul>", status=409)


@router.post("/items/{item_id}/tags")
async def add_tag_form(request: Request, item_id: str) -> Response:
    """Whether the batch makes a Tag depends on the names the Hub has now, so a form whose Relation was sent before is
    known by its mutation_id before that is chosen: sent again with another name, it would otherwise make that Tag. A
    first send that stopped after the Tag is sent again, and its Relation goes to that Tag."""
    admin = _admin(request)
    form = await request.form()
    ids = _ids(form, "tag_id", "tag_mutation_id", "relation_mutation_id")
    name, color = normalized(str(form.get("name") or "")).strip(), str(form.get("color") or "").lower()
    if ids is None or not name or not COLOR.fullmatch(color):
        return refused("A Tag takes a name and a #rrggbb color, sent from the Item's page.")
    if await admin.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ITEM, item_id))) is None:
        return page("Not found", "<p>No such Item.</p>", status=404)
    tag_id, tag_mutation_id, relation_mutation_id = ids
    first = await admin.core.db.read(lambda snap: mutations.first_result(snap, relation_mutation_id))
    if first is not None:
        return sent_before([first], f"/items/{item_id}")
    async with admin.tag_names:
        same = await admin.core.db.read(lambda snap: _tag_named(snap, name))
        batch = [] if same else [{"mutation_id": tag_mutation_id, "op": "create", "entity": "tag", "id": tag_id, "data": {"name": name, "color": color}}]
        tag_id = same["id"] if same else tag_id
        batch.append({"mutation_id": relation_mutation_id, "op": "create", "entity": "relation", "id": f"item:{item_id}|tagged|tag:{tag_id}",
                      "data": {"from": f"item:{item_id}", "type": "tagged", "to": f"tag:{tag_id}"}})
        return await applied_or_refused(admin, batch, f"/items/{item_id}")


@router.post("/items/{item_id}/tags/{tag_id}/remove")
async def remove_tag_form(request: Request, item_id: str, tag_id: str) -> Response:
    admin = _admin(request)
    ids = _ids(await request.form(), "mutation_id")
    if ids is None or not UUID.fullmatch(item_id) or not UUID.fullmatch(tag_id):
        return refused("Send the form as the Item's page drew it.")
    relation_id = f"item:{item_id}|tagged|tag:{tag_id}"
    if await admin.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.RELATION, relation_id))) is None:
        return page("Not found", "<p>The Item has no such Tag.</p>", status=404)
    return await applied_or_refused(admin, [{"mutation_id": ids[0], "op": "delete", "entity": "relation", "id": relation_id}],
                                     f"/items/{item_id}")


@router.post("/captures/{capture_id}/item")
async def item_of_capture_form(request: Request, capture_id: str) -> Response:
    """#9 decision 1's way out of the Inbox: the Item and its evidence Relation to the Capture, in one batch."""
    admin = _admin(request)
    form = await request.form()
    ids = _ids(form, "item_id", "item_mutation_id", "relation_mutation_id")
    kind, title = str(form.get("kind") or ""), normalized(str(form.get("title") or "")).strip()
    if ids is None or kind not in MADE_FROM_A_CAPTURE or not title:
        return refused(f"An Item made of a Capture takes a title and one of the kinds {', '.join(MADE_FROM_A_CAPTURE)}, sent from the Inbox page.")
    if await admin.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.CAPTURE, capture_id))) is None:
        return page("Not found", "<p>No such Capture.</p>", status=404)
    item_id, item_mutation_id, relation_mutation_id = ids
    batch = [
        {"mutation_id": item_mutation_id, "op": "create", "entity": "item", "id": item_id, "data": {"kind": kind, "title": title, "fields": {}}},
        {"mutation_id": relation_mutation_id, "op": "create", "entity": "relation", "id": f"item:{item_id}|evidence|capture:{capture_id}",
         "data": {"from": f"item:{item_id}", "type": "evidence", "to": f"capture:{capture_id}"}},
    ]
    return await applied_or_refused(admin, batch, f"/items/{item_id}")
