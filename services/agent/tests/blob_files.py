"""Blob files as the tests lose them."""

import os
import stat


def lose_file(blobs, sha256):
    """Remove a Blob's file and leave its row, as a disk or a person may. Blobs are read-only; Windows refuses to unlink one."""
    path = blobs.path_of(sha256)
    os.chmod(path, stat.S_IRUSR | stat.S_IWUSR)
    path.unlink()
