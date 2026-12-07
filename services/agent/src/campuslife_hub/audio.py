"""How a decoded segment is cut into the pieces that are transcribed (#8 decision 1).

A segment is decoded to 16 kHz mono 16-bit PCM and cut into pieces of 30 to 60 seconds, each cut at the quietest
20 ms window the span allows, a pause rather than a word, so the Hub sets the time each piece's text was said
rather than the provider. Loudness is the sum of a window's absolute samples, every fourth one read.
"""

from __future__ import annotations

import io
import sys
import wave
from array import array
from collections.abc import Sequence
from dataclasses import dataclass
from pathlib import Path

RATE = 16_000
WINDOW_MS = 20
SHORTEST_MS = 30_000
LONGEST_MS = 60_000
STRIDE = 4
"""Every how many samples a window's loudness reads one."""
_PER_MS = RATE // 1000


class NotPcm(ValueError):
    """Audio that is not the 16 kHz mono 16-bit PCM WAV a segment decodes to."""


@dataclass(frozen=True)
class Piece:
    start_ms: int
    end_ms: int
    wav: bytes

    @property
    def duration_ms(self) -> int:
        return self.end_ms - self.start_ms


def cut_points(
    loudness: Sequence[int], total_ms: int, *, window_ms: int = WINDOW_MS, shortest_ms: int = SHORTEST_MS, longest_ms: int = LONGEST_MS,
) -> list[int]:
    """Where the pieces of a segment total_ms long start, and its end: each cut at the middle of the quietest window
    between shortest_ms and longest_ms after the one before, the latest of the equally quiet, and never where it
    would leave less than shortest_ms."""
    cuts = [0]
    while total_ms - cuts[-1] > longest_ms:
        start = cuts[-1]
        lo = start + shortest_ms
        hi = min(start + longest_ms, total_ms - shortest_ms)
        windows = range(lo // window_ms, min(hi // window_ms, len(loudness) - 1) + 1)
        quietest = min(windows, key=lambda index: (loudness[index], -index))
        cuts.append(min(max(quietest * window_ms + window_ms // 2, lo), hi))
    return [*cuts, total_ms]


def _samples(path: Path) -> array:
    try:
        with wave.open(str(path), "rb") as read:
            if (read.getnchannels(), read.getsampwidth(), read.getframerate(), read.getcomptype()) != (1, 2, RATE, "NONE"):
                raise NotPcm(f"{read.getnchannels()} channels of {8 * read.getsampwidth()} bits at {read.getframerate()} Hz, not 16 kHz mono 16-bit PCM")
            frames = read.readframes(read.getnframes())
    except (wave.Error, EOFError) as error:
        raise NotPcm(f"not a WAV file: {error}") from None
    samples = array("h")
    samples.frombytes(frames[: len(frames) - len(frames) % 2])
    if sys.byteorder == "big":
        samples.byteswap()
    return samples


def _wav(samples: array) -> bytes:
    if sys.byteorder == "big":
        samples = array("h", samples)
        samples.byteswap()
    buffer = io.BytesIO()
    with wave.open(buffer, "wb") as out:
        out.setnchannels(1)
        out.setsampwidth(2)
        out.setframerate(RATE)
        out.writeframes(samples.tobytes())
    return buffer.getvalue()


def pieces(path: Path) -> list[Piece]:
    """The pieces of the decoded segment at path, each a WAV file of its own samples; NotPcm for anything else."""
    samples = _samples(path)
    per_window = WINDOW_MS * _PER_MS
    loudness = [sum(map(abs, samples[at:at + per_window:STRIDE])) for at in range(0, len(samples), per_window)]
    cuts = cut_points(loudness, len(samples) // _PER_MS)
    at = [cut * _PER_MS for cut in cuts[:-1]] + [len(samples)]
    return [
        Piece(start, end, _wav(samples[first:last]))
        for start, end, first, last in zip(cuts, cuts[1:], at, at[1:], strict=False)
        if end > start
    ]
