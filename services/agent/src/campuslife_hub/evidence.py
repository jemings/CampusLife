"""Evidence on the local UI's pages (#8 decision 22): where a Locator points, as a person reads it, the file it is in,
played or shown at that place when the file is a recording or a picture, and the text of the blocks that rest on it.
A lecture session's note, the Inbox, a Suggestion, an Item and an answer's citations show evidence through here.

place() turns a Locator into where it is shown. A place on a Capture's recording (a capture-anchored media_time) is
found on its segments: segment_at, the inverse of the contract's capture_ms, picks the segment and the offset into
it, so a place where a segment starts plays in that segment. The Capture's segments are counted as the highest seq
of those the Hub still holds, plus one; with a segment purged the timeline no longer places the others, or the place
falls in the one gone, and the place cannot be played.

A place on handwriting (annotation) is shown on its page of the Handwriting pages: the layer that draws its strokes there now
(handwriting.drawn_at), whatever layer held them when they were read. Once none does, the page is shown as it is now.

quotes() finds, for each Locator, the blocks of the current extraction, page reading (ocr), transcript and photo
description of its file that rest on it. An extraction or page reading block rests on the very place it names (#10
decision 7; #8 decision 6). A transcript or photo
description block rests on a place it meets (#8 decision 22): the same place, a span of the same recording that
overlaps it, or a part of the same picture that overlaps it. What was read of strokes rests on every place that names them.
"""

from __future__ import annotations

import asyncio
import json
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from decimal import Decimal
from html import escape
from typing import TYPE_CHECKING
from urllib.parse import quote

from campuslife_contracts import canonical_json
from campuslife_contracts.timeline import segment_at, segment_starts

from . import answers, artifacts, handwriting, media, store
from .db import Snapshot
from .names import shown_name
from .store import Entity, EntityRef

if TYPE_CHECKING:
    from .core import Core

EXACT = ("extraction", "ocr")
MET = ("transcript", "image_description")
QUOTED_TYPES = (*EXACT, *MET)
"""The Artifacts whose blocks are quoted beside evidence on their file: an extraction's, and the pages a model read off
a scanned PDF (#8 decision 6), for the very place; the others for a place they meet."""
WHOLE = (0, 0, 1, 1)


@dataclass(frozen=True)
class Playable:
    """A span of a recording, in seconds from the start of the Attachment's own file."""

    attachment_id: str
    start_s: Decimal
    end_s: Decimal

    @property
    def fragment(self) -> str:
        """The media fragment (#t=) a browser starts and stops the span at: a point plays from it."""
        return f"#t={self.start_s}" if self.start_s == self.end_s else f"#t={self.start_s},{self.end_s}"


@dataclass(frozen=True)
class Picture:
    attachment_id: str


@dataclass(frozen=True)
class FileOnly:
    """A place the Hub does not play or show: the file is offered, with where in it the place is."""

    attachment_id: str
    text: str


@dataclass(frozen=True)
class Handwriting:
    """A page of a PDF with the handwriting the place is on."""

    pdf: str
    page: int
    layer: str | None
    """None: the strokes were erased or written on since, and the page shows what is there now."""


@dataclass(frozen=True)
class Unplaceable:
    reason: str


Placement = Playable | Picture | FileOnly | Handwriting | Unplaceable


@dataclass(frozen=True)
class _Span:
    """A capture-anchored place restated on the segment it falls in: the segment's Attachment and the place in its file."""

    attachment: dict
    start_ms: int
    end_ms: int


def _attachments(snap: Snapshot, column: str, value: str) -> list[dict]:
    return [json.loads(data) for (data,) in snap.execute(f"SELECT data FROM attachments WHERE {column} = ? ORDER BY id", (value,))]


def attachments_opening(snap: Snapshot, sha256: str) -> list[dict]:
    """The Attachments that open the Blob: those holding it, and for a rendition those holding what it renders."""
    [documents] = handwriting.documents_of(snap, [sha256]).values()
    return [attachment for document in documents for attachment in _attachments(snap, "blob_sha256", document)]


def _on_segment(snap: Snapshot, locator: Mapping) -> _Span | Unplaceable:
    capture = store.get(snap, EntityRef(Entity.CAPTURE, locator["capture"]))
    if capture is None:
        return Unplaceable("the Hub no longer holds the recording")
    timeline = capture.get("timeline")
    if timeline is None:
        return Unplaceable("the recording has no timeline to find the place on")
    held = {each["seq"]: each for each in _attachments(snap, "capture_id", capture["id"]) if each.get("role") == "audio_segment" and "seq" in each}
    if not held:
        return Unplaceable("the Hub no longer holds the recording")
    segments = max(held) + 1
    found = segment_at(timeline, segments, locator["start_ms"])
    if found is None:
        return Unplaceable("the recording's timeline no longer places its segments; part of it was purged")
    seq, start = found
    if seq not in held:
        return Unplaceable("the part of the recording it is in was purged")
    starts = segment_starts(timeline, segments)
    length = starts[seq + 1] - starts[seq] if seq + 1 < len(starts) else None
    end = locator["end_ms"] - starts[seq]
    return _Span(held[seq], start, end if length is None else min(end, length))


def _seconds(milliseconds: int) -> Decimal:
    return Decimal(milliseconds) / 1000


def _on_handwriting(snap: Snapshot, locator: Mapping) -> Handwriting | Unplaceable:
    cited = handwriting.Page(locator["blob"], locator["page"])
    if cited not in handwriting.pages_on(snap, [cited.target_blob_sha256]):
        return Unplaceable("the Hub no longer holds the handwriting")
    layers = [place.layer for place in handwriting.drawn_at(snap, [locator["strokes"]]).get(locator["strokes"], ()) if place.page == cited]
    layer = locator["layer"] if locator["layer"] in layers else next(iter(layers), None)
    return Handwriting(cited.target_blob_sha256, cited.number, layer)


def place(snap: Snapshot, locator: Mapping) -> Placement:
    """Where the page shows a Locator: a span to play, a picture, a page with handwriting, a file with the place named, or why
    it cannot."""
    if locator.get("kind") == handwriting.ANNOTATION:
        return _on_handwriting(snap, locator)
    if "capture" in locator:
        if locator.get("kind") != "media_time":
            return Unplaceable("this Hub knows no such place on a recording")
        span = _on_segment(snap, locator)
        if isinstance(span, Unplaceable):
            return span
        if media.shown_type(span.attachment) not in media.TIMED:
            return FileOnly(span.attachment["id"], locator_text(dict(locator)))
        return Playable(span.attachment["id"], _seconds(span.start_ms), _seconds(span.end_ms))
    sha256 = locator.get("blob")
    held = _attachments(snap, "blob_sha256", sha256) if isinstance(sha256, str) else []
    if not held:
        return Unplaceable("the Hub no longer holds the file")
    attachment = next((each for each in held if media.shown_type(each) is not None), held[0])
    shown = media.shown_type(attachment)
    if locator.get("kind") == "media_time" and shown in media.TIMED:
        return Playable(attachment["id"], _seconds(locator["start_ms"]), _seconds(locator["end_ms"]))
    if locator.get("kind") == "image_region" and shown in media.STILL:
        return Picture(attachment["id"])
    return FileOnly(attachment["id"], locator_text(dict(locator)))


def _ms(milliseconds: int) -> str:
    seconds = milliseconds // 1000
    return f"{seconds // 3600:02d}:{seconds // 60 % 60:02d}:{seconds % 60:02d}"


def locator_text(locator: dict) -> str:
    """Where a Locator points, as a person reads it (#9 decision 10). Not escaped."""
    match locator.get("kind"):
        case "pdf_page" | handwriting.ANNOTATION:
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


def link(snap: Snapshot, attachment: dict) -> str:
    """The Attachment's name, linked to its original. Escaped."""
    return link_as(attachment, shown_name(snap, attachment))


def link_as(attachment: dict, said: str) -> str:
    """said, linked to the Attachment's original. Escaped."""
    return f'<a href="/attachments/{escape(attachment["id"])}/original">{escape(said)}</a>'


def originals(snap: Snapshot, anchor: str | None) -> str:
    """Links to the files an anchor is: the Attachments of a Blob or of a Capture."""
    kind, _, identifier = (anchor or "").partition(":")
    if kind not in ("blob", "capture"):
        return ""
    attachments = attachments_opening(snap, identifier) if kind == "blob" else _attachments(snap, "capture_id", identifier)
    if not attachments:
        return " <small>(the Hub no longer holds the file)</small>"
    return " " + ", ".join(link(snap, attachment) for attachment in attachments)


def player(placed: Placement) -> str:
    """The span played, or the picture shown, behind a <details> so a page of many loads none until it is opened."""
    match placed:
        case Playable():
            source = f"/attachments/{escape(placed.attachment_id)}/media{placed.fragment}"
            return f'<details><summary>Play</summary><audio controls preload="none" src="{source}"></audio></details>'
        case Picture():
            return f'<details><summary>Show</summary><img src="/attachments/{escape(placed.attachment_id)}/media" alt="the photo"></details>'
        case Handwriting(layer=layer):
            address = f"/handwriting/{quote(placed.pdf, safe='')}/pages/{placed.page}" + (f"?layer={quote(layer, safe='')}" if layer is not None else "")
            changed = "" if layer is not None else " <small>(그 뒤에 지웠거나 고쳐 쓴 필기입니다)</small>"
            return f' <a href="{escape(address)}">필기 보기</a>{changed}'
        case _:
            return ""


def _files(snap: Snapshot, locator: dict, placed: Placement) -> str:
    """The original the place is in: on a recording, its segment; on a Blob, each file that holds it."""
    if "capture" not in locator:
        return originals(snap, anchor(locator))
    match placed:
        case Unplaceable(reason=reason):
            return f"{originals(snap, anchor(locator))} <small>({escape(reason)})</small>"
        case Playable() | FileOnly():
            attachment = store.get(snap, EntityRef(Entity.ATTACHMENT, placed.attachment_id))
            return f" {link(snap, attachment)}" if attachment else ""
        case _:
            return ""


def html(snap: Snapshot, locators: Sequence[dict], quotes: Mapping[str, list[Quote]] | None = None) -> str:
    """Each Locator as a person reads it, with the file it is in, played or shown where it can be, and the text of the
    blocks quotes has for it, one that was cut saying so under it."""
    if not locators:
        return "<p><small>No evidence.</small></p>"
    lines = []
    for locator in locators:
        placed = place(snap, locator)
        quoted = "".join(f"<blockquote>{escape(each.text)}</blockquote>" + (f'<small class="fact">{answers.CUT_SOURCE}</small>' if each.cut else "")
                         for each in (quotes or {}).get(said(locator), ()))
        lines.append(f"<li>{escape(locator_text(locator))}{_files(snap, locator, placed)}{player(placed)}{quoted}</li>")
    return f'<ul class="evidence">{"".join(lines)}</ul>'


def said(locator: object) -> str:
    """A Locator as the key of its quotes."""
    return canonical_json(locator).decode("utf-8")


def _on_blob(snap: Snapshot, locator: dict) -> dict | None:
    """The Locator as a place on a Blob: itself, or a place on a recording as the span of the segment it falls in."""
    if "blob" in locator:
        return locator
    if "capture" not in locator or locator.get("kind") != "media_time":
        return None
    span = _on_segment(snap, locator)
    if isinstance(span, Unplaceable):
        return None
    return {"v": 1, "kind": "media_time", "blob": span.attachment["blob_sha256"], "start_ms": span.start_ms, "end_ms": span.end_ms}


def _spans_meet(start: int, end: int, other_start: int, other_end: int) -> bool:
    """Two spans share time: a point meets a span it is in, two spans meet when they overlap more than at an end."""
    if start < end and other_start < other_end:
        return max(start, other_start) < min(end, other_end)
    return max(start, other_start) <= min(end, other_end)


def _boxes_meet(box: Sequence[float], other: Sequence[float]) -> bool:
    x, y, w, h = box
    ox, oy, ow, oh = other
    return x < ox + ow and ox < x + w and y < oy + oh and oy < y + h


def _names(ref: Mapping, place: Mapping) -> bool:
    """Whether an extraction's or page reading's ref is the very place (decision 7), or names the strokes it does."""
    if ref.get("kind") == place.get("kind") == handwriting.ANNOTATION:
        return (ref["strokes"], ref.get("box")) == (place["strokes"], place.get("box"))
    return said(ref) == said(place)


def _read_as(on_blob: Mapping) -> str:
    """The subject what was read at the place is about: its Blob, or the strokes."""
    return f"blob:{on_blob['strokes' if on_blob.get('kind') == handwriting.ANNOTATION else 'blob']}"


def _meets(ref: Mapping, place: Mapping) -> bool:
    """Whether a transcript's or photo description's ref meets the place (decision 22)."""
    if ref.get("blob") != place.get("blob") or ref.get("kind") != place.get("kind"):
        return False
    match place["kind"]:
        case "media_time":
            return _spans_meet(ref["start_ms"], ref["end_ms"], place["start_ms"], place["end_ms"])
        case "image_region":
            return _boxes_meet(ref.get("box", WHOLE), place.get("box", WHOLE))
        case _:
            return said(ref) == said(place)


@dataclass(frozen=True)
class Quote:
    text: str
    cut: bool = False
    """The model that read it did not finish: its end is missing (answers.cut_blocks)."""


async def quotes(core: Core, locators: Sequence[dict]) -> dict[str, list[Quote]]:
    """For each Locator, the text of each block of its file's current extraction, page reading, transcript or photo description
    resting on a place that meets it (#10 decision 7, #8 decision 22); a Locator no block meets has none, and the page
    shows where it points and the file."""
    def found(snap: Snapshot) -> tuple[list[tuple[str, dict]], list[tuple[str, str]]]:
        places = [(said(locator), on_blob) for locator in locators if (on_blob := _on_blob(snap, locator)) is not None]
        subjects = sorted({_read_as(on_blob) for _, on_blob in places if isinstance(on_blob.get("blob"), str)})
        bodies = [(artifact_type, made["content_blob"]) for artifact_type in QUOTED_TYPES
                  for made in artifacts.current_of(snap, subjects, artifact_type).values()]
        return places, bodies

    places, bodies = await core.db.read(found)
    quoted: dict[str, list[Quote]] = {}
    for artifact_type, content in bodies:
        rests = _meets if artifact_type in MET else _names
        try:
            body = json.loads(await asyncio.to_thread(core.blobs.path_of(content).read_bytes))
        except (OSError, ValueError):
            continue
        cut = answers.cut_blocks(body)
        for block in body.get("blocks", []):
            if not isinstance(block.get("text"), str):
                continue
            met = {key for key, on_blob in places for ref in block.get("refs", []) if isinstance(ref, Mapping) and rests(ref, on_blob)}
            for key in sorted(met):
                quoted.setdefault(key, []).append(Quote(block["text"], block.get("id") in cut))
    return quoted
