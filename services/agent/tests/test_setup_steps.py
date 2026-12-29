"""What the Windows setup asks of the Hub it installed (#286); the setup itself is tried in packaging/windows/tests."""

import json
import subprocess
import sys
import xml.etree.ElementTree as ET

import pytest

from campuslife_hub import autostart, opening, setup_steps
from campuslife_hub.cli import main
from campuslife_hub.lock import HubLock
from task_scheduler import LAUNCHER, Scheduler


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
    assert step("look") == (0, "")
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

    assert (step("look"), step("register")) == ((0, ""), (0, ""))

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


@pytest.mark.parametrize("name", ["look", "register"])
@pytest.mark.parametrize("settled", [False, True], ids=["before serve.json", "after it"])
def test_a_task_scheduler_that_does_not_answer_stops_the_setup_and_changes_nothing(root, scheduler, step, name, settled):
    """With serve.json there too: whether the user switched the task off cannot be seen."""
    main(["init"])
    if settled:
        (root / "serve.json").write_text('{"trash-days": 365}', encoding="utf-8")
    before = scheduler.tasks["CampusLife Hub"] = serving(root, "--trash-days", "90")
    scheduler.refuses = autostart.AutostartFailed("no answer")

    code, said = step(name)

    assert code == 1 and "작업 스케줄러가 답하지 않아" in said and "설치 프로그램을 다시 실행해 주세요" in said and "no answer" in said
    assert "campuslife_hub.cli" not in said and "--trash-days 30" not in said
    assert scheduler.tasks["CampusLife Hub"] is before
    assert settings_in(root) == {"trash-days": 365} if settled else not (root / "serve.json").exists()


@pytest.mark.parametrize("name", ["look", "register"])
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

    code, said = step(name)

    assert code == 1 and all(each in said for each in names) and "설치 프로그램을 다시 실행해 주세요" in said
    assert scheduler.tasks == before and not (root / "serve.json").exists()


def test_a_task_that_starts_a_hub_on_other_data_is_not_taken_over(root, scheduler, step, tmp_path):
    """Its user would find an empty CampusLife, and the Hub of the data no longer started."""
    other = tmp_path / "다른 자료"
    main(["--root", str(other), "init"])
    before = scheduler.tasks["CampusLife Hub"] = serving(other.resolve(), "--trash-days", "365")

    for name in ("look", "register"):
        code, said = step(name)
        assert code == 1 and str(other) in said and "CAMPUSLIFE_ROOT" in said
        main(["init"])

    assert scheduler.tasks["CampusLife Hub"] is before


def test_a_task_of_that_name_that_runs_something_else_is_not_taken_over(root, scheduler, step):
    scheduler.tasks["CampusLife Hub"], scheduler.commands["CampusLife Hub"] = ["/c", "backup"], r"C:\Windows\System32\cmd.exe"

    code, said = step("look")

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


def test_unregister_removes_only_the_tasks_that_run_this_installation(root, scheduler, step, monkeypatch):
    monkeypatch.setattr(autostart, "launcher", lambda: LAUNCHER.lower())
    main(["init"])
    step("register")
    scheduler.tasks |= {"Second": ["-I", "-m", "campuslife_hub.cli", *serving(root)], "Checkout": serving(root), "Script": ["mine.py"]}
    scheduler.commands |= {"Second": f'"{LAUNCHER}"', "Script": LAUNCHER}

    assert step("unregister") == (0, "")

    assert set(scheduler.tasks) == {"Checkout", "Script"}


def test_unregister_says_what_to_do_when_task_scheduler_does_not_answer(root, scheduler, step):
    scheduler.refuses = autostart.AutostartFailed("no answer")

    code, said = step("unregister")

    assert code == 1 and "작업 스케줄러" in said and "CampusLife Hub" in said and "no answer" in said


def test_goodbye_says_where_the_data_stays_and_how_to_switch_tailscale_serve_off(root, step):
    code, said = step("goodbye")

    assert code == 0 and str(root) in said and "tailscale serve --https=443 off" in said


def test_a_step_runs_as_the_setup_runs_it(root, tmp_path):
    said = tmp_path / "한글 폴더.txt"

    finished = subprocess.run([sys.executable, "-I", "-m", "campuslife_hub.setup_steps", "init", "--say", str(said)], capture_output=True, timeout=120)

    assert finished.returncode == 0, finished.stderr
    assert said.read_bytes() == b"" and (root / "database" / "campuslife.sqlite3").is_file()
