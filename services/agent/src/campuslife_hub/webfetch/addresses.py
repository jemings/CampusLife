"""The address table (decision 2): which resolved addresses the Hub may connect to for a web snapshot.

A table of networks, not ipaddress.is_global, which calls multicast (224.0.0.1, ff0e::1) and NAT64 to loopback
(64:ff9b::7f00:1) global. IPv6 is allowed only in global unicast, 2000::/3, so loopback, IPv4-mapped, NAT64,
unique local (the tailnet's fd7a:115c:a1e0::/48 among them), link-local and multicast all fall outside it.
"""

from __future__ import annotations

from ipaddress import IPv4Address, IPv6Address, ip_network

DENIED_V4 = tuple(ip_network(network) for network in (
    "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12", "192.0.0.0/24",
    "192.0.2.0/24", "192.88.99.0/24", "192.168.0.0/16", "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24",
    "224.0.0.0/4", "240.0.0.0/4",
))
"""This network, private, CGNAT and the tailnet (100.64/10), loopback, link-local, protocol assignments,
documentation, 6to4 relay, benchmarking, multicast and reserved."""
ALLOWED_V6 = ip_network("2000::/3")
DENIED_V6 = tuple(ip_network(network) for network in ("2001::/23", "2001:db8::/32", "2002::/16"))
"""Inside global unicast: protocol assignments (Teredo, 2001::/32, among them), documentation and 6to4, which
carry an IPv4 address the table would have to judge again."""


def allowed(address: IPv4Address | IPv6Address) -> bool:
    if isinstance(address, IPv4Address):
        return not any(address in network for network in DENIED_V4)
    return address in ALLOWED_V6 and not any(address in network for network in DENIED_V6)
