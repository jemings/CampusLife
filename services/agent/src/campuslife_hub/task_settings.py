"""The options of serve an older version left in Task Scheduler (#286 decision 4, D44).

Before serve.json its options stood in the arguments of the logon task, under whatever name it was registered. Until the
file is there, whoever needs the settings of a data root (open before it starts a Hub, `settings`, `autostart register`)
takes them from there through settle() or held(), so none is dropped without a word: a Hub on defaults empties the trash of
someone who keeps it for a year within an hour. Once the file is there no option is taken from a task. But a task that still
gives serve options goes on giving them to the Hub it starts, where they come before the file's, or keep it from starting
when serve does not take them. So `settings` says so each time (giving_now), until `autostart register` has replaced
the task or it is switched off.

A task is known by what it runs, parsed as Windows and the CLI parse it: the Hub's CLI, its serve command, and the data
root that command would serve. Any other task is left alone, and not spoken of.
"""

from __future__ import annotations

import argparse
import contextlib
import io
import subprocess
from collections.abc import Collection, Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path

from . import autostart, serve_settings
from .autostart import AutostartFailed, NotOurTask, RegisteredTask
from .core import UnsafeDataRoot, safe_data_root
from .data_root import Layout, chosen_data_root
from .db import StartupRefused
from .serve_settings import OPTIONS, Value


class TasksUnread(AutostartFailed):
    pass


class TasksUnasked(AutostartFailed):
    pass


class TasksDiffer(AutostartFailed):
    pass


@dataclass(frozen=True)
class ServingTask:
    """A task that serves a data root."""

    name: str
    root: Path
    flags: Sequence[str]
    given: Mapping[str, Value] | None
    """The options it gives serve; None when serve does not take its flags."""
    refused: str = ""
    switched_on: bool = True

    @property
    def options(self) -> Mapping[str, Value] | None:
        """Those that differ from their defaults."""
        return None if self.given is None else {name: value for name, value in self.given.items() if value != OPTIONS[name].default}


@dataclass(frozen=True)
class Held:
    """What the tasks that serve a data root give serve."""

    options: Mapping[str, Value]
    tasks: Sequence[ServingTask] = ()
    passed_over: str = ""
    """Why something could not be read, where options given stand for it."""


class _NotTaken(Exception):
    pass


def _parsed(parser: argparse.ArgumentParser, arguments: Sequence[str]) -> argparse.Namespace:
    said = io.StringIO()
    try:
        with contextlib.redirect_stderr(said), contextlib.redirect_stdout(said):
            return parser.parse_args(arguments)
    except SystemExit:
        raise _NotTaken(said.getvalue().strip().rpartition("\n")[2]) from None


def _command_line() -> argparse.ArgumentParser:
    """As much of the CLI as says which data root a command is for, whatever is after the command."""
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument("--root", type=Path)
    parser.add_argument("command")
    parser.add_argument("flags", nargs=argparse.REMAINDER)
    return parser


def serving(task: RegisteredTask) -> ServingTask | None:
    """The task as one that serves a data root; None when it does something else."""
    arguments = task.hub_arguments()
    if arguments is None:
        return None
    try:
        command = _parsed(_command_line(), arguments)
        if command.command != "serve":
            return None
        root = safe_data_root(Path(task.working_directory, chosen_data_root(command.root)))
    except (_NotTaken, UnsafeDataRoot, StartupRefused, OSError):
        return None
    try:
        given = serve_settings.given_flags(_parsed(serve_settings.add_flags(argparse.ArgumentParser(add_help=False)), command.flags))
    except _NotTaken as why:
        return ServingTask(task.name, root, command.flags, None, str(why), task.switched_on)
    return ServingTask(task.name, root, command.flags, given, switched_on=task.switched_on)


def unasked(layout: Layout, why: AutostartFailed) -> TasksUnasked:
    command = autostart.command_line(layout.root, "autostart", "register", "--trash-days", str(OPTIONS["trash-days"].default))
    return TasksUnasked(
        "Task Scheduler did not say whether a task holds options for serve, so nothing was changed or started"
        f" ({why}). Try again in a while, or after a restart of the PC. If that does not help and an older version was ever set up here, look"
        " in Task Scheduler at the Actions tab of each task it left: add the options after `serve` to the command below, or they are lost."
        f" Only where there are none, or no older version ever was, run it as it is. It has the Hub start at logon too:\n{command}"
    )


def held(layout: Layout, registered: Sequence[RegisteredTask], *, given: bool = False, moved_from: Path | None = None) -> Held | None:
    """What those of the registered tasks that serve layout, or the place its data was moved from, give serve; None when none
    does. TasksDiffer when they do not agree, and TasksUnread when one cannot be read, unless options given to the command
    stand for what it holds."""
    ours = _serving_root(layout, registered, moved_from)
    unread = [task for task in ours if task.options is None]
    why = " and ".join(f"{task.name!r} ({task.refused})" for task in unread)
    if unread and not given:
        flags = ", ".join(f"--{option.name}" if option.check else f"--no-{option.name}" for option in OPTIONS.values())
        raise TasksUnread(
            f"serve does not take the options a task gives it, so nothing was changed or started: {why}. Mend them in Task Scheduler, on"
            f" the task's Actions tab after `serve`, and try again. It takes {flags}"
        )
    read = [task for task in ours if task.options is not None]
    if any(task.options != read[0].options for task in read):
        each = "; ".join(f"{task.name!r}: {_command_of(serve_settings.as_flags(task.options)) or 'none'}" for task in read)
        raise TasksDiffer(
            f"several tasks serve {layout.root} with different options, so nothing was changed or started ({each}). The options of a"
            " task go with it, so keep the one whose options are right, remove each of the others with"
            ' `campuslife-hub autostart unregister --name "ITS NAME"`, and try again'
        )
    return Held(read[0].options if read else {}, ours, why) if ours else None


def settle(layout: Layout, *, given: Mapping[str, Value] | None = None, unset: Collection[str] = ()) -> Held | None:
    """Before serve.json is there: put what the tasks give serve in it, then the change. Afterwards: make the change. What
    was taken from tasks, None for nothing. With no such task and no change no file is made."""
    found = None
    if not layout.serve_settings.exists():
        try:
            registered = autostart.registered_tasks()
        except AutostartFailed as why:
            raise unasked(layout, why) from None
        found = held(layout, registered)
    if found is not None or given or unset:
        serve_settings.change(layout.serve_settings, given=given, unset=unset, first=found.options if found else None)
    return found


def _command_of(arguments: Sequence[str]) -> str:
    return subprocess.list2cmdline(arguments)


def _unregister(name: str) -> str:
    return f"campuslife-hub {_command_of(['autostart', 'unregister', *_named(name)])}"


def _register(root: Path, name: str) -> str:
    """With the root, unless a command that names none is for it anyway."""
    here = [] if root == chosen_data_root(None).resolve() else ["--root", str(root)]
    return f"campuslife-hub {_command_of([*here, 'autostart', 'register', *_named(name)])}"


def _named(name: str) -> list[str]:
    return [] if name == autostart.TASK_NAME else ["--name", name]


def said_of(found: Held) -> list[str]:
    """What a person is told of the options taken from tasks."""
    lines = []
    if found.passed_over:
        lines.append(f"the options given stand for what could not be read: {found.passed_over}")
    if found.options:
        lines.append(f"kept from the task an older version registered: {_command_of(serve_settings.as_flags(found.options))}")
    return lines


def still_giving(tasks: Sequence[ServingTask]) -> list[str]:
    """What a person is told of those tasks that give serve options when they start the Hub."""
    return [_of_its_start(task) for task in tasks if task.flags and task.switched_on]


def _of_its_start(task: ServingTask) -> str:
    own, command = _command_of(task.flags), _register(task.root, task.name)
    if task.given is None:
        return (
            f"the task {task.name!r} starts no Hub, as serve does not take its options ({own}): {task.refused}. Run `{command}` once,"
            " which has the task start the Hub at logon, and give it those of them that these settings lack"
        )
    return (
        f"the task {task.name!r} gives serve options of its own ({own}), and when it starts the Hub they come first: run `{command}` once,"
        " which has the task start the Hub at logon and leaves the options to these settings"
    )


def giving_now(layout: Layout) -> list[str]:
    """What a person is told of the tasks that give the Hub of layout options, whatever serve.json holds."""
    try:
        registered = autostart.registered_tasks()
    except AutostartFailed as why:
        return [f"Task Scheduler did not say whether a task gives serve options of its own, which come first when it starts the Hub ({why})"]
    return still_giving(_serving_root(layout, registered))


def _serving_root(layout: Layout, registered: Sequence[RegisteredTask], moved_from: Path | None = None) -> list[ServingTask]:
    return [found for task in registered if (found := serving(task)) is not None and found.root in (layout.root, moved_from)]


def said_of_the_others(layout: Layout, name: str, registered: Sequence[RegisteredTask]) -> list[str]:
    """What a person who registered the task of that name is told of the other tasks that serve layout."""
    others = {task.name: task.flags for task in others_serving(layout, name, registered)}
    return [
        f"the task {other!r} is for this data root too{f', with options of its own ({_command_of(flags)})' if flags else ''}; if you do not"
        f" need it, remove it with `{_unregister(other)}`"
        for other, flags in sorted(others.items())
    ]


def replaced(layout: Layout, name: str, registered: Sequence[RegisteredTask]) -> ServingTask | None:
    """The task registering under name would replace; AutostartFailed when it is not known to serve a data root."""
    named = [task for task in registered if task.name.casefold() == name.casefold()]
    if not named:
        return None
    found = next((found for task in named if (found := serving(task)) is not None), None)
    if found is None:
        raise NotOurTask(
            f"there is a task {named[0].name!r} that does something other than serve a Hub, or serves a data root the Hub refuses, so it is"
            " not replaced: give another --name, or remove it in Task Scheduler"
        )
    return found


def others_serving(layout: Layout, name: str, registered: Sequence[RegisteredTask]) -> list[ServingTask]:
    """The tasks that serve layout beside the one of that name."""
    return [task for task in _serving_root(layout, registered) if task.name.casefold() != name.casefold()]


def switched_off(layout: Layout, name: str, registered: Sequence[RegisteredTask], *, moved_from: Path | None = None) -> bool:
    """Whether whoever uses layout keeps it from starting by itself: the task of that name is off, or, when there is none,
    every task that serves layout, or the place its data was moved from, is."""
    ours = _serving_root(layout, registered, moved_from)
    counting = [task for task in ours if task.name.casefold() == name.casefold()] or ours
    return bool(counting) and not any(task.switched_on for task in counting)


def said_of_one_unseen(name: str) -> str:
    """What a person who registered the task of that name is told when Task Scheduler did not say whether there was one."""
    return (
        f"if there was a task {name!r}, it was replaced, whatever it ran; options it gave serve that are neither given here nor in the settings are"
        " gone with it"
    )


def said_of_the_replaced(layout: Layout, task: ServingTask) -> list[str]:
    """What a person is told once task gave way to the one that serves layout: a Hub it does not start any more, and options
    that are in no settings now, or may be in none."""
    lines = []
    if task.root != layout.root:
        lines.append(f"the task {task.name!r} is no longer for {task.root} and does not start the Hub of that data root")
    if task.given is None:
        lines.append(
            f"what the task gave serve could not be read, so see for yourself what of it the settings of {task.root} lack: {_command_of(task.flags)}"
        )
        return lines
    if lost := lost_with(task):
        lines.append(f"the task gave serve options that are not in the settings of {task.root}: {lost}")
    return lines


def lost_with(task: ServingTask) -> str:
    """The options that go with task: those it gives serve that the settings of its data root do not hold, or all it gives
    when serve does not take them; empty for none."""
    if task.given is None:
        return _command_of(task.flags)
    try:
        kept = serve_settings.read(Layout(task.root).serve_settings).values
    except serve_settings.SettingsUnusable:
        kept = {}
    lost = {name: value for name, value in task.given.items() if kept.get(name, OPTIONS[name].default) != value}
    return _command_of(serve_settings.as_flags(lost))
