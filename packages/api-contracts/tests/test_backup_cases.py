"""The generator of backup_cases.py: a case is its seed and number alone, and the cases reach every answer (D54)."""

from collections import Counter

import backup_cases


def test_a_case_is_made_of_its_seed_and_number_alone():
    numbers = [*range(2, 40)]
    first = [backup_cases.case(5, number) for number in numbers]

    assert [backup_cases.case(5, number) for number in reversed(numbers)] == first[::-1]
    assert backup_cases.case(6, 7) != backup_cases.case(5, 7)


def test_every_answer_comes_often_enough_to_be_compared():
    answers = Counter(backup_cases.answer(backup_cases.case(backup_cases.SEED, number)) for number in range(2, 400))

    assert set(answers) == {"another_phone", "behind", "unreadable_head", "newer_format", "nothing", "takes away", "writes"}
    assert min(answers.values()) >= 5


def test_some_are_sent_in_more_than_one_request():
    assert all(len(backup_cases.case(backup_cases.SEED, number).get("bundles", [0, 0])) > 1 for number in (0, 1))


def test_what_is_read_is_made_of_its_seed_and_number_alone_and_reaches_every_answer():
    numbers = [*range(1_200)]
    cases = [backup_cases.read_case(5, number) for number in numbers]
    assert [backup_cases.read_case(5, number) for number in reversed(numbers[:40])] == cases[:40][::-1]

    answers = Counter(map(backup_cases.answer, cases))
    assert set(answers) == {"read", "no_backup", "newer_format", "broken_manifest", "broken_row", "too_large", "wrong_path", "newer_row", "not_whole"}
    assert answers["read"] >= 400
