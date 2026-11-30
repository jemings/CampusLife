"""Outline (the extractor issues' common decision): where the blocks of a document go and when reading stops.

An extractor hands Outline its headings and blocks in reading order, and Outline owns what every document extractor
would otherwise repeat:
- the heading stack and each block's doc_path: a heading closes the headings of its level and deeper, and a block's
  block_index counts the blocks under the last heading of its heading_path, from 0. A block that names its own ref
  (a PDF page, a slide) is not counted there;
- cutting a block's text into blocks of at most max_block_text_chars, and a heading's to that length; a table is
  cut between its rows first;
- the text of a table and of a row's cells (the block vocabulary of artifact/body): rows joined by a line feed, cells
  by a tab, a tab or line break inside a cell written as a space (cell_text);
- stopping at max_blocks blocks or max_text_chars characters: the result is partial with a limit_reached warning, and
  every later call adds nothing.
"""

from __future__ import annotations

import re
from collections.abc import Mapping, Sequence

from .extracted import Extracted
from .limits import Limits

LIMIT_REACHED = "limit_reached"
OBJECTS_SKIPPED = "objects_skipped"
"""Images, drawings or embedded objects left out without a block."""
REPLACED_CHARACTERS = "replaced_characters"
"""What was not text was replaced with U+FFFD."""
LINE_BREAK = re.compile(r"\r\n|[\t\n\r\v\f\x1c-\x1e\x85\u2028\u2029]")
"""A tab or anything str.splitlines breaks a line at."""


def cell_text(text: str) -> str:
    return LINE_BREAK.sub(" ", text)


def _pieces(text: str, size: int) -> list[str]:
    return [text[start:start + size] for start in range(0, len(text), size)] or [text]


class Outline:
    def __init__(self, limits: Limits):
        self.result = Extracted()
        self._limits = limits
        self._left = limits.max_text_chars
        self._headings: list[tuple[int, str]] = []
        self._counts = [0]
        """_counts[0]: blocks before the first heading; _counts[i + 1]: blocks under _headings[i]."""

    def heading(self, level: int, text: str, *, ref: Mapping[str, object] | None = None) -> bool:
        """A heading of level (1 the outermost) and its text, cut to max_block_text_chars, which the blocks under it
        name in their heading_path; ref as for block. A heading of blanks alone is left out and closes nothing. False
        once reading stopped."""
        if not text.strip():
            return True
        text = text[:self._limits.max_block_text_chars]
        while self._headings and self._headings[-1][0] >= level:
            self._headings.pop()
            self._counts.pop()
        if not self._add("heading", text, {"level": level}, ref):
            return False
        self._headings.append((level, text))
        self._counts.append(0)
        return True

    def block(
        self, block_type: str, text: str | None, *, payload: Mapping[str, object] | None = None, ref: Mapping[str, object] | None = None,
        payload_on_first_piece: bool = False,
    ) -> bool:
        """A block, cut into pieces of max_block_text_chars, each with the payload, or the first alone when
        payload_on_first_piece; ref is its Locator without v and blob, its doc_path when None. A block without text is
        one block. False once reading stopped."""
        pieces = [None] if text is None else _pieces(text, self._limits.max_block_text_chars)
        return all(
            self._add(block_type, piece, None if payload_on_first_piece and index else payload, ref)
            for index, piece in enumerate(pieces)
        )

    def whole(self, text: str) -> bool:
        """Whether text would go in as one block: neither cut into pieces nor cut short at max_text_chars."""
        return len(text) <= self._limits.max_block_text_chars and len(text) <= self._left

    def table(self, rows: Sequence[Sequence[str]], *, ref: Mapping[str, object] | None = None) -> bool:
        """A table of rows of cell texts, as table blocks of whole rows while a row fits in one; ref as for block. A
        table whose cells are all blank adds nothing. False once reading stopped."""
        lines = ["\t".join(cell_text(cell) for cell in row) for row in rows]
        if not any(line.strip() for line in lines):
            return True
        chunk: list[str] = []
        joined = -1
        for line in lines:
            if chunk and joined + 1 + len(line) > self._limits.max_block_text_chars:
                if not self.block("table", "\n".join(chunk), ref=ref):
                    return False
                chunk, joined = [], -1
            chunk.append(line)
            joined += 1 + len(line)
        return self.block("table", "\n".join(chunk), ref=ref)

    def _add(self, block_type: str, text: str | None, payload: Mapping[str, object] | None, ref: Mapping[str, object] | None) -> bool:
        if len(self.result.blocks) == self._limits.max_blocks or self._left == 0:
            return self.stop()
        cut = text is not None and len(text) > self._left
        block: dict = {"block_type": block_type}
        if text is not None:
            text = text[:self._left]
            self._left -= len(text)
            block["text"] = text
        if ref is None:
            ref = {"kind": "doc_path", "heading_path": [name for _, name in self._headings], "block_index": self._counts[-1]}
            self._counts[-1] += 1
        block["refs"] = [dict(ref)]
        if payload is not None:
            block["payload"] = dict(payload)
        self.result.blocks.append(block)
        return not cut or self.stop()

    def room(self) -> tuple[int, int]:
        """The blocks and the characters left before reading stops; neither is 0 until it stops."""
        return self._limits.max_blocks - len(self.result.blocks), self._left

    def stop(self) -> bool:
        """Stop reading at a limit of the extractor's own: partial with limit_reached, and every later call adds
        nothing. False, as a call that stops returns."""
        self._left = 0
        self.result.partial = True
        self.result.warn(LIMIT_REACHED)
        return False
