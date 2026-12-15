import os
import stat

import pytest
from musegadget import config, error_report

from androidtv import lifecycle

MARKER = "android-app-version.json"


@pytest.fixture
def state(tmp_path, monkeypatch):
    monkeypatch.setenv(config.STATE_DIR_ENV, str(tmp_path))
    monkeypatch.delenv(error_report.ENABLE_ENV, raising=False)
    boot_id = tmp_path / "boot_id"
    boot_id.write_text("boot-1\n")
    monkeypatch.setattr(error_report, "_BOOT_ID", boot_id)
    return tmp_path


def leave_a_run_behind(version_marker="7:0.5.0-beta.1", **extra):
    # The pid is this process's own, which upstream treats as a service that is gone.
    run = {"boot_id": "boot-1", "pid": os.getpid(), "version": "0.5.0", "count": 0}
    record = {"run": run, **extra}
    config.save_json(error_report.RECORD_FILE, record)
    if version_marker is not None:
        config.save_json(MARKER, {"version": version_marker})


def next_start():
    with error_report.watch_run("0.5.0"):
        message = error_report.pending_message()
    return message and message["report"]


def test_an_unclean_exit_from_the_previous_version_is_forgotten(state):
    leave_a_run_behind()
    assert lifecycle.forget_run_from_another_version("8:0.5.0-beta.2") is True
    assert next_start() is None
    assert config.load_json(MARKER) == {"version": "8:0.5.0-beta.2"}


def test_a_missing_marker_counts_as_another_version(state):
    leave_a_run_behind(version_marker=None)
    assert lifecycle.forget_run_from_another_version("8:0.5.0-beta.2") is True
    assert "run" not in (config.load_json(error_report.RECORD_FILE) or {})
    assert config.load_json(MARKER) == {"version": "8:0.5.0-beta.2"}


def test_an_unclean_exit_in_the_same_version_is_still_reported(state):
    leave_a_run_behind(version_marker="8:0.5.0-beta.2")
    assert lifecycle.forget_run_from_another_version("8:0.5.0-beta.2") is False
    assert next_start()["reason"] == "unclean_exit"


def test_a_real_crash_from_the_previous_version_is_still_reported(state):
    leave_a_run_behind()
    record = config.load_json(error_report.RECORD_FILE)
    record["run"]["fault"] = {"cause": "ValueError"}
    config.save_json(error_report.RECORD_FILE, record)
    assert lifecycle.forget_run_from_another_version("8:0.5.0-beta.2") is False
    assert next_start()["reason"] == "unhandled_exception"
    assert config.load_json(MARKER) == {"version": "8:0.5.0-beta.2"}


def test_a_pending_report_is_kept(state):
    pending = {"schema_version": 1, "kind": "crash", "reason": "unhandled_exception", "consecutive_count": 1}
    leave_a_run_behind(pending=pending)
    assert lifecycle.forget_run_from_another_version("8:0.5.0-beta.2") is True
    assert config.load_json(error_report.RECORD_FILE) == {"pending": pending}


def test_nothing_to_forget_still_writes_the_marker(state):
    assert lifecycle.forget_run_from_another_version("8:0.5.0-beta.2") is False
    assert config.load_json(MARKER) == {"version": "8:0.5.0-beta.2"}
    assert not (state / error_report.RECORD_FILE).exists()


def test_tighten_removes_group_and_other_bits(tmp_path):
    files = tmp_path / "files"
    inner = files / "musegadget"
    inner.mkdir(parents=True)
    files.chmod(0o777)
    inner.chmod(0o750)
    lifecycle.tighten(str(files))
    assert stat.S_IMODE(files.stat().st_mode) == 0o700
    assert stat.S_IMODE(inner.stat().st_mode) == 0o700
    lifecycle.tighten(str(files))
    assert stat.S_IMODE(files.stat().st_mode) == 0o700


def test_tighten_leaves_a_private_directory_alone(tmp_path, monkeypatch):
    tmp_path.chmod(0o700)
    calls = []
    monkeypatch.setattr(os, "chmod", lambda *a, **k: calls.append(a))
    lifecycle.tighten(str(tmp_path))
    assert calls == []


def test_tighten_survives_missing_directories(tmp_path):
    lifecycle.tighten(str(tmp_path / "nowhere"))
