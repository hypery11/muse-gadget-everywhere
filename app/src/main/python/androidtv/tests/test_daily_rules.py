"""Automations that run at a time of day, and the events of alarms and calls."""
import json
import os
import time

import pytest

from androidtv.commands import SPECS, validate
from androidtv.events import EventStore

CARD = [{"command": "screen.show", "params": {"text": "Good morning"}}]


@pytest.fixture(autouse=True)
def taipei(monkeypatch):
    monkeypatch.setenv("TZ", "Asia/Taipei")
    time.tzset()
    yield
    monkeypatch.undo()
    time.tzset()


def at(text):
    return time.mktime(time.strptime(text, "%Y-%m-%d %H:%M:%S"))


class World:
    """A store whose clock the test sets. 2026-12-20 is a Sunday."""

    def __init__(self, path, now):
        self.path, self.now = path, at(now)
        self.open()

    def open(self):
        self.store = EventStore(self.path, clock=lambda: self.now)

    def put(self, **rule):
        params = {"id": "morning", "actions": CARD, **rule}
        validate("automation.put", params, SPECS)
        return self.store.put_rule(params, lambda command, params: validate(command, params, SPECS))

    def runs(self, now):
        self.now = at(now)
        return [rule["id"] for rule in self.store.due()]


@pytest.fixture
def world(tmp_path):
    w = World(tmp_path / "runtime.sqlite", "2026-12-20 06:00:00")
    yield w
    w.store.close()


def test_it_runs_once_a_day_at_its_time(world):
    world.put(time="07:30")
    assert world.runs("2026-12-20 07:29:59") == []
    assert world.runs("2026-12-20 07:30:00") == ["morning"]
    assert world.runs("2026-12-20 07:30:01") == []
    assert world.runs("2026-12-20 23:00:00") == []
    assert world.runs("2026-12-21 07:30:02") == ["morning"]


def test_it_runs_only_on_its_days(world):
    world.put(time="07:30", days=["mon", "wed"])
    assert [day for day in range(20, 28) if world.runs(f"2026-12-{day} 07:30:00")] == [21, 23]


def test_a_time_that_has_passed_today_waits_for_tomorrow(world):
    world.now = at("2026-12-20 07:31:00")
    world.put(time="07:30")
    assert world.runs("2026-12-20 07:31:01") == []
    assert world.runs("2026-12-21 07:30:00") == ["morning"]


def test_a_short_gap_is_caught_up_and_a_long_one_is_not(world):
    world.put(time="07:30")
    world.store.close()
    world.now = at("2026-12-20 07:34:00")
    world.open()
    assert world.runs("2026-12-20 07:34:01") == ["morning"]
    world.store.close()
    world.now = at("2026-12-21 08:30:00")
    world.open()
    assert world.runs("2026-12-21 08:30:01") == []
    assert world.runs("2026-12-22 07:30:00") == ["morning"]


def test_the_last_minute_of_the_day_is_not_lost_at_midnight(world):
    world.put(time="23:59", days=["sun"])
    assert world.runs("2026-12-21 00:01:00") == ["morning"]
    assert world.runs("2026-12-21 23:59:00") == []


def test_a_clock_that_was_far_ahead_does_not_silence_it(world):
    world.now = at("2030-01-01 00:00:00")
    world.put(time="07:30")
    assert world.runs("2026-12-21 07:30:00") == ["morning"]


def test_a_clock_that_is_put_back_a_little_does_not_run_it_twice(world):
    world.put(time="07:30")
    assert world.runs("2026-12-20 07:30:02") == ["morning"]
    assert world.runs("2026-12-20 07:30:00") == []


def test_a_disabled_one_does_not_run(world):
    world.put(time="07:30", enabled=False)
    assert world.runs("2026-12-20 07:30:00") == []


@pytest.mark.parametrize("rule", [
    {"time": "7:5"}, {"time": "24:00"}, {"time": "soon"}, {"time": "07:30", "days": []},
    {"time": "07:30", "days": ["someday"]}, {"time": "07:30", "days": [1]}, {"days": ["mon"]},
    {"time": "07:30", "interval_s": 60}, {"time": "07:30", "event": "power.changed"}])
def test_wrong_times_are_refused(world, rule):
    with pytest.raises(ValueError):
        world.put(**rule)
    assert world.store.rules() == []


def test_older_rules_still_run_beside_it(world):
    world.store.db.execute("INSERT INTO rules VALUES (?,?,?)", ("old", json.dumps(
        {"id": "old", "interval_s": 60, "actions": CARD}), world.now))
    world.store.db.commit()
    world.store.close()
    world.open()
    world.put(time="07:30")
    assert world.runs("2026-12-20 06:01:00") == ["old"]
    assert sorted(world.runs("2026-12-20 07:30:00")) == ["morning", "old"]


@pytest.mark.parametrize("kind, queued", [("alarm.stopped", True), ("alarm.unanswered", True), ("alarm.missed", True),
                                          ("call.answered", True), ("call.declined", True), ("call.missed", True),
                                          ("alarm.ringing", False)])
def test_muse_hears_how_alarms_and_calls_ended(tmp_path, kind, queued):
    from types import SimpleNamespace
    from androidtv.runtime import Runtime
    executor = SimpleNamespace(account=SimpleNamespace(home=tmp_path), workspace=SimpleNamespace(root=tmp_path))
    for notify in (True, False):
        native = SimpleNamespace(settings=lambda: json.dumps({"notify_muse": notify}))
        runtime = Runtime(executor, native, EventStore(tmp_path / f"{notify}.sqlite"))
        assert runtime.emit(kind, {"id": "1"})["delivery"] == ("queued" if queued and notify else "local")
        runtime.close()
