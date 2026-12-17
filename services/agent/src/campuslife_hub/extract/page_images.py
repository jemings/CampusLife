"""Pages of a PDF drawn as images for a model to read (#8 decision 6), in the extractor child: the Hub never opens a
PDF itself, and a PDF that breaks PDFium breaks only this child.

render draws each page asked for (params pages, numbered from 1 as pdf.Pdf counts them) in grayscale at RENDER_DPI,
smaller when its longer side would pass MAX_SIDE_PX, and writes it as out/<page>.png (png.grayscale). The pages are
chosen by the Hub, from the pages its extraction found without a text layer; a page that is not in the file, or that
PDFium cannot draw, ends the child corrupt, as reading the file would.
"""

from __future__ import annotations

from collections.abc import Mapping
from pathlib import Path

from . import png
from .limits import Limits
from .pdf import open_pdf
from .protocol import Status

RENDER_DPI = 150
"""Not measured (측정하지 않은 값): a scanned page of print at 150 dpi keeps 10-point text legible; [사내] #138 item 9
measures what a real provider reads, and at what cost, at this resolution."""
MAX_SIDE_PX = 2000
"""Not measured (측정하지 않은 값): the longer side of a page's image, so a poster-sized page is not drawn at 150 dpi; a
vision model scales a larger image down anyway."""


def render(path: Path, params: Mapping[str, object], limits: Limits, out: Path) -> dict:
    pages = [int(number) for number in params["pages"]]
    out.mkdir(parents=True, exist_ok=True)
    with open_pdf(path) as document:
        for number in pages:
            width, height, stride, pixels = document.gray(number, RENDER_DPI, MAX_SIDE_PX)
            (out / f"{number}.png").write_bytes(png.grayscale(width, height, pixels, stride=stride))
    return {"status": Status.OK, "pages": pages}
