"""What the Hub reads out of a strokes Blob (#17 PR2): the same files the contract takes, whatever a file costs to refuse."""

import json
import random
import subprocess
import sys
from pathlib import Path

import pytest
from campuslife_contracts import contract_root, validate
from campuslife_contracts.jsonio import NotStrictJson, loads_strict
from handwriting_bench import drawn
from test_capture_commit import blob_store

from campuslife_hub import isolate, strokes, strokes_file

__all__ = ["blob_store"]

FIXTURES = contract_root() / "fixtures"
WITHOUT_INK = {"nothing_drawn"}
"""The only fixture whose layer has no ink: text_notes_in_a_newer_version has no stroke either, but a v the Hub does not know."""


def files(kind):
    return sorted(path for path in (FIXTURES / kind / "annotation_layer" / "strokes").glob("*.json") if not path.name.endswith(".expect.json"))


@pytest.mark.parametrize("path", [*files("valid"), *files("forward")], ids=lambda path: path.stem)
def test_every_strokes_file_of_the_contract_is_read_and_says_whether_it_holds_ink(path):
    assert strokes.read(path.read_bytes()) == strokes.Ink(path.stem not in WITHOUT_INK)


@pytest.mark.parametrize("path", files("invalid"), ids=lambda path: path.stem)
def test_no_file_the_contract_refuses_is_read(path):
    assert strokes.read(path.read_bytes()) is None


EMPTY = '{"v":1,"page_box":{"w":1,"h":1,"rotation":0},"strokes":[]%s}'


@pytest.mark.parametrize(
    "data",
    [
        pytest.param(b"", id="empty"),
        pytest.param(b"%PDF-1.7", id="not JSON"),
        pytest.param((EMPTY % "").encode("utf-16"), id="not UTF-8"),
        pytest.param((EMPTY % "").encode("utf-8-sig"), id="a byte order mark"),
        pytest.param((EMPTY % ',"v":1').encode(), id="a member twice"),
        pytest.param((EMPTY % ',"note":{"a":1,"a":1}').encode(), id="a member twice in what it does not know"),
        pytest.param((EMPTY % ',"n":NaN').encode(), id="NaN"),
        pytest.param((EMPTY % ',"n":1e999').encode(), id="a number past a double"),
        pytest.param((EMPTY % (',"n":' + "9" * 5000)).encode(), id="an integer of 5000 digits"),
        pytest.param((EMPTY % r',"n":"\ud800"').encode(), id="half a surrogate pair"),
        pytest.param((EMPTY % ',"n":"\u1100\u1161"').encode(), id="text that is not NFC"),
        pytest.param((EMPTY % (',"n":' + "[" * 200_000 + "]" * 200_000)).encode(), id="arrays 200,000 deep"),
        pytest.param((EMPTY % (',"n":' + '{"a":' * 200_000 + "1" + "}" * 200_000)).encode(), id="objects 200,000 deep"),
        pytest.param(b'[{"x":0,"y":0}]', id="points alone"),
        pytest.param(b'{"x":0,"y":0}', id="a point alone"),
    ],
)
def test_a_file_no_client_could_read_is_refused(data):
    assert strokes.read(data) is None


def nested(levels, opening="[", closing="]"):
    """A strokes file whose unknown member goes levels deep, the file itself counted."""
    return (EMPTY % (',"n":' + opening * (levels - 1) + closing * (levels - 1))).encode()


@pytest.mark.parametrize(("opening", "closing"), [("[", "]"), ('{"a":', "}"), ('[{"a":', "}]")])
def test_a_file_is_read_64_levels_deep_and_not_one_deeper(opening, closing):
    """HARNESS "strokes.v1의 좌표와 점": what is deeper costs more to read than it can say."""
    closed = {"[": "[]", '{"a":': '{"a":{}}', '[{"a":': '[{"a":[]}]'}[opening]
    levels = {"[": 1, '{"a":': 2, '[{"a":': 3}[opening]
    step = opening.count("[") + opening.count("{")

    def deep(total):
        body = closed
        for _ in range((total - 1 - levels) // step):
            body = opening + body + closing
        body = "[" * ((total - 1 - levels) % step) + body + "]" * ((total - 1 - levels) % step)
        return (EMPTY % (',"n":' + body)).encode()

    assert strokes.read(deep(64)) == strokes.Ink(False)
    assert strokes.read(deep(65)) is None


@pytest.mark.parametrize("text", ["[" * 500, "]" * 500, '\\"' + "[" * 500, "\\\\", '{"a":' .replace('"', '\\"') * 200], ids=["opening", "closing", "after a quote", "a backslash", "objects"])
def test_brackets_in_text_are_no_levels(text):
    data = (EMPTY % f',"n":"{text}","m":[[1]]').encode()
    assert by_the_contract(data.decode()) == strokes.read(data) == strokes.Ink(False)


SIZES = [0, strokes.INLINE_BYTES + 1]
"""What a file is filled up to: read in the Hub, and in a process of its own."""


@pytest.mark.parametrize("size", SIZES, ids=["here", "in a child"])
async def test_a_stored_file_says_the_same_wherever_it_is_read(blob_store, size):
    async def said(data):
        return await strokes.look(blob_store, (await blob_store.put_bytes(data.ljust(size))).sha256)

    assert await said((EMPTY % "").encode()) == strokes.Ink(False)
    assert await said((EMPTY % ',"n":"글"').encode()) == strokes.Ink(False)
    assert await said((EMPTY % "").replace("1", "2", 1).encode()) == strokes.Ink(True)
    for data in (b"", b"%PDF-1.7", nested(65), nested(200_000), (EMPTY % ',"v":1').encode(), (EMPTY % "").encode("utf-16")):
        assert await said(data) is strokes.NoInk.UNREADABLE
    assert await strokes.look(blob_store, "ab" * 32) is strokes.NoInk.ABSENT


@pytest.mark.parametrize("member", [
    '"n":["\u1100\u1161"]', '"n":[["\u1100\u1161"]]', '"n":[{"a":["\\ud800"]}]', '"n":[{"\u1100\u1161":1}]', '"n_raw":["\u1100\u1161"]', '"n_raw":"\u1100\u1161"',
    '"n_raw":{"a":"\u1100\u1161"}', '"n":["\\u1100\\u1161"]', '"n_raw":"\\ud800"', '"\\ud800_raw":"a"', '"n":["글",["a"]]',
], ids=ascii)
def test_text_is_held_to_the_contract_however_deep_it_is(member):
    text = EMPTY % f",{member}"
    assert strokes.read(text.encode()) == by_the_contract(text)


def filled(unit, head=(EMPTY % ',"n":[').removesuffix("}"), tail="]}"):
    """A file of units as large as a strokes file may be."""
    many = (strokes.MAX_BYTES - len(head.encode()) - len(tail.encode())) // (len(unit) + 1)
    return (head + ",".join([unit] * many) + tail).encode()


STROKE = '{"v":1,"page_box":{"w":1,"h":1,"rotation":0},"strokes":[{"ink":"pen","color":"#000000ff","width":2,"points":['


@pytest.mark.parametrize(
    "data",
    [
        pytest.param(lambda: filled('{"x":0.12345,"y":0.54321}', STROKE, "]}]}"), id="points"),
        pytest.param(lambda: filled('{"x":0,"y":0}', STROKE, ']}],"title":"\U0001f58a"}'), id="the most points, and a character past the BMP"),
        pytest.param(lambda: filled("[0.12345,0.54321]"), id="points as a later version may write them"),
    ],
)
async def test_the_largest_honest_files_are_read_within_the_bounds(blob_store, data):
    assert isinstance(await strokes.look(blob_store, (await blob_store.put_bytes(data())).sha256), strokes.Ink)


async def test_a_file_that_needs_more_memory_than_the_bound_is_no_strokes(blob_store):
    assert await strokes.look(blob_store, (await blob_store.put_bytes(filled("[]"))).sha256) is strokes.NoInk.UNREADABLE


@pytest.mark.parametrize(
    ("printed", "reached", "told", "answer"),
    [
        ("out_of_memory", True, True, strokes.NoInk.UNREADABLE),
        ("out_of_memory", False, True, None),
        ("out_of_memory", False, False, strokes.NoInk.UNREADABLE),
        ("unreadable", False, True, strokes.NoInk.UNREADABLE),
    ],
    ids=["its own limit", "the machine is short", "only its limit can run out", "no strokes"],
)
async def test_only_a_file_that_needs_too_much_memory_is_refused_for_it(blob_store, monkeypatch, printed, reached, told, answer):
    """A machine short of memory for a while must not call handwriting unreadable: that answer is remembered."""
    async def ended(*_, **__):
        return isolate.RunResult(0, f"{printed}\n".encode(), b"", False, reached, False)

    monkeypatch.setattr(isolate, "run", ended)
    monkeypatch.setattr(isolate, "TELLS_MEM_EXCEEDED", told)
    stored = await blob_store.put_bytes((EMPTY % "").encode().ljust(strokes.INLINE_BYTES + 1))
    if answer is None:
        with pytest.raises(strokes.ReadFailed):
            await strokes.look(blob_store, stored.sha256)
    else:
        assert await strokes.look(blob_store, stored.sha256) is answer


def test_a_reader_out_of_memory_does_not_call_the_file_unreadable(tmp_path, monkeypatch):
    def short_of_memory(data):
        raise MemoryError

    file = tmp_path / "strokes.json"
    file.write_text(EMPTY % "", encoding="utf-8")
    monkeypatch.setattr(strokes_file, "read", short_of_memory)
    assert strokes_file.say(file) == "out_of_memory"


NO_CONSOLE_CHILD = """
import asyncio, sys
from pathlib import Path
from types import SimpleNamespace
sys.stdin = sys.stdout = sys.stderr = None
from campuslife_hub import strokes

said = asyncio.run(strokes._read_in_child(SimpleNamespace(path_of=lambda sha256: Path({path!r})), "ab" * 32))
Path({out!r}).write_text(repr(said), encoding="utf-8")
"""


def test_a_hub_without_console_streams_still_reads_strokes_in_a_child(tmp_path):
    """As the logon task runs the Hub: through pythonw on Windows, with every standard stream None."""
    windowless = Path(sys.executable).with_name("pythonw.exe")
    interpreter = str(windowless) if sys.platform == "win32" and windowless.exists() else sys.executable
    file, out = tmp_path / "strokes.json", tmp_path / "out.txt"
    file.write_bytes(drawn(1))

    finished = subprocess.run([interpreter, "-c", NO_CONSOLE_CHILD.format(path=str(file), out=str(out))], capture_output=True, timeout=120)

    assert finished.returncode == 0, finished.stderr
    assert out.read_text(encoding="utf-8") == repr(strokes.Ink(True))


async def test_a_read_that_did_not_end_says_nothing_of_the_file(blob_store, monkeypatch):
    """A slow or stopped Hub must not call handwriting unreadable: that answer is remembered."""
    stored = await blob_store.put_bytes((EMPTY % "").encode().ljust(strokes.INLINE_BYTES + 1))
    monkeypatch.setattr(strokes, "READ_SECONDS", 0.001)
    with pytest.raises(strokes.ReadFailed):
        await strokes.look(blob_store, stored.sha256)
    monkeypatch.undo()
    assert await strokes.look(blob_store, stored.sha256) == strokes.Ink(False)


VALUES = [None, True, False, 0, 1, -1, 1.0, 0.5, -0.0, 100, 100.00001, -100, -100.5, 90, 360, 270, 1_000_000, 1_000_001, 2**63, 2**63 - 1, "", "pen", "Pen",
          "pen\n", "#112233ff", "#112233FF", "글", "\u1100\u1161", [], {}, [0.5, 0.5], {"x": 0, "y": 1}, [{"x": 0.1, "y": 0.2}]]
NAMES = ["v", "page_box", "strokes", "w", "h", "rotation", "ink", "color", "width", "points", "x", "y", "opacity", "글", "\u1100\u1161", "n_raw"]


def places(value, found):
    if isinstance(value, dict | list):
        found.append(value)
        for each in value.values() if isinstance(value, dict) else value:
            places(each, found)
    return found


def changed(rng, document):
    """document with one or two members or elements replaced, added or taken out."""
    document = json.loads(json.dumps(document))
    for _ in range(rng.randint(1, 2)):
        at = rng.choice(places(document, []))
        value = json.loads(json.dumps(rng.choice(VALUES)))
        if isinstance(at, dict):
            name = rng.choice([*at, *at, rng.choice(NAMES)])
            if rng.random() < 0.3:
                at.pop(name, None)
            else:
                at[name] = value
        elif at and rng.random() < 0.5:
            at[rng.randrange(len(at))] = value
        else:
            at.append(value)
    return document


def by_the_contract(text):
    try:
        document = loads_strict(text)
    except NotStrictJson:
        return None
    if validate("annotation_layer/strokes", document):
        return None
    return strokes.Ink(document["v"] != 1 or document["strokes"] != [])


def test_it_reads_exactly_the_files_the_contracts_own_validator_takes():
    """The Hub has a reader of its own because the validator takes some 40 us a point; this holds the one to the other."""
    rng = random.Random(17)
    documents = [json.loads(path.read_text(encoding="utf-8")) for path in (*files("valid"), *files("forward"))]
    taken = 0
    for turn in range(1500):
        text = json.dumps(changed(rng, rng.choice(documents)), ensure_ascii=rng.random() < 0.5)
        expected = by_the_contract(text)
        assert strokes.read(text.encode()) == expected, (turn, text)
        taken += expected is not None
    assert 150 < taken < 1350
