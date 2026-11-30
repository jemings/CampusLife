"""A web server on 127.0.0.1 for the fetch tests, and the fake resolver and connector that reach it under other names.

The address table denies 127.0.0.1, so a test names the server by a global address the fake resolver hands out
(PUBLIC, PUBLIC_V6), and the fake connector carries a connection to that address to the server instead. Nothing
leaves the machine.
"""

from __future__ import annotations

import asyncio
import socket
import ssl
from collections.abc import AsyncIterator, Callable, Sequence
from contextlib import asynccontextmanager
from dataclasses import dataclass, field

import httpcore

PUBLIC = "11.0.0.1"
PUBLIC_V6 = "2600::1"

type Route = Callable[[str], AsyncIterator[bytes]] | bytes
"""A whole answer, or what an async generator yields as it goes, each part written as it comes."""


def response(status: int = 200, body: bytes = b"", headers: Sequence[tuple[str, str]] = (("Content-Type", "text/html"),)) -> bytes:
    lines = [f"HTTP/1.1 {status} X", *(f"{name}: {value}" for name, value in headers), f"Content-Length: {len(body)}", "Connection: close", "", ""]
    return "\r\n".join(lines).encode("utf-8") + body


def redirect(location: str, status: int = 302) -> bytes:
    return response(status, headers=(("Location", location),))


@dataclass
class Request:
    target: str
    headers: list[tuple[str, str]]


@dataclass
class WebServer:
    routes: dict[str, Route]
    port: int = 0
    requests: list[Request] = field(default_factory=list)

    async def _serve(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            head = await reader.readuntil(b"\r\n\r\n")
            line, *fields = head.decode("latin-1").split("\r\n")[:-2]
            target = line.split(" ")[1]
            self.requests.append(Request(target, [(name.lower(), value.strip()) for name, _, value in (each.partition(":") for each in fields)]))
            route = self.routes.get(target.partition("?")[0], response(404, b"none", ()))
            if isinstance(route, bytes):
                writer.write(route)
            else:
                async for chunk in route(target):
                    writer.write(chunk)
                    await writer.drain()
            await writer.drain()
        except (ConnectionError, asyncio.IncompleteReadError):
            pass
        finally:
            writer.close()


@asynccontextmanager
async def web_server(routes: dict[str, Route], *, tls: ssl.SSLContext | None = None):
    """The server, speaking TLS under tls when given."""
    server = WebServer(routes)
    listening = await asyncio.start_server(server._serve, "127.0.0.1", 0, ssl=tls)
    server.port = listening.sockets[0].getsockname()[1]
    try:
        yield server
    finally:
        listening.close()
        await listening.wait_closed()


@dataclass
class Resolver:
    """Each name's answers, one list per lookup in turn (the last repeats); a name it does not know fails as DNS does."""

    answers: dict[str, list[list[str]]]
    asked: list[str] = field(default_factory=list)

    async def __call__(self, host: str, port: int) -> list[str]:
        self.asked.append(host)
        turns = self.answers.get(host)
        if not turns:
            raise socket.gaierror(socket.EAI_NONAME, "Name or service not known")
        return turns[min(self.asked.count(host), len(turns)) - 1]


@dataclass
class Connector:
    """Connects every address to the server, and remembers each address it was asked for."""

    server: WebServer | None = None
    connected: list[str] = field(default_factory=list)

    async def __call__(self, address: str, port: int, timeout: float | None) -> httpcore.AsyncNetworkStream:
        self.connected.append(address)
        if self.server is None:
            raise httpcore.ConnectError("connection refused")
        return await httpcore.AnyIOBackend().connect_tcp("127.0.0.1", self.server.port, timeout=timeout)
