"""The local UI's handwriting pages (#17): the admin listener only.

GET /handwriting/{pdf}/pages/{number} shows a page of a PDF anyone wrote on, with the overlays of its drawn layers over it,
so what an iPad wrote is seen while it is off. Siblings are drawn over each other like any layers, the page says that they
are in conflict, and ?layer= shows one alone; an app settles it (layer.resolve). Ink whose overlay failed, waits to be tried
again, was cancelled or is lost is left out, named, and asked for again with its button, as is a page that broke a limit.

GET /handwriting lists every PDF with ink, the last saved on first, however many Captures came after; the Captures page
leads to those of its files too. Above the list stand the PDFs to look after (decision 14). After a restore from before a
PDF's Capture, the app that wrote on it brings the PDF back for its layer.save, and no Capture: each of these is there to
download, to see what it is, and to purge with the handwriting on it. Adding the PDF again takes it out of the group. So is
the older of two renditions of a document that both have ink, as the apps open the newer.

It also says how much of the handwriting no model has read, what reading it would send, and an estimate of the cost. POST
/handwriting/read queues that and approves it, when it is still what the page showed; otherwise it sends nothing and shows
what there is now (ink_ocr).
"""

from __future__ import annotations

from collections.abc import Iterable, Mapping
from dataclasses import dataclass, replace
from html import escape
from typing import TYPE_CHECKING, Annotated
from urllib.parse import quote

from fastapi import APIRouter, Request
from fastapi import Path as InPath
from fastapi.responses import FileResponse, RedirectResponse, Response

from . import handwriting, ink_ocr, overlays, page_views
from .admin_page import page
from .db import Snapshot
from .item_form import hidden, in_display_zone
from .jobs import UNFINISHED, JobState
from .page_views import Layer, NoPicture, Picture, Written
from .providers.sent import Sent, of_groups
from .review_admin import refused

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()
ERROR_CHARS = 300
DRAW_AGAIN = "<button>다시 그리기</button></form>"


def _admin(request: Request) -> Admin:
    return request.app.state.admin


async def notice(admin: Admin) -> str:
    """The Captures page's lines that lead here, or nothing while there is no such PDF."""
    left, unopened = await admin.core.db.read(lambda snap: (handwriting.unkept_pdfs(snap), handwriting.hidden_pdfs(snap)))
    said = [f"Capture 없이 필기만 남은 PDF {len(left)}개"] if left else []
    said += [f"필기가 있지만 문서에서 열리지 않는 렌디션 {len(unopened)}개"] if unopened else []
    return f'<p class="fact">{", ".join(said)}가 있습니다. <a href="/handwriting">보기</a></p>' if said else ""


def link(written: Written | None, sent: Mapping[str, Sent]) -> str:
    """The Captures page's way to the handwriting on a file, with how often it went out, or nothing. Escaped."""
    return "" if written is None else _pages_link(written.pdf, written.pages[0], len(written.pages), sent, small=True)


def _pages_link(pdf: str, first: int, pages: int, sent: Mapping[str, Sent], *, small: bool = False) -> str:
    from .admin import sent_times

    shown = f'<a href="{_address(pdf, first)}">필기 {pages}쪽</a>{sent_times(sent.get(pdf))}'
    return f" <small>{shown}</small>" if small else shown


def pages_of(snap: Snapshot, strokes: Iterable[str]) -> dict[str, str]:
    """Where each strokes Blob is drawn now, a link for each page; one drawn nowhere is left out. Escaped."""
    places = handwriting.drawn_at(snap, strokes)
    names = page_views.names_of(snap, {place.page.target_blob_sha256 for each in places.values() for place in each})
    return {
        held: ", ".join(_page_link(page, names) for page in dict.fromkeys(place.page for place in each))
        for held, each in places.items()
    }


def _page_link(page: handwriting.Page, names: Mapping[str, str]) -> str:
    return f'<a href="{_address(page.target_blob_sha256, page.number)}">{escape(names[page.target_blob_sha256])} p.{page.number}</a>'


def _url(pdf: str, number: int, layer: str | None = None) -> str:
    return f"/handwriting/{quote(pdf, safe='')}/pages/{number}" + ("" if layer is None else f"?layer={quote(layer, safe='')}")


def _address(pdf: str, number: int, layer: str | None = None) -> str:
    """The page's address in HTML."""
    return escape(_url(pdf, number, layer))


def _table(listed: list[handwriting.Written], names: Mapping[str, str], sent: Mapping[str, Sent]) -> str:
    rows = "".join(
        f'<tr><td><a href="/handwriting/{escape(each.pdf)}/original">{escape(names[each.pdf])}</a></td>'
        f'<td>{_pages_link(each.pdf, each.first_page, each.pages, sent)}</td>'
        f'<td>{escape(in_display_zone(each.last_saved_at))}</td><td><a href="/blobs/{escape(each.pdf)}/purge">purge</a></td></tr>'
        for each in listed
    )
    return f"<table><tr><th>PDF</th><th>Handwriting</th><th>Last saved</th><th></th></tr>{rows}</table>"


def _to_look_after(left: list[handwriting.Written], unopened: list[handwriting.Written], names: Mapping[str, str], sent: Mapping[str, Sent]) -> str:
    without_capture = (
        "<h2>Handwriting without a Capture</h2>"
        "<p>An app brought these PDFs back with its handwriting after a restore; the backup was from before their Captures. "
        "No provider gets them. Import the PDF again to have it among the Captures with its handwriting, or purge it.</p>"
        f"{_table(left, names, sent)}" if left else ""
    )
    not_opened = (
        "<h2>Handwriting its document does not open</h2>"
        "<p>Two PDFs the Hub made of one document have handwriting, and the apps open the newer. These are the older ones. "
        "Once every stroke on the newer is erased, the apps open the older again.</p>"
        f"{_table(unopened, names, sent)}" if unopened else ""
    )
    return without_capture + not_opened


NOT_READ_ROWS = 10
_OLD_EDITION = (" 이 가운데 이월을 받은 PDF가 있습니다. 이월된 필기는 옛 판의 정책도 따릅니다. 그 PDF에 새로 쓴 필기도 같고, 옛 판을 지웠으면 지울 때의 정책을 따릅니다.")
_SET_UP = ("<p>Hub의 provider 설정에서 see에 쓸 provider를 정하세요. 이 컴퓨터 밖의 provider면 "
           "<code>campuslife-hub provider-key set &lt;provider&gt;</code>로 키도 넣어야 합니다.</p>")

_READS = {
    ink_ocr.Which.UNREAD: ("읽지 않은 필기 {}쪽 읽기", "모델이 읽은 글은 검색과 질문에 쓰입니다."),
    ink_ocr.Which.AGAIN: ("읽지 못한 필기 {}쪽 다시 읽기", "전에 보냈지만 글을 받지 못한 필기입니다. 다시 보내면 비용이 또 듭니다. "
                           "글자 없이 그림만 그린 필기는 다시 보내도 글이 없습니다."),
}


def _offer_html(offer: ink_ocr.Offer) -> str:
    button, why = _READS[offer.which]
    total, pictures = offer.total, len(offer.sends)
    if total.local:
        cost, spending = "없음 (이 컴퓨터에서 읽습니다)", ""
    else:
        cost = f"추정 {escape(str(total.cost_usd))} USD. 실제 청구는 이보다 많을 수 있습니다" if total.cost_usd is not None else "가격을 모릅니다"
        budget = "정하지 않음" if total.monthly_budget_usd is None else f"{escape(str(total.monthly_budget_usd))} USD"
        spending = f"<tr><th>이번 달에 쓴 금액</th><td>{escape(str(total.month_spent_usd))} USD</td></tr><tr><th>한 달 예산</th><td>{budget}</td></tr>"
    over = '<p class="warning">한 달 예산이나 작업 하나의 한도를 넘습니다. 누르면 그것도 승인합니다.</p>' if offer.passes_budget else ""
    sent = '<p class="warning">복원 전에 이미 보냈을 수 있는 필기가 있습니다. 보냈다면 비용이 또 듭니다.</p>' if offer.maybe_sent else ""
    return (
        f"<p>{why}</p><table><tr><th>보내는 것</th><td>필기만 그린 그림 {pictures}장, 한 장에 한 번씩</td></tr>"
        f"<tr><th>Provider</th><td>{escape(offer.route.provider)}</td></tr><tr><th>Model</th><td>{escape(offer.route.model)}</td></tr>"
        f"<tr><th>비용</th><td>{cost}</td></tr>{spending}</table>{over}{sent}"
        f'<form method="post" action="/handwriting/read">{hidden("which", offer.which.value)}{hidden("stamp", offer.stamp)}'
        f"<button>{button.format(offer.pages)}</button></form>"
    )


def _reading_html(admin: Admin, reading: ink_ocr.Reading, names: Mapping[str, str]) -> str:
    """What of the handwriting no model has read, or nothing when there is nothing to say; names has those of its PDFs.
    Escaped."""
    said = [_offer_html(reading.offers[which]) for which in ink_ocr.Which if which in reading.offers]
    if said:
        said.append("<p><small>필기한 쪽의 내용은 보내지 않습니다. 형광펜으로 쓴 것은 읽지 않고, 형광펜뿐인 쪽은 보내지 않습니다. "
                    "보낼 차례가 왔을 때 지웠거나 고쳐 쓴 필기도 보내지 않습니다.</small></p>")
    if reading.refused is not None:
        said.append(f'<p class="fact">읽지 않은 필기가 있지만 보낼 수 없습니다: {escape(reading.refused)}.</p>{_SET_UP}')
    if reading.waiting:
        said.append(f'<p>읽을 차례를 기다리거나 읽는 중인 필기 {reading.waiting}쪽 <small><a href="/jobs">Jobs</a></small></p>')
    if reading.held:
        said.append(f'<p class="fact">클라우드 전송이 허용되지 않아 읽지 않는 필기 {reading.held}쪽: PDF나 그 문서의 정책이 막습니다.'
                    f"{_OLD_EDITION if reading.held_carried else ''}</p>")
    if reading.off_list is not None:
        provider, pages = reading.off_list
        said.append(f'<p class="fact">{escape(provider)}가 허용 목록에 없어 읽지 않는 필기 {pages}쪽: <a href="/providers">Providers</a>에서 허용해야 읽을 수 있습니다.</p>')
    if reading.failed:
        rows = "".join(
            f'<li>{_page_link(each.page, names)} '
            f"<small>{escape(admin.redactor.redact(each.job.error or '')[:ERROR_CHARS])}</small></li>"
            for each in reading.failed[:NOT_READ_ROWS]
        )
        more = f"<p><small>그 밖에 {len(reading.failed) - NOT_READ_ROWS}개</small></p>" if len(reading.failed) > NOT_READ_ROWS else ""
        said.append(f"<h3>읽지 못한 까닭</h3><ul>{rows}</ul>{more}")
    return f"<h2>필기 읽기</h2>{''.join(said)}" if said else ""


CHANGED = ('<p class="warning">이번에 누른 것으로는 아무것도 보내지 않았습니다. 이미 눌렀거나 보여 드린 뒤에 필기나 비용, 정책, provider 설정이 달라졌으니, '
           "아래에 보이는 것을 확인해 주세요.</p>")


@router.post("/handwriting/read")
async def read_sent(request: Request) -> Response:
    admin, form = _admin(request), await request.form()
    try:
        which = ink_ocr.Which(str(form.get("which") or ""))
    except ValueError:
        return refused("Read from the Handwriting page: it shows what would be sent.")
    gateway, registry, stamp = admin.gateway, admin.runner.context.registry, str(form.get("stamp") or "")
    if gateway is None or not await admin.core.db.write(lambda tx: ink_ocr.press(tx, gateway, registry, which, stamp, now=admin.clock())):
        return await _handwriting(request, None, warning=CHANGED, status=409)
    admin.runner.wake()
    return RedirectResponse("/handwriting", status_code=303)


@router.get("/handwriting")
async def handwriting_page(request: Request, saved: str | None = None, pdf: str | None = None) -> Response:
    """The PDFs with handwriting, a page of them; saved and pdf name the last one of the page before."""
    return await _handwriting(request, None if saved is None or pdf is None else (saved, pdf))


async def _handwriting(request: Request, after: tuple[str, str] | None, *, warning: str = "", status: int = 200) -> Response:
    from .admin import PAGE_ROWS, sent_times

    admin = _admin(request)

    def read(snap: Snapshot):
        found = handwriting.with_ink(snap, PAGE_ROWS + 1, after)
        groups = [handwriting.summaries(snap, pdfs) for pdfs in (handwriting.unkept_pdfs(snap), handwriting.hidden_pdfs(snap))]
        sent = of_groups(snap, handwriting.strokes_on(snap, {each.pdf for listed in (found, *groups) for each in listed}))
        reading = ink_ocr.reading(snap, admin.gateway) if after is None else None
        unread = [] if reading is None else [each.page.target_blob_sha256 for each in reading.failed]
        return found, page_views.names_of(snap, {*(each.pdf for listed in (found, *groups) for each in listed), *unread}), *groups, reading, sent

    found, names, left, unopened, reading, sent = await admin.core.db.read(read)
    said = {each.pdf: "No Capture" for each in left} | {each.pdf: "Its document opens a newer PDF" for each in unopened}
    listed = found[:PAGE_ROWS]
    rows = "".join(
        f'<tr><td><a href="{_address(each.pdf, each.first_page)}">{escape(names[each.pdf])}</a></td><td>필기 {each.pages}쪽{sent_times(sent.get(each.pdf))}</td>'
        f"<td>{escape(in_display_zone(each.last_saved_at))}</td>"
        f"<td>{said.get(each.pdf, '')}</td></tr>"
        for each in listed
    )
    table = f"<table><tr><th>PDF</th><th>Handwriting</th><th>Last saved</th><th></th></tr>{rows}</table>" if listed else (
        "<p>No PDF has handwriting yet.</p>" if after is None else "<p>No more.</p>")
    rest = f'<p><a rel="next" href="/handwriting?saved={quote(listed[-1].last_saved_at)}&amp;pdf={listed[-1].pdf}">Saved earlier</a></p>' if len(found) > PAGE_ROWS else ""
    first = "" if reading is None else _to_look_after(left, unopened, names, sent) + _reading_html(admin, reading, names)
    return page("Handwriting", f"{warning}{first}<h2>Every PDF with handwriting</h2>{table}{rest}", status=status)


@router.get("/handwriting/{blob}/original")
async def original(request: Request, blob: str) -> Response:
    from .admin import ORIGINAL_HEADERS

    core = _admin(request).core

    def read(snap: Snapshot) -> str | None:
        return page_views.names_of(snap, [blob])[blob] if blob in handwriting.unkept_pdfs(snap) | handwriting.hidden_pdfs(snap) else None

    name = await core.db.read(read)
    path = None if name is None else core.blobs.path_of(blob)
    if path is None or not path.is_file():
        return page("Not found", "<p>No such PDF is listed under Handwriting.</p>", status=404)
    # The document's own name may be a .pptx, and this is the PDF made of it.
    saved_as = name if name.lower().endswith(".pdf") else f"{name}.pdf"
    return FileResponse(path, media_type="application/octet-stream", filename=saved_as, headers=ORIGINAL_HEADERS)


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
    forgotten: int
    """What PageViews.forgotten was before all this was read."""
    without_file: frozenset[str] = frozenset()
    """The strokes whose own file is gone, which nothing can draw."""

    @property
    def over(self) -> list[Layer]:
        """The layers whose ink the picture holds."""
        return [layer for layer in self.layers if self.alone in (None, layer.id) and layer.has_ink and self.overlays[layer.strokes].pdf]

    @property
    def drawn(self) -> list[str]:
        """The overlays of the picture."""
        return [self.overlays[layer.strokes].pdf for layer in self.over]


async def _shown(admin: Admin, pdf: str, number: int, alone: str | None) -> _Shown | None:
    """What is on the page, an overlay whose file is gone as none; None for a PDF without handwriting, or a layer not drawn
    on the page."""
    forgotten = admin.core.page_views.forgotten

    def read(snap: Snapshot) -> _Shown | None:
        layers = page_views.layers_of(snap, pdf, number)
        if not page_views.is_written_on(snap, pdf) or alone is not None and alone not in {layer.id for layer in layers}:
            return None
        inked = overlays.of_strokes(snap, [layer.strokes for layer in layers if layer.has_ink])
        return _Shown(page_views.names_of(snap, [pdf])[pdf], layers, alone, inked, page_views.pages_with_ink(snap, pdf), forgotten)

    shown = await admin.core.db.read(read)
    if shown is None:
        return None
    gone = await admin.core.blobs.without_file({*shown.overlays, *(each.pdf for each in shown.overlays.values() if each.pdf is not None)})
    there = {strokes: replace(each, pdf=None) if each.pdf in gone else each for strokes, each in shown.overlays.items()}
    return replace(shown, overlays=there, without_file=frozenset(gone & there.keys()))


async def _picture(admin: Admin, pdf: str, number: int, shown: _Shown) -> Picture | NoPicture:
    return await admin.core.page_views.picture(pdf, number, shown.drawn, forgotten=shown.forgotten)


def _drawing_of(admin: Admin, address: str, overlay: overlays.Overlay | None, without_strokes: bool) -> str:
    """What to say of a layer whose ink is not in the picture, with the button that asks for it unless its strokes' own file
    is gone (without_strokes), or nothing. Escaped."""
    if overlay is None:
        return " · everything on it was erased"
    if overlay.pdf is not None:
        return ""
    if overlay.job is None or overlay.job.state in UNFINISHED - {JobState.RETRY_WAIT}:
        return ' · <span class="fact">the Hub has yet to draw it; its turn comes after the jobs before it</span>'
    if overlay.job.state is JobState.SUCCEEDED:
        said = "the file of its drawing is missing"
    else:
        said = f"the Hub could not draw it: {escape(admin.redactor.redact(overlay.job.error or overlay.job.state)[:ERROR_CHARS])}"
        if overlay.job.state is JobState.RETRY_WAIT:
            said += f"; it tries again at {escape(in_display_zone(overlay.job.next_attempt_at))}"
    if without_strokes:
        return f' · <span class="fact">{said}; the file of the strokes is missing too, so it cannot be drawn again</span>'
    return f' · <span class="fact">{said}</span> <form method="post" action="{address}/again">{DRAW_AGAIN}'


def _layers_html(admin: Admin, pdf: str, number: int, shown: _Shown) -> str:
    if not shown.layers:
        return "<p>No handwriting on this page.</p>"
    named = {layer.id: layer.device for layer in shown.layers}
    rows = []
    for layer in shown.layers:
        said = f"{escape(layer.device)}, saved {escape(in_display_zone(layer.saved_at))}"
        if layer.conflict_of is not None:
            said += f" · in conflict with the handwriting of {escape(named.get(layer.conflict_of, 'another Device'))}"
        said += _drawing_of(admin, f"{_address(pdf, number)}/layers/{escape(layer.id)}", shown.overlays.get(layer.strokes) if layer.has_ink else None, layer.strokes in shown.without_file)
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
    shown = await _shown(admin, pdf, number, layer)
    if shown is None:
        return page("Not found", NOT_WRITTEN_ON, status=404)
    picture = await _picture(admin, pdf, number, shown)
    if isinstance(picture, Picture):
        whose = ", ".join(dict.fromkeys(each.device for each in shown.over))
        text = f"Page {number} of {shown.name}" + (f" with the handwriting of {whose}" if whose else ", no handwriting drawn")
        source = f"/handwriting/{escape(pdf)}/pages/{number}/image" + ("" if layer is None else f"?layer={escape(layer)}")
        image = f'<img class="page" src="{source}" alt="{escape(text)}">'
    else:
        reason = admin.redactor.redact(picture.reason)[:ERROR_CHARS]
        image = f'<p class="warning">The page could not be drawn: {escape(reason)}</p>'
        if picture.kept:
            image += f'<form method="post" action="{_address(pdf, number)}/again">{"" if layer is None else hidden("layer", layer)}{DRAW_AGAIN}'
    count = picture.page_count if isinstance(picture, Picture) else None
    body = _pages_html(pdf, number, count, shown.pages) + _conflict_html(shown) + image + _layers_html(admin, pdf, number, shown)
    return page(f"Handwriting on {shown.name}, page {number}", body)


@router.get("/handwriting/{pdf}/pages/{number}/image")
async def written_page_image(request: Request, pdf: str, number: PageNumber, layer: str | None = None) -> Response:
    admin = _admin(request)
    shown = await _shown(admin, pdf, number, layer)
    picture = None if shown is None else await _picture(admin, pdf, number, shown)
    if not isinstance(picture, Picture):
        return page("Not found", NOT_WRITTEN_ON, status=404)
    return Response(picture.png, media_type="image/png")


@router.post("/handwriting/{pdf}/pages/{number}/again")
async def page_again(request: Request, pdf: str, number: PageNumber) -> Response:
    """Try a page that broke a limit again."""
    admin, sent = _admin(request), (await request.form()).get("layer")
    layer = None if sent is None else str(sent)
    shown = await _shown(admin, pdf, number, layer)
    if shown is None:
        return page("Not found", NOT_WRITTEN_ON, status=404)
    admin.core.page_views.draw_again(pdf, number, shown.drawn)
    return RedirectResponse(_url(pdf, number, layer), status_code=303)


@router.post("/handwriting/{pdf}/pages/{number}/layers/{layer}/again")
async def layer_again(request: Request, pdf: str, number: PageNumber, layer: str) -> Response:
    """Have the ink of a layer drawn again, unless it is drawn already."""
    admin = _admin(request)
    shown = await _shown(admin, pdf, number, layer)
    if shown is None:
        return page("Not found", NOT_WRITTEN_ON, status=404)
    [strokes] = [each.strokes for each in shown.layers if each.id == layer]
    if strokes in shown.overlays and shown.overlays[strokes].pdf is None:
        await admin.core.db.write(lambda tx: overlays.draw_again(tx, admin.core.blobs, strokes))
        admin.runner.wake()
    return RedirectResponse(_url(pdf, number), status_code=303)
