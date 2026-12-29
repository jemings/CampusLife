"""campuslife-hub: operate the Hub on one data root.

  init     create the data root, database and Hub identity (safe to repeat)
  serve    run the Hub: the sync listener tailscale serve exposes and the admin listener with the local UI,
           both on 127.0.0.1, the job runner, maintenance
  open     open the local UI in the browser through a one-time login link, starting the Hub first when none serves
  import   store files as Blobs and commit them as one Capture
  reprocess  read the files of one Capture, or of all, again with the extractors this Hub runs now
  backup   write a backup generation to a folder on a backup drive and keep the newest ones
  restore  restore a backup generation into an empty data root, under a new epoch, every device dormant
  fsck     recompute every Blob's hash and find missing, corrupt and orphan Blobs
  status   what the serving Hub reports about itself
  stop     ask the serving Hub to stop
  ls       list Captures and their Attachments
  settings  show, set and unset the options serve runs with when it is not given them (serve.json in the data root)
  autostart  start the Hub at logon through Windows Task Scheduler: xml prints the task, register adds or
             replaces it, unregister removes it
  tailscale-check  check that tailscale serve sends https on 443 to the sync listener only, and print the hub_url
  devices  list the paired devices
  revoke   revoke a lost device for good
  approve  let a dormant device sync again
  provider-key  set reads an AI provider's key from stdin (typed without echo at a terminal) and keeps it sealed
                for this Windows user beside the database, never in a backup; remove forgets it

While a Hub serves the data root it holds the data root's hub.lock, and init, import, reprocess, backup, devices,
revoke and approve go through its admin API (E11); otherwise they take the lock themselves. restore takes the lock of the
empty root it fills. status and stop need a serving Hub; open starts one. ls and fsck take no lock and write no data.
settings and provider-key take no lock: a Hub reads the settings when it starts and the key file at each call.
tailscale-check reads what the tailscale command reports and, unless given --public-url, the public_url of
the Hub serving the data root, if one does.
Every command refuses to run on a Microsoft Store Python (E21).
"""

from __future__ import annotations

import argparse
import asyncio
import contextlib
import getpass
import io
import logging
import os
import re
import sqlite3
import sys
import uuid
import webbrowser
from collections.abc import Callable
from dataclasses import asdict
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import NamedTuple

from . import admin_client, autostart, backup, devices, ffmpeg_tool, fsck, host, hub_process, ingest, office_tool, opening, pipelines, serve_settings, sync_devices, tailscale_check
from .admin_client import AdminRefused, HubDidNotAnswer, HubNotServing, HubStillRuns, NotTheHub
from .admin_token import AdminTokenUnusable
from .autostart import AutostartFailed, LogonTask
from .backup import BackupRefused, BackupSettings, RestoreRefused
from .core import UnsafeDataRoot, open_core, open_core_readonly, safe_data_root
from .data_root import Layout, default_data_root
from .db import NotInitialized, SchemaMismatch, StartupRefused
from .devices import DeviceSettings, HubDeviceRefused, RevokedDevice, UnknownDevice
from .host import DEFAULT_ADMIN_PORT, DEFAULT_SYNC_PORT, HostConfig, PortTaken
from .ingest import NoSuchCapture
from .listing import list_captures
from .local_import import UnimportableFile, import_files
from .lock import AlreadyRunning
from .migration_copy import MigrationCopyFailed
from .migrations import DatabaseTooNew
from .opening import HubDidNotStart, NoBrowser
from .providers.keys import KeyStore, KeyUnusable, NotAKey
from .redaction import Redactor, file_handler
from .serve_settings import Refused, SettingsUnusable
from .tailscale_check import TailscaleUnavailable

ROOT_ENV = "CAMPUSLIFE_ROOT"
EXPECTED_FAILURES = (
    AlreadyRunning, NotInitialized, SchemaMismatch, UnsafeDataRoot, StartupRefused, DatabaseTooNew, UnimportableFile,
    HubNotServing, NotTheHub, AdminRefused, HubDidNotAnswer, HubStillRuns, AdminTokenUnusable, PortTaken, BackupRefused, RestoreRefused,
    AutostartFailed, TailscaleUnavailable, UnknownDevice, HubDeviceRefused, RevokedDevice, NoSuchCapture, NotAKey, KeyUnusable,
    SettingsUnusable, MigrationCopyFailed, HubDidNotStart, NoBrowser,
    OSError, UnicodeError, sqlite3.Error,
)


class CommandFailed(Exception):
    pass


def _checked[T](check: Callable[[str], T]) -> Callable[[str], T]:
    """check as an argparse type; argparse shows a person the words of an ArgumentTypeError only."""

    def of(text: str) -> T:
        try:
            return check(text)
        except Refused as error:
            raise argparse.ArgumentTypeError(str(error)) from None

    return of


def _whole_id(text: str, said: str) -> str:
    try:
        canonical = str(uuid.UUID(text))
    except ValueError:
        canonical = None
    if canonical != text:
        raise argparse.ArgumentTypeError(f"{text!r} is not a {said}")
    return text


def _device_id(text: str) -> str:
    return _whole_id(text, "device id: give the whole id `campuslife-hub devices` lists")


def _capture_id(text: str) -> str:
    return _whole_id(text, "Capture id: give the whole id `campuslife-hub ls` lists")


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="campuslife-hub", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--root", type=Path, help=f"data root (default: ${ROOT_ENV}, else the platform default)")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("init", help="create the data root and database")
    serving = _serve_options(commands.add_parser("serve", help="run the Hub until Ctrl+C, a terminate request or `stop`"))
    serving.add_argument(opening.SAY_WHY_TO, type=Path, dest="say_why_to", help=argparse.SUPPRESS)
    opened = commands.add_parser("open", help="open the local UI, starting the Hub when none serves")
    opened.add_argument("--no-browser", action="store_true", help="only print the one-time login link; the Hub is started all the same")
    importing = commands.add_parser("import", help="import files as one Capture")
    importing.add_argument("files", nargs="+", type=Path)
    importing.add_argument("--link", action="append", default=[], metavar="item:<id>", help="course or lecture session Item to link")
    importing.add_argument("--policy", choices=["blocked", "local_only", "cloud_allowed"], help="cloud_policy for every file")
    reprocessing = commands.add_parser("reprocess", help="read the files of a Capture, or of all, again; the originals stay as they are")
    which = reprocessing.add_mutually_exclusive_group(required=True)
    which.add_argument("--capture", type=_capture_id, metavar="ID", help="the Capture's id, as `ls` lists it")
    which.add_argument("--all", action="store_true", help="every Capture")
    backing_up = commands.add_parser("backup", help="write a backup generation to a folder on a backup drive")
    backing_up.add_argument("--to", type=Path, required=True, dest="target", metavar="FOLDER", help="the folder on the backup drive")
    backing_up.add_argument("--keep", type=_checked(serve_settings.at_least_one), help="generations to keep (default: the serving Hub's setting; with no Hub serving, every one)")
    restoring = commands.add_parser("restore", help="restore a backup generation into the empty data root --root names")
    restoring.add_argument("--from", type=Path, required=True, dest="source", metavar="FOLDER", help="the folder on the backup drive")
    restoring.add_argument("--generation", help="the generation to restore (default: the newest finished one)")
    commands.add_parser("fsck", help="check the Blob store against the database")
    commands.add_parser("status", help="what the serving Hub reports")
    stopping = commands.add_parser("stop", help="ask the serving Hub to stop")
    stopping.add_argument(
        "--wait", action="store_true",
        help=f"return once the Hub and what it started have ended, or fail after {admin_client.STOP_WAIT_S:.0f} s; done at once when none serves",
    )
    commands.add_parser("ls", help="list Captures")
    starting = commands.add_parser("autostart", help="start the Hub at logon through Windows Task Scheduler")
    actions = starting.add_subparsers(dest="action", required=True)
    showing = actions.add_parser("xml", help="print the task register adds")
    showing.add_argument("--out", type=Path, metavar="FILE", help="write it to FILE in the UTF-16 Task Scheduler reads, instead of printing it")
    registering = actions.add_parser("register", help="add the task for this user, or replace it, keeping the options of serve given")
    _serve_options(_task_name(registering))
    _task_name(actions.add_parser("unregister", help="remove the task"))
    keeping = commands.add_parser("settings", help="the options serve runs with when it is not given them, kept in the data root")
    setting_actions = keeping.add_subparsers(dest="action", required=True)
    setting_actions.add_parser("show", help="every option, and whether it is the default")
    _serve_options(setting_actions.add_parser("set", help="keep the options given; a running Hub takes them at its next start"))
    forgetting = setting_actions.add_parser("unset", help="go back to the default of each option named")
    forgetting.add_argument("options", nargs="+", choices=list(serve_settings.OPTIONS), metavar="OPTION", help="its name, as admin-port")
    commands.add_parser("devices", help="list the paired devices")
    revoking = commands.add_parser("revoke", help="revoke a device for good: its next request is refused and its uploads end")
    revoking.add_argument("device", type=_device_id, metavar="ID", help="the device's id, as `devices` lists it")
    approving = commands.add_parser("approve", help="let a dormant device sync again with the token it holds; never a lost one")
    approving.add_argument("device", type=_device_id, metavar="ID", help="the device's id, as `devices` lists it")
    keying = commands.add_parser("provider-key", help="keep or forget an AI provider's key")
    key_actions = keying.add_subparsers(dest="action", required=True)
    for action, said in (("set", "read the key from stdin and keep it sealed"), ("remove", "forget the key")):
        key_actions.add_parser(action, help=said).add_argument("provider", metavar="PROVIDER", help="the provider's name, as openai")
    checking = commands.add_parser("tailscale-check", help="check what tailscale serve exposes and print the hub_url")
    checking.add_argument("--sync-port", type=_checked(serve_settings.port), default=DEFAULT_SYNC_PORT, help=f"the sync listener's port (default {DEFAULT_SYNC_PORT})")
    checking.add_argument("--admin-port", type=_checked(serve_settings.port), default=DEFAULT_ADMIN_PORT, help=f"the admin listener's port (default {DEFAULT_ADMIN_PORT})")
    checking.add_argument(
        "--public-url", metavar="URL", type=_checked(serve_settings.hub_url),
        help="the hub_url to compare with the tailnet's name for this machine (default: the one the serving Hub hands out)",
    )
    return parser


def _serve_options(parser: argparse.ArgumentParser) -> argparse.ArgumentParser:
    """serve's options, each None when it is not given."""
    for option in serve_settings.OPTIONS.values():
        if option.check is None:
            parser.add_argument(f"--{option.name}", action=argparse.BooleanOptionalAction, help=option.said)
        else:
            parser.add_argument(f"--{option.name}", metavar=option.metavar, type=_checked(option.check), help=option.said)
    return parser


def _given(arguments: argparse.Namespace) -> dict[str, serve_settings.Value]:
    """The options of serve given, by name."""
    given = {option.name: getattr(arguments, option.field) for option in serve_settings.OPTIONS.values()}
    return {name: value for name, value in given.items() if value is not None}


def _task_name(parser: argparse.ArgumentParser) -> argparse.ArgumentParser:
    parser.add_argument("--name", default=autostart.TASK_NAME, help=f"the task's name in Task Scheduler (default {autostart.TASK_NAME!r})")
    return parser


def _layout(root: Path) -> Layout:
    return Layout(safe_data_root(root))


def _through_the_holder(root: Path, held: AlreadyRunning, method: str, path: str, body: object = None) -> dict:
    """Ask the Hub that holds the lock; a holder that serves no admin listener refuses as the lock does."""
    try:
        return admin_client.call(_layout(root), method, path, body)
    except HubNotServing:
        raise held from None


async def _init(root: Path) -> None:
    try:
        async with open_core(root, create=True) as core:
            hub_id, data_root = core.identity.hub_id, core.layout.root
    except AlreadyRunning as held:
        status = _through_the_holder(root, held, "GET", "/api/status")
        hub_id, data_root = status["hub_id"], status["data_root"]
    print(f"hub_id {hub_id}")
    print(f"data root {data_root}")


async def _import(root: Path, files: list[Path], links: list[str], policy: str | None) -> None:
    try:
        async with open_core(root, create=False) as core:
            imported = await import_files(core, files, links=links, cloud_policy=policy)
        capture_id, result = imported.capture_id, imported.result
    except AlreadyRunning as held:
        body = {"paths": [os.path.abspath(path) for path in files], "links": links, "cloud_policy": policy}
        answer = _through_the_holder(root, held, "POST", "/api/import", body)
        capture_id, result = answer["capture_id"], answer["result"]
    if result["result"] != "applied":
        raise CommandFailed(f"import {result['result']}: {result.get('reason') or result}")
    print(f"capture {capture_id}")


async def _reprocess(root: Path, capture: str | None) -> None:
    """With no Hub serving, the jobs are queued and run when it next serves."""
    try:
        async with open_core(root, create=False) as core:
            done = await core.db.write(lambda tx: ingest.reprocess(tx, None if capture is None else [capture]))
        nonce, captures, later = done.nonce, list(done.captures), True
    except AlreadyRunning as held:
        answer = _through_the_holder(root, held, "POST", "/api/reprocess", {"all": True} if capture is None else {"capture_id": capture})
        nonce, captures, later = answer["nonce"], answer["captures"], False
    print(f"reprocess {nonce}")
    print(f"captures {len(captures)}")
    if later:
        print("no Hub serves this data root: the jobs run when `campuslife-hub serve` next runs")


async def _backup(root: Path, target: Path, keep: int | None) -> None:
    """With no Hub serving, only --keep says how many generations to keep: the Hub that last served may have been given
    another number for its run than serve.json holds, so without --keep no generation is removed."""
    try:
        async with open_core(root, create=False) as core:
            made = await backup.back_up(core, target, keep=keep)
        report = {"generation": made.name, "target": str(made.target), "blobs": made.blobs, "copied": made.copied,
                  "missing": list(made.missing), "pruned": list(made.pruned)}
        skipped_prune = keep is None
    except AlreadyRunning as held:
        body = {"target": os.path.abspath(target), **({"keep": keep} if keep else {})}
        report = _through_the_holder(root, held, "POST", "/api/backup", body)
        skipped_prune = False
    print(f"generation {report['generation']}")
    print(f"target {report['target']}")
    print(f"blobs {report['blobs']} copied {report['copied']}")
    for name in report["pruned"]:
        print(f"removed generation {name}")
    if skipped_prune:
        print("prune skipped: no Hub serves this data root to say how many generations to keep; pass --keep N to keep only the newest N")
    if report["missing"]:
        raise CommandFailed(f"{len(report['missing'])} Blobs were missing from the Hub and are not in the backup; run `campuslife-hub fsck`")


def _shell_word(text: str) -> str:
    """text as one word of a command a person pastes into PowerShell, cmd or a POSIX shell."""
    return f'"{text}"' if re.search(r"[\s&|<>^%!();,'`$#]", text) else text


async def _restore(root: Path, source: Path, generation: str | None) -> None:
    restored = await backup.restore(source, root, generation=generation)
    print(f"restored generation {restored.generation}, taken {restored.taken_at}, into {restored.root}")
    print(f"epoch {restored.epoch}")
    command = f"campuslife-hub --root {_shell_word(str(restored.root))}"
    print(
        "The options serve ran with (ports, public_url, LibreOffice and ffmpeg paths and the others) are not in a backup:"
        f" set them again with `{command} settings set`."
    )
    if restored.devices:
        print(f"Every device must be approved again with `{command} approve <id>` before it syncs.")
        print(f"Do not approve a device that was lost; revoke it with `{command} revoke <id>`.")
    print(f"Purges made after {restored.taken_at} are undone: purge those files again.")
    if restored.beyond_resend:
        days = backup.RESEND_WINDOW.days
        print(
            f"warning: the generation is more than {days} days old. Devices send again only what they sent in the last {days} days,"
            f" so edits made after {restored.taken_at} and sent before then cannot be given back."
            " Serve the restored Hub and approve the devices you have in hand right away: what a device kept may age past"
            " that while it waits."
        )
    for device in restored.devices:
        print(f"device {device.id} {device.platform} {device.name} paired {device.paired_at} dormant")


DORMANT_HINT = (
    "dormant devices sync again once approved with `campuslife-hub approve <id>`: approve only a device you have in hand, "
    "and revoke a lost one with `campuslife-hub revoke <id>`"
)


async def _devices(root: Path) -> None:
    try:
        async with open_core(root, create=False) as core:
            listed = [asdict(device) for device in await core.db.read(devices.client_devices)]
    except AlreadyRunning as held:
        listed = _through_the_holder(root, held, "GET", "/api/devices")["devices"]
    if not listed:
        print("no devices yet")
    for device in listed:
        print(
            f"{device['id']}  {device['platform']:<7}  {device['state']:<8}  paired {device['created_at']}  "
            f"seen {device['last_seen_at'] or '-'}  {device['device_name']}"
        )
    if any(device["state"] == "dormant" for device in listed):
        print(DORMANT_HINT)


async def _change_device(root: Path, action: str, device: str) -> tuple[bool, dict | None]:
    """Whether revoke or approve changed device, done by the serving Hub or, with none, here under the lock, and the
    device as it was before."""
    change = {"revoke": devices.revoke, "approve": devices.approve}[action]
    try:
        async with open_core(root, create=False) as core:
            before = await core.db.read(lambda snap: devices.device(snap, device))
            return await change(core, device, now=datetime.now(UTC)), None if before is None else asdict(before)
    except AlreadyRunning as held:
        listed = _through_the_holder(root, held, "GET", "/api/devices")["devices"]
        changed = _through_the_holder(root, held, "POST", f"/api/devices/{device}/{action}")["changed"]
        return changed, next((known for known in listed if known["id"] == device), None)


async def _revoke(root: Path, device: str) -> None:
    changed, _ = await _change_device(root, "revoke", device)
    if changed:
        print(f"revoked {device}: its next request is refused and its unfinished uploads end")
    else:
        print(f"{device} was revoked already")


async def _approve(root: Path, device: str) -> None:
    changed, before = await _change_device(root, "approve", device)
    if not changed:
        print(f"{device} is active already")
        return
    seen = (
        f" ({before['platform']} {before['device_name']}, last seen {before['last_seen_at'] or 'never'}, "
        f"last refused {before['last_rejected_at'] or 'never'})"
        if before is not None
        else ""
    )
    print(f"approved {device}{seen}: it syncs again with the token it holds")


async def _fsck(root: Path) -> None:
    async with open_core_readonly(root) as core:
        found = await fsck.check(core)
    for finding in found:
        print(f"{finding.kind}  {finding.subject}  {finding.detail}")
    if found:
        raise CommandFailed(f"{len(found)} findings")
    print("no findings")


def _open(root: Path, browser: bool) -> None:
    url = opening.login_url(_layout(root))
    print(url)
    if browser and webbrowser.open(url) is False and sys.stderr is None:
        raise opening.NoBrowser("no browser could be started")


def _status(root: Path) -> None:
    layout = _layout(root)
    status = admin_client.call(layout, "GET", "/api/status")
    print(f"hub_id {status['hub_id']}")
    print(f"data root {status['data_root']}")
    print(f"admin http://{admin_client.admin_address(layout)}")
    print("jobs " + " ".join(f"{state}={count}" for state, count in status["jobs"].items()))
    print(f"runner restarts {status['runner']['restarts']} last error {status['runner']['last_error'] or '-'}")
    last = status["backup"]["last"]
    said = "backup never" if last is None else f"backup last {last['finished_at']} {last['target']}"
    print(said + (" (overdue)" if status["backup"]["overdue"] else ""))
    print(f"public_url {status['devices']['public_url'] or '- (no device can be added)'}")
    for name, tool in status["tools"].items():
        print(f"tool {name} {'ready' if tool['ready'] else 'not ready'}: {tool['said']}")


def _stop(root: Path, wait: bool) -> None:
    layout = _layout(root)
    if wait:
        print("stopped" if admin_client.stop_and_wait(layout) else "no Hub is serving")
        return
    admin_client.call(layout, "POST", "/api/stop")
    print("stopping")


async def _ls(root: Path) -> None:
    async with open_core_readonly(root) as core:
        captures = await core.db.read(list_captures)
    for capture in captures:
        print(f"{capture.created_at}  {capture.id}  {capture.origin_type}")
        for attachment in capture.attachments:
            print(f"    {attachment.blob_sha256[:12]}  {attachment.cloud_policy:<13}  {attachment.original_filename or '-'}")


class _Compared(NamedTuple):
    public_url: str | None
    said: str
    unset: bool = False
    failure: str | None = None


def _public_url_to_compare(root: Path, given: str | None) -> _Compared:
    """The public_url to compare and what it is: one given wins; otherwise the one the Hub serving root hands out, so
    the check sees what devices are given. Failing to ask that Hub leaves nothing to compare, never the exposure check."""
    if given is not None:
        return _Compared(given, "given")
    try:
        layout = _layout(root)
        status = admin_client.call(layout, "GET", "/api/status")
    except HubNotServing:
        return _Compared(None, f"no Hub serves {layout.root}; give --public-url to compare one")
    except EXPECTED_FAILURES as error:
        return _Compared(None, "not compared", failure=f"could not ask the running Hub: {error}")
    served = status["devices"]["public_url"]
    if served is None:
        return _Compared(None, f"the Hub serving {layout.root} was started without --public-url", unset=True)
    return _Compared(served, "the serving Hub's")


def _tailscale_check(arguments: argparse.Namespace, root: Path) -> None:
    compared = _public_url_to_compare(root, arguments.public_url)
    verdict = tailscale_check.check(
        tailscale_check.tailscale, sync_port=arguments.sync_port, admin_port=arguments.admin_port, public_url=compared.public_url,
    )
    print(f"hub_url {verdict.hub_url or '-'}")
    print(f"public_url {compared.public_url or '-'} ({compared.said})")
    for warning in verdict.warnings:
        print(f"warning: {warning}")
    if compared.failure is not None:
        print(f"warning: {compared.failure}")
    if compared.unset:
        print(f"warning: no device can be added until serve is given --public-url {verdict.hub_url or '<the hub_url>'}; `campuslife-hub settings set` keeps it")
    for problem in verdict.problems:
        print(f"problem: {problem}")
    if not verdict.ok:
        raise CommandFailed(f"tailscale serve is not set up as the Hub needs: {len(verdict.problems)} problem(s) above")
    print(f"ok: https on 443 goes to http://127.0.0.1:{arguments.sync_port} only")


def _typed_key() -> str:
    """The key from stdin: typed without echo at a terminal, else read whole, as from a pipe."""
    if sys.stdin is not None and sys.stdin.isatty():
        return getpass.getpass("key: ")
    if sys.stdin is None:
        raise CommandFailed("provider-key set reads the key from stdin, and there is none")
    return sys.stdin.read()


def _provider_key(root: Path, action: str, provider: str) -> None:
    layout = _layout(root)
    if not host.holds_hub(layout):
        raise CommandFailed(f"{layout.root} holds no Hub; run init first")
    keys = KeyStore(layout.provider_keys)
    try:
        keys.path(provider)
    except ValueError as error:
        raise CommandFailed(str(error)) from None
    if action == "set":
        keys.store(provider, _typed_key())
        print(f"stored the key for {provider}")
    elif keys.remove(provider):
        print(f"removed the key for {provider}")
    else:
        print(f"no key was stored for {provider}")


def _hub_layout(root: Path) -> Layout:
    """The layout of a root that holds a Hub; NotInitialized for any other, which nothing is written to."""
    layout = _layout(root)
    if not layout.database.is_file():
        raise NotInitialized(f"no Hub at {layout.root}; run `campuslife-hub init` first")
    return layout


def _logon_task(layout: Layout) -> LogonTask:
    return LogonTask(str(autostart.launcher()), autostart.serving(layout.root), str(layout.root), autostart.this_user())


class _Registered(NamedTuple):
    root: Path | None
    options: dict[str, serve_settings.Value]


def _registered(name: str) -> _Registered | None:
    """What the task of that name serves and the options it gives serve, read by the parser serve has; None without one."""
    arguments = autostart.registered_arguments(name)
    if arguments is None:
        return None
    said = io.StringIO()
    try:
        with contextlib.redirect_stderr(said), contextlib.redirect_stdout(said):
            parsed = _parser().parse_args(arguments)
    except SystemExit:
        why = said.getvalue().strip().rpartition("\n")[2]
        raise AutostartFailed(f"serve does not take its arguments: {why}") from None
    if parsed.command != "serve":
        raise AutostartFailed(f"it runs {parsed.command}, not serve")
    return _Registered(parsed.root, _given(parsed))


def _options_unread(name: str, why: AutostartFailed) -> AutostartFailed:
    flags = ", ".join(f"--{option.name}" if option.check else f"--no-{option.name}" for option in serve_settings.OPTIONS.values())
    return AutostartFailed(
        f"the task {name!r} is there, but the options it gives serve could not be read ({why}). Look them up in Task Scheduler, on the"
        f" task's Actions tab after `serve`, and give each one to `campuslife-hub autostart register` ({flags}); if there is"
        " none, run `campuslife-hub autostart unregister` first"
    )


def _register(layout: Layout, name: str, given: dict[str, serve_settings.Value]) -> None:
    """The options are kept before the task that no longer holds them replaces the old one, so none is lost between."""
    autostart.require_windows()
    task = _logon_task(layout)
    autostart.require_launcher(task)
    held = None
    if not layout.serve_settings.exists():
        try:
            held = _registered(name)
        except AutostartFailed as why:
            if not given:
                raise _options_unread(name, why) from None
            print(f"the options of the task registered before could not be read ({why}); only those given are kept")
    if held is not None and held.options:
        print(f"kept from the task registered before: {' '.join(held.options)}")
    serve_settings.change(layout.serve_settings, given={**(held.options if held else {}), **given})
    autostart.register(task, name)
    print(f"registered {name!r}: {task.launcher} {' '.join(task.arguments)} at logon of {task.user}")


def _autostart(root: Path, arguments: argparse.Namespace) -> None:
    match arguments.action:
        case "xml" if arguments.out is not None:
            autostart.write_task(arguments.out, _logon_task(_hub_layout(root)))
            print(f"wrote {arguments.out}")
        case "xml":
            print(autostart.task_xml(_logon_task(_hub_layout(root)), declared=False), end="")
        case "register":
            _register(_hub_layout(root), arguments.name, _given(arguments))
        case "unregister":
            autostart.unregister(arguments.name)
            print(f"unregistered {arguments.name!r}")


def _shown(value: serve_settings.Value | None) -> str:
    if isinstance(value, bool):
        return "on" if value else "off"
    return "-" if value is None else str(value)


def _show_settings(layout: Layout) -> None:
    kept = serve_settings.read(layout.serve_settings)
    for name, option in serve_settings.OPTIONS.items():
        if name in kept.refused:
            print(f"{name} cannot be used: {kept.refused[name]}")
        else:
            print(f"{name} {_shown(kept.values.get(name, option.default))}{'' if name in kept.values else ' (default)'}")
    for name in kept.unknown:
        print(f"{name} is not known to this version; it is left as it is")
    if kept.refused:
        raise CommandFailed(f"serve does not start until these are set again or unset: {' '.join(kept.refused)}")


def _change_settings(layout: Layout, given: dict[str, serve_settings.Value], unset: list[str]) -> None:
    """The first change also keeps what the task an older version registered for this root gives serve: once the file is
    there, `autostart register` no longer reads that task."""
    held = None
    if not layout.serve_settings.exists():
        try:
            held = _registered(autostart.TASK_NAME)
        except AutostartFailed as why:
            raise _options_unread(autostart.TASK_NAME, why) from None
        if held is not None and (held.root is None or held.root.resolve() != layout.root):
            held = None
    before = {name: value for name, value in (held.options if held else {}).items() if name not in unset}
    serve_settings.change(layout.serve_settings, given={**before, **given}, unset=unset)
    print("kept; a running Hub takes it at its next start")
    if held is not None and held.options:
        print(
            f"the task {autostart.TASK_NAME!r} still gives serve options of its own ({' '.join(held.options)}), and they come first:"
            " run `campuslife-hub autostart register` once, which leaves them to these settings"
        )


def _settings(root: Path, arguments: argparse.Namespace) -> None:
    layout = _hub_layout(root)
    match arguments.action:
        case "show":
            _show_settings(layout)
        case "set":
            given = _given(arguments)
            if not given:
                raise CommandFailed("settings set keeps the options given to it, and none was; see `campuslife-hub settings set --help`")
            _change_settings(layout, given, [])
        case "unset":
            _change_settings(layout, {}, arguments.options)


def _join_as_hub(root: Path) -> None:
    layout = _layout(root)
    if host.holds_hub(layout):
        try:
            hub_process.join(layout.root)
        except OSError as error:
            logging.getLogger(__name__).warning("`stop --wait` will not see this Hub's process, only its lock: %s", error)


def _run(arguments: argparse.Namespace, root: Path) -> None:
    match arguments.command:
        case "init":
            asyncio.run(_init(root))
        case "serve":
            _join_as_hub(root)
            options = serve_settings.resolve(_layout(root).serve_settings, _given(arguments))
            config = HostConfig(
                admin_port=options.admin_port, sync_port=options.sync_port,
                backup=BackupSettings(keep=options.backup_keep, warn_after=timedelta(days=options.backup_warn_days)),
                devices=DeviceSettings(public_url=options.public_url, dormant_after=timedelta(days=options.dormant_after_days)),
                trash_after=timedelta(days=options.trash_days),
            )
            office = asyncio.run(office_tool.probe_installed(options.libreoffice))
            ffmpeg = asyncio.run(ffmpeg_tool.probe_installed(options.ffmpeg))
            registry = pipelines.default_registry(web_snapshots=options.web_snapshots, office=office, ffmpeg=ffmpeg)
            host.run(host.run_hub(root, config, registry=registry, sync_app=sync_devices.sync_app))
        case "open":
            _open(root, not arguments.no_browser)
        case "import":
            asyncio.run(_import(root, arguments.files, arguments.link, arguments.policy))
        case "reprocess":
            asyncio.run(_reprocess(root, arguments.capture))
        case "backup":
            asyncio.run(_backup(root, arguments.target, arguments.keep))
        case "restore":
            asyncio.run(_restore(root, arguments.source, arguments.generation))
        case "fsck":
            asyncio.run(_fsck(root))
        case "status":
            _status(root)
        case "stop":
            _stop(root, arguments.wait)
        case "ls":
            asyncio.run(_ls(root))
        case "autostart":
            _autostart(root, arguments)
        case "settings":
            _settings(root, arguments)
        case "tailscale-check":
            _tailscale_check(arguments, root)
        case "devices":
            asyncio.run(_devices(root))
        case "revoke":
            asyncio.run(_revoke(root, arguments.device))
        case "approve":
            asyncio.run(_approve(root, arguments.device))
        case "provider-key":
            _provider_key(root, arguments.action, arguments.provider)


def _leave_in_the_log(root: Path, said: str) -> None:
    """Without stderr, as under pythonw, the data root's log is where the reason a command failed can still be read.
    Only a root that holds a Hub gets one: a log would make a root init must create, or restore must find empty, hold
    something. A root without a Hub, or a log that cannot be written, leaves the reason nowhere."""
    layout = Layout(root)
    if not host.holds_hub(layout):
        return
    try:
        handler = file_handler(layout.logs / host.LOG_FILE, Redactor())
    except OSError:
        return
    try:
        handler.handle(logging.LogRecord(__name__, logging.ERROR, __file__, 0, said, None, None))
    finally:
        handler.close()


def _say_failure(arguments: argparse.Namespace, root: Path, error: Exception) -> None:
    """Where who ran the command can read why it failed: the terminal; for a Hub open started, the file open gave it; for
    open without a terminal, a window. Without a terminal the log has it too, once."""
    said = f"campuslife-hub: {error}"
    log = Layout(root).logs / host.LOG_FILE if host.holds_hub(Layout(root)) else None
    started_by_open = getattr(arguments, "say_why_to", None)
    if started_by_open is not None:
        opening.leave_why(started_by_open, error)
    elif sys.stderr is not None:
        print(said, file=sys.stderr)
        if arguments.command == "open" and log is not None:
            print(f"campuslife-hub: the Hub's log is {log}", file=sys.stderr)
        return
    if host.LOGGED not in getattr(error, "__notes__", ()):
        _leave_in_the_log(root, said)
    if arguments.command == "open":
        opening.show(opening.window_text(error, log))


def main(argv: list[str] | None = None) -> int:
    arguments = _parser().parse_args(argv)
    root = arguments.root or Path(os.environ.get(ROOT_ENV) or default_data_root())
    try:
        autostart.refuse_store_python()
        _run(arguments, root)
    except (*EXPECTED_FAILURES, CommandFailed) as error:
        _say_failure(arguments, root, error)
        return 1
    except Exception as error:
        if getattr(arguments, "say_why_to", None) is not None or (arguments.command == "open" and sys.stderr is None):
            _say_failure(arguments, root, error)
        raise
    return 0


if __name__ == "__main__":
    sys.exit(main())
