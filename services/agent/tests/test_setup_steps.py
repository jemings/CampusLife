"""What the Windows setup asks of the Hub it installs (#286); the setup itself is tried in packaging/windows/tests."""

import json
import shlex
import subprocess
import sys
import xml.etree.ElementTree as ET

import pytest

from campuslife_hub import admin_client, autostart, opening, serve_settings, setup_steps
from campuslife_hub.cli import main
from campuslife_hub.lock import HubLock
from task_scheduler import LAUNCHER, Scheduler

PROGRAM = r"C:\CampusLife"
LOOK = ("look", "--program", PROGRAM)


@pytest.fixture
def root(tmp_path, monkeypatch):
    """The data root a command without --root is for, not there yet."""
    root = (tmp_path / "캠퍼스 라이프").resolve()
    monkeypatch.setenv("CAMPUSLIFE_ROOT", str(root))
    return root


@pytest.fixture
def scheduler(monkeypatch):
    return Scheduler(monkeypatch)


@pytest.fixture
def step(tmp_path):
    """A step as the setup runs it: its exit code and what it has the setup say."""

    def ran(*arguments):
        said = tmp_path / "said.txt"
        code = setup_steps.main([*arguments, "--say", str(said)])
        return code, said.read_text(encoding="utf-8")

    return ran


def settings_in(root):
    return json.loads((root / "serve.json").read_text(encoding="utf-8"))


def serving(root, *flags):
    return ["--root", str(root), "serve", *flags]


@pytest.fixture
def starts(monkeypatch):
    """The data roots a Hub was started for, which answers at once."""
    started = []
    monkeypatch.setattr(opening, "login_url", lambda layout, **_: started.append(layout.root) or "http://127.0.0.1:1/login?code=secret")
    return started


def test_on_a_pc_without_campuslife_the_steps_make_a_hub_that_starts_at_logon(root, scheduler, step, starts):
    assert step(*LOOK) == (0, "")
    assert not root.exists()
    assert step("stop") == (0, "")
    assert not root.exists()
    assert step("init") == (0, "")
    assert step("register") == (0, "")
    assert step("others") == (0, "")
    assert step("start") == (0, "")

    assert (root / "database" / "campuslife.sqlite3").is_file() and settings_in(root) == {}
    assert scheduler.tasks == {"CampusLife Hub": ["-I", "-m", "campuslife_hub.cli", *serving(root)]} and not scheduler.off
    assert starts == [root]


def test_the_options_of_a_checkouts_task_are_kept_and_its_task_gives_way(root, scheduler, step):
    main(["init"])
    scheduler.tasks["CampusLife Hub"] = serving(root, "--trash-days", "365")

    assert (step(*LOOK), step("register")) == ((0, ""), (0, ""))

    assert settings_in(root) == {"trash-days": 365}
    assert scheduler.commands["CampusLife Hub"] == LAUNCHER and scheduler.tasks["CampusLife Hub"][-1] == "serve"


@pytest.mark.parametrize(
    ("tasks", "off", "stays_off"),
    [
        (["CampusLife Hub"], ["CampusLife Hub"], True),
        (["CampusLife Hub"], [], False),
        (["My Hub"], ["My Hub"], True),
        (["My Hub"], [], False),
        (["CampusLife Hub", "My Hub"], ["CampusLife Hub"], True),
        (["CampusLife Hub", "My Hub"], ["My Hub"], False),
        (["My Hub", "Second"], ["My Hub"], False),
    ],
    ids=["off", "on", "another name, off", "another name, on", "off beside another on", "on beside another off", "one of two off"],
)
def test_a_task_the_user_switched_off_is_off_afterwards_and_said_with_how_to_switch_it_on(root, scheduler, step, tasks, off, stays_off):
    main(["init"])
    scheduler.tasks = {name: serving(root) for name in tasks}
    scheduler.off = set(off)

    code, said = step("register")

    assert code == 0 and ("CampusLife Hub" in scheduler.off) is stays_off
    assert ("꺼 둔" in said, "작업 스케줄러" in said, "'사용'" in said) == (stays_off, stays_off, stays_off)


def test_the_task_of_a_user_who_switched_it_off_is_written_switched_off():
    task = autostart.LogonTask("pythonw.exe", ("serve",), r"C:\x", "kim", switched_on=False)
    settings = ET.fromstring(autostart.task_xml(task)).find(f"{{{autostart.TASK_NAMESPACE}}}Settings")

    assert settings.findtext(f"{{{autostart.TASK_NAMESPACE}}}Enabled") == "false"


def test_registering_by_hand_switches_the_task_on(root, scheduler):
    main(["init"])
    scheduler.tasks["CampusLife Hub"], scheduler.off = serving(root), {"CampusLife Hub"}

    assert main(["autostart", "register"]) == 0

    assert not scheduler.off


@pytest.mark.parametrize("name", [LOOK, ("register",)], ids=["look", "register"])
@pytest.mark.parametrize("settled", [False, True], ids=["before serve.json", "after it"])
def test_a_task_scheduler_that_does_not_answer_stops_the_setup_and_changes_nothing(root, scheduler, step, name, settled):
    """With serve.json there too: whether the user switched the task off cannot be seen."""
    main(["init"])
    if settled:
        (root / "serve.json").write_text('{"trash-days": 365}', encoding="utf-8")
    before = scheduler.tasks["CampusLife Hub"] = serving(root, "--trash-days", "90")
    scheduler.refuses = autostart.AutostartFailed("no answer")

    code, said = step(*name)

    assert code == 1 and "작업 스케줄러가 답하지 않아" in said and "설치 프로그램을 다시 실행해 주세요" in said and "no answer" in said
    assert "campuslife_hub.cli" not in said and "--trash-days 30" not in said
    assert scheduler.tasks["CampusLife Hub"] is before
    assert settings_in(root) == {"trash-days": 365} if settled else not (root / "serve.json").exists()


@pytest.mark.parametrize("name", [LOOK, ("register",)], ids=["look", "register"])
@pytest.mark.parametrize(
    ("tasks", "names"),
    [
        ({"CampusLife Hub": [], "My Hub": ["--trash-days", "365"]}, ["설정이 서로 달라", "'My Hub': --trash-days 365", "none"]),
        ({"CampusLife Hub": ["--backup-keep", "many"]}, ["쓸 수 없는 설정", "--backup-keep", "'CampusLife Hub'"]),
    ],
    ids=["tasks that differ", "an option serve refuses"],
)
def test_options_that_cannot_be_kept_stop_the_setup(root, scheduler, step, name, tasks, names):
    main(["init"])
    before = scheduler.tasks = {task: serving(root, *flags) for task, flags in tasks.items()}

    code, said = step(*name)

    assert code == 1 and all(each in said for each in names) and "설치 프로그램을 다시 실행해 주세요" in said
    assert scheduler.tasks == before and not (root / "serve.json").exists()


def test_a_task_that_starts_a_hub_on_other_data_is_not_taken_over(root, scheduler, step, tmp_path):
    """Its user would find an empty CampusLife, and the Hub of the data no longer started."""
    other = tmp_path / "다른 자료"
    main(["--root", str(other), "init"])
    before = scheduler.tasks["CampusLife Hub"] = serving(other.resolve(), "--trash-days", "365")

    for name in (LOOK, ("register",)):
        code, said = step(*name)
        assert code == 1 and str(other) in said and "CAMPUSLIFE_ROOT" in said
        main(["init"])

    assert scheduler.tasks["CampusLife Hub"] is before


def test_a_task_of_that_name_that_runs_something_else_is_not_taken_over(root, scheduler, step):
    scheduler.tasks["CampusLife Hub"], scheduler.commands["CampusLife Hub"] = ["/c", "backup"], r"C:\Windows\System32\cmd.exe"

    code, said = step(*LOOK)

    assert code == 1 and "이름이 같은 다른 작업" in said and "설치 프로그램을 다시 실행해 주세요" in said


def test_options_of_the_replaced_task_that_are_in_no_settings_are_said(root, scheduler, step):
    main(["init"])
    main(["settings", "set", "--trash-days", "200"])
    scheduler.tasks["CampusLife Hub"] = serving(root, "--trash-days", "365")

    code, said = step("register")

    assert code == 0 and "--trash-days 365" in said and "쓰지 않습니다" in said
    assert settings_in(root) == {"trash-days": 200}


def test_another_task_that_starts_this_data_too_is_offered_for_removal_and_only_if_it_is_on(root, scheduler, step):
    main(["init"])
    step("register")
    scheduler.tasks |= {"My Hub": serving(root, "--trash-days", "90"), "Off": serving(root), "Backup": ["--root", str(root), "backup"]}
    scheduler.off = {"Off"}

    code, said = step("others")

    [(name, question)] = [line.split("\t") for line in said.splitlines()]
    assert code == 0 and name == "My Hub" and "'My Hub'" in question and "--trash-days 90" in question

    assert step("remove-task", "--name", "My Hub") == (0, "")
    assert set(scheduler.tasks) == {"CampusLife Hub", "Off", "Backup"}


def test_remove_task_leaves_a_task_that_does_not_serve_this_data(root, scheduler, step):
    main(["init"])
    scheduler.tasks["Backup"] = ["--root", str(root), "backup"]

    assert step("remove-task", "--name", "Backup")[0] == 1
    assert "Backup" in scheduler.tasks


def test_a_hub_that_does_not_stop_is_said(root, step, monkeypatch):
    main(["init"])
    monkeypatch.setattr("campuslife_hub.admin_client.STOP_WAIT_S", 0.2)

    with HubLock.acquire(root / "hub.lock"):
        code, said = step("stop")

    assert code == 1 and "끝나지 않았습니다" in said and "설치 프로그램을 다시 실행해 주세요" in said


@pytest.mark.parametrize("name", ["init", "start"])
def test_a_database_of_a_newer_version_stops_the_setup(root, step, name):
    import sqlite3
    from contextlib import closing

    main(["init"])
    (root / "serve.json").write_text('{"admin-port": 0, "sync-port": 0}', encoding="utf-8")
    with closing(sqlite3.connect(root / "database" / "campuslife.sqlite3")) as conn:
        conn.execute("PRAGMA user_version = 999")

    code, said = step(name)

    assert code == 1 and "더 새로운 버전" in said and "schema version 999" in said


def test_init_does_not_wait_for_what_holds_the_data(root, step):
    main(["init"])

    with HubLock.acquire(root / "hub.lock"):
        code, said = step("init")

    assert code == 1 and "자료 폴더를 쓰고 있습니다" in said


def test_start_says_no_login_link(root, step, starts, capfd):
    main(["init"])
    capfd.readouterr()

    assert step("start") == (0, "")

    assert "code=" not in "".join(capfd.readouterr())


def test_what_the_setup_says_sends_no_one_to_open_what_is_not_there_yet():
    """Until a Hub was started the way back is the setup; a failed start is tried again from the Start menu."""
    for kind in opening.WHAT_TO_DO:
        error = type(kind, (Exception,), {})("reason")
        assert "다시 열어 주세요" not in setup_steps.words("init", error)
        assert "설치 프로그램을 다시 실행" not in setup_steps.words("start", error)


def test_a_failure_nobody_thought_of_is_said_with_its_reason(root, step, monkeypatch):
    def broken(layout):
        raise RuntimeError("something else")

    monkeypatch.setattr("campuslife_hub.admin_client.stop_and_wait", broken)

    code, said = step("stop")

    assert code == 1 and "something else" in said and "설치 프로그램을 다시 실행해 주세요" in said


def test_the_tasks_that_run_this_installation_go_with_it_and_no_other(root, scheduler, step, tmp_path):
    main(["init"])
    step("register")
    other = tmp_path / "복원한 자료"
    scheduler.tasks |= {"Second": ["-I", "-m", "campuslife_hub.cli", *serving(other, "--trash-days", "90")], "Checkout": serving(root), "Script": ["mine.py"]}
    scheduler.commands |= {"Second": f'"{LAUNCHER.lower()}"', "Script": LAUNCHER}

    code, said = step("leave", "--program", PROGRAM)

    assert code == 0 and set(scheduler.tasks) == {"Checkout", "Script"}
    assert str(root) in said and str(other) in said and "CAMPUSLIFE_ROOT" in said
    assert "tailscale serve --https=443 off" in said and "설치 프로그램을 다시 실행" not in said


def test_a_removal_names_no_folder_that_is_not_there(root, scheduler, step):
    code, said = step("leave", "--program", PROGRAM)

    assert code == 0 and str(root) not in said and "찾지 못했습니다" in said and "tailscale serve --https=443 off" in said


@pytest.mark.parametrize("fails", ["to list them", "to remove one"])
def test_a_removal_says_where_the_data_is_and_how_to_remove_the_task_though_task_scheduler_fails(root, scheduler, step, monkeypatch, fails):
    main(["init"])
    step("register")
    no_answer = autostart.AutostartFailed("no answer")
    if fails == "to list them":
        scheduler.refuses = no_answer
    else:
        monkeypatch.setattr(autostart, "unregister", lambda name: (_ for _ in ()).throw(no_answer))

    code, said = step("leave", "--program", PROGRAM)

    assert code == 0 and str(root) in said and "tailscale serve --https=443 off" in said
    assert "'작업 스케줄러'를 열고" in said and "'CampusLife Hub'" in said and "설치 프로그램을 다시 실행" not in said


def test_a_data_root_the_hub_refuses_keeps_no_one_from_removing_the_program(root, scheduler, step, commands, ended, monkeypatch):
    monkeypatch.setenv("OneDrive", str(root.parent))
    root.mkdir()

    assert step(*LOOK)[0] == 1
    assert step("end", "--program", PROGRAM, "--commands", commands()) == (0, "")
    code, said = step("leave", "--program", PROGRAM)

    assert code == 0 and str(root) in said


@pytest.fixture
def commands(tmp_path, monkeypatch):
    """The file with the command line of each Hub that runs from the program's folder."""
    monkeypatch.setattr(autostart, "_split", shlex.split)

    def written(*roots):
        path = tmp_path / "commands.txt"
        path.write_text("".join(f"'{LAUNCHER}' -I -m campuslife_hub.cli --root '{root}' serve\n" for root in roots), encoding="utf-8")
        return str(path)

    return written


@pytest.fixture
def ended(monkeypatch):
    roots = []
    monkeypatch.setattr(admin_client, "stop_and_wait", lambda layout: roots.append(layout.root) or True)
    return roots


def test_each_hub_that_runs_from_the_folder_is_ended_by_its_own_data_root(root, scheduler, step, commands, ended, tmp_path):
    other = tmp_path / "복원한 자료"

    code, said = step("end", "--program", PROGRAM, "--commands", commands(root, other))

    assert code == 0 and ended == [root, other]
    assert str(other) in said and str(root) not in said and "다시 시작하지는 않았습니다" in said


def test_the_task_of_the_setups_name_on_data_in_the_programs_folder_is_refused_for_the_data(root, scheduler, step, tmp_path):
    """Whoever deletes that task, as for other data, has nothing left that points to it."""
    program = tmp_path / "CampusLife"
    inside = program / "python" / "자료"
    main(["--root", str(inside), "init"])
    scheduler.tasks["CampusLife Hub"] = ["-I", "-m", "campuslife_hub.cli", *serving(inside)]
    scheduler.commands["CampusLife Hub"] = str(program / "python" / "pythonw.exe")

    code, said = step("look", "--program", str(program))

    assert code == 1 and "프로그램 폴더 안에" in said and "다른 자료 폴더로" not in said


@pytest.fixture
def moved(root, scheduler, tmp_path):
    """The data was moved to the data root, out of the program's folder; the task still names the old place, and has options."""
    main(["init"])
    program = tmp_path / "CampusLife"
    old = program / "python" / "자료"
    scheduler.tasks["CampusLife Hub"] = ["-I", "-m", "campuslife_hub.cli", *serving(old, "--trash-days", "365")]
    scheduler.commands["CampusLife Hub"] = str(program / "python" / "pythonw.exe")
    return old


def look_at(old):
    return ("look", "--program", str(old.parents[1]))


@pytest.mark.parametrize("off", [False, True], ids=["on", "off"])
def test_the_task_of_data_that_was_moved_goes_with_it_and_keeps_its_options(root, scheduler, step, moved, off):
    scheduler.off = {"CampusLife Hub"} if off else set()
    (moved / "logs").mkdir(parents=True)  # as a Hub that found no data there leaves it

    assert step(*look_at(moved)) == (0, "")
    code, said = step("register")

    assert code == 0 and f"전: {moved}\n지금: {root}" in said
    assert settings_in(root) == {"trash-days": 365} and "쓰지 않습니다" not in said
    assert str(root) in scheduler.tasks["CampusLife Hub"] and str(moved) not in scheduler.tasks["CampusLife Hub"]
    assert ("CampusLife Hub" in scheduler.off, "꺼 둔" in said) == (off, off)


def test_the_settings_of_moved_data_stand_and_what_the_task_gave_beside_them_is_said(root, scheduler, step, moved):
    main(["settings", "set", "--trash-days", "200"])

    assert step(*look_at(moved)) == (0, "")
    code, said = step("register")

    assert code == 0 and "쓰지 않습니다: --trash-days 365" in said and settings_in(root) == {"trash-days": 200}


def test_options_of_moved_data_that_cannot_be_kept_stop_the_setup(root, scheduler, step, moved):
    before = scheduler.tasks["CampusLife Hub"] = [*scheduler.tasks["CampusLife Hub"][:-1], "soon"]

    for name in (look_at(moved), ("register",)):
        assert step(*name)[0] == 1

    assert scheduler.tasks["CampusLife Hub"] is before and not (root / "serve.json").exists()


@pytest.mark.parametrize("why", ["the variable is not set", "no database is in its place", "the old place is there after all"])
def test_a_task_of_other_data_stays_when_it_is_not_known_that_the_data_was_moved(root, scheduler, step, moved, monkeypatch, tmp_path, why):
    if why == "the variable is not set":
        monkeypatch.setattr(setup_steps, "chosen_data_root", lambda given: root)
        monkeypatch.delenv("CAMPUSLIFE_ROOT")
    elif why == "no database is in its place":
        monkeypatch.setenv("CAMPUSLIFE_ROOT", str(tmp_path / "잘못 적은 곳"))
    else:
        main(["--root", str(tmp_path / "옛 자료"), "init"])
        scheduler.tasks["CampusLife Hub"] = ["-I", "-m", "campuslife_hub.cli", *serving(tmp_path / "옛 자료", "--trash-days", "365")]
    before = scheduler.tasks["CampusLife Hub"]

    for name in (LOOK, ("register",)):
        code, said = step(*name)
        assert code == 1 and "함께 사라집니다: --trash-days 365" in said
        assert ("아래에 적힌 폴더를 적고" in said) is (why == "the old place is there after all")
        if why != "the old place is there after all":
            assert "campuslife.sqlite3 파일이 있는 폴더)을 적고" in said and "드라이브를 연결" in said and "이제 필요 없으면" in said

    assert scheduler.tasks["CampusLife Hub"] is before and not (root / "serve.json").exists()


def test_the_last_page_says_which_data_the_task_opened_and_how_to_go_back(root, scheduler, step, tmp_path, monkeypatch):
    """The variable may be for another Hub, and the task's drive not connected: then nothing was moved."""
    main(["init"])
    old = tmp_path / "빼 둔 드라이브"
    scheduler.tasks["CampusLife Hub"] = serving(old, "--trash-days", "365")
    assert step(*LOOK) == (0, "")

    code, said = step("register")

    assert code == 0 and f"전: {old}\n지금: {root}" in said and "옮긴 자료" not in said and "설정에 넣었습니다: --trash-days 365" in said
    assert "CAMPUSLIFE_ROOT에 전의 폴더를 적고, 작업 스케줄러에서 'CampusLife Hub' 작업을 지우고, 다시 로그온한 뒤" in said
    main(["--root", str(old), "init"])
    monkeypatch.setenv("CAMPUSLIFE_ROOT", str(old))
    del scheduler.tasks["CampusLife Hub"]
    assert (step(*LOOK)[0], step("register")[0]) == (0, 0) and str(old) in scheduler.tasks["CampusLife Hub"]


def test_settings_left_where_the_data_was_are_not_dropped_without_a_word(root, scheduler, step, tmp_path):
    old = tmp_path / "옛 자료"
    main(["--root", str(old), "init"])
    main(["--root", str(old), "settings", "set", "--trash-days", "365"])
    root.mkdir()
    for name in ("database", "blobs"):
        (old / name).mkdir(exist_ok=True)
        (old / name).rename(root / name)
    scheduler.tasks["CampusLife Hub"] = serving(old)

    code, said = step(*LOOK)
    if code == 0:
        code, said = step("register")

    assert code == 1 or "365" in said or settings_in(root) == {"trash-days": 365}


def test_blobs_left_at_the_old_place_mean_the_data_is_not_moved(root, scheduler, step, tmp_path):
    main(["init"])
    old = tmp_path / "옛 자료"
    (old / "blobs").mkdir(parents=True)
    scheduler.tasks["CampusLife Hub"] = serving(old)

    assert step(*LOOK)[0] == 1


OTHER, PART, MOVED = "아래에 적힌 폴더를 적고", "자료의 일부만 남아", ""


@pytest.mark.parametrize(
    ("left", "also_here", "outcome"),
    [
        ("database/campuslife.sqlite3", False, OTHER),
        ("database/", False, PART),
        ("blobs/", False, PART),
        ("serve.json", False, PART),
        ("provider-keys/", False, PART),
        ("serve.json", True, MOVED),
        ("provider-keys/", True, MOVED),
        ("logs/", False, MOVED),
        ("cache/", False, MOVED),
        ("uploads/", False, MOVED),
        ("", False, MOVED),
        (None, False, MOVED),
    ],
    ids=["the database file", "an empty database", "blobs", "serve.json", "provider-keys", "serve.json in both", "provider-keys in both", "logs", "cache", "uploads", "nothing", "no folder"],
)
def test_what_is_left_at_the_old_place_decides(root, scheduler, step, tmp_path, left, also_here, outcome):
    main(["init"])
    for name in ("serve.json", "provider-keys"):
        assert not (root / name).exists()
    old = tmp_path / "옛 자료"
    for place in ([old, root] if also_here else [old]) if left is not None else []:
        path = place / left
        (path if left.endswith("/") or not left else path.parent).mkdir(parents=True, exist_ok=True)
        if left and not left.endswith("/"):
            path.write_text("{}", encoding="utf-8")
    before, settings = scheduler.tasks.setdefault("CampusLife Hub", serving(old, "--trash-days", "365")), root / "serve.json"
    held = settings.read_bytes() if settings.exists() else None

    code, said = step(*LOOK)

    assert code == (1 if outcome else 0) and outcome in said
    assert scheduler.tasks["CampusLife Hub"] is before and (settings.read_bytes() if settings.exists() else None) == held
    if outcome == PART:
        assert f"{old}에 남아 있는 것: {left.rstrip('/')}" in said and OTHER not in said and "지운 뒤" in said


@pytest.mark.parametrize("known_by", ["a task", "the environment"])
@pytest.mark.parametrize("left", ["serve.json", "provider-keys"])
@pytest.mark.parametrize("name", ["look", "end"])
def test_what_was_left_in_the_programs_folder_stops_the_setup_and_the_removal(
    root, scheduler, step, commands, ended, monkeypatch, tmp_path, name, left, known_by
):
    """The data itself was moved, and what is left would go with the folder."""
    main(["init"])
    program = tmp_path / "CampusLife"
    inside = program / "python" / "자료"
    inside.mkdir(parents=True)
    (inside / left).write_text("{}", encoding="utf-8")
    if known_by == "a task":
        scheduler.tasks["CampusLife Hub"] = ["-I", "-m", "campuslife_hub.cli", *serving(inside)]
        scheduler.commands["CampusLife Hub"] = str(program / "python" / "pythonw.exe")
    else:
        monkeypatch.setenv("CAMPUSLIFE_ROOT", str(inside))

    code, said = step(name, "--program", str(program), *(["--commands", commands()] if name == "end" else []))

    assert code == 1 and f"{inside}에 남아 있는 것: {left}" in said and "프로그램 폴더 밖으로 옮겨" in said and ended == []


def test_who_puts_what_was_left_beside_the_moved_data_goes_on_with_the_settings(root, scheduler, step, tmp_path):
    old = tmp_path / "옛 자료"
    main(["--root", str(old), "init"])
    main(["--root", str(old), "settings", "set", "--trash-days", "365"])
    root.mkdir()
    (old / "database").rename(root / "database")
    (old / "blobs").mkdir(exist_ok=True)
    scheduler.tasks["CampusLife Hub"] = serving(old)

    code, said = step(*LOOK)
    assert code == 1 and "함께 두고" in said
    [names] = [line.partition("남아 있는 것: ")[2] for line in said.splitlines() if line.startswith(str(old))]
    for name in names.split(", "):
        (old / name).rename(root / name)

    assert (step(*LOOK), step("register")[0]) == ((0, ""), 0)
    assert settings_in(root) == {"trash-days": 365} and (root / "blobs").is_dir() and str(root) in scheduler.tasks["CampusLife Hub"]


def test_who_moved_the_data_out_and_left_the_variable_can_remove_the_program_but_not_update(scheduler, step, commands, ended, monkeypatch, tmp_path):
    program = tmp_path / "CampusLife"
    monkeypatch.setenv("CAMPUSLIFE_ROOT", str(program / "python" / "자료"))

    assert step("end", "--program", str(program), "--commands", commands()) == (0, "")
    code, said = step("look", "--program", str(program))
    assert code == 1 and "옮긴 곳" in said and "작업" not in said


def test_who_moved_the_data_out_from_beside_the_program_can_go_on(root, scheduler, step, commands, ended, monkeypatch, tmp_path):
    """The folder it was in is the program's, which is still there."""
    main(["init"])
    python = tmp_path / "CampusLife" / "python"
    python.mkdir(parents=True)
    scheduler.tasks["CampusLife Hub"] = ["-I", "-m", "campuslife_hub.cli", *serving(python)]
    scheduler.commands["CampusLife Hub"] = str(python / "pythonw.exe")

    assert step("look", "--program", str(python.parent)) == (0, "")
    monkeypatch.setenv("CAMPUSLIFE_ROOT", str(python))
    assert step("end", "--program", str(python.parent), "--commands", commands()) == (0, "")


def test_a_removal_does_not_name_a_folder_in_the_program_that_the_data_was_moved_from(root, scheduler, step, tmp_path):
    main(["init"])
    program = tmp_path / "CampusLife"
    scheduler.tasks["CampusLife Hub"] = ["-I", "-m", "campuslife_hub.cli", *serving(program / "python" / "자료")]
    scheduler.commands["CampusLife Hub"] = str(program / "python" / "pythonw.exe")

    code, said = step("leave", "--program", str(program))

    assert code == 0 and scheduler.tasks == {} and str(root) in said and str(program) not in said


def test_a_task_scheduler_that_does_not_answer_keeps_no_one_from_removing_the_program(root, scheduler, step, commands, ended):
    scheduler.refuses = autostart.AutostartFailed("no answer")

    assert step("end", "--program", PROGRAM, "--commands", commands(root)) == (0, "")
    assert ended == [root]


def test_a_hub_that_was_not_there_is_not_said_to_be_ended(root, scheduler, step, commands):
    """Started with a relative --root, where only that Hub knows."""
    assert step("end", "--program", PROGRAM, "--commands", commands("mydata")) == (0, "")


def test_a_hub_that_was_ended_is_said_though_the_next_does_not_end(root, scheduler, step, commands, monkeypatch, tmp_path):
    first, second = tmp_path / "가", tmp_path / "나"

    def stop(layout):
        if layout.root == second:
            raise admin_client.HubStillRuns("no")
        return True

    monkeypatch.setattr(admin_client, "stop_and_wait", stop)

    code, said = step("end", "--program", PROGRAM, "--commands", commands(first, second))

    assert code == 1 and str(first) in said and str(second) not in said


def test_a_hub_that_only_runs_elsewhere_is_left_alone(root, scheduler, step, commands, ended):
    assert step("end", "--program", PROGRAM, "--commands", commands()) == (0, "")
    assert ended == []


def test_the_hub_of_the_data_root_is_ended_when_windows_does_not_say_what_runs(root, scheduler, step, ended):
    assert step("end", "--program", PROGRAM) == (0, "")
    assert ended == [root]


def test_a_hub_of_the_folder_that_does_not_end_is_said_for_a_setup_and_a_removal(root, scheduler, step, commands, monkeypatch, tmp_path):
    other = tmp_path / "복원한 자료"
    main(["--root", str(other), "init"])
    monkeypatch.setattr("campuslife_hub.admin_client.STOP_WAIT_S", 0.2)

    with HubLock.acquire(other / "hub.lock"):
        code, said = step("end", "--program", PROGRAM, "--commands", commands(other))

    assert code == 1 and "끝나지 않았습니다" in said and "다시 시도해 주세요" in said and str(other) in said
    assert "설치 프로그램을 다시 실행" not in said


@pytest.mark.parametrize("name", ["look", "end"])
@pytest.mark.parametrize("known_by", ["the environment", "a task", "a Hub that runs"])
def test_data_inside_the_programs_folder_stops_the_setup_and_the_removal(root, scheduler, step, commands, ended, monkeypatch, tmp_path, name, known_by):
    """Whoever deletes the folder deletes it too. The setup itself finds the data that nothing points to (campuslife.iss)."""
    program = tmp_path / "CampusLife"
    inside = program / "python" / "자료"
    (inside / "database").mkdir(parents=True)
    hubs = []
    if known_by == "the environment":
        scheduler.tasks["CampusLife Hub"] = serving(root)
        monkeypatch.setenv("CAMPUSLIFE_ROOT", str(inside))
    elif known_by == "a task":
        scheduler.tasks["My Hub"], scheduler.commands["My Hub"] = ["-I", "-m", "campuslife_hub.cli", *serving(inside)], str(program / "python" / "pythonw.exe")
    elif name == "look":
        pytest.skip("look is before anything is asked of what runs")
    else:
        hubs = [inside]

    code, said = step(name, "--program", str(program), *(["--commands", commands(*hubs)] if name == "end" else []))

    assert code == 1 and str(inside) in said and "프로그램 폴더 안에" in said and ended == []


@pytest.mark.parametrize(
    ("data", "tasks", "says"),
    [(True, [], True), (False, [], False), (True, ["CampusLife Hub"], False), (True, ["My Hub"], False)],
    ids=["data and no task", "a first setup", "data and its task", "data and a task of another name"],
)
def test_a_user_who_deleted_the_task_is_told_that_there_is_one_again(root, scheduler, step, data, tasks, says):
    if data:
        main(["init"])
    scheduler.tasks = {name: serving(root) for name in tasks}

    code, said = step(*LOOK)

    assert code == 0 and ("다시 만들었습니다" in said, "'사용 안 함'" in said) == (says, says)


def test_the_options_are_kept_before_the_task_that_holds_them_is_replaced(root, scheduler, step, monkeypatch):
    main(["init"])
    before = scheduler.tasks["CampusLife Hub"] = serving(root, "--trash-days", "365")

    def busy(*_, **__):
        raise serve_settings.SettingsBusy("another program changes them")

    monkeypatch.setattr(serve_settings, "change", busy)

    assert step("register")[0] == 1

    assert scheduler.tasks["CampusLife Hub"] is before


def test_tasks_that_differ_do_not_stop_an_update_once_the_settings_are_kept(root, scheduler, step):
    main(["init"])
    main(["settings", "set", "--trash-days", "365"])
    scheduler.tasks = {"CampusLife Hub": serving(root), "My Hub": serving(root, "--trash-days", "90")}

    assert (step(*LOOK), step("register")) == ((0, ""), (0, ""))

    assert settings_in(root) == {"trash-days": 365}


@pytest.mark.parametrize("name", ["look", "end", "init", "register", "start"])
@pytest.mark.parametrize("kind", [*{**opening.WHAT_TO_DO, **setup_steps.WHAT_TO_DO}, "SomethingElse"])
def test_a_failed_step_says_what_to_do(name, kind):
    said = setup_steps.words(name, type(kind, (Exception,), {})("reason"))

    assert "주세요" in said.partition("이유:")[0] and "{" not in said and "다시 열어 주세요" not in said


def test_a_step_runs_as_the_setup_runs_it(root, tmp_path):
    said = tmp_path / "한글 폴더.txt"

    finished = subprocess.run([sys.executable, "-I", "-m", "campuslife_hub.setup_steps", "init", "--say", str(said)], capture_output=True, timeout=120)

    assert finished.returncode == 0, finished.stderr
    assert said.read_bytes() == b"" and (root / "database" / "campuslife.sqlite3").is_file()
