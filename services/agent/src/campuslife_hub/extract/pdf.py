"""The pdf extractor (#6 decisions 1 and 4) and the one way into a PDF: pypdfium2, imported here and nowhere else.

open_pdf opens a file and Pdf.pages reads its pages, and they hold for every reader of a PDF (#8 renders pages for OCR
through this module) what a page is: pages are numbered from 1 in the order of the page tree, as PDFium counts them,
whatever labels the file prints, and a page's text is what PDFium's text page holds, lines ended by a line feed. What
PDFium reports (PdfiumError) becomes an outcome here: a file that asks for a password to open is password_required,
one encrypted in a way PDFium does not support unsupported, and anything else that cannot be opened, or a page that
cannot be loaded, corrupt. Anything else raised goes on: a MemoryError of pypdfium2's Python side, so the child exits
with EXIT_MEMORY, and a mistake of the reader's own, which the Hub takes for a crash. PDFium itself does not raise
when an allocation fails past mem_bytes; it aborts the child. On Windows, where the Hub runs, the Job Object reports
the breach and the job fails unsafe_input; under POSIX RLIMIT_AS the child dies by a signal the Hub cannot tell from
a crash, so the job is tried once more and fails without an outcome (accepted, D29). A file encrypted with an empty user
password, or that carries permission flags alone, opens as in every viewer (decision 4). No form environment is
started, so no JavaScript runs and no XFA form loads, and PDFium fetches nothing outside the file (decision 8).

The extractor makes each page one page block citing its pdf_page, the page's text cut into several blocks of the
same page only past max_block_text_chars, so blocks and pages stay in order and one to one (the PR1 review). A page
without a text layer, no text object even inside a form XObject, is a block without text and warns no_text_layer; a
page whose text objects show no character PDFium counts keeps its block with the text "". Tables and images are not
extracted (decision 4). Reading stops, partial, at max_blocks or max_text_chars as Outline says: there is no page
bound of its own, since every page is at least one block.
"""

from __future__ import annotations

from collections.abc import Iterator, Mapping, Sequence
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path

import pypdfium2

from .document import REPLACED_CHARACTERS, Outline
from .extracted import Extracted
from .limits import Limits
from .protocol import Refused, Status

VERSION = "1"
LIMITS = Limits()
"""The default bounds, kept as they are, with no page bound of its own: max_blocks stops a long file first. Measured
(local, Linux, CPython 3.12, pypdfium2 5.15.2, 2026-11-30, the real child on synthetic PDFs, 5 runs each: median,
range in brackets; peak resident set and peak address space read from the child's /proc status at its exit): 500
pages of 40 lines of Korean text, an image on every fifth, a 1.9 MiB file, in 0.23 s [0.22-0.23], 34 MiB resident and
46 MiB of address space; 5,000 such pages in 1.85 s [1.83-1.90], 108 MiB and 122 MiB, most of it the 21 MiB it
prints; a page tree of 1,000,000 blank pages stopped at max_blocks in 0.28 s [0.28-0.31], 38 MiB and 51 MiB. The
smallest RLIMIT_AS under which the child read the 500 pages was 47 MiB (8 MiB steps, 1 run), so POSIX mem_bytes holds
PDFium with room. At about 0.4 ms a page, max_blocks pages take some 8 s, inside timeout_s. A page with no text but
many objects (text drawn as outlines, a dense chart) costs more, since telling it has no text layer visits every
object, about 1.35 us each: 10 pages of 100,000 paths took 1.74 s [1.73-1.78] (in process, 5 runs), 0.39 s of it
loading the pages, so text-less pages of some 90 million objects together reach timeout_s and end unsafe_input.
Walking the objects through pypdfium2.raw was about 3 times faster (1 run) but as linear, so the helper stays. Real
files: #60."""
NO_TEXT_LAYER = "no_text_layer"
"""A page without a text object, left to OCR (#8)."""
REFUSALS = {
    pypdfium2.raw.FPDF_ERR_PASSWORD: (Status.PASSWORD_REQUIRED, "it asks for a password to open"),
    pypdfium2.raw.FPDF_ERR_SECURITY: (Status.UNSUPPORTED, "its encryption is not one PDFium supports"),
}
"""PDFium's error codes that end the job as other than corrupt."""


@contextmanager
def _refused_on_error(doing: str) -> Iterator[None]:
    try:
        yield
    except pypdfium2.PdfiumError as error:
        status, reason = REFUSALS.get(error.err_code, (Status.CORRUPT, "it is damaged"))
        raise Refused(status, f"the PDF cannot be read ({doing}): {reason}: {type(error).__name__}: {error}") from None


@dataclass(frozen=True)
class Page:
    number: int
    """From 1, in the order of the page tree."""
    text: str | None
    """None without a text layer; "" for a text layer without a character."""
    replaced: bool = False
    """Code units that were not Unicode text were replaced with U+FFFD."""


def _page_text(page: pypdfium2.PdfPage) -> tuple[str | None, bool]:
    textpage = page.get_textpage()
    try:
        if textpage.count_chars() == 0:
            has_layer = next(page.get_objects(filter=[pypdfium2.raw.FPDF_PAGEOBJ_TEXT]), None) is not None
            return ("" if has_layer else None), False
        try:
            text, replaced = textpage.get_text_range(errors="strict"), False
        except UnicodeDecodeError:
            text, replaced = textpage.get_text_range(errors="replace"), True
        return text.replace("\r\n", "\n"), replaced
    finally:
        textpage.close()


class Pdf:
    def __init__(self, document: pypdfium2.PdfDocument):
        self._document = document

    @property
    def page_count(self) -> int:
        return len(self._document)

    def sizes(self) -> Iterator[tuple[float, float]]:
        """The width and height each page is shown at, in points, its CropBox and /Rotate applied."""
        for number in range(1, self.page_count + 1):
            with _refused_on_error(f"measuring page {number}"):
                yield self._document.get_page_size(number - 1)

    def pages(self) -> Iterator[Page]:
        for number in range(1, self.page_count + 1):
            with _refused_on_error(f"reading page {number}"):
                page = self._document[number - 1]
                try:
                    text, replaced = _page_text(page)
                finally:
                    page.close()
            yield Page(number, text, replaced)

    def gray(self, number: int, dpi: float, max_side: int) -> tuple[int, int, int, bytes]:
        """Page number drawn in grayscale at dpi, smaller when its longer side would pass max_side pixels: its width,
        height, stride and pixels. No form is drawn (no form environment is started). A page past the last one (PDFium
        fails to load it, from 1 down to 0 and below too), or one with no area, is corrupt."""
        return self._drawn(number, dpi, max_side, (), grayscale=True)

    def color(self, number: int, dpi: float, max_side: int, over: Sequence[Pdf]) -> tuple[int, int, int, bytes]:
        """As gray, in RGB, with the first page of each of over drawn on it, the last on top, at the size of this page."""
        return self._drawn(number, dpi, max_side, over, rev_byteorder=True)

    def _drawn(self, number: int, dpi: float, max_side: int, over: Sequence[Pdf], **how: bool) -> tuple[int, int, int, bytes]:
        with _refused_on_error(f"drawing page {number}"):
            page = self._document[number - 1]
            try:
                width, height = page.get_size()
                if not width > 0 or not height > 0:
                    raise Refused(Status.CORRUPT, f"page {number} has no area ({width} by {height} points)")
                bitmap = page.render(scale=min(dpi / 72, max_side / max(width, height)), may_draw_forms=False, **how)
                try:
                    for each in over:
                        each._draw_first_on(bitmap)
                    return bitmap.width, bitmap.height, bitmap.stride, bytes(bitmap.buffer)
                finally:
                    bitmap.close()
            finally:
                page.close()

    def _draw_first_on(self, bitmap: pypdfium2.PdfBitmap) -> None:
        page = self._document[0]
        try:
            pypdfium2.raw.FPDF_RenderPageBitmap(bitmap, page, 0, 0, bitmap.width, bitmap.height, 0, pypdfium2.raw.FPDF_REVERSE_BYTE_ORDER)
        finally:
            page.close()


@contextmanager
def open_pdf(path: Path) -> Iterator[Pdf]:
    with _refused_on_error("opening it"):
        document = pypdfium2.PdfDocument(str(path))
    try:
        yield Pdf(document)
    finally:
        document.close()


def locator(number: int) -> dict:
    return {"kind": "pdf_page", "page": number}


def extract(path: Path, params: Mapping[str, object], limits: Limits) -> Extracted:
    outline = Outline(limits)
    with open_pdf(path) as document:
        for page in document.pages():
            before = len(outline.result.blocks)
            going_on = outline.block("page", page.text, ref=locator(page.number))
            if len(outline.result.blocks) > before:
                _warn_of(page, outline.result)
            if not going_on:
                break
    return outline.result


def _warn_of(page: Page, result: Extracted) -> None:
    if page.text is None:
        result.warn(NO_TEXT_LAYER)
    if page.replaced:
        result.warn(REPLACED_CHARACTERS)
