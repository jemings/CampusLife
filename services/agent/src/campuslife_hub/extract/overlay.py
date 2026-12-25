"""One layer's strokes drawn as a PDF page (#17 decision 3), in the extractor child: a device made the file, and 32 MiB of
points take seconds and hundreds of MiB to draw.

What a client may count on is HARNESS "overlay". The file was read as strokes when its layer.save was applied
(strokes_file), so nothing is judged here again. The PDF is written by hand, as PDFium stamps each file it saves with an id
of its own: here the same strokes give the same bytes.

A stroke is one shape: where it runs over itself, its ink is not laid on twice. So a stroke of one width and one opacity
is one PDF line, which paints each place once. Any other is laid out in opaque pieces, a dot at each point and the hull of
the two dots along each segment. The pieces of a stroke that lets the page through go into a soft mask, each in the gray of
its opacity, and the color is painted once through that mask.

A viewer may not hold a place far off the page (PDFium moves it), so a segment is cut to where its ink can reach the page.
"""

from __future__ import annotations

import enum
import itertools
import json
import math
import zlib
from collections.abc import Iterable, Iterator, Mapping
from pathlib import Path
from typing import BinaryIO

from .limits import Limits, MiB
from .protocol import Refused, Status

VERSION = "1"
LIMITS = Limits(input_max_bytes=32 * MiB, rendition_max_bytes=128 * MiB)

SHADES_ALONG_A_SEGMENT = 16
"""Opacity goes evenly from one point to the next, in at most this many steps, none shorter than STEP_PT and none for less
than STEP_OPACITY, a difference no eye sees."""
STEP_PT = 0.5
STEP_OPACITY = 0.02
STEPPED_POINTS = 100_000
"""A file with more points has them so close that each segment is one step; it bounds what a hostile file draws."""
SMALLEST_PT = 0.001
"""The last place written. A line of width 0 is drawn as thin as the device can, not as nothing."""
_DOT_PT = 0.01
"""How long a dot's line is, so that no viewer has to draw the round ends of a line of no length."""

type Point = tuple[float, float, float, float]
"""x and y on the overlay's page, origin bottom left, width and opacity."""


def _closed(pairs: list[tuple[str, object]]) -> object:
    """A point as a tuple, a third of the memory of a dict; everything else as it is."""
    members = dict(pairs)
    return read_point(members) if {"x", "y"} <= members.keys() <= {"x", "y", "width", "opacity"} else members


def read_point(point: dict | tuple) -> tuple[float, float, float | None, float]:
    return point if type(point) is tuple else (point["x"], point["y"], point.get("width"), point.get("opacity", 1))


def read_strokes(path: Path) -> dict:
    return json.loads(path.read_bytes(), object_pairs_hook=_closed)


class _Bounded:
    """A file refused once more than max_bytes are written to it."""

    def __init__(self, file: BinaryIO, max_bytes: int):
        self._file, self._max_bytes, self.written = file, max_bytes, 0

    def write(self, data: bytes) -> None:
        self.written += len(data)
        if self.written > self._max_bytes:
            raise Refused(Status.UNSAFE_INPUT, f"the overlay takes more than {self._max_bytes} bytes")
        self._file.write(data)


class _Content:
    """A stream's operators, deflated as they come."""

    def __init__(self, file: _Bounded):
        self._file, self._deflate, self._held, self._chars = file, zlib.compressobj(6), [], 0

    def add(self, operators: str) -> None:
        self._held.append(operators)
        self._chars += len(operators)
        if self._chars > MiB:
            self._flush()

    def _flush(self) -> None:
        self._file.write(self._deflate.compress("\n".join([*self._held, ""]).encode("ascii")))
        self._held, self._chars = [], 0

    def close(self) -> None:
        self._flush()
        self._file.write(self._deflate.flush())


class _Writer:
    """A PDF file, object by object."""

    def __init__(self, file: _Bounded):
        self._file = file
        self._file.write(b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n")
        self._offsets: list[int] = []

    def number(self) -> int:
        self._offsets.append(0)
        return len(self._offsets)

    def _begin(self, number: int) -> None:
        self._offsets[number - 1] = self._file.written

    def put(self, number: int, body: str) -> None:
        self._begin(number)
        self._file.write(f"{number} 0 obj\n{body}\nendobj\n".encode("ascii"))

    def content(self, number: int, operators: Iterable[str], members: str = "") -> None:
        """The stream object number; its length follows it in an object of its own."""
        length = self.number()
        self._begin(number)
        self._file.write(f"{number} 0 obj\n<<{members}/Filter/FlateDecode/Length {length} 0 R>>\nstream\n".encode("ascii"))
        start, content = self._file.written, _Content(self._file)
        for each in operators:
            content.add(each)
        content.close()
        size = self._file.written - start
        self._file.write(b"\nendstream\nendobj\n")
        self.put(length, str(size))

    def close(self, root: int) -> None:
        at = self._file.written
        entries = "".join(f"{offset:010} 00000 n \n" for offset in self._offsets)
        count = len(self._offsets) + 1
        self._file.write(f"xref\n0 {count}\n0000000000 65535 f \n{entries}trailer\n<</Size {count}/Root {root} 0 R>>\nstartxref\n{at}\n%%EOF\n".encode("ascii"))


def _dot(x: float, y: float, width: float) -> str:
    return f"{width:.3f} w {x:.3f} {y:.3f} m {x + _DOT_PT:.3f} {y:.3f} l S"


def _hull(a: Point, b: Point) -> str | None:
    """What the hull of the dots at a and b adds to them; None when one lies in the other."""
    away, ra, rb = math.hypot(b[0] - a[0], b[1] - a[1]), a[2] / 2, b[2] / 2
    if away <= abs(ra - rb):
        return None
    along, aside = math.atan2(b[1] - a[1], b[0] - a[0]), math.acos((ra - rb) / away)
    left, right = along + aside, along - aside
    c, s, d, t = math.cos(left), math.sin(left), math.cos(right), math.sin(right)
    return (f"{a[0] + ra * c:.3f} {a[1] + ra * s:.3f} m {b[0] + rb * c:.3f} {b[1] + rb * s:.3f} l "
            f"{b[0] + rb * d:.3f} {b[1] + rb * t:.3f} l {a[0] + ra * d:.3f} {a[1] + ra * t:.3f} l f")


def _between(a: Point, b: Point, part: float) -> Point:
    return tuple(start + (end - start) * part for start, end in zip(a, b, strict=True))


def _reaching(points: list[Point], w: float, h: float) -> Iterator[tuple[Point, Point]]:
    """The stroke's segments, each cut to where its ink can reach the page; a dot is a segment from its point to itself."""
    for a, b in zip(points, points[1:] or points):
        reach = max(a[2], b[2]) / 2
        first, last = 0.0, 1.0
        for start, end, size in ((a[0], b[0], w), (a[1], b[1], h)):
            low, high = -reach, size + reach
            if low <= start <= high and low <= end <= high:
                continue
            if start == end:
                last = -1.0
                break
            enters, leaves = sorted(((low - start) / (end - start), (high - start) / (end - start)))
            first, last = max(first, enters), min(last, leaves)
        if first <= last:
            yield (a if first == 0.0 else _between(a, b, first)), (b if last == 1.0 else _between(a, b, last))


def _line(segments: Iterable[tuple[Point, Point]]) -> Iterator[str]:
    """The segments of a stroke of one width as one line, broken where it is off the page."""
    at, drawn = None, True
    for a, b in segments:
        start, end = f"{a[0]:.3f} {a[1]:.3f}", f"{b[0]:.3f} {b[1]:.3f}"
        if start != at:
            if not drawn:
                yield f"{dot} l"
            yield f"{start} m"
            at, drawn, dot = start, False, f"{a[0] + _DOT_PT:.3f} {a[1]:.3f}"
        if end != at:
            yield f"{end} l"
            at, drawn = end, True
    if not drawn:
        yield f"{dot} l"
    yield "S"


def _pieces(segments: Iterable[tuple[Point, Point]], *, shaded: bool, stepped: bool) -> Iterator[str]:
    """The segments as opaque pieces, a later one over an earlier; shaded, each in the gray of its opacity."""
    shade, at = None, None
    for a, b in segments:
        steps = 1
        if shaded and stepped:
            steps = max(1, min(SHADES_ALONG_A_SEGMENT, int(math.hypot(b[0] - a[0], b[1] - a[1]) / STEP_PT), math.ceil(abs(b[3] - a[3]) / STEP_OPACITY)))
        for step in range(steps):
            start = a if step == 0 else end
            end = b if step == steps - 1 else _between(a, b, (step + 1) / steps)
            if shaded:
                gray = f"{(start[3] + end[3]) / 2:.3f}"
                if gray != shade:
                    shade = gray
                    yield f"{gray} g {gray} G"
            if start != at:
                yield _dot(*start[:3])
            hull = _hull(start, end)
            if hull is not None:
                yield hull
            if end != start:
                yield _dot(*end[:3])
            at = end


def _bounds(points: list[Point], w: float, h: float) -> tuple[float, float, float, float] | None:
    """The left, bottom, width and height of the box around the stroke's ink on the page; None when there is none."""
    left, bottom = max(0.0, min(x - width / 2 for x, _, width, _ in points)), max(0.0, min(y - width / 2 for _, y, width, _ in points))
    right, top = min(w, max(x + width / 2 for x, _, width, _ in points)), min(h, max(y + width / 2 for _, y, width, _ in points))
    return None if right <= left or top <= bottom else (left, bottom, right - left, top - bottom)


class _Way(enum.Enum):
    """How a stroke is laid on the page."""

    LINE = enum.auto()
    PIECES = enum.auto()
    MASKED = enum.auto()


class _Strokes:
    """The file's strokes on a page of w by h."""

    def __init__(self, strokes: list[dict], w: float, h: float):
        self._strokes, self.w, self.h = strokes, w, h
        self.stepped = sum(len(stroke["points"]) for stroke in strokes) <= STEPPED_POINTS

    def __iter__(self) -> Iterator[tuple[str, float, list[Point]]]:
        """Each stroke's color as PDF writes it, its alpha, and its points."""
        for stroke in self._strokes:
            red, green, blue, alpha = bytes.fromhex(stroke["color"][1:])
            points = [
                (x * self.w, (1 - y) * self.h, max(stroke["width"] if width is None else width, SMALLEST_PT), opacity)
                for x, y, width, opacity in map(read_point, stroke["points"])
            ]
            yield f"{red / 255:.4f} {green / 255:.4f} {blue / 255:.4f}", alpha / 255, points


def _way(points: list[Point], alpha: float) -> _Way:
    _, _, width, opacity = points[0]
    if all(point[2] == width and point[3] == opacity for point in points):
        return _Way.LINE
    return _Way.PIECES if alpha == 1 and all(point[3] == 1 for point in points) else _Way.MASKED


ROUND = "1 J 1 j"


def _states(writer: _Writer, strokes: _Strokes) -> tuple[list[tuple[_Way, str] | None], list[int]]:
    """How each stroke is laid and the graphics state it is laid under, None for one off the page; and the states'
    objects, S<index> each. The masks are written here, before the page that uses them."""
    laid, states, alphas = [], [], {}

    def state(members: str) -> str:
        states.append(writer.number())
        writer.put(states[-1], f"<<{members}>>")
        return f"/S{len(states) - 1} gs"

    for _, alpha, points in strokes:
        bounds = _bounds(points, strokes.w, strokes.h)
        if bounds is None:
            laid.append(None)
            continue
        way = _way(points, alpha)
        shown = f"{alpha * points[0][3] if way is _Way.LINE else alpha:.4f}"
        if way is not _Way.MASKED:
            if shown not in alphas:
                alphas[shown] = state(f"/ca {shown}/CA {shown}/SMask/None")
            laid.append((way, alphas[shown]))
            continue
        mask = writer.number()
        box = f"{bounds[0]:.3f} {bounds[1]:.3f} {bounds[0] + bounds[2]:.3f} {bounds[1] + bounds[3]:.3f}"
        writer.content(
            mask, itertools.chain([ROUND], _pieces(_reaching(points, strokes.w, strokes.h), shaded=True, stepped=strokes.stepped)),
            f"/Type/XObject/Subtype/Form/BBox[{box}]/Group<</S/Transparency/CS/DeviceGray>>",
        )
        laid.append((way, state(f"/ca {shown}/SMask<</S/Luminosity/G {mask} 0 R>>")))
    return laid, states


def _page(strokes: _Strokes, laid: list[tuple[_Way, str] | None]) -> Iterator[str]:
    yield ROUND
    for (color, _, points), how in zip(strokes, laid, strict=True):
        if how is None:
            continue
        way, state = how
        yield f"{state} {color} rg {color} RG"
        if way is _Way.LINE:
            yield f"{points[0][2]:.3f} w"
            yield from _line(_reaching(points, strokes.w, strokes.h))
        elif way is _Way.PIECES:
            yield from _pieces(_reaching(points, strokes.w, strokes.h), shaded=False, stepped=False)
        else:
            yield "{:.3f} {:.3f} {:.3f} {:.3f} re f".format(*_bounds(points, strokes.w, strokes.h))


def write(document: dict, file: BinaryIO, max_bytes: int) -> None:
    """The overlay of a strokes file, read, as a PDF of one page the size of its page_box."""
    w, h = document["page_box"]["w"], document["page_box"]["h"]
    if min(w, h) < SMALLEST_PT:
        raise Refused(Status.UNSUPPORTED, f"a page of {w} by {h} points is too small to draw on")
    strokes, writer = _Strokes(document["strokes"], w, h), _Writer(_Bounded(file, max_bytes))
    root, pages, page, content = (writer.number() for _ in range(4))
    laid, states = _states(writer, strokes)
    writer.content(content, _page(strokes, laid))
    named = "".join(f"/S{index} {number} 0 R" for index, number in enumerate(states))
    writer.put(page, f"<</Type/Page/Parent {pages} 0 R/MediaBox[0 0 {w:.3f} {h:.3f}]/Resources<</ExtGState<<{named}>>>>/Contents {content} 0 R>>")
    writer.put(pages, f"<</Type/Pages/Kids[{page} 0 R]/Count 1>>")
    writer.put(root, f"<</Type/Catalog/Pages {pages} 0 R>>")
    writer.close(root)


def render(path: Path, params: Mapping[str, object], limits: Limits, out: Path, tool: tuple[str, ...]) -> None:
    document = read_strokes(path)
    with out.open("wb") as file:
        write(document, file, limits.rendition_max_bytes)
