"""The media extractor (#13 decisions 1 and 4): one media_info block of what an audio or video file's container says of
it, read without holding the file."""

import io
import struct
from dataclasses import replace

import pytest
from media_files import (
    LECTURE_MP4, LECTURE_PAYLOAD, LECTURE_TRAKS, adts_frame, audio_entry, box, ftyp, full, hdlr, mdhd, movie, mpeg_frames, mvhd,
    packed_language, trak, video_entry, wav,
)
from tinytag import ParseError

from campuslife_hub.extract import media
from campuslife_hub.extract.limits import Limits
from campuslife_hub.extract.protocol import Refused, Status

ISO = {"format": "iso"}


def read(tmp_path, data, params=ISO, limits=media.LIMITS):
    path = tmp_path / "media.bin"
    path.write_bytes(data)
    result = media.extract(path, params, limits)
    assert [(block["block_type"], "text" in block, block["refs"]) for block in result.blocks] == [("media_info", False, [{"kind": "document"}])]
    assert (result.warnings, result.partial) == ([], False)
    return result.blocks[0]["payload"]


def refused(tmp_path, data, params=ISO, limits=media.LIMITS):
    path = tmp_path / "media.bin"
    path.write_bytes(data)
    with pytest.raises(Refused) as caught:
        media.extract(path, params, limits)
    return caught.value.status


def tracks_of(tmp_path, *traks):
    return read(tmp_path, ftyp() + movie(*traks))["tracks"]


def test_a_lecture_recording_gives_its_duration_and_its_video_audio_and_subtitle_tracks(tmp_path):
    assert read(tmp_path, LECTURE_MP4) == LECTURE_PAYLOAD


def test_timecode_hint_and_metadata_tracks_are_left_out(tmp_path):
    entry = box(b"mp4a", bytes(28))

    assert tracks_of(tmp_path, *(trak(handler, entry, 1000, 1000) for handler in (b"tmcd", b"hint", b"meta", b"mdir"))) == []


def test_version_one_headers_give_64_bit_durations(tmp_path):
    long = 3 * 24 * 3600 * 90_000
    track = box(b"trak", box(b"mdia", mdhd(90_000, long, packed_language("eng"), version=1), hdlr(b"soun")))

    assert read(tmp_path, ftyp() + box(b"moov", mvhd(90_000, long, version=1), track)) == {
        "duration_ms": 3 * 24 * 3600 * 1000, "tracks": [{"type": "audio", "duration_ms": 3 * 24 * 3600 * 1000, "language": "eng"}],
    }


@pytest.mark.parametrize(("timescale", "duration"), [(1000, 0), (0, 5000), (1000, 0xFFFFFFFF)])
def test_a_duration_the_container_does_not_state_is_absent(tmp_path, timescale, duration):
    """A fragmented MP4's mvhd and mdhd hold 0; a timescale 0 states nothing; all ones is unknown."""
    track = trak(b"soun", audio_entry(), timescale, duration)

    assert read(tmp_path, ftyp() + box(b"moov", mvhd(timescale, duration), track)) == {
        "tracks": [{"type": "audio", "codec": "mp4a", "sample_rate": 48000, "channels": 2}],
    }


def test_a_64_bit_duration_of_all_ones_or_past_an_int64_of_milliseconds_is_absent(tmp_path):
    unknown = box(b"moov", mvhd(1, (1 << 64) - 1, version=1))
    too_long = box(b"moov", mvhd(1, 1 << 62, version=1))

    assert read(tmp_path, ftyp() + unknown) == read(tmp_path, ftyp() + too_long) == {"tracks": []}


@pytest.mark.parametrize(("language", "expected"), [("kor", {"language": "kor"}), ("und", {}), (0, {}), (3, {}), (0x3FF, {}), (0x7FFF, {})])
def test_a_language_is_the_iso_639_2_code_without_und_or_a_quicktime_number(tmp_path, language, expected):
    """A QuickTime file may hold a Macintosh language number (below 0x400) where an ISO file packs three letters."""
    assert tracks_of(tmp_path, trak(b"soun", None, 1000, 1000, language)) == [{"type": "audio", "duration_ms": 1000, **expected}]


@pytest.mark.parametrize(("codec", "expected"), [
    (b"raw ", {"codec": "raw"}), (b" ac3", {"codec": "ac3"}), (b"    ", {}), (b"mp\x004", {}), (b"\xa9mp4", {}), (b"mp4\x7f", {}),
])
def test_a_codec_is_the_sample_entry_type_trimmed_when_it_is_printable_ascii(tmp_path, codec, expected):
    track = tracks_of(tmp_path, trak(b"soun", audio_entry(codec), 1000, 1000))[0]

    assert {key: value for key, value in track.items() if key == "codec"} == expected


def test_a_zero_sample_rate_channel_count_width_or_height_is_absent(tmp_path):
    tracks = tracks_of(tmp_path, trak(b"soun", audio_entry(channels=0, rate=0), 1000, 1000), trak(b"vide", video_entry(width=0, height=0), 1000, 1000))

    assert tracks == [{"type": "audio", "codec": "mp4a", "duration_ms": 1000}, {"type": "video", "codec": "avc1", "duration_ms": 1000}]


@pytest.mark.parametrize(("size", "expected"), [(28, {"channels": 2, "sample_rate": 48000}), (27, {})])
def test_an_audio_sample_entry_names_its_rate_and_channels_only_when_it_holds_them(tmp_path, size, expected):
    """They end at the entry's 28th byte."""
    entry = audio_entry()
    cut = box(b"mp4a", entry[8:8 + size])

    assert tracks_of(tmp_path, trak(b"soun", cut, 1000, 1000)) == [{"type": "audio", "codec": "mp4a", "duration_ms": 1000, **expected}]


@pytest.mark.parametrize(("size", "expected"), [(28, {"width": 1280, "height": 720}), (27, {})])
def test_a_video_sample_entry_names_its_size_only_when_it_holds_it(tmp_path, size, expected):
    entry = video_entry()
    cut = box(b"avc1", entry[8:8 + size])

    assert tracks_of(tmp_path, trak(b"vide", cut, 1000, 1000)) == [{"type": "video", "codec": "avc1", "duration_ms": 1000, **expected}]


def test_a_version_2_sound_description_leaves_its_rate_and_channels_out(tmp_path):
    """QuickTime's version 2 keeps them in fields of its own; the version 0 places hold placeholders."""
    assert tracks_of(tmp_path, trak(b"soun", audio_entry(b"lpcm", version=2), 1000, 1000)) == [{"type": "audio", "codec": "lpcm", "duration_ms": 1000}]


def test_a_track_without_a_sample_description_or_a_handler_reads_what_it_holds(tmp_path):
    no_media = box(b"trak", box(b"tkhd", bytes(84)))
    no_handler = box(b"trak", box(b"mdia", mdhd(1000, 1000, packed_language("kor"))))
    no_header = box(b"trak", box(b"mdia", hdlr(b"vide")))

    assert tracks_of(tmp_path, no_media, no_handler, no_header, trak(b"soun", None, 1000, 1000)) == [
        {"type": "video"}, {"type": "audio", "duration_ms": 1000},
    ]


def test_a_sample_description_that_counts_an_entry_it_does_not_hold_names_no_codec(tmp_path):
    stsd = box(b"stsd", full(0), struct.pack(">I", 1))
    track = box(b"trak", box(b"mdia", hdlr(b"soun"), box(b"minf", box(b"stbl", stsd))))

    assert tracks_of(tmp_path, track) == [{"type": "audio"}]


def test_a_sample_description_of_no_entries_names_no_codec_whatever_follows_its_count(tmp_path):
    stsd = box(b"stsd", full(0), struct.pack(">I", 0), audio_entry())
    track = box(b"trak", box(b"mdia", hdlr(b"soun"), box(b"minf", box(b"stbl", stsd))))

    assert tracks_of(tmp_path, track) == [{"type": "audio"}]


def test_subtitle_handlers_are_subtitle_tracks(tmp_path):
    entry = box(b"tx3g", bytes(40))

    assert [track["type"] for track in tracks_of(tmp_path, *(trak(handler, entry, 1000, 1000) for handler in (b"sbtl", b"subt", b"text", b"clcp")))] == ["subtitle"] * 4


def test_a_box_of_size_0_runs_to_the_end_of_the_file(tmp_path):
    moov = movie(*LECTURE_TRAKS)

    assert read(tmp_path, ftyp() + struct.pack(">I", 0) + moov[4:]) == LECTURE_PAYLOAD


def test_a_box_of_size_1_takes_its_size_from_64_bits(tmp_path):
    mdat = struct.pack(">I4sQ", 1, b"mdat", 16 + 64) + bytes(64)

    assert read(tmp_path, ftyp() + mdat + movie(*LECTURE_TRAKS)) == LECTURE_PAYLOAD


def test_what_follows_the_moov_is_not_read(tmp_path):
    """An mdat cut short after the moov, as a recording stopped mid-write leaves it, does not spoil the movie."""
    assert read(tmp_path, ftyp() + movie(*LECTURE_TRAKS) + struct.pack(">I4s", 1 << 30, b"mdat")) == LECTURE_PAYLOAD


@pytest.mark.parametrize("data", [
    ftyp() + box(b"mdat", bytes(64)),
    ftyp() + box(b"free"),
    ftyp(),
], ids=["mdat only", "free only", "ftyp only"])
def test_a_file_without_a_moov_is_corrupt(tmp_path, data):
    assert refused(tmp_path, data) is Status.CORRUPT


def test_an_avif_image_has_no_tracks(tmp_path):
    """identify leaves AVIF to application/mp4; an image has a meta box where a movie has its moov."""
    assert read(tmp_path, ftyp(b"avif", b"avif", b"mif1", b"miaf") + box(b"meta", full(0)) + box(b"mdat", bytes(8))) == {"tracks": []}
    assert read(tmp_path, ftyp(b"mif1", b"mif1", b"avif") + box(b"meta", full(0))) == {"tracks": []}


@pytest.mark.parametrize("data", [
    movie(*LECTURE_TRAKS),
    box(b"free") + ftyp() + movie(),
    ftyp() + struct.pack(">I4s", 4, b"moov"),
    ftyp() + struct.pack(">I4sQ", 1, b"moov", 12),
    ftyp() + struct.pack(">I4s", 1, b"moov") + bytes(4),
    ftyp() + struct.pack(">I", 99) + b"moo",
    ftyp() + struct.pack(">I4s", 1000, b"moov") + bytes(100),
    ftyp() + box(b"moov", struct.pack(">I4s", 200, b"trak") + bytes(8)),
    ftyp() + box(b"moov", struct.pack(">I4s", 9, b"free")) + box(b"free"),
    ftyp() + movie(box(b"trak", box(b"mdia", struct.pack(">I4s", 8 + 4, b"hdlr") + bytes(4)))),
    ftyp() + movie(box(b"trak", box(b"mdia", hdlr(b"soun"), box(b"mdhd", full(0), bytes(8))))),
    ftyp() + movie(box(b"trak", box(b"mdia", hdlr(b"soun"), box(b"minf", box(b"stbl", box(b"stsd", full(0))))))),
    ftyp() + movie(box(b"trak", box(b"mdia", hdlr(b"soun"), box(b"minf", box(b"stbl", box(b"stsd", full(0), struct.pack(">I", 1), struct.pack(">I4s", 99, b"mp4a"))))))),
], ids=[
    "no ftyp", "ftyp not first", "size below the header", "largesize below its header", "largesize cut short", "header cut short",
    "past the end of the file", "past the end of its parent", "one byte past the end of its parent", "hdlr cut short", "mdhd cut short", "stsd cut short", "sample entry past its stsd",
])
def test_a_box_that_breaks_the_format_makes_the_file_corrupt(tmp_path, data):
    assert refused(tmp_path, data) is Status.CORRUPT


def test_past_max_boxes_the_file_is_unsafe(tmp_path):
    """The ftyp, the moov and its mvhd and trak, the trak's 2 boxes, its mdia's 3, minf's 2 and stbl's 2: 13 besides
    the free boxes."""
    limits = media.MediaLimits(max_boxes=50)
    track = trak(b"soun", None, 1000, 1000)

    assert read(tmp_path, ftyp() + box(b"free") * 37 + movie(track), limits=limits)["tracks"] == [{"type": "audio", "duration_ms": 1000}]
    assert refused(tmp_path, ftyp() + box(b"free") * 38 + movie(track), limits=limits) is Status.UNSAFE_INPUT
    assert refused(tmp_path, ftyp() + box(b"moov", box(b"udta") * 60), limits=limits) is Status.UNSAFE_INPUT


def test_boxes_nested_deeper_than_the_path_it_reads_are_never_opened(tmp_path):
    """Nesting past moov/trak/mdia/minf/stbl/stsd costs nothing: 100,000 levels of udta inside a moov are one box."""
    deep = b"".join(struct.pack(">I4s", 8 * (100_000 - level), b"udta") for level in range(100_000))

    assert read(tmp_path, ftyp() + box(b"moov", mvhd(1000, 1000), deep, trak(b"soun", None, 1000, 1000))) == {
        "duration_ms": 1000, "tracks": [{"type": "audio", "duration_ms": 1000}],
    }


def test_a_parameter_other_than_its_own_limits_is_a_mistake(tmp_path):
    path = tmp_path / "a.mp4"
    path.write_bytes(LECTURE_MP4)

    with pytest.raises(TypeError):
        media.extract(path, ISO, Limits())


ADTS = {"format": "adts"}


def test_adts_gives_the_duration_of_its_frames(tmp_path):
    """47 frames of 1,024 samples at 48 kHz."""
    assert read(tmp_path, adts_frame() * 47, ADTS) == {"duration_ms": 1002, "tracks": [{"type": "audio", "sample_rate": 48000, "channels": 2, "duration_ms": 1002}]}


def test_adts_reads_frames_to_the_first_that_does_not_start_one(tmp_path):
    """An ID3 tag after the frames, or bytes cut short, end the count."""
    assert read(tmp_path, adts_frame() * 47 + b"TAG" + bytes(125), ADTS)["duration_ms"] == 1002
    assert read(tmp_path, adts_frame() * 47 + adts_frame()[:5], ADTS)["duration_ms"] == 1002


def test_adts_counts_each_frame_s_raw_data_blocks_and_skips_a_crc(tmp_path):
    frame = bytearray(adts_frame(payload=11))
    frame[1] = 0xF0
    frame[6] = (frame[6] & 0xFC) | 1

    assert read(tmp_path, bytes(frame) * 10, ADTS)["duration_ms"] == 10 * 2048 * 1000 // 48000


@pytest.mark.parametrize(("channels", "expected"), [(1, {"channels": 1}), (6, {"channels": 6}), (7, {"channels": 8}), (0, {})])
def test_adts_channel_configuration_7_is_eight_channels_and_0_is_unstated(tmp_path, channels, expected):
    track = read(tmp_path, adts_frame(channels=channels) * 2, ADTS)["tracks"][0]

    assert {key: value for key, value in track.items() if key == "channels"} == expected


@pytest.mark.parametrize("data", [
    b"", b"\xff\xf1", b"ID3" + bytes(20), adts_frame(rate_index=13), adts_frame()[:3] + bytes([0, 0, 0x1F, 0xFC]), b"\xff\xfb" + adts_frame()[2:],
], ids=["empty", "header cut short", "not a frame", "reserved rate", "length below the header", "an mpeg layer"])
def test_adts_whose_first_frame_does_not_read_is_corrupt(tmp_path, data):
    assert refused(tmp_path, data, ADTS) is Status.CORRUPT


def id3(size, flags=0):
    """An ID3v2.4 header whose tag holds size bytes after it, a synchsafe integer of 7 bits a byte."""
    return b"ID3\x04\x00" + bytes([flags]) + bytes((size >> shift) & 0x7F for shift in (21, 14, 7, 0))


@pytest.mark.parametrize(("tag", "after"), [(id3(20) + bytes(20), b""), (id3(200, 0x10) + bytes(210), b""), (id3(20) + bytes(20), b"TAG" + bytes(125))], ids=[
    "a tag", "a tag with a footer", "a tag and an ID3v1 tag after the frames",
])
def test_adts_after_an_id3_tag_reads_as_adts(tmp_path, tag, after):
    """identify calls a file that starts with ID3 audio/mpeg; ADTS frames after the tag are still AAC."""
    assert read(tmp_path, tag + adts_frame(300) * 2000 + after, {"format": "mp3"}) == {
        "duration_ms": 42666, "tracks": [{"type": "audio", "sample_rate": 48000, "channels": 2, "duration_ms": 42666}],
    }


@pytest.mark.parametrize("data", [b"ID3", b"ID3\x04\x00\x00\x00\x00"], ids=["the magic alone", "short of a header"])
def test_a_file_too_short_for_an_id3_header_is_left_to_tinytag(tmp_path, data):
    assert read(tmp_path, data, {"format": "mp3"}) == {"tracks": [{"type": "audio"}]}


def test_mpeg_frames_after_an_id3_tag_read_through_tinytag(tmp_path):
    assert read(tmp_path, id3(20) + bytes(20) + mpeg_frames(200), {"format": "mp3"})["tracks"][0]["sample_rate"] == 44100


def junk(size):
    """An ID3 header and 0xFF after it: tinytag looks for a frame byte by byte, its slowest read."""
    return id3(0) + b"\xff" * size


def test_tinytag_stops_at_its_read_budget_and_the_file_is_one_audio_track(tmp_path):
    """tinytag reads junk at some 4 MiB/s, so a large file of it would run past timeout_s."""
    assert read(tmp_path, junk(1 << 20), {"format": "mp3"}, replace(media.LIMITS, tinytag_read_bytes=64 * 1024)) == {"tracks": [{"type": "audio"}]}


@pytest.mark.parametrize(("form", "data"), [("mp3", mpeg_frames(200)), ("wav", wav(seconds=3))])
def test_a_sound_file_is_read_whole_on_a_budget_of_its_first_frames(tmp_path, form, data):
    """A frame or a format chunk states what tinytag reports; the budget binds only what is no audio."""
    payload = read(tmp_path, data, {"format": form}, replace(media.LIMITS, tinytag_read_bytes=4096))

    assert payload == read(tmp_path, data, {"format": form}) and "duration_ms" in payload


@pytest.mark.parametrize(("form", "data", "budget"), [("mp3", mpeg_frames(200), 100), ("wav", wav(seconds=3), 30)], ids=[
    "frames tinytag would make a short length of", "a format chunk cut so tinytag fails",
])
def test_a_file_that_spends_the_budget_states_nothing(tmp_path, form, data, budget):
    """What tinytag makes of a file cut short is no fact of the file, nor is its failing there a corrupt file."""
    assert read(tmp_path, data, {"format": form}, replace(media.LIMITS, tinytag_read_bytes=budget)) == {"tracks": [{"type": "audio"}]}


def test_the_budget_view_reads_up_to_its_budget_and_seeks_over_the_whole_file():
    view = media._ReadBudget(io.BytesIO(bytes(range(100))), 10)

    assert (view.read(), view.read(5), view.left) == (bytes(range(10)), b"", 0)
    assert (view.seek(-1, io.SEEK_END), view.tell(), view.read(1)) == (99, 99, b"")


def test_adts_after_an_id3_tag_is_read_whatever_the_tinytag_budget(tmp_path):
    """The frame reader costs a seek a frame, not tinytag's scan."""
    data = id3(20) + bytes(20) + adts_frame(300) * 20

    assert read(tmp_path, data, {"format": "mp3"}, replace(media.LIMITS, tinytag_read_bytes=0))["tracks"][0]["sample_rate"] == 48000


def test_an_mp3_reads_through_tinytag(tmp_path):
    assert read(tmp_path, mpeg_frames(200), {"format": "mp3"}) == {
        "duration_ms": 5224, "tracks": [{"type": "audio", "sample_rate": 44100, "channels": 2, "duration_ms": 5224}],
    }


def test_a_wav_reads_through_tinytag(tmp_path):
    assert read(tmp_path, wav(seconds=2, rate=16000, channels=1), {"format": "wav"}) == {
        "duration_ms": 2000, "tracks": [{"type": "audio", "sample_rate": 16000, "channels": 1, "duration_ms": 2000}],
    }


def test_a_wav_of_no_samples_states_no_duration(tmp_path):
    assert read(tmp_path, wav(seconds=0), {"format": "wav"}) == {"tracks": [{"type": "audio", "sample_rate": 16000, "channels": 1}]}


def test_a_wav_without_a_format_chunk_states_nothing_but_one_audio_track(tmp_path):
    data = b"RIFF" + struct.pack("<I", 4 + 8 + 4) + b"WAVE" + b"data" + struct.pack("<I", 4) + bytes(4)

    assert read(tmp_path, data, {"format": "wav"}) == {"tracks": [{"type": "audio"}]}


@pytest.mark.parametrize(("data", "form"), [(b"RIFF\0\0\0\0AVI ", "wav"), (b"plain text, not audio", "mp3"), (b"", "wav")])
def test_what_tinytag_does_not_read_is_corrupt(tmp_path, data, form):
    assert refused(tmp_path, data, {"format": form}) is Status.CORRUPT


def test_memory_running_out_inside_tinytag_is_not_a_bad_file(tmp_path, monkeypatch):
    def out_of_memory(**_):
        try:
            raise MemoryError
        except MemoryError as error:
            raise ParseError(error) from error

    monkeypatch.setattr(media.TinyTag, "get", out_of_memory)
    path = tmp_path / "a.wav"
    path.write_bytes(wav())

    with pytest.raises(MemoryError):
        media.extract(path, {"format": "wav"}, media.LIMITS)
