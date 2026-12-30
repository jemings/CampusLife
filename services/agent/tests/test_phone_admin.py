"""The page 휴대폰 연결 (#286, D46) over HTTP, on a Hub that serves both listeners, against a stand-in for the tailscale
command that is a process of its own (fake_tailscale)."""

import asyncio
import json
import os
import re
import secrets
import sys
import threading
import time
from contextlib import asynccontextmanager
from datetime import timedelta
from html import unescape

import httpx
import pytest
from conftest import SignedAs
from fake_tailscale import CONSENT, DENIED, IN_USE, KEPT_IN_USE, NAME, NEEDS_ROOT, NOT_RUNNING, PIPE_DENIED, SERVER_MODE, Tailscale, web
from task_scheduler import Scheduler
from test_tailscale_tool import outlives

from campuslife_hub import autostart, host, phone_admin, phone_setup, serve_settings, sync_devices
from campuslife_hub.core import open_core
from campuslife_hub.data_root import Layout
from campuslife_hub.devices import DeviceSettings
from campuslife_hub.files import replace_whole
from campuslife_hub.host import HostConfig
from campuslife_hub.job_runner import JobRegistry
from campuslife_hub.phone_setup import Step
from campuslife_hub.redaction import Redactor

TOKEN = secrets.token_urlsafe(32)
SIGNED = SignedAs(TOKEN)
URL = f"https://{NAME}"
OLD_URL = "https://old-name.tail1234.ts.net"
FOLDER = {"Path": "C:\\share"}
STAGE = re.compile(r'<h2 id="([a-z_]+)">')


class Browser:
    """The local UI as a signed-in browser on this PC uses it."""

    def __init__(self, client, listening, layout):
        self.client, self.layout = client, layout
        self.admin_port, self.sync_port = listening.admin[1], listening.sync[1]
        self.origin = {"origin": f"http://127.0.0.1:{self.admin_port}"}

    @property
    def sync(self):
        return f"http://127.0.0.1:{self.sync_port}"

    async def get(self, path="/phone"):
        return await self.client.get(path)

    async def post(self, path, **data):
        return await self.client.post(path, data=data, headers=self.origin, follow_redirects=True)

    async def confirm(self):
        """Press the button on the name the page shows, as it was sent with the page."""
        [name] = re.findall(r'name="name" value="([^"]*)"', (await self.get()).text)
        return await self.post("/phone/name", name=unescape(name))

    async def connect(self):
        return await self.post("/phone/connect")

    def kept(self):
        return serve_settings.read(self.layout.serve_settings).values


def step(response):
    [found] = STAGE.findall(response.text)
    return Step(found)


@asynccontextmanager
async def serving(tmp_path, *, devices=DeviceSettings(), create=True, sync_port=0):
    async with open_core(tmp_path / "root", create=create, sync_roots=[]) as core:
        stop, ready = asyncio.Event(), asyncio.get_running_loop().create_future()
        config = HostConfig(admin_port=0, sync_port=sync_port, stop_grace=timedelta(seconds=0.2), runner_idle_s=0.05, devices=devices)
        served = asyncio.create_task(host.serve(
            core, JobRegistry(), stop, admin_token=TOKEN, redactor=Redactor(), config=config, sync_app=sync_devices.sync_app, listening=ready.set_result,
        ))
        await asyncio.wait({served, ready}, timeout=20, return_when=asyncio.FIRST_COMPLETED)
        if served.done():
            served.result()
        try:
            async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{ready.result().admin[1]}", trust_env=False, timeout=90) as client:
                login = (await client.post("/api/login", auth=SIGNED)).json()["url"]
                await client.get(login)
                yield Browser(client, ready.result(), core.layout)
        finally:
            stop.set()
            await asyncio.wait_for(served, 30)


@pytest.fixture
def tailscale(tmp_path, monkeypatch):
    found = Tailscale(tmp_path / "tailscale folder")
    monkeypatch.setenv("PATH", os.pathsep.join([str(found.folder), os.environ["PATH"]]))
    return found


async def test_without_tailscale_the_page_says_what_it_is_and_where_to_get_it(tmp_path, monkeypatch):
    monkeypatch.setenv("PATH", str(tmp_path / "nothing"))
    monkeypatch.setenv("ProgramFiles", str(tmp_path / "Program Files"))
    async with serving(tmp_path) as browser:
        page = await browser.get()

    assert (page.status_code, step(page)) == (200, Step.NOT_INSTALLED)
    assert 'href="https://tailscale.com/download/windows"' in page.text and "다시 확인" in page.text
    assert '<html lang="ko">' in page.text


@pytest.mark.parametrize(
    ("state", "expected"),
    [
        ({"behave": {"status --json": {"fails": NOT_RUNNING}}}, Step.NOT_RUNNING),
        ({"behave": {"status --json": {"fails": "로컬 서비스에 연결할 수 없습니다."}}}, Step.NOT_RUNNING),
        ({"behave": {"status --json": {"fails": IN_USE}}}, Step.USED_BY_ANOTHER),
        ({"behave": {"status --json": {"fails": KEPT_IN_USE}}}, Step.USED_BY_ANOTHER),
        ({"behave": {"serve status --json": {"fails": IN_USE}}}, Step.USED_BY_ANOTHER),
        ({"behave": {"status --json": {"fails": SERVER_MODE}}}, Step.KEPT_BY_ANOTHER),
        ({"behave": {"status --json": {"fails": f"{PIPE_DENIED}Access is denied."}}}, Step.NO_RIGHTS),
        ({"behave": {"status --json": {"fails": f"{PIPE_DENIED}액세스가 거부되었습니다."}}}, Step.NO_RIGHTS),
        ({"behave": {"status --json": {"prints": "x", "times": 1 << 20}}}, Step.ODD),
        ({"behave": {"status --json": {"prints": "x", "times": 200_000, "fails": ""}}}, Step.NOT_RUNNING),
        ({"version": "9" * 5000 + ".1"}, Step.NAME),
        ({"behave": {"status --json": {"prints": "Tailscale is stopped."}}}, Step.ODD),
        ({"behave": {"status --json": {"prints": "\x00\xff\xfe<script>"}}}, Step.ODD),
        ({"behave": {"status --json": {"prints": ""}}}, Step.ODD),
        ({"behave": {"status --json": {"prints": '{"BackendState": ["Running"]}'}}}, Step.ODD),
        ({"behave": {"serve status --json": {"prints": '{"TCP": "none"}'}}}, Step.ODD),
        ({"behave": {"serve status --json": {"fails": "error getting serve config"}}}, Step.NOT_RUNNING),
        ({"backend": "NeedsLogin"}, Step.SIGN_IN),
        ({"backend": "Stopped"}, Step.SWITCHED_OFF),
        ({"backend": "Starting"}, Step.STARTING),
        ({"backend": "NoState"}, Step.STARTING),
        ({"backend": "NeedsMachineAuth"}, Step.WAITS_FOR_APPROVAL),
        ({"backend": "SomethingNew"}, Step.ODD),
        ({"name": ""}, Step.STARTING),
        ({"version": "1.50.1-t0123"}, Step.TOO_OLD),
        ({"version": "1.8.0"}, Step.TOO_OLD),
    ],
)
async def test_what_tailscale_answers_decides_the_one_thing_to_do_and_nothing_is_changed(tmp_path, tailscale, state, expected):
    tailscale.set(**state)
    async with serving(tmp_path) as browser:
        page = await browser.get()
        pressed = await browser.connect()

    assert (page.status_code, step(page), step(pressed)) == (200, expected, expected)
    assert "다시 확인" in page.text and "휴대폰 연결 켜기" not in page.text and len(page.text) < 10_000
    assert "<script" not in page.text
    assert tailscale.changes() == []


async def test_an_older_tailscale_is_not_asked_for_a_serve_it_does_not_have(tmp_path, tailscale):
    tailscale.set(version="1.50.1", behave={"serve status --json": {"fails": "unknown subcommand: serve"}})
    async with serving(tmp_path) as browser:
        page = await browser.get()

    assert step(page) is Step.TOO_OLD and "1.50.1" in page.text


async def test_a_tailscale_that_does_not_answer_is_given_up(tmp_path, tailscale, monkeypatch):
    monkeypatch.setattr(phone_setup, "ANSWER_S", 2.0)
    tailscale.set(behave={"status --json": {"never_ends": True}})
    async with serving(tmp_path) as browser:
        page = await browser.get()

    assert step(page) is Step.SILENT
    assert not outlives(tailscale.calls()[0]["pid"])


async def test_the_login_link_of_tailscale_is_offered_and_no_other(tmp_path, tailscale):
    tailscale.set(backend="NeedsLogin", auth_url="https://login.tailscale.com/a/0123456789ab")
    async with serving(tmp_path) as browser:
        offered = await browser.get()
        tailscale.set(auth_url="https://login.evil.example/a/0123456789ab")
        other = await browser.get()

    assert 'href="https://login.tailscale.com/a/0123456789ab"' in offered.text
    assert "evil" not in other.text and step(other) is Step.SIGN_IN


async def test_the_name_is_shown_whole_and_agreed_to_before_https_is_switched_on(tmp_path, tailscale):
    tailscale.set(https=False)
    async with serving(tmp_path) as browser:
        page = await browser.get()
        agreed = await browser.confirm()
        again = await browser.get()

    assert step(page) is Step.NAME
    assert f"<code>{NAME}</code>" in page.text and "영구히" in page.text and "이미" not in re.sub("<nav.*</nav>", "", page.text)
    assert 'href="https://console.tailscale.com/admin/machines"' in page.text and "휴대폰 연결 켜기" not in page.text
    assert step(agreed) is step(again) is Step.HTTPS
    assert 'href="https://console.tailscale.com/admin/dns"' in again.text


async def test_the_agreement_holds_for_that_name_only(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        assert step(await browser.confirm()) is Step.READY
        tailscale.set(name="other-name.tail1234.ts.net")
        renamed = await browser.get()
        pressed = await browser.connect()
        tailscale.set(name=NAME)
        back = await browser.get()

    assert step(renamed) is step(pressed) is Step.NAME and "<code>other-name.tail1234.ts.net</code>" in renamed.text
    assert step(back) is Step.READY
    assert tailscale.changes() == []


@pytest.mark.parametrize(
    ("serve", "words"),
    [({}, "이미 켜져 있습니다"), (web(("/", "http://127.0.0.1:1")), "인증서가 이미 있고")],
    ids=["https is on", "https is in use"],
)
async def test_a_name_that_may_be_public_already_is_not_promised_to_stay_private(tmp_path, tailscale, serve, words):
    async with serving(tmp_path) as browser:
        if serve:
            serve = web(("/", browser.sync))
        tailscale.set(serve=serve)
        page = await browser.get()

    assert step(page) is Step.NAME and words in page.text


async def test_magicdns_comes_after_the_name_and_before_https(tmp_path, tailscale):
    tailscale.set(magicdns=False, https=False)
    async with serving(tmp_path) as browser:
        page = await browser.confirm()

    assert step(page) is Step.MAGICDNS and 'href="https://console.tailscale.com/admin/dns"' in page.text


async def test_the_button_passes_the_sync_port_only_and_a_device_can_be_added_at_once_and_after_a_restart(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        before = await browser.get("/devices")
        assert 'href="/phone"' in before.text and "pairing-offer" not in before.text
        assert (await browser.post("/devices/pairing-offer")).status_code == 409
        await browser.confirm()

        done = await browser.connect()

        assert (done.status_code, step(done)) == (200, Step.DONE)
        assert URL in done.text and 'action="/devices/pairing-offer"' in done.text and "같은 계정" in done.text
        assert "처음 연 앱에서는 <strong>Hub에 연결</strong>을 누른 다음 <strong>QR 스캔</strong>을" in done.text
        assert "태블릿은 처음 열면 나오는 화면에서 바로 <strong>QR 코드 스캔</strong>을" in done.text
        assert "전에 연결한" not in done.text and "더보기" not in done.text
        assert tailscale.changes() == [f"serve --bg {browser.sync}"]
        assert tailscale.serve == web(("/", browser.sync))
        assert str(browser.admin_port) not in json.dumps(tailscale.serve)
        assert browser.kept() == {"public-url": URL}
        offered = await browser.post("/devices/pairing-offer")
        assert offered.status_code == 200 and f"<code>{URL}</code>" in offered.text
        assert "Add a device" in (await browser.get("/devices")).text
        assert step(await browser.get()) is Step.DONE
        sync_port, layout = browser.sync_port, browser.layout

    kept = serve_settings.resolve(layout.serve_settings, {})
    async with serving(tmp_path, create=False, sync_port=sync_port, devices=DeviceSettings(kept.public_url)) as browser:
        assert step(await browser.get()) is Step.DONE
        assert (await browser.post("/devices/pairing-offer")).status_code == 200


async def test_what_is_served_by_hand_already_only_has_its_address_kept(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        tailscale.set(serve=web(("/", browser.sync)))
        ready = await browser.confirm()
        done = await browser.connect()

        assert (step(ready), step(done)) == (Step.READY, Step.DONE)
        assert "이미 휴대폰을 CampusLife로 넘기고" in ready.text
        assert tailscale.changes() == [] and browser.kept() == {"public-url": URL}


async def test_other_ports_someone_serves_stay_as_they_are(tmp_path, tailscale):
    other = web(("/", "http://127.0.0.1:3000"), port=8443)
    tailscale.set(serve=other)
    async with serving(tmp_path) as browser:
        await browser.confirm()
        done = await browser.connect()

    assert step(done) is Step.DONE
    assert tailscale.serve["Web"][f"{NAME}:8443"] == other["Web"][f"{NAME}:8443"]


FOREGROUND = {"Foreground": {"session-1": web(("/", "http://127.0.0.1:3000"))}}


@pytest.mark.parametrize(
    ("serve", "shown"),
    [
        (web(("/", "http://127.0.0.1:3000")), "http://127.0.0.1:3000"),
        (web(("/", {"Path": "C:\\Users\\me"})), "폴더나 글"),
        (web(("/", "http://127.0.0.1:3000"), ("/files", "http://127.0.0.1:3001")), "/files"),
        ({"TCP": {"443": {"TCPForward": "127.0.0.1:22"}}}, "127.0.0.1:22"),
        ({"TCP": {"443": {"HTTP": True}}}, "HTTPS가 아닌 연결"),
        (FOREGROUND, "명령 창에서 실행 중"),
    ],
    ids=["a site", "a folder", "two paths", "a TCP forward", "http", "a session in some window"],
)
async def test_what_someone_serves_on_443_is_shown_and_left_alone(tmp_path, tailscale, serve, shown):
    tailscale.set(serve=serve)
    async with serving(tmp_path) as browser:
        page = await browser.get()
        pressed = await browser.connect()

        assert step(page) is step(pressed) is Step.TAKEN and shown in unescape(page.text)
        assert pressed.status_code == 409 and browser.kept() == {}
    assert tailscale.changes() == [] and tailscale.serve == serve


async def test_a_path_beside_ours_is_someone_elses_too(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        tailscale.set(serve=web(("/", browser.sync), ("/files", "http://127.0.0.1:3001")))
        page = await browser.get()

    assert step(page) is Step.TAKEN and "3001" in page.text and f"<code>{browser.sync}</code>" not in page.text


async def test_our_own_address_served_from_some_window_is_not_taken_for_a_lasting_one(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        serve = {"Foreground": {"session-1": web(("/", browser.sync))}}
        tailscale.set(serve=serve)
        page, pressed = await browser.get(), await browser.connect()

        assert step(page) is step(pressed) is Step.TAKEN and "명령 창에서 실행 중" in page.text and browser.kept() == {}
    assert tailscale.changes() == []


async def test_an_earlier_setting_of_this_page_gives_way_to_another_sync_port(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        await browser.confirm()
        await browser.connect()
        first = browser.sync
    async with serving(tmp_path, create=False, devices=DeviceSettings(URL)) as browser:
        assert browser.sync != first
        page = await browser.get()
        done = await browser.connect()

        assert (step(page), step(done)) == (Step.READY, Step.DONE)
        assert tailscale.serve == web(("/", browser.sync))
        second = browser.sync
    async with serving(tmp_path, create=False, devices=DeviceSettings(URL)) as browser:
        assert browser.sync not in (first, second)
        assert step(await browser.connect()) is Step.DONE
        assert tailscale.serve == web(("/", browser.sync))


@pytest.mark.parametrize("passed",
    [None, [{"name": "other.tail1234.ts.net", "target": "http://127.0.0.1:8730"}], [{"name": NAME, "target": "http://127.0.0.1:9999"}], "garbage", ["garbage"], [{"name": NAME}], 7],
)
async def test_an_earlier_setting_that_is_not_certainly_ours_is_left_alone(tmp_path, tailscale, passed):
    tailscale.set(serve=web(("/", "http://127.0.0.1:8730")))
    async with serving(tmp_path) as browser:
        browser.layout.tailscale_setup.write_text(json.dumps({"confirmed_name": NAME, "passed": passed}))
        page = await browser.connect()

    assert step(page) is Step.TAKEN and tailscale.changes() == []


@pytest.mark.parametrize("held", ["", "[]", "{broken", '{"confirmed_name": 7}'])
async def test_a_file_of_ours_that_cannot_be_read_only_asks_again(tmp_path, tailscale, held):
    async with serving(tmp_path) as browser:
        browser.layout.tailscale_setup.write_text(held)
        asked = await browser.get()
        agreed = await browser.confirm()

    assert (step(asked), step(agreed)) == (Step.NAME, Step.READY)


async def test_an_exposed_admin_port_comes_first_and_is_not_touched(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        serve = {"TCP": {"8443": {"TCPForward": f"127.0.0.1:{browser.admin_port}"}}}
        tailscale.set(serve=serve)
        page, pressed = await browser.get(), await browser.connect()

        assert step(page) is step(pressed) is Step.ADMIN_EXPOSED and browser.kept() == {}
    assert tailscale.serve == serve and tailscale.changes() == []


async def test_funnel_stops_the_page_which_never_touches_it(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        serve = {**web(("/", browser.sync)), "AllowFunnel": {f"{NAME}:443": True}}
        tailscale.set(serve=serve)
        page, pressed = await browser.get(), await browser.connect()

    assert step(page) is step(pressed) is Step.FUNNEL_ON
    assert tailscale.serve == serve and tailscale.changes() == []


async def test_a_consent_tailscale_asks_for_is_a_link_at_once_and_the_button_works_afterwards(tmp_path, tailscale):
    """The tailnet lets https be used by CertDomains, and serve asks for a consent all the same."""
    waits = f"\nServe is not enabled on your tailnet.\nTo enable, visit:\n\n         {CONSENT}\n\n"
    tailscale.set(behave={"serve": {"prints": waits, "never_ends": True}})
    async with serving(tmp_path) as browser:
        await browser.confirm()
        started = time.monotonic()
        asked = await browser.connect()
        took = time.monotonic() - started
        waiting = tailscale.calls()[-2 if tailscale.calls()[-1]["arguments"][0] == "status" else -3]
        assert browser.kept() == {} and "pairing-offer" not in (await browser.get("/devices")).text
        tailscale.set(behave={})
        done = await browser.connect()

    assert (asked.status_code, step(asked)) == (409, Step.CONSENT) and f'href="{CONSENT}"' in asked.text and took < 20
    assert waiting["arguments"][:2] == ["serve", "--bg"] and not outlives(waiting["pid"])
    assert step(done) is Step.DONE


async def test_a_consent_tailscale_does_not_wait_for_is_the_same_link(tmp_path, tailscale):
    tailscale.set(behave={"serve": {"prints": f"To enable, visit:\n\n   {CONSENT}\n"}})
    async with serving(tmp_path) as browser:
        await browser.confirm()
        asked = await browser.connect()

    assert step(asked) is Step.CONSENT and f'href="{CONSENT}"' in asked.text


async def test_a_consent_link_to_another_host_is_not_shown(tmp_path, tailscale, monkeypatch):
    monkeypatch.setattr(phone_setup, "CHANGE_S", 3.0)
    tailscale.set(behave={"serve": {"prints": "visit https://login.tailscale.com.evil.example/f/serve\n", "never_ends": True}})
    async with serving(tmp_path) as browser:
        await browser.confirm()
        page = await browser.connect()

        assert step(page) is Step.NOT_PASSED and "evil" not in page.text and browser.kept() == {}


@pytest.mark.parametrize(
    ("behaves", "expected"),
    [
        ({"fails": DENIED}, Step.NO_RIGHTS),
        ({"fails": NEEDS_ROOT}, Step.NO_RIGHTS),
        ({"fails": "want to serve \"https\", but <b>port</b> 443 is busy, see http://evil.example/x"}, Step.NOT_PASSED),
        ({"prints": "done\n"}, Step.NOT_PASSED),
        ({"never_ends": True}, Step.NOT_PASSED),
    ],
    ids=["no rights", "not root", "fails", "says done and did nothing", "silent"],
)
async def test_a_change_serve_did_not_take_keeps_no_address_and_says_so(tmp_path, tailscale, monkeypatch, behaves, expected):
    monkeypatch.setattr(phone_setup, "CHANGE_S", 3.0)
    tailscale.set(behave={"serve": behaves})
    async with serving(tmp_path) as browser:
        await browser.confirm()
        started = time.monotonic()
        page = await browser.connect()

        assert (page.status_code, step(page)) == (409, expected)
        assert time.monotonic() - started < 12, "a change has its own time limit"
        assert "<b>port" not in page.text and "evil" not in page.text
        assert browser.kept() == {} and "pairing-offer" not in (await browser.get("/devices")).text
    assert not any(outlives(call["pid"]) for call in tailscale.calls())


async def test_a_change_that_ends_up_elsewhere_keeps_no_address_and_shows_what_stands(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        await browser.confirm()
        tailscale.set(behave={"serve": {"after_s": 1.5, "prints": "done\n"}})
        pressing = asyncio.create_task(browser.connect())
        while not tailscale.changes():
            await asyncio.sleep(0.02)
        tailscale.set(serve=web(("/", "http://127.0.0.1:3000")), behave={})
        page = await pressing

        assert step(page) is Step.TAKEN and "http://127.0.0.1:3000" in page.text and browser.kept() == {}


async def test_two_presses_at_once_do_one_thing(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        await browser.confirm()
        pages = await asyncio.gather(browser.connect(), browser.connect(), browser.connect())

    assert [step(page) for page in pages] == [Step.DONE] * 3
    assert len(tailscale.changes()) == 1


async def test_devices_are_answered_while_tailscale_takes_its_time(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        await browser.confirm()
        tailscale.set(behave={"serve": {"after_s": 3}})
        pressing = asyncio.create_task(browser.connect())
        while not tailscale.changes():
            await asyncio.sleep(0.02)
        async with httpx.AsyncClient(base_url=browser.sync, trust_env=False) as device:
            started = time.monotonic()
            answer = await device.get("/v1/hub", headers={"campuslife-contract": "1"})
            took = time.monotonic() - started
        still_running = not pressing.done()
        await pressing

    assert answer.status_code == 401 and "campuslife-hub-id" in answer.headers
    assert took < 1.5 and still_running


async def test_a_hub_that_stops_leaves_no_tailscale_behind(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        await browser.confirm()
        tailscale.set(behave={"serve": {"never_ends": True}})
        pressing = asyncio.create_task(browser.connect())
        while not tailscale.changes():
            await asyncio.sleep(0.02)
        started = time.monotonic()
    await asyncio.gather(pressing, return_exceptions=True)

    assert time.monotonic() - started < 15
    assert not any(outlives(call["pid"]) for call in tailscale.calls())


async def test_a_changed_name_is_noticed_and_said_on_the_page_and_on_devices(tmp_path, tailscale):
    async with serving(tmp_path, devices=DeviceSettings(OLD_URL)) as browser:
        unseen = await browser.get("/devices")
        page = await browser.get()
        noticed = await browser.get("/devices")
        await browser.confirm()
        done = await browser.connect()
        settled = await browser.get("/devices")

    assert "Add a device" in unseen.text
    assert step(page) is Step.NAME
    for shown in (page, noticed):
        assert OLD_URL in shown.text and URL in shown.text and "다시 연결" in shown.text
    assert "pairing-offer" not in noticed.text and 'href="/phone"' in noticed.text
    assert step(done) is Step.DONE and OLD_URL not in done.text and "전에 연결한 기기도" in done.text
    assert "전에 연결한 휴대폰에서는 오른쪽 위의 점 세 개(<strong>더보기</strong>)를 눌러 <strong>연결</strong>을 고르고" in done.text
    assert "전에 연결한 태블릿에서는 옆 목록의 <strong>Hub 연결</strong>을 고르고" in done.text
    assert "Add a device" in settled.text and OLD_URL not in settled.text


async def test_only_the_page_and_its_buttons_ask_tailscale(tmp_path, tailscale):
    async with serving(tmp_path, devices=DeviceSettings(OLD_URL)) as browser:
        for path in ("/", "/devices", "/jobs"):
            assert (await browser.get(path)).status_code == 200
        await browser.post("/devices/pairing-offer")

    assert tailscale.calls() == []


async def test_an_address_a_flag_gave_is_said_to_come_first_and_nothing_is_saved(tmp_path, tailscale):
    async with serving(tmp_path, devices=DeviceSettings(OLD_URL, public_url_given=True)) as browser:
        page, pressed = await browser.get(), await browser.connect()

        assert step(page) is step(pressed) is Step.ADDRESS_GIVEN and OLD_URL in page.text and URL in page.text
        assert browser.kept() == {} and tailscale.changes() == []
        assert "Add a device" in (await browser.get("/devices")).text


async def test_the_same_address_from_a_flag_is_no_obstacle(tmp_path, tailscale):
    async with serving(tmp_path, devices=DeviceSettings(URL, public_url_given=True)) as browser:
        await browser.confirm()
        done = await browser.connect()

        assert step(done) is Step.DONE and browser.kept() == {"public-url": URL}
        assert "전에 연결한 기기도" not in done.text


async def test_the_address_is_kept_beside_the_options_a_task_of_an_older_version_gave(tmp_path, tailscale, monkeypatch):
    scheduler = Scheduler(monkeypatch)
    async with serving(tmp_path) as browser:
        scheduler.tasks[autostart.TASK_NAME] = ["--root", str(browser.layout.root), "serve", "--trash-days", "365"]
        await browser.confirm()
        done = await browser.connect()

        assert step(done) is Step.DONE and browser.kept() == {"public-url": URL, "trash-days": 365}


async def test_an_address_that_cannot_be_saved_is_said_and_is_not_handed_out(tmp_path, tailscale, monkeypatch):
    scheduler = Scheduler(monkeypatch)
    async with serving(tmp_path) as browser:
        root = str(browser.layout.root)
        scheduler.tasks |= {"하나": ["--root", root, "serve", "--trash-days", "365"], "둘": ["--root", root, "serve"]}
        await browser.confirm()
        page = await browser.connect()
        again = await browser.get()

        assert (page.status_code, step(page)) == (409, Step.NOT_SAVED) and "작업 스케줄러" in page.text and "하나" in page.text
        assert not browser.layout.serve_settings.exists()
        assert "pairing-offer" not in (await browser.get("/devices")).text
        assert step(again) is Step.READY
        del scheduler.tasks["둘"]
        assert step(await browser.connect()) is Step.DONE


@pytest.mark.parametrize(
    ("error", "words"),
    [
        (serve_settings.SettingsBusy("busy"), "다른 프로그램이"), (serve_settings.SettingsUnusable("mend serve.json"), "설정 파일"),
        (OSError(28, "No space left on device"), "디스크"),
    ],
)
async def test_each_reason_an_address_is_not_saved_says_what_to_do(tmp_path, tailscale, monkeypatch, error, words):
    def fails(*args, **kwargs):
        raise error

    async with serving(tmp_path) as browser:
        await browser.confirm()
        monkeypatch.setattr(serve_settings, "change", fails)
        page = await browser.connect()

    assert step(page) is Step.NOT_SAVED and words in page.text


@pytest.mark.parametrize("path", ["/phone/name", "/phone/connect"])
async def test_a_change_comes_only_by_post_from_this_ui(tmp_path, tailscale, path):
    async with serving(tmp_path) as browser:
        await browser.confirm()
        asked = len(tailscale.calls())
        assert (await browser.client.get(path)).status_code == 405
        assert (await browser.client.post(path, data={"name": "x"})).status_code == 403
        assert (await browser.client.post(path, data={"name": "x"}, headers={"origin": "https://evil.example"})).status_code == 403
        browser.client.cookies.clear()
        assert (await browser.client.post(path, data={"name": "x"}, headers=browser.origin)).status_code == 401
        assert (await browser.client.get("/phone")).status_code == 401

    assert len(tailscale.calls()) == asked


async def test_the_sync_listener_has_no_such_page(tmp_path, tailscale):
    async with serving(tmp_path) as browser, httpx.AsyncClient(base_url=browser.sync, trust_env=False) as device:
        assert (await device.get("/phone")).status_code in (400, 404)
        assert (await device.post("/phone/connect")).status_code in (400, 404)

    assert tailscale.calls() == []


async def test_the_first_screen_leads_to_the_page_until_a_phone_can_connect(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        first = await browser.get("/")
        await browser.confirm()
        await browser.connect()
        later = await browser.get("/")

    assert "준비를 마쳐 주세요" in first.text and first.text.count('href="/phone"') == 2
    assert "준비를 마쳐 주세요" not in later.text and later.text.count('href="/phone"') == 1


def test_every_step_has_its_words():
    assert set(phone_admin.SHOWN) == set(Step)


async def test_status_says_the_ports_the_hub_listens_on(tmp_path):
    async with serving(tmp_path) as browser:
        status = (await browser.client.get("/api/status", auth=SIGNED)).json()

    assert status["ports"] == {"admin": browser.admin_port, "sync": browser.sync_port}


@pytest.mark.parametrize(
    "serve",
    [
        web(("/", FOLDER), port=8443),
        {"Services": {"svc:files": web(("/", FOLDER), name="files.tail1234.ts.net")}},
        {"Foreground": {"session-1": web(("/", FOLDER), port=8443)}},
        {"TCP": {"8443": {"TCPForward": "unix:/run/some.sock"}}},
    ],
    ids=["a folder", "a folder of a Service", "a folder from some window", "a Unix socket"],
)
async def test_where_windows_wants_an_administrator_the_page_says_the_line_and_goes_on_after_it(tmp_path, tailscale, serve):
    """Anything served from a folder makes tailscale refuse every change by one who is no administrator (fake_tailscale.NEEDS_ADMIN)."""
    tailscale.set(serve=serve)
    async with serving(tmp_path) as browser:
        assert step(await browser.confirm()) is Step.READY
        refused = await browser.connect()

        assert (refused.status_code, step(refused), browser.kept()) == (409, Step.NO_RIGHTS, {})
        assert tailscale.serve == serve
        line = f"tailscale serve --bg {browser.sync}"
        assert line in refused.text and "관리자 권한으로 실행" in refused.text and "tailscale serve reset" in refused.text

        tailscale.set(admin=True)
        ran = await asyncio.create_subprocess_exec(str(tailscale.program), *line.split()[1:], stdout=asyncio.subprocess.DEVNULL)
        assert await ran.wait() == 0
        tailscale.set(admin=False)

        assert step(await browser.get()) is Step.READY
        assert step(await browser.connect()) is Step.DONE and browser.kept() == {"public-url": URL}


async def test_a_user_who_may_not_ask_tailscale_is_not_sent_to_an_administrators_window(tmp_path, tailscale):
    tailscale.set(behave={"status --json": {"fails": f"{PIPE_DENIED}Access is denied."}})
    async with serving(tmp_path) as browser:
        page = await browser.get()

    assert step(page) is Step.NO_RIGHTS and "serve --bg" not in page.text and "Windows 사용자" in page.text


async def test_another_users_unattended_mode_is_named_as_that_user_has_to_end_it(tmp_path, tailscale):
    tailscale.set(behave={"status --json": {"fails": SERVER_MODE}})
    async with serving(tmp_path) as browser:
        page = await browser.get()

    assert step(page) is Step.KEPT_BY_ANOTHER and "Run unattended" in page.text


@pytest.mark.parametrize(
    ("then", "expected"),
    [
        ({"behave": {"status --json": {"never_ends": True}}}, Step.SILENT),
        ({"behave": {"serve status --json": {"never_ends": True}}}, Step.SILENT),
        ({"behave": {"status --json": {"prints": "?"}}}, Step.ODD),
        ({"behave": {"serve status --json": {"prints": "[]"}}}, Step.ODD),
        ({"behave": {"status --json": {"fails": NOT_RUNNING}}}, Step.NOT_RUNNING),
        ({"backend": "Stopped"}, Step.SWITCHED_OFF),
    ],
    ids=["silent", "serve silent", "odd", "serve odd", "fails", "switched off"],
)
async def test_when_it_cannot_be_seen_what_the_button_did_the_page_says_so_and_the_setting_stays_the_hubs(tmp_path, tailscale, monkeypatch, then, expected):
    monkeypatch.setattr(phone_setup, "ANSWER_S", 3.0)
    async with serving(tmp_path) as browser:
        await browser.confirm()
        tailscale.set(behave={"serve": {"then": then}})
        page = await browser.connect()

        assert (page.status_code, step(page), browser.kept()) == (409, expected, {})
        assert "켜졌을 수도 있습니다" in page.text and "바뀐 것은 없습니다" not in page.text
        assert tailscale.serve == web(("/", browser.sync))
        again = await browser.get()
        assert step(again) is expected and "바뀐 것은 없습니다" not in again.text
        first = browser.sync
    tailscale.set(behave={}, backend="Running")
    async with serving(tmp_path, create=False) as browser:
        assert browser.sync != first
        assert step(await browser.get()) is Step.READY
        assert step(await browser.connect()) is Step.DONE and tailscale.serve == web(("/", browser.sync))


async def test_a_change_that_fails_leaves_the_setting_before_it_the_hubs(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        await browser.confirm()
        assert step(await browser.connect()) is Step.DONE
        first = tailscale.serve
    for _ in range(2):
        async with serving(tmp_path, create=False) as browser:
            tailscale.set(behave={"serve": {"fails": "sending serve config: unexpected EOF"}})
            assert step(await browser.connect()) is Step.NOT_PASSED
            assert tailscale.serve == first
            assert step(await browser.get()) is Step.READY
    tailscale.set(behave={})
    async with serving(tmp_path, create=False) as browser:
        assert step(await browser.connect()) is Step.DONE and tailscale.serve == web(("/", browser.sync))
        assert json.loads(browser.layout.tailscale_setup.read_text(encoding="utf-8"))["passed"] == [{"name": NAME, "target": browser.sync}]


@pytest.mark.parametrize(
    ("behaves", "expected"),
    [({"fails": "sending serve config: unexpected EOF"}, Step.NOT_PASSED), ({"prints": f"To enable, visit:\n\n   {CONSENT}\n"}, Step.CONSENT)],
    ids=["fails", "consent"],
)
async def test_what_serve_was_seen_not_to_take_is_not_the_hubs_when_another_program_serves_it(tmp_path, tailscale, behaves, expected):
    async with serving(tmp_path) as browser:
        await browser.confirm()
        tailscale.set(behave={"serve": behaves})
        assert step(await browser.connect()) is expected and tailscale.serve == {}
        assert json.loads(browser.layout.tailscale_setup.read_text(encoding="utf-8"))["passed"] == []
        attempted = browser.sync
    somebodys = web(("/", attempted))
    tailscale.set(behave={}, serve=somebodys)
    async with serving(tmp_path, create=False) as browser:
        assert browser.sync != attempted
        assert step(await browser.connect()) is Step.TAKEN and tailscale.serve == somebodys


async def test_the_line_an_administrator_typed_after_the_refusal_is_the_hubs_on_the_next_port_too(tmp_path, tailscale):
    folder = web(("/", FOLDER), port=8443)
    tailscale.set(serve=folder)
    async with serving(tmp_path) as browser:
        await browser.confirm()
        assert step(await browser.connect()) is Step.NO_RIGHTS
        typed = web(("/", browser.sync))
    tailscale.set(serve={"TCP": {**folder["TCP"], **typed["TCP"]}, "Web": {**folder["Web"], **typed["Web"]}})
    async with serving(tmp_path, create=False) as browser:
        assert web(("/", browser.sync)) != typed
        assert step(await browser.get()) is Step.READY


async def test_a_record_that_cannot_be_narrowed_does_not_hide_what_is_to_be_done(tmp_path, tailscale, monkeypatch):
    written = []

    def full_after_one(path, *args):
        if written:
            raise OSError(28, "No space left on device")
        written.append(path)
        replace_whole(path, *args)

    async with serving(tmp_path) as browser:
        await browser.confirm()
        tailscale.set(behave={"serve": {"prints": f"To enable, visit:\n\n   {CONSENT}\n"}})
        monkeypatch.setattr(phone_setup, "replace_whole", full_after_one)
        page = await browser.connect()

    assert step(page) is Step.CONSENT and len(written) == 1


async def test_nothing_is_passed_that_could_not_be_kept_in_mind_first(tmp_path, tailscale, monkeypatch):
    def full(*args):
        raise OSError(28, "No space left on device")

    async with serving(tmp_path) as browser:
        await browser.confirm()
        monkeypatch.setattr(phone_setup, "replace_whole", full)
        page = await browser.connect()

        assert (page.status_code, step(page)) == (409, Step.NOT_SAVED) and "디스크" in page.text and "연결은 켰지만" not in page.text
    assert tailscale.changes() == [] and tailscale.serve == {}


@pytest.mark.parametrize(
    ("behave", "press"),
    [
        ({"status --json": {"prints": "x" * 1000, "times": 5000, "fails": ""}}, False),
        ({"status --json": {"prints": "x" * 1000, "times": 250, "fails": ""}}, False),
        ({"serve": {"prints": "https://" * 1000, "times": 5000, "never_ends": True}}, True),
        ({"serve": {"prints": "https://" * 1000, "times": 30, "fails": ""}}, True),
    ],
    ids=["past the bound", "the words of a failure", "links past the bound", "links"],
)
async def test_devices_are_answered_while_tailscale_prints_megabytes_without_a_blank(tmp_path, tailscale, behave, press):
    async with serving(tmp_path) as browser, httpx.AsyncClient(base_url=browser.sync, trust_env=False, timeout=60) as device:
        await browser.confirm()
        tailscale.set(behave=behave)
        asking, longest = asyncio.create_task(browser.connect() if press else browser.get()), 0.0
        while not asking.done():
            started = time.monotonic()
            assert (await device.get("/v1/hub", headers={"campuslife-contract": "1"})).status_code == 401
            longest = max(longest, time.monotonic() - started)
        page = await asking

    assert longest < 1.5 and step(page) in (Step.ODD, Step.NOT_RUNNING, Step.NOT_PASSED) and "<ol>" in page.text


async def test_devices_are_answered_while_a_folder_on_path_does_not_answer(tmp_path, tailscale, monkeypatch):
    released, isfile = threading.Event(), os.path.isfile

    def held(path):
        if "gone-share" in str(path):
            released.wait(5)
            return False
        return isfile(path)

    monkeypatch.setenv("PATH", os.pathsep.join([str(tmp_path / "gone-share"), os.environ["PATH"]]))
    async with serving(tmp_path) as browser, httpx.AsyncClient(base_url=browser.sync, trust_env=False, timeout=60) as device:
        monkeypatch.setattr(os.path, "isfile", held)
        asking, started = asyncio.create_task(browser.get()), time.monotonic()
        await asyncio.sleep(0.2)
        assert (await device.get("/v1/hub", headers={"campuslife-contract": "1"})).status_code == 401
        waited = time.monotonic() - started
        assert not asking.done()
        released.set()
        page = await asking

    assert waited < 2 and step(page) is Step.NAME


@pytest.mark.parametrize(
    ("state", "expected"),
    [({"backend": "x" * 200_000}, Step.ODD), ({"version": "1.50." + "1" * 200_000}, Step.TOO_OLD)],
    ids=["the state", "the version"],
)
async def test_a_long_word_in_an_answer_is_cut_and_devices_are_answered_meanwhile(tmp_path, tailscale, state, expected):
    tailscale.set(**state)
    async with serving(tmp_path) as browser:
        asking, longest = asyncio.create_task(browser.get()), 0.0
        while not asking.done():
            started = time.monotonic()
            await asyncio.sleep(0.005)
            longest = max(longest, time.monotonic() - started)
        page = await asking

    assert step(page) is expected and len(page.text) < 10_000 and longest < 1


async def test_https_or_magicdns_switched_off_later_is_not_done(tmp_path, tailscale):
    async with serving(tmp_path, devices=DeviceSettings(URL)) as browser:
        tailscale.set(serve=web(("/", browser.sync)), https=False)
        assert step(await browser.confirm()) is Step.HTTPS
        tailscale.set(https=True, magicdns=False)
        assert step(await browser.get()) is Step.MAGICDNS
        tailscale.set(magicdns=True)
        assert step(await browser.get()) is Step.DONE


async def test_https_for_another_name_only_is_not_on(tmp_path, tailscale):
    tailscale.set(cert_domains=["other.tail1234.ts.net"])
    async with serving(tmp_path) as browser:
        assert step(await browser.confirm()) is Step.HTTPS


OLD_TARGET = "http://127.0.0.1:8730"


@pytest.mark.parametrize(
    "serve", [{"Foreground": {"session-1": web(("/", OLD_TARGET))}}, web(("/", OLD_TARGET), ("/files", "http://127.0.0.1:3001"))],
    ids=["from some window", "with a path beside it"],
)
async def test_our_earlier_target_from_a_window_or_with_company_is_not_ours_to_replace(tmp_path, tailscale, serve):
    tailscale.set(serve=serve)
    async with serving(tmp_path) as browser:
        browser.layout.tailscale_setup.write_text(json.dumps({"confirmed_name": NAME, "passed": [{"name": NAME, "target": OLD_TARGET}]}))
        assert step(await browser.connect()) is Step.TAKEN
    assert tailscale.changes() == [] and tailscale.serve == serve


async def test_a_session_in_some_window_over_the_hubs_own_setting_is_not_the_hubs(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        await browser.confirm()
        assert step(await browser.connect()) is Step.DONE
        tailscale.set(serve={**tailscale.serve, "Foreground": {"session-1": web(("/", browser.sync))}})
        assert step(await browser.get()) is Step.TAKEN


async def test_the_same_target_under_this_name_is_not_ours_for_what_was_passed_under_another(tmp_path, tailscale):
    before, now = web(("/", OLD_TARGET), name="old.tail1234.ts.net"), web(("/", OLD_TARGET))
    tailscale.set(serve={"TCP": now["TCP"], "Web": {**before["Web"], **now["Web"]}})
    async with serving(tmp_path) as browser:
        passed = [{"name": "old.tail1234.ts.net", "target": OLD_TARGET}]
        browser.layout.tailscale_setup.write_text(json.dumps({"confirmed_name": NAME, "passed": passed}))
        assert step(await browser.connect()) is Step.TAKEN
    assert tailscale.changes() == []


async def test_another_path_to_the_sync_port_beside_the_hubs_own_setting_is_left_alone(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        await browser.confirm()
        assert step(await browser.connect()) is Step.DONE
        both, changes = web(("/", browser.sync), ("/files", browser.sync)), tailscale.changes()
        tailscale.set(serve=both)
        assert step(await browser.connect()) is Step.TAKEN
        beside = web(("/files", browser.sync))
        tailscale.set(serve=beside)
        assert step(await browser.connect()) is Step.TAKEN
    assert tailscale.serve == beside and tailscale.changes() == changes


@pytest.mark.parametrize("passed", [[{"name": [], "target": "x"}], [{"name": NAME, "target": {}}]], ids=["name", "target"])
async def test_a_record_with_other_kinds_in_it_makes_nothing_the_hubs(tmp_path, tailscale, passed):
    async with serving(tmp_path) as browser:
        browser.layout.tailscale_setup.write_text(json.dumps({"confirmed_name": NAME, "passed": passed}))
        page = await browser.get()

    assert page.status_code == 200 and step(page) is Step.READY


async def test_an_exposed_admin_port_is_not_said_to_be_somebody_elses_when_the_hub_passed_it(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        target = f"http://127.0.0.1:{browser.admin_port}"
        browser.layout.tailscale_setup.write_text(json.dumps({"confirmed_name": NAME, "passed": [{"name": NAME, "target": target}]}))
        tailscale.set(serve=web(("/", target)))
        page = await browser.get()

    assert step(page) is Step.ADMIN_EXPOSED
    assert "여기서 지우지 않습니다" in page.text and "만든 설정이 아니" not in page.text and "이 설정을 넣은 사람" not in page.text


async def test_what_is_served_is_shown_escaped(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        tailscale.set(serve=web(("/<i>p", "http://127.0.0.1:3000/<b>t")))
        taken = await browser.get()
        tailscale.set(serve={"Services": {"svc:<u>s": {"TCP": {"80": {"TCPForward": f"127.0.0.1:{browser.admin_port}"}}}}})
        exposed = await browser.get()

    assert step(taken) is Step.TAKEN and "/<i>p" in unescape(taken.text) and "/<b>t" in unescape(taken.text)
    assert step(exposed) is Step.ADMIN_EXPOSED and "svc:<u>s" in unescape(exposed.text)
    assert not any(tag in taken.text + exposed.text for tag in ("<i>", "<b>", "<u>"))


async def test_a_login_link_and_a_version_are_shown_escaped(tmp_path, tailscale):
    async with serving(tmp_path) as browser:
        tailscale.set(backend="NeedsLogin", auth_url='https://login.tailscale.com/a/1"onclick="x')
        login = await browser.get()
        tailscale.set(backend="Running", version="1.50.1<b>v")
        old = await browser.get()

    assert step(login) is Step.SIGN_IN and 'a/1"onclick="x' in unescape(login.text) and '"onclick' not in login.text
    assert step(old) is Step.TOO_OLD and "1.50.1<b>v" in unescape(old.text) and "<b>" not in old.text


async def test_funnel_of_a_session_in_some_window_stops_the_page_too(tmp_path, tailscale):
    session = {**web(("/", "http://127.0.0.1:3000"), port=8443), "AllowFunnel": {f"{NAME}:8443": True}}
    tailscale.set(serve={"Foreground": {"session-1": session}})
    async with serving(tmp_path) as browser:
        assert step(await browser.get()) is Step.FUNNEL_ON


@pytest.mark.skipif(sys.platform == "win32" or os.geteuid() == 0, reason="test_tailscale_tool locks one on Windows")
async def test_a_locked_folder_on_path_does_not_keep_the_page_from_opening(tmp_path, tailscale, monkeypatch):
    locked = tmp_path / "locked"
    locked.mkdir(mode=0)
    monkeypatch.setenv("PATH", os.pathsep.join([str(locked), os.environ["PATH"]]))
    async with serving(tmp_path) as browser:
        assert step(await browser.get()) is Step.NAME
