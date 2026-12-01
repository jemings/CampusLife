"""The code extractor (#13 decision 3): source code and structured text (JSON, XML, YAML), read and never run.

The bytes decode as text.decode does. Python is split by ast at its top-level definitions, a def or class with its
decorators one unit each, and every other line, as all other code is, into units of the lines between blank lines.
Python that ast does not parse, whether a syntax error, a NUL, a vertical tab or nesting past the parser's stack or
the recursion limit, is read that way too, with a syntax_error warning; so is Python longer than max_parse_chars,
without one, since parsing it would take more memory than the child has (CodeLimits). A unit is cut between its
lines into code blocks of at most max_block_lines lines and max_block_text_chars characters, a longer line into
blocks of that line alone (document.Outline). Each block cites its first and last line (line_range, counted by
lines.lines). A file longer than max_text_chars characters can take is read only that far, as lines, partial with
limit_reached.
"""

from __future__ import annotations

import ast
from collections.abc import Iterator, Mapping
from dataclasses import dataclass
from pathlib import Path

from .document import LIMIT_REACHED, REPLACED_CHARACTERS, Outline
from .extracted import Extracted
from .limits import Limits
from .lines import lines
from .text import MAX_BYTES_PER_CHAR, decode, head

VERSION = "1"
SYNTAX_ERROR = "syntax_error"
DEFINITIONS = (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)


@dataclass(frozen=True)
class CodeLimits(Limits):
    max_block_lines: int = 200
    max_parse_chars: int = 256 * 1024
    """The Python ast parses. Its tree took up to about 950 bytes a character (local, Linux, CPython 3.12,
    2026-12-01, ast.parse on 1 MiB of synthetic Python, one run each: a; repeated 946 MiB, 1 then a line feed 822 MiB,
    x = 1 lines 435 MiB), so a million characters would leave mem_bytes no room."""


LIMITS = CodeLimits()
"""The default bounds otherwise. Measured (local, Linux, CPython 3.12, 2026-12-01, the real child on synthetic inputs,
5 runs each: median, range in brackets, peak RSS): Python of a; repeated to max_parse_chars parsed in 0.27 s
[0.26-0.28], 253 MiB; 8.4 MB of x = 1 lines, read as lines, stopped at max_text_chars in 0.34 s [0.34-0.35], 121 MiB;
12 MB of one-line units stopped at max_blocks in 0.39 s [0.39-0.40], 236 MiB; a 33 MB line stopped at
max_text_chars in 0.14 s [0.14-0.14], 110 MiB. Whether these bounds cut a common lecture file short is checked in #60."""


def _definitions(text: str) -> list[tuple[int, int]] | None:
    """The first and last line of each top-level def and class, decorators included; None when ast cannot parse
    text. The parser reports a stack it overflowed as a MemoryError, at once and before it holds much."""
    try:
        tree = ast.parse(text)
    except (SyntaxError, ValueError, RecursionError, MemoryError):
        return None
    return [
        (min([node.lineno, *(decorator.lineno for decorator in node.decorator_list)]), node.end_lineno or node.lineno)
        for node in tree.body if isinstance(node, DEFINITIONS)
    ]


def _units(numbered: list[str], definitions: list[tuple[int, int]]) -> Iterator[tuple[int, int]]:
    """The first and last line of each unit, in order: each definition, and each run of other lines none of which
    is blank."""
    ends = dict(definitions)
    line, start = 1, None
    while line <= len(numbered):
        if line in ends:
            if start is not None:
                yield start, line - 1
                start = None
            yield line, ends[line]
            line = ends[line] + 1
        elif not numbered[line - 1].strip():
            if start is not None:
                yield start, line - 1
                start = None
            line += 1
        else:
            if start is None:
                start = line
            line += 1
    if start is not None:
        yield start, len(numbered)


def _blocks(outline: Outline, numbered: list[str], first: int, last: int, limits: CodeLimits) -> bool:
    """The unit's lines as code blocks; False once reading stopped."""
    start, size = first, -1
    for line in range(first, last + 1):
        width = len(numbered[line - 1])
        if line > start and (line - start == limits.max_block_lines or size + 1 + width > limits.max_block_text_chars):
            if not _block(outline, numbered, start, line - 1):
                return False
            start, size = line, -1
        size += 1 + width
    return _block(outline, numbered, start, last)


def _block(outline: Outline, numbered: list[str], start: int, end: int) -> bool:
    text = "\n".join(numbered[start - 1:end])
    return outline.block("code", text, ref={"kind": "line_range", "start_line": start, "end_line": end})


def extract(path: Path, params: Mapping[str, object], limits: Limits) -> Extracted:
    return extract_bytes(head(path, limits), params, limits)


def extract_bytes(data: bytes, params: Mapping[str, object], limits: Limits) -> Extracted:
    """What extract reads from data, the file's first bytes: those past the budget, if any, say only that it goes on
    (text.head)."""
    if not isinstance(limits, CodeLimits):
        raise TypeError(f"the code extractor runs under CodeLimits, not {type(limits).__name__}")
    budget = limits.max_text_chars * MAX_BYTES_PER_CHAR
    cut = len(data) > budget
    text, replaced = decode(data[:budget], final=not cut)
    outline = Outline(limits)
    result = outline.result
    if replaced:
        result.warn(REPLACED_CHARACTERS)
    if cut:
        result.warn(LIMIT_REACHED)
        result.partial = True
    definitions: list[tuple[int, int]] | None = []
    if params.get("syntax") == "python" and not cut and len(text) <= limits.max_parse_chars:
        definitions = _definitions(text)
        if definitions is None:
            result.warn(SYNTAX_ERROR)
            definitions = []
    numbered = lines(text)
    for first, last in _units(numbered, definitions):
        if not _blocks(outline, numbered, first, last, limits):
            break
    return result
