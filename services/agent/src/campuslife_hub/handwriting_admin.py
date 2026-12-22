"""The local UI's handwriting pages (#17): the admin listener only.

GET /handwriting/{pdf}/pages/{number} shows a page of a PDF anyone wrote on, with the overlays of its drawn layers over it,
so what an iPad wrote is seen while it is off. Siblings are drawn over each other like any layers, the page says that they
are in conflict, and ?layer= shows one alone; an app settles it (layer.resolve). The Captures page leads here.

GET /handwriting lists the PDFs that nothing else in the local UI or an app leads to (decision 14). After a restore from before a PDF's Capture, the app that wrote on it brings the PDF back for its layer.save, and no
Capture. Every other page starts from Captures, so these are listed, each to download, to see what it is, and to
purge with the handwriting on it. Adding the PDF again takes it off the list. It lists too the older of two renditions
of a document that both have ink, as the apps open the newer.
"""

from __future__ import annotations

from dataclasses import dataclass
from html import escape
from typing import TYPE_CHECKING, Annotated

from fastapi import APIRouter, Request
from fastapi import Path as InPath
from fastapi.responses import FileResponse, Response

from . import handwriting, overlays, page_views
from .admin_page import page
from .db import Snapshot
from .item_form import in_display_zone
from .jobs import UNFINISHED
from .page_views import Layer, NoPicture, Picture, Written

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()
ERROR_CHARS = 300
"""The end of an error a page shows is on the jobs page."""


def _admin(request: Request) -> Admin:
    return request.app.state.admin


async def notice(admin: Admin) -> str:
    """The Captures page's lines that lead here, or nothing while there is no such PDF."""
    left, hidden = await admin.core.db.read(lambda snap: (handwriting.unkept_pdfs(snap), handwriting.hidden_pdfs(snap)))
    said = [f"Capture 없이 필기만 남은 PDF {len(left)}개"] if left else []
    said += [f"필기가 있지만 문서에서 열리지 않는 렌디션 {len(hidden)}개"] if hidden else []
    return f'<p class="fact">{", ".join(said)}가 있습니다. <a href="/handwriting">보기</a></p>' if said else ""


def link(written: Written | None) -> str:
    """The Captures page's way to the handwriting on a file, or nothing. Escaped."""
    return "" if written is None else f' <small><a href="{_address(written.pdf, written.pages[0])}">필기 {len(written.pages)}쪽</a></small>'


def _address(pdf: str, number: int, layer: str | None = None) -> str:
    return f"/handwriting/{escape(pdf)}/pages/{number}" + ("" if layer is None else f"?layer={escape(layer)}")


def _table(listed: list[handwriting.Written]) -> str:
    rows = "".join(
        f'<tr><td><a href="/handwriting/{escape(each.pdf)}/original">{escape(each.pdf[:12])}.pdf</a></td>'
        f'<td><a href="{_address(each.pdf, each.first_page)}">필기 {each.pages}쪽</a></td>'
        f'<td>{escape(in_display_zone(each.last_saved_at))}</td><td><a href="/blobs/{escape(each.pdf)}/purge">purge</a></td></tr>'
        for each in listed
    )
    return f"<table><tr><th>PDF</th><th>Handwriting</th><th>Last saved</th><th></th></tr>{rows}</table>"


@router.get("/handwriting")
async def handwriting_page(request: Request) -> Response:
    left, hidden = await _admin(request).core.db.read(
        lambda snap: [handwriting.summaries(snap, pdfs) for pdfs in (handwriting.unkept_pdfs(snap), handwriting.hidden_pdfs(snap))]
    )
    without_capture = (
        "<h2>Handwriting without a Capture</h2>"
        "<p>An app brought these PDFs back with its handwriting after a restore; the backup was from before their Captures. "
        "No provider gets them. Import the PDF again to have it among the Captures with its handwriting, or purge it.</p>"
        f"{_table(left)}" if left else ""
    )
    not_opened = (
        "<h2>Handwriting its document does not open</h2>"
        "<p>Two PDFs the Hub made of one document have handwriting, and the apps open the newer. These are the older ones. "
        "Once every stroke on the newer is erased, the apps open the older again.</p>"
        f"{_table(hidden)}" if hidden else ""
    )
    return page("Handwriting to look after", without_capture + not_opened or "<p>None: every PDF with handwriting on it opens from a Capture.</p>")


@router.get("/handwriting/{blob}/original")
async def original(request: Request, blob: str) -> Response:
    from .admin import ORIGINAL_HEADERS

    core = _admin(request).core
    listed = await core.db.read(lambda snap: handwriting.unkept_pdfs(snap) | handwriting.hidden_pdfs(snap))
    path = core.blobs.path_of(blob) if blob in listed else None
    if path is None or not path.is_file():
        return page("Not found", "<p>No such PDF is listed under Handwriting.</p>", status=404)
    return FileResponse(path, media_type="application/octet-stream", filename=f"{blob[:12]}.pdf", headers=ORIGINAL_HEADERS)


@dataclass(frozen=True)
class _Shown:
    """What a page of handwriting shows."""

    name: str
    layers: list[Layer]
    """Every drawn layer of the page."""
    alone: str | None
    """The one layer asked for."""
    overlays: dict[str, overlays.Overlay]
    pages: list[int]
    """The pages of the PDF with ink."""

    @property
    def over(self) -> list[Layer]:
        """The layers whose ink the picture holds."""
        return [layer for layer in self.layers if self.alone in (None, layer.id) and layer.has_ink and self.overlays[layer.strokes].pdf]


async def _shown(admin: Admin, pdf: str, number: int, alone: str | None) -> tuple[_Shown, Picture | NoPicture] | None:
    """The page and its picture; None for a PDF without handwriting, or a layer not drawn on the page."""
    def read(snap: Snapshot) -> _Shown | None:
        layers = page_views.layers_of(snap, pdf, number)
        if not page_views.is_written_on(snap, pdf) or alone is not None and alone not in {layer.id for layer in layers}:
            return None
        inked = overlays.of_strokes(snap, [layer.strokes for layer in layers if layer.has_ink])
        return _Shown(page_views.name_of(snap, pdf), layers, alone, inked, page_views.pages_with_ink(snap, pdf))

    views = admin.core.page_views
    forgotten = views.forgotten
    shown = await admin.core.db.read(read)
    if shown is None:
        return None
    return shown, await views.picture(pdf, number, [shown.overlays[layer.strokes].pdf for layer in shown.over], forgotten=forgotten)


def _drawing_of(admin: Admin, layer: Layer, overlay: overlays.Overlay | None) -> str:
    """What to say of a layer whose ink is not in the picture, or nothing. Escaped."""
    if overlay is None:
        return " · everything on it was erased"
    if overlay.pdf is not None:
        return ""
    if overlay.job is None or overlay.job.state in UNFINISHED:
        return ' · <span class="fact">the Hub has yet to draw it; load the page again in a moment</span>'
    reason = admin.redactor.redact(overlay.job.error or overlay.job.state)[:ERROR_CHARS]
    return f' · <span class="fact">the Hub could not draw it: {escape(reason)}</span> <a href="/jobs">Jobs</a>'


def _layers_html(admin: Admin, pdf: str, number: int, shown: _Shown) -> str:
    if not shown.layers:
        return "<p>No handwriting on this page.</p>"
    named = {layer.id: layer.device for layer in shown.layers}
    rows = []
    for layer in shown.layers:
        said = f"{escape(layer.device)}, saved {escape(in_display_zone(layer.saved_at))}"
        if layer.conflict_of is not None:
            said += f" · in conflict with the handwriting of {escape(named.get(layer.conflict_of, 'another Device'))}"
        said += _drawing_of(admin, layer, shown.overlays.get(layer.strokes) if layer.has_ink else None)
        if shown.alone == layer.id:
            said += " · <strong>shown alone</strong>"
        elif len(shown.layers) > 1:
            said += f' · <a href="{_address(pdf, number, layer.id)}" aria-label="Show only the handwriting of {escape(layer.device)} saved {escape(in_display_zone(layer.saved_at))}">Show only this</a>'
        rows.append(f"<li>{said}</li>")
    every = f'<p><a href="{_address(pdf, number)}">Show all handwriting of this page</a></p>' if shown.alone is not None else ""
    return f"<h2>Handwriting on this page</h2><ul>{''.join(rows)}</ul>{every}"


def _conflict_html(shown: _Shown) -> str:
    siblings = sum(layer.conflict_of is not None for layer in shown.layers)
    if not siblings:
        return ""
    drawn = "Only one of them is drawn here." if shown.alone is not None else "All of it is drawn here, one over the other."
    return (
        f'<p class="warning">필기 충돌 {siblings}개: this page was written on in two places at once, and the Hub kept both. {drawn} '
        "Nothing is lost; which to keep is chosen in the app on the iPad.</p>"
    )


def _pages_html(pdf: str, number: int, count: int | None, inked: list[int]) -> str:
    steps = [f'<a rel="prev" href="{_address(pdf, number - 1)}">Previous page</a>'] if number > 1 else []
    steps.append(f"Page {number}" + (f" of {count}" if count is not None else ""))
    steps += [f'<a rel="next" href="{_address(pdf, number + 1)}">Next page</a>'] if count is not None and number < count else []
    others = " ".join(
        f'<strong aria-current="page">{each}</strong>' if each == number else f'<a href="{_address(pdf, each)}" aria-label="Page {each}, with handwriting">{each}</a>'
        for each in inked
    )
    return f'<div role="navigation" aria-label="Pages"><p>{" · ".join(steps)}</p>' + (f"<p>Pages with handwriting: {others}</p>" if inked else "") + "</div>"


NOT_WRITTEN_ON = "<p>No handwriting of this page is drawn here: the PDF has none, or the layer was settled or adopted since.</p>"
type PageNumber = Annotated[int, InPath(ge=1, le=2**63 - 1)]


@router.get("/handwriting/{pdf}/pages/{number}")
async def written_page(request: Request, pdf: str, number: PageNumber, layer: str | None = None) -> Response:
    admin = _admin(request)
    found = await _shown(admin, pdf, number, layer)
    if found is None:
        return page("Not found", NOT_WRITTEN_ON, status=404)
    shown, picture = found
    if isinstance(picture, Picture):
        whose = ", ".join(dict.fromkeys(each.device for each in shown.over))
        text = f"Page {number} of {shown.name}" + (f" with the handwriting of {whose}" if whose else ", no handwriting drawn")
        source = f"/handwriting/{escape(pdf)}/pages/{number}/image" + ("" if layer is None else f"?layer={escape(layer)}")
        image = f'<img class="page" src="{source}" alt="{escape(text)}">'
    else:
        reason = admin.redactor.redact(picture.reason)[:ERROR_CHARS]
        image = f'<p class="warning">The page could not be drawn: {escape(reason)}</p>'
    count = picture.page_count if isinstance(picture, Picture) else None
    body = _pages_html(pdf, number, count, shown.pages) + _conflict_html(shown) + image + _layers_html(admin, pdf, number, shown)
    return page(f"Handwriting on {shown.name}, page {number}", body)


@router.get("/handwriting/{pdf}/pages/{number}/image")
async def written_page_image(request: Request, pdf: str, number: PageNumber, layer: str | None = None) -> Response:
    found = await _shown(_admin(request), pdf, number, layer)
    if found is None or isinstance(found[1], NoPicture):
        return page("Not found", NOT_WRITTEN_ON, status=404)
    return Response(found[1].png, media_type="image/png")
