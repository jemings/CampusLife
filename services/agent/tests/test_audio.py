"""How a decoded segment is cut into the pieces that are transcribed (#8 decision 1): each piece 30 to 60 seconds,
cut at the quietest place the span allows, so the Hub, not the provider, sets the time each piece's text was said."""

import pytest
from audio_files import frames, pcm, played_ms, wav

from campuslife_hub.audio import LONGEST_MS, SHORTEST_MS, WINDOW_MS, NotPcm, cut_points, pieces


def even(total_ms, level=100):
    return [level] * (total_ms // WINDOW_MS)


def test_the_bounds_are_as_decided():
    assert (SHORTEST_MS, LONGEST_MS, WINDOW_MS) == (30_000, 60_000, 20)


def test_a_segment_is_cut_in_the_quietest_window_between_thirty_and_sixty_seconds_into_each_piece():
    loudness = even(150_000)
    loudness[1000] = 0  # 20 s in: too early to cut at
    loudness[2000] = 0
    loudness[4750] = 0

    assert cut_points(loudness, 150_000) == [0, 40_010, 95_010, 150_000]


def test_where_nothing_is_quieter_a_piece_runs_as_long_as_it_may():
    assert cut_points(even(150_000), 150_000) == [0, 60_000, 120_000, 150_000]


def test_no_cut_leaves_a_last_piece_shorter_than_thirty_seconds():
    """61 s: a cut as late as 60 s would leave 1 s, so the cut comes no later than 31 s."""
    assert cut_points(even(61_000), 61_000) == [0, 31_000, 61_000]


@pytest.mark.parametrize("total_ms", [0, 1_000, 60_000])
def test_a_segment_no_longer_than_sixty_seconds_is_one_piece(total_ms):
    assert cut_points(even(total_ms), total_ms) == [0, total_ms]


def test_pieces_are_wav_files_of_the_segments_own_samples_from_cut_to_cut(tmp_path):
    decoded = tmp_path / "decoded.wav"
    decoded.write_bytes(wav([(45_000, True), (1_000, False), (45_000, True)]))

    cut = pieces(decoded)

    assert [(piece.start_ms, piece.end_ms) for piece in cut] == [(0, 45_990), (45_990, 91_000)]
    assert [played_ms(piece.wav) for piece in cut] == [45_990, 45_010]
    assert [piece.duration_ms for piece in cut] == [45_990, 45_010]
    assert b"".join(frames(piece.wav) for piece in cut) == pcm([(45_000, True), (1_000, False), (45_000, True)])


def test_a_silent_or_empty_segment_still_comes_out_whole(tmp_path):
    decoded = tmp_path / "decoded.wav"
    decoded.write_bytes(wav([(70_000, False)]))
    assert [(piece.start_ms, piece.end_ms) for piece in pieces(decoded)] == [(0, 40_000), (40_000, 70_000)]

    decoded.write_bytes(wav([]))
    assert pieces(decoded) == []


@pytest.mark.parametrize("options", [{"rate": 44_100}, {"channels": 2}, {"width": 1}], ids=["44.1 kHz", "stereo", "8-bit"])
def test_audio_other_than_the_decoders_16_khz_mono_pcm_is_refused(tmp_path, options):
    decoded = tmp_path / "decoded.wav"
    decoded.write_bytes(wav([(1_000, True)], **options))

    with pytest.raises(NotPcm):
        pieces(decoded)


def test_what_is_not_a_wav_file_is_refused(tmp_path):
    decoded = tmp_path / "decoded.wav"
    decoded.write_bytes(b"not a wav file")

    with pytest.raises(NotPcm):
        pieces(decoded)
