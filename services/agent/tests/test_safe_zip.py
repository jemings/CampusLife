import builtins
import contextlib
import errno
import io
import unicodedata
import zipfile

import pytest

import malicious_files as make
from campuslife_hub.extract.limits import Limits
from campuslife_hub.extract.protocol import Refused, Status
from campuslife_hub.extract.safe_zip import open_zip

LIMITS = Limits()


def refusal(path, limits=LIMITS):
    with pytest.raises(Refused) as refused, open_zip(path, limits):
        pass
    return refused.value.status


def test_a_plain_archive_opens_and_its_members_read_back(tmp_path):
    with open_zip(make.plain_zip(tmp_path / "a.zip"), LIMITS) as archive:
        assert [(member.name, member.size) for member in archive.members] == [("notes/week1.txt", len("1주차 노트".encode())), ("notes/week2.txt", 6)]
        assert archive.read("notes/week1.txt").decode() == "1주차 노트"


@pytest.mark.parametrize(
    ("case", "status"),
    [
        (make.traversal, Status.UNSAFE_INPUT),
        (make.backslash_traversal, Status.UNSAFE_INPUT),
        (make.absolute, Status.UNSAFE_INPUT),
        (make.drive_letter, Status.UNSAFE_INPUT),
        (make.symlink, Status.UNSAFE_INPUT),
        (make.bomb, Status.UNSAFE_INPUT),
        (make.listed_twice, Status.UNSAFE_INPUT),
        (make.encrypted_member, Status.PASSWORD_REQUIRED),
    ],
)
def test_a_dangerous_archive_is_refused_before_any_member_is_read(tmp_path, case, status):
    assert refusal(case(tmp_path / "x.zip")) is status


def test_bytes_that_are_no_zip_are_corrupt(tmp_path):
    path = tmp_path / "x.zip"
    path.write_bytes(b"PK\x03\x04 not really")

    assert refusal(path) is Status.CORRUPT


@pytest.mark.parametrize(
    ("limits", "case"),
    [
        (Limits(zip_max_members=3), lambda path: make.many_members(path, 4)),
        (Limits(zip_max_member_bytes=5), make.plain_zip),
        (Limits(zip_max_total_bytes=len("1주차 노트".encode()) + 5), make.plain_zip),
        (Limits(zip_max_ratio=2), make.compressible),
    ],
    ids=["members", "member size", "total size", "ratio"],
)
def test_each_zip_limit_of_the_table_holds(tmp_path, limits, case):
    path = case(tmp_path / "x.zip")

    assert refusal(path, limits) is Status.UNSAFE_INPUT
    with open_zip(path, Limits()) as archive:
        assert archive.members


def test_a_member_that_declares_fewer_bytes_than_it_holds_is_read_to_its_declared_size_and_found_corrupt(tmp_path):
    with open_zip(make.understated(tmp_path / "x.zip"), LIMITS) as archive, pytest.raises(Refused) as refused:
        archive.read("a.txt")

    assert refused.value.status is Status.CORRUPT


def test_a_member_name_ends_at_its_first_nul(tmp_path):
    with open_zip(make.nul_in_name(tmp_path / "x.zip"), LIMITS) as archive:
        assert [member.name for member in archive.members] == ["notes.txt"]
        assert archive.read("notes.txt") == b"notes"


def test_the_limits_allow_exactly_their_bound(tmp_path):
    path = make.many_members(tmp_path / "x.zip", 3)
    with open_zip(path, Limits(zip_max_members=3)) as archive:
        assert len(archive.members) == 3
    total = len("1주차 노트".encode()) + 6
    with open_zip(make.plain_zip(tmp_path / "p.zip"), Limits(zip_max_total_bytes=total, zip_max_member_bytes=total - 6)) as archive:
        assert len(archive.members) == 2


def test_nested_archives_open_up_to_the_depth_of_the_table(tmp_path):
    path = make.nested(tmp_path / "n.zip", 3)
    with open_zip(path, Limits(zip_max_depth=3)) as outer, outer.open_nested("inner.zip") as middle, middle.open_nested("inner.zip") as inner:
        assert inner.read("inner.txt") == b"innermost"
    with open_zip(path, Limits(zip_max_depth=2)) as outer, outer.open_nested("inner.zip") as middle:
        with pytest.raises(Refused) as refused, middle.open_nested("inner.zip"):
            pass
    assert refused.value.status is Status.UNSAFE_INPUT


@pytest.mark.parametrize(
    ("limits", "case"),
    [
        (Limits(zip_max_member_bytes=5), make.plain_zip),
        (Limits(zip_max_ratio=2), make.compressible),
        (LIMITS, make.bomb),
    ],
    ids=["member size", "ratio", "bomb"],
)
def test_opened_for_its_names_an_archive_keeps_no_byte_limit_until_a_member_is_read(tmp_path, limits, case):
    path = case(tmp_path / "x.zip")

    with open_zip(path, limits, names_only=True) as archive:
        names = [member.name for member in archive.members]
        with pytest.raises(Refused) as refused:
            archive.read(names[-1])

    assert refused.value.status is Status.UNSAFE_INPUT


@pytest.mark.parametrize(
    ("limits", "case", "status"),
    [
        (LIMITS, make.traversal, Status.UNSAFE_INPUT),
        (LIMITS, make.symlink, Status.UNSAFE_INPUT),
        (LIMITS, make.listed_twice, Status.UNSAFE_INPUT),
        (LIMITS, make.encrypted_member, Status.PASSWORD_REQUIRED),
        (Limits(zip_max_members=3), lambda path: make.many_members(path, 4), Status.UNSAFE_INPUT),
    ],
    ids=["traversal", "link", "listed twice", "encrypted", "members"],
)
def test_opened_for_its_names_an_archive_still_has_its_names_and_count_checked(tmp_path, limits, case, status):
    with pytest.raises(Refused) as refused, open_zip(case(tmp_path / "x.zip"), limits, names_only=True):
        pass

    assert refused.value.status is status


def test_opened_for_its_names_an_archive_over_the_total_limit_reads_a_member_within_the_member_limits(tmp_path):
    with open_zip(make.plain_zip(tmp_path / "a.zip"), Limits(zip_max_total_bytes=1), names_only=True) as archive:
        assert archive.read("notes/week1.txt").decode() == "1주차 노트"


def test_an_archive_inside_an_archive_has_its_total_checked_when_opened(tmp_path):
    inner = io.BytesIO()
    with zipfile.ZipFile(inner, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("a.bin", bytes(600))
        archive.writestr("b.bin", bytes(600))
    path = tmp_path / "outer.zip"
    with zipfile.ZipFile(path, "w", zipfile.ZIP_STORED) as archive:
        archive.writestr("inner.zip", inner.getvalue())
    limits = Limits(zip_max_total_bytes=1000)

    with open_zip(path, limits) as outer, pytest.raises(Refused) as refused, outer.open_nested("inner.zip"):
        pass

    assert len(inner.getvalue()) < 1000
    assert refused.value.status is Status.UNSAFE_INPUT
    assert "together" in str(refused.value)


REPLACEMENT = "\N{REPLACEMENT CHARACTER}"
WEEK_1 = "강의/1주차.txt"
GA_IN_CP437 = "notes/" + "가".encode("cp949").decode("cp437") + ".txt"
"""A name written flagged UTF-8 whose characters, in CP437, are the CP949 bytes of 가: the flag is what it is read by."""


def nfd(text):
    return unicodedata.normalize("NFD", text)


@pytest.mark.parametrize(
    ("written", "display"),
    [
        (WEEK_1.encode("cp949"), WEEK_1),
        (WEEK_1, WEEK_1),
        (GA_IN_CP437, GA_IN_CP437),
        (nfd(WEEK_1), WEEK_1),
        ("notes/a\x01b\x7fc\x85.txt", f"notes/a{REPLACEMENT}b{REPLACEMENT}c{REPLACEMENT}.txt"),
        (b"notes/\x80\x80.txt", "notes/" + b"\x80\x80".decode("cp437") + ".txt"),
    ],
    ids=["cp949 without the utf-8 flag", "utf-8 flagged", "utf-8 flagged whose cp437 bytes are cp949", "nfd", "control characters", "neither utf-8 nor cp949"],
)
def test_a_member_is_shown_by_its_decoded_nfc_name_without_control_characters_and_read_by_its_zip_name(tmp_path, written, display):
    with open_zip(make.named(tmp_path / "x.zip", [written]), LIMITS) as archive:
        [member] = archive.members
        assert member.display == display
        assert archive.read(member.name) == b"x"


@pytest.mark.parametrize("names_only", [False, True], ids=["opened", "opened for its names"])
@pytest.mark.parametrize(
    "names",
    [
        [WEEK_1, nfd(WEEK_1)],
        [WEEK_1, WEEK_1.encode("cp949")],
        ["notes/a\x01.txt", "notes/a\x02.txt"],
        ["notes/a\x01.txt", f"notes/a{REPLACEMENT}.txt"],
    ],
    ids=["nfc and nfd", "utf-8 flagged and cp949", "two control characters", "a control character and the replacement"],
)
def test_two_members_shown_by_one_name_are_refused_as_a_name_listed_twice(tmp_path, names, names_only):
    with pytest.raises(Refused) as refused, open_zip(make.named(tmp_path / "x.zip", names), LIMITS, names_only=names_only):
        pass

    assert refused.value.status is Status.UNSAFE_INPUT
    assert "listed twice" in refused.value.reason


@pytest.mark.parametrize(("limit", "read"), [(0, b""), (3, b"1\xec\xa3"), (1000, "1주차 노트".encode())])
def test_a_member_reads_up_to_the_limit_it_is_read_with(tmp_path, limit, read):
    with open_zip(make.plain_zip(tmp_path / "a.zip"), LIMITS) as archive:
        assert archive.read("notes/week1.txt", limit) == read


@pytest.mark.parametrize(
    ("limits", "case"), [(Limits(zip_max_member_bytes=5), make.plain_zip), (LIMITS, make.bomb)], ids=["member size", "bomb"],
)
def test_a_member_read_up_to_a_limit_still_has_its_size_and_ratio_checked(tmp_path, limits, case):
    with open_zip(case(tmp_path / "x.zip"), limits, names_only=True) as archive, pytest.raises(Refused) as refused:
        archive.read(archive.members[-1].name, 1)

    assert refused.value.status is Status.UNSAFE_INPUT


MULLER = "Müller.txt"
UTF8 = 0x800


@pytest.mark.parametrize(
    ("entry", "display"),
    [
        ((MULLER.encode("cp437"), 0, make.unicode_path(MULLER.encode("cp437"), MULLER)), MULLER),
        ((WEEK_1.encode("cp949"), 0, make.unicode_path(WEEK_1.encode("cp949"), WEEK_1)), WEEK_1),
        ((WEEK_1.encode("cp949"), 0, make.unicode_path(b"other bytes", "다른 이름.txt")), WEEK_1),
        ((WEEK_1.encode(), 0, b""), WEEK_1),
        ((nfd(WEEK_1).encode(), 0, b""), WEEK_1),
        ((WEEK_1.encode("cp949"), 0, b""), WEEK_1),
        ((b"caf\xc3\xa9.txt", 0, b""), "café.txt"),
        ((MULLER.encode("cp437"), 0, b""), "M걄ler.txt"),
        ((b"notes\\a.txt", 0, b""), "notes/a.txt"),
        (("notes\\가.txt".encode(), UTF8, b""), "notes/가.txt"),
    ],
    ids=[
        "unicode path, latin", "unicode path, korean", "unicode path for other bytes", "utf-8 without the flag", "nfd utf-8 without the flag", "cp949",
        "utf-8 before cp949", "cp437 bytes that are cp949", "a backslash", "a backslash in a flagged name",
    ],
)
def test_a_name_is_read_from_its_unicode_path_or_else_its_bytes_as_utf_8_then_cp949_then_cp437(tmp_path, entry, display):
    with open_zip(make.raw_zip(tmp_path / "x.zip", [entry]), LIMITS) as archive:
        [member] = archive.members
        assert member.display == display
        assert archive.read(member.name) == b"x"


@pytest.mark.parametrize("separator", ["\N{LINE SEPARATOR}", "\N{PARAGRAPH SEPARATOR}", "\N{RIGHT-TO-LEFT OVERRIDE}", "\N{LEFT-TO-RIGHT EMBEDDING}", "\N{LEFT-TO-RIGHT ISOLATE}", "\N{POP DIRECTIONAL ISOLATE}"])
def test_a_line_or_paragraph_separator_or_a_bidirectional_format_character_is_replaced_as_a_control_character(tmp_path, separator):
    with open_zip(make.named(tmp_path / "x.zip", [f"notes/a{separator}b.txt"]), LIMITS) as archive:
        assert [member.display for member in archive.members] == [f"notes/a{REPLACEMENT}b.txt"]


@pytest.mark.parametrize("names_only", [False, True], ids=["opened", "opened for its names"])
@pytest.mark.parametrize(
    "entries",
    [[(b"notes\\a.txt", 0, b""), (b"notes/a.txt", 0, b"")], [(b"", 0, b"")], [(b"\x00notes.txt", 0, b"")]],
    ids=["a backslash and a slash", "an empty name", "a name that starts with a nul"],
)
def test_a_member_shown_by_no_name_or_by_another_members_name_is_refused(tmp_path, entries, names_only):
    with pytest.raises(Refused) as refused, open_zip(make.raw_zip(tmp_path / "x.zip", entries), LIMITS, names_only=names_only):
        pass

    assert refused.value.status is Status.UNSAFE_INPUT


def test_a_negative_limit_is_a_programming_error(tmp_path):
    with open_zip(make.plain_zip(tmp_path / "a.zip"), LIMITS) as archive, pytest.raises(ValueError):
        archive.read("notes/week1.txt", -1)


def test_a_member_whose_deflate_stream_is_broken_is_corrupt_to_read(tmp_path):
    with open_zip(make.broken_deflate(tmp_path / "x.zip"), LIMITS) as archive:
        for limit in (None, 4):
            with pytest.raises(Refused) as refused:
                archive.read("notes.txt", limit)
            assert refused.value.status is Status.CORRUPT
        assert archive.read("ok.txt") == b"ok"


@pytest.mark.parametrize("name", ["notes.txt", "data.bin"], ids=["bzip2", "lzma"])
def test_a_member_of_another_method_than_stored_or_deflated_is_corrupt_and_never_inflated(tmp_path, name):
    """zipfile would inflate bzip2 without a bound on its output, past zip_max_ratio."""
    with open_zip(make.other_methods(tmp_path / "x.zip"), LIMITS) as archive:
        with pytest.raises(Refused) as refused:
            archive.read(name, 4)
        assert refused.value.status is Status.CORRUPT
        assert "method" in refused.value.reason


@pytest.mark.parametrize("names_only", [False, True])
def test_an_archive_that_needs_a_zip_version_zipfile_lacks_is_corrupt(tmp_path, names_only):
    with pytest.raises(Refused) as refused, open_zip(make.needs_version(tmp_path / "x.zip"), LIMITS, names_only=names_only):
        pass

    assert refused.value.status is Status.CORRUPT


@pytest.mark.parametrize("case", [
    lambda path: make.flagged(path, 0x20), lambda path: make.flagged(path, 0x40), make.before_its_start, make.bad_local_header,
], ids=["patched data", "strong encryption", "before the file starts", "a bad local header"])
def test_a_member_zipfile_will_not_open_is_corrupt_to_read(tmp_path, case):
    with open_zip(case(tmp_path / "x.zip"), LIMITS) as archive:
        with pytest.raises(Refused) as refused:
            archive.read("notes/week1.txt", 4)

    assert refused.value.status is Status.CORRUPT


def no_descriptor(*args, **kwargs):
    raise OSError(errno.EMFILE, "Too many open files")


def test_a_host_failure_opening_an_archive_is_raised_for_the_runner_to_try_again(tmp_path, monkeypatch):
    """No file descriptor left says nothing of the bytes: the child crashes, and the job is tried again (D26)."""
    path = make.plain_zip(tmp_path / "x.zip")

    with monkeypatch.context() as patched:
        patched.setattr(builtins, "open", no_descriptor)
        patched.setattr(io, "open", no_descriptor)
        with pytest.raises(OSError) as raised, open_zip(path, LIMITS):
            pass

    assert raised.value.errno == errno.EMFILE


class FailingDisk(io.BytesIO):
    """An archive's bytes whose reads that start from fail_from up to fail_to fail with EIO, as a disk read error does."""
    fail_from: int | None = None
    fail_to: float = float("inf")

    def read(self, size=-1):
        if self.fail_from is not None and self.fail_from <= self.tell() < self.fail_to:
            raise OSError(errno.EIO, "Input/output error")
        return super().read(size)


def test_a_disk_read_error_in_the_central_directory_is_raised_for_the_runner_to_try_again(tmp_path):
    """Short of the 20 bytes before the end record, where zipfile looks for ZIP64 and takes any OSError for no ZIP."""
    data = make.plain_zip(tmp_path / "x.zip").read_bytes()
    disk = FailingDisk(data)
    disk.fail_from, disk.fail_to = data.find(b"PK\x01\x02"), data.rfind(b"PK\x05\x06") - 20

    with pytest.raises(OSError) as raised, open_zip(disk, LIMITS):
        pass

    assert raised.value.errno == errno.EIO


@pytest.mark.parametrize(("where", "nested"), [("header", False), ("data", False), ("data", True)], ids=[
    "opening a member", "reading a member", "writing an inner archive out",
])
def test_a_disk_read_error_inside_an_archive_is_raised_for_the_runner_to_try_again(tmp_path, where, nested):
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_STORED) as written:
        written.writestr("inner.zip", make.plain_zip(tmp_path / "inner.zip").read_bytes())
    disk = FailingDisk(out.getvalue())

    with open_zip(disk, LIMITS) as archive, pytest.raises(OSError) as raised:
        disk.fail_from = 0 if where == "header" else len("PK\x03\x04") + 26 + len("inner.zip")
        with archive.open_nested("inner.zip") if nested else contextlib.nullcontext():
            archive.read("inner.zip")

    assert raised.value.errno == errno.EIO
