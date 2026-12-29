"""What serve runs with (#286 decision 4): serve.json in the data root holds each option of serve that differs from its
default, and this module is the only one that reads or writes it.

serve takes an option from its flag, else from the file, else the default; a flag is for that run and never changes the
file. The file is JSON, one object from the option's name (`admin-port`) to its value, and is written whole or not at all;
a change is read and written under a lock of its own (`serve.json.lock`), so none undoes another.
An option it holds that this version does not know was written by a newer one: it is kept and otherwise left alone. The
options belong to this PC (ports, paths, the tailnet's name for it), so no backup holds them; none is a secret.
"""

from __future__ import annotations

import argparse
import contextlib
import json
import os
import tempfile
import time
from collections.abc import Callable, Collection, Iterator, Mapping
from dataclasses import dataclass, field
from datetime import timedelta
from pathlib import Path

from . import devices
from .backup import DEFAULT_KEEP, DEFAULT_WARN_AFTER
from .devices import DEFAULT_DORMANT_AFTER, MAX_DORMANT_AFTER
from .files import fsync_directory, with_lock_retry
from .host import DEFAULT_ADMIN_PORT, DEFAULT_SYNC_PORT
from .lock import AlreadyRunning, HubLock
from .trash import DEFAULT_TRASH_AFTER, MAX_TRASH_AFTER

type Value = int | str | bool | Path


class Refused(ValueError):
    """Why a value is not one the option takes."""


class SettingsUnusable(Exception):
    """serve.json cannot be read, or holds a value its option does not take."""


@dataclass(frozen=True)
class ServeOptions:
    """Every option of serve; the values here are the defaults."""

    admin_port: int = DEFAULT_ADMIN_PORT
    sync_port: int = DEFAULT_SYNC_PORT
    backup_keep: int = DEFAULT_KEEP
    backup_warn_days: int = DEFAULT_WARN_AFTER.days
    public_url: str | None = None
    dormant_after_days: int = DEFAULT_DORMANT_AFTER.days
    trash_days: int = DEFAULT_TRASH_AFTER.days
    libreoffice: Path | None = None
    ffmpeg: Path | None = None
    web_snapshots: bool = True


def whole_number(text: str, low: int, high: int | None, said: str) -> int:
    try:
        value = int(text)
    except ValueError:
        value = None
    if value is None or value < low or (high is not None and value > high):
        raise Refused(f"{text!r} is not {said}")
    return value


def at_least_one(text: str) -> int:
    return whole_number(text, 1, None, "a whole number of at least 1")


def port(text: str) -> int:
    return whole_number(text, 0, 65535, "a port (0 to 65535)")


def _days_up_to(longest: timedelta) -> Callable[[str], int]:
    return lambda text: whole_number(text, 1, longest.days, f"a whole number from 1 to {longest.days}")


def hub_url(text: str) -> str:
    """serve --public-url and tailscale-check --public-url alike, so both mean the hub_url pairing hands out."""
    if not devices.is_hub_url(text):
        raise Refused(f"{text!r} is not a hub_url: https://<name>.<tailnet>.ts.net, lowercase, with no path or trailing /")
    if text.endswith(":443"):
        raise Refused(f"{text!r} names port 443; write it without :443, as the Hub hands out every hub_url")
    return text


def program(text: str) -> Path:
    """An absolute path, so that the logon task, which starts in the data root, names the same program."""
    return Path(text).absolute()


def _kept_number(kept: object, check: Callable[[str], Value]) -> Value:
    if type(kept) is not int:
        raise Refused(f"{kept!r} is not a whole number")
    return check(str(kept))


def _kept_text(kept: object, check: Callable[[str], Value]) -> Value:
    if not isinstance(kept, str):
        raise Refused(f"{kept!r} is not text")
    return check(kept)


def _kept_program(kept: object, check: Callable[[str], Value]) -> Value:
    if isinstance(kept, str) and not Path(kept).is_absolute():
        raise Refused(f"{kept!r} is not a whole path, from the drive on")
    return _kept_text(kept, check)


def _kept_switch(kept: object, check: object) -> Value:
    if not isinstance(kept, bool):
        raise Refused(f"{kept!r} is not true or false")
    return kept


@dataclass(frozen=True)
class Option:
    name: str
    """As its flag and the file write it."""
    said: str
    check: Callable[[str], Value] | None
    """The value the flag's text means, or Refused; None for a switch, whose flags are --name and --no-name."""
    kept: Callable[[object, Callable[[str], Value] | None], Value]
    metavar: str | None = None

    @property
    def field(self) -> str:
        return self.name.replace("-", "_")

    @property
    def default(self) -> Value | None:
        return getattr(ServeOptions(), self.field)

    def value(self, kept: object) -> Value:
        """The value the file's form of it means, or Refused, as the flag would refuse it."""
        return self.kept(kept, self.check)


def _to_keep(value: Value) -> object:
    return str(value) if isinstance(value, Path) else value


OPTIONS = {option.name: option for option in (
    Option("admin-port", f"port of the admin listener on 127.0.0.1 (default {DEFAULT_ADMIN_PORT})", port, _kept_number),
    Option("sync-port", f"port of the sync listener on 127.0.0.1, the one tailscale serve exposes (default {DEFAULT_SYNC_PORT})", port, _kept_number),
    Option("backup-keep", f"generations a backup keeps on the drive (default {DEFAULT_KEEP})", at_least_one, _kept_number),
    Option(
        "backup-warn-days", f"warn when the last backup is older than this many days (default {DEFAULT_WARN_AFTER.days})",
        lambda text: whole_number(text, 1, timedelta.max.days, f"a whole number of at least 1 and at most {timedelta.max.days}"), _kept_number,
    ),
    Option(
        "public-url", "the hub_url a pairing offer hands out, as tailscale-check prints it; without it no device can be added",
        hub_url, _kept_text, "URL",
    ),
    Option(
        "dormant-after-days",
        f"a device unseen for longer than this many days is dormant until approved (default {DEFAULT_DORMANT_AFTER.days})",
        _days_up_to(MAX_DORMANT_AFTER), _kept_number,
    ),
    Option(
        "trash-days",
        "an Item deleted this many days ago leaves the trash for good, unless a conflict on it waits to be resolved"
        f" (default {DEFAULT_TRASH_AFTER.days})",
        _days_up_to(MAX_TRASH_AFTER), _kept_number,
    ),
    Option(
        "libreoffice",
        "soffice of the LibreOffice that renders DOCX, PPTX, XLSX, DOC, PPT and XLS as PDF, in its program folder, and"
        " HWP and HWPX too when the H2Orestart extension is installed for all its users; without it these get no rendition",
        program, _kept_program, "PATH",
    ),
    Option(
        "ffmpeg", "the ffmpeg that decodes recording segments for transcription; without it recordings are not transcribed",
        program, _kept_program, "PATH",
    ),
    Option(
        "web-snapshots", "fetch the page a link Capture names, once, and keep it (default), or do not", None, _kept_switch,
    ),
)}


def flag[T](check: Callable[[str], T]) -> Callable[[str], T]:
    """check as an argparse type; argparse shows a person the words of an ArgumentTypeError only."""

    def of(text: str) -> T:
        try:
            return check(text)
        except Refused as error:
            raise argparse.ArgumentTypeError(str(error)) from None

    return of


def add_flags(parser: argparse.ArgumentParser) -> argparse.ArgumentParser:
    """serve's options, each None when it is not given."""
    for option in OPTIONS.values():
        if option.check is None:
            parser.add_argument(f"--{option.name}", action=argparse.BooleanOptionalAction, help=option.said)
        else:
            parser.add_argument(f"--{option.name}", metavar=option.metavar, type=flag(option.check), help=option.said)
    return parser


def given_flags(arguments: argparse.Namespace) -> dict[str, Value]:
    """The options of serve given, by name."""
    given = {option.name: getattr(arguments, option.field) for option in OPTIONS.values()}
    return {name: value for name, value in given.items() if value is not None}


def as_flags(options: Mapping[str, Value]) -> list[str]:
    """The flags that give these options."""
    flags = []
    for name, value in options.items():
        flags += [f"--{name}" if value else f"--no-{name}"] if isinstance(value, bool) else [f"--{name}", str(value)]
    return flags


@dataclass(frozen=True)
class Kept:
    """What serve.json holds, by option name."""

    values: Mapping[str, Value] = field(default_factory=dict)
    refused: Mapping[str, str] = field(default_factory=dict)
    """The options whose value the flag would refuse, and why."""
    unknown: Mapping[str, object] = field(default_factory=dict)


def _load(path: Path) -> dict[str, object]:
    try:
        held = json.loads(path.read_text(encoding="utf-8-sig"))
    except FileNotFoundError:
        return {}
    except (OSError, ValueError, RecursionError) as error:
        why = str(error) if isinstance(error, OSError) else f"{type(error).__name__}: {error}"
    else:
        if isinstance(held, dict):
            return held
        why = "it holds no JSON object"
    raise SettingsUnusable(
        f"the settings of serve in {path} cannot be read ({why}); mend the file, or delete it and set the options"
        " again with `campuslife-hub settings set`. Without the file the defaults hold; but `open`, `settings` and `autostart register`"
        " first take up what the tasks that serve this data root give serve, and stop while those differ (a task without options counts)"
        " or cannot be read"
    )


def _sorted_out(held: Mapping[str, object]) -> Kept:
    values, refused = {}, {}
    for name, option in OPTIONS.items():
        if name in held:
            try:
                values[name] = option.value(held[name])
            except Refused as error:
                refused[name] = str(error)
    return Kept(values, refused, {name: value for name, value in held.items() if name not in OPTIONS})


def read(path: Path) -> Kept:
    """What the file at path holds, nothing when there is none; SettingsUnusable when it cannot be read."""
    return _sorted_out(_load(path))


def resolve(path: Path, given: Mapping[str, Value]) -> ServeOptions:
    """What serve runs with: each option given, else what the file holds, else the default. SettingsUnusable, naming the
    option and the way out, when the file holds a value its flag would refuse."""
    kept = read(path)
    for name, why in kept.refused.items():
        raise SettingsUnusable(
            f"the settings of serve in {path} hold a value {name} does not take: {why}; set it again with"
            f" `campuslife-hub settings set`, or go back to its default with `campuslife-hub settings unset {name}`"
        )
    return ServeOptions(**{OPTIONS[name].field: value for name, value in {**kept.values, **given}.items()})


WRITE_WAIT_S = 10.0
"""How long a change waits for another to finish; one takes milliseconds, and a scanner may hold its file for a second."""


class SettingsBusy(Exception):
    pass


@contextlib.contextmanager
def _sole_writer(path: Path) -> Iterator[None]:
    deadline = time.monotonic() + WRITE_WAIT_S
    while True:
        try:
            held = HubLock.acquire(path.with_name(f"{path.name}.lock"))
            break
        except AlreadyRunning:
            if time.monotonic() >= deadline:
                raise SettingsBusy(
                    f"something else has been changing the settings of serve in {path} for {WRITE_WAIT_S:.0f} s; nothing was changed, so try again"
                ) from None
            time.sleep(0.02)
    with held:
        yield


def change(
    path: Path, *, given: Mapping[str, Value] | None = None, unset: Collection[str] = (), first: Mapping[str, Value] | None = None,
) -> Kept:
    """Keep the options given and forget those of unset, leaving the others; the file is there afterwards, also when it
    holds nothing. first is what a file that is not there yet starts from. Refused, changing nothing, for a value the flag
    would refuse; SettingsBusy when another change does not finish. A Hub that is serving takes the change at its next
    start."""
    with _sole_writer(path):
        starts_from = {} if path.exists() else first or {}
        held = _load(path)
        for name, value in starts_from.items():
            _put(held, name, value)
        for name in unset:
            held.pop(name, None)
        for name, value in (given or {}).items():
            _put(held, name, value)
        _write(path, held)
    return _sorted_out(held)


def _put(held: dict[str, object], name: str, value: Value) -> None:
    option, kept = OPTIONS[name], _to_keep(value)
    if option.value(kept) == option.default:
        held.pop(name, None)
    else:
        held[name] = kept


def _write(path: Path, held: Mapping[str, object]) -> None:
    written = (json.dumps(held, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    fd, staged = tempfile.mkstemp(prefix=f"{path.name}.", suffix=".new", dir=path.parent)
    try:
        with open(fd, "wb") as file:
            file.write(written)
            file.flush()
            os.fsync(file.fileno())
        with_lock_retry(lambda: os.replace(staged, path))
    except BaseException:
        os.unlink(staged)
        raise
    fsync_directory(path.parent)
