"""What the Windows setup asks of the Hub it installs (#286, packaging/windows/campuslife.iss), a step a process:

  python -I -m campuslife_hub.setup_steps STEP --say FILE

A step exits 0 when it is done and 1 when it failed. FILE is what the setup shows, in Korean and UTF-8: the reason and what
to do when it failed, else what the user should know, often nothing. Any step may run again. In their order:

  look         before anything is changed: whether what Task Scheduler holds and where the data is let the setup go on; what it
               says is for the end, once `register` is done
  end          before the folder is taken away, by a setup or a removal: end each Hub that runs from it, by its own data root
  stop         end the Hub of the data root, from wherever it runs
  init         make the data root, or bring its database to this version
  register     start the Hub at logon, keeping the options an older version left and a task that is off switched off, also
               when the data was moved since
  others       a line for each other task that starts this Hub too: its name, a tab, the question whether to remove it
  remove-task  remove the one of --name
  start        start the Hub and wait until it answers
  leave        on removal, when the folder is gone: remove the tasks that ran it, and say where the data stays

look and end run with the new program before it is installed, and end and leave with the installed one on removal. --program is
the folder of the installation. The data root is the one any command without --root is for. The words are for someone who
knows no commands, so they send to the setup, the Start menu and Task Scheduler's window; the reason is the Hub's own, in
English.
"""

from __future__ import annotations

import argparse
import asyncio
import os
import subprocess
import sys
import traceback
from collections.abc import Callable, Iterable, Sequence
from dataclasses import dataclass, replace
from pathlib import Path, PureWindowsPath

from . import admin_client, autostart, opening, serve_settings, task_settings
from .autostart import TASK_NAME, AutostartFailed, RegisteredTask
from .core import open_core, safe_data_root
from .data_root import ROOT_ENV, Layout, chosen_data_root
from .task_settings import ServingTask

SETUP_AGAIN = "설치 프로그램을 다시 실행해 주세요"
AGAIN = {"start": "시작 메뉴에서 CampusLife를 열어 주세요", "end": "다시 시도해 주세요"}
"""What to do once the reason is mended, by step; the setup again for the others."""
FAILED = {
    "look": "CampusLife를 설치하지 않았습니다. 지금 있는 프로그램과 자료는 그대로입니다.",
    "end": "돌고 있는 CampusLife를 끝내지 못했습니다.",
    "stop": "돌고 있는 CampusLife를 끝내지 못해 설치를 마치지 못했습니다.",
    "init": "자료 폴더를 준비하지 못해 설치를 마치지 못했습니다.",
    "register": "로그온할 때 저절로 시작하도록 등록하지 못해 설치를 마치지 못했습니다.",
    "others": "CampusLife를 시작하는 다른 작업이 있는지 확인하지 못했습니다.",
    "remove-task": "작업을 지우지 못했습니다.",
    "start": "CampusLife를 설치했지만 시작하지 못했습니다.",
    "leave": "자료의 위치를 확인하지 못했습니다.",
}
ELSEWHERE = f"사용자 환경 변수 {ROOT_ENV}에"
MOVED = "옮긴 곳(바로 안에 database 폴더가 있고, 그 안에 campuslife.sqlite3 파일이 있는 폴더)"
WHAT_TO_DO = {
    "AdminTokenUnusable": "로그인에 쓰는 파일(admin.token)을 이 Windows 사용자가 읽을 수 없습니다. 자료 폴더의 admin.token을 지운 뒤 {again}. 새로 만듭니다.",
    "AutostartFailed": "Windows의 작업 스케줄러가 요청을 받지 않았습니다. PC를 다시 시작한 뒤 {again}.",
    "CopyDamaged": "자료의 사본이 검사를 통과하지 못했습니다. 자료 파일이 손상되었을 수 있습니다. 자료는 바꾸지 않았습니다. 이전 버전을 계속 쓰려면 Windows 설정의 '설치된 앱'에서 CampusLife를 제거하고(자료는 남습니다) 이전 설치 파일을 실행해 주세요. 백업이 있으면 백업에서 복원할 수도 있습니다.",
    "DataInProgram": f"CampusLife의 자료 폴더로 정해 둔 곳이 프로그램 폴더 안에 있습니다. 업데이트하거나 제거할 때 자료까지 지워질 수 있어 아무것도 바꾸지 않았습니다. 자료가 거기 있으면 프로그램 폴더 밖으로 옮겨 주세요. 일부를 이미 옮겼으면 나머지도 그것과 함께 두고, 필요 없으면 지우세요. Windows의 {ELSEWHERE} {MOVED}을 적고(기본 폴더를 쓰려면 그 변수를 지우고) 다시 로그온한 뒤 {{again}}.",
    "DataPartLeft": f"작업 스케줄러의 '{TASK_NAME}' 작업이 여는 폴더에 자료의 일부만 남아 있습니다. 설정이나 원본 파일을 잃지 않도록 아무것도 바꾸지 않았습니다. 아래에 적힌 것을 자료를 {MOVED}에 함께 두고 {{again}}. 같은 이름의 폴더가 이미 있으면 그 안에 합치세요. 필요 없으면 아래에 적힌 것을 있던 곳에서 지운 뒤 {{again}}.",
    "HubStillRuns": "CampusLife가 1분 안에 끝나지 않았습니다. 하던 일을 마치는 중일 수 있습니다. 잠시 뒤 {again}. 그래도 안 되면 PC를 다시 시작한 뒤 {again}.",
    "MigrationFailed": "자료를 새 버전에 맞게 바꾸지 못했습니다. 바꾸기 전의 사본이 자료 폴더의 database 폴더에 있으니 지우지 마세요. 디스크에 빈 자리가 있는지 확인하고 PC를 다시 시작한 뒤 {again}. 그래도 안 되면 그 사본으로 이전 버전에 되돌려야 합니다. 그때는 아래에 적힌 이유를 적어 두세요.",
    "NotOurTask": f"작업 스케줄러에 '{TASK_NAME}'와 이름이 같은 다른 작업이 있어 바꾸지 않았습니다. 필요 없는 작업이면 작업 스케줄러에서 지운 뒤 {{again}}.",
    "SettingsUnusable": opening.WHAT_TO_DO["SettingsUnusable"] + " 아래에 적힌 파일의 잘못된 값을 고치거나, 설정이 사라져도 되면 그 파일을 지운 뒤 {again}.",
    "TaskOfOtherData": f"작업 스케줄러의 '{TASK_NAME}' 작업이 다른 자료 폴더로 CampusLife를 시작합니다. 그 자료를 계속 쓸 수 있도록 그 작업을 바꾸지 않았습니다. 그 자료를 쓰려면 Windows의 {ELSEWHERE} 아래에 적힌 폴더를 적고 다시 로그온한 뒤 {{again}}. 필요 없는 작업이면 작업 스케줄러에서 지운 뒤 {{again}}.",
    "TaskOfMissingData": f"작업 스케줄러의 '{TASK_NAME}' 작업은 지금 자료가 없는 폴더로 CampusLife를 시작합니다. 자료를 다른 곳으로 옮겼으면, Windows의 {ELSEWHERE} {MOVED}을 적고 다시 로그온한 뒤 {{again}}. 자료가 빼 둔 드라이브에 있으면 드라이브를 연결한 뒤 {{again}}. 그 자료가 이제 필요 없으면 그 작업을 작업 스케줄러에서 지운 뒤 {{again}}.",
    "TooSlow": "아직 시작하는 중일 수 있습니다. 잠시 뒤 시작 메뉴에서 CampusLife를 열어 주세요.",
    "UnsafeDataRoot": f"자료 폴더가 OneDrive나 Dropbox 같은 동기화 폴더 안에 있거나 네트워크 위치에 있습니다. 이 PC의 다른 곳으로 옮긴 뒤, Windows의 {ELSEWHERE} 새 위치를 적고 다시 로그온한 다음 {{again}}.",
}
"""Where the words of opening.WHAT_TO_DO do not hold for a setup, or do not say what to do."""
OTHERWISE = "PC를 다시 시작한 뒤 {again}. 그래도 안 되면 아래에 적힌 것이 원인을 찾는 단서입니다."
IN_TASK_SCHEDULER = "시작 메뉴에서 '작업 스케줄러'를 열고, 작업 스케줄러 라이브러리에서"


class TaskOfOtherData(AutostartFailed):
    pass


class TaskOfMissingData(TaskOfOtherData):
    pass


class DataPartLeft(AutostartFailed):
    pass


class DataInProgram(Exception):
    pass


def words(step: str, error: BaseException) -> str:
    """What the setup shows when step ended with error."""
    kind = opening.kind_of(error)
    to_do = WHAT_TO_DO.get(kind) or opening.WHAT_TO_DO.get(kind, OTHERWISE).replace(opening.AGAIN, "{again}")
    return "\n\n".join([FAILED[step], to_do.replace("{again}", AGAIN.get(step, SETUP_AGAIN)), f"이유: {opening.said(error)}", *getattr(error, "__notes__", [])])


def _runs(task: RegisteredTask, program: Path) -> bool:
    """Whether it runs the CLI with the Python of that installation."""
    return PureWindowsPath(task.command.strip('"')).is_relative_to(PureWindowsPath(program)) and task.hub_arguments() is not None


def _roots(tasks: Iterable[RegisteredTask]) -> list[Path]:
    return [found.root for task in tasks if (found := task_settings.serving(task)) is not None]


DATABASE = "database\\campuslife.sqlite3"


def _still_in(old: Path, layout: Layout) -> list[str]:
    """What of a data root is in old, which a task or a Hub is for: DATABASE when the data is there; else, by name, a rest
    that must not be lost; nothing when the data was moved. Settings and keys count only where the data root has none."""
    there = Layout(old)
    if there.database.is_file():
        return [DATABASE]
    files = [there.database.parent, there.blobs]
    files += [path for path in (there.serve_settings, there.provider_keys) if old == layout.root or not (layout.root / path.name).exists()]
    return [path.name for path in files if path.exists()]


def _left_in(old: Path, names: Iterable[str]) -> str:
    return f"{old}에 남아 있는 것: {', '.join(names)}"


def _require_data_outside(program: Path, layout: Layout, others: Iterable[Path], *, whatever_is_there: bool) -> None:
    """The setup itself looks into the folder for data (campuslife.iss); this is for what points there: the data root, with
    whatever_is_there even before it holds anything, and others that hold data or a rest of it."""
    folder = program.resolve()
    for root in dict.fromkeys([layout.root, *others]):
        if not root.is_relative_to(folder):
            continue
        still = _still_in(root, layout)
        if still or (whatever_is_there and root == layout.root):
            error = DataInProgram(f"the data root {root} is in {folder}, which the setup replaces and a removal deletes")
            if still:
                error.add_note(_left_in(root, still))
            raise error


def _data_of_tasks(tasks: Iterable[RegisteredTask], program: Path) -> list[Path]:
    return _roots(task for task in tasks if _runs(task, program))


@dataclass(frozen=True)
class _Found:
    registered: Sequence[RegisteredTask]
    before: ServingTask | None
    """The task the setup's one replaces, as one on the data root."""
    held: task_settings.Held | None
    """The options not yet in serve.json."""
    moved_from: Path | None
    """What the task was for, where the data was moved to the data root since."""


def _tasks(layout: Layout, program: Path | None = None) -> _Found:
    """What Task Scheduler holds; an exception for whatever must not be replaced, and before that for data in the folder of
    the program."""
    try:
        registered = autostart.registered_tasks()
    except AutostartFailed as why:
        raise task_settings.TasksUnasked(str(why)) from None
    if program is not None:
        _require_data_outside(program, layout, _data_of_tasks(registered, program), whatever_is_there=True)
    before, moved_from = task_settings.replaced(layout, TASK_NAME, registered), None
    if before is not None and before.root != layout.root:
        _require_moved(layout, before)
        before, moved_from = replace(before, root=layout.root), before.root
    held = None if layout.serve_settings.exists() else task_settings.held(layout, registered, moved_from=moved_from)
    return _Found(registered, before, held, moved_from)


def _require_moved(layout: Layout, task: ServingTask) -> None:
    """Only who chose a place in which there is a Hub has moved the data there. Who forgot the variable, or whose drive is
    not connected, would get the default folder without a word, empty or old."""
    still = _still_in(task.root, layout)
    if not still and os.environ.get(ROOT_ENV) and layout.database.is_file():
        return
    kind = TaskOfOtherData if still == [DATABASE] else DataPartLeft if still else TaskOfMissingData
    error = kind(f"the task {task.name!r} serves {task.root}, and this setup is for {layout.root}")
    if kind is DataPartLeft:
        error.add_note(_left_in(task.root, still))
    elif lost := task_settings.lost_with(task):
        error.add_note(f"그 작업에만 적혀 있는 설정은 작업을 지우면 함께 사라집니다: {lost}")
    raise error


def _look(layout: Layout, program: Path) -> str:
    found = _tasks(layout, program)
    if not layout.database.is_file() or found.before is not None or task_settings.others_serving(layout, TASK_NAME, found.registered):
        return ""
    return (
        "로그온할 때 CampusLife를 시작하는 작업이 없어 다시 만들었습니다. 저절로 시작하지 않게 하려면"
        f" {IN_TASK_SCHEDULER} '{TASK_NAME}'를 오른쪽 클릭한 뒤 '사용 안 함'을 누르세요. 꺼 두면 업데이트한 뒤에도 꺼져 있습니다."
    )


def _end(layout: Layout, program: Path, commands: Path | None) -> str:
    """commands holds the command line of each Hub that runs from the folder; without it that is not known, and the Hub of
    the data root is ended."""
    hubs = [layout.root] if commands is None else _roots(autostart.running(line) for line in commands.read_text(encoding="utf-8-sig").splitlines() if line)
    try:
        registered = autostart.registered_tasks()
    except AutostartFailed:
        traceback.print_exc()
        registered = []
    _require_data_outside(program, layout, [*hubs, *_data_of_tasks(registered, program)], whatever_is_there=False)
    ended = []
    for root in dict.fromkeys(hubs):
        try:
            # Whoever started one with a relative --root is told by the setup that it still runs.
            if admin_client.stop_and_wait(Layout(root)):
                ended.append(root)
        except Exception as error:
            if ended:
                error.add_note(_said_to_be_ended(ended))
            raise
    others = [root for root in ended if root != layout.root]
    return _said_to_be_ended(others) if others else ""


def _said_to_be_ended(roots: Iterable[Path]) -> str:
    return "\n".join(["다음 자료 폴더로 돌던 CampusLife는 끝냈습니다. 그 자료는 그대로 있고, CampusLife를 다시 시작하지는 않았습니다.", *map(str, roots)])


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
    found = _tasks(layout)
    off = task_settings.switched_off(layout, TASK_NAME, found.registered, moved_from=found.moved_from)
    task = autostart.logon_task(layout.root, switched_on=not off)
    autostart.require_launcher(task)
    serve_settings.change(layout.serve_settings, first=found.held.options if found.held else None)
    autostart.register(task)
    said = []
    if found.moved_from is not None:
        said.append(
            f"로그온할 때 CampusLife를 시작하는 작업이 여는 자료를 바꿨습니다.\n전: {found.moved_from}\n지금: {layout.root}\n"
            f"전의 자료를 계속 쓰려면, Windows의 {ELSEWHERE} 전의 폴더를 적고, 작업 스케줄러에서 '{TASK_NAME}' 작업을 지우고, 다시 로그온한 뒤"
            f" {SETUP_AGAIN}."
        )
        if found.held is not None and found.held.options:
            taken = subprocess.list2cmdline(serve_settings.as_flags(found.held.options))
            said.append(f"옛 작업에 적혀 있던 설정은 지금 자료의 설정에 넣었습니다: {taken}\n전의 자료로 돌아가면 이 설정은 다시 넣어야 합니다.")
    if off:
        said.append(
            "전에 꺼 둔 자동 시작은 그대로 꺼 두었습니다. 로그온할 때 저절로 시작하게 하려면"
            f" {IN_TASK_SCHEDULER} '{TASK_NAME}'를 오른쪽 클릭한 뒤 '사용'을 누르세요."
        )
    if found.before is not None and (lost := task_settings.lost_with(found.before)):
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


def _leave(layout: Layout, program: Path) -> str:
    """Says everything whatever fails: nobody runs a removal again."""
    ours, unseen, kept = [], False, []
    try:
        ours = [task for task in autostart.registered_tasks() if _runs(task, program)]
    except AutostartFailed:
        traceback.print_exc()
        unseen = True
    for name in dict.fromkeys(task.name for task in ours):
        try:
            autostart.unregister(name)
        except AutostartFailed:
            traceback.print_exc()
            kept.append(f"'{name}'")
    # Whoever moved the data out of the program's folder, as the setup asked, may still have its task.
    roots = [root for root in _roots(ours) if root.exists() or not root.is_relative_to(program.resolve())]
    said = [_where_the_data_is(layout, roots)]
    if unseen:
        said.append(f"작업 스케줄러가 답하지 않아, 로그온할 때 CampusLife를 시작하는 작업을 지우지 못했습니다. {IN_TASK_SCHEDULER} '{TASK_NAME}'가 있으면 지워 주세요.")
    if kept:
        said.append(f"로그온할 때 CampusLife를 시작하는 작업을 지우지 못했습니다. {IN_TASK_SCHEDULER} {', '.join(kept)}를 지워 주세요.")
    said.append(
        "휴대폰이나 태블릿을 연결하려고 Tailscale을 켜 두었다면, 그 연결은 Tailscale에 남아 있습니다. 끄려면 시작 메뉴에서 '터미널'을 열고 다음"
        " 한 줄을 넣은 뒤 Enter를 누르세요.\ntailscale serve --https=443 off"
    )
    return "\n\n".join(said)


def _where_the_data_is(layout: Layout, of_tasks: Iterable[Path]) -> str:
    roots = list(dict.fromkeys([*([layout.root] if layout.root.exists() else []), *of_tasks]))
    if not roots:
        return "이 PC에서 CampusLife의 자료 폴더를 찾지 못했습니다. 다른 곳에 두었다면 그대로 있습니다."
    folders = "\n".join(map(str, roots))
    again = "CampusLife를 다시 설치하면 이 자료를 이어서 씁니다."
    if roots != [layout.root]:
        again = (
            f"CampusLife를 다시 설치하면 {layout.root}의 자료를 씁니다. 다른 폴더의 자료를 이어서 쓰려면, 먼저 Windows의 {ELSEWHERE}"
            " 그 폴더를 적고 다시 로그온하세요."
        )
    return f"자료는 지우지 않았습니다. 다음 폴더에 그대로 있습니다.\n{folders}\n\n{again} 자료까지 없애려면 폴더를 직접 지우세요. 지우면 되돌릴 수 없습니다."


STEPS: dict[str, Callable[[Layout], str]] = {"stop": _stop, "init": _init, "register": _register, "others": _others, "start": _start}


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="campuslife_hub.setup_steps", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    steps = parser.add_subparsers(dest="step", required=True)
    for name in STEPS:
        steps.add_parser(name)
    steps.add_parser("remove-task").add_argument("--name", required=True)
    for name in ("look", "end", "leave"):
        steps.add_parser(name).add_argument("--program", type=Path, required=True, metavar="FOLDER")
    steps.choices["end"].add_argument("--commands", type=Path, metavar="FILE")
    for step in steps.choices.values():
        step.add_argument("--say", type=Path, required=True, metavar="FILE")
    return parser


def _done(arguments: argparse.Namespace) -> str:
    root = chosen_data_root(None)
    # A data root the Hub refuses keeps no one from removing the program.
    layout = Layout(root.resolve() if arguments.step in ("end", "leave") else safe_data_root(root))
    match arguments.step:
        case "look":
            return _look(layout, arguments.program)
        case "end":
            return _end(layout, arguments.program, arguments.commands)
        case "leave":
            return _leave(layout, arguments.program)
        case "remove-task":
            return _remove_task(layout, arguments.name)
        case step:
            return STEPS[step](layout)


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
