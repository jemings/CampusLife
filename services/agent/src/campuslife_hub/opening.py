"""`campuslife-hub open` (#286 decision 9): a one-time login link to the Hub of a data root, which is started when none
serves. The Start menu runs it through pythonw, so what goes wrong is shown in a window there (window_text, show).

The Hub started runs what the logon task runs and outlives this command and its window. Of two started at once, by two
opens or by an open and the logon task, hub.lock lets one serve; the other ends, and whoever started it waits for the one
that serves. A Hub that does not start says why in a file it is given (serve --say-why-to): under pythonw it has no other
way to say it to who started it, and its log is not made where there is no Hub.
"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import time
from collections.abc import Callable
from pathlib import Path

from . import admin_client, autostart, host, task_settings
from .admin_client import HubDidNotAnswer, HubNotServing
from .data_root import Layout
from .lock import AlreadyRunning

START_WAIT_S = 180.0
"""How long the Hub is given to answer. It serves within seconds; but first it asks LibreOffice, unopkg and ffmpeg their
versions, which may take 60, 60 and 30 s (office_tool, ffmpeg_tool), and after an update it copies and migrates the
database. A Hub that takes longer is left running: it may be migrating."""
ANSWER_S = 10.0
LOOK_EVERY_S = 0.1
SAY_WHY_TO = "--say-why-to"


class HubDidNotStart(Exception):
    def __init__(self, said: str, *, kind: str | None = None):
        super().__init__(said)
        self.kind = kind
        """The name of the exception that ended the Hub, or None when it named none."""


class TooSlow(HubDidNotStart):
    pass


def said(error: BaseException) -> str:
    """The words of error, or its kind when it has none."""
    return str(error) or type(error).__name__


def leave_why(path: Path, error: BaseException) -> None:
    """What the Hub started with SAY_WHY_TO leaves for who started it, who may be gone by now, and the file's folder too."""
    try:
        path.write_text(json.dumps({"kind": type(error).__name__, "said": said(error)}), encoding="utf-8")
    except OSError:
        pass


class _Started:
    """A Hub started on a data root by this process, and why it ended if it did."""

    def __init__(self, layout: Layout, why: Path) -> None:
        why.unlink(missing_ok=True)
        self._why = why
        command = [str(autostart.launcher()), *autostart.serving(layout.root), SAY_WHY_TO, str(why)]
        directory = layout.root if layout.root.is_dir() else None
        streams = {"stdin": subprocess.DEVNULL, "stdout": subprocess.DEVNULL, "stderr": subprocess.DEVNULL}
        try:
            if sys.platform != "win32":
                self._process = subprocess.Popen(command, cwd=directory, start_new_session=True, **streams)
                return
            try:
                self._process = subprocess.Popen(
                    command, cwd=directory, creationflags=subprocess.CREATE_NEW_PROCESS_GROUP | subprocess.CREATE_BREAKAWAY_FROM_JOB, **streams
                )
            except PermissionError:
                # The job this command runs in lets nothing leave it; the Hub then lasts as long as that job does.
                self._process = subprocess.Popen(command, cwd=directory, creationflags=subprocess.CREATE_NEW_PROCESS_GROUP, **streams)
        except OSError as error:
            raise HubDidNotStart(f"{command[0]} cannot be started: {error}") from None

    def failed(self) -> HubDidNotStart | None:
        """Why it ended; None while it runs."""
        code = self._process.poll()
        if code is None:
            return None
        try:
            left = json.loads(self._why.read_text(encoding="utf-8"))
            return HubDidNotStart(str(left["said"]), kind=str(left["kind"]))
        except (OSError, ValueError, KeyError, TypeError):
            return HubDidNotStart(f"it ended with exit code {code} and gave no reason")


def login_url(layout: Layout, *, taken: Callable[[task_settings.Held | None], None] = lambda held: None) -> str:
    """A one-time login link to the Hub of layout, once it answers; HubDidNotStart with the reason the Hub gave. A Hub is
    started only with the settings its data root has: while it has no serve.json they are those an older version left in
    Task Scheduler, and taken is told of them (task_settings)."""
    deadline = time.monotonic() + START_WAIT_S
    started, unanswered = None, None
    with tempfile.TemporaryDirectory(prefix="campuslife-open-", ignore_cleanup_errors=True) as folder:
        while True:
            # Looking for a Hub takes its lock for a moment, so a Hub on its way is looked for only once it left its port.
            if started is None or layout.admin_port.exists():
                try:
                    return admin_client.login_url(layout, timeout_s=ANSWER_S)
                except HubNotServing:
                    pass
                except (HubDidNotAnswer, ConnectionError) as error:
                    unanswered = error
            if started is not None and (failed := started.failed()) is not None:
                if failed.kind != AlreadyRunning.__name__:
                    raise failed
                started = None
            if started is None and admin_client.no_hub_holds_the_lock(layout):
                if host.holds_hub(layout):
                    taken(task_settings.settle(layout))
                started = _Started(layout, Path(folder) / "why.json")
            if time.monotonic() >= deadline:
                raise TooSlow(
                    f"the Hub of {layout.root} did not answer within {START_WAIT_S:.0f} s"
                    + (f" ({unanswered})" if unanswered else "")
                    + "; it may still be starting, so try again in a while"
                )
            time.sleep(LOOK_EVERY_S)


TITLE = "CampusLife"
AGAIN = "다시 열어 주세요"
WHAT_TO_DO = {
    "AlreadyRunning": "다른 CampusLife 작업이 자료 폴더를 쓰고 있습니다. 잠시 뒤 다시 열어 주세요.",
    "AdminTokenUnusable": "로그인에 쓰는 파일(admin.token)을 이 Windows 사용자가 읽을 수 없습니다. 자료 폴더의 admin.token을 지운 뒤 다시 열면 새로 만듭니다.",
    "CopyDamaged": "자료의 사본이 검사를 통과하지 못했습니다. 자료 파일이 손상되었을 수 있습니다. 자료는 바꾸지 않았습니다. 이전 버전을 계속 쓰거나 백업에서 복원해 주세요.",
    "DatabaseTooNew": "자료가 더 새로운 버전의 CampusLife로 바뀌어 있습니다. 최신 버전을 설치해 주세요.",
    "HubDidNotAnswer": "CampusLife가 돌고 있지만 답하지 않습니다. 잠시 뒤 다시 열어 주세요.",
    "MigrationCopyFailed": "새 버전에 맞게 바꾸기 전에 자료의 사본을 쓰지 못했습니다. 자료는 그대로입니다. 자료 폴더에 쓸 수 있는지 확인한 뒤 다시 열어 주세요.",
    "MigrationFailed": "자료를 새 버전에 맞게 바꾸지 못했습니다. 바꾸기 전의 사본이 자료 폴더의 database 폴더에 있습니다.",
    "NoBrowser": "인터넷 브라우저를 열지 못했습니다. Windows 설정에서 기본 브라우저를 정한 뒤 다시 열어 주세요.",
    "NoRoomForCopy": "새 버전에 맞게 바꾸기 전에 자료의 사본을 둘 자리가 없습니다. 자료는 그대로입니다. 디스크 공간을 늘린 뒤 다시 열어 주세요.",
    "NotInitialized": "이 PC에 CampusLife의 자료 폴더가 없습니다. 설치 파일을 다시 실행해 주세요.",
    "PortTaken": "CampusLife가 쓰는 포트를 다른 프로그램이 쓰고 있습니다. 그 프로그램을 끄거나 PC를 다시 시작한 뒤 다시 열어 주세요.",
    "SettingsBusy": "다른 프로그램이 CampusLife의 설정을 바꾸고 있습니다. 잠시 뒤 다시 열어 주세요.",
    "SettingsUnusable": "CampusLife의 설정 파일을 읽을 수 없거나 잘못된 값이 들어 있습니다. 그 파일을 지우면 파일에 적힌 설정은 모두 사라지고 기본 설정으로 시작합니다. 휴지통 보관 기간도 30일로 돌아가서, 더 길게 정해 두었다면 지운 지 30일이 지난 자료가 휴지통에서 완전히 지워집니다. 작업 스케줄러에 CampusLife를 시작하는 작업이 있으면 그 작업에 적혀 있는 설정만 다시 가져옵니다. 그 설정이 작업마다 다르거나(설정이 없는 작업도 셉니다) 읽을 수 없으면 시작하지 않고 할 일을 알립니다.",
    "TasksDiffer": "작업 스케줄러에 CampusLife를 시작하는 작업이 여럿이고 설정이 서로 달라 시작하지 않았습니다. 아래에 작업마다 설정이 적혀 있습니다(none은 설정 없음). 작업을 지우면 그 설정도 사라집니다. 맞는 설정이 적힌 작업 하나만 남기고 나머지를 작업 스케줄러에서 지운 뒤 다시 열어 주세요.",
    "TasksUnasked": "Windows의 작업 스케줄러가 답하지 않아 시작하지 않았습니다. 잠시 뒤 다시 열어 주세요. 그래도 안 되면 PC를 다시 시작한 뒤 다시 열어 주세요. 아래에 적힌 것은 원인을 찾는 단서입니다.",
    "TasksUnread": "작업 스케줄러의 작업에 CampusLife가 쓸 수 없는 설정이 적혀 있어 시작하지 않았습니다. 작업 스케줄러에서 아래에 적힌 작업을 열고, 동작 탭에서 serve 뒤에 적힌 잘못된 설정을 고친 뒤 다시 열어 주세요.",
    "TooSlow": "아직 시작하는 중일 수 있습니다. 잠시 뒤 다시 열어 주세요.",
    "UnsafeDataRoot": "자료 폴더가 OneDrive나 Dropbox 같은 동기화 폴더 안에 있습니다. 동기화 폴더 밖으로 옮겨야 합니다.",
}
"""By the name of the exception, which is all the Hub that ended leaves of it."""
OTHERWISE = "PC를 다시 시작한 뒤 다시 열어 보세요. 그래도 열리지 않으면 아래에 적힌 것이 원인을 찾는 단서입니다."


class NoBrowser(Exception):
    pass


def kind_of(error: BaseException) -> str:
    """The name of the exception, as WHAT_TO_DO has it: that of the one that ended the Hub, when error tells of a Hub."""
    return getattr(error, "kind", None) or type(error).__name__


def window_text(error: BaseException, log: Path | None) -> str:
    """What the window says of error: what to do in Korean, the reason as the Hub gave it, and where its log is."""
    kind = kind_of(error)
    parts = ["CampusLife를 열지 못했습니다.", WHAT_TO_DO.get(kind, OTHERWISE), f"이유: {str(error) or kind}"]
    return "\n\n".join(parts if log is None else [*parts, f"기록: {log}"])


def show(text: str) -> None:
    """A window with text, until it is closed; nothing where there is none to show."""
    if sys.platform == "win32":
        import ctypes

        mb_iconerror, mb_setforeground = 0x10, 0x10000
        ctypes.windll.user32.MessageBoxW(None, text, TITLE, mb_iconerror | mb_setforeground)
