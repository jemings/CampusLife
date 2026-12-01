"""The part of a hit's text a result shows, with the typed terms marked (#11, D27).

The FTS5 table is contentless, so `snippet()` cannot make it; this cuts it from the stored original in Python. A term
is found where the original, folded as LIKE scans read it (`fold_original`), holds the folded term, so "Tree" marks
"tree" and "cafe" marks "café". Folding can make one character into two ("İ" lowers to "i̇"), so a folded stretch
keeps, for each of its characters, the original character it came from.

Folding character by character costs a Python step per character, and a block can hold 200,000 characters, so only
two stretches are folded that way: the FIND_CHARS piece of the original that first holds a term (each piece is first
checked whole with the analyzer's own fold), and the shown window.

A known limit: folding a character alone loses the case rules that look at its neighbours. Python lowers a Greek "Σ"
to "ς" at the end of a word and to "σ" alone, so a term typed "ΟΔΟΣ" folds to "οδος" while the original folded by
character reads "οδοσ"; that place is shown but not marked. Search itself is not touched: it folds whole texts.

Nothing here is escaped: a page escapes each piece where it writes it.
"""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass

from .analyzer import TextAnalyzer

SNIPPET_CHARS = 160
"""About how much of the original a snippet shows."""
BEFORE_FIRST = 40
"""How much of the original a snippet shows before the first marked term."""
FIND_CHARS = 2048
"""How much of the original is checked at a time for the first place it holds a term."""
CUT = "…"


@dataclass(frozen=True)
class Piece:
    text: str
    marked: bool = False


def _folded(text: str, analyzer: TextAnalyzer) -> tuple[str, list[int]]:
    """text folded, and for each folded character the index of the original character it came from."""
    folded, origin = [], []
    for at, char in enumerate(text):
        piece = analyzer.fold_original(char)
        folded.append(piece)
        origin += [at] * len(piece)
    return "".join(folded), origin


def _found(text: str, start: int, end: int, terms: Sequence[str], analyzer: TextAnalyzer) -> list[tuple[int, int]]:
    """Where terms start in text[start:end], as [start, end) spans of text that do not overlap, leftmost first, longest
    at one place; a term starting before end is read whole past it."""
    reach = max(map(len, terms))
    folded, origin = _folded(text[start : end + reach], analyzer)
    spans, at = [], 0
    while at < len(folded) and origin[at] < end - start:
        lengths = [len(term) for term in terms if folded.startswith(term, at)]
        if lengths:
            longest = max(lengths)
            spans.append((start + origin[at], start + origin[at + longest - 1] + 1))
            at += longest
        else:
            at += 1
    return spans


def _first(text: str, terms: Sequence[str], analyzer: TextAnalyzer) -> int | None:
    """Where in text a term first starts, or None."""
    reach = max(map(len, terms))
    for start in range(0, len(text), FIND_CHARS):
        if any(term in analyzer.fold_original(text[start : start + FIND_CHARS + reach]) for term in terms):
            if spans := _found(text, start, start + FIND_CHARS, terms, analyzer):
                return spans[0][0]
    return None


def snippet(text: str, terms: Sequence[str], analyzer: TextAnalyzer) -> tuple[Piece, ...]:
    """About SNIPPET_CHARS of text around the first place it holds one of terms (folded), each place marked; the start of
    text when it holds none."""
    terms = [term for term in terms if term]
    first = _first(text, terms, analyzer) if terms else None
    start = 0 if first is None else max(0, first - BEFORE_FIRST)
    end = min(len(text), start + SNIPPET_CHARS)
    pieces = [Piece(CUT)] if start else []
    at = start
    for span_start, span_end in _found(text, start, end, terms, analyzer) if first is not None else []:
        if span_start > at:
            pieces.append(Piece(text[at:span_start]))
        pieces.append(Piece(text[span_start:span_end], marked=True))
        at = span_end
    if at < end:
        pieces.append(Piece(text[at:end]))
    if max(at, end) < len(text):
        pieces.append(Piece(CUT))
    return tuple(pieces)
