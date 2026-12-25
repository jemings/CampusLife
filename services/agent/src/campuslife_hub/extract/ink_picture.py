"""Handwriting drawn for a model to read (#17 decision 16), in the extractor child: the strokes alone, without the page.

Every stroke is black and lets nothing through, whatever its color, so that white or yellow ink can be read; a marker's is
left out, as it lies over what others wrote. The picture is out/1.png, one page as page_images draws them. Strokes that
leave nothing to read, as those of a marker or off the page do, get none, and the result says so with no pages.
"""

from __future__ import annotations

import json
from collections.abc import Mapping
from pathlib import Path

from . import overlay, png
from .limits import Limits
from .page_images import MAX_SIDE_PX, RENDER_DPI
from .pdf import open_pdf
from .protocol import Status

VERSION = "1"
MARKER = "marker"
BLACK = "#000000ff"
_DRAWN = "ink.pdf"


def _black(stroke: dict) -> dict:
    return {**stroke, "color": BLACK, "points": [(*point[:3], 1.0) for point in map(overlay.read_point, stroke["points"])]}


def _is_blank(width: int, height: int, stride: int, pixels: bytes) -> bool:
    return all(pixels.count(b"\xff", row * stride, row * stride + width) == width for row in range(height))


def render(path: Path, params: Mapping[str, object], limits: Limits, out: Path) -> dict:
    document = overlay.read_strokes(path)
    document["strokes"] = [_black(stroke) for stroke in document["strokes"] if stroke["ink"] != MARKER]
    if not document["strokes"]:
        return {"status": Status.OK, "pages": []}
    out.mkdir(parents=True, exist_ok=True)
    drawn = out.parent / _DRAWN
    with drawn.open("wb") as file:
        overlay.write(document, file, limits.rendition_max_bytes)
    with open_pdf(drawn) as pdf:
        width, height, stride, pixels = pdf.gray(1, RENDER_DPI, MAX_SIDE_PX)
    if _is_blank(width, height, stride, pixels):
        return {"status": Status.OK, "pages": []}
    (out / "1.png").write_bytes(png.grayscale(width, height, pixels, stride=stride))
    return {"status": Status.OK, "pages": [1]}
