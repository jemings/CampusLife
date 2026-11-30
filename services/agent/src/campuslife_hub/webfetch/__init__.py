"""The address gate (#63): fetch the one page a link Capture names, and nothing the Hub must not reach.

The gate is the network backend httpcore connects through (decision 1): connect_tcp resolves the name once, judges
every address it got against the table (addresses), and connects to a judged address; httpcore sends SNI and checks
the certificate against the name. Every hop makes its own connection, so each redirect is resolved and judged again
and a name that answers another address the second time (DNS rebinding) meets the table again. No proxy is used
(httpcore reads no proxy variables), so nothing resolves a name the gate did not judge.

fetch sends GET with only User-Agent, Accept and Accept-Encoding: identity (and the Host header HTTP/1.1 needs):
no cookie, no credentials, no Referer. It follows up to max_redirects redirects, each Location under the URL rules
(urls), and streams a 200 answer of a listed type into one file under max_bytes. What it ends as is decision 9's
table: a rule, a type or an encoding it does not take is unsupported; a denied address, a body over the bound or
too many redirects is unsafe_input; a failed lookup, a failed connection, a broken response, a bound of time,
a 5xx, 408 or 429 is transient, for the runner to try again; any other status fails with its code.

Only this package imports httpcore, and the extractor child imports none of it.
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import socket
import ssl
from collections.abc import Awaitable, Callable, Iterable, Sequence
from dataclasses import asdict, dataclass
from importlib.metadata import version
from ipaddress import ip_address
from pathlib import Path

import httpcore

from ..jobs import OutcomeCode
from . import addresses, urls

MiB = 1 << 20
ALLOWED_TYPES = frozenset({"text/html", "application/xhtml+xml", "text/plain", "application/pdf"})
REDIRECTS = frozenset({301, 302, 303, 307, 308})
TRANSIENT_STATUSES = frozenset({408, 429})
"""With every 5xx: the server may answer later."""
HEADERS = (
    (b"User-Agent", f"CampusLife-Hub/{version('campuslife-hub')}".encode("ascii")),
    (b"Accept", b"text/html, application/xhtml+xml, text/plain;q=0.9, application/pdf;q=0.8"),
    (b"Accept-Encoding", b"identity"),
)
"""Nothing that tells who the user is. identity keeps a compressed body from growing past max_bytes unseen."""


@dataclass(frozen=True)
class FetchLimits:
    """Not measured (decision 10): room for a notice page or a PDF a school links to, to be checked on the Hub."""

    max_bytes: int = 32 * MiB
    connect_s: float = 10.0
    """Resolving the name and opening the connection."""
    read_s: float = 30.0
    """Between two reads of the answer."""
    total_s: float = 120.0
    """The whole fetch, every hop."""
    max_redirects: int = 20

    def hash8(self) -> str:
        """The L part of the fetch pipeline's version: another bound makes other jobs."""
        return hashlib.sha256(json.dumps(asdict(self), sort_keys=True).encode()).hexdigest()[:8]


FETCH_LIMITS = FetchLimits()


@dataclass(frozen=True)
class Fetched:
    path: Path
    final_url: str
    """In urls' canonical form."""
    media_type: str
    """Lowercased, without parameters: one of ALLOWED_TYPES."""


@dataclass(frozen=True)
class Refused:
    outcome: OutcomeCode | None
    reason: str
    transient: bool = False
    """The runner should try again later."""


class Denied(Exception):
    """The gate would not connect to an address the name resolved to."""


class _Unsupported(Exception):
    pass


class _Unsafe(Exception):
    pass


class _Transient(Exception):
    pass


type Resolve = Callable[[str, int], Awaitable[Sequence[str]]]
type Connect = Callable[[str, int, float | None], Awaitable[httpcore.AsyncNetworkStream]]


async def system_resolve(host: str, port: int) -> list[str]:
    infos = await asyncio.get_running_loop().getaddrinfo(host, port, type=socket.SOCK_STREAM)
    return [str(info[4][0]) for info in infos]


async def _connect(address: str, port: int, timeout: float | None) -> httpcore.AsyncNetworkStream:
    return await httpcore.AnyIOBackend().connect_tcp(address, port, timeout=timeout)


class Gate(httpcore.AsyncNetworkBackend):
    """httpcore's network backend for a fetch: resolve and connect are the system's unless a test hands others."""

    def __init__(self, resolve: Resolve = system_resolve, connect: Connect = _connect) -> None:
        self._resolve = resolve
        self._connect = connect

    async def _addresses(self, host: str, port: int, timeout: float | None) -> list[str]:
        try:
            return [str(ip_address(host))]
        except ValueError:
            async with asyncio.timeout(timeout):
                return list(await self._resolve(host, port))

    async def connect_tcp(
        self, host: str, port: int, timeout: float | None = None, local_address: str | None = None, socket_options: Iterable | None = None,
    ) -> httpcore.AsyncNetworkStream:
        found = await self._addresses(host.strip("[]"), port, timeout)
        if not found:
            raise OSError(f"{host} resolved to no address")
        denied = [address for address in found if not addresses.allowed(ip_address(address.partition("%")[0]))]
        if denied:
            raise Denied(f"{host} resolves to {', '.join(denied)}, which the Hub does not connect to")
        error: Exception | None = None
        for address in found:
            try:
                return await self._connect(address, port, timeout)
            except (httpcore.ConnectError, httpcore.ConnectTimeout, OSError) as failed:
                error = failed
        raise httpcore.ConnectError(f"no address of {host} took the connection: {error}")

    async def connect_unix_socket(self, path: str, timeout: float | None = None, socket_options: Iterable | None = None) -> httpcore.AsyncNetworkStream:
        raise Denied("a web snapshot connects over TCP only")

    async def sleep(self, seconds: float) -> None:
        await asyncio.sleep(seconds)


TLS = ssl.create_default_context()
"""The system's trust store (on Windows, its certificate store)."""


def _header(headers: Sequence[tuple[bytes, bytes]], name: bytes) -> str | None:
    values = [value for key, value in headers if key.lower() == name]
    return b", ".join(values).decode("latin-1").strip() if values else None


def _media_type(headers: Sequence[tuple[bytes, bytes]]) -> str:
    encoding = _header(headers, b"content-encoding")
    if encoding is not None and encoding.lower() not in ("", "identity"):
        raise _Unsupported(f"the page is sent with Content-Encoding {encoding}")
    declared = _header(headers, b"content-type")
    media_type = (declared or "").partition(";")[0].strip().lower()
    if media_type not in ALLOWED_TYPES:
        raise _Unsupported(f"the page is {declared or 'of no declared type'}, not one of {', '.join(sorted(ALLOWED_TYPES))}")
    return media_type


async def _save(response: httpcore.Response, dest: Path, max_bytes: int) -> None:
    declared = _header(response.headers, b"content-length")
    if declared is not None and declared.isdigit() and int(declared) > max_bytes:
        raise _Unsafe(f"the page declares {declared} bytes, more than {max_bytes}")
    size = 0
    with dest.open("wb") as handle:
        async for chunk in response.aiter_stream():
            size += len(chunk)
            if size > max_bytes:
                raise _Unsafe(f"the page holds more than {max_bytes} bytes")
            handle.write(chunk)


async def _hop(url: urls.Url, limits: FetchLimits, dest: Path, gate: Gate) -> urls.Url | Fetched | Refused:
    """One request on a connection of its own: the next URL for a redirect, the saved page, or the status it failed with."""
    timeouts = {"connect": limits.connect_s, "read": limits.read_s, "write": limits.read_s, "pool": limits.connect_s}
    target = httpcore.URL(scheme=url.scheme, host=f"[{url.host}]" if ":" in url.host else url.host, port=url.port, target=url.target)
    async with httpcore.AsyncConnectionPool(ssl_context=TLS, network_backend=gate, max_connections=1, retries=0) as pool:
        async with pool.stream("GET", target, headers=list(HEADERS), extensions={"timeout": timeouts, "sni_hostname": url.host}) as response:
            status = response.status
            location = _header(response.headers, b"location")
            if status in REDIRECTS and location is not None:
                try:
                    return urls.parse(location.encode("latin-1").decode("utf-8"), url)
                except UnicodeDecodeError:
                    raise _Unsupported("the redirect's Location is not UTF-8") from None
            if status >= 500 or status in TRANSIENT_STATUSES:
                raise _Transient(f"http {status}")
            if status != 200:
                return Refused(None, f"http {status}")
            media_type = _media_type(response.headers)
            await _save(response, dest, limits.max_bytes)
            return Fetched(dest, url.text, media_type)


async def _follow(url: str, limits: FetchLimits, dest: Path, gate: Gate) -> Fetched | Refused:
    at = urls.parse(url)
    for _ in range(limits.max_redirects + 1):
        went = await _hop(at, limits, dest, gate)
        if not isinstance(went, urls.Url):
            return went
        at = went
    raise _Unsafe(f"the page redirects more than {limits.max_redirects} times")


async def fetch(url: str, limits: FetchLimits, dest: Path, *, gate: Gate | None = None) -> Fetched | Refused:
    """The page at url saved in dest, or why not; dest may hold part of a body when it is refused."""
    try:
        async with asyncio.timeout(limits.total_s):
            return await _follow(url, limits, dest, gate or Gate())
    except (urls.BadUrl, _Unsupported) as error:
        return Refused(OutcomeCode.UNSUPPORTED, str(error))
    except (Denied, _Unsafe) as error:
        return Refused(OutcomeCode.UNSAFE_INPUT, str(error))
    except TimeoutError:
        return Refused(None, f"the fetch ran past a bound of time ({limits.connect_s}s to connect, {limits.read_s}s a read, {limits.total_s}s in all)", transient=True)
    except (_Transient, httpcore.TimeoutException, httpcore.NetworkError, httpcore.RemoteProtocolError, OSError) as error:
        return Refused(None, str(error) or type(error).__name__, transient=True)
