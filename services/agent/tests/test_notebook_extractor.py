"""The notebook extractor (#13): a Jupyter notebook's cells, read and never run, under the headings of its markdown
cells (doc_path, D33)."""

import base64
import json

import pytest

from campuslife_hub.extract import notebook, text
from campuslife_hub.extract.limits import Limits
from campuslife_hub.extract.protocol import Refused, Status

PNG_OUTPUT = {"output_type": "display_data", "data": {"image/png": base64.b64encode(bytes(range(256)) * 4096).decode()}, "metadata": {}}
"""1 MiB of output, base64."""


def nbformat_4(*cells):
    return {"nbformat": 4, "nbformat_minor": 5, "metadata": {"language_info": {"name": "python"}}, "cells": list(cells)}


def markdown(source):
    return {"cell_type": "markdown", "metadata": {}, "source": source}


def code(source, outputs=()):
    return {"cell_type": "code", "metadata": {}, "execution_count": 1, "source": source, "outputs": list(outputs)}


LECTURE = nbformat_4(
    markdown(["# 1주차 실습\n", "정렬을 구현합니다."]),
    code("import random"),
    markdown("## 버블 정렬"),
    code(["def bubble(items):\n", "    pass\n"], [{"output_type": "stream", "name": "stdout", "text": ["완료\n"]}]),
    {"cell_type": "raw", "metadata": {}, "source": "원본 텍스트"},
    code(""),
)


def extracted(tmp_path, data, limits=notebook.LIMITS):
    path = tmp_path / "input"
    path.write_bytes(data if isinstance(data, bytes) else json.dumps(data, ensure_ascii=False).encode())
    return notebook.extract(path, {}, limits)


def places(result):
    return [(block["block_type"], block["text"], block["refs"][0]["heading_path"], block["refs"][0]["block_index"]) for block in result.blocks]


def test_cells_read_in_order_under_the_headings_of_the_markdown_cells_and_outputs_are_left_out(tmp_path):
    result = extracted(tmp_path, LECTURE)

    assert places(result) == [
        ("heading", "1주차 실습", [], 0),
        ("paragraph", "정렬을 구현합니다.", ["1주차 실습"], 0),
        ("code", "import random", ["1주차 실습"], 1),
        ("heading", "버블 정렬", ["1주차 실습"], 2),
        ("code", "def bubble(items):\n    pass\n", ["1주차 실습", "버블 정렬"], 0),
        ("paragraph", "원본 텍스트", ["1주차 실습", "버블 정렬"], 1),
    ]
    assert (result.warnings, result.partial) == (["outputs_skipped"], False)


def test_a_megabyte_of_base64_output_is_left_out(tmp_path):
    result = extracted(tmp_path, nbformat_4(code("plot()", [PNG_OUTPUT])))

    assert places(result) == [("code", "plot()", [], 0)]
    assert result.warnings == ["outputs_skipped"]


def test_an_nbformat_3_notebook_reads_its_worksheets(tmp_path):
    old = {
        "nbformat": 3, "nbformat_minor": 0, "metadata": {"name": "1주차"},
        "worksheets": [{"cells": [
            {"cell_type": "heading", "level": 1, "source": ["1주차 실습"], "metadata": {}},
            {"cell_type": "markdown", "source": "정렬을 구현합니다.", "metadata": {}},
            {"cell_type": "code", "language": "python", "input": ["x = 1"], "outputs": [], "metadata": {}},
        ]}],
    }

    assert places(extracted(tmp_path, old)) == [
        ("heading", "1주차 실습", [], 0), ("paragraph", "정렬을 구현합니다.", ["1주차 실습"], 0), ("code", "x = 1", ["1주차 실습"], 1),
    ]


@pytest.mark.parametrize(
    "data",
    [
        b"{not json",
        ("[" * 100_000 + "]" * 100_000).encode(),
        ('{"nbformat": 4, "metadata": {"deep": ' + "[" * 100_000 + "]" * 100_000 + '}, "cells": []}').encode(),
        json.dumps({"nbformat": 2, "worksheets": []}).encode(),
        json.dumps({"nbformat": 4, "cells": {"0": {}}}).encode(),
        json.dumps(nbformat_4({"cell_type": "code", "source": 7, "outputs": []})).encode(),
        json.dumps(nbformat_4({"cell_type": "markdown", "source": ["가", 7]})).encode(),
        json.dumps({"nbformat": 3, "worksheets": [{"cells": "none"}]}).encode(),
    ],
    ids=["not json", "nesting bomb", "nesting bomb in metadata", "nbformat 2", "cells not a list", "source not text", "source line not text", "nbformat 3 cells not a list"],
)
def test_a_file_that_is_no_notebook_is_corrupt(tmp_path, data):
    with pytest.raises(Refused) as refused:
        extracted(tmp_path, data)

    assert refused.value.status is Status.CORRUPT


def test_a_cell_of_an_unknown_type_is_left_out(tmp_path):
    assert places(extracted(tmp_path, nbformat_4({"cell_type": "widget", "source": "x"}, code("y")))) == [("code", "y", [], 0)]


def test_a_notebook_past_the_bounds_stops_partial(tmp_path):
    result = extracted(tmp_path, nbformat_4(code("a"), code("b"), code("c")), limits=Limits(max_blocks=2))

    assert [text for _, text, _, _ in places(result)] == ["a", "b"]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


def test_a_lone_surrogate_a_json_escape_writes_is_replaced(tmp_path):
    """The child prints its result as UTF-8, which a lone surrogate is not."""
    data = b'{"nbformat": 4, "cells": [{"cell_type": "markdown", "source": "\\ud800 \\ud83d\\ude00"}]}'

    result = extracted(tmp_path, data)

    assert places(result) == [("paragraph", "\N{REPLACEMENT CHARACTER} \N{GRINNING FACE}", [], 0)]
    assert result.warnings == ["replaced_characters"]


def test_a_lone_surrogate_in_a_source_list_is_replaced(tmp_path):
    data = b'{"nbformat": 4, "cells": [{"cell_type": "code", "source": ["a = 1\\n", "b = \\"\\udc00\\""]}]}'

    result = extracted(tmp_path, data)

    assert places(result) == [("code", "a = 1\nb = \"\N{REPLACEMENT CHARACTER}\"", [], 0)]
    assert result.warnings == ["replaced_characters"]


def heading_cell(level, source):
    return {"cell_type": "heading", "level": level, "source": source, "metadata": {}}


def nbformat_3(*cells):
    return {"nbformat": 3, "nbformat_minor": 0, "metadata": {}, "worksheets": [{"cells": list(cells), "metadata": {}}]}


@pytest.mark.parametrize("level", [0, 7, True, "2", None], ids=["zero", "seven", "true", "a string", "null"])
def test_a_heading_cell_of_a_level_out_of_one_to_six_is_a_top_level_heading(tmp_path, level):
    old = nbformat_3(heading_cell(2, "개요"), heading_cell(level, "정렬"), {"cell_type": "raw", "source": "본문", "metadata": {}})

    assert places(extracted(tmp_path, old))[-1] == ("paragraph", "본문", ["정렬"], 0)


@pytest.mark.parametrize("level", [[[2]], {}], ids=["list", "object"])
def test_a_heading_cell_of_a_level_that_is_no_number_is_corrupt(tmp_path, level):
    with pytest.raises(Refused) as refused:
        extracted(tmp_path, nbformat_3(heading_cell(level, "정렬")))

    assert refused.value.status is Status.CORRUPT


def test_a_heading_cell_reads_as_one_line(tmp_path):
    source = ["1주차\n", "정렬\x0b과\N{LINE SEPARATOR}탐색\N{PARAGRAPH SEPARATOR}\r\n"]
    old = nbformat_3(heading_cell(1, source), {"cell_type": "raw", "source": "본문", "metadata": {}})

    assert places(extracted(tmp_path, old)) == [
        ("heading", "1주차 정렬 과 탐색", [], 0), ("paragraph", "본문", ["1주차 정렬 과 탐색"], 0),
    ]


def test_a_notebook_of_a_later_nbformat_reads_as_4(tmp_path):
    later = {"nbformat": 5, "nbformat_minor": 0, "metadata": {}, "cells": [markdown("# 실습"), code("x = 1")]}

    assert places(extracted(tmp_path, later)) == [("heading", "실습", [], 0), ("code", "x = 1", ["실습"], 0)]


def test_a_corrupt_reason_quotes_no_more_than_a_line_of_the_file(tmp_path):
    with pytest.raises(Refused) as refused:
        extracted(tmp_path, {"nbformat": "4" * 100_000, "cells": []})

    assert refused.value.status is Status.CORRUPT
    assert len(refused.value.reason) < 200


@pytest.mark.parametrize("separator", ["\n", "\r\n", "\r", "\x0b", "\x0c", "\x1c", "\x85", "\N{LINE SEPARATOR}", "\N{PARAGRAPH SEPARATOR}"])
def test_a_markdown_cell_reads_as_the_text_extractor_reads_markdown(tmp_path, separator):
    source = separator.join(["# 정렬", "버블 정렬은", "느립니다", "", "## 비교", "끝"])
    path = tmp_path / "notes.md"
    path.write_text(source, encoding="utf-8", newline="")

    as_text = text.extract(path, {"syntax": "markdown"}, Limits())

    assert extracted(tmp_path, nbformat_4(markdown(source))).blocks == as_text.blocks



@pytest.mark.parametrize(
    ("parsed", "kept"),
    [
        ({"cell_type": "code", "outputs": [PNG_OUTPUT], "source": "x"}, {"cell_type": "code", "outputs": True, "source": "x"}),
        ({"cell_type": "code", "outputs": [], "source": "x"}, {"cell_type": "code", "outputs": False, "source": "x"}),
        ({"cell_type": "markdown", "attachments": {"a.png": {"image/png": "iVBORw0KGgo="}}, "source": "x"}, {"cell_type": "markdown", "source": "x"}),
        ({"output_type": "stream", "text": ["a"]}, {"output_type": "stream", "text": ["a"]}),
    ],
    ids=["outputs", "no outputs", "attachments", "another object"],
)
def test_each_object_parsed_keeps_whether_it_had_outputs_and_not_what_they_or_its_attachments_held(parsed, kept):
    assert notebook._without_outputs(parsed) == kept
