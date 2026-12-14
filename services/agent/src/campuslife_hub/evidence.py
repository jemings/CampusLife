"""Evidence on the local UI's pages: where a Locator points, as a person reads it, the files it is in, and the text of
the blocks that rest on it. The Inbox, a Suggestion, an Item and an answer's citations show evidence through here.
"""

from __future__ import annotations

import asyncio
import json
from collections.abc import Mapping, Sequence
from html import escape
from typing import TYPE_CHECKING

from campuslife_contracts import canonical_json

from . import artifacts
from .db import Snapshot

if TYPE_CHECKING:
    from .core import Core


def _ms(milliseconds: int) -> str:
    seconds = milliseconds // 1000
    return f"{seconds // 3600:02d}:{seconds // 60 % 60:02d}:{seconds % 60:02d}"


def locator_text(locator: dict) -> str:
    """Where a Locator points, as a person reads it (#9 decision 10). Not escaped."""
    match locator.get("kind"):
        case "pdf_page":
            return f"p.{locator['page']}" + (", part of the page" if "box" in locator else "")
        case "slide":
            return f"slide {locator['slide']}" + (f", shape {locator['shape']}" if "shape" in locator else "")
        case "doc_path":
            paragraph = f"¶{locator['block_index'] + 1}"
            return f"§ {' › '.join(locator['heading_path'])} {paragraph}" if locator["heading_path"] else paragraph
        case "sheet_range":
            return f"{locator['sheet']}!{locator['a1']}" if "sheet" in locator else locator["a1"]
        case "media_time":
            start, end = _ms(locator["start_ms"]), _ms(locator["end_ms"])
            return start if start == end else f"{start}–{end}"
        case "image_region":
            return "part of the image"
        case "web_snapshot":
            return locator["url"] + (f"#{locator['anchor']}" if "anchor" in locator else "")
        case "line_range":
            start, end = locator["start_line"], locator["end_line"]
            return f"L{start}" if start == end else f"L{start}–{end}"
        case "archive_member":
            return " › ".join(locator["member"])
        case "document":
            return "the whole file"
        case kind:
            return f"a place of kind {kind} this Hub cannot show"


def anchor(locator: dict) -> str | None:
    if "blob" in locator:
        return f"blob:{locator['blob']}"
    if "capture" in locator:
        return f"capture:{locator['capture']}"
    return None


def originals(snap: Snapshot, anchor: str | None) -> str:
    """Links to the files an anchor is: the Attachments of a Blob or of a Capture."""
    kind, _, identifier = (anchor or "").partition(":")
    if kind not in ("blob", "capture"):
        return ""
    column = "blob_sha256" if kind == "blob" else "capture_id"
    attachments = [json.loads(data) for (data,) in snap.execute(f"SELECT data FROM attachments WHERE {column} = ? ORDER BY id", (identifier,))]
    if not attachments:
        return " <small>(the Hub no longer holds the file)</small>"
    return " " + ", ".join(
        f'<a href="/attachments/{escape(attachment["id"])}/original">{escape(attachment.get("original_filename") or attachment["blob_sha256"][:12])}</a>'
        for attachment in attachments
    )


def said(locator: object) -> str:
    """A Locator as the key of its quotes."""
    return canonical_json(locator).decode("utf-8")


def html(snap: Snapshot, locators: Sequence[dict], quotes: Mapping[str, list[str]] | None = None) -> str:
    """Each Locator as a person reads it, with the files it is in and the text of the blocks quotes has for it."""
    if not locators:
        return "<p><small>No evidence.</small></p>"
    lines = (
        f"<li>{escape(locator_text(locator))}{originals(snap, anchor(locator))}"
        + "".join(f"<blockquote>{escape(text)}</blockquote>" for text in (quotes or {}).get(said(locator), ())) + "</li>"
        for locator in locators
    )
    return f'<ul class="evidence">{"".join(lines)}</ul>'


async def quotes(core: Core, locators: Sequence[dict]) -> dict[str, list[str]]:
    """For each Locator, the text of each block of its Blob's current extraction whose refs hold it (#10 decision 7);
    a Locator no block holds has none, and the page shows where it points and the file."""
    def found(snap: Snapshot) -> list[str]:
        blobs = sorted({locator["blob"] for locator in locators if isinstance(locator.get("blob"), str)})
        current = artifacts.current_of(snap, [f"blob:{blob}" for blob in blobs], "extraction")
        return [artifact["content_blob"] for artifact in current.values()]

    wanted = {said(locator) for locator in locators}
    bodies = await core.db.read(found)
    quoted: dict[str, list[str]] = {}
    for content in bodies:
        try:
            body = json.loads(await asyncio.to_thread(core.blobs.path_of(content).read_bytes))
        except (OSError, ValueError):
            continue
        for block in body.get("blocks", []):
            if not isinstance(block.get("text"), str):
                continue
            for place in {said(ref) for ref in block.get("refs", [])} & wanted:
                quoted.setdefault(place, []).append(block["text"])
    return quoted
