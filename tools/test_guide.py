"""What the page for a first use, apps/guide/index.html, must hold (#288). How it looks is for guide.yml and a person.

In the page, class="ui" and the text of a picture are words a person sees on a screen. data-from says where they come from:
android:<name in strings.xml>, hub:<file>, setup:<file>, or outside:<id of a line in the list of sources>. That line holds the
words it confirms, data-confirms, and those the page uses though the line does not have them, data-lacks; only the latter are
marked data-unconfirmed where they stand. data-example is the part of such words that is different for everybody, class="file"
the name of a file this page gives.
"""

import ast
import re
import unittest
import xml.etree.ElementTree as ElementTree
from collections.abc import Callable, Iterator
from functools import cache
from html.parser import HTMLParser
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
GUIDE = "apps/guide/index.html"
STRINGS = "apps/android/app/src/main/res/values/strings.xml"
HUB = "services/agent/src/campuslife_hub/"
SETUP = "packaging/windows/"

PAGE = "https://jemings.github.io/CampusLife/"
LATEST = "https://github.com/jemings/CampusLife/releases/latest/download/"
DOWNLOADS = [LATEST + "CampusLife-Setup.exe", LATEST + "CampusLife.apk"]
READ_ON = {
    PAGE,
    "https://github.com/jemings/CampusLife",
    "https://github.com/jrsoftware/issrc/blob/main/Files/Languages/Korean.isl",
    "https://github.com/tailscale/tailscale-android/blob/main/android/src/main/res/values/strings.xml",
    "https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/smartscreen-reputation",
    "https://play.google.com/store/apps/details?id=com.tailscale.ipn",
    "https://r1.community.samsung.com/t5/%EC%86%90%EC%89%AC%EC%9A%B4-%ED%95%B4%EA%B2%B0-%EB%B0%A9%EB%B2%95/x/ba-p/24297589",
    "https://support.google.com/android/answer/7680439?hl=ko",
    "https://support.google.com/googleplay/answer/2812853?hl=ko",
    "https://support.microsoft.com/ko-kr/topic/285ea03d-fa88-4d56-882e-6698afdb7003",
    "https://support.microsoft.com/ko-kr/windows/628bec99-476a-2c13-5296-9dd081cdd808",
    "https://support.microsoft.com/ko-kr/windows/8f68fb65-ebb4-3cfb-4bd7-ef0f376f3dc3",
    "https://tailscale.com/docs/concepts/machine-names",
    "https://tailscale.com/docs/how-to/set-up-https-certificates",
    "https://tailscale.com/docs/install/android",
    "https://tailscale.com/docs/install/windows",
    "https://tailscale.com/docs/integrations/identity/google-sso",
    "https://tailscale.com/pricing",
    "https://www.samsungsvc.co.kr/solution/1711930",
}
"""Links a person may follow. The page itself asks for none of them."""

PATH = [
    line.split(" ", 2)
    for line in """\
sac-open pc outside:ms-control Windows 보안
sac-control pc outside:ms-control 앱 & 브라우저 컨트롤
sac-settings pc outside:ms-control 스마트 앱 컨트롤 설정
sac-off pc outside:ms-control 끄기
get-setup pc 설치 파일을 받습니다.
run-setup pc CampusLife-Setup.exe
smartscreen-more pc outside:smartscreen 추가 정보
smartscreen-run pc outside:smartscreen 실행
setup-install pc outside:inno 설치(I)
setup-finish pc outside:inno 마침(F)
ready-open pc hub:admin_page.py 휴대폰 연결
ready-do pc 화면이 말하는 일을 합니다.
ready-again pc hub:phone_admin.py 다시 확인
met-arrow pc 위쪽 화살표(^)
met-icon pc Tailscale 아이콘을 누릅니다.
met-login pc outside:tailscale-windows Log in
met-account pc 개인 Google 계정을 고릅니다.
met-name pc hub:phone_admin.py 이 이름으로 계속
met-dns pc hub:phone_admin.py Tailscale 관리 화면의 DNS
met-https pc outside:tailscale-https Enable HTTPS
met-agree pc 이름이 공개된다는 안내에 동의합니다.
met-on pc hub:phone_admin.py 휴대폰 연결 켜기
ready-done pc 그 화면을 그대로 둡니다.
hop-open phone 휴대폰에서 이 페이지를 엽니다.
ts-install phone Play 스토어의 Tailscale
ts-open phone Tailscale 앱을 엽니다.
ts-start phone outside:tailscale-app Get Started
ts-vpn phone VPN 연결을 만들어도 되는지 물으면 허용합니다.
ts-login phone outside:tailscale-android Sign in with Google
ts-account phone PC와 같은 계정을 고릅니다.
blocker-open phone outside:samsung-members 보안 및 개인정보 보호
blocker-menu phone outside:samsung-members 보안 위험 자동 차단
blocker-off phone 스위치를 눌러 끕니다.
get-apk phone 휴대폰에서 앱을 받습니다.
run-apk phone CampusLife.apk
install-apk phone 앱을 설치할지 물으면 설치합니다.
browser-off phone 방금 허용한 앱(보통 브라우저)의 허용을 다시 끕니다.
blocker-on phone outside:samsung-members 보안 위험 자동 차단
app-open phone CampusLife 앱을 엽니다.
meet-connect phone android:home_connect Hub에 연결
meet-scan phone android:pairing_scan QR 스캔
meet-add pc hub:phone_admin.py 장치 추가
meet-point phone 휴대폰으로 PC 화면의 QR 코드를 비춥니다.
photo-tab phone android:tab_capture 수집
photo-open phone android:capture_photo 사진 찍기
photo-shoot phone android:capture_shutter 찍기
photo-close phone android:capture_close 닫기
photo-sent phone 보냄이 나올 때까지 기다립니다.
pc-open pc setup:campuslife.iss CampusLife
pc-view pc hub:admin.py 보기""".splitlines()
]
"""Each step, and each act on a screen met on the way: its id, its device, and what is pressed, with its source, or what else it says to do."""
WHOLE = {"sac-off": "끄기를 누릅니다.", "blocker-off": "스위치를 눌러 끕니다."}
"""The steps that turn a protection off say just this: the other way round, the same press would do harm."""
SAFE = {
    "sac-off": ["이미 골라져 있으면 그대로 둡니다."],
    "what-goes-off": [
        "PC 전체에서 이 보호가 꺼집니다.", "Microsoft Defender는 다른 기능입니다. 그대로 켜 둡니다.",
        "다시 켜면 CampusLife가 막힐 수 있습니다.", "끄고 싶지 않으면 여기서 멈춥니다.",
    ],
    "get-setup": ["이 페이지의 단추로 방금 받은 파일일 때만 그렇게 합니다."],
    "only-ours": ["이 페이지의 단추로 방금 받은 파일일 때만 계속합니다.", "다른 파일에서 뜨면 실행하지 않습니다."],
    "screen-name": ["이 이름이 누구나 볼 수 있는 기록에 영구히 남습니다."],
    "hop": ["이 QR 코드는 앱을 연결하는 코드가 아닙니다."],
    "blocker-off": ["이미 꺼져 있으면 그대로 둡니다.", "함께 꺼질 수 있습니다.", "CampusLife 말고 다른 앱은 설치하지 않습니다."],
    "get-apk": ["이 페이지의 단추로 방금 받은 파일일 때만 그렇게 합니다."],
    "run-apk": ["이 페이지의 단추로 방금 받은 파일일 때만 허용합니다."],
    "blocker-on": ["보안 위험 자동 차단을 다시 켭니다."],
    "browser-off": ["방금 허용한 앱(보통 브라우저)의 허용을 다시 끕니다."],
    "pc-view": ["purge(지우기)는 누르지 않습니다. 자료를 지우는 단추입니다."],
    "update": ["방금 허용한 앱의 허용을 다시 끄고", "보안 위험 자동 차단을 다시 켭니다."],
    "keep-app": ["보낼 수집이 0", "확인 필요가 없고", "최근에 담은 것이 모두 보냄", "녹음 중인 것은 보낼 수집에 들어가지 않으니 녹음도 끝냅니다.", "카드 복습 기록은 세지 않습니다."],
    "stuck-window-says": ["거기서는 계속할 길이 없으므로"],
}
"""What keeps a person or their data safe, by the part of the page that must say it."""
HIDES = {"[hidden]", ".scene [data-until]", ".scene.live .off-now", ".wide", ".narrow", ".controls"}
"""What the style may take away. No step and no part of SAFE is any of it, but for the QR code of the page, which a phone does not need."""
OWN_WORDS = {
    "보라색 테두리", "회색 바탕", "점선 밑줄", "위쪽 화살표(^)", "스위치", "Play 스토어의 Tailscale",
    "PC", "휴대폰", "PC와 휴대폰", "내 Google 계정", "인터넷", "백업", "사진 말고 다른 것", "AI 노트", "PC 먼저", "휴대폰은 그다음", "앱을 지우지 않습니다",
    "CampusLife 첫 사용 안내", "이 페이지 주소의 QR 코드", "물어보는 창. 제목과 단추의 말은 확인하지 못했습니다.", "막는 창. 계속하는 단추가 없습니다.",
}
"""Words that stand out, or name a picture, and are the page's own: they are on no screen, or tell where to look."""
CONFIRMED = {
    "ms-version": "설정|시스템|정보",
    "android-version": "휴대전화 정보|Android 버전",
    "ms-control": "Windows 보안|앱 & 브라우저 컨트롤|앱 및 브라우저 컨트롤|스마트 앱 컨트롤 설정|스마트 앱 컨트롤|켜기|끄기|평가 모드",
    "inno": "설치(I)|마침(F)",
    "play": "Tailscale Inc.",
    "tailscale-windows": "Log in",
    "tailscale-names": "Edit machine name",
    "tailscale-https": "HTTPS Certificates|Enable HTTPS",
    "tailscale-app": "Get Started",
    "tailscale-android": "Sign in with Google",
    "tailscale-google": "Error 400: admin_policy_enforced",
    "samsung-members": "보안 및 개인정보 보호|보안 위험 자동 차단|출처를 알 수 없는 앱 설치",
    "play-protect": "Play 프로텍트",
}
UNCONFIRMED = {"smartscreen": "Windows의 PC 보호|추가 정보|실행|실행 안 함", "android-version": "소프트웨어 정보"}
"""What was read, or not found, at each source outside. It stands here too, so that the page and its list cannot go wrong together."""
DROPPED = {
    tuple(line.split(" ", 1))
    for line in """\
home_connect Hub에 연결
pairing_scan QR 스캔
notice_paired Hub와 연결했습니다.
notice_not_reached Hub에 닿지 못했습니다. 다시 하려면 Hub에서 새 QR이나 코드를 받으세요.
notice_not_an_offer CampusLife Hub의 QR이 아닙니다.
home_to_send 보낼 수집
capture_transfer_pending 보낼 차례
capture_transfer_retry_wait 다시 시도 대기
capture_transfer_committed 보냄
capture_transfer_needs_attention 확인 필요""".splitlines()
}
"""Words the page still says and the app has no more, since the phone holds the data and is connected to no PC (D50). The page is
written anew by #313, which empties this list, and is not to go out before that."""
UNSURE = "(확인하지 못한 말)"
SCENES = "sac smartscreen setup tray name blocker qr photo".split()
LATER = ["later", "update", "stuck"]
EXAMPLES = {"2026-12-30 14.12.33.jpg", "12/30 14:12", "study-hub.tail1234.ts.net"}
FIRST_READ = "2026-12-30"
MOST_BYTES = 200_000

VOID = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr"}
ASKS = {"src", "srcset", "poster", "data", "action", "formaction", "ping", "background", "manifest", "cite", "longdesc", "profile"}
"""Attributes a browser may fetch or send to by itself."""
NO_REQUEST = "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'"
FAMILY = r"딸|아들|아빠|엄마|아버지|어머니|부모|자녀|가족|조카|동생|언니|누나|오빠|선배|후배"


class Node:
    def __init__(self, tag: str, attrs: dict[str, str], parent: "Node | None"):
        self.tag, self.attrs, self.parent, self.children = tag, attrs, parent, []

    def walk(self) -> "Iterator[Node]":
        for child in self.children:
            if isinstance(child, Node):
                yield child
                yield from child.walk()

    def above(self) -> "Iterator[Node]":
        if self.parent is not None:
            yield self.parent
            yield from self.parent.above()

    def after(self) -> str:
        """The words that follow in the same parent."""
        beside = self.parent.children[self.parent.children.index(self) + 1:]
        return " ".join("".join(child if isinstance(child, str) else child.text() for child in beside).split())

    def text(self, leave: Callable[["Node"], bool] = lambda node: False) -> str:
        said = "".join(child if isinstance(child, str) else child.text(leave) for child in self.children if isinstance(child, str) or not leave(child))
        return said if self.parent is not None and self.tag in ("b", "code", "a", "span", "tspan", "i", "small", "strong") else f" {said} "

    def words(self, leave: Callable[["Node"], bool] = lambda node: False) -> str:
        return " ".join(self.text(leave).split())

    def has(self, name: str) -> bool:
        return name in self.attrs.get("class", "").split()

    def all(self, tag: str = "", name: str = "") -> "list[Node]":
        return [node for node in self.walk() if (not tag or node.tag == tag) and (not name or node.has(name))]


class Tree(HTMLParser):
    def __init__(self):
        super().__init__()
        self.root = self.here = Node("", {}, None)
        self.wrong: list[str] = []

    def handle_starttag(self, tag, attrs):
        node = Node(tag, {name: value or "" for name, value in attrs}, self.here)
        self.here.children.append(node)
        if tag not in VOID:
            self.here = node

    def handle_startendtag(self, tag, attrs):
        self.here.children.append(Node(tag, {name: value or "" for name, value in attrs}, self.here))

    def handle_endtag(self, tag):
        if tag != self.here.tag:
            self.wrong.append(f"</{tag}> closes <{self.here.tag}>")
        elif self.here.parent is not None:
            self.here = self.here.parent

    def handle_data(self, data):
        self.here.children.append(data)


def _parts(text: str) -> set[str]:
    """What stands between the tags of a text, whole and by sentence."""
    between = {" ".join(part.split()) for part in re.split(r"<[^>]*>", text)}
    return between | {sentence for part in between for sentence in re.split(r"(?<=[.!?])\s+", part)}


@cache
def _hub_texts(source: str) -> set[str]:
    """The texts of a module's literals. A docstring may say what no page says any more."""
    tree, found = ast.parse(source), set()
    notes = {id(node.value) for node in ast.walk(tree) if isinstance(node, ast.Expr)}
    inside = {id(part) for node in ast.walk(tree) if isinstance(node, ast.JoinedStr) for part in node.values}
    for node in ast.walk(tree):
        if id(node) in notes or id(node) in inside:
            continue
        if isinstance(node, ast.Constant) and isinstance(node.value, str):
            found |= _parts(node.value)
        elif isinstance(node, ast.JoinedStr):
            found |= _parts("".join(part.value if isinstance(part, ast.Constant) else "\0" for part in node.values))
    return found


@cache
def _setup_texts(source: str) -> set[str]:
    lines = [line for line in source.splitlines() if not line.lstrip().startswith((";", "{", "//"))]
    said = [line.partition("=")[2] for line in lines] + [text for line in lines for pair in re.findall(r"\"([^\"]*)\"|'([^']*)'", line) for text in pair]
    return set().union(*map(_parts, said))


def _android_text(source: str, name: str) -> str | None:
    found = ElementTree.fromstring(source).find(f"string[@name='{name}']")
    return None if found is None else re.sub(r"\\(.)", r"\1", "".join(found.itertext()))


def _screen_texts(page: Node, read: Callable[[str], str]) -> Iterator[str]:
    lines = {node.attrs["id"].removeprefix("source-"): node for node in page.walk() if node.attrs.get("id", "").startswith("source-")}
    confirms, lacks = ({(name, text) for name, line in lines.items() for text in line.attrs.get(which, "").split("|") if text} for which in ("data-confirms", "data-lacks"))
    for held, listed in ((confirms, CONFIRMED), (lacks, UNCONFIRMED)):
        for name, text in sorted(held ^ {(name, text) for name, texts in listed.items() for text in texts.split("|")}):
            yield f"{'confirmed' if listed is CONFIRMED else 'not confirmed'} here or on the page, not both: {name}: {text}"
    used, owed = set(), set()
    for node in page.walk():
        drawn = node.tag == "text"
        if drawn and node.has("file"):
            continue
        if not drawn and not node.has("ui"):
            if "data-from" in node.attrs and not any(up.tag == "text" or up.has("ui") for up in node.above()):
                yield f"data-from on what is no screen text: {node.words()}"
            continue
        # One <text> may set words of two sources side by side.
        for piece in [part for part in node.walk() if "data-from" in part.attrs] or [node]:
            said = piece.words(lambda part: "data-example" in part.attrs)
            kind, _, name = piece.attrs.get("data-from", "").partition(":")
            if "data-example" in piece.attrs:
                continue
            if kind == "android":
                here = _android_text(read(STRINGS), name)
                known = here == said
                if here is None and (name, said) in DROPPED:
                    known = True
                    owed.add((name, said))
            elif kind in ("hub", "setup"):
                texts = _hub_texts if kind == "hub" else _setup_texts
                known = bool(said) and said in texts(read((HUB if kind == "hub" else SETUP) + name))
            elif kind == "outside":
                known = (name, said) in confirms | lacks
                used.add((name, said))
                if known and ("data-unconfirmed" in piece.attrs) != ((name, said) in lacks):
                    yield f"confirmed by {name} or not: {said}"
                if "data-unconfirmed" in piece.attrs and not drawn and not piece.after().startswith(UNSURE):
                    yield f"does not tell who listens that it was not confirmed: {said}"
            else:
                yield f"a screen text without a source: {node.words()}"
                continue
            if not known:
                yield f"not at its source {piece.attrs['data-from']}: {said}"
            if "data-unconfirmed" in piece.attrs and kind != "outside":
                yield f"only a text from outside can be unconfirmed: {said}"
        loose = node.words(lambda part: "data-example" in part.attrs or "data-from" in part.attrs)
        if "data-from" not in node.attrs and loose and loose not in EXAMPLES:
            yield f"a screen text without a source: {loose}"
        if not drawn and not re.search("[가-힣]", node.words()) and node.attrs.get("lang") != "en":
            yield f'an English screen text without lang="en": {node.words()}'
    for node in page.walk():
        if "data-example" in node.attrs and node.words() not in EXAMPLES:
            yield f"an example nobody listed: {node.words()}"
    for name, line in lines.items():
        address, day = line.all("a"), line.all("time")
        if len(address) != 1 or not address[0].attrs.get("href", "").startswith("https://") or len(day) != 1 or not day[0].attrs.get("datetime", "") >= FIRST_READ:
            yield f"a source without an address and the day it was read: {name}"
        if name not in {source for source, _ in confirms | lacks}:
            yield f"a source of nothing: {name}"
    for name, text in sorted(DROPPED - owed):
        yield f"not a word that the page says and the app has no more: {name}: {text}"
    for name, text in sorted((confirms | lacks) - used):
        yield f"a source of what the page does not say: {name}: {text}"
    for name, text in sorted(confirms & lacks):
        yield f"both confirmed and not by {name}: {text}"
    for section in page.all("section"):
        if any("data-unconfirmed" in node.attrs for node in section.all(name="ui")) and not section.all(name="unsure"):
            yield f"does not say that a text was not confirmed: {section.attrs.get('id')}"
    quoted = re.search("[\"'“”‘’«»‹›〈〉《》「」『』].{0,18}", page.all("body")[0].words(lambda node: node.tag in ("script", "style") or node.has("ui")))
    if quoted:
        yield f"words in quotation marks have no source: {quoted[0]}"
    for node in page.walk():
        for name in sorted({"aria-label", "aria-description", "aria-roledescription", "aria-valuetext", "title", "alt", "placeholder", "label"} & set(node.attrs)):
            yield f"words nobody looks up in {name}: {node.attrs[name]}"
        own = node.tag in ("title", "b", "strong", "em", "i", "u", "mark", "kbd", "samp", "q", "cite", "dfn", "var") or (node.has("press") or node.has("sample")) and node.tag not in ("text", "rect", "circle", "path", "code")
        if own and not node.has("ui") and node.words() not in OWN_WORDS:
            yield f"a text that stands out has no source: {node.words()}"


def _requests(page: Node) -> Iterator[str]:
    for node in page.walk():
        for name, value in node.attrs.items():
            if name in ASKS or name.startswith("on") or re.search(r"url\(\s*[\"']?(?!#)|image-set", value):
                yield f"<{node.tag} {name}> may ask for something"
            if name in ("href", "xlink:href") and not value.startswith("#") and node.tag != "a" and not (node.tag == "link" and node.attrs.get("rel") == "icon" and value.startswith("data:")):
                yield f"<{node.tag} href> asks for {value}"
        if node.tag in ("iframe", "object", "embed", "form", "base", "img", "video", "audio", "image", "feimage"):
            yield f"<{node.tag}> may ask for something"
        if node.tag == "meta" and "http-equiv" in node.attrs and node.attrs != {"http-equiv": "Content-Security-Policy", "content": NO_REQUEST}:
            yield "a <meta http-equiv> that is not the ban on requests"
        if node.tag == "style" and (found := re.search(r"url\(\s*[\"']?(?!#)|@import|image-set|@font-face|://", node.words())):
            yield f"the style asks for something: {found[0]}"
        if node.tag == "script" and (found := re.search(r"fetch|XMLHttp|sendBeacon|WebSocket|EventSource|import|Worker|Image|location|open\(|innerHTML|createElement|\.src|://", node.words())):
            yield f"the script asks for something: {found[0]}"
    if not any(node.attrs.get("http-equiv") for node in page.all("meta")):
        yield "no ban on requests"
    links = [node.attrs["href"] for node in page.all("a") if not node.attrs.get("href", "#").startswith("#")]
    for link in sorted(set(links) - READ_ON - set(DOWNLOADS)):
        yield f"a link nobody listed: {link}"
    for link in sorted(READ_ON - set(links)):
        yield f"a listed link that is gone: {link}"
    gets = [node.attrs["href"] for node in page.all("a", "get")]
    if gets != DOWNLOADS or [link for link in links if link in DOWNLOADS] != DOWNLOADS:
        yield f"the downloads are {gets}"


def _squashed(text: str) -> str:
    return "".join(text.split())


def _path(page: Node) -> Iterator[str]:
    steps = [node for node in page.all("li") if node.has("step") or node.has("act")]
    order = [step.attrs.get("id", "") for step in steps]
    if order != [name for name, *_ in PATH]:
        yield f"the steps are {' '.join(order)}"
    listed = {name: (device, what) for name, device, what in PATH}
    for step in steps:
        name = step.attrs.get("id", "")
        device, what = listed.get(name, ("", ""))
        does, held = step.all("p", "do"), [up.attrs["data-device"] for up in (step, *step.above()) if "data-device" in up.attrs]
        if len(does) != 1 or len(does[0].all(name="press")) > 1:
            yield f"not one thing to do: {name}"
            continue
        if held[:1] != [device]:
            yield f"on the wrong device: {name}"
        pressed = [f"{press.attrs['data-from']} {press.words()}" for press in does[0].all(name="press") if "data-from" in press.attrs]
        if pressed != [what] if pressed or ":" in what else _squashed(what) not in _squashed(does[0].words()):
            yield f"does another thing: {name}: {' '.join(pressed) or does[0].words()}"
        if name in WHOLE and does[0].words() != WHOLE[name]:
            yield f"{name} does not say just: {WHOLE[name]}"
    at = 1
    for row in page.all("ol", "steps"):
        if int(row.attrs.get("start", "1")) != at:
            yield f"the steps count on from {row.attrs.get('start', '1')}, not from {at}"
        at += len(row.all("li", "step"))
    everything = list(page.walk())
    ids = [node.attrs.get("id") for node in everything]
    places = [ids.index(name) if name in ids else -1 for name in ("sac", "what-goes-off", "get-setup", "run-setup", "smartscreen-run", *LATER)]
    if -1 in places or places != sorted(places):
        yield "Smart App Control does not come before the setup, or what is for later does not come after it"
    said = {node.attrs["id"]: _squashed(node.words(lambda part: part.has("sr"))) for node in everything if "id" in node.attrs}
    for name, sentences in SAFE.items():
        for sentence in sentences:
            if _squashed(sentence) not in said.get(name, ""):
                yield f"{name} does not say: {sentence}"
    for name in [*listed, *SAFE]:
        for part in [part for whole in everything if whole.attrs.get("id") == name for part in (whole, *whole.walk(), *whole.above())]:
            if "hidden" in part.attrs or re.search("display|visibility", part.attrs.get("style", "")) or (part.has("wide") or part.has("narrow")) and not part.has("page-qr"):
                yield f"hidden: {name}"
    style = re.sub(r"/\*.*?\*/", "", page.all("style")[0].words())
    for hides in re.findall(r"([^{};]+)\{[^{}]*(?:display:\s*none|visibility:\s*(?:hidden|collapse))", style):
        if hides.strip() not in HIDES:
            yield f"the style hides {hides.strip()}"
    for name in ("top", "hop"):
        if "#tailscale" not in [link.attrs.get("href") for node in everything if node.attrs.get("id") == name for link in node.all("a")]:
            yield f"no way on for who opens the page on the phone: {name}"
    for node in page.all("section") + page.all("header"):
        if "AI" in node.words() and node.attrs.get("id") != "later":
            yield "AI is promised outside what is for later"


def _scenes(page: Node) -> Iterator[str]:
    scenes = page.all("figure", "scene")
    if [scene.attrs.get("id") for scene in scenes] != [f"scene-{name}" for name in SCENES]:
        yield f"the scenes are {[scene.attrs.get('id') for scene in scenes]}"
    style, script = page.all("style")[0].words(), " ".join(node.words() for node in page.all("script"))
    if ".scene [data-until] { display: none; }" not in style or "@media print" not in style:
        yield "a scene as it stands is not its last picture"
    if "prefers-reduced-motion" not in script:
        yield "a scene plays though less motion is asked for"
    repeats = [float(count) for rule in re.findall(r"animation(?:-iteration-count)?:([^;}]*)", re.sub(r"\([^)]*\)", "", style)) for count in re.findall(r"(?<![\w.-])\d*\.?\d+(?![\w.%])", rule)]
    if re.search("infinite|alternate", style) or any(count > 3 for count in repeats) or re.search("setInterval|requestAnimationFrame", script) or [node for node in page.walk() if node.tag.startswith("animate") or node.tag in ("marquee", "blink")]:
        yield "something may play for ever"
    for scene in scenes:
        name, says = scene.attrs.get("id"), scene.attrs.get("data-says", "").split()
        leg = next(up for up in scene.above() if up.tag == "section")
        steps = {step.attrs["id"]: step for step in leg.all("li") + leg.all("p", "more") if step.attrs.get("id") in says}
        if not says or set(steps) != set(says):
            yield f"{name} shows a step that is not beside it"
        last = len(says) + 1
        for text in scene.all("text", "press"):
            around = [text, *text.above()]
            first = max(int(node.attrs.get("data-at", "1")) for node in around)
            until = min(int(node.attrs.get("data-until", str(last))) for node in around)
            for frame in range(first, min(until, last - 1) + 1):
                step = steps.get(says[frame - 1])
                if step and _squashed(text.words()) not in _squashed((step.all("p", "do") or [step])[0].words()):
                    yield f"{name}, picture {frame}: {text.words()} is not what is said"
        for part in scene.walk():
            at, until = int(part.attrs.get("data-at", "1")), int(part.attrs.get("data-until", str(last)))
            if not 1 <= at <= until <= last or part.attrs.get("data-until") == str(last):
                yield f"{name} has no picture {at} to {until}"
            places = part.attrs.get("data-to", "").split()
            if places and (len(places) != last or part.attrs.get("transform") != f"translate({places[-1]})"):
                yield f"{name} does not end where it stands without the script"
        if [button.words().partition(":")[0] for button in scene.all("button")] != ["다시 보기", "한 단계씩"] or any(not button.words().partition(":")[2].strip() for button in scene.all("button")):
            yield f"{name} has not its two buttons, each saying of what"


def _reading(page: Node) -> Iterator[str]:
    if [node.attrs.get("lang") for node in page.all("html")] != ["ko"]:
        yield 'no lang="ko"'
    if not page.all("title") or not page.all("title")[0].words():
        yield "no title"
    ids = [node.attrs["id"] for node in page.walk() if "id" in node.attrs]
    for name in sorted({name for name in ids if ids.count(name) > 1}):
        yield f"two of one id: {name}"
    for node in page.walk():
        meant = [node.attrs["href"][1:]] if node.attrs.get("href", "").startswith("#") else []
        meant += [name for by in ("aria-labelledby", "aria-describedby", "data-says") for name in node.attrs.get(by, "").split()]
        for name in meant:
            if name not in ids:
                yield f"points at nothing: {name}"
    levels = [int(node.tag[1]) for node in page.walk() if re.fullmatch("h[1-6]", node.tag)]
    if levels[:1] != [1] or levels.count(1) != 1 or any(after > before + 1 for before, after in zip(levels, levels[1:])):
        yield f"the headings go {levels}"
    for section in page.all("section"):
        if section.attrs.get("aria-labelledby") not in [node.attrs.get("id") for node in section.walk() if re.fullmatch("h[2-6]", node.tag)]:
            yield f"a section without a heading: {section.attrs.get('id')}"
    for picture in page.all("svg"):
        near = [*picture.all("title"), *(said for up in picture.above() if up.tag == "figure" for said in up.all("p", "said"))]
        named = picture.attrs.get("role") == "img" and any(name.words() and name.attrs.get("id") == picture.attrs.get("aria-labelledby") for name in near)
        if not named and picture.attrs.get("aria-hidden") != "true":
            yield f"a picture without a name: {picture.attrs}"
    for code in page.all("code") + page.all("text", "file"):
        if code.words() not in {"CampusLife-Setup.exe", "CampusLife.apk", "study-hub", PAGE}:
            yield f"a name nobody listed: {code.words()}"
    said = page.words(lambda node: node.tag in ("script", "style", "text") or node.has("ui"))
    if found := re.search(rf"{FAMILY}|jemings(?!\.github\.io/CampusLife/)|\S+@\S+", said):
        yield f"names a person: {found[0]}"
    for time in re.findall(r"\d+\s*(?:분|초|시간)", said):
        if time != "5분":
            yield f"a time nobody measured: {time}"


def problems(html: str, read: Callable[[str], str]) -> list[str]:
    """All that is wrong with the page; read gives a file of the repository by its path."""
    tree = Tree()
    tree.feed(html)
    tree.close()
    page = tree.root
    found = [*tree.wrong, *([] if tree.here is page else [f"<{tree.here.tag}> is not closed"])]
    if len(html.encode()) > MOST_BYTES:
        found.append(f"{len(html.encode())} bytes")
    return [*found, *_screen_texts(page, read), *_requests(page), *_path(page), *_scenes(page), *_reading(page)]


def in_the_repository(path: str) -> str:
    return (REPO / path).read_text(encoding="utf-8")


class GuideTest(unittest.TestCase):
    maxDiff = None

    def test_the_page_holds(self):
        self.assertEqual(problems(in_the_repository(GUIDE), in_the_repository), [])

    def test_a_text_changed_at_its_source_is_found(self):
        for path, old, new, expected in (
            (STRINGS, ">찍기<", ">촬영<", "not at its source android:capture_shutter: 찍기"),
            (STRINGS, "</resources>", '<string name="pairing_scan">QR 스캔</string></resources>', "not a word that the page says and the app has no more: pairing_scan: QR 스캔"),
            (STRINGS, 'name="capture_kept"', 'name="capture_is_kept"', "not at its source android:capture_kept: 담았습니다."),
            # Both are still in the module's docstring.
            (HUB + "phone_admin.py", "<button>다시 확인</button>", "<button>한 번 더</button>", "not at its source hub:phone_admin.py: 다시 확인"),
            (HUB + "admin_page.py", ">휴대폰 연결</a>", ">휴대폰 잇기</a>", "not at its source hub:admin_page.py: 휴대폰 연결"),
            (HUB + "admin_page.py", ">Captures</a>", ">담은 것</a>", "not at its source hub:admin_page.py: Captures"),
            (HUB + "admin.py", '{phone_admin.PATH}">휴대폰 연결</a>', '{phone_admin.PATH}">휴대폰 잇기</a>', "not at its source hub:admin.py: 휴대폰 연결"),
            (HUB + "admin.py", ">보기<", ">그림 열기<", "not at its source hub:admin.py: 보기"),
            (SETUP + "campuslife.iss", "FinishedHeadingLabel=CampusLife를 설치했습니다", "; CampusLife를 설치했습니다\nFinishedHeadingLabel=설치 끝", "not at its source setup:campuslife.iss: CampusLife를 설치했습니다"),
        ):
            with self.subTest(expected):
                self.assertIn(old, in_the_repository(path))
                found = problems(in_the_repository(GUIDE), lambda asked: in_the_repository(asked).replace(old, new) if asked == path else in_the_repository(asked))
                self.assertIn(expected, found)

    def test_a_page_that_does_not_hold_is_found(self):
        page = in_the_repository(GUIDE)
        first, second = (re.search(rf'<li class="step" id="{name}".*?</li>\n', page, re.DOTALL)[0] for name in ("sac-control", "sac-settings"))
        start, scan = (re.search(rf'<li class="step" id="{name}"[^>]*>.*?(<p class="do">.*?</p>)', page, re.DOTALL)[1] for name in ("photo-open", "photo-shoot"))
        sac, get = (re.search(rf'<section class="leg rails" id="{name}".*?</section>\n\n', page, re.DOTALL)[0] for name in ("sac", "get"))
        for old, new, expected in (
            ('<b class="ui press" data-from="android:pairing_scan">', '<b class="ui press">', "a screen text without a source: QR 스캔"),
            ('data-from="android:home_connect">Hub에 연결<', 'data-from="android:home_connect">연결<', "not a word that the page says and the app has no more: home_connect: Hub에 연결"),
            (' data-confirms="Tailscale Inc."', "", "a source of nothing: play"),
            ('data-from="outside:play"', 'data-from="outside:shop"', "not at its source outside:shop: Tailscale Inc."),
            (' <time datetime="2026-12-31">2026-12-31</time> 영어', " 영어", "a source without an address and the day it was read: smartscreen"),
            ('data-unconfirmed>실행<', '>실행<', "confirmed by smartscreen or not: 실행"),
            ("이제 휴대폰에서 담은 것은", "‘내 사진’은", "words in quotation marks have no source: ‘내 사진’은 PC로 옵니다. PC"),
            ("</main>", '<img alt="" src="https://example.com/a.gif"></main>', "<img src> may ask for something"),
            ("</main>", "<p>https://example.com</p><style>@import 'a.css';</style></main>", "the style asks for something: @import"),
            ("</main>", "<script>fetch('/a')</script></main>", "the script asks for something: fetch"),
            ("</main>", '<p style="background:url(a.gif)">가</p></main>', "<p style> may ask for something"),
            ("</main>", '<p><a href="https://example.com/">가</a></p></main>', "a link nobody listed: https://example.com/"),
            ("latest/download/CampusLife.apk", "download/v0.1.0/CampusLife.apk", "a link nobody listed: https://github.com/jemings/CampusLife/releases/download/v0.1.0/CampusLife.apk"),
            (first + second, second + first, None),
            (start, scan, "does another thing: photo-open: android:capture_shutter 찍기"),
            (sac + get, get + sac, "Smart App Control does not come before the setup, or what is for later does not come after it"),
            ('data-from="outside:smartscreen" data-unconfirmed>실행 안 함<', 'data-from="outside:ms-control">실행 안 함<', "not at its source outside:ms-control: 실행 안 함"),
            ('data-from="outside:ms-control">앱 &amp; 브라우저 컨트롤<', 'data-from="outside:ms-control">앱 &amp; 브라우저 제어<', "not at its source outside:ms-control: 앱 & 브라우저 제어"),
            ('data-lacks="Windows의 PC 보호|추가 정보|실행|', 'data-confirms="실행" data-lacks="Windows의 PC 보호|추가 정보|', "confirmed by smartscreen or not: 실행"),
            (f'<span class="sr">{UNSURE}</span>', "", "does not tell who listens that it was not confirmed: 소프트웨어 정보"),
            ('<b class="ui press" data-from="android:tab_capture">수집</b>', '<b class="press">담기</b>', "a text that stands out has no source: 담기"),
            ("</main>", "<p><strong>담기</strong>를 누릅니다.</p></main>", "a text that stands out has no source: 담기"),
            ('<p class="more">Tailscale은 창이', '<p class="more"><a class="press" href="#ready">허용</a>을 누릅니다. Tailscale은 창이', "a text that stands out has no source: 허용"),
            ('<p class="more">Tailscale은 창이', '<p class="more"><span class="sample">허용</span>을 누릅니다. Tailscale은 창이', "a text that stands out has no source: 허용"),
            (">Play 스토어의 Tailscale</a>", ">Galaxy Store의 Tailscale</a>", "a text that stands out has no source: Galaxy Store의 Tailscale"),
            ("</b>를 누릅니다.</p>\n<p class=\"more\">이미 골라져", "</b>를 누르지 않습니다.</p>\n<p class=\"more\">이미 골라져", "sac-off does not say just: 끄기를 누릅니다."),
            ("</span>를 눌러 끕니다.", "</span>를 눌러 켭니다.", "blocker-off does not say just: 스위치를 눌러 끕니다."),
            ('id="only-ours"', 'id="only-ours" hidden', "hidden: only-ours"),
            ('<li class="step" id="blocker-on"', '<li style="display:none" class="step" id="blocker-on"', "hidden: blocker-on"),
            ('<ol class="steps" start="22"', '<ol hidden class="steps" start="22"', "hidden: blocker-on"),
            ("</style>", "#blocker-on, .note { display: none; }</style>", "the style hides #blocker-on, .note"),
            ("</main>", "<p><q>담기</q>를 누릅니다.</p></main>", "a text that stands out has no source: 담기"),
            ("</main>", "<p>〈담기〉를 누릅니다.</p></main>", "words in quotation marks have no source: 〈담기〉를 누릅니다."),
            ('<ol class="steps"', '<ol aria-label="담기를 누르는 순서" class="steps"', "words nobody looks up in aria-label: 담기를 누르는 순서"),
            ("막는 창. 계속하는 단추가 없습니다.", "막는 창. 확인을 누릅니다.", "a text that stands out has no source: 막는 창. 확인을 누릅니다."),
            ('fill-rule="evenodd"', 'fill="url(https://example.com/a.svg#b)"', "<path fill> may ask for something"),
            (".6s .9s ease-out both", ".6s .9s ease-out 9999 both", "something may play for ever"),
            ('id="stuck-vpn"', 'id="stuck-arm"', "two of one id: stuck-arm"),
            ('id="stuck-vpn"', 'id="stuck-other"', "points at nothing: stuck-vpn"),
            ("첫 사진 보내기</h2>", "엄마의 첫 사진 보내기</h2>", "names a person: 엄마"),
            ("한 번 실패할 수 있습니다", "1분쯤 늦을 수 있습니다", "a time nobody measured: 1분"),
            (".scene [data-until] { display: none; }", "", "a scene as it stands is not its last picture"),
            ("(prefers-reduced-motion: reduce)", "(any-hover)", "a scene plays though less motion is asked for"),
            (".6s .9s ease-out both", ".6s .9s ease-out infinite", "something may play for ever"),
            ('data-says="meet-scan ', 'data-says="photo-open ', "scene-qr shows a step that is not beside it"),
            ('"meet-scan meet-add meet-point"', '"meet-scan meet-add"', None),
            ('transform="translate(124,134)"', 'transform="translate(96,134)"', "scene-blocker does not end where it stands without the script"),
            ("한 단계씩<", "멈춤<", "scene-sac has not its two buttons, each saying of what"),
            ('<html lang="ko">', "<html>", 'no lang="ko"'),
        ):
            with self.subTest(new[:60]):
                self.assertIn(old, page)
                found = problems(page.replace(old, new, 1), in_the_repository)
                self.assertNotEqual(found, [])
                if expected:
                    self.assertIn(expected, found)

    def test_two_steps_that_swap_their_words_are_found(self):
        page = in_the_repository(GUIDE)
        does = re.findall(r'<li class="(?:step|act)" id="([\w-]+)"[^>]*>.*?(<p class="do">.*?</p>)', page, re.DOTALL)
        self.assertEqual([name for name, _ in does], [name for name, *_ in PATH])
        for (one, first), (other, second) in zip(does, does[1:]):
            with self.subTest(one=one, other=other):
                swapped = page.replace(first, "\0", 1).replace(second, first, 1).replace("\0", second, 1)
                self.assertTrue([said for said in problems(swapped, in_the_repository) if said.startswith("does another thing")])

    def test_a_scene_that_says_its_steps_the_other_way_round_is_found(self):
        page = in_the_repository(GUIDE)
        said = re.findall(r'data-says="([^"]*)"', page)
        self.assertEqual(len(said), len(SCENES))
        for name, says in zip(SCENES, said):
            with self.subTest(name):
                turned = page.replace(f'data-says="{says}"', f'data-says="{" ".join(reversed(says.split()))}"')
                self.assertTrue([found for found in problems(turned, in_the_repository) if found.startswith(f"scene-{name}, picture ")])

    def test_the_page_and_its_list_cannot_go_wrong_together(self):
        page = in_the_repository(GUIDE)
        for name, texts in UNCONFIRMED.items():
            for text in texts.split("|"):
                with self.subTest(text):
                    line = re.search(f'<li id="source-{name}"[^>]*>', page)[0]
                    confirms, lacks = (re.search(rf'{which}="([^"]*)"', line) for which in ("data-confirms", "data-lacks"))
                    left = "|".join(one for one in lacks[1].split("|") if one != text)
                    moved = f'<li id="source-{name}" data-confirms="{"|".join([*([confirms[1]] if confirms else []), text])}"' + (f' data-lacks="{left}">' if left else ">")
                    wrong = page.replace(line, moved).replace(f'data-unconfirmed>{text}</b><span class="sr">{UNSURE}</span>', f">{text}</b>").replace(f"data-unconfirmed>{text}<", f">{text}<")
                    self.assertIn(f"confirmed here or on the page, not both: {name}: {text}", problems(wrong, in_the_repository))
        self.assertIn("confirmed here or on the page, not both: ms-control: 시험 모드", problems(page.replace("평가 모드", "시험 모드"), in_the_repository))

    def test_a_sentence_that_keeps_a_person_safe_cannot_go(self):
        page = in_the_repository(GUIDE)
        for name, sentences in SAFE.items():
            for sentence in sentences:
                with self.subTest(name=name, sentence=sentence):
                    # A tag may stand between any two characters, as in the pressed words.
                    said = re.compile(r"(?:<[^>]*>|\s)*".join(map(re.escape, _squashed(sentence))))
                    here = page.index(f'id="{name}"')
                    without = page[:here] + said.sub(lambda found: "".join(re.findall("<[^>]*>", found[0])), page[here:], count=1)
                    self.assertIn(f"{name} does not say: {sentence}", problems(without, in_the_repository))


if __name__ == "__main__":
    unittest.main()
