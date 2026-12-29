"""Getting a phone to the Hub through Tailscale (#286, D46): what is left to do on this PC, and doing the Hub's part.

look() asks tailscale anew each time and names the one Step that comes next. connect() has `tailscale serve` pass https on
443 to the sync listener this Hub listens on, and nothing else, then looks again; only when tailscale_check.judge accepts what
serve holds then is the address kept, for this run and the next. What something else serves is never replaced.

tailscale.json in the data root keeps the two things tailscale cannot tell: the name the person agreed to have in public
logs for good, and what connect() passed, by which an earlier setting is known to be the Hub's own. Losing the file only
means being asked again, and a setting left alone. tailscale is asked when the page is opened or a button on it pressed, and
at no other time (D23).
"""

from __future__ import annotations

import asyncio
import json
import re
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, replace
from enum import StrEnum, auto
from pathlib import Path
from typing import TYPE_CHECKING

from . import serve_settings, tailscale_check, tailscale_tool, task_settings
from .autostart import AutostartFailed
from .files import replace_whole
from .serve_settings import Refused, SettingsBusy, SettingsUnusable
from .tailscale_check import SERVE_STATUS, STATUS, Entry
from .tailscale_tool import DidNotAnswer, Failed, NotInstalled, OddAnswer, TailscaleUnavailable, tailscale_link

if TYPE_CHECKING:
    from .admin import Admin

ANSWER_S = tailscale_tool.ANSWER_S
CHANGE_S = 30.0
"""A change may ask Tailscale's servers whether this tailnet may use https first."""
FIRST_WITH_BG = (1, 52)
"""`tailscale serve --bg TARGET` is there since 1.52 (https://tailscale.com/docs/features/tailscale-serve)."""


class Step(StrEnum):
    """What comes next. Those up to TAKEN stop the page until something outside the Hub is settled."""

    NOT_INSTALLED = auto()
    NOT_RUNNING = auto()
    USED_BY_ANOTHER = auto()
    NO_RIGHTS = auto()
    SILENT = auto()
    ODD = auto()
    TOO_OLD = auto()
    SIGN_IN = auto()
    SWITCHED_OFF = auto()
    STARTING = auto()
    WAITS_FOR_APPROVAL = auto()
    ADMIN_EXPOSED = auto()
    FUNNEL_ON = auto()
    ADDRESS_GIVEN = auto()
    TAKEN = auto()
    NAME = auto()
    MAGICDNS = auto()
    HTTPS = auto()
    READY = auto()
    CONSENT = auto()
    NOT_PASSED = auto()
    NOT_SAVED = auto()
    DONE = auto()


BACKEND = {
    "NoState": Step.STARTING, "Starting": Step.STARTING, "NeedsLogin": Step.SIGN_IN, "NeedsMachineAuth": Step.WAITS_FOR_APPROVAL,
    "Stopped": Step.SWITCHED_OFF,
}
"""By the ipn.State tailscale names, all but Running."""


@dataclass(frozen=True)
class Found:
    step: Step
    said: str = ""
    """The words of whoever failed, as they gave them."""
    link: str | None = None
    """Where Tailscale wants the person to go; always to one of its own hosts."""
    name: str | None = None
    served: bool = False
    """Whether serve passes what the Hub needs and nothing it must not."""
    https_on: bool = False
    in_use: bool = False
    """Whether serve answers https under this name already, so there is a certificate for it, or soon will be."""
    entries: tuple[Entry, ...] = ()
    """What serve does that stands in the way."""
    address: str | None = None
    """The public_url pairing hands out now."""
    failure: str = ""
    """The name of the exception that kept the address from being saved."""

    @property
    def url(self) -> str | None:
        return f"https://{self.name}" if self.name else None

    @property
    def moved(self) -> bool:
        """Whether this PC has another name than the one its devices were given."""
        return self.url is not None and self.address is not None and self.address != self.url


@dataclass
class Phone:
    """What the page keeps while the Hub runs."""

    connecting: asyncio.Task[Found] | None = None
    seen: str | None = None
    """The address this PC had by its Tailscale name when the page last looked."""


@dataclass(frozen=True)
class Settled:
    """What tailscale.json holds."""

    confirmed: str | None = None
    passed: tuple[str, str] | None = None
    """The name and the target connect() last had serve take."""

    @classmethod
    def read(cls, path: Path) -> Settled:
        """What the file holds; nothing when it is missing or holds something else, as the person is then asked again."""
        try:
            held = json.loads(path.read_text(encoding="utf-8"))
            confirmed, passed = held.get("confirmed_name"), held.get("passed") or {}
            pair = (passed.get("name"), passed.get("target"))
        except (OSError, ValueError, AttributeError, RecursionError):
            return cls()
        return cls(confirmed if isinstance(confirmed, str) else None, pair if all(isinstance(part, str) for part in pair) else None)

    def write(self, path: Path) -> None:
        held: dict[str, object] = {"confirmed_name": self.confirmed}
        if self.passed is not None:
            held["passed"] = dict(zip(("name", "target"), self.passed, strict=True))
        replace_whole(path, (json.dumps(held, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))


def confirm(admin: Admin, name: str) -> None:
    """Keep that the person agreed to name; it counts only while this PC has that name."""
    path = admin.core.layout.tailscale_setup
    replace(Settled.read(path), confirmed=name).write(path)


def _step_of(error: TailscaleUnavailable) -> Found:
    if isinstance(error, NotInstalled):
        return Found(Step.NOT_INSTALLED)
    if isinstance(error, DidNotAnswer):
        return Found(Step.SILENT, str(error))
    if not isinstance(error, Failed):
        return Found(Step.ODD, str(error))
    # tailscale says its own words in English everywhere; those of Windows are in its language.
    said = error.said.casefold()
    if "already in use" in said:
        return Found(Step.USED_BY_ANOTHER, error.said)
    if any(words in said for words in ("access denied", "access is denied", "permission denied", "액세스가 거부")):
        return Found(Step.NO_RIGHTS, error.said)
    return Found(Step.NOT_RUNNING, error.said)


def _too_old(status: Mapping) -> bool:
    version = re.match(r"(\d+)\.(\d+)", status.get("Version") or "")
    return version is not None and tuple(map(int, version.groups())) < FIRST_WITH_BG


async def look(admin: Admin) -> Found:
    """What tailscale answers now, and the step that comes next by it."""
    try:
        found = await _look(admin)
    except TailscaleUnavailable as error:
        return _step_of(error)
    if found.url is not None:
        admin.phone.seen = found.url
    return found


async def _look(admin: Admin) -> Found:
    status = tailscale_check.read_status(await tailscale_tool.ask(STATUS, timeout_s=ANSWER_S))
    if _too_old(status):
        return Found(Step.TOO_OLD, status["Version"])
    backend = status.get("BackendState")
    if backend != "Running":
        auth_url = status.get("AuthURL") or ""
        return Found(BACKEND.get(backend, Step.ODD), f"BackendState {backend}", auth_url if tailscale_tool.is_tailscale_link(auth_url) else None)
    name = tailscale_check.own_name(status)
    if name is None:
        return Found(Step.STARTING)
    try:
        url = serve_settings.hub_url(f"https://{name}")
    except Refused as error:
        raise OddAnswer(str(error)) from None
    serve = tailscale_check.read_serve(await tailscale_tool.ask(SERVE_STATUS, timeout_s=ANSWER_S))

    settings, settled, sync = admin.device_settings, Settled.read(admin.core.layout.tailscale_setup), tailscale_check.sync_target(admin.sync_port)
    # A session in some window ends with it, and serve lets no lasting setting take its place.
    others = tailscale_check.not_ours_on_443(serve, name, sync) or [
        entry for entry in tailscale_check.entries(serve) if entry.foreground and entry.port == "443" and entry.site == name
    ]
    verdict = tailscale_check.judge(serve, status, sync_port=admin.sync_port, admin_port=admin.admin_port, public_url=None)
    magicdns = (status.get("CurrentTailnet") or {}).get("MagicDNSEnabled") is not False
    found = Found(
        Step.READY, name=name, served=verdict.ok and not others, https_on=name in (status.get("CertDomains") or ()),
        in_use=any(entry.port == "443" and entry.site == name for entry in tailscale_check.entries(serve)), address=settings.public_url,
    )
    if exposed := tailscale_check.reaching(serve, admin.admin_port):
        return replace(found, step=Step.ADMIN_EXPOSED, entries=tuple(exposed))
    if tailscale_check.funnel_is_on(serve):
        return replace(found, step=Step.FUNNEL_ON)
    if settings.public_url_given and settings.public_url != url:
        return replace(found, step=Step.ADDRESS_GIVEN)
    if others and not _passed_by_us(others, settled, name):
        return replace(found, step=Step.TAKEN, entries=tuple(others))
    if found.served and found.https_on and magicdns and settings.public_url == url:
        return replace(found, step=Step.DONE)
    if settled.confirmed != name:
        return replace(found, step=Step.NAME)
    if not magicdns:
        return replace(found, step=Step.MAGICDNS)
    return found if found.https_on else replace(found, step=Step.HTTPS)


def _passed_by_us(entries: Sequence[Entry], settled: Settled, name: str) -> bool:
    """Whether entries are the one connect() had serve take under name, and nothing beside it."""
    if settled.passed is None or settled.passed[0] != name:
        return False
    return [(entry.site, entry.path, entry.target, entry.foreground) for entry in entries] == [(name, "/", settled.passed[1], False)]


async def connect(admin: Admin) -> Found:
    """Do what READY waits for: pass the sync port to serve and keep the address. What comes back says how it stands then.
    Whoever asks while it runs gets the same answer; the Hub's stop cancels it, and with it the program it runs."""
    phone = admin.phone
    if phone.connecting is None or phone.connecting.done():
        phone.connecting = asyncio.create_task(_connect(admin))
    return await phone.connecting


async def _connect(admin: Admin) -> Found:
    before = await look(admin)
    if before.step is not Step.READY:
        return before
    if before.served:
        return await _keep(admin, before)
    target = tailscale_check.sync_target(admin.sync_port)
    link, trouble = None, None
    try:
        link = tailscale_link(await tailscale_tool.ask(["serve", "--bg", target], timeout_s=CHANGE_S, enough=lambda said: tailscale_link(said) is not None))
    except TailscaleUnavailable as error:
        trouble = _step_of(error)
    after = await look(admin)
    if after.step in (Step.READY, Step.DONE) and after.served:
        return await _keep(admin, after, passed=target)
    if after.step is not Step.READY:
        return after
    if link is not None:
        return replace(after, step=Step.CONSENT, link=link)
    if trouble is not None and trouble.step is Step.NO_RIGHTS:
        return replace(after, step=Step.NO_RIGHTS, said=trouble.said)
    return replace(after, step=Step.NOT_PASSED, said=trouble.said if trouble is not None else "")


async def _keep(admin: Admin, found: Found, *, passed: str | None = None) -> Found:
    """Keep the address of found for the next runs and, unless a flag gave it, for this one."""
    layout = admin.core.layout

    def write() -> None:
        if passed is not None:
            replace(Settled.read(layout.tailscale_setup), passed=(found.name, passed)).write(layout.tailscale_setup)
        task_settings.settle(layout, given={"public-url": found.url})

    try:
        await asyncio.to_thread(write)
    except (SettingsBusy, SettingsUnusable, AutostartFailed, OSError) as error:
        return replace(found, step=Step.NOT_SAVED, said=str(error), failure=type(error).__name__)
    admin.device_settings = replace(admin.device_settings, public_url=found.url)
    return replace(found, step=Step.DONE)
