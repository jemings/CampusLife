"""The part of a hit's text a result shows, with the typed terms marked (#11, D27).

The FTS5 table is contentless, so `snippet()` cannot make it; this cuts it from the stored original in Python. A term
is found where the original, folded as LIKE scans read it (`fold_original`), holds the folded term, so "Tree" marks
"tree" and "cafe" marks "café". Folding can make one character into two ("İ" lowers to "i̇"), so the folded text
keeps, for each of its characters, the original character it came from. Nothing here is escaped: a page escapes each
piece where it writes it.
"""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass

from .analyzer import TextAnalyzer

SNIPPET_CHARS = 160
"""About how much of the original a snippet shows."""
BEFORE_FIRST = 40
"""How much of the original a snippet shows before the first marked term."""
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


def _found(folded: str, terms: Sequence[str]) -> list[tuple[int, int]]:
    """Where terms occur in folded, as [start, end) spans that do not overlap, leftmost first, longest at one place."""
    spans, at = [], 0
    while at < len(folded):
        lengths = [len(term) for term in terms if term and folded.startswith(term, at)]
        if lengths:
            spans.append((at, at + max(lengths)))
            at += max(lengths)
        else:
            at += 1
    return spans


def snippet(text: str, terms: Sequence[str], analyzer: TextAnalyzer) -> tuple[Piece, ...]:
    """About SNIPPET_CHARS of text around the first place it holds one of terms (folded), each place marked; the start of
    text when it holds none."""
    folded, origin = _folded(text, analyzer)
    spans = [(origin[start], origin[end - 1] + 1) for start, end in _found(folded, terms)]
    first = max(0, spans[0][0] - BEFORE_FIRST) if spans else 0
    last = min(len(text), first + SNIPPET_CHARS)
    pieces = [Piece(CUT)] if first else []
    at = first
    for start, end in spans:
        if start >= last:
            break
        if start > at:
            pieces.append(Piece(text[at:start]))
        pieces.append(Piece(text[start:end], marked=True))
        at = end
    if at < last:
        pieces.append(Piece(text[at:last]))
    if max(at, last) < len(text):
        pieces.append(Piece(CUT))
    return tuple(pieces)
