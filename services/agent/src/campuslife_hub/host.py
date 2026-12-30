"""The Hub process host (D16, E17): one process, one event loop, serving until it is told to stop.

`serve` runs over an open Core:
- the admin listener, the local UI and admin API, on 127.0.0.1:admin_port; it is never put
  behind tailscale serve, and its port is left in admin.port for the CLI;
- the sync listener, the app sync_app makes (campuslife_hub.sync), on 127.0.0.1:sync_port, the port
  tailscale serve puts on the tailnet; it keeps an idle connection for sync_keep_alive;
- the job runner, started again after runner_restart_delay when it ends with an error, each end
  logged and counted in the status;
- maintenance every maintenance_every: upload session expiry, Blob collection, forgetting
  old Mutation results, joining renditions apps brought back (renditions), making Devices unseen for longer than devices.dormant_after dormant, letting go
  of the Items in the trash for longer than trash_after and finishing unfinished purges, which opening
  the Core also does once. Making Devices dormant, letting go of the trash and the rest each fail on their own.
Stopping closes the listeners, stops the runner, ends the handlers left running and leaves behind
those that will not end. `run` then lets the process exit without waiting on them, nor on a
thread a cancelled handler started with asyncio.to_thread, which runs on to its end: the loop's
executor runs each such call on a daemon thread.
"""

from __future__ import annotations

import asyncio
import concurrent.futures
import contextlib
import logging
import os
import signal
import socket
import sys
import threading
from collections.abc import Callable, Coroutine, Iterator, Sequence
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path

import uvicorn
from fastapi import APIRouter
from starlette.types import ASGIApp

from . import admin_token, devices, migration_copy, overlays, page_matches, purge, renditions, trash
from .admin import Admin, create_app
from .admin_auth import AdminAuth
from .backup import BackupSettings
from .core import Core, open_core, safe_data_root
from .data_root import Layout
from .devices import DeviceSettings
from .job_runner import STOP_GRACE, JobContext, JobRegistry, JobRunner
from .mutations import forget_old_results
from .providers.gateway import ProviderGateway, adapters
from .providers.keys import KeyStore
from .redaction import RedactingFormatter, Redactor, file_handler
from .serve_settings import DEFAULT_ADMIN_PORT, DEFAULT_SYNC_PORT

log = logging.getLogger(__name__)

LOOPBACK = "127.0.0.1"
LOG_FILE = "hub.log"
LOGGED = "logged in logs/hub.log"
"""The note run_hub adds to the error it logged, so the CLI does not leave it in the log a second time."""
FILE_ONLY = "file_only"
"""A record run_hub keeps off the console: the CLI shows the same failure there in its own words."""
WORK_THREAD = "campuslife-hub-work"


@dataclass(frozen=True)
class HostConfig:
    admin_port: int = DEFAULT_ADMIN_PORT
    sync_port: int = DEFAULT_SYNC_PORT
    maintenance_every: timedelta = timedelta(hours=1)
    backup: BackupSettings = BackupSettings()
    runner_restart_delay: timedelta = timedelta(seconds=10)
    runner_idle_s: float = 5.0
    stop_grace: timedelta = STOP_GRACE
    """How long a cancelled handler, and then the open requests of a listener, are given to end."""
    sync_keep_alive: timedelta = timedelta(seconds=120)
    """How long the sync listener keeps an idle connection open. tailscale serve reuses its connections to the Hub, and
    one the Hub closed under it fails the request serve sends on it with a 502 (#4 decision 6)."""
    devices: DeviceSettings = DeviceSettings()
    search_every: timedelta = timedelta(seconds=2)
    """How long a change waits at most, past the indexing before it, to be found by search (#11 decision 3)."""
    trash_after: timedelta = trash.DEFAULT_TRASH_AFTER
    """How long an Item stays in the trash before maintenance lets it go for good (serve --trash-days, D24 decision 9)."""


@dataclass(frozen=True)
class Hosted:
    """What a listener plugged into the host works with: the sync app is made from it."""

    core: Core
    runner: JobRunner
    redactor: Redactor
    devices: DeviceSettings = DeviceSettings()


type SyncAppFactory = Callable[[Hosted], ASGIApp]


@dataclass(frozen=True)
class Serving:
    """Where the listeners took their sockets, once they listen."""

    admin: tuple[str, int]
    sync: tuple[str, int] | None


class PortTaken(Exception):
    pass


@dataclass
class RunnerRecord:
    """Each time the job runner ended with an error and was started again."""

    restarts: int = 0
    last_error: str | None = None

    def report(self) -> dict[str, object]:
        return {"runner": {"restarts": self.restarts, "last_error": self.last_error}}


class _Listener(uvicorn.Server):
    @contextlib.contextmanager
    def capture_signals(self):
        """The host owns the process's signals; see stop_on_signals."""
        yield


def _bind(port: int) -> socket.socket:
    listening = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        if sys.platform == "win32":
            listening.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        else:
            listening.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listening.bind((LOOPBACK, port))
    except OSError as error:
        listening.close()
        raise PortTaken(f"{LOOPBACK}:{port} cannot be listened on ({error}); choose another port") from None
    listening.setblocking(False)
    return listening


def _listener(app: ASGIApp, config: HostConfig, *, keep_alive: timedelta | None = None) -> _Listener:
    """A uvicorn server for app; keep_alive None keeps uvicorn's own idle timeout."""
    return _Listener(
        uvicorn.Config(
            app,
            **({} if keep_alive is None else {"timeout_keep_alive": keep_alive.total_seconds()}),
            http="h11",
            ws="none",
            lifespan="off",
            log_config=None,
            proxy_headers=False,
            server_header=False,
            timeout_graceful_shutdown=max(1, round(config.stop_grace.total_seconds())),
        )
    )


async def _stopped_within(stopping: asyncio.Event, wait: timedelta) -> bool:
    try:
        async with asyncio.timeout(wait.total_seconds()):
            await stopping.wait()
    except TimeoutError:
        return False
    return True


async def _keep_running(runner: JobRunner, stopping: asyncio.Event, record: RunnerRecord, config: HostConfig) -> None:
    while not stopping.is_set():
        try:
            await runner.run_forever(stopping, idle_s=config.runner_idle_s)
        except Exception as error:
            record.restarts += 1
            record.last_error = type(error).__name__
            log.exception("the job runner ended with %s; it starts again in %s", type(error).__name__, config.runner_restart_delay)
            await _stopped_within(stopping, config.runner_restart_delay)


async def _maintain(core: Core, stopping: asyncio.Event, config: HostConfig, clock: Callable[[], datetime]) -> None:
    every = config.maintenance_every
    while not await _stopped_within(stopping, every):
        now = clock()
        try:
            await devices.mark_dormant(core, now=now, dormant_after=config.devices.dormant_after)
        except Exception:
            log.exception("making unseen devices dormant failed; it runs again in %s", every)
        try:
            await trash.expire(core.db, now=now, trash_after=config.trash_after)
        except Exception:
            log.exception("letting go of the trash failed; it runs again in %s", every)
        try:
            await asyncio.to_thread(migration_copy.remove_outlived, core.layout.database, now)
        except Exception:
            log.exception("removing the copy kept before a migration failed; it runs again in %s", every)
        try:
            kept = await core.blobs.expire_sessions(now) + await core.blobs.collect_garbage(now)
            await forget_old_results(core.db, now)
            await renditions.plan_rejoins(core.db, core.blobs)
            await overlays.plan(core.db)
            await overlays.replace_lost(core.db, core.blobs)
            await page_matches.plan(core.db)
            for finish in await purge.finish_unfinished(core.db, core.blobs, core.purge_hooks):
                kept += finish.kept
                if finish.wal_kept:
                    log.warning("purge %s is still unfinished: %s", finish.journal_id, purge.WAL_KEPT_REASON)
        except Exception:
            log.exception("maintenance failed; it runs again in %s", every)
            continue
        for leftover in kept:
            log.warning("left %s for a later clean-up: %s", leftover.path, leftover.reason)


async def _index_for_search(core: Core, stopping: asyncio.Event, every: timedelta) -> None:
    while True:
        try:
            await core.search.catch_up(core.db, core.blobs, stop=stopping)
        except Exception:
            log.exception("indexing for search failed; it runs again in %s", every)
        if await _stopped_within(stopping, every):
            return


def _raise_if_any_ended(tasks: Sequence[asyncio.Task]) -> None:
    for task in tasks:
        if task.done():
            task.result()
            raise RuntimeError("a listener ended while the Hub was serving")


def _leave_port(path: Path, port: int) -> None:
    staged = path.with_name(f"{path.name}.new")
    staged.write_text(f"{port}\n", encoding="ascii")
    os.replace(staged, path)


async def serve(
    core: Core,
    registry: JobRegistry,
    stop: asyncio.Event,
    *,
    admin_token: str,
    redactor: Redactor,
    config: HostConfig = HostConfig(),
    sync_app: SyncAppFactory | None = None,
    admin_routers: Sequence[APIRouter] = (),
    clock: Callable[[], datetime] = lambda: datetime.now(UTC),
    listening: Callable[[Serving], None] = lambda serving: None,
) -> None:
    """Serve until stop is set; raises when a listener ends on its own, after stopping the rest."""
    gateway = ProviderGateway(core.db, providers=adapters(), keys=KeyStore(core.layout.provider_keys), redactor=redactor, clock=clock)
    runner = JobRunner(JobContext(core.db, core.blobs, registry, core.layout.work, gateway=gateway), clock=clock, stop_grace=config.stop_grace)
    record = RunnerRecord()
    stopping = asyncio.Event()
    admin = Admin(
        core, runner, AdminAuth(admin_token, redactor, clock=clock), redactor, status=record.report, stop=stop.set,
        backup_settings=config.backup, device_settings=config.devices, trash_after=config.trash_after, clock=clock, gateway=gateway,
    )
    sockets = [_bind(config.admin_port)]
    tasks: list[asyncio.Task] = []
    listeners: list[_Listener] = []
    try:
        admin.admin_port = admin_port = sockets[0].getsockname()[1]
        listeners = [_listener(create_app(admin, port=admin_port, routers=admin_routers), config)]
        if sync_app is not None:
            sockets.append(_bind(config.sync_port))
            admin.sync_port = sockets[1].getsockname()[1]
            listeners.append(_listener(sync_app(Hosted(core, runner, redactor, config.devices)), config, keep_alive=config.sync_keep_alive))
        tasks = [asyncio.create_task(listener.serve(sockets=[bound])) for listener, bound in zip(listeners, sockets, strict=True)]
        tasks += [
            asyncio.create_task(_keep_running(runner, stopping, record, config)),
            asyncio.create_task(_maintain(core, stopping, config, clock)),
            asyncio.create_task(_index_for_search(core, stopping, config.search_every)),
        ]
        while not all(listener.started for listener in listeners):
            _raise_if_any_ended(tasks)
            await asyncio.sleep(0.01)
        _leave_port(core.layout.admin_port, admin_port)
        listening(Serving(sockets[0].getsockname()[:2], sockets[1].getsockname()[:2] if sync_app is not None else None))
        log.info("serving the admin listener on http://%s:%d", LOOPBACK, admin_port)
        if sync_app is not None:
            log.info("serving the sync listener on http://%s:%d", LOOPBACK, sockets[1].getsockname()[1])
        stopped = asyncio.create_task(stop.wait())
        try:
            await asyncio.wait({stopped, *tasks}, return_when=asyncio.FIRST_COMPLETED)
        finally:
            stopped.cancel()
        if not stop.is_set():
            _raise_if_any_ended(tasks)
    finally:
        stopping.set()
        for listener in listeners:
            listener.should_exit = True
        if tasks:
            await asyncio.wait(tasks)
        for left in await runner.end_left_running():
            log.warning("the handler of job %s does not end; the Hub stops without it", left)
        if threads := _DaemonThreads.unfinished_calls():
            log.warning("%d threads a handler started still run; the Hub stops without them", threads)
        with contextlib.suppress(FileNotFoundError):
            core.layout.admin_port.unlink()
        for bound in sockets:
            bound.close()


@contextlib.contextmanager
def stop_on_signals(stop: asyncio.Event) -> Iterator[None]:
    """While inside, Ctrl+C, a terminate request and, on Windows, Ctrl+Break set stop."""
    loop = asyncio.get_running_loop()
    numbers = [number for name in ("SIGINT", "SIGTERM", "SIGBREAK") if (number := getattr(signal, name, None)) is not None]
    before = {number: signal.signal(number, lambda *_: loop.call_soon_threadsafe(stop.set)) for number in numbers}
    try:
        yield
    finally:
        for number, handler in before.items():
            signal.signal(number, handler)


def holds_hub(layout: Layout) -> bool:
    """Whether the data root holds a Hub, the one thing that lets its logs directory be made: a log would make a root
    init must create, or restore must find empty, hold something. A root that cannot be looked into holds none."""
    try:
        return layout.database.is_file()
    except OSError:
        return False


async def run_hub(root: Path, config: HostConfig = HostConfig(), *, registry: JobRegistry | None = None, sync_app: SyncAppFactory | None = None) -> None:
    """The Hub at root, serving until a signal stops it, with, if root holds a Hub, its log file in root/logs, where an error that ends it,
    starting or serving, is logged too: run from the logon task through pythonw, the Hub has no stderr."""
    layout = Layout(safe_data_root(root))
    redactor = Redactor()
    handlers = [file_handler(layout.logs / LOG_FILE, redactor)] if holds_hub(layout) else []
    logs_to_file = bool(handlers)
    if sys.stderr is not None:
        handlers.append(logging.StreamHandler())
        handlers[-1].setFormatter(RedactingFormatter(redactor, "%(levelname)s %(name)s: %(message)s"))
        handlers[-1].addFilter(lambda record: not getattr(record, FILE_ONLY, False))
    root_logger, level = logging.getLogger(), logging.getLogger().level
    for handler in handlers:
        root_logger.addHandler(handler)
    root_logger.setLevel(logging.INFO)
    try:
        async with open_core(layout.root, create=False) as core:
            token = admin_token.load_or_create(core.layout.admin_token)
            stop = asyncio.Event()
            with stop_on_signals(stop):
                await serve(core, registry or JobRegistry(), stop, admin_token=token, redactor=redactor, config=config, sync_app=sync_app)
    except Exception as error:
        log.error("the Hub ended: %s: %s", type(error).__name__, error, extra={FILE_ONLY: True})
        if logs_to_file:
            error.add_note(LOGGED)
        raise
    finally:
        root_logger.setLevel(level)
        for handler in handlers:
            root_logger.removeHandler(handler)
            handler.close()


class _DaemonThreads(concurrent.futures.ThreadPoolExecutor):
    """Each call on a daemon thread of its own, as the pool's threads are waited on at exit; a loop takes only a
    ThreadPoolExecutor as its default executor. A call is unfinished until its function returns."""

    _unfinished = 0
    _count_lock = threading.Lock()

    @classmethod
    def unfinished_calls(cls) -> int:
        with _DaemonThreads._count_lock:
            return _DaemonThreads._unfinished

    @classmethod
    def _count(cls, change: int) -> None:
        with _DaemonThreads._count_lock:
            _DaemonThreads._unfinished += change

    def submit(self, fn, /, *args, **kwargs):
        future: concurrent.futures.Future = concurrent.futures.Future()
        self._count(1)

        def work() -> None:
            if not future.set_running_or_notify_cancel():
                self._count(-1)
                return
            try:
                result = fn(*args, **kwargs)
            except BaseException as error:
                self._count(-1)
                future.set_exception(error)
            else:
                self._count(-1)
                future.set_result(result)

        try:
            threading.Thread(target=work, name=WORK_THREAD, daemon=True).start()
        except BaseException:
            self._count(-1)
            raise
        return future


def run[T](main: Coroutine[object, object, T]) -> T:
    """Run main on a new event loop and close it without waiting on tasks main left behind, such as a handler that
    will not end (asyncio.run would wait on them for ever), or on threads they started."""
    loop = asyncio.new_event_loop()
    loop.set_default_executor(_DaemonThreads())
    try:
        return loop.run_until_complete(main)
    finally:
        try:
            loop.run_until_complete(loop.shutdown_asyncgens())
        finally:
            loop.close()
