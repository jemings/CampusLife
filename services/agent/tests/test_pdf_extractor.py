"""The pdf extractor (#6 decisions 1 and 4): one page block per page, citing its pdf_page, read with pypdfium2."""

from dataclasses import replace

import pytest
from extracted_bodies import rows, stored
from pdf_files import BLANK, EMPTY_TEXT, IMAGE, NO_COPY_NO_PRINT, TYPE0, Encryption, Page, page_tree_bomb, pdf, pdf_bytes

from campuslife_hub.extract import pdf as reader
from campuslife_hub.extract.document import LIMIT_REACHED, REPLACED_CHARACTERS
from campuslife_hub.extract.pdf import NO_TEXT_LAYER
from campuslife_hub.extract.protocol import Refused, Status

LIMITS = reader.LIMITS


def extracted(path, limits=LIMITS):
    return reader.extract(path, {}, limits)


def page(number):
    return {"kind": "pdf_page", "page": number}


def test_each_page_is_one_page_block_of_its_text_citing_its_page_from_1(tmp_path):
    result = extracted(pdf(tmp_path / "a.pdf", ["1장 트리\n이진 트리의 정의", "2장 그래프"]))

    assert rows(result) == [("page", "1장 트리\n이진 트리의 정의", page(1)), ("page", "2장 그래프", page(2))]
    assert (result.warnings, result.partial) == ([], False)
    stored(result)


@pytest.mark.parametrize("encryption", [None, Encryption()], ids=["plain", "empty user password"])
def test_two_byte_codes_of_an_embedded_cid_font_read_through_their_to_unicode_map(tmp_path, encryption):
    """The way Korean lecture PDFs draw text: a Type0 font, Identity-H, over an embedded TrueType program."""
    result = extracted(pdf(tmp_path / "a.pdf", ["이진 탐색 트리\n가", "강"], font=TYPE0, encrypt=encryption))

    assert rows(result) == [("page", "이진 탐색 트리\n가", page(1)), ("page", "강", page(2))]
    stored(result)


def test_a_page_without_a_text_layer_is_a_page_block_without_text_and_warns_no_text_layer(tmp_path):
    result = extracted(pdf(tmp_path / "a.pdf", ["앞", IMAGE, BLANK, "뒤"]))

    assert rows(result) == [("page", "앞", page(1)), ("page", None, page(2)), ("page", None, page(3)), ("page", "뒤", page(4))]
    assert (result.warnings, result.partial) == ([NO_TEXT_LAYER], False)
    stored(result)


def test_a_page_whose_text_layer_holds_no_text_keeps_its_page_block_with_empty_text(tmp_path):
    """The PR1 review: blocks and pages stay one to one. A text object inside a form XObject is a text layer too."""
    in_form = Page(text="양식", font_size=0, in_form=True)
    result = extracted(pdf(tmp_path / "a.pdf", [EMPTY_TEXT, Page(text="글", image=True), in_form, Page(text="양식 안", in_form=True)]))

    assert rows(result) == [("page", "", page(1)), ("page", "글", page(2)), ("page", "", page(3)), ("page", "양식 안", page(4))]
    assert result.warnings == []
    stored(result)


@pytest.mark.parametrize(
    "encryption",
    [Encryption(), Encryption(permissions=NO_COPY_NO_PRINT)],
    ids=["empty user password", "permission flags alone"],
)
def test_a_pdf_every_viewer_opens_without_a_password_is_read(tmp_path, encryption):
    """Decision 4: an empty user password and permission flags do not stop a reader."""
    result = extracted(pdf(tmp_path / "a.pdf", ["암호 걸린 강의 자료"], encrypt=encryption))

    assert rows(result) == [("page", "암호 걸린 강의 자료", page(1))]


def truncated(path):
    data = pdf_bytes(["앞부분", "뒷부분"])
    path.write_bytes(data[: len(data) * 3 // 4])
    return path


def unknown_security_handler(path):
    data = pdf_bytes(["자료"], encrypt=Encryption())
    path.write_bytes(data.replace(b"/Filter /Standard", b"/Filter /Unknown "))
    return path


@pytest.mark.parametrize(
    ("make", "status"),
    [
        (lambda path: pdf(path, ["비밀"], encrypt=Encryption(user_password="user")), Status.PASSWORD_REQUIRED),
        (truncated, Status.CORRUPT),
        (lambda path: page_tree_bomb(path, fanout=10, depth=9), Status.CORRUPT),
        (unknown_security_handler, Status.UNSUPPORTED),
        (lambda path: (path.write_bytes(b"%PDF-1.7\n" + b"garbage " * 64), path)[1], Status.CORRUPT),
    ],
    ids=["user password", "truncated", "page tree past PDFium's count", "unknown security handler", "no structure"],
)
def test_a_pdf_that_cannot_be_opened_ends_with_its_outcome(tmp_path, make, status):
    with pytest.raises(Refused) as refused:
        extracted(make(tmp_path / "bad.pdf"))

    assert refused.value.status is status


def test_a_page_tree_bomb_within_pdfiums_count_stops_at_max_blocks_partial(tmp_path):
    result = extracted(page_tree_bomb(tmp_path / "bomb.pdf", fanout=10, depth=6), replace(LIMITS, max_blocks=50))

    assert rows(result) == [("page", None, page(number)) for number in range(1, 51)]
    assert result.partial and result.warnings == [NO_TEXT_LAYER, LIMIT_REACHED]


def test_reading_stops_at_max_text_chars_partial_inside_a_page(tmp_path):
    result = extracted(pdf(tmp_path / "a.pdf", ["가나다라", "마바사"]), replace(LIMITS, max_text_chars=6))

    assert rows(result) == [("page", "가나다라", page(1)), ("page", "마바", page(2))]
    assert result.partial and result.warnings == [LIMIT_REACHED]


def test_a_page_longer_than_a_block_is_cut_into_page_blocks_of_the_same_page(tmp_path):
    result = extracted(pdf(tmp_path / "a.pdf", ["가나다라마", "바"]), replace(LIMITS, max_block_text_chars=2))

    assert rows(result) == [("page", "가나", page(1)), ("page", "다라", page(1)), ("page", "마", page(1)), ("page", "바", page(2))]
    stored(result, limits=replace(LIMITS, max_block_text_chars=2))


def test_a_page_pdfium_cannot_load_makes_the_file_corrupt(tmp_path):
    """Not a page block without text: that would say the page has no text layer (decision 9, D13)."""
    data = pdf_bytes(["하나", "둘"]).replace(b"/Count 2", b"/Count 3").replace(b"/Kids [", b"/Kids [999 0 R ", 1)
    (tmp_path / "a.pdf").write_bytes(data)

    with pytest.raises(Refused) as refused:
        extracted(tmp_path / "a.pdf")

    assert refused.value.status is Status.CORRUPT
    assert "page 1" in refused.value.reason


def test_text_that_is_not_unicode_is_replaced_with_a_warning(tmp_path):
    """A ToUnicode entry naming half a surrogate pair would make a body the Hub refuses (a lone surrogate)."""
    data = pdf_bytes(["가나"])
    lone = data.replace(b"<01> <AC00>", b"<01> <D800>")
    assert lone != data
    (tmp_path / "a.pdf").write_bytes(lone)

    result = extracted(tmp_path / "a.pdf")

    assert rows(result) == [("page", "\N{REPLACEMENT CHARACTER}나", page(1))]
    assert result.warnings == [REPLACED_CHARACTERS]
    stored(result)


def test_a_page_past_the_stop_adds_no_warning_of_its_own(tmp_path):
    result = extracted(pdf(tmp_path / "a.pdf", ["글", IMAGE]), replace(LIMITS, max_blocks=1))

    assert rows(result) == [("page", "글", page(1))]
    assert result.warnings == [LIMIT_REACHED]


def test_a_memory_error_on_the_python_side_is_not_taken_for_a_damaged_file(tmp_path, monkeypatch):
    """pypdfium2's own Python code may raise MemoryError; PDFium itself aborts instead (test_pdf_pipeline)."""
    def exhausted(*args, **kwargs):
        raise MemoryError

    monkeypatch.setattr(reader.pypdfium2, "PdfDocument", exhausted)

    with pytest.raises(MemoryError):
        extracted(pdf(tmp_path / "a.pdf", ["자료"]))


def test_a_mistake_of_our_own_while_reading_a_page_is_a_crash_not_a_corrupt_file(tmp_path, monkeypatch):
    """Only what PDFium raises is the file's doing; anything else propagates and the Hub takes it for a crash."""
    def mistaken(page):
        raise TypeError("a bug in the reader")

    monkeypatch.setattr(reader, "_page_text", mistaken)

    with pytest.raises(TypeError):
        extracted(pdf(tmp_path / "a.pdf", ["자료"]))
