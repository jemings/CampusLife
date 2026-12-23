"""Blob files as the tests lose them."""

import os
import stat


def lose_file(blobs, sha256):
    """Remove a Blob's file and leave its row, as a disk or a person may. Blobs are read-only; Windows refuses to unlink one."""
    path = blobs.path_of(sha256)
    os.chmod(path, stat.S_IRUSR | stat.S_IWUSR)
    path.unlink()


def once_stored(monkeypatch, blobs, does):
    """Run does with each Blob the store takes in, before whoever stored it goes on: between a job's store and its record."""
    store = blobs._store_and_register

    async def then(*sources, **options):
        stored = await store(*sources, **options)
        await does(stored.sha256)
        return stored

    monkeypatch.setattr(blobs, "_store_and_register", then)
