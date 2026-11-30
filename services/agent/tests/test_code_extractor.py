"""The code extractor (#13 decision 3): source and structured text read, never run, into code blocks that cite their
lines (line_range, D33)."""

import pytest

from campuslife_hub.extract import code
from campuslife_hub.extract.lines import lines

PYTHON = {"syntax": "python"}
LINES = {"syntax": "lines"}

LECTURE = """\"\"\"1주차 실습: 정렬.\"\"\"
import sys


@staticmethod
def bubble(items):
    for i in range(len(items)):

        pass


class Heap:
    def push(self, item):
        pass
x = 1
y = 2

print(x)
"""


def extracted(tmp_path, data, params=PYTHON, limits=code.LIMITS):
    path = tmp_path / "input"
    path.write_bytes(data if isinstance(data, bytes) else data.encode())
    return code.extract(path, params, limits)


def spans(result):
    return [(block["block_type"], block["text"], block["refs"][0]["start_line"], block["refs"][0]["end_line"]) for block in result.blocks]


def test_python_is_split_at_its_top_level_definitions_and_the_rest_at_blank_lines(tmp_path):
    result = extracted(tmp_path, LECTURE)

    assert spans(result) == [
        ("code", '"""1주차 실습: 정렬."""\nimport sys', 1, 2),
        ("code", "@staticmethod\ndef bubble(items):\n    for i in range(len(items)):\n\n        pass", 5, 9),
        ("code", "class Heap:\n    def push(self, item):\n        pass", 12, 14),
        ("code", "x = 1\ny = 2", 15, 16),
        ("code", "print(x)", 18, 18),
    ]
    assert all(block["refs"][0]["kind"] == "line_range" for block in result.blocks)
    assert (result.warnings, result.partial) == ([], False)


def test_other_code_is_split_at_blank_lines(tmp_path):
    source = "int main(void) {\n    return 0;\n}\n\n\n/* 끝 */\n"

    assert spans(extracted(tmp_path, source, LINES)) == [("code", "int main(void) {\n    return 0;\n}", 1, 3), ("code", "/* 끝 */", 6, 6)]


@pytest.mark.parametrize("params", [PYTHON, LINES], ids=["python", "lines"])
@pytest.mark.parametrize(
    "inside", ["\f", "\x85", "\N{LINE SEPARATOR}", "\N{PARAGRAPH SEPARATOR}", "\x1c"], ids=["form feed", "next line", "line separator", "paragraph separator", "file separator"],
)
def test_only_lf_cr_lf_and_cr_end_a_line(tmp_path, params, inside):
    """D33: not as str.splitlines counts them, so the lines are those ast and an editor number."""
    source = f"a = '{inside}'\r\nb = 1\r\rdef f():\n    pass\n"

    assert [(start, end) for _, _, start, end in spans(extracted(tmp_path, source, params))] == [(1, 2), (4, 5)]


def test_a_vertical_tab_breaks_no_line_and_python_with_one_reads_as_lines(tmp_path):
    result = extracted(tmp_path, "a = 1\n\x0bdef f():\n    pass\n")

    assert spans(result) == [("code", "a = 1\n\x0bdef f():\n    pass", 1, 3)]
    assert result.warnings == ["syntax_error"]


@pytest.mark.parametrize(
    "source",
    ["(" * 300 + "1" + ")" * 300, "-" * 200_000 + "1", "1" + "+1" * 100_000, "def f(:\n    pass\n", "x = 1\0\n"],
    ids=["deep parentheses", "parser stack", "recursion", "syntax", "nul"],
)
def test_python_that_does_not_parse_reads_as_lines_with_a_syntax_error_warning(tmp_path, source):
    result = extracted(tmp_path, source)

    assert {(start, end) for _, _, start, end in spans(result)} == {(1, len(source.splitlines()))}
    assert "".join(text for _, text, _, _ in spans(result)) == source.rstrip("\n")
    assert (result.warnings, result.partial) == (["syntax_error"], False)


@pytest.mark.parametrize(("bound", "found"), [(0, [(1, 3)]), (1, [(1, 1), (2, 3)])], ids=["past the bound", "at the bound"])
def test_python_longer_than_it_parses_reads_as_lines_without_a_warning(tmp_path, bound, found):
    source = "x = 1\ndef f():\n    pass\n"

    result = extracted(tmp_path, source, limits=code.CodeLimits(max_parse_chars=len(source) - 1 + bound))

    assert [(start, end) for _, _, start, end in spans(result)] == found
    assert result.warnings == []


def test_a_long_unit_is_cut_into_blocks_of_its_own_lines(tmp_path):
    source = "def f():\n" + "".join(f"    x{line} = {line}\n" for line in range(5))

    result = extracted(tmp_path, source, limits=code.CodeLimits(max_block_lines=2))

    assert [(start, end) for _, _, start, end in spans(result)] == [(1, 2), (3, 4), (5, 6)]


def test_a_unit_is_cut_between_lines_before_it_passes_the_block_text_bound(tmp_path):
    source = "aaaa\nbbbb\ncccc\n"

    result = extracted(tmp_path, source, LINES, limits=code.CodeLimits(max_block_text_chars=9))

    assert spans(result) == [("code", "aaaa\nbbbb", 1, 2), ("code", "cccc", 3, 3)]


@pytest.mark.parametrize(
    ("source", "found"),
    [
        ("aaaa\nbbbb\ncccc\ndddd\n", [("code", "aaaa\nbbbb", 1, 2), ("code", "cccc\ndddd", 3, 4)]),
        ("aaaa\nbbbb\ncccc\nddddd\n", [("code", "aaaa\nbbbb", 1, 2), ("code", "cccc", 3, 3), ("code", "ddddd", 4, 4)]),
    ],
    ids=["at the bound", "one past it"],
)
def test_each_block_after_a_cut_is_measured_alike(tmp_path, source, found):
    result = extracted(tmp_path, source, LINES, limits=code.CodeLimits(max_block_text_chars=9))

    assert spans(result) == found


def test_a_line_longer_than_a_block_is_cut_into_blocks_of_that_line(tmp_path):
    result = extracted(tmp_path, "a" * 10 + "\nb\n", LINES, limits=code.CodeLimits(max_block_text_chars=4))

    assert spans(result) == [("code", "aaaa", 1, 1), ("code", "aaaa", 1, 1), ("code", "aa", 1, 1), ("code", "b", 2, 2)]


def test_a_file_past_the_text_bound_is_read_that_far_as_lines(tmp_path):
    source = "def f():\n    pass\n\nx = 1\n"

    result = extracted(tmp_path, source, limits=code.CodeLimits(max_text_chars=3))

    assert spans(result) == [("code", "def", 1, 1)]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


def test_cp949_source_decodes_and_an_empty_file_has_no_blocks(tmp_path):
    assert spans(extracted(tmp_path, "# 주석\nx = 1\n".encode("cp949"))) == [("code", "# 주석\nx = 1", 1, 2)]
    assert spans(extracted(tmp_path, b"")) == []


def test_a_file_cut_at_its_byte_budget_is_partial_even_when_its_text_fits(tmp_path):
    """Four bytes a character: the budget's bytes decode to exactly max_text_chars characters."""
    result = extracted(tmp_path, "\N{GRINNING FACE}" * 3, LINES, limits=code.CodeLimits(max_text_chars=2))

    assert spans(result) == [("code", "\N{GRINNING FACE}" * 2, 1, 1)]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


@pytest.mark.parametrize(
    ("text", "found"),
    [("", []), ("a", ["a"]), ("a\n", ["a"]), ("a\n\n", ["a", ""]), ("a\r\nb\rc\nd", ["a", "b", "c", "d"]), ("\r\n\r", ["", ""])],
)
def test_a_line_end_at_the_end_starts_no_further_line(text, found):
    assert lines(text) == found
