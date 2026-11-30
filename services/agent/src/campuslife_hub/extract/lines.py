"""The lines of a text, as line_range counts them (D33): each ends at LF, CR LF or CR and at nothing else.

Not str.splitlines nor document.LINE_BREAK, which also break at VT, FF, U+001C to U+001E, U+0085, U+2028 and U+2029:
ast numbers Python's lines as this does, and so does an editor. Every reader that counts lines counts them here.
"""

from __future__ import annotations

import re

LINE_END = re.compile(r"\r\n|\r|\n")


def lines(text: str) -> list[str]:
    """The lines of text, line n at index n - 1; a line end at the very end of text starts no further line."""
    found = LINE_END.split(text)
    if found[-1] == "":
        found.pop()
    return found
