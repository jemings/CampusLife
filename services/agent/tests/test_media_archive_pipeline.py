"""The registry the Hub serves with reads audio and video containers and ZIP archives end to end (#13 PR4): identify in
the child, refine, the media and archive extractors each in its own child under its own limits table, and a body
the contract takes."""

import hashlib
import io
import struct
import zipfile
from dataclasses import replace

import malicious_files as make
from extract_harness import TEST_LIMITS, hub_with, valid_body
from media_files import LECTURE_MP4, LECTURE_PAYLOAD, adts_frame, audio_entry, box, ftyp, movie, mpeg_frames, trak, wav
from test_capture_commit import blob_store, device

from campuslife_hub.extract import formats
from campuslife_hub.extract.extractors import ARCHIVE, MEDIA, TEXT
from campuslife_hub.extract.framework import IDENTIFY
from campuslife_hub.extract.limits import MiB
from campuslife_hub.extract.running import Answer, run_child
from campuslife_hub.jobs import JobState, OutcomeCode

__all__ = ["blob_store", "device"]

RECORDING = ftyp(b"isom") + movie(trak(b"soun", audio_entry(), 44100, 44100 * 90, "kor"), duration=90_000) + box(b"mdat", bytes(32))
"""A voice recording an encoder branded with the generic isom, not M4A."""
RECORDING_PAYLOAD = {"duration_ms": 90_000, "tracks": [{"type": "audio", "codec": "mp4a", "duration_ms": 90_000, "language": "kor", "sample_rate": 48000, "channels": 2}]}
MOV = ftyp(b"qt  ", b"qt  ") + movie(trak(b"soun", audio_entry(b"twos", channels=1, rate=22050), 22050, 22050 * 3), duration=3000)
ADTS = adts_frame() * 47
MP3 = mpeg_frames(200)
WAV = wav(seconds=2)
WEEK = "1주차/강의 노트.txt"
CODE = "1주차/과제.py"


def course_zip():
    """A Korean Windows archiver's ZIP: CP949 names without the UTF-8 flag; its stored b.txt fails its CRC."""
    names = [WEEK.encode("cp949"), CODE.encode("cp949")]
    placeholders = [f"{index:04d}".encode().ljust(len(name), b"~") for index, name in enumerate(names)]
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as written:
        written.writestr(placeholders[0].decode(), "정렬 노트".encode("cp949"))
        written.writestr(placeholders[1].decode(), b"x = 1\n")
        written.writestr(zipfile.ZipInfo("b.txt"), b"broken member")
        written.writestr("run.sh", b"#!/bin/sh\n")
    data = out.getvalue().replace(b"broken member", b"brokem member")
    for placeholder, name in zip(placeholders, names, strict=True):
        data = data.replace(placeholder, name)
    return data


COURSE_ZIP = course_zip()


def sha(data):
    return hashlib.sha256(data).hexdigest()


async def bodies_by_blob(hub):
    found = {}
    for artifact in await hub.artifacts("extraction"):
        body, _ = await hub.body(artifact)
        assert valid_body("artifact/extraction", body)
        assert all(ref["blob"] == body["blob"] for block in body["blocks"] for ref in block["refs"])
        found[body["blob"]] = body
    return found


def places(body):
    return [
        (block["block_type"], block.get("text"), block.get("payload"), {k: v for k, v in block["refs"][0].items() if k not in ("v", "blob")})
        for block in body["blocks"]
    ]


def media_info(payload):
    return [("media_info", None, payload, {"kind": "document"})]


async def test_the_served_registry_reads_recordings_and_archives_into_valid_bodies(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    files = [
        ("강의.mp4", LECTURE_MP4), ("녹음.m4a", RECORDING), ("clip.mov", MOV), ("강의.aac", ADTS), ("강의.mp3", MP3), ("강의.wav", WAV),
        ("실습.zip", COURSE_ZIP), (None, LECTURE_MP4 + b"\0"),
    ]
    capture = await hub.capture(*files)

    await hub.settle()

    assert sorted((job.job_type, job.state, job.outcome_code) for job in await hub.jobs() if job.job_type.startswith("extract.")) == [
        ("extract.archive", JobState.SUCCEEDED, OutcomeCode.PARTIAL), *[("extract.media", JobState.SUCCEEDED, None)] * 7,
    ]
    found = [await hub.attachment(attachment["id"]) for attachment in capture["attachments"]]
    assert [attachment["detected_mime"] for attachment in found] == [
        formats.MP4, formats.M4A, formats.MOV, formats.AAC, formats.MP3, formats.WAV, formats.ZIP, formats.ISO_MEDIA,
    ]
    assert [(await hub.db.read(lambda snap, each=each: hub.files.status(snap, each["id"]))).facts for each in found] == [()] * 8
    bodies = await bodies_by_blob(hub)
    assert places(bodies[sha(LECTURE_MP4)]) == places(bodies[sha(LECTURE_MP4 + b"\0")]) == media_info(LECTURE_PAYLOAD)
    assert places(bodies[sha(RECORDING)]) == media_info(RECORDING_PAYLOAD)
    assert places(bodies[sha(MOV)]) == media_info({"duration_ms": 3000, "tracks": [{"type": "audio", "codec": "twos", "duration_ms": 3000, "sample_rate": 22050, "channels": 1}]})
    assert places(bodies[sha(ADTS)]) == media_info({"duration_ms": 1002, "tracks": [{"type": "audio", "sample_rate": 48000, "channels": 2, "duration_ms": 1002}]})
    assert places(bodies[sha(MP3)]) == media_info({"duration_ms": 5224, "tracks": [{"type": "audio", "sample_rate": 44100, "channels": 2, "duration_ms": 5224}]})
    assert places(bodies[sha(WAV)]) == media_info({"duration_ms": 2000, "tracks": [{"type": "audio", "sample_rate": 16000, "channels": 1, "duration_ms": 2000}]})
    archive = bodies[sha(COURSE_ZIP)]
    assert places(archive) == [
        ("archive_listing", f"{WEEK}\n{CODE}\nb.txt\nrun.sh", {"executables": ["run.sh"]}, {"kind": "document"}),
        ("paragraph", "정렬 노트", None, {"kind": "archive_member", "member": [WEEK]}),
        ("code", "x = 1", None, {"kind": "archive_member", "member": [CODE]}),
    ]
    assert archive["warnings"] == [{"code": "member_unreadable"}]
    assert archive["extractor"]["version"] == ARCHIVE.version


async def test_a_recording_past_256_mib_is_identified_and_its_container_read(db, device, blob_store, tmp_path):
    """The moov after 300 MiB of media data, as a camera writes it: identify reads the head, the media extractor
    seeks past the mdat, and neither holds the file."""
    moov = movie(trak(b"soun", audio_entry(), 48000, 48000 * 5025), duration=5_025_000)
    mdat_size = 300 * MiB
    path = tmp_path / "lecture.mp4"
    with path.open("wb") as handle:
        handle.write(ftyp() + struct.pack(">I4s", mdat_size, b"mdat"))
        handle.truncate(len(ftyp()) + mdat_size)
        handle.seek(0, io.SEEK_END)
        handle.write(moov)
    hub = hub_with(db, blob_store, device, tmp_path, limits=None)
    capture = await hub.capture(("강의.mp4", path))

    await hub.settle()

    assert path.stat().st_size > 256 * MiB
    [read] = await hub.jobs("extract.media")
    assert (read.state, read.outcome_code) == (JobState.SUCCEEDED, None)
    [body] = (await bodies_by_blob(hub)).values()
    assert places(body) == media_info({"duration_ms": 5_025_000, "tracks": [{"type": "audio", "codec": "mp4a", "duration_ms": 5_025_000, "sample_rate": 48000, "channels": 2}]})
    assert (await hub.attachment(capture["attachments"][0]["id"]))["detected_mime"] == formats.MP4


async def test_a_container_that_breaks_the_format_ends_corrupt_and_one_past_the_box_limit_unsafe(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    no_moov = ftyp() + box(b"mdat", bytes(64))
    past_the_end = ftyp() + struct.pack(">I4s", 1000, b"moov") + bytes(16)
    many_boxes = ftyp() + box(b"free") * 100_001 + movie()
    no_frame = b"\xff\xf1" + bytes(64)
    """ADTS's sync word, which identify takes it by, before a frame length of 0."""
    await hub.capture(("a.mp4", no_moov), ("b.mp4", past_the_end), ("c.mp4", many_boxes), ("d.aac", no_frame))

    await hub.settle()

    outcomes = {job.inputs[0]: (job.state, job.outcome_code) for job in await hub.jobs("extract.media")}
    assert [outcomes[sha(data)] for data in (no_moov, past_the_end, many_boxes, no_frame)] == [
        (JobState.FAILED, OutcomeCode.CORRUPT), (JobState.FAILED, OutcomeCode.CORRUPT), (JobState.FAILED, OutcomeCode.UNSAFE_INPUT),
        (JobState.FAILED, OutcomeCode.CORRUPT),
    ]


async def test_a_hub_that_gains_these_readers_reads_the_files_it_already_holds(db, device, blob_store, tmp_path):
    before = hub_with(db, blob_store, device, tmp_path, base=(TEXT,))
    await before.runner.catch_up()
    await before.capture(("강의.mp4", LECTURE_MP4), ("녹음.m4a", RECORDING), (None, LECTURE_MP4 + b"\0"), ("강의.aac", ADTS), ("실습.zip", COURSE_ZIP))
    await before.settle()
    assert [job.job_type for job in await before.jobs() if job.job_type.startswith("extract.")] == []

    after = hub_with(db, blob_store, device, tmp_path, base=(TEXT, MEDIA, ARCHIVE))

    assert await after.runner.catch_up() == 5
    await after.settle()
    assert sorted(job.job_type for job in await after.jobs() if job.job_type.startswith("extract.") and job.state is JobState.SUCCEEDED) == [
        "extract.archive", *["extract.media"] * 4,
    ]


async def test_damaged_and_unsupported_members_leave_the_archive_partial_and_a_damaged_archive_corrupt(db, device, blob_store, tmp_path):
    """In the real child: a member that does not inflate, one of bzip2 or LZMA, and an inner archive zipfile cannot open
    are each listed and unreadable; an archive zipfile cannot open is corrupt from identify on."""
    def built(make_file, name):
        return make_file(tmp_path / name).read_bytes()

    text, listed, methods = built(make.broken_deflate, "t.zip"), make.broken_deflate(tmp_path / "b.zip", "notes.bin").read_bytes(), built(make.other_methods, "m.zip")
    versioned = built(make.needs_version, "v.zip")
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w") as written:
        written.writestr("inner.zip", versioned)
        written.writestr("a.txt", b"a")
    nested = out.getvalue()
    hub = hub_with(db, blob_store, device, tmp_path)
    await hub.capture(("t.zip", text), ("b.zip", listed), ("m.zip", methods), ("n.zip", nested), ("v.zip", versioned))

    await hub.settle()

    outcomes = {job.inputs[0]: (job.job_type, job.state, job.outcome_code) for job in await hub.jobs() if job.job_type in ("extract.archive", IDENTIFY)}
    read = ("extract.archive", JobState.SUCCEEDED, OutcomeCode.PARTIAL)
    assert [outcomes[sha(data)] for data in (text, listed, methods, nested, versioned)] == [
        read, read, read, read, (IDENTIFY, JobState.FAILED, OutcomeCode.CORRUPT),
    ]
    bodies = await bodies_by_blob(hub)
    assert [bodies[sha(data)]["warnings"] for data in (text, listed, methods, nested)] == [[{"code": "member_unreadable"}]] * 4
    assert bodies[sha(methods)]["blocks"][0]["text"] == "notes.txt\ndata.bin\nok.txt"


async def test_an_inner_archive_is_read_from_a_file_so_it_takes_no_memory_of_its_size(db, device, blob_store, tmp_path):
    """A 240 MiB inner archive under a 256 MiB child: held in memory it would leave the child no room."""
    inner_path, outer_path = tmp_path / "inner.zip", tmp_path / "outer.zip"
    with zipfile.ZipFile(inner_path, "w", zipfile.ZIP_STORED) as written:
        written.writestr("pad.bin", bytes(240 * MiB))
        written.writestr("노트.txt", "정렬 노트".encode())
    with zipfile.ZipFile(outer_path, "w", zipfile.ZIP_STORED) as written:
        written.write(inner_path, "inner.zip")
    hub = hub_with(db, blob_store, device, tmp_path, limits=replace(TEST_LIMITS, mem_bytes=256 * MiB))
    await hub.capture(("실습.zip", outer_path))

    await hub.settle()

    [read] = await hub.jobs("extract.archive")
    assert (read.state, read.outcome_code) == (JobState.SUCCEEDED, None)
    [body] = (await bodies_by_blob(hub)).values()
    assert places(body)[1:] == [("paragraph", "정렬 노트", None, {"kind": "archive_member", "member": ["inner.zip", "노트.txt"]})]


class FirstAttempt:
    attempts = 1


async def read_in_the_child(tmp_path, path, media_type, limits=MEDIA.limits):
    """The media extractor's payload for path, read in the real child."""
    request = {"op": "extract", "path": str(path), "entry": MEDIA.entry, "params": dict(MEDIA.accepts[media_type])}
    judged = await run_child(FirstAttempt(), request, limits, tmp_path / "work")
    assert isinstance(judged, Answer) and not judged.partial, judged
    [block] = judged.result["blocks"]
    return block["payload"]


MP3_320 = b"\xff\xfb\xe0\x44" + bytes(1040)
"""An MPEG-1 layer III frame at 320 kbit/s and 44.1 kHz: 1,044 bytes, 1,152 samples."""


async def test_a_two_hour_mp3_at_320_kbits_states_its_length(tmp_path):
    """Some 280 MiB: a length past any bound on the file's size, read in the few frames tinytag needs."""
    path = tmp_path / "lecture.mp3"
    frames = MP3_320 * 1024
    with path.open("wb") as written:
        for _ in range(7_340 * 44_100 // 1_152 // 1024):
            written.write(frames)

    payload = await read_in_the_child(tmp_path, path, formats.MP3)

    assert 7_300_000 < payload["duration_ms"] < 7_400_000
    assert payload["tracks"] == [{"type": "audio", "sample_rate": 44100, "channels": 2, "duration_ms": payload["duration_ms"]}]


async def test_a_three_gib_wav_states_its_length(tmp_path):
    """48 kHz, 24-bit stereo, a little over three hours; sparse, since tinytag reads only its chunk headers."""
    data = 3 << 30
    form = struct.pack("<4sIHHIIHH", b"fmt ", 16, 1, 2, 48000, 48000 * 6, 6, 24)
    path = tmp_path / "recording.wav"
    with path.open("wb") as written:
        written.write(b"RIFF" + struct.pack("<I", 4 + len(form) + 8 + data) + b"WAVE" + form + b"data" + struct.pack("<I", data))
        written.truncate(12 + len(form) + 8 + data)

    payload = await read_in_the_child(tmp_path, path, formats.WAV)

    assert payload["duration_ms"] == round(data / (48000 * 6) * 1000)
    assert payload["tracks"][0]["sample_rate"] == 48000


async def test_junk_after_an_id3_tag_ends_at_the_read_budget_as_one_audio_track(tmp_path):
    path = tmp_path / "noise.mp3"
    path.write_bytes(b"ID3\x04\x00\x00\x00\x00\x00\x00" + b"\xff" * (8 * MiB))

    payload = await read_in_the_child(tmp_path, path, formats.MP3, replace(MEDIA.limits, tinytag_read_bytes=MiB))

    assert payload == {"tracks": [{"type": "audio"}]}
