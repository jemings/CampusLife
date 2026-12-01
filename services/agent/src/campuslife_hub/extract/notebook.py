"""The notebook extractor (#13): a Jupyter notebook (nbformat 4, and 3's worksheets), read and never run, with the
standard library only.

The file decodes as text.decode does and parses as JSON whole; what does not parse, nests past the recursion limit or
is not a notebook's shape (cells a list of objects, a source a string or a list of strings, a heading cell's level
no list or object) is corrupt. Cells read in order: a markdown cell's source as the text extractor reads a Markdown
file, its headings making the doc_path of the cells below it; a code cell as one code block; a raw cell as a
paragraph; an nbformat 3 heading cell as one line, each line break a space, a heading of its level (1 when the level
is not a number from 1 to 6). nbformat 4 and later read alike. A cell of another type or with no text adds nothing.
Outputs and attachments are left out, whatever they hold (an image is often a megabyte of base64), and let go as each
cell parses, with an outputs_skipped warning when a cell had outputs. A lone surrogate, which a JSON escape can write
and UTF-8 cannot hold, is replaced with U+FFFD with a replaced_characters warning. Stopping at max_blocks and
max_text_chars is document.Outline's; the file is parsed whole, so input_max_bytes (LIMITS) bounds it.
"""

from __future__ import annotations

import json
import re
from collections.abc import Iterator, Mapping
from pathlib import Path

from .document import REPLACED_CHARACTERS, Outline
from .extracted import Extracted
from .limits import Limits, MiB
from .protocol import Refused, Status
from .text import decode, units

VERSION = "1"
LIMITS = Limits(input_max_bytes=48 * MiB)
"""The default bounds; input_max_bytes is what a long list of short strings in one cell parses in within mem_bytes:
a source or a stream output of short lines, each string an object some 16 times its bytes in the file at worst
(minified JSON of one-letter strings of two UTF-8 bytes, "α"). Outputs of many cells are no worse, since each cell's
are let go before the next parses. Measured (local, Linux, CPython 3.12, 2026-12-01, the real child under RLIMIT_AS
at mem_bytes, synthetic notebooks of 48 MiB, 5 runs each: median, range in brackets, peak RSS): a source of "α"
strings stopped at max_text_chars in 1.43 s [1.41-1.55], 789 MiB; of "ab" strings in 1.27 s [1.24-1.46], 606 MiB;
one cell's stream output of "ab" strings read in 0.36 s [0.35-0.37], 606 MiB; of "0.1\\n" lines as json.dumps
writes them in 0.31 s [0.30-0.33], 367 MiB; one cell's application/json output of minified {"x":0,"y":1} records in
0.74 s [0.71-0.77], 757 MiB; of minified floats in 0.59 s [0.58-0.60], 549 MiB; 48 cells each with 1 MiB of short
lines of output in 0.27 s [0.26-0.28], 115 MiB; 35 cells each with 1.4 MiB of base64 image output in 0.08 s
[0.08-0.09], 112 MiB. At 64 MiB the "α" source ran out of memory (unsafe_input).

Accepted: denser JSON does not fit. Minified small objects or arrays, which a valid notebook can hold in its metadata,
take 21 to 25 times their bytes: 48 MiB of [{},{},...] in the metadata ran out of memory in 0.98 s [0.94-1.06], of
[[],[],...] in 0.59 s [0.56-0.63] and of [{"a":0},...] in 0.81 s [0.78-0.88], each ending unsafe_input; 36 MiB of
[{},{},...] read, 922 MiB (1 run). Such a notebook ends unsafe_input cleanly; a lower bound would lose ordinary
notebooks to cover it."""
OUTPUTS_SKIPPED = "outputs_skipped"
QUOTED_CHARS = 80
LONE_SURROGATE = re.compile(f"[{chr(0xD800)}-{chr(0xDFFF)}]")


def _corrupt(reason: str) -> Refused:
    return Refused(Status.CORRUPT, reason)


def _quoted(value: object) -> str:
    """value as the file writes it, cut to about a line."""
    shown = repr(value)
    return shown if len(shown) <= QUOTED_CHARS else f"{shown[:QUOTED_CHARS]}..."


def _source(cell: Mapping, key: str) -> str:
    source = cell.get(key, "")
    if isinstance(source, list) and all(isinstance(line, str) for line in source):
        return "".join(source)
    if isinstance(source, str):
        return source
    raise _corrupt(f"a cell's {key} is neither text nor a list of text")


def _cells(notebook: object) -> Iterator[Mapping]:
    if not isinstance(notebook, dict):
        raise _corrupt("a notebook is a JSON object")
    version = notebook.get("nbformat")
    if version == 3:
        worksheets = notebook.get("worksheets", [])
        if not isinstance(worksheets, list) or not all(isinstance(sheet, dict) for sheet in worksheets):
            raise _corrupt("an nbformat 3 notebook's worksheets are a list of objects")
        groups = [sheet.get("cells", []) for sheet in worksheets]
    elif isinstance(version, int) and not isinstance(version, bool) and version >= 4:
        groups = [notebook.get("cells", [])]
    else:
        raise _corrupt(f"nbformat {_quoted(version)} is not one this reader reads (3 or 4 and later)")
    for cells in groups:
        if not isinstance(cells, list) or not all(isinstance(cell, dict) for cell in cells):
            raise _corrupt("a notebook's cells are a list of objects")
        yield from cells


def _read(outline: Outline, cell: Mapping) -> bool:
    """The cell's blocks; False once reading stopped."""
    kind = cell.get("cell_type")
    if kind == "markdown":
        for level, unit in units(_source(cell, "source").splitlines(), True):
            if not (outline.heading(level, unit) if level is not None else outline.block("paragraph", unit)):
                return False
        return True
    if kind == "code":
        text = _source(cell, "input" if "input" in cell and "source" not in cell else "source")
        return not text.strip() or outline.block("code", text)
    if kind == "raw":
        text = _source(cell, "source").strip()
        return not text or outline.block("paragraph", text)
    if kind == "heading":
        level = cell.get("level", 1)
        if isinstance(level, (list, dict)):
            raise _corrupt("a heading cell's level is not a number")
        text = " ".join(_source(cell, "source").splitlines()).strip()
        return outline.heading(level if isinstance(level, int) and not isinstance(level, bool) and 1 <= level <= 6 else 1, text)
    return True


def extract(path: Path, params: Mapping[str, object], limits: Limits) -> Extracted:
    return _cells_read(*_parsed(*decode(path.read_bytes())), limits)


def extract_bytes(data: bytes, params: Mapping[str, object], limits: Limits) -> Extracted:
    """What extract reads from data, the whole file."""
    return _cells_read(*_parsed(*decode(data)), limits)


def _parsed(text: str, replaced: bool) -> tuple[object, bool]:
    """The file's JSON and whether decoding replaced characters. A function of its own, so that the bytes and then
    the text are let go as soon as each is no longer read."""
    try:
        return json.loads(text, object_hook=_without_outputs), replaced
    except (ValueError, RecursionError) as error:
        raise _corrupt(f"not a notebook's JSON: {type(error).__name__}") from None


def _cells_read(notebook: object, replaced: bool, limits: Limits) -> Extracted:
    outline = Outline(limits)
    result = outline.result
    if replaced:
        result.warn(REPLACED_CHARACTERS)
    for cell in _cells(notebook):
        if cell.get("outputs"):
            result.warn(OUTPUTS_SKIPPED)
        cell = {key: _whole(value, result) for key, value in cell.items() if key in ("cell_type", "source", "input", "level")}
        if not _read(outline, cell):
            break
    return result


def _without_outputs(fields: dict) -> dict:
    """Each object as it parses, with what its outputs were (any, or none) for them and no attachments: a cell's
    outputs and attachments are let go before the next cell parses, so they never fill memory together."""
    if "outputs" in fields:
        fields["outputs"] = bool(fields["outputs"])
    fields.pop("attachments", None)
    return fields


def _replaced(text: str, result: Extracted) -> str:
    if LONE_SURROGATE.search(text) is None:
        return text
    result.warn(REPLACED_CHARACTERS)
    return LONE_SURROGATE.sub("\N{REPLACEMENT CHARACTER}", text)


def _whole(value: object, result: Extracted) -> object:
    """A string, or a list of strings in place, with each lone surrogate replaced; any other value as it is, for the
    cell's shape checks to refuse."""
    if isinstance(value, str):
        return _replaced(value, result)
    if isinstance(value, list) and all(isinstance(item, str) for item in value):
        for index, item in enumerate(value):
            value[index] = _replaced(item, result)
    return value
