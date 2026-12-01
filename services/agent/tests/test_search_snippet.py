"""The part of a hit a search result shows, cut from the original in Python (D27: the FTS5 table is contentless).

Every text here is synthetic.
"""

from campuslife_hub.search.analyzer import HANGUL_BIGRAM
from campuslife_hub.search.index import Query
from campuslife_hub.search.snippet import CUT, FIND_CHARS, SNIPPET_CHARS, Piece, snippet


def shown(text, query):
    return snippet(text, Query.parse(query).terms, HANGUL_BIGRAM)


def as_text(pieces):
    return "".join(f"[{piece.text}]" if piece.marked else piece.text for piece in pieces)


def test_each_place_a_term_is_found_is_marked_as_the_original_writes_it():
    assert as_text(shown("이진탐색트리는 Tree이고 트리 회전", "트리 tree")) == "이진탐색[트리]는 [Tree]이고 [트리] 회전"


def test_a_term_is_found_through_case_and_a_latin_diacritic():
    assert as_text(shown("Café Menu", "cafe")) == "[Café] Menu"


def test_a_folding_that_makes_two_characters_of_one_still_marks_the_original():
    assert as_text(shown("İstanbul 강의", "강의")) == "İstanbul [강의]"
    assert as_text(shown("İstanbul 강의", "i̇stanbul")) == "[İstanbul] 강의"


def test_a_long_text_is_cut_around_the_first_place_it_holds_a_term():
    text = "가" * 500 + "표식" + "나" * 500

    pieces = shown(text, "표식")

    assert pieces[0] == Piece(CUT) and pieces[-1] == Piece(CUT)
    assert Piece("표식", marked=True) in pieces
    assert sum(len(piece.text) for piece in pieces[1:-1]) == SNIPPET_CHARS


def test_a_text_that_holds_no_term_shows_its_start():
    assert shown("짧은 글", "없음") == (Piece("짧은 글"),)
    assert shown("가" * 500, "없음") == (Piece("가" * SNIPPET_CHARS), Piece(CUT))


def test_where_two_terms_start_at_one_place_the_longer_is_marked():
    assert as_text(shown("자료구조 자료", "자료 자료구조")) == "[자료구조] [자료]"


def test_a_term_typed_in_capitals_marks_the_original_as_written():
    assert as_text(shown("Binary Tree 정리", "TREE")) == "Binary [Tree] 정리"


def test_a_term_is_marked_wherever_it_starts_against_the_pieces_the_first_is_looked_for_in():
    for at in (FIND_CHARS - 3, FIND_CHARS - 1, FIND_CHARS, 3 * FIND_CHARS + 1):
        pieces = shown("가" * at + "표식이다" + "나" * 300, "표식이")

        assert Piece("표식이", marked=True) in pieces, at


def test_characters_that_fold_into_two_far_before_the_term_do_not_shift_where_it_is_marked():
    assert as_text(shown("İ" * 5000 + " 표식", "표식")) == f"{CUT}{'İ' * 39} [표식]"


def test_a_term_starting_right_after_the_window_is_left_out():
    assert as_text(shown("표식" + "가" * (SNIPPET_CHARS - 2) + "표식" + "나" * 10, "표식")) == "[표식]" + "가" * (SNIPPET_CHARS - 2) + CUT
