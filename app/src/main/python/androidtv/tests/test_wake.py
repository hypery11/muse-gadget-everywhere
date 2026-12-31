"""Hey Muse flow tests: upstream's WakeWordInput is real, the detector, the call, the session and CallAudio are fakes."""

from __future__ import annotations

import asyncio
import gc
import json
import logging
import sys
import threading
import time
import warnings
from collections import deque

import pytest

sys.path.insert(0, "vendor/muse-gadget-sdk/linux/src")
sys.path.insert(0, "app/src/main/python")

from musegadget import cli, wakeword  # noqa: E402
from musegadget.voice_audio import WavAudio  # noqa: E402
from musegadget.wakeword_input import WakeWordBacklogError, WakeWordInput  # noqa: E402

from androidtv import service, voice, wake  # noqa: E402
from test_voice import FakeCall, Listener as PlainListener, slow_lookup, waits, world  # noqa: E402,F401  (the fixtures)

NOISE = bytes(1920)
WAKE = bytes([7]) * 1920
SECRET = "secret words in /data/user/0/x"


class Listener(PlainListener):
    """The Kotlin CallListener; every event also goes to the shared order list."""

    def __init__(self, order):
        super().__init__()
        self.order = order
        self.times = []

    def onEvent(self, text):  # noqa: N802
        super().onEvent(text)
        event = self.events[-1]
        self.order.append(event["type"] + (":" + event["state"] if event["type"] == "state" else ""))
        self.times.append(time.monotonic())


class Bridge:
    """CallAudio as Chaquopy shows it to Python, with the wake phases."""

    def __init__(self, order):
        self.order = order
        self.frames = deque()
        self.active = True
        self.begin_result = True
        self.begin_calls = 0
        self.end_calls = 0
        self.closed = 0

    def push(self, *frames):
        self.frames.extend(frames)

    def readFrame(self):  # noqa: N802
        return self.frames.popleft() if self.frames else None

    def clearCapture(self):  # noqa: N802
        pass

    def queuedCaptureBytes(self):  # noqa: N802
        return 0

    def isActive(self):  # noqa: N802
        return self.active

    def isSpeaking(self):  # noqa: N802
        return self.active

    def playbackCapacity(self):  # noqa: N802
        return 8 * len(NOISE)

    def pendingPlayback(self):  # noqa: N802
        return 0

    def getStopReason(self):  # noqa: N802
        return None if self.active else "capture_failed"

    def beginCall(self):  # noqa: N802
        self.begin_calls += 1
        self.order.append("beginCall")
        return self.begin_result

    def endCall(self):  # noqa: N802
        self.end_calls += 1
        self.order.append("endCall")

    def write(self, pcm):
        return 1920

    def flush(self):
        return 0

    def close(self):
        self.closed += 1


class Detector:
    def __init__(self, sensitivity="default"):
        self.sensitivity = sensitivity
        self.closed = 0
        self.fed = 0
        self.fail_with = None

    def reset(self):
        pass

    def feed(self, pcm):
        self.fed += 1
        if self.fail_with is not None:
            raise self.fail_with
        return pcm == WAKE

    def close(self):
        self.closed += 1

    def resampler(self):
        class Identity:
            def feed(self, pcm):
                return pcm

        return Identity()


class WakeFakeCall(FakeCall):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.cleanup_error = None
        self.cleanup_cancelled = False


class Rig:
    def __init__(self, world, monkeypatch):
        self.world = world
        self.order = []
        self.listener = Listener(self.order)
        self.bridge = Bridge(self.order)
        self.detectors = []
        self.inputs = []
        self.checks = []
        self.thread = None
        self.out = None
        rig = self

        def make_detector(model_path=None, sensitivity="default"):
            detector = Detector(sensitivity)
            rig.detectors.append(detector)
            return detector

        class RecordingInput(WakeWordInput):
            def __init__(self, *args, **kwargs):
                super().__init__(*args, **kwargs)
                self.closed = 0
                rig.inputs.append(self)

            async def aclose(self):
                self.closed += 1
                await super().aclose()

        monkeypatch.setattr(wakeword, "WakeWordDetector", make_detector)
        monkeypatch.setattr(wake, "WakeWordInput", RecordingInput)
        monkeypatch.setattr(voice, "VoiceCall", lambda session, **kwargs: WakeFakeCall(world, session, **kwargs))
        monkeypatch.setattr(service, "with_session", lambda fn, timeout: self.checks.append(timeout))
        monkeypatch.setattr(wake, "FAILURE_PAUSE_S", 0.05)
        self.monkeypatch = monkeypatch

    def start(self, options="{}"):
        def go():
            self.out = json.loads(wake.run(self.bridge, self.listener, options))

        self.thread = threading.Thread(target=go, daemon=True)
        self.thread.start()
        return self

    def wait_for(self, condition, timeout=3):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            if condition():
                return
            time.sleep(0.005)
        raise AssertionError(f"timed out; events so far: {self.order}")

    def saw(self, name, count=1):
        return lambda: self.order.count(name) >= count

    def trigger(self):
        self.bridge.push(NOISE, NOISE, NOISE, WAKE)

    def join(self, timeout=3):
        self.thread.join(timeout)
        assert not self.thread.is_alive(), f"run did not return; events so far: {self.order}"
        return self.out

    def stop_and_join(self):
        assert wake.stop() is True
        return self.join()

    def blocking_call(self):
        async def behaviour(call):
            call.ready.set()
            call.world.entered.set()
            await asyncio.Event().wait()

        self.world.behaviour = behaviour


@pytest.fixture
def rig(world, monkeypatch):
    r = Rig(world, monkeypatch)
    yield r
    if r.thread is not None and r.thread.is_alive():
        wake.stop()
        r.thread.join(3)
    assert not wake.listening()
    assert not voice.active()


STOPPED = {"ok": True, "reason": "stopped"}


def test_the_speech_guard_matches_upstream():
    assert wake.WAKE_SPEECH_TIMEOUT_S == cli.WAKE_SPEECH_TIMEOUT == 5.0
    assert wake.SENSITIVITIES == frozenset(wakeword._SENSITIVITIES)


def test_waiting_audio_never_reaches_the_call_before_a_wake(rig):
    rig.start().wait_for(rig.saw("listening"))
    rig.bridge.push(NOISE, NOISE, NOISE)
    rig.wait_for(lambda: not rig.bridge.frames and rig.detectors[0].fed >= 3)
    assert wake.listening() is True
    assert rig.world.sessions == [] and rig.world.calls == []
    assert rig.bridge.begin_calls == 0
    assert rig.order == ["listening"]
    assert rig.stop_and_join() == STOPPED


def test_a_wake_starts_a_call_with_preroll_and_the_speech_guard(rig):
    rig.blocking_call()
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert rig.world.entered.wait(3)
    [call] = rig.world.calls
    assert call.kwargs["speech_timeout"] == 5.0
    assert call.kwargs["speech_after_bytes"] == call.source.preroll_bytes == 4 * 1920
    assert isinstance(call.source, WakeWordInput)
    assert isinstance(call.output, voice.AndroidAudio)
    assert call.realtime_input is True
    assert call.kwargs["half_duplex"] is True
    assert call.kwargs["idle_timeout"] == 45 and call.kwargs["overall_timeout"] == 300
    assert wake.listening() is False
    assert rig.stop_and_join() == STOPPED


def test_full_duplex_and_sensitivity_options_apply(rig):
    rig.blocking_call()
    rig.start('{"sensitivity": "high", "full_duplex": true}').wait_for(rig.saw("listening"))
    assert rig.detectors[0].sensitivity == "high"
    rig.trigger()
    assert rig.world.entered.wait(3)
    assert rig.world.calls[0].kwargs["half_duplex"] is False
    rig.stop_and_join()


def test_the_events_of_one_wake_come_in_order(rig):
    async def behaviour(call):
        call.ready.set()
        await asyncio.sleep(0.05)
        return "remote_end"

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    assert rig.order == ["listening", "wake", "state:connecting", "beginCall", "state:ready", "endCall",
                         "call_ended", "listening"]
    assert rig.listener.events[-2] == {"type": "call_ended", "reason": "remote_end"}
    assert rig.stop_and_join() == STOPPED


def test_a_wake_with_no_speech_after_the_preroll_ends_and_listens_again(rig):
    async def behaviour(call):
        call.ready.set()
        return "no_speech"

    rig.world.behaviour = behaviour
    rig.monkeypatch.setattr(wake, "FAILURE_PAUSE_S", 30)   # only a failure pauses
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    assert {"type": "call_ended", "reason": "no_speech"} in rig.listener.events
    assert rig.order[-2:] == ["call_ended", "listening"]
    assert len(rig.inputs) == 2 and rig.inputs[0].closed == 1   # a new listener per round, the old one closed
    assert rig.detectors[0].closed == 0 and len(rig.detectors) == 1   # one detector for the run
    assert wake.listening() is True
    assert rig.stop_and_join() == STOPPED
    assert rig.inputs[1].closed == 1 and rig.detectors[0].closed == 1


def test_hang_up_while_only_listening_is_false(rig):
    rig.start().wait_for(rig.saw("listening"))
    assert voice.hang_up() is False
    assert rig.thread.is_alive()
    rig.stop_and_join()


def test_hang_up_ends_the_call_but_keeps_listening(rig):
    rig.blocking_call()
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert rig.world.entered.wait(3)
    assert voice.hang_up() is True
    rig.wait_for(rig.saw("listening", 2))
    assert {"type": "call_ended", "reason": "hung_up"} in rig.listener.events
    assert rig.bridge.end_calls == 1
    assert wake.listening() is True and rig.thread.is_alive()
    assert voice.hang_up() is False   # listening again
    assert rig.stop_and_join() == STOPPED


def test_hang_up_twice_does_not_look_like_a_cancelled_cleanup(rig):
    async def behaviour(call):
        call.ready.set()
        call.world.entered.set()
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            try:   # upstream's shielded end-call: a second cancel is only noted
                await asyncio.sleep(0.2)
            except asyncio.CancelledError:
                call.cleanup_cancelled = True
            raise

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert rig.world.entered.wait(3)
    assert voice.hang_up()
    time.sleep(0.05)   # the call is in its end-call now
    assert voice.hang_up()
    rig.wait_for(rig.saw("listening", 2))
    assert rig.world.calls[0].cleanup_cancelled is False
    assert rig.thread.is_alive()
    rig.stop_and_join()


def test_hang_up_wins_over_the_audio_closing_at_the_same_time(rig):
    # Kotlin hangs up and closes CallAudio at once; the closed audio may reach the call first.
    async def behaviour(call):
        call.ready.set()
        call.world.entered.set()
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            raise voice.AudioStopped("closed by Kotlin")

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert rig.world.entered.wait(3)
    assert voice.hang_up()
    rig.wait_for(rig.saw("listening", 2))
    assert {"type": "call_ended", "reason": "hung_up"} in rig.listener.events
    assert not any(e["type"] == "call_failed" for e in rig.listener.events)
    rig.stop_and_join()


def test_a_hang_up_between_the_wake_and_the_call_task_ends_the_call(rig):
    hung = []

    class HangsUpOnWake(Listener):
        def onEvent(self, text):  # noqa: N802
            super().onEvent(text)
            if json.loads(text)["type"] == "wake":
                hung.append(voice.hang_up())

    rig.listener = HangsUpOnWake(rig.order)
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    assert hung == [True]
    assert rig.world.calls == [] and rig.world.sessions == []
    assert {"type": "call_ended", "reason": "hung_up"} in rig.listener.events
    assert rig.bridge.begin_calls == rig.bridge.end_calls == 0   # the call task never ran
    rig.stop_and_join()


def test_a_hang_up_during_the_vm_lookup_ends_the_call_at_once(rig, slow_lookup, caplog):
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert slow_lookup.asked.wait(3)
    began = time.monotonic()
    assert voice.hang_up() is True
    rig.wait_for(rig.saw("listening", 2))
    assert time.monotonic() - began < 1
    assert {"type": "call_ended", "reason": "hung_up"} in rig.listener.events
    assert not any(e["type"] == "call_failed" for e in rig.listener.events)
    assert rig.world.sessions == [] and rig.bridge.end_calls == 1
    slow_lookup.finish()   # while it listens again: nobody hears the answer, and nothing complains
    assert wake.listening() is True
    assert rig.stop_and_join() == STOPPED
    gc.collect()
    assert slow_lookup.uncaught == []
    assert [r for r in caplog.records if r.name == "asyncio"] == []
    assert "abc123" not in caplog.text


def test_a_stop_during_the_vm_lookup_returns_at_once(rig, slow_lookup):
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert slow_lookup.asked.wait(3)
    began = time.monotonic()
    assert wake.stop() is True
    assert rig.join() == STOPPED
    assert time.monotonic() - began < 1
    slow_lookup.finish()
    assert slow_lookup.uncaught == []


def test_a_lookup_that_fails_after_a_hang_up_says_hung_up(rig, monkeypatch):
    # Python 3.11's wait_for can swallow the cancel of a hang-up that arrives as the lookup ends.
    def fails(token, root):
        with wake._lock:
            wake._hung = True
        return [], 500

    monkeypatch.setattr(voice, "fetch_vms_with_status", fails)
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    assert {"type": "call_ended", "reason": "hung_up"} in rig.listener.events
    assert not any(e["type"] == "call_failed" for e in rig.listener.events)
    assert rig.world.sessions == []
    assert wake.listening() is True
    assert rig.stop_and_join() == STOPPED


def test_an_end_that_was_not_confirmed_is_a_failure_also_after_a_hang_up(rig):
    async def behaviour(call):
        call.ready.set()
        call.world.entered.set()
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            call.cleanup_error = OSError("end-call failed")
            raise

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert rig.world.entered.wait(3)
    assert voice.hang_up() is True
    assert rig.join() == {"ok": False, "error": "OSError"}
    assert rig.listener.events[-1] == {"type": "call_failed", "error": "The call failed (OSError)"}


def test_stop_while_listening_returns_stopped_and_closes_the_detector(rig):
    assert wake.stop() is False   # nothing running
    rig.start().wait_for(rig.saw("listening"))
    assert wake.stop() is True
    assert rig.join() == STOPPED
    assert rig.detectors[0].closed == 1 and rig.inputs[0].closed == 1
    assert wake.listening() is False
    assert wake.stop() is False


def test_stop_before_the_loop_exists_while_the_detector_is_created(rig, monkeypatch):
    creating, release = threading.Event(), threading.Event()
    make = wakeword.WakeWordDetector

    def slow(**kwargs):
        creating.set()
        release.wait(3)
        return make(**kwargs)

    monkeypatch.setattr(wakeword, "WakeWordDetector", slow)
    rig.start()
    assert creating.wait(3)
    assert wake.stop() is True
    release.set()
    assert rig.join() == STOPPED
    assert rig.detectors[0].closed == 1
    assert rig.order == []   # never listened
    assert voice.active() is False


def test_stop_during_a_call_hangs_up_and_returns_stopped(rig):
    async def behaviour(call):
        call.ready.set()
        call.world.entered.set()
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            await asyncio.sleep(0.05)   # upstream's end-call
            rig.order.append("end_call_sent")
            raise

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert rig.world.entered.wait(3)
    assert wake.stop() is True
    assert wake.stop() is True   # a second stop does not cancel the end-call again
    assert rig.join() == STOPPED
    assert rig.order.index("end_call_sent") < rig.order.index("endCall")
    assert rig.order.count("listening") == 1
    assert rig.detectors[0].closed == 1 and rig.inputs[0].closed == 1
    assert rig.bridge.end_calls == 1


def test_audio_stopping_after_a_stop_request_still_returns_stopped(rig):
    async def behaviour(call):
        call.ready.set()
        call.world.entered.set()
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            raise voice.AudioStopped("closed by Kotlin")

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert rig.world.entered.wait(3)
    wake.stop()
    rig.bridge.active = False
    assert rig.join() == STOPPED


def test_stop_during_the_connection_check_returns_at_once(rig):
    blocked = threading.Event()
    entered = threading.Event()

    def check(fn, timeout):
        entered.set()
        blocked.wait(5)

    rig.monkeypatch.setattr(service, "with_session", check)
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert entered.wait(3)
    started = time.monotonic()
    assert wake.stop() is True
    assert rig.join() == STOPPED
    assert time.monotonic() - started < 1
    blocked.set()
    assert rig.world.sessions == []
    assert rig.bridge.end_calls == rig.bridge.begin_calls == 0


def test_stop_between_a_call_and_the_next_round(rig):
    class StopsOnCallEnd(Listener):
        def onEvent(self, text):  # noqa: N802
            super().onEvent(text)
            if json.loads(text)["type"] == "call_ended":
                wake.stop()

    rig.listener = StopsOnCallEnd(rig.order)
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert rig.join() == STOPPED
    assert rig.order.count("listening") == 1
    assert rig.detectors[0].closed == 1 and rig.inputs[0].closed == 1


def test_a_failing_close_after_a_stop_is_still_a_stop(rig):
    async def broken_close(self):
        raise asyncio.TimeoutError("wake-word capture shutdown timed out")

    rig.start().wait_for(rig.saw("listening"))
    rig.monkeypatch.setattr(type(rig.inputs[0]), "aclose", broken_close)
    wake.stop()
    assert rig.join() == STOPPED


def test_a_backlog_error_returns_to_listening(rig):
    async def behaviour(call):
        call.ready.set()
        raise WakeWordBacklogError("capture exceeded the buffer")

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    assert {"type": "call_ended", "reason": "capture_backlog"} in rig.listener.events
    assert not any(e["type"] == "call_failed" for e in rig.listener.events)
    assert rig.stop_and_join() == STOPPED


def test_a_call_whose_end_was_not_confirmed_ends_the_run(rig):
    async def behaviour(call):
        call.ready.set()
        call.cleanup_error = OSError("end-call failed")
        raise WakeWordBacklogError("capture exceeded the buffer")

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert rig.join() == {"ok": False, "error": "OSError"}
    assert rig.order.count("listening") == 1
    assert rig.detectors[0].closed == 1 and rig.inputs[0].closed == 1
    assert rig.listener.events[-1] == {"type": "call_failed", "error": "The call failed (OSError)"}


def test_an_end_call_timeout_does_not_read_as_no_pickup(rig):
    async def behaviour(call):
        call.ready.set()
        call.cleanup_error = TimeoutError("end-call timed out")
        raise TimeoutError("voice worker shutdown timed out")

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert rig.join() == {"ok": False, "error": "TimeoutError"}
    assert rig.listener.events[-1] == {"type": "call_failed", "error": "The call failed (TimeoutError)"}


def test_a_hang_up_during_a_calls_own_end_call_keeps_listening(rig):
    # As upstream's run(): the call ends by itself, a hang-up arrives in its clean-up, the end-call still completes.
    async def behaviour(call):
        call.ready.set()
        call.world.entered.set()
        cleanup = asyncio.ensure_future(asyncio.sleep(0.3))   # idle_timeout fired: the end-call is on its way
        cancelled = False
        while not cleanup.done():
            try:
                await asyncio.shield(cleanup)
            except asyncio.CancelledError:
                cancelled = True
        call.cleanup_cancelled = cancelled
        if cancelled:
            raise asyncio.CancelledError
        return "idle_timeout"

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert rig.world.entered.wait(3)
    assert voice.hang_up() is True
    rig.wait_for(rig.saw("listening", 2))
    assert rig.world.calls[0].cleanup_cancelled is True
    assert {"type": "call_ended", "reason": "hung_up"} in rig.listener.events
    assert not any(e["type"] == "call_failed" for e in rig.listener.events)
    assert rig.thread.is_alive()
    assert rig.stop_and_join() == STOPPED


def test_a_cancel_nobody_asked_for_fails_the_call_and_listens_again(rig):
    async def behaviour(call):
        call.ready.set()
        raise asyncio.CancelledError

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    assert {"type": "call_failed", "error": "The call failed (CancelledError)"} in rig.listener.events
    assert rig.stop_and_join() == STOPPED


def test_detector_failure_reports_the_class_name_only(rig, monkeypatch, caplog):
    def broken(**kwargs):
        raise wakeword.WakeWordUnavailableError(SECRET)

    monkeypatch.setattr(wakeword, "WakeWordDetector", broken)
    with caplog.at_level(logging.DEBUG):
        out = json.loads(wake.run(rig.bridge, rig.listener, "{}"))
    assert out == {"ok": False, "error": "WakeWordUnavailableError"}
    assert SECRET not in caplog.text and "secret" not in caplog.text
    assert rig.order == [] and voice.active() is False


def test_a_detector_that_fails_while_listening_ends_the_run(rig, caplog):
    with caplog.at_level(logging.DEBUG):
        rig.start().wait_for(rig.saw("listening"))
        rig.detectors[0].fail_with = RuntimeError(SECRET)
        rig.bridge.push(NOISE)
        assert rig.join() == {"ok": False, "error": "RuntimeError"}
    assert "secret" not in caplog.text
    assert rig.detectors[0].closed == 1 and rig.inputs[0].closed == 1


def test_a_stopped_microphone_while_listening_ends_the_run(rig):
    rig.start().wait_for(rig.saw("listening"))
    rig.bridge.active = False
    assert rig.join() == {"ok": False, "error": "AudioStopped"}
    assert rig.detectors[0].closed == 1


def test_a_stopped_microphone_during_a_call_reports_and_ends_the_run(rig):
    async def behaviour(call):
        call.ready.set()
        rig.bridge.active = False
        raise voice.AudioStopped("audio device stopped")

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert rig.join() == {"ok": False, "error": "AudioStopped"}
    assert {"type": "call_failed", "error": "Microphone stopped"} in rig.listener.events
    assert rig.bridge.end_calls == 1


def test_a_lost_speaker_fails_the_call_and_listens_again(rig):
    async def behaviour(call):
        call.ready.set()
        raise voice.AudioStopped("audio device playback queue full")   # write() returned -1; capture is fine

    rig.world.behaviour = behaviour
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    assert {"type": "call_failed", "error": "Call audio stopped"} in rig.listener.events
    assert rig.order[-3:] == ["endCall", "call_failed", "listening"]
    assert rig.thread.is_alive()
    assert rig.stop_and_join() == STOPPED


def test_listening_asks_for_a_frame_every_20_ms_and_its_call_every_10(rig, waits):
    in_call = []

    async def behaviour(call):
        call.ready.set()
        reader = asyncio.ensure_future(call.source.__aiter__().__anext__())
        # What was waited for when the words were heard is over by then; from here on it is the call's own pace.
        await asyncio.sleep(0.05)
        before = len(waits)
        rig.bridge.push(NOISE)
        while len(waits) < before + 3:
            await asyncio.sleep(0)
        in_call.extend(waits[before:])
        reader.cancel()
        await asyncio.gather(reader, return_exceptions=True)
        return "remote_end"

    rig.world.behaviour = behaviour
    rig.start().wait_for(lambda: len(waits) >= 3)
    assert set(waits) == {0.02}
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    assert set(in_call) == {0.01}
    after = len(waits)
    rig.wait_for(lambda: len(waits) >= after + 3)
    assert set(waits[after:]) == {0.02}   # and slower again once the call is over
    assert rig.stop_and_join() == STOPPED


def test_research_warning_is_not_logged(rig, monkeypatch):
    def noisy(model_path=None, sensitivity="default"):
        warnings.warn("Hey Muse is an experimental model", wakeword.ResearchWakeWordWarning, stacklevel=2)
        return Detector(sensitivity)

    monkeypatch.setattr(wakeword, "WakeWordDetector", noisy)
    with warnings.catch_warnings(record=True) as seen:
        warnings.simplefilter("always")
        rig.start().wait_for(rig.saw("listening"))
        rig.stop_and_join()
        warnings.warn("other", UserWarning)   # the filter is back to the outer one
    assert [w.category for w in seen] == [UserWarning]


@pytest.mark.parametrize("options", [
    '{"sensitivity": "loud"}', '{"sensitivity": 3}', '{"unknown": 1}', '{"full_duplex": "yes"}', "[]", "not json",
])
def test_bad_options_are_refused_before_anything_starts(rig, options):
    out = json.loads(wake.run(rig.bridge, rig.listener, options))
    assert out == {"ok": False, "error": "ValueError"}
    assert rig.detectors == [] and rig.order == [] and voice.active() is False


def test_a_second_run_is_refused(rig):
    rig.start().wait_for(rig.saw("listening"))
    out = json.loads(wake.run(rig.bridge, rig.listener, "{}"))
    assert out == {"ok": False, "error": "InProgress"}
    assert len(rig.detectors) == 1
    rig.stop_and_join()


def test_calls_are_refused_while_listening(rig):
    rig.start().wait_for(rig.saw("listening"))
    refused = {"ok": False, "error": "A call is already in progress"}
    assert json.loads(voice.start(rig.bridge, Listener([]), "{}")) == refused
    assert json.loads(voice.start_wav("in.wav", "out.wav", Listener([]), "{}")) == refused
    rig.stop_and_join()


def test_the_connection_is_checked_off_the_loop_on_every_wake(rig):
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 3))
    assert rig.checks == [2, 2]
    rig.stop_and_join()


def test_not_connected_fails_the_call_and_listens_again(rig):
    def not_connected(fn, timeout):
        raise ConnectionError("Not connected to Muse")

    rig.monkeypatch.setattr(service, "with_session", not_connected)
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    assert {"type": "call_failed", "error": "Not connected to Muse"} in rig.listener.events
    assert rig.order[-2:] == ["call_failed", "listening"]
    assert rig.bridge.begin_calls == rig.bridge.end_calls == 0   # the TV's media is never interrupted
    assert rig.world.sessions == []
    assert rig.stop_and_join() == STOPPED


def test_a_speaker_that_cannot_open_fails_the_call_and_listens_again(rig):
    rig.bridge.begin_result = False
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    assert {"type": "call_failed", "error": wake.NO_CALL_AUDIO} in rig.listener.events
    assert rig.world.sessions == [] and rig.bridge.end_calls == 1
    rig.stop_and_join()


def test_a_failed_call_says_what_a_failed_manual_call_says(rig):
    rig.world.status = 500
    manual = json.loads(voice.start(rig.bridge, Listener([]), "{}"))
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    assert {"type": "call_failed", "error": manual["error"]} in rig.listener.events
    assert manual["error"] == voice.NO_VM
    rig.stop_and_join()


def test_an_unexpected_failure_reports_the_class_name_only(rig, caplog):
    async def behaviour(call):
        raise RuntimeError(SECRET)

    rig.world.behaviour = behaviour
    with caplog.at_level(logging.DEBUG):
        rig.start().wait_for(rig.saw("listening"))
        rig.trigger()
        rig.wait_for(rig.saw("listening", 2))
    assert {"type": "call_failed", "error": "The call failed (RuntimeError)"} in rig.listener.events
    assert "secret" not in caplog.text and SECRET not in json.dumps(rig.listener.events)
    rig.stop_and_join()


def test_a_failure_that_repeats_pauses_before_listening_again(rig):
    rig.monkeypatch.setattr(wake, "FAILURE_PAUSE_S", 0.3)
    rig.world.status = 500
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2))
    failed_at = rig.listener.times[[e["type"] for e in rig.listener.events].index("call_failed")]
    assert rig.listener.times[-1] - failed_at >= 0.29
    rig.stop_and_join()


def test_stop_interrupts_the_pause_after_a_failure(rig):
    rig.monkeypatch.setattr(wake, "FAILURE_PAUSE_S", 30)
    rig.world.status = 500
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("call_failed"))
    rig.wait_for(lambda: rig.inputs[0].closed == 1)
    started = time.monotonic()
    assert rig.stop_and_join() == STOPPED
    assert time.monotonic() - started < 1
    assert rig.order.count("listening") == 1


def test_a_failing_listener_does_not_stop_the_flow(rig, caplog):
    class Broken:
        def onEvent(self, text):  # noqa: N802
            rig.order.append(json.loads(text)["type"])
            raise RuntimeError(SECRET)

    rig.listener = Broken()
    with caplog.at_level(logging.DEBUG):
        rig.start().wait_for(rig.saw("listening"))
        rig.trigger()
        rig.wait_for(rig.saw("listening", 2))
    assert "secret" not in caplog.text
    assert rig.stop_and_join() == STOPPED


def test_start_and_start_wav_are_unchanged(world, tmp_path):
    out = json.loads(voice.start(object_bridge(), PlainListener(), "{}"))
    assert out == {"ok": True, "reason": "remote_end"}
    [call] = world.calls
    assert "speech_timeout" not in call.kwargs and "speech_after_bytes" not in call.kwargs
    assert isinstance(call.output, voice.AndroidAudio) and call.source is call.output
    import wave
    path = tmp_path / "in.wav"
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(24000)
        handle.writeframes(bytes(1920))
    out = json.loads(voice.start_wav(str(path), str(tmp_path / "out.wav"), PlainListener(), "{}"))
    assert out == {"ok": True, "reason": "remote_end"}
    assert isinstance(world.calls[-1].output, WavAudio)
    assert world.calls[-1].realtime_input is False


def object_bridge():
    class Plain:
        def clearCapture(self):  # noqa: N802
            pass

        def isActive(self):  # noqa: N802
            return True

        def queuedCaptureBytes(self):  # noqa: N802
            return 0

    return Plain()


def swallow_the_cancel(rig, monkeypatch):
    """Python 3.11's wait_for returns the result when the cancel arrives as the inner await finishes."""
    from test_voice import FakeSession
    entered = threading.Event()

    async def wait_transport_ready(self, timeout):
        entered.set()
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            return   # swallowed

    monkeypatch.setattr(FakeSession, "wait_transport_ready", wait_transport_ready)
    return entered


def test_a_hang_up_that_a_swallowed_cancel_hides_still_ends_the_call(rig, monkeypatch):
    entered = swallow_the_cancel(rig, monkeypatch)
    rig.blocking_call()
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert entered.wait(3)
    assert voice.hang_up() is True
    rig.wait_for(rig.saw("listening", 2))
    assert {"type": "call_ended", "reason": "hung_up"} in rig.listener.events
    assert not hasattr(rig.world.calls[0], "source")   # the call never started
    assert rig.bridge.end_calls == 1
    assert rig.stop_and_join() == STOPPED


def test_a_stop_that_a_swallowed_cancel_hides_still_ends_the_call(rig, monkeypatch):
    entered = swallow_the_cancel(rig, monkeypatch)
    rig.blocking_call()
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert entered.wait(3)
    assert wake.stop() is True
    assert rig.join() == STOPPED
    assert not hasattr(rig.world.calls[0], "source")


def test_a_hang_up_while_beginCall_runs_ends_the_call_audio_only_after_it(rig):  # noqa: N802
    release, inside = threading.Event(), threading.Event()
    returned = []

    def begin():
        rig.order.append("beginCall")
        inside.set()
        release.wait(5)
        returned.append(len(rig.order))
        return True

    rig.bridge.beginCall = begin
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert inside.wait(3)
    assert voice.hang_up() is True
    time.sleep(0.15)
    assert rig.bridge.end_calls == 0   # not while beginCall is still opening the speaker
    release.set()
    rig.wait_for(rig.saw("listening", 2))
    assert rig.order.index("endCall") > rig.order.index("beginCall")
    assert returned and rig.bridge.end_calls == 1
    assert {"type": "call_ended", "reason": "hung_up"} in rig.listener.events
    rig.stop_and_join()


def test_beginCall_does_not_block_the_loop(rig):  # noqa: N802
    release, inside = threading.Event(), threading.Event()

    def begin():
        inside.set()
        release.wait(5)
        return True

    rig.bridge.beginCall = begin
    rig.blocking_call()
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    assert inside.wait(3)
    rig.bridge.push(NOISE, NOISE, NOISE)   # capture is read on the loop
    try:
        rig.wait_for(lambda: not rig.bridge.frames, timeout=1)
    finally:
        release.set()
    rig.stop_and_join()
