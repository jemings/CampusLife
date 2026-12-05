"""Provider keys (#8 decision 16): one file per provider beside the database, sealed as the admin token is.

On Windows a file holds its key sealed with DPAPI for the user who runs the Hub (admin_token.seal); elsewhere, where
the Hub runs only under test, it holds the key itself and only its owner may read it. The files are not in the
database, so a backup, which copies the database and the Blobs only, never holds a key, and a restored Hub asks for
its keys again. A key is typed in through the CLI's stdin. No message here, nor any the gateway writes, holds a key:
the gateway registers each key it reads with the log redactor.
"""

from __future__ import annotations

import contextlib
import os
import re
from pathlib import Path

from ..admin_token import AdminTokenUnusable, refuse_shared, seal, unseal

PROVIDER = re.compile("[a-z0-9][a-z0-9_-]{0,31}")
KEY_CHARS = re.compile("[\x21-\x7e]{16,512}")
"""Printable ASCII without spaces: what the providers' keys are made of, and at least what the redactor can mask."""


class NotAKey(ValueError):
    """Text given as a key that cannot be one; the message does not repeat it."""


class KeyUnusable(Exception):
    """A key file that cannot be read back as a key; the message does not hold its contents."""


def usable_key(text: str) -> str:
    """text without the spaces and line end around it, refused unless it is 16 to 512 printable ASCII characters."""
    key = text.strip()
    if not KEY_CHARS.fullmatch(key):
        raise NotAKey("a provider key is 16 to 512 printable ASCII characters with no space in it; nothing was stored")
    return key


class KeyStore:
    def __init__(self, directory: Path) -> None:
        self.directory = Path(directory)

    def path(self, provider: str) -> Path:
        if not PROVIDER.fullmatch(provider):
            raise ValueError(f"a provider name is 1 to 32 of a-z, 0-9, _ and -, starting with a letter or digit: {provider!r}")
        return self.directory / f"{provider}.key"

    def store(self, provider: str, key: str) -> None:
        """Seal key into provider's file, whole or not at all, in place of any key it held."""
        sealed = seal(usable_key(key).encode("ascii"))
        path = self.path(provider)
        self.directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        staged = path.with_name(f"{path.name}.new")
        with contextlib.suppress(FileNotFoundError):
            staged.unlink()
        fd = os.open(staged, os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_BINARY", 0), 0o600)
        try:
            os.write(fd, sealed)
            os.fsync(fd)
        finally:
            os.close(fd)
        os.replace(staged, path)

    def read(self, provider: str) -> str | None:
        """provider's key, None when none is stored."""
        path = self.path(provider)
        try:
            refuse_shared(path)
            text = unseal(path.read_bytes()).decode("ascii")
        except FileNotFoundError:
            return None
        except AdminTokenUnusable:
            raise KeyUnusable(f"{path} may be read by others or is not sealed for this user; store {provider}'s key again") from None
        except UnicodeDecodeError:
            text = None
        if text is None or not KEY_CHARS.fullmatch(text):
            raise KeyUnusable(f"{path} holds no usable key; store {provider}'s key again")
        return text

    def remove(self, provider: str) -> bool:
        """Remove provider's key; whether there was one."""
        try:
            self.path(provider).unlink()
        except FileNotFoundError:
            return False
        return True
