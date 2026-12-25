"""Search in the local UI (#11 decisions 4, 7 and 9): GET /search on the admin listener, never on the sync listener.

- q is the typed text and course, term, tag, kind, from and to the filters (scope.Filter). This is where they cross
  into the Hub: each is parsed here once, into a Query, and a page that does not parse is refused with 400, as is a
  query longer than the analyzer allows (QueryTooLong). Everything inside works on the parsed Query.
- Each hit shows what holds it, linked: an Item's page, an Attachment's original, the originals of a Blob and where in
  them the block is (its Locators). Under it is its snippet, cut from the original (search.snippet) on a worker thread
  of its own: the main database has one reading thread, which device sync waits on too.
- What a hit holds came from a user, a model or a file: `_written` escapes every piece of a snippet where the page
  writes it, and every other text is escaped where it is written.
"""

from __future__ import annotations

import asyncio
import contextlib
import json
import re
from collections.abc import Mapping, Sequence
from datetime import date
from html import escape
from typing import TYPE_CHECKING

from fastapi import APIRouter, Request
from fastapi.responses import Response

from . import answers, artifacts, evidence, handwriting, store
from .admin_page import page
from .db import Snapshot
from .evidence import locator_text
from .lectures import LECTURE_NOTE, OCR_TEXT
from .review_admin import UUID
from .search.analyzer import QueryTooLong
from .search.index import ANALYZER, Hit, Page, Query
from .search.scope import FILE_KIND, DateRange, Filter
from .search.snippet import Piece, snippet
from .store import Entity, EntityRef
from .suggestions import KIND_FIELDS

if TYPE_CHECKING:
    from .admin import Admin
    from .core import Core

router = APIRouter()

RESULTS = 50
"""The most hits a page shows."""
KIND = re.compile(r"[a-z][a-z_]*")
KINDS = (*sorted(KIND_FIELDS), FILE_KIND)
PARTS = {"title": "title", "body": "body", "filename": "file name", "block": "text"}


class Unparsed(ValueError):
    """A filter parameter that is not what the form sends."""


def _id(params: Mapping, name: str) -> str | None:
    value = params.get(name) or None
    if value is not None and not UUID.fullmatch(value):
        raise Unparsed(f"{name} is not an id")
    return value


def _date(params: Mapping, name: str) -> date | None:
    value = params.get(name) or None
    try:
        return None if value is None else date.fromisoformat(value)
    except ValueError:
        raise Unparsed(f"{name} is not a date as YYYY-MM-DD") from None


def parse_filter(params: Mapping) -> Filter:
    """The filter a search or a question form sends; Unparsed for one it does not."""
    kind = params.get("kind") or None
    if kind is not None and not KIND.fullmatch(kind):
        raise Unparsed("kind is not a kind")
    first, last = _date(params, "from"), _date(params, "to")
    try:
        dates = DateRange(first, last) if first or last else None
    except ValueError as error:
        raise Unparsed(str(error)) from None
    return Filter(course=_id(params, "course"), term=_id(params, "term"), tag=_id(params, "tag"), kind=kind, dates=dates)


def _admin(request: Request) -> Admin:
    return request.app.state.admin


def _options(name: str, choices: list[tuple[str, str]], chosen: str | None) -> str:
    listed = "".join(
        f'<option value="{escape(value)}"{" selected" if value == chosen else ""}>{escape(label)}</option>' for value, label in choices
    )
    return f'<label>{name.capitalize()} <select name="{name}"><option value="">any</option>{listed}</select></label>'


def choices(snap: Snapshot) -> dict[str, list[tuple[str, str]]]:
    def items(kind: str) -> list[tuple[str, str]]:
        rows = snap.execute("SELECT id, json_extract(data, '$.title') FROM items WHERE json_extract(data, '$.kind') = ?"
                            " AND json_extract(data, '$.deleted_at') IS NULL ORDER BY 2, 1", (kind,))
        return [(identifier, title) for identifier, title in rows]

    tags = [(identifier, name) for identifier, name in snap.execute("SELECT id, json_extract(data, '$.name') FROM tags ORDER BY 2, 1")]
    return {"course": items("course"), "term": items("term"), "tag": tags, "kind": [(kind, kind) for kind in KINDS]}


FILTERS = ("course", "term", "tag", "kind", "from", "to")
"""The names the filter fields send."""


def filter_fields(params: Mapping, choices: dict[str, list[tuple[str, str]]]) -> str:
    """The filter fields of a search or a question form, holding what params chose. Escaped."""
    filters = " ".join(_options(name, listed, params.get(name)) for name, listed in choices.items())
    dates = " ".join(
        f'<label>{label} <input type="date" name="{name}" value="{escape(params.get(name) or "")}"></label>' for name, label in (("from", "From"), ("to", "To"))
    )
    return f"{filters} {dates}"


def _form(params: Mapping, choices: dict[str, list[tuple[str, str]]]) -> str:
    return (
        f'<form method="get" action="/search"><p><input type="search" name="q" value="{escape(params.get("q") or "")}" autofocus> '
        f"<button>Search</button></p><p>{filter_fields(params, choices)}</p></form>"
        "<p><small>Words are found anywhere in a Korean word, and as whole words in English. Dates are Asia/Seoul: an "
        "Item's start, due date or lecture date, a file's time of taking.</small></p>"
    )


def _written(pieces: tuple[Piece, ...]) -> str:
    return "".join(f"<mark>{escape(piece.text)}</mark>" if piece.marked else escape(piece.text) for piece in pieces)


def files_of(snap: Snapshot, sha256: str) -> str:
    """The files and pages that open the Blob, linked. Escaped."""
    attachments = evidence.attachments_opening(snap, sha256)
    links = [
        f'<a href="/attachments/{escape(attachment["id"])}/original">{escape(attachment.get("original_filename") or sha256[:12])}</a>'
        for attachment in attachments
    ]
    pages = snap.execute(
        "SELECT json_extract(data, '$.fetched.final_url') FROM artifacts WHERE content_blob = ? AND artifact_type = 'web_snapshot'", (sha256,)
    )
    links += [f"the page <code>{escape(url)}</code>" for (url,) in pages if url]
    return ", ".join(links) or f"<code>{escape(sha256[:12])}</code>"


def _holder(snap: Snapshot, hit: Hit) -> str:
    """What holds the hit, as a link to it. Escaped."""
    kind, _, identifier = hit.source.partition(":")
    if kind == Entity.ITEM:
        item = store.get(snap, EntityRef(Entity.ITEM, identifier))
        title = item["title"] if item else identifier
        return f'<a href="/items/{escape(identifier)}">{escape(title)}</a> <small>{escape(item["kind"] if item else "")}</small>'
    if kind == Entity.ATTACHMENT:
        attachment = store.get(snap, EntityRef(Entity.ATTACHMENT, identifier))
        name = (attachment or {}).get("original_filename") or identifier
        return f'<a href="/attachments/{escape(identifier)}/original">{escape(name)}</a>'
    written = [place.locator for place in handwriting.drawn_at(snap, [identifier]).get(identifier, ())]
    if written:
        return "; ".join(f"{files_of(snap, locator['blob'])} <small>{escape(locator_text(locator))}</small>{evidence.player(evidence.place(snap, locator))}" for locator in written)
    places = "; ".join(escape(locator_text(locator)) for locator in hit.refs or [])
    return files_of(snap, identifier) + (f" <small>{places}</small>" if places else "")


async def _cut(core: Core, hits: Sequence[Hit]) -> list[str | None]:
    """For each hit, what to say when a model did not finish what the hit's block holds or was written from
    (answers.said_of), as the current Artifact of its source says; the index holds no such mark."""
    marked = {(hit.source, hit.artifact_type) for hit in hits if hit.artifact_type in (OCR_TEXT, LECTURE_NOTE) and hit.block_id is not None}
    if not marked:
        return [None] * len(hits)
    current = await core.db.read(lambda snap: {
        (source, artifact_type): artifact for artifact_type in (OCR_TEXT, LECTURE_NOTE)
        for source, artifact in artifacts.current_of(snap, sorted(source for source, each in marked if each == artifact_type), artifact_type).items()
    })

    def read() -> dict[tuple[str, str], dict]:
        bodies = {}
        for key, artifact in current.items():
            with contextlib.suppress(OSError):
                bodies[key] = json.loads(core.blobs.path_of(artifact["content_blob"]).read_bytes())
        return bodies

    bodies = await asyncio.to_thread(read)
    return [None if (body := bodies.get((hit.source, hit.artifact_type))) is None or hit.block_id is None else answers.said_of(body, hit.block_id) for hit in hits]


def _results(found: Page, holders: list[str], snippets: list[str], cut: list[str | None]) -> str:
    if not found.hits:
        return "<p>Nothing found.</p>"
    rows = [
        f'<li><p>{holder} <small>{escape(PARTS.get(hit.part, hit.part))}</small></p><p class="snippet">{shown}</p>'
        + (f'<p><small class="fact">{ends_early}</small></p>' if ends_early else "") + "</li>"
        for hit, holder, shown, ends_early in zip(found.hits, holders, snippets, cut, strict=True)
    ]
    more = f"<p><small>Only the first {len(found.hits)} are shown; add a word or a filter to narrow it.</small></p>" if found.more else ""
    return f'<ol class="results">{"".join(rows)}</ol>{more}'


def _snippets(found: Page, query: Query) -> list[str]:
    return [_written(snippet(hit.text, query.terms, ANALYZER)) for hit in found.hits]


@router.get("/search")
async def search_page(request: Request) -> Response:
    core = _admin(request).core
    params = request.query_params
    form = _form(params, await core.db.read(choices))
    try:
        query = Query.parse(params.get("q") or "", filter=parse_filter(params), limit=RESULTS)
    except (Unparsed, QueryTooLong) as error:
        return page("Search", f'{form}<p class="warning">{escape(str(error))}</p>', status=400)
    if query.plan is None:
        return page("Search", form)
    found = await core.search.query(core.db, query)
    holders = await core.db.read(lambda snap: [_holder(snap, hit) for hit in found.hits])
    return page("Search", form + _results(found, holders, await asyncio.to_thread(_snippets, found, query), await _cut(core, found.hits)))
