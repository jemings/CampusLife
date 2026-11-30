"""The subtitles extractor (#13): SRT, WebVTT and SAMI, each cue a cue block citing its time in the file (media_time
anchored by the subtitle file's own Blob, D33), with the standard library only.

The bytes decode as text.decode does, so a CP949 SRT or SAMI file and a WebVTT file with a BOM read alike. SRT and
WebVTT are read as one format: a cue is the lines between blank lines (counted by lines.lines) whose timing line,
[hours:]minutes:seconds,milliseconds --> the same, a WebVTT cue's settings after it, comes after an optional
identifier and before its text; WebVTT's header, NOTE, STYLE and REGION blocks are not cues. A SAMI cue is what a
SYNC tag holds up to the next SYNC tag, from its Start to the next Start (to its own Start for the last), a line
break wherever it says <br> and nowhere else, as HTML shows it. A cue's tags are taken out and its character
references read; a cue left with no text is no block. A cue whose time does not read (no timing line, minutes or
seconds past 59, an end before its start, a time an int64 of milliseconds cannot hold) is left out with a
malformed_cues warning, the rest read. A file longer than max_text_chars characters can take is read only that
far, partial with limit_reached, as are cues past max_blocks.
"""

from __future__ import annotations

import html
import re
from collections.abc import Iterator, Mapping
from pathlib import Path

from .document import LIMIT_REACHED, REPLACED_CHARACTERS, Outline
from .extracted import Extracted
from .limits import Limits
from .lines import lines
from .text import MAX_BYTES_PER_CHAR, decode

VERSION = "1"
LIMITS = Limits()
"""The default bounds. Measured (local, Linux, CPython 3.12, 2026-12-01, the real child on a synthetic file, 5 runs:
median, range in brackets, peak RSS): 49 MiB of a million SRT cues stopped at max_blocks in 0.38 s [0.37-0.38],
258 MiB."""
MALFORMED_CUES = "malformed_cues"
MAX_MS = (1 << 63) - 1
"""The contract's int64."""
MAX_DIGITS = 20

TIME = r"(?:(\d+):)?(\d+):(\d+)[,.](\d{1,3})"
TIMING = re.compile(rf"\s*{TIME}\s*-->\s*{TIME}(?:\s.*)?")
NOT_CUES = re.compile(r"(WEBVTT|NOTE|STYLE|REGION)(\s|$)")
TAG = re.compile(r"<[^<>]*>")
"""Not <[^>]*>: from each of many < with no > it would scan to the end, quadratic in the line."""
SYNC = re.compile(r"<sync\b([^<>]*)>", re.IGNORECASE)
START = re.compile(r"""\bstart\s*=\s*["']?(\d+)["']?(?:[\s/]|$)""", re.IGNORECASE)
BREAK = re.compile(r"<br\b[^<>]*>", re.IGNORECASE)
SPACE = re.compile(r"\s+")


class Malformed(ValueError):
    pass


def _number(digits: str) -> int:
    """int() refuses a string of more than 4,300 digits; 19 already pass an int64."""
    if len(digits) > MAX_DIGITS:
        raise Malformed("a time past an int64 of milliseconds")
    return int(digits)


def _ms(hours: str | None, minutes: str, seconds: str, fraction: str) -> int:
    hours, minutes, seconds = _number(hours or "0"), _number(minutes), _number(seconds)
    if minutes > 59 or seconds > 59:
        raise Malformed("minutes or seconds past 59")
    ms = ((hours * 60 + minutes) * 60 + seconds) * 1000 + int(fraction.ljust(3, "0"))
    if ms > MAX_MS:
        raise Malformed("a time past an int64 of milliseconds")
    return ms


def _span(start: int, end: int) -> tuple[int, int]:
    if end < start:
        raise Malformed("an end before its start")
    return start, end


def _text(raw: str) -> str:
    """The cue's lines, each without its tags and with its character references read, blank ones left out."""
    shown = (html.unescape(TAG.sub("", line)).strip() for line in lines(raw))
    return "\n".join(line for line in shown if line)


def _groups(numbered: list[str]) -> Iterator[list[str]]:
    group: list[str] = []
    for line in numbered:
        if line.strip():
            group.append(line)
        elif group:
            yield group
            group = []
    if group:
        yield group


def _timed_cues(text: str) -> Iterator[tuple[int, int, str] | None]:
    """(start, end, text) of each SRT or WebVTT cue, None for one whose time does not read."""
    for group in _groups(lines(text)):
        timing = next((index for index, line in enumerate(group[:2]) if "-->" in line), None)
        if timing is None:
            if not NOT_CUES.match(group[0]):
                yield None
            continue
        found = TIMING.fullmatch(group[timing])
        try:
            if found is None:
                raise Malformed("no timing line")
            start, end = _span(_ms(*found.group(1, 2, 3, 4)), _ms(*found.group(5, 6, 7, 8)))
        except Malformed:
            yield None
            continue
        yield start, end, _text("\n".join(group[timing + 1:]))


def _sami_cues(text: str) -> Iterator[tuple[int, int, str] | None]:
    syncs = list(SYNC.finditer(text))
    starts: list[int | None] = []
    for sync in syncs:
        found = START.search(sync.group(1))
        try:
            start = _number(found.group(1)) if found else None
        except Malformed:
            start = None
        starts.append(start if start is not None and start <= MAX_MS else None)
    for index, sync in enumerate(syncs):
        start = starts[index]
        if start is None:
            yield None
            continue
        end = next((later for later in starts[index + 1:] if later is not None), start)
        held = text[sync.end():syncs[index + 1].start() if index + 1 < len(syncs) else len(text)]
        try:
            span = _span(start, end)
        except Malformed:
            yield None
            continue
        yield *span, _text(BREAK.sub("\n", SPACE.sub(" ", held)))


def extract(path: Path, params: Mapping[str, object], limits: Limits) -> Extracted:
    budget = limits.max_text_chars * MAX_BYTES_PER_CHAR
    with open(path, "rb") as source:
        data = source.read(budget + 1)
    cut = len(data) > budget
    text, replaced = decode(data[:budget], final=not cut)
    outline = Outline(limits)
    result = outline.result
    if replaced:
        result.warn(REPLACED_CHARACTERS)
    if cut:
        result.warn(LIMIT_REACHED)
        result.partial = True
    for cue in (_sami_cues if params.get("format") == "sami" else _timed_cues)(text):
        if cue is None:
            result.warn(MALFORMED_CUES)
            continue
        start, end, shown = cue
        if shown and not outline.block("cue", shown, ref={"kind": "media_time", "start_ms": start, "end_ms": end}):
            break
    return result
