"""webfetch.fetch against a server the test runs on 127.0.0.1 (decisions 1, 3-6, 9 and 10): the address gate at the
connection, redirects, the request it sends, and what each kind of answer ends as."""

import asyncio
import shutil
import socket
import ssl
import subprocess
from dataclasses import replace

import pytest
from web_server import PUBLIC, PUBLIC_V6, Connector, Resolver, redirect, response, web_server

from campuslife_hub import webfetch
from campuslife_hub.jobs import OutcomeCode
from campuslife_hub.webfetch import FETCH_LIMITS, Fetched, Gate, Refused

PAGE = "<html><body><h1>모집 공고</h1></body></html>".encode()
LIMITS = replace(FETCH_LIMITS, max_bytes=4096, connect_s=2.0, read_s=2.0, total_s=10.0)


def public(*names, address=PUBLIC):
    return Resolver({name: [[address]] for name in names})


async def fetched(url, server, tmp_path, *, resolver=None, limits=LIMITS):
    connector = Connector(server)
    got = await webfetch.fetch(url, limits, tmp_path / "body", gate=Gate(resolver or public("school.test"), connector))
    return got, connector


async def test_a_page_is_saved_with_the_url_it_ended_at_and_its_media_type(tmp_path):
    async with web_server({"/notice": response(body=PAGE, headers=(("Content-Type", "Text/HTML; charset=UTF-8"),))}) as server:
        got, connector = await fetched("HTTP://School.TEST/notice", server, tmp_path)

    assert got == Fetched(tmp_path / "body", "http://school.test/notice", "text/html")
    assert (tmp_path / "body").read_bytes() == PAGE
    assert connector.connected == [PUBLIC]


async def test_the_request_carries_only_host_user_agent_accept_and_identity_encoding(tmp_path):
    async with web_server({"/": response(body=PAGE)}) as server:
        await fetched("http://school.test/", server, tmp_path)

    [request] = server.requests
    assert [name for name, _ in request.headers] == ["host", "user-agent", "accept", "accept-encoding"]
    headers = dict(request.headers)
    assert headers["host"] == "school.test"
    assert headers["user-agent"].startswith("CampusLife-Hub/")
    assert headers["accept-encoding"] == "identity"


async def test_a_proxy_in_the_environment_is_not_used(tmp_path, monkeypatch):
    """The proxy named here does not exist; a request through it would fail or reach it in absolute form."""
    for name in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
        monkeypatch.setenv(name, "http://proxy.test:3128")
    async with web_server({"/": response(body=PAGE)}) as server:
        got, connector = await fetched("http://school.test/", server, tmp_path)

    assert isinstance(got, Fetched)
    assert connector.connected == [PUBLIC]
    assert [request.target for request in server.requests] == ["/"]


@pytest.mark.parametrize("address", ["127.0.0.1", "10.0.0.5", "100.100.1.1", "169.254.169.254", "fd7a:115c:a1e0::1", "::ffff:127.0.0.1", "::1"])
async def test_a_name_that_resolves_to_a_denied_address_is_refused_before_connecting(tmp_path, address):
    async with web_server({"/": response(body=PAGE)}) as server:
        got, connector = await fetched("http://school.test/", server, tmp_path, resolver=public("school.test", address=address))

    assert isinstance(got, Refused) and (got.outcome, got.transient) == (OutcomeCode.UNSAFE_INPUT, False)
    assert address in got.reason
    assert connector.connected == []


async def test_one_denied_answer_among_global_ones_refuses_them_all(tmp_path):
    resolver = Resolver({"school.test": [[PUBLIC, "192.168.0.10", PUBLIC_V6]]})
    async with web_server({"/": response(body=PAGE)}) as server:
        got, connector = await fetched("http://school.test/", server, tmp_path, resolver=resolver)

    assert (got.outcome, connector.connected) == (OutcomeCode.UNSAFE_INPUT, [])


@pytest.mark.parametrize("host", ["2130706433", "0x7f.1", "127.1", "0177.0.0.1", "127.0.0.1", "[::1]", "[::ffff:7f00:1]", "100.64.0.1", "localhost"])
async def test_a_loopback_or_tailnet_host_is_refused_with_the_system_resolver(tmp_path, host):
    """No fake resolver: the numeric forms are read by the URL rules, not by the system, so this holds on Windows too."""
    connector = Connector()

    got = await webfetch.fetch(f"http://{host}/", LIMITS, tmp_path / "body", gate=Gate(connect=connector))

    assert (got.outcome, got.transient, connector.connected) == (OutcomeCode.UNSAFE_INPUT, False, [])


async def test_a_redirect_to_a_denied_address_is_refused(tmp_path):
    resolver = Resolver({"school.test": [[PUBLIC]], "inside.test": [["10.1.2.3"]]})
    async with web_server({"/": redirect("http://inside.test/admin"), "/ip": redirect("http://127.0.0.1:8731/")}) as server:
        by_name, by_name_connector = await fetched("http://school.test/", server, tmp_path, resolver=resolver)
        by_address, by_address_connector = await fetched("http://school.test/ip", server, tmp_path, resolver=resolver)

    assert (by_name.outcome, by_name_connector.connected) == (OutcomeCode.UNSAFE_INPUT, [PUBLIC])
    assert (by_address.outcome, by_address_connector.connected) == (OutcomeCode.UNSAFE_INPUT, [PUBLIC])
    assert [request.target for request in server.requests] == ["/", "/ip"]


async def test_a_second_resolution_to_a_private_address_is_refused(tmp_path):
    """DNS rebinding: the same name answers a global address, then a private one on the next hop's connection."""
    resolver = Resolver({"school.test": [[PUBLIC], ["127.0.0.2"]]})
    async with web_server({"/": redirect("/again")}) as server:
        got, connector = await fetched("http://school.test/", server, tmp_path, resolver=resolver)

    assert (got.outcome, resolver.asked, connector.connected) == (OutcomeCode.UNSAFE_INPUT, ["school.test", "school.test"], [PUBLIC])


async def test_redirects_are_followed_twenty_times_and_not_twenty_one(tmp_path):
    routes = {f"/r{hop}": redirect(f"/r{hop - 1}", status=(301, 302, 303, 307, 308)[hop % 5]) for hop in range(1, 22)}
    routes["/r0"] = response(body=PAGE)
    async with web_server(routes) as server:
        twenty, _ = await fetched("http://school.test/r20", server, tmp_path)
        twenty_one, _ = await fetched("http://school.test/r21", server, tmp_path)

    assert twenty == Fetched(tmp_path / "body", "http://school.test/r0", "text/html")
    assert (twenty_one.outcome, twenty_one.transient) == (OutcomeCode.UNSAFE_INPUT, False)
    assert len(server.requests) == 21 + 21


async def test_a_redirect_goes_on_with_get_and_no_referer_and_may_leave_https(tmp_path):
    async with web_server({"/form": redirect("/done", status=307), "/done": response(body=PAGE)}) as server:
        got, _ = await fetched("http://school.test/form", server, tmp_path)

    assert got.final_url == "http://school.test/done"
    assert [("referer" in dict(request.headers)) for request in server.requests] == [False, False]


async def test_a_relative_location_is_joined_to_the_url_of_the_hop_that_sent_it(tmp_path):
    resolver = Resolver({"a.test": [[PUBLIC]], "b.test": [[PUBLIC]]})
    async with web_server({"/": redirect("http://b.test/x"), "/x": redirect("/y"), "/y": response(body=PAGE)}) as server:
        got, _ = await fetched("http://a.test/", server, tmp_path, resolver=resolver)

    assert got.final_url == "http://b.test/y"
    assert [dict(request.headers)["host"] for request in server.requests] == ["a.test", "b.test", "b.test"]


@pytest.mark.parametrize("location", ["http://user@school.test/", "//user:pw@school.test/", "ftp://school.test/", "http://school.test:22/", "http://0x100000000/"])
async def test_a_redirect_that_breaks_the_url_rules_is_unsupported(tmp_path, location):
    async with web_server({"/": redirect(location)}) as server:
        got, connector = await fetched("http://school.test/", server, tmp_path)

    assert (got.outcome, got.transient, connector.connected) == (OutcomeCode.UNSUPPORTED, False, [PUBLIC])


async def test_a_location_longer_than_h11_takes_is_never_a_final_url(tmp_path):
    """final_url's length is h11's header bound: past it the answer is a broken response, tried again later."""
    async with web_server({"/": redirect("/" + "a" * (64 * 1024))}) as server:
        got, _ = await fetched("http://school.test/", server, tmp_path)

    assert isinstance(got, Refused) and got.transient


@pytest.mark.parametrize("headers", [
    (("Content-Type", "text/html"), ("Content-Encoding", "gzip")),
    (("Content-Type", "text/html"), ("Content-Encoding", "br")),
    (("Content-Type", "image/png"),),
    (("Content-Type", "application/octet-stream"),),
    (("Content-Type", "text/html, text/plain"),),
    (),
])
async def test_another_encoding_or_a_type_outside_the_list_is_unsupported(tmp_path, headers):
    async with web_server({"/": response(body=PAGE, headers=headers)}) as server:
        got, _ = await fetched("http://school.test/", server, tmp_path)

    assert (got.outcome, got.transient) == (OutcomeCode.UNSUPPORTED, False)


@pytest.mark.parametrize("media_type", ["text/html", "application/xhtml+xml", "text/plain", "application/pdf"])
async def test_each_listed_type_is_saved(tmp_path, media_type):
    async with web_server({"/": response(body=PAGE, headers=(("Content-Type", media_type), ("Content-Encoding", "identity")))}) as server:
        got, _ = await fetched("http://school.test/", server, tmp_path)

    assert got.media_type == media_type


async def test_a_body_over_the_size_bound_is_unsafe_whether_declared_or_streamed(tmp_path):
    big = b"x" * (LIMITS.max_bytes + 1)

    async def chunked(_):
        yield b"HTTP/1.1 200 X\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
        for _ in range(5):
            yield b"%x\r\n%b\r\n" % (1024, b"y" * 1024)
        yield b"0\r\n\r\n"

    async with web_server({"/declared": response(body=big, headers=(("Content-Type", "text/plain"),)), "/streamed": chunked}) as server:
        declared, _ = await fetched("http://school.test/declared", server, tmp_path)
        streamed, _ = await fetched("http://school.test/streamed", server, tmp_path)
        exact, _ = await fetched("http://school.test/declared", server, tmp_path, limits=replace(LIMITS, max_bytes=len(big)))

    assert (declared.outcome, streamed.outcome) == (OutcomeCode.UNSAFE_INPUT, OutcomeCode.UNSAFE_INPUT)
    assert isinstance(exact, Fetched) and exact.path.read_bytes() == big


@pytest.mark.parametrize("status", [500, 502, 503, 408, 429])
async def test_a_server_error_or_throttling_is_tried_again(tmp_path, status):
    async with web_server({"/": response(status, b"later")}) as server:
        got, _ = await fetched("http://school.test/", server, tmp_path)

    assert (got.outcome, got.transient, got.reason) == (None, True, f"http {status}")


@pytest.mark.parametrize("status", [400, 401, 403, 404, 410, 451])
async def test_another_client_error_fails_with_its_code(tmp_path, status):
    async with web_server({"/": response(status, b"no")}) as server:
        got, _ = await fetched("http://school.test/", server, tmp_path)

    assert got == Refused(None, f"http {status}", transient=False)


async def test_a_failed_lookup_or_connection_is_tried_again(tmp_path):
    lookup = await webfetch.fetch("http://nowhere.test/", LIMITS, tmp_path / "body", gate=Gate(Resolver({}), Connector()))
    connection = await webfetch.fetch("http://school.test/", LIMITS, tmp_path / "body", gate=Gate(public("school.test"), Connector()))

    assert (lookup.outcome, lookup.transient) == (None, True)
    assert (connection.outcome, connection.transient) == (None, True)


async def test_a_server_that_stalls_past_the_read_bound_is_tried_again(tmp_path):
    async def stalls(_):
        await asyncio.sleep(1)
        yield response(body=PAGE)

    async with web_server({"/": stalls}) as server:
        got, _ = await fetched("http://school.test/", server, tmp_path, limits=replace(LIMITS, read_s=0.2))

    assert (got.outcome, got.transient) == (None, True)


async def test_a_whole_answer_that_trickles_past_the_whole_bound_is_tried_again(tmp_path):
    """Every byte it declares comes, each within the read bound: only the whole bound ends it."""
    async def trickles(_):
        yield b"HTTP/1.1 200 X\r\nContent-Type: text/plain\r\nContent-Length: 10\r\nConnection: close\r\n\r\n"
        for _ in range(10):
            await asyncio.sleep(0.1)
            yield b"x"

    async with web_server({"/": trickles}) as server:
        got, _ = await fetched("http://school.test/", server, tmp_path, limits=replace(LIMITS, read_s=1.0, total_s=0.5))

    assert (got.outcome, got.transient) == (None, True)


async def test_a_resolver_that_hangs_past_the_connect_bound_is_tried_again_though_the_server_answers(tmp_path):
    async def hangs(host, port):
        await asyncio.sleep(1)
        return [PUBLIC]

    async with web_server({"/": response(body=PAGE)}) as server:
        got = await webfetch.fetch("http://school.test/", replace(LIMITS, connect_s=0.2), tmp_path / "body", gate=Gate(hangs, Connector(server)))

    assert (got.outcome, got.transient) == (None, True)


def self_signed(tmp_path):
    """A certificate for school.test that no trust store holds, made now: no key is ever committed."""
    if shutil.which("openssl") is None:
        pytest.skip("openssl is not installed")
    cert, key = tmp_path / "cert.pem", tmp_path / "key.pem"
    subprocess.run(
        ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", str(key), "-out", str(cert), "-days", "1",
         "-subj", "/CN=school.test", "-addext", "subjectAltName=DNS:school.test"],
        check=True, capture_output=True, timeout=60,
    )
    tls = ssl.create_default_context(ssl.Purpose.CLIENT_AUTH)
    tls.load_cert_chain(cert, key)
    return tls


async def test_a_page_behind_a_certificate_the_system_does_not_trust_is_never_saved(tmp_path):
    async with web_server({"/": response(body=PAGE)}, tls=self_signed(tmp_path)) as server:
        got, connector = await fetched("https://school.test/", server, tmp_path)

    assert isinstance(got, Refused) and got.transient
    assert connector.connected == [PUBLIC]
    assert server.requests == []
    assert not (tmp_path / "body").exists()


def test_the_limits_are_part_of_a_pipeline_version():
    assert FETCH_LIMITS.hash8() != replace(FETCH_LIMITS, max_bytes=FETCH_LIMITS.max_bytes + 1).hash8()
    assert len(FETCH_LIMITS.hash8()) == 8


def test_the_system_resolver_gives_addresses_as_text():
    """The default resolver, on a name every system knows without a network."""
    answers = asyncio.run(webfetch.system_resolve("localhost", 80))

    assert answers and all(isinstance(answer, str) for answer in answers)
    assert {socket.inet_pton(socket.AF_INET6 if ":" in answer else socket.AF_INET, answer.partition("%")[0]) for answer in answers}
