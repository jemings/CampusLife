"""campuslife-hub tailscale-check (#4 decision 9): does `tailscale serve` expose the sync listener, and nothing else?

Read-only. It reads `tailscale serve status --json` (tailscale's ServeConfig) and `tailscale status --json` and judges:

- https on 443 is terminated by serve and goes, path / only, to http://127.0.0.1:<sync port>, under the name this machine has
  now: serve finds a site by the name a client asks for, so one left under an earlier name serves nobody;
- no site, path or TCP forward on any port, of this machine or of a Tailscale Service it hosts, reaches the admin
  port, which is never exposed (D5); what else a Service offers is not judged;
- Funnel is off, so only the tailnet reaches the Hub;
- the tailnet is running and this machine has a MagicDNS name, whose https URL is the hub_url pairing hands out.

The hub_url pairing uses comes from `serve --public-url` (#19 decision 4); one given here that differs from the
MagicDNS name is a warning. A serve session run in the foreground is judged like the background config. The JSON
shapes are read from tailscale's source, not from a tailnet; #39 confirms them on real devices. An answer of another shape
is refused where it is read.
"""

from __future__ import annotations

import asyncio
import ipaddress
import json
import socket
from collections.abc import Callable, Iterator, Mapping, Sequence
from dataclasses import dataclass
from urllib.parse import urlsplit

from . import tailscale_tool
from .tailscale_tool import OddAnswer, TailscaleUnavailable

type Run = Callable[[Sequence[str]], str]

SERVE_STATUS = ("serve", "status", "--json")
STATUS = ("status", "--json", "--peers=false")
"""Without the peers, which a tailnet may have thousands of; the flag is older than `serve --bg`."""
DEFAULT_PORTS = {"http": 80, "https": 443, "https+insecure": 443}


@dataclass(frozen=True)
class Verdict:
    problems: tuple[str, ...]
    warnings: tuple[str, ...]
    hub_url: str | None

    @property
    def ok(self) -> bool:
        return not self.problems


@dataclass(frozen=True)
class Entry:
    """One thing serve does: what arrives at port, under site and path for a web handler, goes to target."""

    port: str
    target: str | None
    """A proxy's URL or a TCP forward's address; None for a folder, a text or a redirect."""
    site: str | None = None
    """The host name of a web handler; None for a TCP forward."""
    path: str = ""
    service: str = ""
    """The Tailscale Service it belongs to; empty for this machine itself."""
    foreground: bool = False
    """Whether it lasts only as long as a `tailscale serve` that runs in some window."""


def tailscale(arguments: Sequence[str]) -> str:
    """What the tailscale command prints for the arguments, asked from outside an event loop."""
    return asyncio.run(tailscale_tool.ask(arguments))


def own_name(status: Mapping) -> str | None:
    """This machine's MagicDNS name; None without one."""
    return ((status.get("Self") or {}).get("DNSName") or "").rstrip(".") or None


def hub_url(status: Mapping) -> str | None:
    """https://<MagicDNS name> from `tailscale status --json`; None without a name."""
    name = own_name(status)
    return f"https://{name}" if name else None


def _configs(serve: Mapping) -> Iterator[tuple[Mapping, bool]]:
    """This machine's own config, and each session's in the foreground."""
    yield serve, False
    for session in (serve.get("Foreground") or {}).values():
        yield session or {}, True


def _is_loopback(host: str) -> bool:
    """Whether the resolver takes host for this machine itself. No question goes out for it, so a name that only a hosts
    file sends here is not seen."""
    name = host.lower().removesuffix(".")
    if name in ("", "localhost") or name.endswith(".localhost"):
        return True
    try:
        # As getaddrinfo does, it takes 127.1, one number, hex and octal, which ipaddress refuses.
        address = ipaddress.ip_address(socket.inet_aton(name))
    except (OSError, ValueError):
        try:
            address = ipaddress.ip_address(name)
        except ValueError:
            return False
    if isinstance(address, ipaddress.IPv6Address) and address.ipv4_mapped is not None:
        address = address.ipv4_mapped
    return address.is_loopback or address.is_unspecified


def _reaches(target: str, port: int) -> bool:
    """Whether a proxy or TCP forward target, a URL, host:port or a port alone, names a port on this machine."""
    if target.isdecimal():
        target = f":{target}"
    try:
        parts = urlsplit(target if "://" in target else f"tcp://{target}")
        return (parts.port or DEFAULT_PORTS.get(parts.scheme)) == port and _is_loopback(parts.hostname or "")
    except ValueError:
        return False


def _entries(config: Mapping, service: str = "", foreground: bool = False) -> Iterator[Entry]:
    for port, listener in (config.get("TCP") or {}).items():
        if forward := (listener or {}).get("TCPForward"):
            yield Entry(port, forward, service=service, foreground=foreground)
    for site, web in (config.get("Web") or {}).items():
        host, _, port = site.rpartition(":")
        for path, handler in ((web or {}).get("Handlers") or {}).items():
            yield Entry(port, (handler or {}).get("Proxy") or None, host, path, service, foreground)


def entries(serve: Mapping) -> list[Entry]:
    """All that serve does, of this machine and of the Tailscale Services it hosts."""
    own = [entry for config, foreground in _configs(serve) for entry in _entries(config, foreground=foreground)]
    return own + [entry for name, service in (serve.get("Services") or {}).items() for entry in _entries(service or {}, name)]


def reaching(serve: Mapping, port: int) -> list[Entry]:
    """What brings a client to a port of 127.0.0.1."""
    return [entry for entry in entries(serve) if entry.target is not None and _reaches(entry.target, port)]


def funnel_is_on(serve: Mapping) -> bool:
    return any(any((config.get("AllowFunnel") or {}).values()) for config, _ in _configs(serve))


def not_ours_on_443(serve: Mapping, name: str | None, sync: str) -> list[Entry]:
    """What serve does on 443 of this machine, by its name now, other than / to sync. A listener that is neither https nor
    a TCP forward is an Entry without target or site."""
    found = []
    for config, foreground in _configs(serve):
        listener = (config.get("TCP") or {}).get("443")
        if listener is not None and not listener.get("HTTPS") and not listener.get("TCPForward"):
            found.append(Entry("443", None, foreground=foreground))
        for entry in _entries(config, foreground=foreground):
            if entry.port == "443" and entry.site in (None, name) and (entry.site, entry.path, entry.target) != (name, "/", sync):
                found.append(entry)
    return found


def _said_to_reach_admin(entry: Entry, admin_port: int) -> str:
    of = f"Tailscale Service {entry.service}: " if entry.service else ""
    what = f"port {entry.port} forwards" if entry.site is None else f"https://{entry.site}:{entry.port}{entry.path} goes"
    return f"{of}{what} to the admin port {admin_port}, which must never be exposed"


def sync_target(sync_port: int) -> str:
    return f"http://127.0.0.1:{sync_port}"


def judge(serve: Mapping, status: Mapping, *, sync_port: int, admin_port: int, public_url: str | None) -> Verdict:
    sync, name = sync_target(sync_port), own_name(status)
    setup = f"run `tailscale serve --bg {sync}`"
    problems = [_said_to_reach_admin(entry, admin_port) for entry in reaching(serve, admin_port)]
    served_443 = terminated_443 = False
    for config, _ in _configs(serve):
        listener = (config.get("TCP") or {}).get("443")
        if listener is not None:
            if listener.get("HTTPS") and not listener.get("TCPForward"):
                terminated_443 = True
            else:
                problems.append(f"port 443 is not https that serve terminates; {setup}")
        for entry in _entries(config):
            if entry.port != "443" or entry.site is None or name not in (None, entry.site):
                continue
            if entry.path != "/" or entry.target != sync:
                problems.append(
                    f"https://{entry.site}{entry.path} goes to {entry.target or 'something other than a proxy'}; on 443 only / goes, to {sync}"
                )
            else:
                served_443 = True
    if funnel_is_on(serve):
        problems.append("Funnel is on, opening the Hub to the internet; turn it off so only the tailnet reaches it")
    if not (served_443 and terminated_443):
        problems.append(f"nothing serves https on 443 to the sync listener; {setup}")

    url = hub_url(status)
    if status.get("BackendState") not in (None, "Running"):
        problems.append(f"tailscale is {status.get('BackendState')}, not Running; sign in to the tailnet")
    if url is None:
        problems.append("this machine has no MagicDNS name; turn on MagicDNS and HTTPS certificates for the tailnet")
    warnings = []
    if public_url is not None and url is not None and public_url != url:
        warnings.append(f"--public-url is {public_url}, but the tailnet names this machine {url}; pairing would hand out the former")
    return Verdict(tuple(problems), tuple(warnings), url)


def _shaped(what: object, kind: type, where: str) -> object:
    """what, when it is absent or of the kind tailscale gives there."""
    if what is not None and not isinstance(what, kind):
        raise OddAnswer(f"{where} is not what tailscale gives there")
    return what


def _map(what: object, where: str) -> Mapping:
    return _shaped(what, dict, where) or {}


def _check_config(config: Mapping, where: str) -> None:
    for port, listener in _map(config.get("TCP"), f"{where} TCP").items():
        _shaped(listener, dict, f"{where} TCP {port}")
        _shaped((listener or {}).get("TCPForward"), str, f"{where} TCP {port}")
    for site, web in _map(config.get("Web"), f"{where} Web").items():
        for path, handler in _map(_map(web, f"{where} Web {site}").get("Handlers"), f"{where} Web {site}").items():
            _shaped(_map(handler, f"{where} Web {site}{path}").get("Proxy"), str, f"{where} Web {site}{path}")
    _map(config.get("AllowFunnel"), f"{where} AllowFunnel")


def read_serve(said: str) -> Mapping:
    """The ServeConfig `tailscale serve status --json` printed; OddAnswer when it is none."""
    where = "tailscale serve status --json:"
    serve = _object(said, where)
    _check_config(serve, where)
    for held in ("Services", "Foreground"):
        for name, config in _map(serve.get(held), f"{where} {held}").items():
            _check_config(_map(config, f"{where} {held} {name}"), f"{where} {held} {name}")
    return serve


def read_status(said: str) -> Mapping:
    """The Status `tailscale status --json` printed; OddAnswer when it is none."""
    where = "tailscale status --json:"
    status = _object(said, where)
    for name in ("BackendState", "Version", "AuthURL"):
        _shaped(status.get(name), str, f"{where} {name}")
    _shaped(_map(status.get("Self"), f"{where} Self").get("DNSName"), str, f"{where} Self.DNSName")
    _map(status.get("CurrentTailnet"), f"{where} CurrentTailnet")
    if not all(isinstance(domain, str) for domain in _shaped(status.get("CertDomains"), list, f"{where} CertDomains") or ()):
        raise OddAnswer(f"{where} CertDomains is not what tailscale gives there")
    return status


def _object(said: str, where: str) -> Mapping:
    try:
        answer = json.loads(said)
    except (ValueError, RecursionError):
        raise OddAnswer(f"{where} it printed no JSON: {said[:200]!r}") from None
    if not isinstance(answer, dict):
        raise OddAnswer(f"{where} it printed JSON that is not an object")
    return answer


def check(run: Run, *, sync_port: int, admin_port: int, public_url: str | None) -> Verdict:
    """Judge what the tailscale command run reports now."""
    return judge(
        read_serve(run(SERVE_STATUS)), read_status(run(STATUS)),
        sync_port=sync_port, admin_port=admin_port, public_url=public_url,
    )
