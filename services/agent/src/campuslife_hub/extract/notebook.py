"""The notebook extractor (#13): a Jupyter notebook (nbformat 4, and 3's worksheets), read and never run, with the
standard library only.

The file decodes as text.decode does and parses as JSON whole; what does not parse, nests past the recursion limit or
is not a notebook's shape (cells a list of objects, a source a string or a list of strings) is corrupt. Cells read in
order: a markdown cell as the text extractor reads Markdown, its headings making the doc_path of the cells below it;
a code cell as one code block; a raw cell as a paragraph; an nbformat 3 heading cell as a heading of its level. A
cell of another type or with no text adds nothing. Outputs are left out, whatever they hold (an image is often a
megabyte of base64), with an outputs_skipped warning. A lone surrogate, which a JSON escape can write and UTF-8
cannot hold, is replaced with U+FFFD with a replaced_characters warning. Stopping at max_blocks and max_text_chars
is document.Outline's; the file is read whole, so its size is bounded by input_max_bytes (LIMITS).
"""

from __future__ import annotations

import json
import re
from collections.abc import Iterator, Mapping
from pathlib import Path

from .document import REPLACED_CHARACTERS, Outline
from .extracted import Extracted
from .limits import Limits
from .lines import lines
from .protocol import Refused, Status
from .text import decode, units

VERSION = "1"
LIMITS = Limits()
"""The default bounds, input_max_bytes among them: parsing the whole file fits mem_bytes. Measured (local, Linux,
CPython 3.12, 2026-12-01, the real child on synthetic notebooks, 5 runs each: median, range in brackets, peak RSS):
250 MiB of cells each with a megabyte of base64 output read in 0.42 s [0.40-0.44], 516 MiB; 64 MiB of them in 0.13 s
[0.13-0.13], 144 MiB; 69 MiB of 100,000 markdown cells stopped at max_blocks in 0.31 s [0.30-0.32], 178 MiB."""
OUTPUTS_SKIPPED = "outputs_skipped"
LONE_SURROGATE = re.compile(f"[{chr(0xD800)}-{chr(0xDFFF)}]")


def _corrupt(reason: str) -> Refused:
    return Refused(Status.CORRUPT, reason)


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
        raise _corrupt(f"nbformat {version!r} is not one this reader reads (3 or 4 and later)")
    for cells in groups:
        if not isinstance(cells, list) or not all(isinstance(cell, dict) for cell in cells):
            raise _corrupt("a notebook's cells are a list of objects")
        yield from cells


def _read(outline: Outline, cell: Mapping) -> bool:
    """The cell's blocks; False once reading stopped."""
    kind = cell.get("cell_type")
    if kind == "markdown":
        for level, unit in units(lines(_source(cell, "source")), True):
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
        text = _source(cell, "source").strip()
        return outline.heading(level if isinstance(level, int) and not isinstance(level, bool) and 1 <= level <= 6 else 1, text)
    return True


def extract(path: Path, params: Mapping[str, object], limits: Limits) -> Extracted:
    text, replaced = decode(path.read_bytes())
    try:
        notebook = json.loads(text)
    except (ValueError, RecursionError) as error:
        raise _corrupt(f"not a notebook's JSON: {type(error).__name__}") from None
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


def _whole(value: object, result: Extracted) -> object:
    """value with each lone surrogate in its text replaced."""
    if isinstance(value, str) and LONE_SURROGATE.search(value):
        result.warn(REPLACED_CHARACTERS)
        return LONE_SURROGATE.sub("\N{REPLACEMENT CHARACTER}", value)
    if isinstance(value, list):
        return [_whole(item, result) for item in value]
    return value
