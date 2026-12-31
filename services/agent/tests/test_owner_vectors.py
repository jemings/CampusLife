"""The Hub, the reference of the device that owns the data (D50), over packages/api-contracts/owner/vectors."""

import json
from collections import defaultdict

import owner_vectors
import pytest
from owner_hub import Hub

from campuslife_hub.outcomes import Reason

VECTORS = {path.relative_to(owner_vectors.VECTORS).as_posix(): path for path in owner_vectors.on_disk()}

ANSWERS = {
    ("capture.commit", None): {"applied", "duplicate", "retry", "not_attempted", "id_reuse", "link_target_missing", "not_canonical", "schema"},
    ("create", "item"): {"applied", "duplicate", "not_attempted", "id_reuse", "not_canonical", "schema"},
    ("create", "relation"): {"applied", "link_target_missing"},
    ("create", "tag"): {"applied", "id_reuse"},
    ("create", "recall"): {"applied", "id_reuse", "link_target_missing", "schema"},
    ("patch", "item"): {"applied", "duplicate", "not_attempted", "conflict", "deleted", "not_canonical", "schema"},
    ("patch", "attachment"): {"applied", "conflict", "deleted", "owner"},
    ("patch", "capture"): {"applied", "conflict"},
    ("patch", "tag"): {"applied", "conflict", "deleted"},
    ("patch", "relation"): {"owner"},
    ("delete", "item"): {"applied", "duplicate", "not_attempted"},
    ("delete", "relation"): {"applied"},
    ("delete", "tag"): {"applied"},
    ("delete", "attachment"): {"unsupported_entity"},
    ("delete", "capture"): {"unsupported_entity"},
    ("restore", "item"): {"applied", "duplicate", "not_attempted", "deleted"},
    ("restore", "tag"): {"unsupported_entity"},
    ("conflict.resolve", "item"): {"applied", "duplicate", "not_attempted", "conflict", "deleted", "not_canonical", "owner", "schema"},
    ("conflict.resolve", "attachment"): {"applied"},
    ("conflict.resolve", "tag"): {"schema"},
}
"""What the applier answers to an op on an entity, a rejection by its reason: every pair of op and answer the six ops have."""


def read(name):
    return json.loads(VECTORS[name].read_text(encoding="utf-8"))


@pytest.fixture(scope="module")
def hub(tmp_path_factory):
    return Hub(tmp_path_factory.mktemp("owner"))


@pytest.mark.parametrize("name", VECTORS)
def test_the_hub_answers_a_vector_from_the_file_alone(hub, name):
    vector = read(name)

    assert owner_vectors.answered(hub, name.split("/")[0], vector) == vector


def test_the_files_are_what_the_generator_writes(hub):
    """A vector changed by hand, one missing and one too many all show here: run `python tests/owner_vectors.py`."""
    assert {name: path.read_text(encoding="utf-8") for name, path in VECTORS.items()} == dict(owner_vectors.generated(hub))


def test_the_vectors_show_every_answer_of_the_six_ops():
    shown = defaultdict(set)
    for name in VECTORS:
        if name.startswith("apply/"):
            vector = read(name)
            for mutation, result in zip(vector["batch"], vector["results"], strict=True):
                shown[mutation["op"], mutation.get("entity")].add(result.get("reason", result["result"]))

    assert shown == ANSWERS
    assert set(Reason) <= set().union(*ANSWERS.values())
