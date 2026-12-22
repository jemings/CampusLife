"""PDFs that only handwriting holds, in the local UI (#17 decision 14): the admin listener only.

After a restore from before a PDF's Capture, the app that wrote on it brings the PDF back for its layer.save, and no
Capture. Every other page starts from Captures, so GET /handwriting lists these, each to download, to see what it is, and to
purge with the handwriting on it. Adding the PDF again takes it off the list.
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
    """The Captures page's line that leads here, or nothing while there is no such PDF."""
    left = await admin.core.db.read(handwriting.unkept_pdfs)
    return f'<p class="fact">Capture 없이 필기만 남은 PDF {len(left)}개가 있습니다. <a href="/handwriting">보기</a></p>' if left else ""


@router.get("/handwriting")
async def handwriting_page(request: Request) -> Response:
    left = await _admin(request).core.db.read(handwriting.unkept_summaries)
    rows = "".join(
        f'<tr><td><a href="/handwriting/{escape(each.pdf)}/original">{escape(each.pdf[:12])}.pdf</a></td><td>필기 {each.pages}쪽</td>'
        f'<td>{escape(in_display_zone(each.last_saved_at))}</td><td><a href="/blobs/{escape(each.pdf)}/purge">purge</a></td></tr>'
        for each in left
    )
    return page(
        "Handwriting without a Capture",
        "<p>An app brought these PDFs back with its handwriting after a restore; the backup was from before their Captures. "
        "No provider gets them. Import the PDF again to have it among the Captures with its handwriting, or purge it.</p>"
        f"<table><tr><th>PDF</th><th>Handwriting</th><th>Last saved</th><th></th></tr>{rows}</table>"
        if rows else "<p>None: every PDF with handwriting on it is in a Capture.</p>",
    )


@router.get("/handwriting/{blob}/original")
async def original(request: Request, blob: str) -> Response:
    from .admin import ORIGINAL_HEADERS

    core = _admin(request).core
    path = core.blobs.path_of(blob) if blob in await core.db.read(handwriting.unkept_pdfs) else None
    if path is None or not path.is_file():
        return page("Not found", "<p>No such PDF is held by handwriting only.</p>", status=404)
    return FileResponse(path, media_type="application/octet-stream", filename=f"{blob[:12]}.pdf", headers=ORIGINAL_HEADERS)
