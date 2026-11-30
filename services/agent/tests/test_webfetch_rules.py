"""The address gate's table (decision 2) and the URL rules (decision 3), which hold whatever a resolver says."""

import ipaddress

import pytest

from campuslife_hub.webfetch import addresses, urls

DENIED = [
    "0.0.0.0", "0.255.255.255", "10.0.0.1", "10.255.255.255", "100.64.0.1", "100.127.255.254", "127.0.0.1", "127.0.0.2",
    "169.254.169.254", "172.16.0.1", "172.31.255.255", "192.0.0.1", "192.0.2.1", "192.88.99.1", "192.168.0.1",
    "198.18.0.1", "198.19.255.255", "198.51.100.1", "203.0.113.1", "224.0.0.1", "239.255.255.255", "240.0.0.1",
    "255.255.255.255",
    "::", "::1", "::ffff:127.0.0.1", "::ffff:11.0.0.1", "64:ff9b::7f00:1", "64:ff9b::b00:1", "2002:7f00:1::1", "2002:b00:1::1",
    "2001::1", "2001:0:4136:e378:8000:63bf:3fff:fdd2", "2001:db8::1", "2001:1ff::1", "fc00::1", "fd00::1",
    "fd7a:115c:a1e0::1", "fd7a:115c:a1e0:ffff::1", "fe80::1", "ff02::1", "ff0e::1", "100::1", "1fff:ffff::1", "4000::1",
]
"""Each range of the table at its edges, the mapped, NAT64, 6to4 and Teredo forms of global addresses, multicast and
the two tailnet ranges."""
ALLOWED = ["11.0.0.1", "1.1.1.1", "100.63.255.255", "100.128.0.1", "172.32.0.1", "192.0.1.1", "223.255.255.254", "2600::1", "2001:200::1", "3fff::1"]


@pytest.mark.parametrize("address", DENIED)
def test_the_table_denies_every_listed_range(address):
    assert addresses.allowed(ipaddress.ip_address(address)) is False


@pytest.mark.parametrize("address", ALLOWED)
def test_the_table_allows_global_unicast(address):
    assert addresses.allowed(ipaddress.ip_address(address)) is True


def test_the_table_does_not_lean_on_is_global():
    """ipaddress calls these global; the table does not let them through."""
    leaky = [ipaddress.ip_address(text) for text in ("224.0.0.1", "ff0e::1", "64:ff9b::7f00:1")]

    assert [address.is_global for address in leaky] == [True, True, True]
    assert [addresses.allowed(address) for address in leaky] == [False, False, False]


@pytest.mark.parametrize(("host", "dotted"), [
    ("2130706433", "127.0.0.1"), ("0x7f.1", "127.0.0.1"), ("127.1", "127.0.0.1"), ("0177.0.0.1", "127.0.0.1"),
    ("0x7F000001", "127.0.0.1"), ("10.1", "10.0.0.1"), ("192.168.1", "192.168.0.1"), ("11.0.0.1.", "11.0.0.1"),
])
def test_a_numeric_host_is_read_as_the_address_it_names_whatever_the_system_resolver_does(host, dotted):
    assert urls.parse(f"http://{host}/").host == dotted


@pytest.mark.parametrize("host", ["256.0.0.1", "1.2.3.4.5", "0x100000000", "08.0.0.1", "1..2", "4294967296"])
def test_a_numeric_host_that_names_no_address_is_refused(host):
    with pytest.raises(urls.BadUrl):
        urls.parse(f"http://{host}/")


@pytest.mark.parametrize("url", [
    "ftp://example.test/", "file:///etc/hosts", "javascript:alert(1)", "data:text/html,x", "http:///path", "http://",
    "http://user@example.test/", "http://user:pw@example.test/", "http://@example.test/", "http://:pw@example.test/",
    "http://example.test:0/", "http://example.test:65536/", "http://example.test:99999/", "http://example.test:-1/",
    "http://example.test:25/", "http://example.test:22/", "http://example.test:6667/", "http://example.test:10080/",
    "http://exa mple.test/", "http://exa%41mple.test/", "http://example..test/", f"http://{'a' * 64}.test/", "http://[::1/",
    "http://[example]/",
])
def test_the_url_rules_refuse(url):
    with pytest.raises(urls.BadUrl):
        urls.parse(url)


@pytest.mark.parametrize(("url", "canonical"), [
    ("HTTPS://Example.TEST/a", "https://example.test/a"),
    ("http://example.test", "http://example.test/"),
    ("http://example.test:80/", "http://example.test/"),
    ("https://example.test:443/", "https://example.test/"),
    ("http://example.test:8080/x", "http://example.test:8080/x"),
    ("https://example.test:8443/x?q=1#part", "https://example.test:8443/x?q=1"),
    ("https://example.test/공지?쪽=1", "https://example.test/%EA%B3%B5%EC%A7%80?%EC%AA%BD=1"),
    ("https://example.test/a%20b", "https://example.test/a%20b"),
    ("https://한국.test/", "https://xn--3e0b707e.test/"),
    ("https://faß.test/", "https://xn--fa-hia.test/"),
    ("https://ς.test/", "https://xn--3xa.test/"),
    ("http://[2600::1]:8080/", "http://[2600::1]:8080/"),
])
def test_a_url_is_kept_in_one_canonical_ascii_form(url, canonical):
    assert urls.parse(url).text == canonical


def test_a_decomposed_hangul_path_is_percent_encoded_as_its_own_bytes():
    nfd = "https://example.test/" + "".join(chr(code) for code in (0x1100, 0x1161))

    assert urls.parse(nfd).text == "https://example.test/%E1%84%80%E1%85%A1"


def test_the_path_and_query_go_on_the_request_line_as_ascii():
    parsed = urls.parse("https://example.test:8443/공지 1?a=b c")

    assert (parsed.scheme, parsed.host, parsed.port, parsed.target) == ("https", "example.test", 8443, "/%EA%B3%B5%EC%A7%80%201?a=b%20c")


def test_a_location_is_joined_to_the_url_it_answered_and_ruled_again():
    base = urls.parse("https://example.test/notices/1")

    assert urls.parse("/next", base).text == "https://example.test/next"
    assert urls.parse("2", base).text == "https://example.test/notices/2"
    assert urls.parse("http://other.test/", base).text == "http://other.test/"
    with pytest.raises(urls.BadUrl):
        urls.parse("//user@other.test/", base)
    with pytest.raises(urls.BadUrl):
        urls.parse("ftp://other.test/", base)


@pytest.mark.parametrize("url", [
    "https://r3---sn-ab5l6n7s.googlevideo.com/v",
    "https://foo-.tumblr.com/",
    "https://my_host.example.com/",
])
def test_an_ascii_host_a_browser_takes_is_kept_as_it_is(url):
    """IDNA2008 refuses hyphens in the third and fourth places, a hyphen at the end and an underscore; a browser
    leaves an ASCII label as it is, and so do the rules."""
    assert urls.parse(url).text == url


def test_a_non_ascii_label_idna2008_refuses_is_unsupported():
    with pytest.raises(urls.BadUrl):
        urls.parse("https://" + chr(0x1F4A9) + ".la/")


def test_a_full_width_numeric_host_is_mapped_before_it_is_read_as_an_address():
    full_width = "".join(chr(0xFF10 + int(digit)) for digit in "127")

    assert urls.parse(f"http://{full_width}.0.0.1/").host == "127.0.0.1"
