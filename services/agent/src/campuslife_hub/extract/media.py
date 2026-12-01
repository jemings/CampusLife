"""The media extractor (#13 decisions 1 and 4): what the container of an audio or video file says of it, one media_info
block citing the file (document), read with the standard library and tinytag and never held whole.

An ISO base media file (params format iso: MP4, M4A, MOV, 3GP and the like) is read by its boxes, each header read
from the file and the body passed over by seeking, along one path only: ftyp at the top, then moov, its mvhd (the
file's duration), and each trak's mdia, with its mdhd (the track's duration and language), hdlr (what it carries)
and minf/stbl/stsd (its first sample entry: the codec, an audio track's sample rate and channels, a video track's
size). A box nested anywhere else is never opened, so nesting goes no deeper than that path; past max_boxes boxes
read, the file is unsafe_input. The top level is read up to the moov and no further, so what follows it (a mdat cut
short, say) is not looked at. A box of size 0 runs to the end of its parent, as the format has it. A box shorter
than its header or running past its parent's end (the file's, at the top), a file without ftyp first, and one with
no moov, are corrupt; but a file whose brands say it is an AVIF image has no moov to read and is one media_info
with no tracks. A track of another handler than audio, video or subtitles (tmcd, hint, meta) is left out.

ADTS (format adts), raw AAC, is read frame header by frame header to its end or its first byte that starts no
frame, so a tag after the frames ends nothing; a file whose first frame does not read is corrupt. A file identify
calls MP3 because it starts with an ID3v2 tag is read as ADTS when ADTS follows the tag. Each frame holds
1,024 samples per raw data block. MP3 (format mp3) and WAV (format wav) are read by tinytag (MIT, pure Python), an
MP3's duration as tinytag estimates it from its first frames; whatever tinytag fails on is corrupt, but memory
running out is that, not a bad file, and a file tinytag spends its read budget on (tinytag_read_bytes) is one audio
track it states nothing of. A file without a container of tracks has one audio track.

The payload follows the contract (artifact/body media_info_payload): a duration is absent when the container does
not state it (0, as a fragmented MP4's mvhd has, or all ones), a timescale is 0, or it passes an int64 of
milliseconds; a codec is the sample entry's four characters when they are printable ASCII, the spaces at their
ends trimmed; a language is the mdhd's ISO 639-2/T code, absent for und and for a QuickTime numeric code; a sample
rate, channel count, width or height of 0 is absent. A QuickTime sound description of version 2 keeps its rate and
channels where this reader does not look, so they are absent.
"""

from __future__ import annotations

import io
import struct
from collections.abc import Iterator, Mapping
from dataclasses import dataclass
from pathlib import Path
from typing import BinaryIO

from tinytag import TinyTag, TinyTagException

from .document import Outline
from .extracted import Extracted
from .limits import Limits, MiB
from .protocol import Refused, Status

VERSION = "1"
MAX_MS = (1 << 63) - 1
HANDLERS = {b"vide": "video", b"soun": "audio", b"sbtl": "subtitle", b"subt": "subtitle", b"text": "subtitle", b"clcp": "subtitle"}
"""A track's handler_type and what the track carries; a track of any other handler is left out."""
IMAGE_BRANDS = frozenset({b"avif"})
"""An ISO file of one of these brands is an image (identify leaves HEIF's own brands to image/heic)."""
ADTS_RATES = (96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
ADTS_HEADER = 7
ID3_HEADER = 10
ID3_FOOTER = 0x10
SMALL_BOX = 256
"""What of a box this reader reads: every field it reads lies in a box's first bytes."""


@dataclass(frozen=True)
class MediaLimits(Limits):
    max_boxes: int = 100_000
    """Boxes an ISO file's walk reads before it is unsafe_input. A track takes some 10 on the path this reader walks;
    99,900 boxes before a moov read in 0.07 s and 19 MiB (local, Linux, CPython 3.12, 2026-12-01, the real child,
    synthetic, 5 runs)."""
    tinytag_read_bytes: int = 64 * MiB
    """The bytes tinytag reads of an MP3 or a WAV, whatever the file's size: past them it reads the end of the file,
    and the file is one audio track it states nothing of. A sound file states what tinytag reports in its first frames
or chunks; only junk reads on. Measured as max_boxes was: 512 MiB of 0xFF after an ID3 header, which tinytag scans
for a frame (its slowest read, some 4 MiB of the file a second), ended at the budget in 5.73 s [5.59-5.77]; 512 MiB
of empty WAV chunks in 2.72 s [2.68-2.75]; a two-hour MP3 at 320 kbit/s (280 MiB of frames) and a 3 GiB WAV stated
their length in 0.04 s. A bound on the file's size instead lost such long recordings."""


LIMITS = MediaLimits(input_max_bytes=64 * 1024 * MiB)
"""input_max_bytes binds no memory here, since the reader holds a box or a frame header at a time; it is set past any
lecture recording. Measured as max_boxes was: a sparse 4 GiB MP4 with its moov after the mdat read in 0.04 s and 19
MiB. ADTS costs a seek and a read a frame: 16 MiB of the shortest frames possible, 7-byte headers alone, took 0.57 s
[0.57-0.58], so such a file past some 3 GiB meets timeout_s and is unsafe_input; a real frame is hundreds of bytes,
a two-hour recording some 340,000 of them."""


def _corrupt(reason: str) -> Refused:
    return Refused(Status.CORRUPT, reason)


def _ms(duration: int, timescale: int) -> int | None:
    if timescale == 0 or duration in (0, 0xFFFFFFFF, 0xFFFFFFFFFFFFFFFF):
        return None
    ms = duration * 1000 // timescale
    return ms if ms <= MAX_MS else None


class _Walk:
    def __init__(self, source: BinaryIO, limits: MediaLimits):
        self._source = source
        self._left = limits.max_boxes

    def boxes(self, start: int, end: int) -> Iterator[tuple[bytes, int, int]]:
        """(type, body start, end) of each box from start to end."""
        at = start
        while at < end:
            self._left -= 1
            if self._left < 0:
                raise Refused(Status.UNSAFE_INPUT, "more boxes than max_boxes")
            header = self._read(at, min(16, end - at))
            if len(header) < 8:
                raise _corrupt("a box header runs past the end of its parent")
            size, kind = struct.unpack(">I4s", header[:8])
            body = at + 8
            if size == 1:
                if len(header) < 16:
                    raise _corrupt("a box header runs past the end of its parent")
                size, body = struct.unpack(">Q", header[8:16])[0], at + 16
            elif size == 0:
                size = end - at
            if size < body - at:
                raise _corrupt("a box shorter than its header")
            if at + size > end:
                raise _corrupt("a box runs past the end of its parent")
            yield kind, body, at + size
            at += size

    def children(self, span: tuple[int, int] | None) -> dict[bytes, tuple[int, int]]:
        """The first box of each type in span, read once."""
        found: dict[bytes, tuple[int, int]] = {}
        for kind, body, end in self.boxes(*span) if span is not None else ():
            found.setdefault(kind, (body, end))
        return found

    def head(self, start: int, end: int) -> bytes:
        return self._read(start, min(SMALL_BOX, end - start))

    def _read(self, at: int, size: int) -> bytes:
        self._source.seek(at)
        return self._source.read(size)


def _unpacked(form: str, data: bytes, offset: int) -> tuple:
    if len(data) < offset + struct.calcsize(form):
        raise _corrupt("a box is shorter than its fields")
    return struct.unpack_from(form, data, offset)


def _duration_of(header: bytes) -> tuple[int | None, int]:
    """The duration (ms) and the offset past it of an mvhd or mdhd body."""
    if header[:1] == b"\x01":
        timescale, duration = _unpacked(">IQ", header, 20)
        return _ms(duration, timescale), 32
    timescale, duration = _unpacked(">II", header, 12)
    return _ms(duration, timescale), 20


def _language(packed: int) -> str | None:
    """A QuickTime Macintosh language number is below 0x400, so its first letter is no letter."""
    code = "".join(chr(((packed >> shift) & 0x1F) + 0x60) for shift in (10, 5, 0))
    return code if code.isascii() and code.isalpha() and code.islower() and code != "und" else None


def _codec(kind: bytes) -> str | None:
    if not all(0x20 <= byte <= 0x7E for byte in kind):
        return None
    return kind.decode("ascii").strip(" ") or None


def _sample_entry(walk: _Walk, stsd: tuple[int, int], carries: str, track: dict) -> None:
    (count,) = _unpacked(">I", walk.head(*stsd), 4)
    entry = next(walk.boxes(stsd[0] + 8, stsd[1]), None) if count else None
    if entry is None:
        return
    kind, body, end = entry
    if (codec := _codec(kind)) is not None:
        track["codec"] = codec
    fields = walk.head(body, end)
    if carries == "audio" and len(fields) >= 28:
        version, channels, rate = struct.unpack_from(">H6xH6xI", fields, 8)
        if version != 2 and channels:
            track["channels"] = channels
        if version != 2 and rate >> 16:
            track["sample_rate"] = rate >> 16
    elif carries == "video" and len(fields) >= 28:
        width, height = struct.unpack_from(">HH", fields, 24)
        if width:
            track["width"] = width
        if height:
            track["height"] = height


def _track(walk: _Walk, trak: tuple[int, int]) -> dict | None:
    mdia = walk.children(walk.children(trak).get(b"mdia"))
    if b"hdlr" not in mdia:
        return None
    (handler,) = _unpacked(">4s", walk.head(*mdia[b"hdlr"]), 8)
    carries = HANDLERS.get(handler)
    if carries is None:
        return None
    track: dict = {"type": carries}
    if b"mdhd" in mdia:
        header = walk.head(*mdia[b"mdhd"])
        duration, past = _duration_of(header)
        if duration is not None:
            track["duration_ms"] = duration
        (packed,) = _unpacked(">H", header, past)
        if (language := _language(packed)) is not None:
            track["language"] = language
    stbl = walk.children(walk.children(mdia.get(b"minf")).get(b"stbl"))
    if b"stsd" in stbl:
        _sample_entry(walk, stbl[b"stsd"], carries, track)
    return track


def _iso(source: BinaryIO, limits: MediaLimits) -> dict:
    size = source.seek(0, 2)
    walk = _Walk(source, limits)
    brands: set[bytes] = set()
    for index, (kind, body, end) in enumerate(walk.boxes(0, size)):
        if index == 0:
            if kind != b"ftyp":
                raise _corrupt("an ISO media file starts with ftyp")
            head = walk.head(body, end)
            brands = {head[at:at + 4] for at in range(0, len(head) - 3, 4) if at != 4}
        elif kind == b"moov":
            return _movie(walk, body, end)
    if brands & IMAGE_BRANDS:
        return {"tracks": []}
    raise _corrupt("no moov box: no movie this reader can read")


def _movie(walk: _Walk, start: int, end: int) -> dict:
    payload: dict = {"tracks": []}
    for kind, body, box_end in walk.boxes(start, end):
        if kind == b"mvhd":
            duration, _ = _duration_of(walk.head(body, box_end))
            if duration is not None:
                payload["duration_ms"] = duration
        elif kind == b"trak" and (track := _track(walk, (body, box_end))) is not None:
            payload["tracks"].append(track)
    return {key: payload[key] for key in ("duration_ms", "tracks") if key in payload}


def _adts_header(header: bytes) -> tuple[int, int, int, int] | None:
    """(frame length, sample rate index, channel configuration, raw data blocks) of the frame header, or None."""
    if len(header) < ADTS_HEADER or header[0] != 0xFF or header[1] & 0xF6 != 0xF0:
        return None
    rate = (header[2] >> 2) & 0x0F
    channels = ((header[2] & 0x01) << 2) | (header[3] >> 6)
    length = ((header[3] & 0x03) << 11) | (header[4] << 3) | (header[5] >> 5)
    if rate >= len(ADTS_RATES) or length < ADTS_HEADER:
        return None
    return length, rate, channels, (header[6] & 0x03) + 1


def _adts(source: BinaryIO) -> dict:
    first = _adts_header(source.read(ADTS_HEADER))
    if first is None:
        raise _corrupt("the first ADTS frame does not read")
    length, rate, channels, blocks = first
    samples = 0
    while True:
        samples += 1024 * blocks
        source.seek(length - ADTS_HEADER, 1)
        found = _adts_header(source.read(ADTS_HEADER))
        if found is None:
            break
        length, _, _, blocks = found
    track: dict = {"type": "audio", "sample_rate": ADTS_RATES[rate]}
    if channels:
        track["channels"] = 8 if channels == 7 else channels
    track["duration_ms"] = samples * 1000 // ADTS_RATES[rate]
    return {"duration_ms": track["duration_ms"], "tracks": [track]}


def _after_id3(source: BinaryIO) -> int | None:
    """Where the audio after an ID3v2 tag starts: its 10-byte header, the size it states (a synchsafe integer, 7 bits
    a byte) and a footer when its flags say so; None without a tag."""
    header = source.read(ID3_HEADER)
    if len(header) < ID3_HEADER or not header.startswith(b"ID3"):
        return None
    size = sum(byte << shift for byte, shift in zip(header[6:10], (21, 14, 7, 0), strict=True))
    return ID3_HEADER + size + (ID3_HEADER if header[5] & ID3_FOOTER else 0)


def _mpeg(source: BinaryIO, budget: int) -> dict:
    """An audio/mpeg file: ADTS after an ID3 tag (identify calls any file that starts with one MPEG audio), or else
    what tinytag reads."""
    start = _after_id3(source)
    if start is not None:
        source.seek(start)
        if _adts_header(source.read(ADTS_HEADER)) is not None:
            source.seek(start)
            return _adts(source)
    return _tagged(source, budget)


class _ReadBudget:
    """The file as tinytag is handed it: seek and tell over all of it, and reads that find its end once budget bytes
    were read. tinytag uses no more of a file object (read, seek, tell)."""

    def __init__(self, source: BinaryIO, budget: int):
        self._source = source
        self.left = budget

    def read(self, size: int | None = -1) -> bytes:
        data = self._source.read(self.left if size is None or size < 0 else min(size, self.left))
        self.left -= len(data)
        return data

    def seek(self, offset: int, whence: int = io.SEEK_SET) -> int:
        return self._source.seek(offset, whence)

    def tell(self) -> int:
        return self._source.tell()


def _tagged(source: BinaryIO, budget: int) -> dict:
    source.seek(0)
    view = _ReadBudget(source, budget)
    try:
        tag = TinyTag.get(file_obj=view, tags=False, duration=True)  # type: ignore[arg-type]
    except TinyTagException as error:
        if isinstance(error.__cause__, MemoryError):
            raise error.__cause__ from None
        if view.left == 0:
            return {"tracks": [{"type": "audio"}]}
        raise _corrupt(f"not an audio file tinytag reads: {type(error).__name__}") from None
    if view.left == 0:
        return {"tracks": [{"type": "audio"}]}
    track: dict = {"type": "audio"}
    if isinstance(tag.samplerate, int) and tag.samplerate > 0:
        track["sample_rate"] = tag.samplerate
    if isinstance(tag.channels, int) and tag.channels > 0:
        track["channels"] = tag.channels
    payload: dict = {"tracks": [track]}
    if isinstance(tag.duration, float) and 0 < tag.duration * 1000 <= MAX_MS:
        track["duration_ms"] = payload["duration_ms"] = round(tag.duration * 1000)
    return {key: payload[key] for key in ("duration_ms", "tracks") if key in payload}


def extract(path: Path, params: Mapping[str, object], limits: Limits) -> Extracted:
    if not isinstance(limits, MediaLimits):
        raise TypeError(f"the media extractor runs under MediaLimits, not {type(limits).__name__}")
    form = params.get("format")
    with open(path, "rb") as source:
        if form == "iso":
            payload = _iso(source, limits)
        elif form == "adts":
            payload = _adts(source)
        elif form == "mp3":
            payload = _mpeg(source, limits.tinytag_read_bytes)
        else:
            payload = _tagged(source, limits.tinytag_read_bytes)
    outline = Outline(limits)
    outline.block("media_info", None, payload=payload, ref={"kind": "document"})
    return outline.result
