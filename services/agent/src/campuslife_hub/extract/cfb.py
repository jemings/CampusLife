"""The one way into a Compound File Binary (OLE) container (the extractor issues' common decision): .doc, .xls,
.ppt, .hwp and the encrypted OOXML wrapper are opened here and nowhere else.

olefile 0.47 (BSD, pure Python) parses the container. What it raises on a damaged file (OSError, struct.error,
IndexError, its own OleFileError and the rest) ends the job as corrupt; MemoryError alone goes on, so the child exits
with EXIT_MEMORY and the input is taken for one that needs more memory than the limits allow. olefile takes a damaged
FAT as it finds it: it follows a chain that loops until the stream's declared size and stops at a sector out of range
with what it has read. So a stream is read whole only when its declared size keeps within the caller's bound
(unsafe_input past it) and within the file (corrupt past it: no stream holds more than the file, and a loop costs no
more than that), as must the root entry's, the mini stream olefile reads whole for a small stream; one that comes back
shorter than it declares is corrupt. What a looping chain repeats is the
format reader's to judge. Only this module imports olefile (tests/test_extract_boundary.py).
"""

from __future__ import annotations

from collections.abc import Iterator, Sequence
from contextlib import contextmanager
from pathlib import Path

import olefile

from .protocol import Refused, Status


@contextmanager
def _corrupt_on_error(doing: str) -> Iterator[None]:
    try:
        yield
    except (MemoryError, Refused):
        raise
    except Exception as error:
        raise Refused(Status.CORRUPT, f"the compound file is damaged ({doing}): {type(error).__name__}: {error}") from None


class Compound:
    def __init__(self, ole: olefile.OleFileIO, file_bytes: int):
        self._ole = ole
        self._file_bytes = file_bytes

    def root_entries(self) -> set[str]:
        """The names of the root storage's streams and storages."""
        return {path[0] for path in self.entries()}

    def entries(self) -> list[tuple[str, ...]]:
        """The path of every stream and storage under the root, storage names then its own."""
        with _corrupt_on_error("listing the entries"):
            return [tuple(path) for path in self._ole.listdir(streams=True, storages=True)]

    def read(self, path: Sequence[str], *, max_bytes: int) -> bytes:
        """The stream at path (storage names, then the stream's); unsafe_input when it declares more than max_bytes."""
        name = "/".join(path)
        with _corrupt_on_error(f"reading {name}"):
            size = self._ole.get_size(list(path))
            if size > max_bytes:
                raise Refused(Status.UNSAFE_INPUT, f"stream {name} declares {size} bytes, more than {max_bytes}")
            if size > self._file_bytes:
                raise Refused(Status.CORRUPT, f"stream {name} declares {size} bytes, more than the file's {self._file_bytes}")
            if self._ole.root.size > self._file_bytes:
                raise Refused(Status.CORRUPT, f"the root entry declares {self._ole.root.size} bytes, more than the file's {self._file_bytes}")
            with self._ole.openstream(list(path)) as stream:
                data = stream.read()
        if len(data) < size:
            raise Refused(Status.CORRUPT, f"stream {name} holds {len(data)} bytes, fewer bytes than the {size} it declares")
        return data


@contextmanager
def open_cfb(path: Path) -> Iterator[Compound]:
    with _corrupt_on_error("opening it"):
        file_bytes = path.stat().st_size
        ole = olefile.OleFileIO(str(path))
    try:
        yield Compound(ole, file_bytes)
    finally:
        ole.close()
