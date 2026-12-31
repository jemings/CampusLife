"""The Hub, the reference of the device that owns the data (D50), over packages/api-contracts/backup/fixtures (D54).

What the files of a backup are, and what is refused, the contract's own tests hold (packages/api-contracts/tests/test_backup.py).
"""

import json

import backup_fixtures
import pytest
from owner_hub import Hub

ANSWERED = sorted(path.stem for path in (backup_fixtures.FIXTURES / "answered").glob("*.json"))


def read(name):
    return json.loads((backup_fixtures.FIXTURES / f"{name}.json").read_text(encoding="utf-8"))


@pytest.fixture(scope="module")
def hub(tmp_path_factory):
    return Hub(tmp_path_factory.mktemp("owner"))


@pytest.mark.parametrize("name", ANSWERED)
def test_an_owner_made_from_a_backup_answers_as_the_fixture_says(hub, name):
    asked = read(f"answered/{name}")
    store = read(asked["backup"])["store"]

    assert backup_fixtures.answered(hub, asked["about"], asked["backup"], store, asked["stored_blobs"], asked["batch"]) == asked


def test_the_files_are_what_the_generator_writes(hub):
    """A fixture changed by hand, one missing and one too many all show here: run `python tests/backup_fixtures.py`."""
    directory = backup_fixtures.FIXTURES
    on_disk = {path.relative_to(directory).as_posix(): path.read_bytes() for path in backup_fixtures.on_disk()}

    assert on_disk == {name: text.encode() for name, text in backup_fixtures.generated(hub)}
