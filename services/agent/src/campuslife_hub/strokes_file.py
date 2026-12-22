"""Reading a layer's strokes file (#17, annotation_layer/strokes): what the contract's strict JSON reader and its validator
do together (tests/test_strokes_reading.py holds the two to each other), and the bounds HARNESS adds, without building
the document. Each object is judged as the parser closes it and only what it could be is kept, so a point costs a list
slot, not a dict, and the file is gone through once.

`python -I -m campuslife_hub.strokes_file <path>` prints what the file at path holds, a Said, for strokes.look: a device
made the file, and 32 MiB of anything else than strokes can take the parser over a gigabyte and hold its thread's lock
for seconds.
"""

from __future__ import annotations

import enum
import json
import math
import re
import sys
import unicodedata
from dataclasses import dataclass
from pathlib import Path

from campuslife_contracts import contract_root

MAX_DEPTH = 64
"""HARNESS "strokes.v1의 좌표와 점": the objects and arrays inside each other, the file's own object counted. A point is at 5."""

_SCHEMA = json.loads((contract_root() / "schemas" / "annotation_layer" / "strokes.json").read_text(encoding="utf-8"))
_DEFS = _SCHEMA["$defs"]
_COORDINATE = (_DEFS["coordinate"]["minimum"], _DEFS["coordinate"]["maximum"])
_LONGEST = _DEFS["length"]["maximum"]
_INK = re.compile(_DEFS["stroke"]["properties"]["ink"]["pattern"].removeprefix("^").removesuffix("$"))
_COLOR = re.compile(_DEFS["stroke"]["properties"]["color"]["pattern"].removeprefix("^").removesuffix("$"))
_KNOWN_VERSION = 1
_ROTATIONS = (0, 90, 180, 270)
_INT64_MAX = 2**63 - 1
_RAW_SUFFIX = "_raw"


@dataclass(frozen=True)
class Ink:
    """A file read as strokes."""

    any: bool
    """has_ink: whether it holds a stroke, or may hold what this Hub does not know (a higher v)."""


@dataclass(frozen=True, slots=True)
class _Object:
    """A closed object: which of the contract's shapes it fits. Its members are dropped."""

    point: bool = False
    stroke: bool = False
    page_box: bool = False
    file: Ink | None = None


_OTHER, _POINT, _STROKE, _PAGE_BOX = _Object(), _Object(point=True), _Object(stroke=True), _Object(page_box=True)


class _Unreadable(ValueError):
    pass


def _refuse_constant(name: str):
    raise _Unreadable(f"{name} is not JSON")


def _finite(text: str) -> float:
    number = float(text)
    if not math.isfinite(number):
        raise _Unreadable(f"{text:.40} is beyond a double")
    return number


def _is_number(value: object) -> bool:
    return type(value) is float or type(value) is int


def _is_coordinate(value: object) -> bool:
    return _is_number(value) and _COORDINATE[0] <= value <= _COORDINATE[1]


def _is_length(value: object) -> bool:
    return _is_number(value) and 0 < value <= _LONGEST


def _is_point(members: dict) -> bool:
    if not (_is_coordinate(members.get("x")) and _is_coordinate(members.get("y"))):
        return False
    if "width" in members and not _is_length(members["width"]):
        return False
    return "opacity" not in members or (_is_number(members["opacity"]) and 0 <= members["opacity"] <= 1)


def _all(value: object, shape: str) -> bool:
    return type(value) is list and all(type(each) is _Object and getattr(each, shape) for each in value)


def _matches(pattern: re.Pattern, value: object) -> bool:
    return type(value) is str and pattern.fullmatch(value) is not None


def _is_stroke(members: dict) -> bool:
    return (
        _matches(_INK, members.get("ink")) and _matches(_COLOR, members.get("color")) and _is_length(members.get("width"))
        and bool(members.get("points")) and _all(members["points"], "point")
    )


def _is_page_box(members: dict) -> bool:
    return _is_length(members.get("w")) and _is_length(members.get("h")) and type(members.get("rotation")) is int and members["rotation"] in _ROTATIONS


def _file(members: dict) -> Ink | None:
    version, page_box, strokes = members.get("v"), members.get("page_box"), members.get("strokes")
    if not (type(version) is int and 1 <= version <= _INT64_MAX and type(page_box) is _Object and page_box.page_box and _all(strokes, "stroke")):
        return None
    return Ink(version > _KNOWN_VERSION or bool(strokes))


def _shape(members: dict) -> _Object:
    point, stroke, page_box, file = _is_point(members), _is_stroke(members), _is_page_box(members), _file(members)
    if point + stroke + page_box + (file is not None) > 1 or file is not None:
        return _Object(point, stroke, page_box, file)
    return _POINT if point else _STROKE if stroke else _PAGE_BOX if page_box else _OTHER


def _check_text(value: object) -> None:
    """Refuse what the contract lets no string be: text that is not NFC, or half a surrogate pair, which is no text."""
    if type(value) is str:
        try:
            value.encode("utf-8")
        except UnicodeEncodeError as error:
            raise _Unreadable("a lone surrogate") from error
        if not unicodedata.is_normalized("NFC", value):
            raise _Unreadable("text that is not NFC")
    elif type(value) is list:
        for each in value:
            _check_text(each)


def _closed(pairs: list[tuple[str, object]]) -> _Object:
    members = dict(pairs)
    if len(members) != len(pairs):
        raise _Unreadable("a member twice")
    return _shape(members)


def _closed_with_text(pairs: list[tuple[str, object]]) -> _Object:
    for name, value in pairs:
        _check_text(name)
        if name.endswith(_RAW_SUFFIX) and type(value) is str:
            value.encode("utf-8")
        else:
            _check_text(value)
    return _closed(pairs)


_TEXT = re.compile(rb'"[^"]*"')
_BRACKETS = bytes.maketrans(b"{}", b"[]")
_NEITHER_BRACKET_NOR_QUOTE = bytes(set(range(256)) - set(b'[]{}"'))


def _is_too_deep(data: bytes) -> bool:
    """Whether data goes deeper than MAX_DEPTH, or its brackets or quotes do not pair up, so that it is no JSON. It
    works on copies of the bytes, as a list of what an honest file holds would cost more than reading it."""
    if b"\\" in data:
        data = data.replace(b"\\\\", b"").replace(b'\\"', b"")
    kept = data.translate(_BRACKETS, _NEITHER_BRACKET_NOR_QUOTE)
    # Two quotes side by side are a text without brackets, or the end of one text and the start of the next.
    brackets = _TEXT.sub(b"", kept.replace(b'""', b""))
    for _ in range(MAX_DEPTH):
        if not brackets:
            break
        brackets = brackets.replace(b"[]", b"")
    return bool(brackets)


def read(data: bytes) -> Ink | None:
    """Whether the file holds ink; None when it is not an annotation_layer/strokes."""
    if _is_too_deep(data):
        return None
    plain = data.isascii() and b"\\u" not in data
    try:
        document = json.loads(
            data.decode("utf-8"), parse_float=_finite, parse_constant=_refuse_constant, object_pairs_hook=_closed if plain else _closed_with_text
        )
    except (ValueError, RecursionError):
        return None
    return document.file if type(document) is _Object else None


class Said(enum.StrEnum):
    """What the program prints of a file."""

    INK = "ink"
    NO_INK = "no_ink"
    UNREADABLE = "unreadable"
    ABSENT = "absent"
    OUT_OF_MEMORY = "out_of_memory"
    """The program's own bound or the machine's, which it cannot tell."""


def say(path: Path) -> Said:
    try:
        ink = read(path.read_bytes())
    except FileNotFoundError:
        return Said.ABSENT
    except MemoryError:
        return Said.OUT_OF_MEMORY
    return Said.UNREADABLE if ink is None else Said.INK if ink.any else Said.NO_INK


if __name__ == "__main__":
    print(say(Path(sys.argv[1])).value)
