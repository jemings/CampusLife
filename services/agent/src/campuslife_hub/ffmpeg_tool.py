"""The ffmpeg the Hub decodes a recording's segments with (#8 decision 1): `serve --ffmpeg PATH` names it, and nothing
else does; the Hub looks for no installation of its own and downloads none.

At start the Hub asks it its version (probe_installed), once, isolated as a decode is. One that answers decodes each
segment to the 16 kHz mono 16-bit PCM WAV that audio.pieces cuts; one that cannot be started, fails or prints no
ffmpeg version is not used. Either way the registry records a line for it (JobRegistry.tool) that status shows, and
without one each segment's job is blocked, needs_conversion, until ffmpeg is set, the Hub started again and the job
retried.

A segment's bytes are the phone's and not trusted: ffmpeg reads only local files and only the formats a recorder
writes, so a segment that is a playlist or a concat list cannot make it read anything else, and a segment that
decodes to more than an hour stops there and is refused. An imported file longer than that is decoded a window of
at most an hour at a time (PR6d Fix 1), so no one decode is longer.
"""

from __future__ import annotations

import re
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Protocol

from . import isolate
from .extract import office
from .job_runner import ToolStatus

NAME = "ffmpeg"
PROBE_TIMEOUT_S = 30.0
DECODE_TIMEOUT_S = 300.0
"""Not measured (측정하지 않음): a segment is about five minutes, which ffmpeg decodes in seconds."""
MEM_BYTES = 1024 << 20
"""As LibreOffice gets (extract.office.LIMITS). On POSIX this bounds address space, which every thread of a
threaded ffmpeg reserves its stack and malloc arena in: ffmpeg 8 under 512 MiB could not start its filter graph's
threads (CI, 2026-12-07)."""
STDOUT_MAX_BYTES = 64 << 10
STDERR_CHARS = 200
LONGEST_DECODED_S = 3600
"""A segment is about five minutes; one that decodes to an hour is not a recorder's. It is also the longest window of
an imported file one decode makes, which bounds what a decode holds."""
DECODED_MAX_BYTES = LONGEST_DECODED_S * 16_000 * 2 + 4096
FORMATS = "mov,matroska,ogg,wav,mp3,aac,flac"
"""The containers a recorder writes: MPEG-4 (Android's AAC), Matroska/WebM, Ogg, WAV, MP3, ADTS AAC and FLAC."""
VERSION = re.compile(rb"^ffmpeg version (\S+)", re.MULTILINE)


class DecodeFailed(Exception):
    """ffmpeg made no PCM of the segment."""


class CannotStart(DecodeFailed):
    """The ffmpeg the probe found cannot be started any more: the segment is not at fault."""


class DecodeTimedOut(Exception):
    """ffmpeg did not finish within DECODE_TIMEOUT_S. A busy Hub can be that slow, so the segment is not known to be at
    fault: not a DecodeFailed, and the job runs again later."""


Window = tuple[int, int | None]
"""Where a decode starts in the file and how long it runs, in ms; a length of None runs to the file's end."""


class Decoder(Protocol):
    async def decode(self, source: Path, out: Path, work: Path, window: Window | None = None) -> None:
        """Decode the segment at source, or the window of it, to 16 kHz mono 16-bit PCM WAV at out, working in work;
        DecodeFailed if not, DecodeTimedOut when it ran out of time."""


def _seconds(ms: int) -> str:
    return f"{ms // 1000}.{ms % 1000:03d}"


def decode_command(tool: tuple[str, ...], source: Path, out: Path, window: Window | None = None) -> list[str]:
    """One decoder, filter and encoder thread each, so what a decode takes does not grow with the Hub's cores. A window
    is picked as the input is read (-ss and -t before -i)."""
    start, length = window or (0, None)
    picked = [*(["-ss", _seconds(start)] if start else []), *(["-t", _seconds(length)] if length is not None else [])]
    return [
        *tool, "-nostdin", "-hide_banner", "-loglevel", "error", "-filter_threads", "1",
        "-protocol_whitelist", "file", "-format_whitelist", FORMATS, "-threads", "1", *picked, "-i", str(source),
        "-map", "0:a:0", "-vn", "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", "-threads", "1", "-map_metadata", "-1", "-bitexact",
        "-fs", str(DECODED_MAX_BYTES), "-f", "wav", "-y", str(out),
    ]


def _stderr(ran: isolate.RunResult) -> str:
    return ran.stderr_tail.decode("utf-8", "replace").strip()[-STDERR_CHARS:]


@dataclass(frozen=True)
class FFmpeg:
    """An ffmpeg that said its version: the argv prefix that starts it, and that version."""

    tool: tuple[str, ...]
    version: str

    async def decode(self, source: Path, out: Path, work: Path, window: Window | None = None) -> None:
        try:
            ran = await isolate.run(
                decode_command(self.tool, source, out, window), stdin=None, timeout_s=DECODE_TIMEOUT_S, mem_bytes=MEM_BYTES,
                stdout_max_bytes=STDOUT_MAX_BYTES, cwd=work, env=office.tool_env(work),
            )
        except OSError as error:
            raise CannotStart(f"ffmpeg cannot be started: {error}") from None
        if ran.timed_out:
            raise DecodeTimedOut(f"ffmpeg did not decode the segment within {DECODE_TIMEOUT_S}s")
        if ran.exit_code != 0:
            raise DecodeFailed(f"ffmpeg exited {ran.exit_code}: {_stderr(ran)}")
        if not out.is_file():
            raise DecodeFailed("ffmpeg wrote no PCM")
        if out.stat().st_size >= DECODED_MAX_BYTES:
            raise DecodeFailed(f"the segment decodes to more than {LONGEST_DECODED_S} s")


@dataclass(frozen=True)
class Probed:
    """What the probe found: the ffmpeg to decode with, or None, and the line status shows of it."""

    tool: FFmpeg | None
    said: str

    @property
    def ready(self) -> bool:
        return self.tool is not None

    def status(self) -> ToolStatus:
        return ToolStatus(self.ready, self.said)


NOT_SET = Probed(None, "ffmpeg: not set, so recordings are not transcribed; serve --ffmpeg PATH names ffmpeg")


def _not_used(tool: tuple[str, ...], why: str) -> Probed:
    return Probed(None, f"ffmpeg at {' '.join(tool)} is not used, so recordings are not transcribed: {why}")


async def probe_installed(ffmpeg: Path | None) -> Probed:
    """The probe of the ffmpeg `serve --ffmpeg` names; NOT_SET for none. Whatever goes wrong leaves the Hub without
    it, saying why, and never stops it starting."""
    if ffmpeg is None:
        return NOT_SET
    tool = (str(ffmpeg),)
    with tempfile.TemporaryDirectory(prefix="campuslife-ffmpeg-", ignore_cleanup_errors=True) as scratch:
        work = Path(scratch).absolute()
        try:
            ran = await isolate.run(
                [*tool, "-version"], stdin=None, timeout_s=PROBE_TIMEOUT_S, mem_bytes=MEM_BYTES,
                stdout_max_bytes=STDOUT_MAX_BYTES, cwd=work, env=office.tool_env(work),
            )
        except OSError as error:
            return _not_used(tool, f"it cannot be started: {error}")
        except Exception as error:
            return _not_used(tool, f"-version could not be run: {type(error).__name__}: {error}")
    if ran.timed_out:
        return _not_used(tool, f"-version did not answer within {PROBE_TIMEOUT_S}s")
    if ran.exit_code != 0:
        return _not_used(tool, f"-version exited {ran.exit_code}: {_stderr(ran)}")
    found = VERSION.search(ran.stdout)
    if found is None:
        return _not_used(tool, "-version printed no ffmpeg version")
    version = found.group(1).decode("ascii", "replace")
    return Probed(FFmpeg(tool, version), f"ffmpeg {version} at {ffmpeg}: decodes recording segments for transcription")
