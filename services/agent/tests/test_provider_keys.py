"""Provider keys (#8 decision 16): sealed to the Windows user like the admin token, typed in through the CLI's stdin,
never in a backup, a log, the audit log or an exception message."""

import io
import os
import stat
import sys

import pytest
from fake_provider import KEY

from campuslife_hub import backup
from campuslife_hub.cli import main
from campuslife_hub.core import open_core
from campuslife_hub.data_root import Layout
from campuslife_hub.providers.keys import KeyStore, KeyUnusable, usable_key

OTHER_KEY = "other-provider-key-" + "1" * 24


def test_a_stored_key_reads_back_and_its_file_is_sealed_or_owner_only(tmp_path):
    keys = KeyStore(tmp_path / "provider-keys")

    keys.store("openai", KEY)

    assert keys.read("openai") == KEY
    held = keys.path("openai").read_bytes()
    if sys.platform == "win32":
        assert KEY.encode() not in held
    else:
        assert stat.S_IMODE(keys.path("openai").stat().st_mode) == 0o600


def test_a_provider_with_no_key_reads_none_and_a_removed_key_is_gone(tmp_path):
    keys = KeyStore(tmp_path / "provider-keys")
    keys.store("openai", KEY)

    assert keys.read("fake") is None
    assert keys.remove("openai") is True
    assert keys.read("openai") is None
    assert keys.remove("openai") is False


def test_storing_again_replaces_the_key(tmp_path):
    keys = KeyStore(tmp_path / "provider-keys")
    keys.store("openai", KEY)

    keys.store("openai", OTHER_KEY)

    assert keys.read("openai") == OTHER_KEY
    assert [path.name for path in keys.path("openai").parent.iterdir()] == ["openai.key"]


@pytest.mark.skipif(sys.platform == "win32", reason="DPAPI binds the key to the user; the mode is what guards it elsewhere")
def test_a_key_file_others_may_read_is_refused_without_its_contents(tmp_path):
    keys = KeyStore(tmp_path / "provider-keys")
    keys.store("openai", KEY)
    os.chmod(keys.path("openai"), 0o644)

    with pytest.raises(KeyUnusable) as refused:
        keys.read("openai")

    assert KEY not in str(refused.value)


def test_a_key_file_that_holds_no_key_is_refused_without_its_contents(tmp_path):
    keys = KeyStore(tmp_path / "provider-keys")
    keys.store("openai", KEY)
    keys.path("openai").write_bytes(b"\x00" + KEY.encode() + b" \n")

    with pytest.raises(KeyUnusable) as refused:
        keys.read("openai")

    assert KEY not in str(refused.value)


@pytest.mark.parametrize(
    "typed",
    [
        "short-key",
        KEY[:20] + " " + KEY[20:],
        KEY + "é",
        "",
        "x" * 513,
    ],
)
def test_text_that_is_no_key_is_refused_and_the_refusal_does_not_repeat_it(typed):
    with pytest.raises(ValueError) as refused:
        usable_key(typed)

    assert typed == "" or typed not in str(refused.value)


def test_the_line_end_a_terminal_or_a_pipe_adds_is_not_part_of_the_key():
    assert usable_key(f"  {KEY}\r\n") == KEY


@pytest.mark.parametrize("provider", ["../admin", "OpenAI", "", "a" * 33, "open ai"])
def test_a_provider_name_that_could_leave_the_key_directory_is_refused(tmp_path, provider):
    with pytest.raises(ValueError):
        KeyStore(tmp_path / "provider-keys").path(provider)


async def hub_root(tmp_path):
    root = tmp_path / "hub"
    async with open_core(root, create=True, sync_roots=[]):
        pass
    return root


async def test_the_cli_takes_the_key_from_stdin_and_never_prints_it(tmp_path, monkeypatch, capsys):
    root = await hub_root(tmp_path)
    monkeypatch.setattr(sys, "stdin", io.StringIO(KEY + "\n"))

    assert main(["--root", str(root), "provider-key", "set", "openai"]) == 0
    stored = KeyStore(Layout(root).provider_keys).read("openai")
    assert main(["--root", str(root), "provider-key", "remove", "openai"]) == 0

    said = capsys.readouterr()
    assert stored == KEY
    assert KEY not in said.out + said.err
    assert "openai" in said.out
    assert KeyStore(Layout(root).provider_keys).read("openai") is None


async def test_the_cli_refuses_text_that_is_no_key_without_repeating_it(tmp_path, monkeypatch, capsys):
    root = await hub_root(tmp_path)
    typed = KEY[:20] + " " + KEY[20:]
    monkeypatch.setattr(sys, "stdin", io.StringIO(typed))

    assert main(["--root", str(root), "provider-key", "set", "openai"]) == 1

    said = capsys.readouterr()
    assert typed not in said.out + said.err and KEY[:20] not in said.out + said.err
    assert KeyStore(Layout(root).provider_keys).read("openai") is None


def test_the_cli_stores_no_key_in_a_root_that_holds_no_hub(tmp_path, monkeypatch):
    monkeypatch.setattr(sys, "stdin", io.StringIO(KEY))

    assert main(["--root", str(tmp_path / "empty"), "provider-key", "set", "openai"]) == 1

    assert not (tmp_path / "empty").exists() or not any((tmp_path / "empty").iterdir())


async def test_a_backup_holds_no_byte_of_a_provider_key(tmp_path):
    """The key lives beside the database, not in it, and a backup copies the database and the Blobs only."""
    target = tmp_path / "drive"
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        KeyStore(core.layout.provider_keys).store("openai", KEY)
        await backup.back_up(core, target)

    written = [path for path in target.rglob("*") if path.is_file()]
    assert written and all(KEY.encode() not in path.read_bytes() for path in written)
