"""The archive extractor (#13 decision 5): a ZIP's members listed, text-family members read by their own formats'
readers and cited as archive_member, the rest listed only."""

import io
import json
import zipfile
from dataclasses import replace

import pytest

import malicious_files as make
from campuslife_hub.extract import archive, code, delimited, html, notebook, subtitles, text
from campuslife_hub.extract.extractors import ALL, ARCHIVE, CODE, DELIMITED, HTML, NOTEBOOK, SUBTITLES, TEXT
from campuslife_hub.extract.formats import FORMATS, TEXT as TEXT_FAMILY
from campuslife_hub.extract.limits import Limits
from campuslife_hub.extract.protocol import Refused, Status

ARROW = " \N{SINGLE RIGHT-POINTING ANGLE QUOTATION MARK} "


def zip_bytes(members, *, stored=()):
    """An archive of (name, data) members: a str name as zipfile writes it, bytes as they are with no UTF-8 flag, as
    a Korean Windows archiver writes CP949; a name in stored is not compressed."""
    out = io.BytesIO()
    placeholders = {}
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as written:
        for index, (name, data) in enumerate(members):
            if isinstance(name, bytes):
                placeholder = f"{index:04d}".encode().ljust(len(name), b"~")
                placeholders[placeholder] = name
                name = placeholder.decode()
            info = zipfile.ZipInfo(name)
            info.compress_type = zipfile.ZIP_STORED if name in stored else zipfile.ZIP_DEFLATED
            written.writestr(info, data)
    data = out.getvalue()
    for placeholder, name in placeholders.items():
        data = data.replace(placeholder, name)
    return data


def read(tmp_path, data, limits=archive.LIMITS):
    path = tmp_path / "course.zip"
    path.write_bytes(data)
    return archive.extract(path, {}, limits)


def places(result):
    return [(block["block_type"], block.get("text"), block.get("payload"), block["refs"]) for block in result.blocks]


DOCUMENT = [{"kind": "document"}]


def member(*path):
    return [{"kind": "archive_member", "member": list(path)}]


COURSE = [
    ("실습/", b""),
    ("실습/README.txt", "# 실습 안내\n\n정렬을 구현합니다.\n".encode()),
    ("실습/main.py", b"import sys\n\n\ndef main():\n    print(sys.argv)\n"),
    ("실습/run.sh", b"#!/bin/sh\npython main.py\n"),
    ("실습/tool.exe", b"MZ\x90\x00" + bytes(60)),
    ("실습/slides.pdf", b"%PDF-1.7\n"),
    ("__MACOSX/실습/._README.txt", b"\x00\x05\x16\x07"),
    ("실습/점수.csv", "이름,점수\n가,90\n".encode()),
]


def test_a_course_archive_lists_its_members_then_reads_those_of_the_text_family(tmp_path):
    result = read(tmp_path, zip_bytes(COURSE))

    assert places(result) == [
        (
            "archive_listing", "실습/README.txt\n실습/main.py\n실습/run.sh\n실습/tool.exe\n실습/slides.pdf\n실습/점수.csv",
            {"executables": ["실습/run.sh", "실습/tool.exe"]}, DOCUMENT,
        ),
        ("paragraph", "# 실습 안내", None, member("실습/README.txt")),
        ("paragraph", "정렬을 구현합니다.", None, member("실습/README.txt")),
        ("code", "import sys", None, member("실습/main.py")),
        ("code", "def main():\n    print(sys.argv)", None, member("실습/main.py")),
        ("table_header", "이름\t점수", None, member("실습/점수.csv")),
        ("table_row", "가\t90", None, member("실습/점수.csv")),
    ]
    assert (result.warnings, result.partial) == ([], False)


def test_a_markdown_member_is_read_as_markdown(tmp_path):
    result = read(tmp_path, zip_bytes([("notes.md", "# 정렬\n\n버블 정렬\n".encode())]))

    assert places(result)[1:] == [
        ("heading", "정렬", {"level": 1}, member("notes.md")), ("paragraph", "버블 정렬", None, member("notes.md")),
    ]


def test_an_archive_without_members_has_no_blocks(tmp_path):
    result = read(tmp_path, zip_bytes([("empty/", b""), ("__MACOSX/._x", b"")]))

    assert (result.blocks, result.warnings, result.partial) == ([], [], False)


def test_a_member_of_an_inner_archive_is_listed_after_it_and_read_as_its_member_path(tmp_path):
    inner = zip_bytes([("표.csv", "가,나\n".encode()), ("bin/a.out", b"\x7fELF" + bytes(12))])
    result = read(tmp_path, zip_bytes([("data.zip", inner), ("z.txt", b"last")]))

    assert places(result) == [
        ("archive_listing", f"data.zip\ndata.zip{ARROW}표.csv\ndata.zip{ARROW}bin/a.out\nz.txt", {"executables": [f"data.zip{ARROW}bin/a.out"]}, DOCUMENT),
        ("table_row", "가\t나", None, member("data.zip", "표.csv")),
        ("paragraph", "last", None, member("z.txt")),
    ]


def test_a_member_named_as_an_inner_archive_s_member_is_one_executable_line(tmp_path):
    """A name may hold the separator itself; the payload names a line once, as the contract's uniqueItems has it."""
    inner = zip_bytes([("run.sh", b"#!/bin/sh\n")])
    result = read(tmp_path, zip_bytes([("a.zip", inner), (f"a.zip{ARROW}run.sh", b"#!/bin/sh\n")]))

    assert places(result) == [("archive_listing", f"a.zip\na.zip{ARROW}run.sh\na.zip{ARROW}run.sh", {"executables": [f"a.zip{ARROW}run.sh"]}, DOCUMENT)]


def test_an_archive_at_zip_max_depth_is_listed_and_not_opened(tmp_path):
    innermost = zip_bytes([("deep.txt", b"deep")])
    inner = zip_bytes([("b.zip", innermost), ("mid.txt", b"mid")])
    result = read(tmp_path, zip_bytes([("a.zip", inner)]))

    assert places(result) == [
        ("archive_listing", f"a.zip\na.zip{ARROW}b.zip\na.zip{ARROW}mid.txt", None, DOCUMENT),
        ("paragraph", "mid", None, member("a.zip", "mid.txt")),
    ]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


def test_an_inner_archive_that_is_no_zip_is_listed_and_unreadable(tmp_path):
    result = read(tmp_path, zip_bytes([("broken.zip", b"not a zip"), ("a.txt", b"a")]))

    assert places(result) == [("archive_listing", "broken.zip\na.txt", None, DOCUMENT), ("paragraph", "a", None, member("a.txt"))]
    assert (result.warnings, result.partial) == (["member_unreadable"], True)


def test_an_inner_archive_the_safety_checks_refuse_refuses_the_whole_archive(tmp_path):
    inner = io.BytesIO()
    with zipfile.ZipFile(inner, "w") as written:
        written.writestr("../escape.txt", b"x")

    with pytest.raises(Refused) as refused:
        read(tmp_path, zip_bytes([("inner.zip", inner.getvalue())]))

    assert refused.value.status is Status.UNSAFE_INPUT


def test_cp949_names_without_the_utf8_flag_are_listed_and_cited_in_korean(tmp_path):
    names = ["1주차/강의 노트.txt", "1주차/과제.py"]
    result = read(tmp_path, zip_bytes([(names[0].encode("cp949"), "노트".encode("cp949")), (names[1].encode("cp949"), b"x = 1\n")]))

    assert places(result) == [
        ("archive_listing", "\n".join(names), None, DOCUMENT),
        ("paragraph", "노트", None, member(names[0])), ("code", "x = 1", None, member(names[1])),
    ]


def test_a_member_that_fails_its_crc_is_listed_and_unreadable_and_the_others_are_read(tmp_path):
    data = bytearray(zip_bytes([("a.txt", b"first member"), ("b.txt", b"second member")], stored={"a.txt"}))
    at = data.find(b"first member")
    data[at] ^= 0x20

    result = read(tmp_path, bytes(data))

    assert places(result) == [("archive_listing", "a.txt\nb.txt", None, DOCUMENT), ("paragraph", "second member", None, member("b.txt"))]
    assert (result.warnings, result.partial) == (["member_unreadable"], True)


def test_a_member_its_reader_finds_corrupt_is_unreadable(tmp_path):
    result = read(tmp_path, zip_bytes([("lab.ipynb", b"{not json"), ("a.txt", b"a")]))

    assert places(result)[1:] == [("paragraph", "a", None, member("a.txt"))]
    assert (result.warnings, result.partial) == (["member_unreadable"], True)


def test_a_member_s_warnings_are_the_archive_s(tmp_path):
    notebook_file = json.dumps({"nbformat": 4, "cells": [{"cell_type": "code", "source": "plot()", "outputs": [{"output_type": "stream", "text": "x"}]}]})
    result = read(tmp_path, zip_bytes([("broken.py", b"def (:\n"), ("lab.ipynb", notebook_file.encode()), ("bad.txt", b"text \xff\xff")]))

    assert result.warnings == ["syntax_error", "outputs_skipped", "replaced_characters"]
    assert result.partial is False


@pytest.mark.parametrize("over", [0, 1])
def test_a_notebook_larger_than_its_reader_reads_is_listed_and_left_out(tmp_path, monkeypatch, over):
    notebook_file = json.dumps({"nbformat": 4, "cells": [{"cell_type": "markdown", "source": "# 큰 노트북"}]}).encode()
    reader, params = archive.READERS["application/x-ipynb+json"]
    small = replace(reader, limits=replace(reader.limits, input_max_bytes=len(notebook_file) - over))
    monkeypatch.setattr(archive, "READERS", {**archive.READERS, "application/x-ipynb+json": (small, params)})

    result = read(tmp_path, zip_bytes([("lab.ipynb", notebook_file), ("a.txt", b"a")]))

    listing = ("archive_listing", "lab.ipynb\na.txt", None, DOCUMENT)
    if over:
        assert places(result) == [listing, ("paragraph", "a", None, member("a.txt"))]
        assert (result.warnings, result.partial) == (["limit_reached"], True)
    else:
        assert places(result) == [listing, ("heading", "큰 노트북", {"level": 1}, member("lab.ipynb")), ("paragraph", "a", None, member("a.txt"))]
        assert (result.warnings, result.partial) == ([], False)


def test_a_long_listing_is_cut_between_its_lines_each_block_naming_its_own_executables(tmp_path):
    """Two lines of 5 and the line feed fill 11 characters exactly."""
    members = [(f"m{index}.sh", b"#!/bin/sh\n" if index % 2 else b"echo\n") for index in range(6)]

    assert places(read(tmp_path, zip_bytes(members), replace(archive.LIMITS, max_block_text_chars=11))) == [
        ("archive_listing", "m0.sh\nm1.sh", {"executables": ["m1.sh"]}, DOCUMENT),
        ("archive_listing", "m2.sh\nm3.sh", {"executables": ["m3.sh"]}, DOCUMENT),
        ("archive_listing", "m4.sh\nm5.sh", {"executables": ["m5.sh"]}, DOCUMENT),
    ]
    assert places(read(tmp_path, zip_bytes(members[:2]), replace(archive.LIMITS, max_block_text_chars=10))) == [
        ("archive_listing", "m0.sh", None, DOCUMENT), ("archive_listing", "m1.sh", {"executables": ["m1.sh"]}, DOCUMENT),
    ]


def test_a_listing_line_longer_than_a_block_is_cut_and_names_no_executable(tmp_path):
    """executables are lines of the block's text, and a cut line is in none of its pieces whole."""
    result = read(tmp_path, zip_bytes([("long-name-run.sh", b"#!/bin/sh\n")]), replace(archive.LIMITS, max_block_text_chars=12))

    assert places(result) == [("archive_listing", "long-name-ru", None, DOCUMENT), ("archive_listing", "n.sh", None, DOCUMENT)]


@pytest.mark.parametrize(("chars", "text", "payload"), [
    (10, "a.txt\nb.sh", {"executables": ["b.sh"]}), (9, "a.txt\nb.s", None), (15, "a.txt\nb.sh\nc.sh", {"executables": ["b.sh", "c.sh"]}),
], ids=["cut after a line", "cut inside it", "not cut"])
def test_a_listing_cut_short_names_the_executables_its_text_holds_whole(tmp_path, chars, text, payload):
    members = [("a.txt", b"a"), ("b.sh", b"#!/bin/sh\n"), ("c.sh", b"#!/bin/sh\n")]

    result = read(tmp_path, zip_bytes(members), replace(archive.LIMITS, max_text_chars=chars))

    assert places(result)[0] == ("archive_listing", text, payload, DOCUMENT)


def test_the_archive_s_limits_bind_its_members_together(tmp_path):
    members = [(f"{index}.txt", "\n\n".join(f"문단 {index}-{line}" for line in range(5)).encode()) for index in range(3)]

    result = read(tmp_path, zip_bytes(members), replace(archive.LIMITS, max_blocks=8))

    assert [block["refs"][0].get("member") for block in result.blocks] == [None, *[["0.txt"]] * 5, *[["1.txt"]] * 2]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


def test_a_member_after_the_archive_filled_its_blocks_exactly_makes_it_partial(tmp_path):
    result = read(tmp_path, zip_bytes([("a.txt", b"a"), ("b.txt", b"b"), ("c.txt", b"c")]), replace(archive.LIMITS, max_blocks=3))

    assert [block["text"] for block in result.blocks] == ["a.txt\nb.txt\nc.txt", "a", "b"]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


def test_the_last_member_read_in_part_makes_the_archive_partial(tmp_path):
    result = read(tmp_path, zip_bytes([("a.txt", b"abcdefghij")]), replace(archive.LIMITS, max_text_chars=8))

    assert places(result) == [("archive_listing", "a.txt", None, DOCUMENT), ("paragraph", "abc", None, member("a.txt"))]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


def test_a_member_is_read_and_parsed_only_as_far_as_the_archive_has_room(tmp_path, monkeypatch):
    """The member's reader gets the archive's blocks and characters left, and the bytes those characters take."""
    seen = []
    reader, params = archive.READERS[TEXT_FAMILY]

    def parse(data, params, limits):
        seen.append((len(data), limits.max_blocks, limits.max_text_chars))
        return reader.parse(data, params, limits)

    monkeypatch.setattr(archive, "READERS", {**archive.READERS, TEXT_FAMILY: (replace(reader, parse=parse), params)})

    read(tmp_path, zip_bytes([("a.txt", b"x" * 100)]), replace(archive.LIMITS, max_blocks=4, max_text_chars=15))

    assert seen == [(4 * 10 + 1, 3, 10)]


def test_a_member_is_read_as_far_as_the_characters_the_archive_has_left(tmp_path):
    result = read(tmp_path, zip_bytes([("a.txt", b"abcdefghij"), ("b.txt", b"never read")]), replace(archive.LIMITS, max_text_chars=14))

    assert places(result) == [("archive_listing", "a.txt\nb.txt", None, DOCUMENT), ("paragraph", "abc", None, member("a.txt"))]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


def test_a_listing_past_the_limits_stops_before_any_member_is_read(tmp_path):
    result = read(tmp_path, zip_bytes([("a.txt", b"a"), ("b.txt", b"b")]), replace(archive.LIMITS, max_text_chars=8))

    assert places(result) == [("archive_listing", "a.txt\nb.", None, DOCUMENT)]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


def test_what_the_safety_checks_refuse_ends_the_job_as_they_say(tmp_path):
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w") as written:
        written.writestr("../escape.txt", b"x")

    with pytest.raises(Refused) as refused:
        read(tmp_path, out.getvalue())
    assert refused.value.status is Status.UNSAFE_INPUT
    with pytest.raises(Refused) as refused:
        read(tmp_path, b"PK\x03\x04 not really")
    assert refused.value.status is Status.CORRUPT


MEMBER_EXTRACTORS = [(TEXT, text), (DELIMITED, delimited), (HTML, html), (CODE, code), (NOTEBOOK, notebook), (SUBTITLES, subtitles)]


@pytest.mark.parametrize(("extractor", "module"), MEMBER_EXTRACTORS, ids=lambda each: getattr(each, "id", ""))
def test_a_member_is_read_as_its_media_type_is_read_as_an_attachment(extractor, module):
    read_here = {media_type: params for media_type, (reader, params) in archive.READERS.items() if reader.module == extractor.id}
    readers = {reader for reader, _ in archive.READERS.values() if reader.module == extractor.id}

    assert read_here == extractor.accepts
    assert [(reader.parse, reader.version, reader.limits) for reader in readers] == [(module.extract_bytes, extractor.version, extractor.limits)]


def test_every_text_family_type_has_a_member_reader():
    family = {each.media_type for each in FORMATS if each.family == TEXT_FAMILY}

    assert set(archive.READERS) == family
    assert [extractor.id for extractor, _ in MEMBER_EXTRACTORS] == [extractor.id for extractor in ALL if set(extractor.accepts) <= family]


def test_the_version_follows_each_member_reader_s_version_and_limits(monkeypatch):
    readers = dict(archive.READERS)
    before = archive._version()

    def delimited_as(changed):
        monkeypatch.setattr(archive, "READERS", {
            media_type: (changed if reader.module == "delimited" else reader, params) for media_type, (reader, params) in readers.items()
        })
        return archive._version()

    reader = readers["text/csv"][0]
    newer = delimited_as(replace(reader, version="2"))
    bounded = delimited_as(replace(reader, limits=replace(reader.limits, max_blocks=1)))

    assert before == archive.VERSION == ARCHIVE.version
    assert len({before, newer, bounded}) == 3
    assert isinstance(archive.LIMITS, Limits)


@pytest.mark.parametrize("name", ["notes.txt", "notes.bin"], ids=["a text member", "a member listed only"])
def test_a_member_whose_deflate_stream_is_broken_is_listed_and_unreadable(tmp_path, name):
    """The listing reads every member's first bytes, so a member it never parses is found unreadable there."""
    result = archive.extract(make.broken_deflate(tmp_path / "x.zip", name), {}, archive.LIMITS)

    assert places(result) == [("archive_listing", f"{name}\nok.txt", None, DOCUMENT), ("paragraph", "ok", None, member("ok.txt"))]
    assert (result.warnings, result.partial) == (["member_unreadable"], True)


def test_members_of_bzip2_and_lzma_are_listed_and_unreadable(tmp_path):
    result = archive.extract(make.other_methods(tmp_path / "x.zip"), {}, archive.LIMITS)

    assert places(result) == [("archive_listing", "notes.txt\ndata.bin\nok.txt", None, DOCUMENT), ("paragraph", "ok", None, member("ok.txt"))]
    assert (result.warnings, result.partial) == (["member_unreadable"], True)


def test_an_inner_archive_that_needs_a_zip_version_zipfile_lacks_is_unreadable_and_the_outer_one_corrupt(tmp_path):
    inner = make.needs_version(tmp_path / "inner.zip").read_bytes()
    result = read(tmp_path, zip_bytes([("inner.zip", inner), ("a.txt", b"a")]))

    assert places(result) == [("archive_listing", "inner.zip\na.txt", None, DOCUMENT), ("paragraph", "a", None, member("a.txt"))]
    assert (result.warnings, result.partial) == (["member_unreadable"], True)
    with pytest.raises(Refused) as refused:
        read(tmp_path, inner)
    assert refused.value.status is Status.CORRUPT


def test_an_inner_archive_whose_deflate_stream_is_broken_is_listed_and_unreadable(tmp_path):
    result = archive.extract(make.broken_deflate(tmp_path / "x.zip", "inner.zip"), {}, archive.LIMITS)

    assert places(result) == [("archive_listing", "inner.zip\nok.txt", None, DOCUMENT), ("paragraph", "ok", None, member("ok.txt"))]
    assert (result.warnings, result.partial) == (["member_unreadable"], True)
