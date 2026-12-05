import hashlib
import os
import subprocess
import sys
import unicodedata

import pytest

from campuslife_contracts import Rule, RuleViolation, SchemaViolation, rules

NFC = "강의 자료.pdf"
NFD = unicodedata.normalize("NFD", NFC)
OPEN_OBJECT = {"type": "object"}


def test_nfd_string_value_breaks_nfc(make_contract):
    contract = make_contract({"t/o": OPEN_OBJECT})
    assert contract.validate("t/o", {"name": NFC}) == []
    assert contract.validate("t/o", {"name": NFD, "list": ["ok", NFD]}) == [
        RuleViolation(path="/list/1", rule=Rule.NFC),
        RuleViolation(path="/name", rule=Rule.NFC),
    ]


def test_nfd_member_name_breaks_nfc_at_that_member(make_contract):
    contract = make_contract({"t/o": OPEN_OBJECT})
    assert contract.validate("t/o", {NFD: 1}) == [RuleViolation(path="/" + NFD, rule=Rule.NFC)]


def test_raw_members_keep_the_original_text(make_contract):
    contract = make_contract({"t/o": OPEN_OBJECT})
    assert contract.validate("t/o", {"original_filename": NFC, "original_filename_raw": NFD}) == []


def test_raw_member_name_itself_must_be_nfc(make_contract):
    contract = make_contract({"t/o": OPEN_OBJECT})
    key = unicodedata.normalize("NFD", "파일_raw")
    assert contract.validate("t/o", {key: NFD}) == [RuleViolation(path="/" + key, rule=Rule.NFC)]


def test_nfc_is_reported_alongside_schema_violations(make_contract):
    contract = make_contract({"t/s": {"type": "string", "maxLength": 3}})
    assert contract.validate("t/s", NFD) == [
        SchemaViolation(path="", keyword="maxLength"),
        RuleViolation(path="", rule=Rule.NFC),
    ]


def test_tz_must_exist_in_the_iana_database(make_contract):
    contract = make_contract({"t/tz": {"type": "string", "x-tz-exists": True}})
    assert contract.validate("t/tz", "Asia/Seoul") == []
    assert contract.validate("t/tz", "America/Argentina/Buenos_Aires") == []
    assert contract.validate("t/tz", "Asia/Gotham") == [RuleViolation(path="", rule=Rule.TZ_EXISTS)]


def test_tz_rule_ignores_values_of_another_type(make_contract):
    contract = make_contract({"t/tz": {"x-tz-exists": True}})
    assert contract.validate("t/tz", 9) == []


RANGES = {
    "type": "object",
    "x-range-order": [
        {"start": "start_ms", "end": "end_ms"},
        {"start": "start", "end": "end", "strict": True},
    ],
}


def test_range_end_may_equal_start_unless_strict(make_contract):
    contract = make_contract({"t/r": RANGES})
    assert contract.validate("t/r", {"start_ms": 5, "end_ms": 5}) == []
    assert contract.validate("t/r", {"start": "09:00", "end": "09:00"}) == [
        RuleViolation(path="/end", rule=Rule.RANGE_ORDER)
    ]


def test_range_end_before_start_breaks_range_order(make_contract):
    contract = make_contract({"t/r": RANGES})
    assert contract.validate("t/r", {"start_ms": 1930000, "end_ms": 1929999}) == [
        RuleViolation(path="/end_ms", rule=Rule.RANGE_ORDER)
    ]
    assert contract.validate("t/r", {"start": "10:30", "end": "09:00"}) == [
        RuleViolation(path="/end", rule=Rule.RANGE_ORDER)
    ]


def test_range_rule_skips_pairs_that_are_absent_or_not_comparable(make_contract):
    contract = make_contract({"t/r": RANGES})
    assert contract.validate("t/r", {"start_ms": 5}) == []
    assert contract.validate("t/r", {"start_ms": 5, "end_ms": "4"}) == []
    assert contract.validate("t/r", {"start_ms": True, "end_ms": 0}) == []


def test_local_dates_are_ordered_by_their_date_whatever_their_zone(make_contract):
    contract = make_contract({"t/r": {"type": "object", "x-range-order": [{"start": "starts_at", "end": "ends_at"}]}})

    def dates(start, end, end_tz="Asia/Seoul"):
        return {"starts_at": {"date": start, "tz": "Asia/Seoul"}, "ends_at": {"date": end, "tz": end_tz}}

    assert contract.validate("t/r", dates("2027-03-16", "2027-03-16")) == []
    assert contract.validate("t/r", dates("2027-03-16", "2027-03-17")) == []
    assert contract.validate("t/r", dates("2027-03-16", "2027-03-15")) == [RuleViolation(path="/ends_at", rule=Rule.RANGE_ORDER)]
    assert contract.validate("t/r", dates("2027-03-16", "2027-03-15", "America/New_York")) == [
        RuleViolation(path="/ends_at", rule=Rule.RANGE_ORDER)
    ]


def test_local_dates_ignore_their_zones_even_where_the_zones_would_reorder_them(make_contract):
    contract = make_contract({"t/r": {"type": "object", "x-range-order": [{"start": "starts_at", "end": "ends_at"}]}})

    def dates(start, start_tz, end, end_tz):
        return {"starts_at": {"date": start, "tz": start_tz}, "ends_at": {"date": end, "tz": end_tz}}

    # The same date: in order, although Seoul's day begins 13 hours before New York's.
    assert contract.validate("t/r", dates("2027-03-16", "America/New_York", "2027-03-16", "Asia/Seoul")) == []
    # A day earlier: out of order, although Pago Pago's 03-16 ends after Kiritimati's 03-17 begins.
    assert contract.validate("t/r", dates("2027-03-17", "Pacific/Kiritimati", "2027-03-16", "Pacific/Pago_Pago")) == [
        RuleViolation(path="/ends_at", rule=Rule.RANGE_ORDER)
    ]


def test_range_rule_skips_a_local_date_beside_an_instant(make_contract):
    contract = make_contract({"t/r": {"type": "object", "x-range-order": [{"start": "starts_at", "end": "ends_at"}]}})
    day = {"date": "2027-03-16", "tz": "Asia/Seoul"}
    assert contract.validate("t/r", {"starts_at": day, "ends_at": "2027-03-15T00:00:00.000Z"}) == []
    assert contract.validate("t/r", {"starts_at": day, "ends_at": {"tz": "Asia/Seoul"}}) == []


def test_box_must_stay_inside_the_unit_square(make_contract):
    contract = make_contract({"t/box": {"type": "array", "x-box-extent": True}})
    assert contract.validate("t/box", [0.5, 0.5, 0.5, 0.5]) == []
    assert contract.validate("t/box", [0.8, 0.2, 0.5, 0.3]) == [RuleViolation(path="", rule=Rule.BOX_EXTENT)]
    assert contract.validate("t/box", [0.2, 0.4, 0.3, 0.7]) == [RuleViolation(path="", rule=Rule.BOX_EXTENT)]


def test_box_rule_ignores_malformed_boxes(make_contract):
    contract = make_contract({"t/box": {"x-box-extent": True}})
    assert contract.validate("t/box", [0.8, 0.2]) == []
    assert contract.validate("t/box", ["a", 0, 1, 1]) == []


def test_tz_rule_holds_without_a_system_tz_database():
    # A fresh interpreter with an empty PYTHONTZPATH has no system zone files,
    # as on Windows; nothing cached by earlier tests can leak in.
    probe = (
        "import zoneinfo, campuslife_contracts as c;"
        "assert zoneinfo.TZPATH == ();"
        "print(c.validate('common/tz', 'Asia/Seoul'), c.validate('common/tz', 'Asia/Gotham'))"
    )
    result = subprocess.run(
        [sys.executable, "-c", probe],
        env={**os.environ, "PYTHONTZPATH": ""},
        check=True,
        capture_output=True,
        text=True,
    )
    assert result.stdout.strip() == "[] [RuleViolation(path='', rule=<Rule.TZ_EXISTS: 'tz_exists'>)]"


def test_tz_rule_skips_names_that_already_break_their_pattern(make_contract):
    contract = make_contract({"t/tz": {"type": "string", "pattern": "^[A-Z][a-z]+/[A-Za-z_]+$", "x-tz-exists": True}})
    assert contract.validate("t/tz", "+09:00") == [SchemaViolation(path="", keyword="pattern")]


def test_raw_exemption_covers_only_the_string_value_itself(make_contract):
    contract = make_contract({"t/o": OPEN_OBJECT})
    assert contract.validate("t/o", {"b_raw": {"nested": NFD}, "c_raw": [NFD]}) == [
        RuleViolation(path="/b_raw/nested", rule=Rule.NFC),
        RuleViolation(path="/c_raw/0", rule=Rule.NFC),
    ]


DATE = {"type": "string", "pattern": "^[0-9]{4}-[0-9]{2}-[0-9]{2}", "x-calendar-date": True}


def test_calendar_date_must_exist(make_contract):
    contract = make_contract({"t/date": DATE})
    assert contract.validate("t/date", "2024-02-29") == []
    assert contract.validate("t/date", "2024-02-29T23:59:59.999Z") == []
    assert contract.validate("t/date", "2023-02-29") == [RuleViolation(path="", rule=Rule.CALENDAR)]
    assert contract.validate("t/date", "2024-04-31") == [RuleViolation(path="", rule=Rule.CALENDAR)]
    assert contract.validate("t/date", "2023-02-30T00:00:00.000Z") == [RuleViolation(path="", rule=Rule.CALENDAR)]


def test_calendar_rule_skips_values_that_already_break_their_pattern(make_contract):
    contract = make_contract({"t/date": DATE})
    assert contract.validate("t/date", "2024-2-30") == [SchemaViolation(path="", keyword="pattern")]
    assert contract.validate("t/date", 20240229) == [SchemaViolation(path="", keyword="type")]


def test_range_rule_skips_pairs_whose_values_break_their_own_schema(make_contract):
    hhmm = {"type": "string", "pattern": "^([01][0-9]|2[0-3]):[0-5][0-9]$"}
    contract = make_contract(
        {
            "t/slot": {
                "type": "object",
                "properties": {"start": hhmm, "end": hhmm},
                "x-range-order": [{"start": "start", "end": "end", "strict": True}],
            }
        }
    )
    assert contract.validate("t/slot", {"start": "24:00", "end": "10:15"}) == [
        SchemaViolation(path="/start", keyword="pattern")
    ]


def test_tz_rule_uses_exactly_the_tzdata_zone_list():
    from importlib.resources import files

    from campuslife_contracts.rules import _iana_zones

    shipped = set(files("tzdata").joinpath("zones").read_text(encoding="utf-8").split())
    assert _iana_zones() == shipped


RAW_FORM = {"type": "object", "x-raw-form": [{"raw": "name_raw", "text": "name"}]}


def test_raw_member_holds_the_received_form_of_its_nfc_text(make_contract):
    contract = make_contract({"t/file": RAW_FORM})
    assert contract.validate("t/file", {"name": NFC, "name_raw": NFD}) == []
    assert contract.validate("t/file", {"name": NFC}) == []


@pytest.mark.parametrize(
    "instance",
    [{"name": NFC, "name_raw": NFC}, {"name": NFC, "name_raw": unicodedata.normalize("NFD", "다른 파일.pdf")}],
    ids=["raw-already-nfc", "raw-of-another-name"],
)
def test_raw_member_that_is_not_the_received_form_breaks_raw_form(make_contract, instance):
    contract = make_contract({"t/file": RAW_FORM})
    assert contract.validate("t/file", instance) == [RuleViolation(path="/name_raw", rule=Rule.RAW_FORM)]


def test_raw_form_skips_members_that_break_their_own_schema(make_contract):
    contract = make_contract(
        {"t/file": {**RAW_FORM, "properties": {"name": {"type": "string", "minLength": 1}}}}
    )
    assert contract.validate("t/file", {"name": "", "name_raw": NFD}) == [
        SchemaViolation(path="/name", keyword="minLength")
    ]


RELATION = {
    "type": "object",
    "properties": {"type": {"enum": ["about", "tagged"]}},
    "x-relation-id": True,
}


def test_relation_id_is_from_type_to_joined_by_bars(make_contract):
    contract = make_contract({"t/rel": RELATION})
    good = {"id": "item:a|about|item:b", "from": "item:a", "type": "about", "to": "item:b"}
    assert contract.validate("t/rel", good) == []
    assert contract.validate("t/rel", {**good, "id": "item:b|about|item:a"}) == [
        RuleViolation(path="/id", rule=Rule.RELATION_ID)
    ]


def test_relation_id_rule_skips_members_that_break_their_own_schema(make_contract):
    contract = make_contract({"t/rel": RELATION})
    bad_type = {"id": "item:a|about|item:b", "from": "item:a", "type": "abuot", "to": "item:b"}
    assert contract.validate("t/rel", bad_type) == [SchemaViolation(path="/type", keyword="enum")]


SELF = {"type": "object", "properties": {"to": {"type": "string", "minLength": 1}}, "x-relation-not-self": True}


def test_relation_from_an_entity_to_itself_breaks_relation_self(make_contract):
    contract = make_contract({"t/rel": SELF})
    assert contract.validate("t/rel", {"from": "item:a", "to": "item:b"}) == []
    assert contract.validate("t/rel", {"from": "item:a", "to": "item:a"}) == [
        RuleViolation(path="/to", rule=Rule.RELATION_SELF)
    ]


def test_relation_self_skips_ends_that_break_their_own_schema(make_contract):
    contract = make_contract({"t/rel": SELF})
    assert contract.validate("t/rel", {"from": "", "to": ""}) == [SchemaViolation(path="/to", keyword="minLength")]


def test_relation_id_can_take_its_parts_from_a_member(make_contract):
    contract = make_contract({"t/create": {"type": "object", "x-relation-id": "data"}})
    good = {"id": "item:a|about|item:b", "data": {"from": "item:a", "type": "about", "to": "item:b"}}
    assert contract.validate("t/create", good) == []
    assert contract.validate("t/create", {**good, "id": "item:a|about|item:c"}) == [
        RuleViolation(path="/id", rule=Rule.RELATION_ID)
    ]


BATCH = {
    "type": "array",
    "items": {"type": "object", "properties": {"result": {"enum": ["applied", "retry", "not_attempted", "rejected"]}}},
    "x-batch-order": True,
}


@pytest.mark.parametrize(
    ("results", "broken"),
    [
        (["applied", "rejected", "applied"], []),
        (["applied", "retry", "not_attempted", "not_attempted"], []),
        (["retry"], []),
        (["applied", "retry", "applied"], [2]),
        (["not_attempted", "applied"], [0]),
        (["applied", "retry", "retry"], [2]),
    ],
    ids=["no-retry", "retry-then-rest-skipped", "lone-retry", "applied-after-retry", "skipped-without-retry",
         "second-retry"],
)
def test_only_mutations_after_the_first_retry_are_not_attempted(make_contract, results, broken):
    contract = make_contract({"t/batch": BATCH})
    instance = [{"result": result} for result in results]
    assert contract.validate("t/batch", instance) == [
        RuleViolation(path=f"/{index}/result", rule=Rule.BATCH_ORDER) for index in broken
    ]


def test_batch_order_skips_results_that_break_their_own_schema(make_contract):
    contract = make_contract({"t/batch": BATCH})
    assert contract.validate("t/batch", [{"result": "retry"}, {"result": "skipped"}]) == [
        SchemaViolation(path="/1/result", keyword="enum")
    ]


def test_batch_order_stops_judging_at_a_result_that_breaks_its_own_schema(make_contract):
    contract = make_contract({"t/batch": {**BATCH, "items": {**BATCH["items"], "required": ["result", "id"]}}})
    instance = [{"result": "applied", "id": 1}, {"result": "retry"}, {"result": "not_attempted", "id": 3}]
    assert contract.validate("t/batch", instance) == [SchemaViolation(path="/1/id", keyword="required")]


ORIGINAL = {
    "type": "object",
    "properties": {"mutation_id": {"type": "string", "pattern": "^m[0-9]$"}, "original": {"type": "object"}},
    "x-original-id": True,
}


@pytest.mark.parametrize(
    ("instance", "expected"),
    [
        ({"mutation_id": "m1", "original": {"mutation_id": "m1"}}, []),
        ({"mutation_id": "m1"}, []),
        ({"mutation_id": "m1", "original": {"mutation_id": "m2"}}, [RuleViolation("/original/mutation_id", Rule.ORIGINAL_ID)]),
        ({"mutation_id": "m1", "original": {}}, []),
    ],
    ids=["same", "no-original", "other-id", "original-without-id-is-required's"],
)
def test_original_id(make_contract, instance, expected):
    assert make_contract({"t/result": ORIGINAL}).validate("t/result", instance) == expected


def test_original_id_skips_ids_that_break_their_schema(make_contract):
    contract = make_contract({"t/result": ORIGINAL})
    assert contract.validate("t/result", {"mutation_id": "x", "original": {"mutation_id": "m2"}}) == [
        SchemaViolation("/mutation_id", "pattern")
    ]
    assert contract.validate("t/result", {"mutation_id": "m1", "original": {"mutation_id": "y"}}) == []


FEED = {
    "type": "object",
    "properties": {
        "changes": {
            "type": "array",
            "items": {
                "type": "object",
                "required": ["id", "rev"],
                "properties": {"id": {"type": "string"}, "rev": {"type": "integer", "minimum": 0}, "data": {"type": "object"}},
            },
        },
        "next_since": {"type": "integer", "minimum": 0},
    },
    "x-feed-order": True,
}


def row(id_, rev, data_id=None):
    return {"id": id_, "rev": rev, **({} if data_id is None else {"data": {"id": data_id}})}


@pytest.mark.parametrize(
    ("instance", "expected"),
    [
        ({"changes": [row("a", 1, "a"), row("b", 4)], "next_since": 4}, []),
        ({"changes": [], "next_since": 0}, []),
        ({"changes": [row("a", 1, "b")], "next_since": 1}, ["/changes/0/id"]),
        ({"changes": [row("a", 3), row("b", 2), row("c", 4)], "next_since": 4}, ["/changes/1/rev"]),
        ({"changes": [row("a", 3), row("b", 3)], "next_since": 3}, ["/changes/1/rev"]),
        ({"changes": [row("a", 1), row("b", 5)], "next_since": 4}, ["/next_since"]),
    ],
    ids=["ordered", "empty", "id-differs-from-data", "rev-goes-back", "rev-repeats", "next-since-below-rev"],
)
def test_feed_order(make_contract, instance, expected):
    assert make_contract({"t/feed": FEED}).validate("t/feed", instance) == [
        RuleViolation(path, Rule.FEED_ORDER) for path in expected
    ]


def test_feed_order_skips_rows_and_cursors_that_break_their_schema(make_contract):
    contract = make_contract({"t/feed": FEED})
    assert contract.validate("t/feed", {"changes": [row("a", 3), row("b", -1), row("c", 4)], "next_since": 4}) == [
        SchemaViolation("/changes/1/rev", "minimum")
    ]
    assert contract.validate("t/feed", {"changes": [row("a", 3)], "next_since": "3"}) == [
        SchemaViolation("/next_since", "type")
    ]


CHUNKS = {
    "type": "object",
    "properties": {
        "size": {"type": "integer", "minimum": 0},
        "chunk_size": {"type": "integer", "minimum": 1},
        "received": {"type": "array", "items": {"type": "integer", "minimum": 0}},
    },
    "x-chunk-index": True,
}


@pytest.mark.parametrize(
    ("instance", "expected"),
    [
        ({"size": 9, "chunk_size": 4, "received": [0, 2, 1]}, []),
        ({"size": 9, "chunk_size": 4, "received": [3]}, ["/received/0"]),
        ({"size": 8, "chunk_size": 4, "received": [1, 2]}, ["/received/1"]),
        ({"size": 0, "chunk_size": 4, "received": []}, []),
        ({"size": 0, "chunk_size": 4, "received": [0]}, ["/received/0"]),
        ({"size": 1, "chunk_size": 4, "received": [0]}, []),
    ],
    ids=["inside", "past-the-last", "exact-multiple", "empty-blob", "chunk-of-an-empty-blob", "one-short-chunk"],
)
def test_received_chunks_are_below_the_chunk_count(make_contract, instance, expected):
    assert make_contract({"t/chunks": CHUNKS}).validate("t/chunks", instance) == [
        RuleViolation(path, Rule.CHUNK_INDEX) for path in expected
    ]


def test_chunk_index_skips_sessions_whose_members_break_their_schema(make_contract):
    contract = make_contract({"t/chunks": CHUNKS})
    assert contract.validate("t/chunks", {"size": 9, "chunk_size": 0, "received": [5]}) == [
        SchemaViolation("/chunk_size", "minimum")
    ]
    assert contract.validate("t/chunks", {"size": 9, "received": [5]}) == []


INT64_TEXT = {"type": "string", "pattern": "^[0-9]{1,19}(-[0-9]{1,19})?$", "x-int64-text": True}


@pytest.mark.parametrize(
    ("text", "broken"),
    [("9223372036854775807", False), ("9223372036854775808", True), ("0-9223372036854775807", False),
     ("1-9223372036854775808", True), ("9999999999999999999", True), ("0", False)],
)
def test_decimal_text_stays_inside_int64(make_contract, text, broken):
    assert make_contract({"t/n": INT64_TEXT}).validate("t/n", text) == (
        [RuleViolation("", Rule.INT64_TEXT)] if broken else []
    )


def test_int64_text_skips_text_that_breaks_its_pattern(make_contract):
    assert make_contract({"t/n": INT64_TEXT}).validate("t/n", "99999999999999999999") == [SchemaViolation("", "pattern")]


BYTE_RANGE = {"type": "string", "pattern": "^bytes[= ]([0-9]+-[0-9]*|-[0-9]+)(/[0-9]+)?$", "x-int64-text": True, "x-byte-range": True}


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("bytes=0-0", []),
        ("bytes=5-10", []),
        ("bytes=10-5", [Rule.BYTE_RANGE]),
        ("bytes=10-", []),
        ("bytes=-10", []),
        ("bytes 0-9/10", []),
        ("bytes 0-10/10", [Rule.BYTE_RANGE]),
        ("bytes 9-0/10", [Rule.BYTE_RANGE]),
        ("bytes=10-9223372036854775808", [Rule.INT64_TEXT]),
        ("bytes=9223372036854775808-5", [Rule.INT64_TEXT]),
    ],
    ids=["one-byte", "ordered", "backwards", "open-ended", "suffix", "inside-size", "last-at-size", "backwards-sized",
         "past-int64-is-one-violation",
         "backwards-past-int64-is-one-violation"],
)
def test_byte_range_runs_forward_inside_the_size(make_contract, text, expected):
    assert make_contract({"t/r": BYTE_RANGE}).validate("t/r", text) == [RuleViolation("", rule) for rule in expected]


ANCHORED = {
    "type": "object",
    "properties": {
        "type": {"type": "string", "examples": ["evidence", "about"]},
        "to": {"type": "string"},
        "locators": {"type": "array", "items": {"type": "object", "properties": {"page": {"type": "integer", "minimum": 1}}}},
    },
    "x-locator-anchor": True,
}


@pytest.mark.parametrize(
    ("relation", "expected"),
    [
        ({"type": "evidence", "to": "blob:aa", "locators": [{"blob": "aa"}, {"capture": "c1"}]},
         [RuleViolation(path="/locators/1/capture", rule=Rule.LOCATOR_ANCHOR)]),
        ({"type": "evidence", "to": "capture:c1", "locators": [{"capture": "c1"}, {"kind": "later"}]}, []),
        ({"type": "about", "to": "blob:aa", "locators": [{"blob": "aa"}]}, [RuleViolation(path="/locators", rule=Rule.LOCATOR_ANCHOR)]),
        ({"type": "cites", "to": "blob:aa", "locators": [{"blob": "bb"}]}, []),
        ({"type": "evidence", "locators": [{"blob": "aa"}]}, []),
        ({"type": "evidence", "to": "blob:aa", "locators": [{"blob": "bb", "page": 0}]},
         [SchemaViolation(path="/locators/0/page", keyword="minimum")]),
    ],
    ids=["other-anchor", "capture-and-anchorless", "known-non-evidence", "unknown-type", "no-to", "broken-locator"],
)
def test_locator_anchor_ties_evidence_locators_to_the_target(make_contract, relation, expected):
    assert make_contract({"t/rel": ANCHORED}).validate("t/rel", relation) == expected


A1 = {"type": "string", "pattern": "^[A-Z]+[1-9][0-9]*(:[A-Z]+[1-9][0-9]*)?$", "x-a1-order": True}


@pytest.mark.parametrize(
    ("a1", "expected"),
    [
        ("B2", []),
        ("A1:A1", []),
        ("Z1:AA1", []),
        ("AA1:Z1", [RuleViolation(path="", rule=Rule.A1_ORDER)]),
        ("A10:A9", [RuleViolation(path="", rule=Rule.A1_ORDER)]),
        ("b9:a1", [SchemaViolation(path="", keyword="pattern")]),
    ],
)
def test_a1_order_wants_top_left_to_bottom_right(make_contract, a1, expected):
    assert make_contract({"t/a1": A1}).validate("t/a1", a1) == expected


NOT_SELF = {"type": "object", "properties": {"id": {"type": "string", "minLength": 2}}, "x-conflict-not-self": True}


def test_conflict_self_refuses_the_own_id_and_skips_a_broken_one(make_contract):
    contract = make_contract({"t/s": NOT_SELF})
    assert contract.validate("t/s", {"id": "s1", "conflicts_with": ["s2"]}) == []
    assert contract.validate("t/s", {"id": "s1", "conflicts_with": ["s2", "s1"]}) == [
        RuleViolation(path="/conflicts_with/1", rule=Rule.CONFLICT_SELF)
    ]
    assert contract.validate("t/s", {"id": "s", "conflicts_with": ["s"]}) == [SchemaViolation(path="/id", keyword="minLength")]


SOURCE = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"
OTHER_BLOB = "fcde2b2edba56bf408601fb721fe9b5c338d10ee429ea04fae5511b68fbf8fb9"
HEX64 = {"type": "string", "pattern": "^[0-9a-f]{64}$"}
EXTRACTED = {
    "type": "object",
    "properties": {
        "blob": HEX64,
        "extractor": {"type": "object", "properties": {"id": {"type": "string"}, "version": {"type": "string"}, "params": {"type": "object"}}},
        "blocks": {
            "type": "array",
            "items": {
                "type": "object",
                "properties": {"id": HEX64, "refs": {"type": "array", "items": {"type": "object", "properties": {"page": {"type": "integer", "minimum": 1}}}}},
            },
        },
    },
    "x-block-id": True,
    "x-block-anchor": True,
}


def block_id_by_hand(ordinal):
    """sha256 of canonical_json([blob, extractor id, extractor version, extractor params, ordinal]), the canonical bytes
    written out."""
    return hashlib.sha256(f'["{SOURCE}","text","1",{{"syntax":"plain"}},{ordinal}]'.encode()).hexdigest()


def extracted(*blocks, blob=SOURCE, extractor=None):
    return {"blob": blob, "extractor": extractor or {"id": "text", "version": "1", "params": {"syntax": "plain"}}, "blocks": list(blocks)}


def block(ordinal, *refs, id_=None):
    return {"id": id_ or block_id_by_hand(ordinal), "refs": list(refs) or [{"blob": SOURCE}]}


@pytest.mark.parametrize(
    ("body", "expected"),
    [
        (extracted(block(0), block(1)), []),
        (extracted(block(1), block(0)),
         [RuleViolation("/blocks/0/id", Rule.BLOCK_ID), RuleViolation("/blocks/1/id", Rule.BLOCK_ID)]),
        (extracted(block(0), extractor={"id": "text", "version": "2", "params": {"syntax": "plain"}}), [RuleViolation("/blocks/0/id", Rule.BLOCK_ID)]),
        (extracted(block(0), extractor={"id": "text", "version": "1", "params": {"syntax": "markdown"}}), [RuleViolation("/blocks/0/id", Rule.BLOCK_ID)]),
        (extracted(block(0), extractor={"id": "text", "version": "1", "params": {}}), [RuleViolation("/blocks/0/id", Rule.BLOCK_ID)]),
        (extracted(block(0), blob=OTHER_BLOB, extractor=None) | {"blocks": [block(0, {"blob": OTHER_BLOB})]},
         [RuleViolation("/blocks/0/id", Rule.BLOCK_ID)]),
        (extracted(block(0, id_="AB" * 32)), [SchemaViolation("/blocks/0/id", "pattern")]),
        (extracted(block(0, {"blob": SOURCE, "page": 0}, id_="ab" * 32)), [SchemaViolation("/blocks/0/refs/0/page", "minimum")]),
        (extracted(block(0, id_="ab" * 32), blob="AB" * 32), [SchemaViolation("/blob", "pattern")]),
    ],
    ids=["in-order", "swapped", "other-version", "other-params", "no-params", "other-blob", "malformed-id", "malformed-block", "malformed-blob"],
)
def test_block_id_is_derived_from_blob_extractor_and_ordinal(make_contract, body, expected):
    assert make_contract({"t/x": EXTRACTED}).validate("t/x", body) == expected


@pytest.mark.parametrize(
    ("refs", "expected"),
    [
        ([{"blob": SOURCE}, {"kind": "later", "blob": SOURCE}], []),
        ([{"blob": SOURCE}, {"kind": "later"}], [RuleViolation("/blocks/0/refs/1/blob", Rule.BLOCK_ANCHOR)]),
        ([{"blob": SOURCE}, {"blob": OTHER_BLOB}], [RuleViolation("/blocks/0/refs/1/blob", Rule.BLOCK_ANCHOR)]),
        ([{"blob": SOURCE, "capture": "16fd2706-8baf-433b-82eb-8c7fada847da"}], [RuleViolation("/blocks/0/refs/0/capture", Rule.BLOCK_ANCHOR)]),
        ([{"blob": OTHER_BLOB, "page": 0}], [SchemaViolation("/blocks/0/refs/0/page", "minimum")]),
        ([{"blob": SOURCE, "page": 0, "capture": "16fd2706-8baf-433b-82eb-8c7fada847da"}], [SchemaViolation("/blocks/0/refs/0/page", "minimum")]),
    ],
    ids=["source-and-unknown-kind", "unknown-kind-without-blob", "other-blob", "capture", "malformed-ref", "malformed-ref-with-capture"],
)
def test_block_anchor_ties_every_ref_to_the_extracted_blob(make_contract, refs, expected):
    assert make_contract({"t/x": EXTRACTED}).validate("t/x", extracted(block(0, *refs))) == expected


def test_block_rules_check_a_blocks_own_schema_only_for_a_block_they_would_report(make_contract, monkeypatch):
    checked = []
    fits = rules._fits
    monkeypatch.setattr(rules, "_fits", lambda validator, value, schema: checked.append(value) or fits(validator, value, schema))
    contract = make_contract({"t/x": EXTRACTED})

    assert contract.validate("t/x", extracted(block(0), block(1, {"blob": SOURCE}, {"blob": SOURCE}))) == []
    assert checked == []
    contract.validate("t/x", extracted(block(1), block(1, {"blob": OTHER_BLOB})))
    assert len(checked) == 2


def test_block_anchor_leaves_refs_alone_when_the_blob_is_malformed(make_contract):
    body = extracted(block(0, {"blob": OTHER_BLOB}, id_="ab" * 32), blob="AB" * 32)
    assert make_contract({"t/x": EXTRACTED}).validate("t/x", body) == [SchemaViolation("/blob", "pattern")]


UNTYPED = {
    "type": "object",
    "properties": {"blob": {}, "extractor": {}, "blocks": {}},
    "x-block-id": True,
    "x-block-anchor": True,
}


@pytest.mark.parametrize(
    "body",
    [
        {"blob": SOURCE, "extractor": "text", "blocks": [block(0)]},
        {"blob": 7, "extractor": {"id": "text", "version": "1"}, "blocks": [block(0)]},
        {"blob": SOURCE, "extractor": {"id": "text", "version": "1"}, "blocks": {"0": block(0)}},
        {"blob": SOURCE, "extractor": {"id": "text", "version": "1"}, "blocks": ["x", {"id": 1, "refs": "x"}]},
        {"blob": SOURCE, "extractor": {"id": "text", "version": "1", "params": "plain"}, "blocks": [block(0, id_="ab" * 32)]},
    ],
    ids=["extractor-string", "blob-number", "blocks-object", "blocks-of-other-shapes", "params-string"],
)
def test_block_rules_stay_silent_on_shapes_their_schema_lets_through(make_contract, body):
    assert make_contract({"t/x": UNTYPED}).validate("t/x", body) == []


TRANSCRIBED = {
    "type": "object",
    "properties": {
        "blob": HEX64,
        "blocks": {
            "type": "array",
            "items": {
                "type": "object",
                "properties": {"id": HEX64, "refs": {"type": "array", "items": {"type": "object", "properties": {"start_ms": {"type": "integer", "minimum": 0}}}}},
            },
        },
    },
    "x-unique-block-id": True,
    "x-block-anchor": True,
}
"""A body without an extractor (#8: transcript, lecture_note): its block ids are only unique, and an anchored one's refs
name its blob."""


def generated(*ids, blob=SOURCE):
    return {"blob": blob, "blocks": [{"id": id_, "refs": [{"blob": SOURCE}]} for id_ in ids]}


@pytest.mark.parametrize(
    ("body", "expected"),
    [
        (generated("ab" * 32, "cd" * 32, "ef" * 32), []),
        (generated("ab" * 32, "cd" * 32, "ab" * 32), [RuleViolation("/blocks/2/id", Rule.UNIQUE_BLOCK_ID)]),
        (generated("ab" * 32, "ab" * 32, "ab" * 32),
         [RuleViolation("/blocks/1/id", Rule.UNIQUE_BLOCK_ID), RuleViolation("/blocks/2/id", Rule.UNIQUE_BLOCK_ID)]),
        (generated("AB" * 32, "AB" * 32), [SchemaViolation("/blocks/0/id", "pattern"), SchemaViolation("/blocks/1/id", "pattern")]),
        (generated("ab" * 32) | {"blocks": [{"id": "ab" * 32, "refs": []}, {"id": "ab" * 32, "refs": [{"blob": SOURCE, "start_ms": -1}]}]},
         [SchemaViolation("/blocks/1/refs/0/start_ms", "minimum")]),
    ],
    ids=["distinct", "repeated", "thrice", "malformed-ids", "malformed-block"],
)
def test_unique_block_id_refuses_a_repeated_id(make_contract, body, expected):
    assert make_contract({"t/x": TRANSCRIBED}).validate("t/x", body) == expected


def test_unique_block_id_needs_no_blob(make_contract):
    body = {"blocks": [{"id": "ab" * 32, "refs": []}, {"id": "ab" * 32, "refs": []}]}
    assert make_contract({"t/x": TRANSCRIBED}).validate("t/x", body) == [RuleViolation("/blocks/1/id", Rule.UNIQUE_BLOCK_ID)]


@pytest.mark.parametrize(
    ("refs", "expected"),
    [
        ([{"blob": SOURCE, "start_ms": 0}], []),
        ([{"blob": OTHER_BLOB, "start_ms": 0}], [RuleViolation("/blocks/0/refs/0/blob", Rule.BLOCK_ANCHOR)]),
        ([{"capture": "16fd2706-8baf-433b-82eb-8c7fada847da", "start_ms": 0}], [RuleViolation("/blocks/0/refs/0/blob", Rule.BLOCK_ANCHOR)]),
        ([{"blob": SOURCE, "capture": "16fd2706-8baf-433b-82eb-8c7fada847da"}], [RuleViolation("/blocks/0/refs/0/capture", Rule.BLOCK_ANCHOR)]),
    ],
    ids=["own-blob", "other-blob", "capture-only", "blob-and-capture"],
)
def test_block_anchor_ties_a_body_without_an_extractor_to_its_blob(make_contract, refs, expected):
    body = {"blob": SOURCE, "blocks": [{"id": "ab" * 32, "refs": refs}]}
    assert make_contract({"t/x": TRANSCRIBED}).validate("t/x", body) == expected


def test_block_anchor_judges_an_extraction_whatever_its_extractor(make_contract):
    body = extracted(block(0, {"blob": OTHER_BLOB}, id_="ab" * 32), extractor={"id": "text"})
    anchored = {key: value for key, value in EXTRACTED.items() if key != "x-block-id"}
    assert make_contract({"t/x": anchored}).validate("t/x", body) == [
        RuleViolation("/blocks/0/refs/0/blob", Rule.BLOCK_ANCHOR)
    ]


QUIZ = {
    "type": "object",
    "properties": {
        "choices": {"type": "array", "minItems": 2, "items": {"type": "string"}},
        "answer": {"type": "integer", "minimum": 0},
    },
    "x-choice-index": True,
}


@pytest.mark.parametrize(
    ("payload", "expected"),
    [
        ({"choices": ["a", "b"], "answer": 0}, []),
        ({"choices": ["a", "b", "c"], "answer": 2}, []),
        ({"choices": ["a", "b"], "answer": 2}, [RuleViolation("/answer", Rule.CHOICE_INDEX)]),
        ({"choices": ["a", "b"], "answer": 9}, [RuleViolation("/answer", Rule.CHOICE_INDEX)]),
        ({"choices": ["a", "b"], "answer": -1}, [SchemaViolation("/answer", "minimum")]),
        ({"choices": ["a"], "answer": 1}, [SchemaViolation("/choices", "minItems")]),
        ({"choices": ["a", 2], "answer": 2}, [SchemaViolation("/choices/1", "type")]),
        ({"choices": ["a", "b"], "answer": 1.5}, [SchemaViolation("/answer", "type")]),
        ({"choices": ["a", "b"]}, []),
        ({"answer": 4}, []),
        ({"choices": "ab", "answer": 4}, [SchemaViolation("/choices", "type")]),
    ],
    ids=["first", "last", "one-past", "far-past", "negative", "too-few-choices", "malformed-choice", "fractional",
         "no-answer", "no-choices", "choices-string"],
)
def test_choice_index_keeps_the_answer_among_the_choices(make_contract, payload, expected):
    assert make_contract({"t/q": QUIZ}).validate("t/q", payload) == expected
