"""PDFs with handwriting that nothing else in the local UI or an app leads to (#17 decision 14): the admin listener only.

After a restore from before a PDF's Capture, the app that wrote on it brings the PDF back for its layer.save, and no
Capture. Every other page starts from Captures, so GET /handwriting lists these, each to download, to see what it is, and to
purge with the handwriting on it. Adding the PDF again takes it off the list. It lists too the older of two renditions
of a document that both have ink, as the apps open the newer.
"""

from __future__ import annotations

from html import escape
from typing import TYPE_CHECKING

from fastapi import APIRouter, Request
from fastapi.responses import FileResponse, Response

from . import handwriting
from .admin_page import page
from .item_form import in_display_zone

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()


def _admin(request: Request) -> Admin:
    return request.app.state.admin


async def notice(admin: Admin) -> str:
    """The Captures page's lines that lead here, or nothing while there is no such PDF."""
    left, hidden = await admin.core.db.read(lambda snap: (handwriting.unkept_pdfs(snap), handwriting.hidden_pdfs(snap)))
    said = [f"Capture 없이 필기만 남은 PDF {len(left)}개"] if left else []
    said += [f"필기가 있지만 문서에서 열리지 않는 렌디션 {len(hidden)}개"] if hidden else []
    return f'<p class="fact">{", ".join(said)}가 있습니다. <a href="/handwriting">보기</a></p>' if said else ""


def _table(listed: list[handwriting.Written]) -> str:
    rows = "".join(
        f'<tr><td><a href="/handwriting/{escape(each.pdf)}/original">{escape(each.pdf[:12])}.pdf</a></td><td>필기 {each.pages}쪽</td>'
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
