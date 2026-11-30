"""The URL rules (decision 3), which every hop passes: the Capture's url and each Location after it.

parse gives a URL in one ASCII form, the one the request is made with and the one a web_snapshot records as its
final_url: the scheme and host lowercased, the host mapped under UTS46 (case, full-width forms, ideographic full
stops), each ASCII label then kept as it is, as a browser keeps it (r3---sn-x, foo-, my_host), and each other label
encoded under IDNA2008, which is stricter than a browser (faß.test becomes xn--fa-hia.test, not fass.test; an
emoji label is refused), a default port dropped, the fragment dropped, and
every byte of the path and query outside printable ASCII percent-encoded as UTF-8. A host that ends in a number is
read as an IPv4 address the way the URL standard reads it (2130706433, 0x7f.1, 127.1, 0177.0.0.1), so the address
table judges the address it names on every system, whatever that system's resolver makes of it.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from ipaddress import IPv6Address
from urllib.parse import quote, urljoin, urlsplit

import idna

DEFAULT_PORTS = {"http": 80, "https": 443}
BAD_PORTS = frozenset({
    0, 1, 7, 9, 11, 13, 15, 17, 19, 20, 21, 22, 23, 25, 37, 42, 43, 53, 69, 77, 79, 87, 95, 101, 102, 103, 104, 109, 110,
    111, 113, 115, 117, 119, 123, 135, 137, 139, 143, 161, 179, 389, 427, 465, 512, 513, 514, 515, 526, 530, 531, 532,
    540, 548, 554, 556, 563, 587, 601, 636, 989, 990, 993, 995, 1719, 1720, 1723, 2049, 3659, 4045, 4190, 5060, 5061,
    6000, 6566, 6665, 6666, 6667, 6668, 6669, 6679, 6697, 10080,
})
"""The Fetch standard's bad ports: a browser does not fetch from them either."""
PRINTABLE = "".join(chr(code) for code in range(0x21, 0x7F))
ASCII_LABEL = re.compile(r"[a-z0-9_-]{1,63}")
NUMERIC_LABEL = re.compile(r"[0-9]+|0[xX][0-9a-fA-F]*")


class BadUrl(ValueError):
    """The URL breaks a rule: the fetch ends unsupported."""


@dataclass(frozen=True)
class Url:
    scheme: str
    host: str
    """An IDNA-encoded name, a dotted IPv4 address, or an IPv6 address without brackets."""
    port: int
    target: str
    """The path and query as the request line carries them."""

    @property
    def text(self) -> str:
        host = f"[{self.host}]" if ":" in self.host else self.host
        port = "" if self.port == DEFAULT_PORTS[self.scheme] else f":{self.port}"
        return f"{self.scheme}://{host}{port}{self.target}"


def _ipv4_number(part: str) -> int:
    if part[:2].lower() == "0x":
        return int(part[2:] or "0", 16)
    if len(part) > 1 and part.startswith("0"):
        if not part.isdigit() or not set(part) <= set("01234567"):
            raise BadUrl(f"{part!r} is not an octal number")
        return int(part, 8)
    if not part.isdigit():
        raise BadUrl(f"{part!r} is not a number")
    return int(part)


def _ipv4(labels: list[str]) -> str:
    """The URL standard's IPv4 parser, on a host whose last label is a number."""
    if len(labels) > 4 or "" in labels:
        raise BadUrl(f"{'.'.join(labels)} is not an IPv4 address")
    numbers = [_ipv4_number(label) for label in labels]
    if any(number > 255 for number in numbers[:-1]) or numbers[-1] >= 256 ** (5 - len(numbers)):
        raise BadUrl(f"{'.'.join(labels)} is not an IPv4 address")
    value = sum(number * 256 ** (3 - index) for index, number in enumerate(numbers[:-1])) + numbers[-1]
    return ".".join(str(value >> shift & 0xFF) for shift in (24, 16, 8, 0))


def _host(netloc: str, hostname: str | None) -> str:
    if not hostname:
        raise BadUrl("the URL names no host")
    if netloc.rpartition("@")[2].startswith("["):
        try:
            return str(IPv6Address(hostname))
        except ValueError:
            raise BadUrl(f"[{hostname}] is not an IPv6 address") from None
    try:
        labels = idna.uts46_remap(hostname, std3_rules=False).split(".")
    except UnicodeError as error:
        raise BadUrl(f"the host {hostname!r} is not a valid name: {error}") from None
    rooted = len(labels) > 1 and labels[-1] == ""
    if rooted:
        labels.pop()
    labels = [_label(label) for label in labels]
    if NUMERIC_LABEL.fullmatch(labels[-1]):
        return _ipv4(labels)
    return ".".join(labels) + ("." if rooted else "")


def _label(label: str) -> str:
    if label.isascii():
        if not ASCII_LABEL.fullmatch(label):
            raise BadUrl(f"the host label {label!r} is not a name")
        return label
    try:
        return idna.alabel(label).decode("ascii")
    except UnicodeError as error:
        raise BadUrl(f"the host label {label!r} is not a valid name: {error}") from None


def _port(port: int) -> int:
    if not 1 <= port <= 65535:
        raise BadUrl(f"port {port} is outside 1-65535")
    if port in BAD_PORTS:
        raise BadUrl(f"port {port} is a bad port")
    return port


def parse(text: str, base: Url | None = None) -> Url:
    """text, joined to base when it is a Location, under the rules; BadUrl when it breaks one."""
    try:
        parts = urlsplit(urljoin(base.text, text) if base is not None else text)
        scheme = parts.scheme.lower()
        if scheme not in DEFAULT_PORTS:
            raise BadUrl(f"the scheme {parts.scheme!r} is not http or https")
        if "@" in parts.netloc:
            raise BadUrl("the URL carries a user name or password")
        host = _host(parts.netloc, parts.hostname)
        port = _port(DEFAULT_PORTS[scheme] if parts.port is None else parts.port)
    except BadUrl:
        raise
    except ValueError as error:
        raise BadUrl(str(error)) from None
    target = quote(parts.path or "/", safe=PRINTABLE) + (f"?{quote(parts.query, safe=PRINTABLE)}" if parts.query else "")
    return Url(scheme, host, port, target)
