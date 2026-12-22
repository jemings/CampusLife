"""A page of a PDF with the handwriting on it, as the image the local UI shows (#17 decision 3), in the extractor child.

render draws params page of the PDF in color and over it, at its size, the first page of each PDF of params overlays, and
writes out/page.png. An overlay is a page of the size its strokes were written on (extract/overlay.py), which PDFium takes
for the page's own size, CropBox and /Rotate applied, so the ink lies where it was written.
"""

from __future__ import annotations

from collections.abc import Mapping
from contextlib import ExitStack
from pathlib import Path

from . import png
from .limits import Limits, MiB
from .pdf import open_pdf
from .protocol import Refused, Status

DPI = 150
MAX_SIDE_PX = 2000
"""An A4 page at DPI is 1240 by 1754 pixels; a larger page is drawn no larger than this."""
IMAGE = "page.png"
LIMITS = Limits(timeout_s=60.0, rendition_max_bytes=16 * MiB)
"""rendition_max_bytes bounds the image: MAX_SIDE_PX squared in RGB, not deflated at all, is 12 MB."""


def render(path: Path, params: Mapping[str, object], limits: Limits, out: Path) -> dict:
    out.mkdir(parents=True, exist_ok=True)
    with ExitStack() as opened:
        document = opened.enter_context(open_pdf(path))
        if params["page"] > document.page_count:
            raise Refused(Status.CORRUPT, f"the PDF has {document.page_count} pages")
        over = [opened.enter_context(open_pdf(Path(overlay))) for overlay in params["overlays"]]
        width, height, stride, pixels = document.color(params["page"], DPI, MAX_SIDE_PX, over)
        (out / IMAGE).write_bytes(png.rgb(width, height, pixels, stride=stride))
        return {"status": Status.OK, "page_count": document.page_count}
