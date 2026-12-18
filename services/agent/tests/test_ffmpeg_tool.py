"""ffmpeg, the program the Hub decodes a recording's segments with (#8 decision 1, D31's probe): `serve --ffmpeg PATH`
names it, the Hub asks its version once at start, and runs it on a segment only to decode it to the 16 kHz mono PCM
the pieces are cut from. Without it a segment's job waits, needs_conversion, until it is set and the job retried.

The tests marked ffmpeg need ffmpeg on PATH and are skipped without it; CI's ubuntu job installs it and runs them with
CAMPUSLIFE_REQUIRE_FFMPEG=1, which fails them instead. The Hub never looks for ffmpeg and nothing here downloads it.
Every recording is synthetic.
"""

import os
import shutil
import subprocess
import sys
from pathlib import Path

import pytest
from audio_files import RATE, played_ms, wav

from campuslife_hub import ffmpeg_tool, pipelines
from campuslife_hub.audio import pieces
from campuslife_hub.lectures import NOTE, SEE, TRANSCRIBE


def test_a_hub_started_without_ffmpeg_says_so_and_still_plans_its_recordings():
    registry = pipelines.default_registry()

    status = registry.tools[ffmpeg_tool.NAME]
    assert not status.ready
    assert "serve --ffmpeg" in status.said
    assert {TRANSCRIBE, SEE, NOTE} <= registry.job_types


async def test_a_path_that_is_no_program_is_not_used_and_says_why(tmp_path):
    probed = await ffmpeg_tool.probe_installed(tmp_path / "ffmpeg")

    assert not probed.ready and probed.tool is None
    assert "cannot be started" in probed.said


@pytest.mark.skipif(sys.platform == "win32", reason="a shell script stands in for a program that answers wrongly")
async def test_a_program_that_answers_with_no_ffmpeg_version_is_not_used(tmp_path):
    impostor = tmp_path / "ffmpeg"
    impostor.write_text("#!/bin/sh\necho 'something else 1.0'\n", encoding="utf-8")
    impostor.chmod(0o755)

    probed = await ffmpeg_tool.probe_installed(impostor)

    assert not probed.ready
    assert "no ffmpeg version" in probed.said


async def test_no_path_given_is_not_set():
    assert await ffmpeg_tool.probe_installed(None) == ffmpeg_tool.NOT_SET


@pytest.fixture
def ffmpeg():
    found = shutil.which("ffmpeg")
    if found is None:
        if os.environ.get("CAMPUSLIFE_REQUIRE_FFMPEG"):
            pytest.fail("CAMPUSLIFE_REQUIRE_FFMPEG is set and no ffmpeg is on PATH")
        pytest.skip("no ffmpeg on PATH")
    return Path(found)


def encoded(ffmpeg: Path, source: Path, target: Path) -> Path:
    """source re-encoded by ffmpeg into target's format, as a phone's recorder would have written it."""
    subprocess.run([str(ffmpeg), "-nostdin", "-hide_banner", "-loglevel", "error", "-i", str(source), "-ac", "2", "-ar", "48000", str(target)],
                   check=True, timeout=120)
    return target


@pytest.mark.ffmpeg
async def test_a_real_ffmpeg_answers_the_probe_with_its_version(ffmpeg):
    probed = await ffmpeg_tool.probe_installed(ffmpeg)

    assert probed.ready
    assert probed.tool.version and probed.tool.version in probed.said
    assert probed.status().ready


@pytest.mark.ffmpeg
async def test_a_real_ffmpeg_decodes_an_aac_segment_to_the_pcm_the_pieces_are_cut_from(ffmpeg, tmp_path):
    source = tmp_path / "source.wav"
    source.write_bytes(wav([(45_000, True), (1_000, False), (45_000, True)]))
    segment = encoded(ffmpeg, source, tmp_path / "segment.m4a")
    probed = await ffmpeg_tool.probe_installed(ffmpeg)
    work = tmp_path / "work"
    work.mkdir()

    await probed.tool.decode(segment, work / "decoded.wav", work)
    cut = pieces(work / "decoded.wav")

    assert abs(played_ms((work / "decoded.wav").read_bytes()) - 91_000) < 200
    assert len(cut) == 2 and 45_000 <= cut[0].end_ms <= 46_500
    assert all(played_ms(piece.wav) == piece.duration_ms for piece in cut)


@pytest.mark.ffmpeg
async def test_a_real_ffmpeg_reads_a_wav_segment_too(ffmpeg, tmp_path):
    segment = tmp_path / "segment"
    segment.write_bytes(wav([(5_000, True)], rate=44_100))
    probed = await ffmpeg_tool.probe_installed(ffmpeg)

    await probed.tool.decode(segment, tmp_path / "decoded.wav", tmp_path)

    assert abs(played_ms((tmp_path / "decoded.wav").read_bytes()) - 5_000) < 50
    assert RATE == 16_000


@pytest.mark.ffmpeg
async def test_a_real_ffmpeg_decodes_a_window_of_a_file_and_the_last_window_to_its_end(ffmpeg, tmp_path):
    """An imported file longer than LONGEST_DECODED_S is decoded a window at a time (PR6d Fix 1): -ss and -t pick it."""
    source = tmp_path / "lecture.wav"
    source.write_bytes(wav([(12_000, True)], rate=44_100))
    probed = await ffmpeg_tool.probe_installed(ffmpeg)

    await probed.tool.decode(source, tmp_path / "middle.wav", tmp_path, (4_000, 5_000))
    await probed.tool.decode(source, tmp_path / "last.wav", tmp_path, (9_000, None))

    assert abs(played_ms((tmp_path / "middle.wav").read_bytes()) - 5_000) < 50
    assert abs(played_ms((tmp_path / "last.wav").read_bytes()) - 3_000) < 50


def test_a_window_is_picked_before_the_input_is_read():
    argv = ffmpeg_tool.decode_command(("ffmpeg",), Path("lecture"), Path("decoded.wav"), (3_600_000, 3_600_000))

    assert argv[argv.index("-ss") + 1] == "3600.000" and argv[argv.index("-t") + 1] == "3600.000"
    assert max(argv.index("-ss"), argv.index("-t")) < argv.index("-i")
    assert "-ss" not in ffmpeg_tool.decode_command(("ffmpeg",), Path("lecture"), Path("decoded.wav"), (0, None))


def test_a_decode_reads_only_local_files_in_a_recorders_formats():
    """What keeps a segment from making ffmpeg read anything else: both whitelists, given before the input."""
    argv = ffmpeg_tool.decode_command(("ffmpeg",), Path("segment"), Path("decoded.wav"))

    assert argv[argv.index("-protocol_whitelist") + 1] == "file"
    assert argv[argv.index("-format_whitelist") + 1] == ffmpeg_tool.FORMATS
    assert "concat" not in ffmpeg_tool.FORMATS.split(",") and "hls" not in ffmpeg_tool.FORMATS.split(",")
    assert max(argv.index("-protocol_whitelist"), argv.index("-format_whitelist")) < argv.index("-i")


async def test_a_decode_that_runs_past_its_time_says_so_apart_from_a_segment_that_cannot_be_decoded(tmp_path, monkeypatch):
    monkeypatch.setattr(ffmpeg_tool, "DECODE_TIMEOUT_S", 1.0)
    slow = ffmpeg_tool.FFmpeg((sys.executable, "-c", "import time; time.sleep(60)"), "slow")
    failing = ffmpeg_tool.FFmpeg((sys.executable, "-c", "import sys; sys.exit(1)"), "failing")

    with pytest.raises(Exception) as timed_out:
        await slow.decode(tmp_path / "segment", tmp_path / "decoded.wav", tmp_path)
    with pytest.raises(ffmpeg_tool.DecodeFailed) as failed:
        await failing.decode(tmp_path / "segment", tmp_path / "decoded.wav", tmp_path)

    assert type(timed_out.value).__name__ == "DecodeTimedOut" and not isinstance(timed_out.value, ffmpeg_tool.DecodeFailed)
    assert "exited 1" in str(failed.value)


@pytest.mark.ffmpeg
async def test_a_segment_that_is_a_concat_list_of_a_file_beside_it_is_not_followed(ffmpeg, tmp_path):
    """concat's safe mode lets a relative name through, so only -format_whitelist keeps a segment from reading the
    Blob beside it."""
    (tmp_path / "beside").write_bytes(wav([(5_000, True)]))
    segment = tmp_path / "segment"
    segment.write_text("ffconcat version 1.0\nfile 'beside'\n", encoding="utf-8")
    probed = await ffmpeg_tool.probe_installed(ffmpeg)

    with pytest.raises(ffmpeg_tool.DecodeFailed):
        await probed.tool.decode(segment, tmp_path / "decoded.wav", tmp_path)


@pytest.mark.ffmpeg
async def test_a_segment_that_is_a_playlist_is_not_followed_to_the_files_it_names(ffmpeg, tmp_path):
    """A segment written as a playlist, or as a concat list naming another file by its absolute path, decodes to
    nothing. ffmpeg refuses both before the whitelists matter: it does not open a playlist under this name, and concat's
    safe mode refuses an absolute path. The whitelists themselves are held by the argv test and the relative concat
    list."""
    elsewhere = tmp_path / "elsewhere.wav"
    elsewhere.write_bytes(wav([(5_000, True)]))
    probed = await ffmpeg_tool.probe_installed(ffmpeg)

    for name, text in [
        ("playlist", f"#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXTINF:5.0,\n{elsewhere.as_uri()}\n#EXT-X-ENDLIST\n"),
        ("concat", f"ffconcat version 1.0\nfile '{elsewhere}'\n"),
    ]:
        segment = tmp_path / name
        segment.write_text(text, encoding="utf-8")
        with pytest.raises(ffmpeg_tool.DecodeFailed):
            await probed.tool.decode(segment, tmp_path / f"{name}.wav", tmp_path)
        assert not (tmp_path / f"{name}.wav").exists() or (tmp_path / f"{name}.wav").stat().st_size == 0
