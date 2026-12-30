"""휴대폰 연결 on the admin listener (#286 decision 8, D46): the page that gets a phone to the Hub without a command.

- GET /phone: asks tailscale how things stand and shows the one thing to do next (phone_setup.Step), with 다시 확인.
- POST /phone/name: the person agrees to the name shown, for that name only.
- POST /phone/connect: passes the sync port to tailscale serve and keeps the address; the page then says how it stands.

Every word tailscale said is escaped, its links are left out of them, and a link of its is offered only when it goes to
one of Tailscale's own hosts (tailscale_tool.LINK_HOSTS).
"""

from __future__ import annotations

import re
from collections.abc import Callable, Sequence
from html import escape
from typing import TYPE_CHECKING

from fastapi import APIRouter, Request
from fastapi.responses import RedirectResponse, Response

from . import phone_setup, tailscale_check
from .admin_page import page
from .item_form import hidden
from .phone_setup import Found, Step
from .tailscale_check import Entry

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()

PATH = "/phone"
TITLE = "휴대폰 연결"
DOWNLOAD = "https://tailscale.com/download/windows"
DNS_PAGE = "https://console.tailscale.com/admin/dns"
MACHINES_PAGE = "https://console.tailscale.com/admin/machines"
SAID_CHARS = 600
VERSION_CHARS = 60
AGAIN = f'<form method="get" action="{PATH}"><p><button>다시 확인</button></p></form>'
NOT_READY = f'휴대폰 연결 준비가 아직 끝나지 않아 장치를 추가할 수 없습니다. <a href="{PATH}">휴대폰 연결</a>에서 준비를 마쳐 주세요.'
"""Said wherever adding a device needs the address the page keeps."""


def _admin(request: Request) -> Admin:
    return request.app.state.admin


def _link(url: str, text: str) -> str:
    return f'<a href="{escape(url)}" target="_blank" rel="noopener noreferrer">{escape(text)}</a>'


def _p(*sentences: str) -> str:
    return f"<p>{' '.join(sentences)}</p>"


def _steps(*items: str) -> str:
    return "<ol>" + "".join(f"<li>{item}</li>" for item in items) + "</ol>"


def _said(words: str, by: str = "Tailscale이 답한 말") -> str:
    """The words of a program, for a person to look up or pass on; its links are left out."""
    # Word by word: a pattern that may start anywhere in a word takes a time that grows with its square.
    kept = re.sub(r"\S+", lambda word: "(주소 생략)" if "://" in word[0] else word[0], words).strip()
    return f"<p><small>{by}:</small></p><pre><small>{escape(kept[:SAID_CHARS])}</small></pre>" if kept else ""


def moved_warning(old: str, new: str) -> str:
    """What another name of this PC means for the devices that have the old address."""
    return (
        '<div class="warning" lang="ko">'
        + _p(
            f"이 PC의 Tailscale 이름이 바뀌었습니다. 전에 연결한 기기는 옛 주소 <code>{escape(old)}</code>로 이 PC를 찾기 때문에 지금은 닿지 못합니다.",
            f"새 주소는 <code>{escape(new)}</code>입니다. 기기에 적거나 녹음한 것은 기기에 그대로 있습니다.",
        )
        + "<p>둘 중 하나를 고르세요.</p><ul>"
        f"<li>{_link(MACHINES_PAGE, 'Tailscale 관리 화면의 Machines')}에서 이름을 전과 같게 되돌립니다. 그러면 기기에서 할 일이 없습니다.</li>"
        "<li>새 이름을 씁니다. 휴대폰 연결 화면을 끝까지 마친 뒤, 기기마다 '장치 추가'로 다시 연결합니다. 기기에 남아 있던 것은 다시 연결하면 보내집니다. "
        "Devices에 남은 그 기기의 옛 항목은 Revoke를 누릅니다.</li></ul></div>"
    )


def _entry(entry: Entry) -> str:
    if entry.site is not None:
        where = f"https://{entry.site}{'' if entry.port == '443' else f':{entry.port}'}{entry.path}"
        target = entry.target or "폴더나 글, 다른 주소"
    else:
        where, target = f"포트 {entry.port}", entry.target or "HTTPS가 아닌 연결"
    notes = [f"Tailscale Service {entry.service}"] if entry.service else []
    notes += ["명령 창에서 실행 중"] if entry.foreground else []
    return f"<li><code>{escape(where)}</code> → <code>{escape(target)}</code>{f' ({escape(", ".join(notes))})' if notes else ''}</li>"


def _entries(entries: Sequence[Entry]) -> str:
    return f"<ul>{''.join(map(_entry, entries))}</ul>"


OPEN_TAILSCALE = (
    "시작 메뉴에서 <strong>Tailscale</strong>을 찾아 엽니다. 이미 열려 있으면 화면 오른쪽 아래 시계 옆의 Tailscale 아이콘을 누릅니다. "
    "아이콘이 안 보이면 그 옆의 위쪽 화살표(^)를 누릅니다."
)


def _not_installed(found: Found, target: str) -> tuple[str, str]:
    return "Tailscale을 설치하세요", (
        _p(
            "Tailscale은 내 기기끼리만 통하는 비밀 통로를 만들어 주는 무료 프로그램입니다.",
            "휴대폰이 집 밖에서도 이 PC의 CampusLife에 안전하게 닿으려면 이 PC와 휴대폰에 모두 있어야 합니다.",
        )
        + _steps(f"{_link(DOWNLOAD, 'Tailscale 공식 내려받기 화면')}을 엽니다.", "내려받은 파일을 실행해 설치합니다.", "설치가 끝나면 이 화면으로 돌아와 '다시 확인'을 누릅니다.")
    )


def _not_running(found: Found, target: str) -> tuple[str, str]:
    return "Tailscale을 켜세요", (
        _p("이 PC에 Tailscale이 있지만 돌고 있지 않거나 답하지 못했습니다.")
        + _steps(OPEN_TAILSCALE, "그래도 같으면 PC를 다시 시작한 뒤 다시 해 보세요.")
        + _said(found.said)
    )


def _used_by_another(found: Found, target: str) -> tuple[str, str]:
    return "다른 Windows 사용자가 Tailscale을 쓰고 있습니다", (
        _p("이 PC의 다른 Windows 사용자가 Tailscale을 쓰는 동안에는 여기서 준비할 수 없습니다.")
        + _steps("그 사용자로 전환해 Windows에서 로그아웃합니다. 화면만 잠그면 계속 쓰는 것으로 남습니다.", "이 사용자로 돌아와 Tailscale을 열고 로그인합니다.")
        + _said(found.said)
    )


def _kept_by_another(found: Found, target: str) -> tuple[str, str]:
    return "다른 Windows 사용자가 Tailscale을 늘 켜 두었습니다", (
        _p(
            "이 PC의 다른 Windows 사용자가 Tailscale을 무인 모드(Run unattended)로 켜 두었습니다.",
            "그러면 그 사용자가 로그아웃해도, PC를 다시 시작해도 다른 사용자는 Tailscale을 쓸 수 없습니다. 그 사용자가 꺼야 합니다.",
        )
        + _steps(
            "그 사용자로 Windows에 로그인합니다.",
            "화면 오른쪽 아래 시계 옆의 Tailscale 아이콘을 눌러 <strong>Preferences</strong>에서 <strong>Run unattended</strong>의 체크를 끕니다.",
            "그 사용자를 Windows에서 로그아웃합니다.", "이 사용자로 돌아와 Tailscale을 열고 로그인합니다.",
        )
        + _said(found.said)
    )


def _no_rights(found: Found, target: str) -> tuple[str, str]:
    if found.name is None:
        return "이 사용자는 Tailscale을 쓸 수 없습니다", (
            _p("Windows가 지금 쓰는 사용자에게 이 PC의 Tailscale을 열어 주지 않았습니다.")
            + _steps(
                "Tailscale을 설치하고 로그인한 Windows 사용자로 CampusLife를 엽니다.",
                f"같은 사용자인데도 이 화면이 나오면 {_link(DOWNLOAD, 'Tailscale 공식 내려받기 화면')}에서 받아 다시 설치하고 PC를 다시 시작합니다.",
            )
            + _said(found.said)
        )
    return "관리자 권한이 한 번 필요합니다", (
        _p(
            "이 PC가 이미 Tailscale로 폴더를 내놓고 있으면, Tailscale은 다른 설정을 더할 때도 Windows 관리자 권한을 요구합니다.",
            "CampusLife는 관리자 권한 없이 돌기 때문에 켜지 못했습니다. 주소는 저장하지 않았습니다.",
        )
        + _steps(
            "시작 메뉴에서 <strong>터미널</strong>을 오른쪽 단추로 눌러 <strong>관리자 권한으로 실행</strong>을 고릅니다.",
            f"다음 한 줄을 넣고 Enter를 누릅니다.<br><code>tailscale serve --bg {escape(target)}</code>",
            "이 화면으로 돌아와 '다시 확인'을 누르고, 나오는 단추를 누릅니다.",
        )
        + _p(
            "관리자 권한으로 열 때 다른 사용자의 암호를 물으면 이 방법은 듣지 않습니다. Tailscale은 지금 쓰는 사용자의 말만 듣습니다. 그때는 내놓은 폴더를 끄고 다시 해 보세요.",
            "다음 명령은 관리자 권한이 필요 없고, 이 PC가 Tailscale로 내놓은 것을 모두 지웁니다.",
        )
        + "<p><code>tailscale serve reset</code></p>"
        + _said(found.said)
    )


def _silent(found: Found, target: str) -> tuple[str, str]:
    return "Tailscale이 답하지 않습니다", (
        _p("Tailscale이 정해 둔 시간 안에 답하지 않아 기다리기를 멈췄습니다.")
        + _steps("잠시 뒤 '다시 확인'을 누릅니다.", "그래도 같으면 PC를 다시 시작한 뒤 다시 해 보세요.")
        + _said(found.said, "멈춘 곳")
    )


def _odd(found: Found, target: str) -> tuple[str, str]:
    return "Tailscale의 답을 이해하지 못했습니다", (
        _p("이 PC의 Tailscale이 CampusLife가 아는 것과 다르게 답했습니다.")
        + _steps(f"{_link(DOWNLOAD, 'Tailscale 공식 내려받기 화면')}에서 새 버전을 받아 설치합니다.", "그래도 같으면 CampusLife도 최신 버전으로 설치합니다.")
        + _said(found.said, "받은 답")
    )


def _too_old(found: Found, target: str) -> tuple[str, str]:
    return "Tailscale을 새 버전으로 바꾸세요", (
        _p(f"이 PC의 Tailscale은 버전 <code>{escape(found.said[:VERSION_CHARS])}</code>입니다. 휴대폰 연결에는 1.52 이상이 필요합니다.")
        + _steps(f"{_link(DOWNLOAD, 'Tailscale 공식 내려받기 화면')}을 엽니다.", "내려받은 파일을 실행합니다. 로그인과 설정은 그대로 남습니다.")
    )


def _sign_in(found: Found, target: str) -> tuple[str, str]:
    here = f"{_link(found.link, '이 로그인 화면')}을 열거나, Tailscale" if found.link else "Tailscale"
    return "Tailscale에 로그인하세요", (
        _p("Tailscale이 이 PC에 있지만 아직 로그인하지 않았습니다.")
        + _steps(
            OPEN_TAILSCALE, f"{here}에서 <strong>Log in</strong>을 누르고, 열린 브라우저에서 Google이나 Microsoft 같은 계정으로 로그인합니다.",
            "어느 계정인지 기억해 두세요. 휴대폰에서도 같은 계정으로 로그인해야 합니다.",
        )
    )


def _switched_off(found: Found, target: str) -> tuple[str, str]:
    return "Tailscale 연결을 켜세요", _p("Tailscale에 로그인되어 있지만 연결이 꺼져 있습니다.") + _steps(OPEN_TAILSCALE, "<strong>Connect</strong>를 누르거나 연결 스위치를 켭니다.")


def _starting(found: Found, target: str) -> tuple[str, str]:
    return "Tailscale이 연결하는 중입니다", _p("보통 몇 초면 끝납니다. 인터넷에 연결되어 있는지 보고, 잠시 뒤 '다시 확인'을 누르세요.")


def _waits_for_approval(found: Found, target: str) -> tuple[str, str]:
    return "이 PC가 승인을 기다리고 있습니다", (
        _p("이 Tailscale 네트워크는 새 기기를 관리자가 승인해야 쓸 수 있습니다.")
        + _steps(f"{_link(MACHINES_PAGE, 'Tailscale 관리 화면의 Machines')}에서 이 PC를 찾아 승인합니다. 내가 관리자가 아니면 관리자에게 부탁합니다.")
    )


def _admin_exposed(found: Found, target: str) -> tuple[str, str]:
    return "이 관리 화면이 네트워크에 나가 있습니다", (
        '<p class="warning">Tailscale이 지금 보고 있는 이 관리 화면의 포트를 다른 기기에 열어 두었습니다. 이 포트는 이 PC 밖으로 나가면 안 되므로, 먼저 꺼야 합니다.</p>'
        + _entries(found.entries)
        + _p("CampusLife는 이 설정을 여기서 지우지 않습니다. 이 설정을 쓰는 프로그램이나 사람이 있으면 그쪽에서 끄세요. 필요 없는 것이면 시작 메뉴의 <strong>터미널</strong>에 다음을 넣습니다.",
             "이 명령은 이 PC가 Tailscale로 내놓은 것을 모두 지웁니다.")
        + "<p><code>tailscale serve reset</code></p>"
    )


def _funnel_on(found: Found, target: str) -> tuple[str, str]:
    return "Funnel을 먼저 끄세요", (
        _p("이 PC에 Tailscale <strong>Funnel</strong>이 켜져 있습니다. Funnel은 이 PC가 내놓은 것을 인터넷의 누구에게나 엽니다. CampusLife는 내 기기에만 열려야 하므로 여기서 멈췄습니다.")
        + _p("Funnel을 켠 프로그램이나 사람이 있으면 그쪽에서 끄세요. 필요 없는 것이면 시작 메뉴의 <strong>터미널</strong>에 다음을 넣습니다. 이 명령은 이 PC가 Tailscale로 내놓은 것을 모두 지웁니다.")
        + "<p><code>tailscale funnel reset</code></p>"
    )


def _address_given(found: Found, target: str) -> tuple[str, str]:
    return "이 Hub는 다른 주소를 받고 시작했습니다", (
        _p(
            f"CampusLife가 시작할 때 <code>--public-url {escape(found.address or '')}</code>를 받았습니다. 이 주소가 저장한 주소보다 먼저이므로, 여기서 저장해도 듣지 않습니다.",
            f"Tailscale이 말하는 이 PC의 주소는 <code>{escape(found.url or '')}</code>입니다.",
        )
        + _p("그 주소가 맞으면 할 일이 없습니다. 아니면 다음과 같이 합니다.")
        + _steps("CampusLife를 시작하는 명령이나 작업 스케줄러의 작업에서 <code>--public-url</code>과 그 뒤의 주소를 지웁니다.", "PC를 다시 시작하고 CampusLife를 연 뒤 이 화면으로 돌아옵니다.")
    )


def _taken(found: Found, target: str) -> tuple[str, str]:
    closing = "명령 창에서 실행 중인 것은 그 창을 닫으면 없어집니다." if any(entry.foreground for entry in found.entries) else ""
    return "다른 것이 이미 이 자리를 쓰고 있습니다", (
        _p("휴대폰은 이 PC의 HTTPS 포트 443으로 들어옵니다. 그런데 Tailscale이 이미 그 자리로 다른 것을 내놓고 있습니다. CampusLife가 만든 설정인지 확실하지 않아 덮어쓰지 않았습니다.")
        + _entries(found.entries)
        + _p("이것을 쓰는 프로그램이 있으면 그 프로그램에서 끄거나 다른 포트로 옮기세요.", closing,
             "필요 없는 것이면 시작 메뉴의 <strong>터미널</strong>에 다음을 넣습니다. 이 명령은 이 PC가 Tailscale로 내놓은 것을 모두 지웁니다.")
        + "<p><code>tailscale serve reset</code></p>"
    )


def _name(found: Found, target: str) -> tuple[str, str]:
    if found.in_use:
        public = _p(
            "이 이름은 이미 HTTPS에 쓰이고 있습니다. 그러면 인증서가 이미 있고, 이름은 누구나 볼 수 있는 공개 기록에 남아 있다고 보아야 합니다.",
            "지금 바꿔도 그 기록은 지워지지 않고, 새 이름도 따로 기록됩니다.",
        )
    elif found.https_on:
        public = _p(
            "이 Tailscale 계정에는 HTTPS 인증서가 이미 켜져 있습니다. 이 이름으로 인증서를 받은 적이 있으면 이름은 이미 공개 기록에 있고, 바꿔도 지워지지 않습니다.",
            f"{_link(MACHINES_PAGE, 'Machines')}에서 이 PC를 열면 TLS certificate 칸에서 볼 수 있습니다.",
        ) + _p("받은 적이 없으면 다음 단계에서 받게 되고, 그때부터 이름 전체가 누구나 볼 수 있는 기록에 영구히 남습니다. 실명, 학교 이름, 학번이 들어 있으면 지금 바꾸세요.")
    else:
        public = _p(
            "다음 단계에서 HTTPS 인증서를 켜면 이 이름 전체가 누구나 볼 수 있는 공개 기록에 <strong>영구히</strong> 남고, 지울 수 없습니다.",
            "실명, 학교 이름, 학번이 들어 있으면 지금 바꾸세요.",
        )
    return "이 PC의 이름을 확인하세요", (
        _p("Tailscale에서 이 PC의 이름은 다음과 같습니다.")
        + f'<p class="address"><code>{escape(found.name or "")}</code></p>'
        + public
        + _p("첫 점(.) 앞이 바꿀 수 있는 이름이고, 그 뒤는 Tailscale이 정한 것입니다. 이름을 바꾸려면 다음과 같이 합니다.")
        + _steps(
            f"{_link(MACHINES_PAGE, 'Tailscale 관리 화면의 Machines')}를 열고 이 PC를 찾습니다.", "오른쪽 <strong>⋯</strong> 메뉴에서 <strong>Edit machine name</strong>을 누릅니다.",
            "<strong>Auto-generate from OS hostname</strong>을 끄고 새 이름을 적어 저장합니다. 예: <code>study-hub</code>", "이 화면에서 '다시 확인'을 누릅니다.",
        )
        + f'<form method="post" action="{PATH}/name">{hidden("name", found.name or "")}<p><button>이 이름으로 계속</button></p></form>'
    )


def _magicdns(found: Found, target: str) -> tuple[str, str]:
    return "MagicDNS를 켜세요", (
        _p("휴대폰이 이 PC를 이름으로 찾으려면 Tailscale의 MagicDNS가 켜져 있어야 합니다.")
        + _steps(f"{_link(DNS_PAGE, 'Tailscale 관리 화면의 DNS')}를 엽니다.", "<strong>MagicDNS</strong> 칸에서 <strong>Enable MagicDNS</strong>를 누릅니다.", "이 화면으로 돌아와 '다시 확인'을 누릅니다.")
    )


def _https(found: Found, target: str) -> tuple[str, str]:
    return "HTTPS 인증서를 켜세요", (
        _p(f"휴대폰과 이 PC가 안전하게 통하려면 인증서가 필요합니다. 켜면 확인한 이름 <code>{escape(found.name or '')}</code>이 공개 기록에 남습니다.")
        + _steps(
            f"{_link(DNS_PAGE, 'Tailscale 관리 화면의 DNS')}를 엽니다.",
            "아래쪽 <strong>HTTPS Certificates</strong>에서 <strong>Enable HTTPS</strong>를 누르고, 이름이 공개된다는 안내에 동의합니다.", "이 화면으로 돌아와 '다시 확인'을 누릅니다.",
        )
    )


def _ready(found: Found, target: str) -> tuple[str, str]:
    what = (
        "Tailscale은 이미 휴대폰을 CampusLife로 넘기고 있습니다. 단추를 누르면 아래 주소를 저장하고, 바로 장치를 추가할 수 있습니다."
        if found.served
        else "단추를 누르면 Tailscale이 내 기기에서 온 연결을 이 PC의 CampusLife로 넘깁니다. 인터넷에는 열리지 않고, 이 관리 화면도 나가지 않습니다."
    )
    waiting = "" if found.served else "<p><small>30초쯤 걸릴 수 있습니다.</small></p>"
    return "이제 연결을 켜세요", (
        _p(what) + f'<p class="address"><code>{escape(found.url or "")}</code></p>'
        + f'<form method="post" action="{PATH}/connect"><p><button>휴대폰 연결 켜기</button></p></form>{waiting}'
    )


def _consent(found: Found, target: str) -> tuple[str, str]:
    return "Tailscale에서 한 번 허락해 주세요", (
        _p("Tailscale이 이 기능을 켜도 되는지 물었습니다. 아직 켜지지 않았고, 저장한 것도 없습니다.")
        + _steps(f"{_link(found.link or '', 'Tailscale의 허락 화면')}을 열고 안내에 따라 켭니다.", "이 화면으로 돌아와 '다시 확인'을 누른 뒤 연결을 한 번 더 켭니다.")
    )


def _not_passed(found: Found, target: str) -> tuple[str, str]:
    return "연결을 켜지 못했습니다", (
        _p("Tailscale에 부탁했지만, 지금 이 PC의 443에서 CampusLife로 넘기는 설정이 없습니다. 주소는 저장하지 않았습니다.")
        + _steps("'다시 확인'을 누르고 한 번 더 켭니다.", "그래도 같으면 PC를 다시 시작한 뒤 다시 해 보세요.")
        + _said(found.said)
    )


NOT_SAVED_BECAUSE = {
    "SettingsBusy": "다른 프로그램이 CampusLife의 설정을 바꾸고 있습니다. 잠시 뒤 다시 해 보세요.",
    "SettingsUnusable": "CampusLife의 설정 파일을 읽을 수 없습니다. 아래에 적힌 파일을 고친 뒤 다시 해 보세요.",
    "TasksDiffer": "작업 스케줄러에 CampusLife를 시작하는 작업이 여럿이고 설정이 서로 다릅니다. 아래에 작업마다 설정이 적혀 있습니다. 맞는 설정이 적힌 작업 하나만 남기고 나머지를 지운 뒤 다시 해 보세요. 작업을 지우면 그 설정도 사라집니다.",
    "TasksUnasked": "Windows의 작업 스케줄러가 답하지 않습니다. 잠시 뒤 다시 해 보고, 그래도 안 되면 PC를 다시 시작한 뒤 다시 해 보세요. 아래에 적힌 것은 원인을 찾는 단서입니다.",
    "TasksUnread": "작업 스케줄러의 작업에 CampusLife가 쓸 수 없는 설정이 적혀 있습니다. 작업 스케줄러에서 아래에 적힌 작업을 열고, 동작 탭에서 serve 뒤의 잘못된 설정을 고친 뒤 다시 해 보세요.",
}
"""By the name of the exception phone_setup gives."""
OTHERWISE_NOT_SAVED = "자료 폴더에 쓰지 못했습니다. 디스크에 자리가 있는지 확인한 뒤 다시 해 보세요."


def _not_saved(found: Found, target: str) -> tuple[str, str]:
    if not found.served:
        return "연결을 켜지 않았습니다", _p("켜기 전에 적어 둘 것을 저장하지 못해, Tailscale에는 아무것도 부탁하지 않았습니다.") + _p(OTHERWISE_NOT_SAVED) + _said(found.said, "이유")
    return "연결은 켰지만 주소를 저장하지 못했습니다", (
        _p("Tailscale은 이제 휴대폰을 CampusLife로 넘깁니다. 하지만 주소를 저장하지 못해 아직 장치를 추가할 수 없습니다.")
        + _p(NOT_SAVED_BECAUSE.get(found.failure, OTHERWISE_NOT_SAVED))
        + _said(found.said, "이유")
    )


def _done(found: Found, target: str) -> tuple[str, str]:
    return "이 PC는 준비가 끝났습니다", (
        f'<p class="notice">휴대폰과 태블릿은 이 주소로 이 PC에 닿습니다.<br><code>{escape(found.url or "")}</code></p>'
        + (_p("주소가 바뀌었으므로 전에 연결한 기기도 하나씩 '장치 추가'로 다시 연결해 주세요. 그 뒤 Devices에서 옛 항목의 Revoke를 누릅니다.") + _p(
            "전에 연결한 휴대폰에서는 오른쪽 위의 점 세 개(<strong>더보기</strong>)를 눌러 <strong>연결</strong>을 고르고 <strong>QR 스캔</strong>을 누릅니다. 접는 휴대폰을 펼쳐 메뉴가 옆에 늘어서 있으면 거기서 바로 <strong>연결</strong>을 고릅니다.",
            "전에 연결한 태블릿에서는 옆 목록의 <strong>Hub 연결</strong>을 고르고 <strong>QR 코드 스캔</strong>을 누릅니다.",
        ) if found.moved else "")
        + _p("이제 휴대폰이나 태블릿에서 다음과 같이 합니다.")
        + _steps(
            "<strong>Tailscale</strong> 앱을 설치하고, 이 PC와 <strong>같은 계정</strong>으로 로그인해 연결을 켭니다.",
            "<strong>CampusLife</strong> 앱을 엽니다. 처음 연 앱에서는 <strong>Hub에 연결</strong>을 누른 다음 <strong>QR 스캔</strong>을 누릅니다. 태블릿은 처음 열면 나오는 화면에서 바로 <strong>QR 코드 스캔</strong>을 누릅니다.",
            "아래의 '장치 추가'를 누르면 나오는 QR 코드를 찍습니다. 코드는 5분 동안 한 번만 쓸 수 있습니다.",
        )
        + '<form method="post" action="/devices/pairing-offer"><p><button>장치 추가</button></p></form>'
        + _p("맨 처음에는 인증서를 받느라 1분쯤 늦거나 한 번 실패할 수 있습니다. 그러면 잠시 뒤 '장치 추가'를 다시 눌러 새 코드로 해 보세요. 이 PC가 꺼져 있거나 잠자는 동안에는 닿지 않습니다.")
    )


SHOWN: dict[Step, Callable[[Found, str], tuple[str, str]]] = {
    Step.NOT_INSTALLED: _not_installed, Step.NOT_RUNNING: _not_running, Step.USED_BY_ANOTHER: _used_by_another, Step.KEPT_BY_ANOTHER: _kept_by_another,
    Step.NO_RIGHTS: _no_rights,
    Step.SILENT: _silent, Step.ODD: _odd, Step.TOO_OLD: _too_old, Step.SIGN_IN: _sign_in, Step.SWITCHED_OFF: _switched_off, Step.STARTING: _starting,
    Step.WAITS_FOR_APPROVAL: _waits_for_approval, Step.ADMIN_EXPOSED: _admin_exposed, Step.FUNNEL_ON: _funnel_on, Step.ADDRESS_GIVEN: _address_given,
    Step.TAKEN: _taken, Step.NAME: _name, Step.MAGICDNS: _magicdns, Step.HTTPS: _https, Step.READY: _ready, Step.CONSENT: _consent,
    Step.NOT_PASSED: _not_passed, Step.NOT_SAVED: _not_saved, Step.DONE: _done,
}


def _shown(admin: Admin, found: Found, *, status: int = 200) -> Response:
    title, body = SHOWN[found.step](found, tailscale_check.sync_target(admin.sync_port))
    moved = moved_warning(found.address, found.url) if found.moved and found.step not in (Step.ADDRESS_GIVEN, Step.DONE) else ""
    if found.unseen:
        body = _p(
            "연결을 켜라고 Tailscale에 부탁했지만, 그 뒤에 어떻게 되었는지 확인하지 못했습니다. <strong>켜졌을 수도 있습니다.</strong> 주소는 아직 저장하지 않았습니다.",
            "아래를 하고 '다시 확인'을 누르면 이어서 합니다.",
        ) + body
    return page(TITLE, f'{moved}<h2 id="{found.step}">{escape(title)}</h2>{body}{AGAIN}', status=status, lang="ko")


@router.get(PATH)
async def phone_page(request: Request) -> Response:
    admin = _admin(request)
    return _shown(admin, await phone_setup.look(admin))


@router.post(f"{PATH}/name")
async def name_form(request: Request) -> Response:
    name = (await request.form()).get("name")
    if not isinstance(name, str) or not name:
        return page(TITLE, f"<p>확인할 이름이 없습니다.</p>{AGAIN}", status=400, lang="ko")
    try:
        await phone_setup.confirm(_admin(request), name)
    except OSError as error:
        return page(TITLE, f"<p>확인한 이름을 저장하지 못했습니다. {OTHERWISE_NOT_SAVED}</p>{_said(str(error), '이유')}{AGAIN}", status=409, lang="ko")
    return RedirectResponse(PATH, status_code=303)


@router.post(f"{PATH}/connect")
async def connect_form(request: Request) -> Response:
    admin = _admin(request)
    found = await phone_setup.connect(admin)
    return _shown(admin, found, status=200 if found.step is Step.DONE else 409)
