"""Synthetic recordings for the tests: 16 kHz mono 16-bit PCM WAV, as the Hub decodes a segment to, made of loud
spans (a square wave) and silent ones. Nobody speaks in them."""

from __future__ import annotations

import io
import wave

RATE = 16_000
LOUD = (b"\xe0\x2e" * 8 + b"\x20\xd1" * 8)
"""Sixteen samples of a square wave at +-12000."""


def pcm(spans: list[tuple[int, bool]], *, rate: int = RATE) -> bytes:
    """The samples of spans, each (milliseconds, loud), at rate."""
    out = bytearray()
    for ms, loud in spans:
        samples = ms * rate // 1000
        if loud:
            out += (LOUD * (samples // 16 + 1))[: samples * 2]
        else:
            out += b"\x00\x00" * samples
    return bytes(out)


def wav(spans: list[tuple[int, bool]], *, rate: int = RATE, channels: int = 1, width: int = 2) -> bytes:
    """A WAV file of spans; rate, channels and width other than the decoder's make one the splitter refuses."""
    samples = pcm(spans, rate=rate)
    if channels == 2:
        samples = b"".join(samples[i:i + 2] * 2 for i in range(0, len(samples), 2))
    if width == 1:
        samples = samples[::2]
    buffer = io.BytesIO()
    with wave.open(buffer, "wb") as out:
        out.setnchannels(channels)
        out.setsampwidth(width)
        out.setframerate(rate)
        out.writeframes(samples)
    return buffer.getvalue()


def played_ms(data: bytes) -> int:
    with wave.open(io.BytesIO(data), "rb") as read:
        assert (read.getnchannels(), read.getsampwidth(), read.getframerate()) == (1, 2, RATE)
        return read.getnframes() * 1000 // RATE


def frames(data: bytes) -> bytes:
    with wave.open(io.BytesIO(data), "rb") as read:
        return read.readframes(read.getnframes())
