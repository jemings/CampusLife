import json
import os
import subprocess
import sys
import threading

import pytest

from campuslife_hub import host, serve_settings
from campuslife_hub.cli import main
from campuslife_hub.lock import HubLock
from campuslife_hub.serve_settings import Refused, ServeOptions, SettingsUnusable

URL = "https://campus-laptop.tail0a1b2c.ts.net"


def kept_in(path):
    return json.loads(path.read_text(encoding="utf-8"))


def test_without_a_file_serve_runs_with_the_defaults(tmp_path):
    options = serve_settings.resolve(tmp_path / "serve.json", {})

    assert options == ServeOptions()
    assert (options.admin_port, options.sync_port, options.public_url, options.web_snapshots) == (8731, 8730, None, True)
    assert not (tmp_path / "serve.json").exists()


def test_what_is_changed_is_kept_and_a_flag_overrides_it_for_one_run_only(tmp_path):
    path = tmp_path / "serve.json"
    ffmpeg = tmp_path / "한글 폴더" / "ffmpeg.exe"

    serve_settings.change(path, given={"admin-port": 8800, "public-url": URL, "ffmpeg": ffmpeg, "web-snapshots": False})

    assert kept_in(path) == {"admin-port": 8800, "public-url": URL, "ffmpeg": str(ffmpeg), "web-snapshots": False}
    assert "한글 폴더" in path.read_text(encoding="utf-8")
    assert serve_settings.resolve(path, {}) == ServeOptions(admin_port=8800, public_url=URL, ffmpeg=ffmpeg, web_snapshots=False)
    assert serve_settings.resolve(path, {"admin-port": 8900, "web-snapshots": True}) == ServeOptions(admin_port=8900, public_url=URL, ffmpeg=ffmpeg)
    assert kept_in(path)["admin-port"] == 8800


def test_a_change_leaves_the_options_it_does_not_name(tmp_path):
    path = tmp_path / "serve.json"
    serve_settings.change(path, given={"admin-port": 8800, "trash-days": 14})

    serve_settings.change(path, given={"trash-days": 7}, unset=["backup-keep"])
    assert kept_in(path) == {"admin-port": 8800, "trash-days": 7}

    serve_settings.change(path, unset=["admin-port"])
    assert kept_in(path) == {"trash-days": 7}


def test_the_file_holds_only_what_differs_from_the_defaults(tmp_path):
    path = tmp_path / "serve.json"
    serve_settings.change(path, given={"admin-port": 8800, "web-snapshots": False})

    serve_settings.change(path, given={"admin-port": 8731, "web-snapshots": True, "backup-keep": 5})

    assert kept_in(path) == {}


def test_an_option_a_newer_version_wrote_is_kept_and_stops_nothing(tmp_path):
    path = tmp_path / "serve.json"
    path.write_text('{"admin-port": 8800, "from-later": {"a": [1, "둘"]}}', encoding="utf-8")

    assert serve_settings.resolve(path, {}) == ServeOptions(admin_port=8800)
    serve_settings.change(path, given={"sync-port": 8830}, unset=["admin-port"])

    assert kept_in(path) == {"sync-port": 8830, "from-later": {"a": [1, "둘"]}}


def test_a_file_notepad_saved_with_a_byte_order_mark_is_read(tmp_path):
    path = tmp_path / "serve.json"
    path.write_bytes(b"\xef\xbb\xbf" + b'{"admin-port": 8800}')

    assert serve_settings.resolve(path, {}).admin_port == 8800


@pytest.mark.parametrize(
    ("name", "value", "why"),
    [
        ("admin-port", 70000, "a port (0 to 65535)"), ("admin-port", "8800", "a whole number"), ("sync-port", True, "a whole number"),
        ("sync-port", 8730.5, "a whole number"), ("backup-keep", 0, "at least 1"), ("backup-warn-days", 10**12, "at least 1 and at most"),
        ("public-url", "http://campus-laptop.tail0a1b2c.ts.net", "not a hub_url"), ("public-url", URL + ":443", "names port 443"),
        ("public-url", None, "text"), ("dormant-after-days", 36501, "from 1 to 36500"), ("trash-days", 0, "from 1 to 3650"),
        ("libreoffice", "soffice.exe", "a whole path"), ("ffmpeg", ["ffmpeg"], "text"), ("web-snapshots", "no", "true or false"),
    ],
)
def test_a_value_the_flag_would_refuse_stops_serve_naming_the_file_the_option_and_the_way_out(tmp_path, name, value, why):
    path = tmp_path / "serve.json"
    path.write_text(json.dumps({name: value}), encoding="utf-8")

    with pytest.raises(SettingsUnusable) as refused:
        serve_settings.resolve(path, {})

    said = str(refused.value)
    assert str(path) in said and name in said and why in said
    assert f"campuslife-hub settings unset {name}" in said


@pytest.mark.parametrize("written", [b"", b"{", b"[]", b'"admin-port"', b"\xff\xfe{\x00}\x00", b"[" * 100_000], ids=["empty", "cut off", "a list", "text", "utf-16", "deep"])
def test_a_file_that_cannot_be_read_stops_serve_and_every_change_and_stays_as_it_is(tmp_path, written):
    path = tmp_path / "serve.json"
    path.write_bytes(written)

    for use in (lambda: serve_settings.resolve(path, {}), lambda: serve_settings.change(path, given={"admin-port": 8800})):
        with pytest.raises(SettingsUnusable, match="delete it") as refused:
            use()
        assert str(path) in str(refused.value)
    assert path.read_bytes() == written


def test_a_bad_value_is_set_again_or_unset_though_another_one_is_bad(tmp_path):
    path = tmp_path / "serve.json"
    path.write_text('{"admin-port": 70000, "trash-days": 0, "sync-port": -1}', encoding="utf-8")

    serve_settings.change(path, given={"admin-port": 8800}, unset=["trash-days"])

    assert kept_in(path) == {"admin-port": 8800, "sync-port": -1}
    kept = serve_settings.read(path)
    assert kept.values == {"admin-port": 8800}
    assert list(kept.refused) == ["sync-port"]


def test_a_change_to_a_value_the_flag_would_refuse_changes_nothing(tmp_path):
    path = tmp_path / "serve.json"
    serve_settings.change(path, given={"admin-port": 8800})

    with pytest.raises(Refused, match="0 to 65535"):
        serve_settings.change(path, given={"sync-port": 8830, "admin-port": 70000})

    assert kept_in(path) == {"admin-port": 8800}


def test_a_write_that_does_not_finish_leaves_the_old_file_and_nothing_else(tmp_path, monkeypatch):
    path = tmp_path / "serve.json"
    serve_settings.change(path, given={"admin-port": 8800})
    before = path.read_bytes()

    def fails(*args):
        raise OSError(28, "No space left on device")

    for step in ("fsync", "replace"):
        with monkeypatch.context() as patched:
            patched.setattr(os, step, fails)
            with pytest.raises(OSError):
                serve_settings.change(path, given={"admin-port": 8900})
        assert path.read_bytes() == before
        assert sorted(entry.name for entry in tmp_path.iterdir()) == ["serve.json", "serve.json.lock"]


A_CHANGE = """
import pathlib, sys
from campuslife_hub import serve_settings
path, name = pathlib.Path(sys.argv[1]), sys.argv[2]
while not path.with_name("go").exists(): pass
for value in range(1, 41): serve_settings.change(path, given={name: value})
"""


def test_changes_made_at_once_by_several_processes_are_all_kept(tmp_path):
    path = tmp_path / "serve.json"
    names = ["admin-port", "sync-port", "backup-keep"]
    writers = [subprocess.Popen([sys.executable, "-c", A_CHANGE, str(path), name], stderr=subprocess.PIPE, text=True) for name in names]
    (tmp_path / "go").touch()
    for writer in writers:
        _, said = writer.communicate(timeout=120)
        assert writer.returncode == 0, said

    assert serve_settings.read(path).values == dict.fromkeys(names, 40)


def test_changes_made_at_once_by_two_threads_are_both_kept(tmp_path):
    for number in range(50):
        path, together = tmp_path / f"{number}.json", threading.Barrier(2)

        def change(given, path=path, together=together):
            together.wait()
            serve_settings.change(path, given=given)

        threads = [threading.Thread(target=change, args=(given,)) for given in ({"admin-port": 8800}, {"trash-days": 14})]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()

        assert serve_settings.read(path).values == {"admin-port": 8800, "trash-days": 14}


def test_a_change_that_waits_too_long_for_another_fails_and_says_so(tmp_path, capsys, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    hub(root, "settings", "set", "--trash-days", "14")
    monkeypatch.setattr(serve_settings, "WRITE_WAIT_S", 0.2)
    capsys.readouterr()

    with HubLock.acquire(root / "serve.json.lock"):
        assert hub(root, "settings", "set", "--trash-days", "15") == 1

    assert "nothing was changed" in capsys.readouterr().err
    assert serve_settings.read(root / "serve.json").values == {"trash-days": 14}


def test_what_a_first_change_starts_from_gives_way_to_a_file_made_meanwhile(tmp_path):
    path = tmp_path / "serve.json"
    serve_settings.change(path, given={"trash-days": 14})

    serve_settings.change(path, first={"trash-days": 365, "admin-port": 8800})

    assert serve_settings.read(path).values == {"trash-days": 14}


def hub(root, *args):
    try:
        return main(["--root", str(root), *args])
    except SystemExit as exited:
        return exited.code


@pytest.fixture
def root(tmp_path):
    root = (tmp_path / "Campus Life").resolve()
    assert hub(root, "init") == 0
    return root


@pytest.fixture
def started(monkeypatch):
    """What serve would have run with: the host's config and the registry."""
    runs = []
    monkeypatch.setattr(host, "run_hub", lambda root, config, *, registry, sync_app: runs.append((config, registry)))
    monkeypatch.setattr(host, "run", lambda ran: None)
    return runs


def test_serve_runs_with_what_settings_kept_and_a_flag_wins_for_that_run(root, started):
    assert hub(root, "settings", "set", "--admin-port", "8800", "--public-url", URL, "--trash-days", "14", "--no-web-snapshots") == 0

    assert hub(root, "serve") == 0
    assert hub(root, "serve", "--admin-port", "8900", "--web-snapshots") == 0
    assert hub(root, "serve") == 0

    ports = [config.admin_port for config, _ in started]
    fetching = ["fetch.web_snapshot" in registry.job_types for _, registry in started]
    assert (ports, fetching) == ([8800, 8900, 8800], [False, True, False])
    config, _ = started[0]
    assert (config.sync_port, config.devices.public_url, config.trash_after.days) == (8730, URL, 14)


def test_settings_shows_every_option_and_what_is_the_default(root, capsys):
    hub(root, "settings", "set", "--admin-port", "8800", "--no-web-snapshots")
    assert "next start" in capsys.readouterr().out

    assert hub(root, "settings", "show") == 0
    shown = capsys.readouterr().out.splitlines()
    assert {"admin-port 8800", "sync-port 8730 (default)", "public-url - (default)", "web-snapshots off"} <= set(shown)

    assert hub(root, "settings", "unset", "admin-port", "web-snapshots") == 0
    assert "next start" in capsys.readouterr().out
    assert kept_in(root / "serve.json") == {}


@pytest.mark.parametrize(
    ("command", "code", "said"),
    [
        (["set", "--admin-port", "70000"], 2, "argument --admin-port: '70000' is not a port (0 to 65535)"),
        (["set", "--public-url", URL + "/"], 2, "is not a hub_url"), (["set"], 1, "none was"), (["unset", "admin_port"], 2, "admin-port"),
    ],
)
def test_settings_refuses_what_the_flags_refuse_and_writes_nothing(root, capsys, command, code, said):
    assert hub(root, "settings", *command) == code

    assert said in capsys.readouterr().err
    assert not (root / "serve.json").exists()


@pytest.mark.parametrize("command", [["set", "--trash-days", "14"], ["unset", "trash-days"], ["show"]])
def test_settings_writes_nothing_into_a_root_without_a_hub(tmp_path, capsys, command):
    empty = tmp_path / "Empty"
    empty.mkdir()

    assert hub(empty, "settings", *command) == 1

    assert "campuslife-hub init" in capsys.readouterr().err
    assert list(empty.iterdir()) == []


def test_a_settings_file_serve_cannot_use_stops_it_and_unset_is_the_way_out(root, started, capsys):
    (root / "serve.json").write_text('{"admin-port": "8800", "trash-days": 14, "later": 1}', encoding="utf-8")

    assert hub(root, "serve") == 1
    said = capsys.readouterr().err
    assert str(root / "serve.json") in said and "settings unset admin-port" in said
    assert started == []
    assert hub(root, "settings", "show") == 1
    shown = capsys.readouterr().out
    assert "admin-port cannot be used" in shown and "trash-days 14\n" in shown and "later is not known to this version" in shown

    assert hub(root, "settings", "unset", "admin-port") == 0
    assert hub(root, "serve") == 0
    assert kept_in(root / "serve.json") == {"trash-days": 14, "later": 1}


def test_the_settings_are_in_no_backup_generation_and_a_restore_says_so(root, tmp_path, capsys):
    hub(root, "settings", "set", "--public-url", URL)
    drive, restored = tmp_path / "drive", (tmp_path / "Restored").resolve()

    assert hub(root, "backup", "--to", str(drive)) == 0
    assert hub(restored, "restore", "--from", str(drive)) == 0

    assert [path for path in drive.rglob("*") if path.is_file() and URL.encode() in path.read_bytes()] == []
    assert not (restored / "serve.json").exists()
    assert f"campuslife-hub --root {restored} settings set" in capsys.readouterr().out
