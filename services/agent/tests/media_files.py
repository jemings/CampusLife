"""Synthetic audio and video files, built in the test: ISO base media boxes, ADTS frames, MPEG audio frames and WAV."""

from __future__ import annotations

import io
import struct
import wave


def box(kind: bytes, *parts: bytes) -> bytes:
    body = b"".join(parts)
    return struct.pack(">I4s", 8 + len(body), kind) + body


def full(version: int = 0, flags: int = 0) -> bytes:
    return struct.pack(">I", (version << 24) | flags)


def packed_language(code: str) -> int:
    return sum((ord(letter) - 0x60) << shift for letter, shift in zip(code, (10, 5, 0), strict=True))


def mvhd(timescale: int, duration: int, version: int = 0) -> bytes:
    if version:
        return box(b"mvhd", full(1), bytes(16), struct.pack(">IQ", timescale, duration), bytes(80))
    return box(b"mvhd", full(0), bytes(8), struct.pack(">II", timescale, duration), bytes(80))


def mdhd(timescale: int, duration: int, language: int, version: int = 0) -> bytes:
    if version:
        return box(b"mdhd", full(1), bytes(16), struct.pack(">IQHH", timescale, duration, language, 0))
    return box(b"mdhd", full(0), bytes(8), struct.pack(">IIHH", timescale, duration, language, 0))


def hdlr(handler: bytes) -> bytes:
    return box(b"hdlr", full(0), bytes(4), handler, bytes(12), b"\0")


def audio_entry(codec: bytes = b"mp4a", channels: int = 2, rate: int = 48000, version: int = 0) -> bytes:
    return box(codec, bytes(6), struct.pack(">HHH", 1, version, 0), bytes(4), struct.pack(">HHHHI", channels, 16, 0, 0, rate << 16))


def video_entry(codec: bytes = b"avc1", width: int = 1280, height: int = 720) -> bytes:
    return box(codec, bytes(6), struct.pack(">H", 1), bytes(16), struct.pack(">HH", width, height), bytes(50))


def trak(handler: bytes, entry: bytes | None, timescale: int, duration: int, language: str | int = "und") -> bytes:
    code = packed_language(language) if isinstance(language, str) else language
    stsd = box(b"stsd", full(0), struct.pack(">I", 1 if entry else 0), entry or b"")
    stbl = box(b"stbl", stsd, box(b"stts", full(0), struct.pack(">I", 0)))
    mdia = box(b"mdia", mdhd(timescale, duration, code), hdlr(handler), box(b"minf", box(b"dinf"), stbl))
    return box(b"trak", box(b"tkhd", full(0), bytes(80)), mdia)


def ftyp(brand: bytes = b"isom", *compatible: bytes) -> bytes:
    return box(b"ftyp", brand, struct.pack(">I", 512), *(compatible or (brand, b"mp41")))


def movie(*traks: bytes, timescale: int = 1000, duration: int = 5_025_000) -> bytes:
    return box(b"moov", mvhd(timescale, duration), *traks)


LECTURE_TRAKS = (
    trak(b"vide", video_entry(), 30000, 150_750_000),
    trak(b"soun", audio_entry(), 48000, 241_199_040, "kor"),
    trak(b"sbtl", box(b"tx3g", bytes(40)), 1000, 5_025_000, "kor"),
    trak(b"tmcd", box(b"tmcd", bytes(20)), 30000, 150_750_000),
)
LECTURE_MP4 = ftyp() + movie(*LECTURE_TRAKS) + box(b"mdat", bytes(64))
"""A lecture recording: video, Korean audio, Korean subtitles and a timecode track, 1:23:45 long."""
LECTURE_PAYLOAD = {
    "duration_ms": 5_025_000,
    "tracks": [
        {"type": "video", "codec": "avc1", "duration_ms": 5_025_000, "width": 1280, "height": 720},
        {"type": "audio", "codec": "mp4a", "duration_ms": 5_024_980, "language": "kor", "sample_rate": 48000, "channels": 2},
        {"type": "subtitle", "codec": "tx3g", "duration_ms": 5_025_000, "language": "kor"},
    ],
}


def adts_frame(payload: int = 9, rate_index: int = 3, channels: int = 2) -> bytes:
    """One ADTS frame without a CRC: 48 kHz (index 3), 1,024 samples."""
    length = 7 + payload
    header = bytes([
        0xFF, 0xF1, (1 << 6) | (rate_index << 2) | (channels >> 2),
        ((channels & 3) << 6) | (length >> 11), (length >> 3) & 0xFF, ((length & 7) << 5) | 0x1F, 0xFC,
    ])
    return header + bytes(payload)


def mpeg_frames(count: int) -> bytes:
    """MPEG-1 layer III frames, 128 kbit/s at 44.1 kHz, joint stereo: 417 bytes and 1,152 samples each."""
    return (b"\xff\xfb\x90\x44" + bytes(413)) * count


def wav(seconds: int = 2, rate: int = 16000, channels: int = 1) -> bytes:
    out = io.BytesIO()
    with wave.open(out, "wb") as writer:
        writer.setnchannels(channels)
        writer.setsampwidth(2)
        writer.setframerate(rate)
        writer.writeframes(bytes(2 * channels * rate * seconds))
    return out.getvalue()
