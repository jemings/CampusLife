"""The delimited extractor (#6 decision 6): CSV and TSV, one sheet without a name, with the standard library only.

The bytes decode as text.decode does (a BOM's UTF-8 or UTF-16, then UTF-8, then CP949, else UTF-8 with U+FFFD and a
replaced_characters warning). The delimiter is the one csv.Sniffer finds among , ; tab and | in the first
SNIFF_SAMPLE_CHARS characters, so a blank between words is never one; without one the params' fallback_delimiter
holds (, for CSV, tab for TSV). Quoting is the standard double quote whatever the sniffer guesses. Each record is a
row, numbered from 1 as a spreadsheet opening the file numbers it, a blank line included; sheet.Rows makes its block.
A field longer than max_block_text_chars ends the reading there, partial with limit_reached, as does a file longer
than max_text_chars characters can take, which is read to its last whole line (ended by a line feed or a carriage
return). The last record of a file cut so cites document, its text kept: the cut may fall inside a quoted field,
whose unfinished rest the reader gives as that record's fields (the orchestrator's decision on the PR3 re-review).
"""

from __future__ import annotations

import csv
import io
import re
from collections.abc import Iterator, Mapping
from contextlib import contextmanager
from pathlib import Path

from .document import LIMIT_REACHED, REPLACED_CHARACTERS, Outline
from .extracted import Extracted
from .limits import Limits
from .sheet import Cell, Rows
from .text import MAX_BYTES_PER_CHAR, decode, head

VERSION = "1"
LIMITS = Limits()
"""The default bounds, kept as they are: reading stops at max_blocks or max_text_chars long before timeout_s or
mem_bytes bind. Measured (local, Linux, CPython 3.12, 2026-11-30, the real child on synthetic inputs, 5 runs each: median, range in brackets, peak RSS): a 50 MiB CSV of 1.2 million short rows stopped at max_blocks in 0.23 s [0.22-0.23],
195 MiB; 86 MiB of 200 rows of 150,000-character fields stopped at max_text_chars in 0.20 s [0.20-0.22], 127 MiB.
Whether these bounds cut a common lecture file short is checked on real files in #60."""
DELIMITERS = ",;\t|"
SNIFF_SAMPLE_CHARS = 16 * 1024
"""csv.Sniffer's quote search is quadratic in its sample: on a sample of nothing but ," it took 0.37 s for 16 KiB and
5.9 s for 64 KiB (local, synthetic, one run each)."""
NUMBER = re.compile(r"[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?")


def _delimiter(sample: str, fallback: str) -> str:
    try:
        return csv.Sniffer().sniff(sample, delimiters=DELIMITERS).delimiter
    except csv.Error:
        return fallback


@contextmanager
def _fields_up_to(chars: int) -> Iterator[None]:
    """csv's field limit is the process's; the child reads one file, a test reads many."""
    before = csv.field_size_limit(chars)
    try:
        yield
    finally:
        csv.field_size_limit(before)


def _cell(field: str) -> Cell:
    return Cell(field, typed=NUMBER.fullmatch(field.strip()) is not None)


def extract(path: Path, params: Mapping[str, object], limits: Limits) -> Extracted:
    return extract_bytes(head(path, limits), params, limits)


def extract_bytes(data: bytes, params: Mapping[str, object], limits: Limits) -> Extracted:
    """What extract reads from data, the file's first bytes: those past the budget, if any, say only that it goes on
    (text.head)."""
    budget = limits.max_text_chars * MAX_BYTES_PER_CHAR
    cut = len(data) > budget
    text, replaced = decode(data[:budget], final=not cut)
    outline = Outline(limits)
    result = outline.result
    if replaced:
        result.warn(REPLACED_CHARACTERS)
    if cut:
        text = text[:max(text.rfind("\n"), text.rfind("\r")) + 1]
    rows = Rows(outline, None)
    reader = csv.reader(io.StringIO(text, newline=""), delimiter=_delimiter(text[:SNIFF_SAMPLE_CHARS], str(params["fallback_delimiter"])))
    held: tuple[int, list[str]] | None = None
    with _fields_up_to(limits.max_block_text_chars):
        try:
            for record in enumerate(reader, 1):
                if held is not None and not _row(rows, *held, placed=True):
                    return result
                held = record
        except csv.Error:
            if held is None or _row(rows, *held, placed=True):
                rows.end()
            return _stopped(result)
    if held is not None and not _row(rows, *held, placed=not cut):
        return result
    rows.end()
    if cut:
        _stopped(result)
    return result


def _row(rows: Rows, number: int, fields: list[str], *, placed: bool) -> bool:
    return rows.row(number, {column: _cell(field) for column, field in enumerate(fields, 1)}, placed=placed)


def _stopped(result: Extracted) -> Extracted:
    result.partial = True
    result.warn(LIMIT_REACHED)
    return result
