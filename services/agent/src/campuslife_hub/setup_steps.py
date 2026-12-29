"""What the Windows setup does with the Hub it installed (#286, packaging/windows/campuslife.iss), a step a process:

  python -I -m campuslife_hub.setup_steps STEP --say FILE

A step exits 0 when it is done and 1 when it failed. FILE is what the setup shows, in Korean and UTF-8: the reason and what
to do when it failed, else what the user should know, often nothing. Any step may run again. In their order:

  look         whether what Task Scheduler holds lets the setup go on; changes nothing
  stop         end the Hub of the data root, from wherever it runs
  init         make the data root, or bring its database to this version
  register     start the Hub at logon, keeping the options an older version left and a task that is off switched off
  others       a line for each other task that starts this Hub too: its name, a tab, the question whether to remove it
  remove-task  remove the one of --name
  start        start the Hub and wait until it answers
  unregister   on removal: remove the tasks that run --launcher, the pythonw of the installation as it was registered
  goodbye      on removal: where the data stays

The data root is the one any command without --root is for. The words are for someone who knows no commands, so they send
to the setup, the Start menu and Task Scheduler's window; the reason is the Hub's own, in English.
"""

from __future__ import annotations

import argparse
import asyncio
import sys
import traceback
from collections.abc import Callable
from pathlib import Path, PureWindowsPath

from . import admin_client, autostart, opening, serve_settings, task_settings
from .autostart import TASK_NAME, AutostartFailed, RegisteredTask
from .core import open_core, safe_data_root
from .data_root import ROOT_ENV, Layout, chosen_data_root
from .task_settings import ServingTask

SETUP_AGAIN = "설치 프로그램을 다시 실행해 주세요"
FAILED = {
    "look": "CampusLife를 저절로 시작하는 작업을 확인하지 못해 설치를 마치지 못했습니다.",
    "stop": "돌고 있는 CampusLife를 끝내지 못해 설치를 마치지 못했습니다.",
    "init": "자료 폴더를 준비하지 못해 설치를 마치지 못했습니다.",
    "register": "로그온할 때 저절로 시작하도록 등록하지 못해 설치를 마치지 못했습니다.",
    "others": "CampusLife를 시작하는 다른 작업이 있는지 확인하지 못했습니다.",
    "remove-task": "작업을 지우지 못했습니다.",
    "start": "CampusLife를 설치했지만 시작하지 못했습니다.",
    "unregister": "로그온할 때 CampusLife를 시작하는 작업을 지우지 못했습니다.",
    "goodbye": "자료 폴더의 위치를 알아내지 못했습니다.",
}
WHAT_TO_DO = {
    "AutostartFailed": f"Windows의 작업 스케줄러가 요청을 받지 않았습니다. PC를 다시 시작한 뒤 {SETUP_AGAIN}.",
    "CopyDamaged": "자료의 사본이 검사를 통과하지 못했습니다. 자료 파일이 손상되었을 수 있습니다. 자료는 바꾸지 않았습니다. 이전 버전을 계속 쓰려면 Windows 설정의 '설치된 앱'에서 CampusLife를 제거하고(자료는 남습니다) 이전 설치 파일을 실행해 주세요. 백업이 있으면 백업에서 복원할 수도 있습니다.",
    "HubStillRuns": f"CampusLife가 1분 안에 끝나지 않았습니다. 하던 일을 마치는 중일 수 있습니다. 잠시 뒤 {SETUP_AGAIN}. 그래도 안 되면 PC를 다시 시작한 뒤 {SETUP_AGAIN}.",
    "NotOurTask": f"작업 스케줄러에 '{TASK_NAME}'와 이름이 같은 다른 작업이 있어 바꾸지 않았습니다. 필요 없는 작업이면 작업 스케줄러에서 지운 뒤 {SETUP_AGAIN}.",
    "TaskOfOtherData": f"작업 스케줄러의 '{TASK_NAME}' 작업이 다른 자료 폴더로 CampusLife를 시작합니다. 그 자료를 계속 쓸 수 있도록 아무것도 바꾸지 않았습니다. 그 자료를 쓰려면 Windows의 사용자 환경 변수 {ROOT_ENV}에 아래에 적힌 폴더를 적고 다시 로그온한 뒤 {SETUP_AGAIN}. 필요 없는 작업이면 작업 스케줄러에서 지운 뒤 {SETUP_AGAIN}.",
    "TooSlow": "아직 시작하는 중일 수 있습니다. 잠시 뒤 시작 메뉴에서 CampusLife를 열어 주세요.",
}
"""Where the words of opening.WHAT_TO_DO do not hold for a setup."""
OTHERWISE = "PC를 다시 시작한 뒤 {again}. 그래도 안 되면 아래에 적힌 것이 원인을 찾는 단서입니다."


class TaskOfOtherData(AutostartFailed):
    pass


def words(step: str, error: BaseException) -> str:
    """What the setup shows when step ended with error."""
    kind = opening.kind_of(error)
    again = "시작 메뉴에서 CampusLife를 열어 주세요" if step == "start" else SETUP_AGAIN
    to_do = WHAT_TO_DO.get(kind) or opening.WHAT_TO_DO.get(kind, "").replace(opening.AGAIN, again) or OTHERWISE.format(again=again)
    if step == "unregister":
        to_do = f"시작 메뉴에서 '작업 스케줄러'를 열고, 작업 스케줄러 라이브러리에서 '{TASK_NAME}'를 지워 주세요. 남아 있어도 프로그램이 없으므로 아무것도 시작하지 않습니다."
    return "\n\n".join([FAILED[step], to_do, f"이유: {opening.said(error)}"])


def _tasks(layout: Layout) -> tuple[list[RegisteredTask], ServingTask | None, task_settings.Held | None]:
    """What Task Scheduler holds, the task the setup's one replaces, and the options not yet in serve.json; an exception
    for whatever must not be replaced."""
    try:
        registered = autostart.registered_tasks()
    except AutostartFailed as why:
        raise task_settings.TasksUnasked(str(why)) from None
    before = task_settings.replaced(layout, TASK_NAME, registered)
    if before is not None and before.root != layout.root:
        raise TaskOfOtherData(f"the task {before.name!r} serves {before.root}, and this setup is for {layout.root}")
    return registered, before, None if layout.serve_settings.exists() else task_settings.held(layout, registered)


def _look(layout: Layout) -> str:
    _tasks(layout)
    return ""


def _stop(layout: Layout) -> str:
    admin_client.stop_and_wait(layout)
    return ""


def _init(layout: Layout) -> str:
    async def init() -> None:
        async with open_core(layout.root, create=True):
            pass

    asyncio.run(init())
    return ""


def _register(layout: Layout) -> str:
    registered, before, held = _tasks(layout)
    off = task_settings.switched_off(layout, TASK_NAME, registered)
    task = autostart.logon_task(layout.root, switched_on=not off)
    autostart.require_launcher(task)
    serve_settings.change(layout.serve_settings, first=held.options if held else None)
    autostart.register(task)
    said = []
    if off:
        said.append(
            "전에 꺼 둔 자동 시작은 그대로 꺼 두었습니다. 로그온할 때 저절로 시작하게 하려면 시작 메뉴에서 '작업 스케줄러'를 열고, 작업 스케줄러"
            f" 라이브러리에서 '{TASK_NAME}'를 오른쪽 클릭한 뒤 '사용'을 누르세요."
        )
    if before is not None and (lost := task_settings.lost_with(before)):
        said.append(f"작업 스케줄러의 옛 작업에 적혀 있던 설정 가운데 저장된 설정과 다른 것은 쓰지 않습니다: {lost}")
    return "\n\n".join(said)


def _others(layout: Layout) -> str:
    asked = []
    for task in task_settings.others_serving(layout, TASK_NAME, autostart.registered_tasks()):
        if task.switched_on:
            lost = task_settings.lost_with(task)
            asked.append(
                f"{task.name}\t작업 스케줄러의 '{task.name}' 작업도 CampusLife를 시작합니다. 옛 버전이 만든 작업이면 옛 프로그램이 대신 시작될 수 있습니다."
                + (f" 이 작업에만 적혀 있는 설정은 작업과 함께 사라집니다: {lost}." if lost else "")
                + " 이 작업을 지울까요?"
            )
    return "".join(f"{line}\n" for line in asked)


def _remove_task(layout: Layout, name: str) -> str:
    if not any(task.name == name for task in task_settings.others_serving(layout, TASK_NAME, autostart.registered_tasks())):
        raise AutostartFailed(f"no task {name!r} serves {layout.root}")
    autostart.unregister(name)
    return ""


def _start(layout: Layout) -> str:
    opening.login_url(layout)
    return ""


def _unregister(launcher: str) -> str:
    here = PureWindowsPath(launcher)
    for name in {
        task.name for task in autostart.registered_tasks()
        if PureWindowsPath(task.command.strip('"')) == here and task.hub_arguments() is not None
    }:
        autostart.unregister(name)
    return ""


def _goodbye(layout: Layout) -> str:
    return (
        f"자료는 지우지 않았습니다. 다음 폴더에 그대로 있습니다.\n{layout.root}\n\n"
        "CampusLife를 다시 설치하면 이 자료를 이어서 씁니다. 자료까지 없애려면 이 폴더를 직접 지우세요. 지우면 되돌릴 수 없습니다.\n\n"
        "휴대폰이나 태블릿을 연결하려고 Tailscale을 켜 두었다면, 그 연결은 Tailscale에 남아 있습니다. 끄려면 시작 메뉴에서 '터미널'을 열고 다음"
        " 한 줄을 넣은 뒤 Enter를 누르세요.\ntailscale serve --https=443 off"
    )


STEPS: dict[str, Callable[[Layout], str]] = {
    "look": _look, "stop": _stop, "init": _init, "register": _register, "others": _others, "start": _start,
    "goodbye": _goodbye,
}


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="campuslife_hub.setup_steps", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    steps = parser.add_subparsers(dest="step", required=True)
    for name in STEPS:
        steps.add_parser(name)
    steps.add_parser("remove-task").add_argument("--name", required=True)
    steps.add_parser("unregister").add_argument("--launcher", required=True)
    for step in steps.choices.values():
        step.add_argument("--say", type=Path, required=True, metavar="FILE")
    return parser


def _done(arguments: argparse.Namespace) -> str:
    if arguments.step == "unregister":
        return _unregister(arguments.launcher)
    layout = Layout(safe_data_root(chosen_data_root(None)))
    return _remove_task(layout, arguments.name) if arguments.step == "remove-task" else STEPS[arguments.step](layout)


def main(argv: list[str] | None = None) -> int:
    arguments = _parser().parse_args(argv)
    try:
        said, code = _done(arguments), 0
    except Exception as error:
        traceback.print_exc()
        said, code = words(arguments.step, error), 1
    arguments.say.write_text(said, encoding="utf-8", newline="\n")
    return code


if __name__ == "__main__":
    sys.exit(main())
