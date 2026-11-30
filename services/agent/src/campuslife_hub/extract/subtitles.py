"""The subtitles extractor (#13): SRT, WebVTT and SAMI, each cue a cue block citing its time in the file (media_time
anchored by the subtitle file's own Blob, D33), with the standard library only.

The bytes decode as text.decode does, so a CP949 SRT or SAMI file and a WebVTT file with a BOM read alike. SRT and
WebVTT are read as one format: a cue is the lines between blank lines (counted by lines.lines) whose timing line,
[hours:]minutes:seconds,milliseconds --> the same, a WebVTT cue's settings after it, comes after an optional
identifier and before its text; WebVTT's header, NOTE, STYLE and REGION blocks are not cues. A SAMI cue is what a
SYNC tag holds up to the next SYNC tag, from its Start to the next Start that reads (to its own Start when none
does), a line break wherever it says <br> and nowhere else, as HTML shows it. A cue's tags are taken out and its character
references that a semicolon ends read (&amp; but not the &not of &notes, which HTML's legacy names would read); a
cue left with no text is no block. A cue whose time does not read (no timing line, minutes or seconds past 59, an end
before its start, a time an int64 of milliseconds cannot hold) is left out with a malformed_cues warning, the rest
read. A file longer than max_text_chars characters can take is read only that far, partial with limit_reached, as
are cues past max_blocks. A blank-line group (SRT, WebVTT) of more than max_text_chars characters, its lines with
their line ends, or a SAMI SYNC's markup of more, is not gathered: it holds no cue a body could, and reading stops
there, the cues before it kept, partial with limit_reached. A WebVTT NOTE, STYLE or REGION block counts alike.
"""

from __future__ import annotations

import html
import re
from collections.abc import Iterable, Iterator, Mapping
from html.entities import html5
from pathlib import Path

from .document import LIMIT_REACHED, REPLACED_CHARACTERS, Outline
from .extracted import Extracted
from .limits import Limits
from .lines import LINE_END, lines
from .text import MAX_BYTES_PER_CHAR, decode, head

VERSION = "1"
LIMITS = Limits()
"""The default bounds. Measured (local, Linux, CPython 3.12, 2026-12-01, the real child under RLIMIT_AS at mem_bytes
on synthetic files, 5 runs each: median, range in brackets, peak RSS): 49 MiB of a million SRT cues stopped at
max_blocks in 0.16 s [0.16-0.17], 137 MiB. The worst shapes, each filling the byte budget: one SRT cue of 10.6
million "ab" lines stopped at max_text_chars in 0.44 s [0.43-0.44], 223 MiB; 5.33 million of the shortest SAMI
SYNC tag, <sync>, read in 3.55 s [3.52-3.57], 940 MiB, which leaves mem_bytes some 8% to spare: were it to run out
(another platform's allocator), the job would end unsafe_input, and no subtitle file comes near the shape; one
SAMI cue of 5.3 million "ab<br>" lines stopped in 0.09 s [0.09-0.10], 110 MiB."""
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
REFERENCE = re.compile(r"&(?:([A-Za-z][A-Za-z0-9]{0,31})|#[0-9]{1,20}|#[xX][0-9A-Fa-f]{1,20});")
"""A character reference a semicolon ends; html.unescape alone also reads &not in &notes, as HTML's legacy names
allow. Its digits are bounded: int() refuses more than 4,300."""


class Malformed(ValueError):
    pass


class TooLong(Exception):
    """A cue whose lines, its timing line among them, or a SAMI cue whose markup passes max_text_chars, more than a
    body holds: reading stops before gathering more."""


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


def _character(found: re.Match) -> str:
    name = found.group(1)
    if name is None:
        return html.unescape(found.group())
    return html5.get(f"{name};", found.group())


def _text(numbered: Iterable[str]) -> str:
    """The cue's lines, each without its tags and with its character references read, blank ones left out."""
    shown = (REFERENCE.sub(_character, TAG.sub("", line)).strip() for line in numbered)
    return "\n".join(line for line in shown if line)


def _each_line(text: str) -> Iterator[str]:
    """lines.lines(text), one at a time."""
    start = 0
    for end in LINE_END.finditer(text):
        yield text[start:end.start()]
        start = end.end()
    if start < len(text):
        yield text[start:]


def _groups(text: str, bound: int) -> Iterator[list[str]]:
    group: list[str] = []
    size = 0
    for line in _each_line(text):
        if line.strip():
            group.append(line)
            size += len(line) + 1
            if size > bound:
                raise TooLong
        elif group:
            yield group
            group, size = [], 0
    if group:
        yield group


def _timed_cues(text: str, bound: int) -> Iterator[tuple[int, int, str] | None]:
    """(start, end, text) of each SRT or WebVTT cue, None for one whose time does not read."""
    for group in _groups(text, bound):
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
        yield start, end, _text(group[timing + 1:])


def _start(attributes: str) -> int | None:
    found = START.search(attributes)
    try:
        start = _number(found.group(1)) if found else None
    except Malformed:
        return None
    return start if start is not None and start <= MAX_MS else None


def _sami_cues(text: str, bound: int) -> Iterator[tuple[int, int, str] | None]:
    syncs = list(SYNC.finditer(text))
    starts = [_start(sync.group(1)) for sync in syncs]
    ends: list[int | None] = [None] * len(starts)
    following = None
    for index in range(len(starts) - 1, -1, -1):
        ends[index] = following
        if starts[index] is not None:
            following = starts[index]
    for index, sync in enumerate(syncs):
        start = starts[index]
        if start is None:
            yield None
            continue
        held = text[sync.end():syncs[index + 1].start() if index + 1 < len(syncs) else len(text)]
        if len(held) > bound:
            raise TooLong
        try:
            span = _span(start, start if ends[index] is None else ends[index])
        except Malformed:
            yield None
            continue
        yield *span, _text(lines(BREAK.sub("\n", SPACE.sub(" ", held))))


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
        result.warn(LIMIT_REACHED)
        result.partial = True
    try:
        for cue in (_sami_cues if params.get("format") == "sami" else _timed_cues)(text, limits.max_text_chars):
            if cue is None:
                result.warn(MALFORMED_CUES)
                continue
            start, end, shown = cue
            if shown and not outline.block("cue", shown, ref={"kind": "media_time", "start_ms": start, "end_ms": end}):
                break
    except TooLong:
        result.warn(LIMIT_REACHED)
        result.partial = True
    return result
