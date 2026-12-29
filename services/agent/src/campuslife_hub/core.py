"""The Hub's core services over one data root, opened together and closed together.

The sync surface (#4) and the admin listener plug into a `Core`; they do not
open the database or the Blob store themselves.

`open_core` holds the data root's hub.lock for as long as the Core is open, so
it is the only way to the writer database and to migrations (E11).
`open_core_readonly` takes no lock and writes no data (see `ReadOnlyDatabase.open`).
"""

from __future__ import annotations

import asyncio
import logging
import shutil
from collections.abc import AsyncIterator, Iterable
from contextlib import asynccontextmanager, suppress
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path, PurePath

from . import jobs, migration_copy, purge
from .blobs import BlobStore
from .data_root import Allowed, DataRootVerdict, DevicePath, InsideSyncFolder, Layout, UncPath, check_data_root, detect_sync_roots
from .db import START_THE_HUB, Database, NotInitialized, ReadOnlyDatabase, StartupRefused
from .devices import DeviceId, ensure_hub_device
from .identity import HubIdentity, ensure_identity, read_identity
from .lock import HubLock
from .mutations import forget_old_results
from .page_views import PageViews
from .search.index import SearchIndex

SEARCH_HOOK = "search"
WORK_HOOK = "work"
PAGE_VIEWS_HOOK = "page_views"
MIGRATION_COPY_HOOK = "migration_copy"

log = logging.getLogger(__name__)


class UnsafeDataRoot(Exception):
    pass


@dataclass(frozen=True)
class Core:
    layout: Layout
    db: Database
    blobs: BlobStore
    identity: HubIdentity
    hub_device: DeviceId
    search: SearchIndex
    purge_hooks: purge.PurgeHooks
    page_views: PageViews


@dataclass(frozen=True)
class ReadOnlyCore:
    layout: Layout
    db: ReadOnlyDatabase
    identity: HubIdentity


def _forget_work(work: Path, target: purge.PurgeTarget) -> None:
    """A purge's hook: the work directories of the jobs on what it removed go, since what a job kept there between
    its attempts (the pieces a segment's job heard) was made of the purged bytes (U2). One that cannot go now (a file
    in use) does not keep the others; the hook then fails, and the next maintenance runs it again."""
    left = []
    for job_id in target.jobs:
        try:
            shutil.rmtree(work / job_id)
        except FileNotFoundError:
            continue
        except OSError as error:
            left.append(error)
    if left:
        raise ExceptionGroup(f"{len(left)} work directories are left for the next maintenance", left)


def _issue_identity_and_hub_device(tx) -> tuple[HubIdentity, DeviceId]:
    return ensure_identity(tx), ensure_hub_device(tx)


def accepted_root(root: PurePath, verdict: DataRootVerdict) -> PurePath:
    """The root a verdict allows, or the refusal it stands for."""
    match verdict:
        case Allowed(allowed):
            return allowed
        case UncPath(drive):
            raise StartupRefused([f"{root} is on the UNC share {drive}; choose a data root on a local drive letter"])
        case DevicePath(drive):
            raise StartupRefused([rf"{root} is on {drive}, a drive starting with \\; choose a data root on a local drive letter"])
        case InsideSyncFolder(sync_root):
            raise UnsafeDataRoot(f"{root} is inside the sync folder {sync_root}; choose a data root outside it")


def safe_data_root(root: Path, sync_roots: Iterable[Path] | None = None) -> Path:
    r"""The resolved root, refused on a `\\` drive or in a sync folder; sync_roots None detects them."""
    root = Path(root).resolve()
    known = detect_sync_roots() if sync_roots is None else [Path(path).resolve() for path in sync_roots]
    return Path(accepted_root(root, check_data_root(root, known)))


@asynccontextmanager
async def open_core(
    root: Path, *, create: bool, sync_roots: Iterable[Path] | None = None, purge_hooks: purge.PurgeHooks | None = None
) -> AsyncIterator[Core]:
    """Open the Hub at `root` under its hub.lock; with create, make it first. Making it twice changes nothing.

    Taking the lock removes the admin.port an earlier Hub left, so the CLI does not ask whatever holds that port
    while this Hub opens. Opening finishes the purges a stopped Hub left unfinished (E16), the search index's part among
    them: every Core's purge hooks, purge_hooks or new ones, forget the index (U2)."""
    layout = Layout(safe_data_root(root, sync_roots))
    if create:
        layout.root.mkdir(parents=True, exist_ok=True)
    elif not layout.database.is_file():
        raise NotInitialized(f"no Hub at {layout.root}; {START_THE_HUB}")
    with HubLock.acquire(layout.lock_file) as lock:
        with suppress(FileNotFoundError):
            layout.admin_port.unlink()
        db = await Database.open(layout, lock=lock, create=create)
        search = SearchIndex.open(layout)
        try:
            hooks = purge.PurgeHooks() if purge_hooks is None else purge_hooks
            hooks.register(SEARCH_HOOK, search.forget)
            hooks.register(WORK_HOOK, lambda target: _forget_work(layout.work, target))
            identity, hub_device = await db.write(_issue_identity_and_hub_device)
            blobs = BlobStore(db, blobs_dir=layout.blobs, staging_dir=layout.staging, uploads_dir=layout.uploads)
            page_views = PageViews(blobs, layout.work)
            hooks.register(PAGE_VIEWS_HOOK, lambda target: page_views.forget())
            hooks.register(MIGRATION_COPY_HOOK, lambda target: migration_copy.remove(layout.database))
            now = datetime.now(UTC)
            migration_copy.remove_outlived(layout.database, now)
            kept = blobs.discard_staging_leftovers() + await blobs.expire_sessions(now) + await blobs.collect_garbage(now)
            shutil.rmtree(layout.work, ignore_errors=True)
            await forget_old_results(db, now)
            recovered = await db.write(lambda tx: jobs.recover_after_restart(tx, now=now))
            if recovered.waiting or recovered.failed:
                log.warning("of the jobs running when the Hub last stopped, %d wait again and %d failed", len(recovered.waiting), len(recovered.failed))
            for finish in await purge.finish_unfinished(db, blobs, hooks):
                kept += finish.kept
                if finish.failed_hooks:
                    log.warning("purge %s is still unfinished: hooks %s failed", finish.journal_id, ", ".join(finish.failed_hooks))
                if finish.wal_kept:
                    log.warning("purge %s is still unfinished: %s", finish.journal_id, purge.WAL_KEPT_REASON)
            for leftover in kept:
                log.warning("left %s for a later clean-up: %s", leftover.path, leftover.reason)
            yield Core(layout, db, blobs, identity, hub_device, search, hooks, page_views)
        finally:
            await asyncio.to_thread(search.close)
            await db.close()


@asynccontextmanager
async def open_core_readonly(root: Path, *, sync_roots: Iterable[Path] | None = None) -> AsyncIterator[ReadOnlyCore]:
    """Read the Hub at `root` without its lock; refuses a database this code did not migrate."""
    layout = Layout(safe_data_root(root, sync_roots))
    db = await ReadOnlyDatabase.open(layout.database)
    try:
        yield ReadOnlyCore(layout, db, await db.read(read_identity))
    finally:
        await db.close()
