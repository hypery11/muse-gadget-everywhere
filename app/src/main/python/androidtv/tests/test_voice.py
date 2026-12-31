"""Voice call tests: upstream's VoiceCall and LinkSession are faked; no network, no audio device."""

from __future__ import annotations

import asyncio
import gc
import json
import logging
import sys
import threading
import time
import wave

import pytest

sys.path.insert(0, "vendor/muse-gadget-sdk/linux/src")
sys.path.insert(0, "app/src/main/python")

from musegadget import config  # noqa: E402
from musegadget.voice_audio import WavAudio  # noqa: E402
from musegadget.voice_call import (AudioChunk, PlaybackFlushed, ResponseDone,  # noqa: E402
                                   ResponseStarted, TranscriptDelta, TranscriptDone, Working)

from androidtv import service, voice  # noqa: E402

NODE_ID = "tv-a1b2c3"
FRAME = bytes(range(256)) * 7 + bytes(128)   # 1920 bytes
VMS = [
    {"vm_id": "vm-first", "vm_name": "first", "vm_url": "wss://vm-first.example/", "vm_auth_token": "tok-first",
     "is_default": True},
    {"vm_id": "vm-second", "vm_name": "second", "vm_url": "wss://vm-second.example/", "vm_auth_token": "tok-second",
     "is_default": False},
]


def pairing(pairing_id="pairing-1"):
    return {"pairing_id": pairing_id, "access_token": "access-secret", "refresh_token": "refresh-secret",
            "node_id": NODE_ID, "preferred_vm_id": "vm-second"}


class Listener:
    def __init__(self):
        self.events = []

    def onEvent(self, text):  # noqa: N802 - the Kotlin CallListener method
        self.events.append(json.loads(text))


class Bridge:
    """CallAudio as Chaquopy shows it to Python."""

    def __init__(self, frames=(), active=True, write_result=1920, stop_reason="capture_failed"):
        self.frames = list(frames)
        self.active = active
        self.stop_reason = stop_reason
        self.write_result = write_result
        self.cleared = 0
        self.written = []
        self.closed = 0

    def readFrame(self):  # noqa: N802
        return self.frames.pop(0) if self.frames else None

    def clearCapture(self):  # noqa: N802
        self.cleared += 1

    def write(self, pcm):
        self.written.append(pcm)
        return self.write_result

    def flush(self):
        return 3840

    def isActive(self):  # noqa: N802
        return self.active

    def isSpeaking(self):  # noqa: N802
        return self.active

    def pendingPlayback(self):  # noqa: N802
        return max(0, self.write_result)

    def playbackCapacity(self):  # noqa: N802
        return 8 * len(FRAME)

    def getStopReason(self):  # noqa: N802
        return None if self.active else self.stop_reason

    def close(self):
        self.closed += 1


class FakeSession:
    def __init__(self, world, **kwargs):
        self.kwargs = kwargs
        world.sessions.append(self)
        self.world = world

    async def run(self, stop):
        await stop.wait()

    async def wait_transport_ready(self, timeout):
        if self.world.transport_error is not None:
            raise self.world.transport_error


class FakeCall:
    def __init__(self, world, session, **kwargs):
        self.session = session
        self.kwargs = kwargs
        self.ready = asyncio.Event()
        world.calls.append(self)
        self.world = world

    def emit(self, event):
        self.kwargs["on_event"](event)

    async def run(self, source, output, *, realtime_input=False):
        self.source, self.output, self.realtime_input = source, output, realtime_input
        return await self.world.behaviour(self)


class World:
    """What the fakes record, and what the fake call does."""

    def __init__(self):
        self.sessions = []
        self.calls = []
        self.lookups = []
        self.status = 200
        self.transport_error = None
        self.entered = threading.Event()

        async def remote_end(call):
            call.ready.set()
            self.entered.set()
            return "remote_end"

        self.behaviour = remote_end


@pytest.fixture
def world(tmp_path, monkeypatch):
    monkeypatch.setenv(config.STATE_DIR_ENV, str(tmp_path))
    (tmp_path / config.PAIRING_FILE).write_text(json.dumps(pairing()))
    w = World()

    def fetch(token, root):
        w.lookups.append((token, root))
        return [dict(vm) for vm in VMS], w.status

    monkeypatch.setattr(voice, "fetch_vms_with_status", fetch)
    monkeypatch.setattr(voice, "LinkSession", lambda **kwargs: FakeSession(w, **kwargs))
    monkeypatch.setattr(voice, "VoiceCall", lambda session, **kwargs: FakeCall(w, session, **kwargs))
    monkeypatch.setattr(service, "with_session", lambda fn, timeout: None)
    yield w
    assert not voice.active()


def start_in_thread(bridge, listener=None, options="{}"):
    result = {}

    def run():
        result["out"] = json.loads(voice.start(bridge, listener or Listener(), options))

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    return thread, result


def block_until_hung_up():
    async def behaviour(call):
        call.ready.set()
        call.world.entered.set()
        await asyncio.Event().wait()   # until cancelled, as upstream's run is by a hang-up
    return behaviour


def test_the_call_uses_the_service_vm_and_the_pairing(world):
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert out == {"ok": True, "reason": "remote_end"}
    [session] = world.sessions
    assert session.kwargs["vm_id"] == "vm-second"
    assert session.kwargs["vm_auth_token"] == "tok-second"
    assert session.kwargs["register_device"] is False
    assert session.kwargs["app_id"] == "hatch-web"
    assert session.kwargs["device"].node_id == NODE_ID
    assert world.lookups[0][0] == "access-secret"
    [call] = world.calls
    assert call.session is session
    assert call.kwargs["device_id"] == NODE_ID
    assert call.kwargs["half_duplex"] is True
    assert call.kwargs["idle_timeout"] == 45
    assert call.kwargs["overall_timeout"] == 300
    assert isinstance(call.output, voice.AndroidAudio)
    assert call.source is call.output   # read whole, so upstream sees its backlog_bytes
    assert call.realtime_input is True


def test_not_connected_fails_fast(world, monkeypatch):
    def not_connected(fn, timeout):
        raise ConnectionError("Not connected to Muse")

    monkeypatch.setattr(service, "with_session", not_connected)
    started = time.monotonic()
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert time.monotonic() - started < 1
    assert out == {"ok": False, "error": "Not connected to Muse"}
    assert world.sessions == [] and world.lookups == []


def test_a_second_call_is_refused(world):
    world.behaviour = block_until_hung_up()
    thread, first = start_in_thread(Bridge())
    assert world.entered.wait(2)
    assert voice.active()
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert out == {"ok": False, "error": "A call is already in progress"}
    assert len(world.sessions) == 1
    assert voice.hang_up()
    thread.join(2)
    assert first["out"] == {"ok": True, "reason": "hung_up"}


def test_hang_up_ends_the_call_with_reason_hung_up(world):
    assert voice.hang_up() is False   # no call
    world.behaviour = block_until_hung_up()
    thread, result = start_in_thread(Bridge())
    assert world.entered.wait(2)
    started = time.monotonic()
    hanger = threading.Thread(target=voice.hang_up)
    hanger.start()
    hanger.join(2)
    thread.join(2)
    assert not thread.is_alive()
    assert time.monotonic() - started < 2
    assert result["out"] == {"ok": True, "reason": "hung_up"}
    assert not voice.active()
    assert voice.hang_up() is False


def test_hang_up_wins_over_the_audio_closing_at_the_same_time(world):
    # Kotlin hangs up and closes CallAudio at once; the closed audio may reach Python first.
    bridge = Bridge()

    async def behaviour(call):
        call.ready.set()
        call.world.entered.set()
        try:
            await asyncio.sleep(5)
        except asyncio.CancelledError:
            pass   # upstream's shielded shutdown absorbs the hang-up's cancel ...
        bridge.active = False
        async for _ in call.source:   # ... and the audio's OSError is what run() raises
            pass
        return "remote_end"

    world.behaviour = behaviour
    thread, result = start_in_thread(bridge)
    assert world.entered.wait(2)
    assert voice.hang_up()
    thread.join(2)
    assert result["out"] == {"ok": True, "reason": "hung_up"}


class SlowLookup:
    """Muse's list of computers, which answers only when the test says so; ``fails`` is what it raises then."""

    def __init__(self, monkeypatch, fails=None):
        self.fails = fails
        self.asked, self.answer = threading.Event(), threading.Event()
        self.thread = None
        self.uncaught = []
        monkeypatch.setattr(voice, "fetch_vms_with_status", self)
        monkeypatch.setattr(threading, "excepthook", self.uncaught.append)

    def __call__(self, token, root):
        self.thread = threading.current_thread()
        self.asked.set()
        self.answer.wait(10)
        if self.fails is not None:
            raise self.fails
        return [dict(vm) for vm in VMS], 200

    def finish(self):
        """Answer, too late for anyone, and wait until the lookup's thread is done."""
        self.answer.set()
        self.thread.join(5)
        assert not self.thread.is_alive()


@pytest.fixture(params=[None, OSError("token=abc123")], ids=["answers", "fails"])
def slow_lookup(request, monkeypatch):
    lookup = SlowLookup(monkeypatch, request.param)
    yield lookup
    lookup.answer.set()


def test_a_hang_up_during_the_vm_lookup_ends_the_call_at_once(world, slow_lookup, caplog):
    thread, result = start_in_thread(Bridge())
    assert slow_lookup.asked.wait(5)
    began = time.monotonic()
    assert voice.hang_up()
    thread.join(5)
    assert time.monotonic() - began < 1
    assert result["out"] == {"ok": True, "reason": "hung_up"}
    assert world.sessions == []
    slow_lookup.finish()   # the call's loop is closed by now: nobody hears the answer, and nothing complains
    gc.collect()           # asyncio reports an exception nobody looked at when its future goes
    assert slow_lookup.uncaught == []
    assert [r for r in caplog.records if r.name == "asyncio"] == []
    assert "abc123" not in caplog.text


def test_a_lookup_that_takes_too_long_is_given_up(world, slow_lookup, monkeypatch):
    monkeypatch.setattr(voice, "FETCH_TIMEOUT_S", 0.1)
    began = time.monotonic()
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert time.monotonic() - began < 1
    assert out == {"ok": False, "error": voice.NO_VM}
    slow_lookup.finish()
    assert slow_lookup.uncaught == []


def lost_hang_up(outcome):
    """A lookup that ends with ``outcome`` as the user hangs up: Python 3.11's wait_for can swallow that cancel."""
    def lookup(token, root):
        with voice._lock:
            voice._hangup = True
        if isinstance(outcome, Exception):
            raise outcome
        return outcome
    return lookup


@pytest.mark.parametrize("outcome", [([], 500), TimeoutError()], ids=["status", "timeout"])
def test_a_lookup_that_fails_after_a_hang_up_says_hung_up(world, monkeypatch, outcome):
    monkeypatch.setattr(voice, "fetch_vms_with_status", lost_hang_up(outcome))
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert out == {"ok": True, "reason": "hung_up"}
    assert world.sessions == []


def test_a_lookup_that_succeeds_after_a_hang_up_connects_to_nothing(world, monkeypatch):
    monkeypatch.setattr(voice, "fetch_vms_with_status", lost_hang_up((VMS, 200)))
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert out == {"ok": True, "reason": "hung_up"}
    assert world.sessions == []


def test_a_hang_up_swallowed_in_the_transport_wait_starts_no_call(world, monkeypatch):
    async def wait_transport_ready(self, timeout):
        async def inner():
            await asyncio.sleep(0)
            assert voice.hang_up()   # lands as the inner await finishes: wait_for returns, the cancel is gone

        await asyncio.wait_for(inner(), 5)

    monkeypatch.setattr(FakeSession, "wait_transport_ready", wait_transport_ready)
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert not any(hasattr(call, "source") for call in world.calls)   # never run, so Muse hears of no call
    assert out == {"ok": True, "reason": "hung_up"}


def test_a_hang_up_during_a_connection_check_that_fails_says_hung_up(world, monkeypatch):
    def not_connected(fn, timeout):
        assert voice.hang_up()
        raise ConnectionError("Not connected to Muse")

    monkeypatch.setattr(service, "with_session", not_connected)
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert out == {"ok": True, "reason": "hung_up"}


def test_a_failed_call_whose_end_was_not_confirmed_stays_failed_after_a_hang_up(world):
    async def behaviour(call):
        call.ready.set()
        with voice._lock:
            voice._hangup = True
        call.cleanup_error = TimeoutError()
        raise TimeoutError

    world.behaviour = behaviour
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert out == {"ok": False, "error": "The call failed (TimeoutError)"}


def test_a_stopped_microphone_ends_the_call_with_its_message(world):
    bridge = Bridge(active=False)

    async def behaviour(call):
        call.ready.set()
        async for _ in call.source:
            pass
        return "remote_end"

    world.behaviour = behaviour
    out = json.loads(voice.start(bridge, Listener(), "{}"))
    assert out == {"ok": False, "error": "Microphone stopped"}
    assert bridge.closed == 0   # the caller owns the audio


@pytest.mark.parametrize("stop_reason, text", [
    ("focus_lost", "Call audio stopped"),        # another app took the audio
    ("playback_failed", "Call audio stopped"),   # the speaker broke
    ("capture_failed", "Microphone stopped"),
])
@pytest.mark.parametrize("speaking", [False, True])
def test_the_error_names_what_stopped(world, stop_reason, text, speaking):
    bridge = Bridge(active=False, write_result=-1, stop_reason=stop_reason)

    async def behaviour(call):
        call.ready.set()
        if speaking:   # Muse's next sound notices it first, otherwise the next look at the microphone
            call.output.write(FRAME)
        async for _ in call.source:
            pass

    world.behaviour = behaviour
    assert json.loads(voice.start(bridge, Listener(), "{}")) == {"ok": False, "error": text}


def test_a_speaker_that_takes_no_more_is_not_a_lost_microphone(world):
    async def behaviour(call):
        call.output.write(FRAME)

    world.behaviour = behaviour
    out = json.loads(voice.start(Bridge(write_result=-1), Listener(), "{}"))
    assert out == {"ok": False, "error": "Call audio stopped"}


@pytest.fixture
def waits(monkeypatch):
    """How long the audio source waited each time there was no frame."""
    seen, sleep = [], asyncio.sleep

    async def recorded(delay, *args):
        if sys._getframe(1).f_code is voice.AndroidAudio.frames.__code__:
            seen.append(delay)
        return await sleep(delay, *args)

    monkeypatch.setattr(asyncio, "sleep", recorded)
    return seen


def test_a_call_asks_for_a_frame_every_10_ms(world, waits):
    async def behaviour(call):
        call.ready.set()
        reader = asyncio.ensure_future(call.source.__aiter__().__anext__())
        while len(waits) < 3:
            await asyncio.sleep(0)
        reader.cancel()
        await asyncio.gather(reader, return_exceptions=True)
        return "remote_end"

    world.behaviour = behaviour
    assert json.loads(voice.start(Bridge(), Listener(), "{}"))["ok"] is True
    assert set(waits) == {0.01}


def test_the_call_stops_sending_when_the_pairing_changes(world, tmp_path):
    assert json.loads(voice.start(Bridge(), Listener(), "{}"))["ok"] is True
    guard = world.sessions[0].kwargs["owner_guard"]
    assert guard() is True
    (tmp_path / config.PAIRING_FILE).write_text(json.dumps(pairing("pairing-2")))
    assert guard() is False


def test_events_reach_the_listener_as_json(world):
    async def behaviour(call):
        call.ready.set()
        await asyncio.sleep(0.05)
        for event in (ResponseStarted("r1"), TranscriptDelta("r1", "Hel"), TranscriptDone("r1", "Hello"),
                      ResponseDone("r1", "completed"), AudioChunk("r1", 0, FRAME), Working(True),
                      PlaybackFlushed(("r1",))):
            call.emit(event)
        return "remote_end"

    world.behaviour = behaviour
    listener = Listener()
    assert json.loads(voice.start(Bridge(), listener, "{}")) == {"ok": True, "reason": "remote_end"}
    assert listener.events == [
        {"type": "state", "state": "connecting"},
        {"type": "state", "state": "ready"},
        {"type": "response", "response_id": "r1"},
        {"type": "transcript", "response_id": "r1", "text": "Hel"},
        {"type": "transcript_done", "response_id": "r1", "text": "Hello"},
        {"type": "working", "working": True},
        {"type": "flushed"},
    ]


def test_a_failing_listener_does_not_end_the_call(world, caplog):
    class Broken:
        def onEvent(self, text):  # noqa: N802
            raise RuntimeError("transcript: secret words")

    async def behaviour(call):
        call.ready.set()
        await asyncio.sleep(0.05)
        call.emit(TranscriptDelta("r1", "secret words"))
        return "idle_timeout"

    world.behaviour = behaviour
    with caplog.at_level(logging.DEBUG):
        out = json.loads(voice.start(Bridge(), Broken(), "{}"))
    assert out == {"ok": True, "reason": "idle_timeout"}
    assert "RuntimeError" in caplog.text
    assert "secret" not in caplog.text


def test_android_audio_follows_the_upstream_audio_contract():
    bridge = Bridge(frames=[None, FRAME, None])
    audio = voice.AndroidAudio(bridge)

    async def two_reads():
        frames = audio.frames()
        first = await frames.__anext__()
        bridge.active = False
        with pytest.raises(OSError):
            await frames.__anext__()
        return first

    assert asyncio.run(two_reads()) == FRAME
    assert bridge.cleared == 1   # stale capture is dropped before the first frame
    assert audio.write(FRAME[:960]) == 1920
    bridge.write_result = -1
    with pytest.raises(OSError):
        audio.write(FRAME)
    with pytest.raises(ValueError):
        audio.write(b"")
    with pytest.raises(ValueError):
        audio.write(FRAME + b"\0\0")
    discarded = audio.flush()
    assert isinstance(discarded, int) and discarded == 3840
    audio.close()
    audio.close()
    assert bridge.closed == 2   # close() is the bridge's own, which is idempotent


def test_errors_never_carry_exception_text(world, caplog):
    async def behaviour(call):
        raise RuntimeError("token=abc123")

    world.behaviour = behaviour
    with caplog.at_level(logging.DEBUG):
        out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert out == {"ok": False, "error": "The call failed (RuntimeError)"}
    assert "abc123" not in caplog.text


def test_a_call_muse_does_not_pick_up_is_explained(world):
    world.transport_error = asyncio.TimeoutError()
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert out == {"ok": False, "error": "Muse didn't pick up in time"}


def test_vm_lookup_failure_is_explained(world):
    world.status = 401
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert out == {"ok": False, "error": "Couldn't find your Muse's computer; pair again if this keeps happening"}
    assert world.sessions == []


def test_no_vm_to_call_is_explained(world, monkeypatch):
    monkeypatch.setattr(voice, "fetch_vms_with_status", lambda token, root: ([], 200))
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert out == {"ok": False, "error": "Couldn't find your Muse's computer; pair again if this keeps happening"}
    assert world.sessions == []


def test_wav_entry_uses_upstream_wav_audio(world, tmp_path):
    source, played = tmp_path / "in.wav", tmp_path / "out.wav"
    with wave.open(str(source), "wb") as wav:
        wav.setparams((1, 2, 24000, 0, "NONE", "not compressed"))
        wav.writeframes(b"\0\0" * 4800)   # 0.2 s

    async def behaviour(call):
        call.ready.set()
        frames = [frame async for frame in call.source]
        call.output.write(frames[0])
        return "remote_end"

    world.behaviour = behaviour
    out = json.loads(voice.start_wav(str(source), str(played), Listener(), "{}"))
    assert out == {"ok": True, "reason": "remote_end"}
    [call] = world.calls
    assert isinstance(call.output, WavAudio)
    assert call.realtime_input is False
    with wave.open(str(played), "rb") as wav:   # closed, so its header is complete
        assert wav.getnframes() == 960


class _Clock:
    """Virtual time for the pacing harness: waiting and sending cost no wall time, so a minute runs in about a second."""

    def __init__(self):
        self.now = 1000.0

    def monotonic(self):
        return self.now

    def time(self):
        return self.now


class _VirtualLoop(asyncio.SelectorEventLoop):
    """An event loop on [_Clock]: when nothing is ready it jumps to the next timer instead of sleeping."""

    def __init__(self, clock):
        super().__init__()
        self._clock = clock
        select = self._selector.select

        def advance(timeout=None):
            if timeout:
                clock.now += timeout
            return select(0)

        self._selector.select = advance

    def time(self):
        return self._clock.now


class _LiveCapture:
    """CallAudio as the call reads it: a microphone delivers one 40 ms frame every 40 ms on an absolute schedule
    into a queue of 8 frames that drops the oldest when full (CallAudio.deliver), counted as dropped."""

    def __init__(self):
        self.queue = []
        self.dropped = 0

    def start(self, loop):
        first = loop.time()

        def deliver(n):
            if len(self.queue) >= 8:
                self.queue.pop(0)
                self.dropped += 1
            self.queue.append(FRAME)
            loop.call_at(first + (n + 1) * 0.04, deliver, n + 1)

        loop.call_at(first + 0.04, deliver, 1)

    def readFrame(self):  # noqa: N802
        return self.queue.pop(0) if self.queue else None

    def clearCapture(self):  # noqa: N802
        self.queue.clear()
        self.dropped = 0

    def queuedCaptureBytes(self):  # noqa: N802
        return len(self.queue) * len(FRAME)

    def isActive(self):  # noqa: N802
        return True


def frames_dropped(capture, source, send_s, seconds, monkeypatch):
    """Upstream's real VoiceCall._input reading [source] for [seconds] of live capture; every send takes [send_s]
    (encoding, encryption, the socket). Returns the frames the capture queue dropped."""
    from musegadget import voice_call
    from musegadget.voice_call import VoiceCall

    clock = _Clock()
    monkeypatch.setattr(voice_call, "time", clock)   # upstream paces with time.monotonic()
    loop = _VirtualLoop(clock)

    async def run():
        call = VoiceCall(object(), **voice.call_arguments(VoiceCall, NODE_ID))

        async def send(event):
            clock.now += send_s
            await asyncio.sleep(0)

        call._event = send
        call.ready.set()
        capture.start(asyncio.get_running_loop())
        reader = asyncio.create_task(call._input(source, True))
        await asyncio.sleep(seconds)
        reader.cancel()
        await asyncio.gather(reader, return_exceptions=True)

    try:
        loop.run_until_complete(run())
        loop.run_until_complete(loop.shutdown_asyncgens())
    finally:
        loop.close()
    return capture.dropped


@pytest.mark.parametrize("send_ms, seconds", [(0.5, 60), (2, 20)])
def test_upstream_input_keeps_up_with_a_live_capture_without_a_backlog(send_ms, seconds, monkeypatch):
    # Upstream no longer sets the pace of a live capture itself, so frames() alone loses nothing.
    capture = _LiveCapture()
    assert frames_dropped(capture, voice.AndroidAudio(capture).frames(), send_ms / 1000, seconds, monkeypatch) == 0


@pytest.mark.parametrize("send_ms, seconds", [(0, 60), (0.5, 60), (2, 60), (10, 20)])
def test_the_call_reads_android_audio_with_its_backlog_and_keeps_up(world, send_ms, seconds, monkeypatch):
    capture = _LiveCapture()

    async def behaviour(call):
        call.ready.set()
        return "remote_end"

    world.behaviour = behaviour
    assert json.loads(voice.start(capture, Listener(), "{}"))["ok"] is True
    [call] = world.calls
    assert frames_dropped(capture, call.source, send_ms / 1000, seconds, monkeypatch) == 0


def test_android_audio_reports_the_queued_capture_as_its_backlog():
    bridge = Bridge(frames=[FRAME, FRAME])
    bridge.queuedCaptureBytes = lambda: 1920 * len(bridge.frames)
    audio = voice.AndroidAudio(bridge)
    assert audio.backlog_bytes == 3840

    async def read_one():
        return await audio.__aiter__().__anext__()

    assert asyncio.run(read_one()) == FRAME
    assert audio.backlog_bytes == 1920


@pytest.mark.parametrize("options", [
    {"idle_timeout": 0}, {"idle_timeout": 1000}, {"overall_timeout": -5}, {"overall_timeout": 901},
    {"idle_timeout": True}, {"idle_timeout": "45"}, {"full_duplex": "yes"}, {"idle_timeout": float("nan")},
])
def test_options_are_validated(world, options):
    out = json.loads(voice.start(Bridge(), Listener(), json.dumps(options)))
    assert out["ok"] is False and out["error"]
    assert world.sessions == [] and world.lookups == []


def test_unreadable_options_are_refused(world):
    for text in ("not json", "[]"):
        out = json.loads(voice.start(Bridge(), Listener(), text))
        assert out["ok"] is False
    assert world.sessions == []


def test_options_reach_the_call(world):
    options = {"full_duplex": True, "idle_timeout": 20, "overall_timeout": 900}
    assert json.loads(voice.start(Bridge(), Listener(), json.dumps(options)))["ok"] is True
    [call] = world.calls
    assert call.kwargs["half_duplex"] is False
    assert call.kwargs["idle_timeout"] == 20
    assert call.kwargs["overall_timeout"] == 900


def test_android_audio_stops_reading_once_a_hang_up_was_asked_for():
    # Python 3.11's wait_for can swallow the cancel of a hang-up; the call's next read of its audio must still end it.
    async def read_one():
        async for _ in voice.AndroidAudio(Bridge(frames=[FRAME])):
            return "read"

    assert asyncio.run(read_one()) == "read"
    with voice._lock:
        voice._hangup = True
    try:
        with pytest.raises(asyncio.CancelledError):
            asyncio.run(read_one())
    finally:
        with voice._lock:
            voice._hangup = False


class _LiveSpeaker:
    """Fake CallAudio speaker draining at real time (48 000 B/s) against _Clock, to test VoiceCall._play pacing."""

    def __init__(self, clock, total_bytes, capacity=8 * len(FRAME)):
        self.clock = clock
        self.total_bytes = total_bytes
        self.capacity = capacity
        self.active = True
        self.speaking = True
        self.pending = 0
        self.last_t = clock.now
        self.written = 0
        self.underruns = 0
        self.started = False

    def _drain(self):
        dt = self.clock.now - self.last_t
        if dt > 0:
            consumed = int(dt * 48000)
            if self.started and self.written < self.total_bytes and consumed > self.pending:
                self.underruns += 1
            self.pending = max(0, self.pending - consumed)
            self.last_t = self.clock.now

    def isActive(self):  # noqa: N802
        return self.active

    def isSpeaking(self):  # noqa: N802
        return self.active and self.speaking

    def getStopReason(self):  # noqa: N802
        return None if self.active else "playback_failed"

    def playbackCapacity(self):  # noqa: N802
        return self.capacity

    def pendingPlayback(self):  # noqa: N802
        self._drain()
        return self.pending

    def write(self, pcm):
        self._drain()
        if not self.isSpeaking() or self.pending + len(pcm) > self.capacity:
            return -1
        self.pending += len(pcm)
        self.written += len(pcm)
        if self.pending >= 4 * len(FRAME):
            self.started = True
        return self.pending

    def flush(self):
        self._drain()
        dropped = self.pending
        self.pending = 0
        self.started = False
        return dropped


def test_android_audio_exposes_playback_room_and_stops_when_speaker_ends():
    bridge = Bridge(write_result=3840)
    audio = voice.AndroidAudio(bridge)
    assert audio.queue_bytes == 8 * len(FRAME)
    assert audio.queued_bytes == 3840

    bridge.active = False
    with pytest.raises(voice.AudioStopped):
        _ = audio.queued_bytes

    bridge.active = True
    bridge.isSpeaking = lambda: False
    with pytest.raises(voice.AudioStopped) as exc:
        _ = audio.queued_bytes
    assert exc.value.text == voice.CALL_AUDIO_STOPPED


def test_upstream_play_keeps_android_speaker_fed_without_underruns(monkeypatch):
    """With queue_bytes/queued_bytes declared, VoiceCall._play prefills and keeps the speaker full across jitter."""
    from musegadget import voice_call
    from musegadget.voice_call import VoiceCall

    clock = _Clock()
    monkeypatch.setattr(voice_call, "time", clock)
    loop = _VirtualLoop(clock)
    total = 50 * len(FRAME)
    speaker = _LiveSpeaker(clock, total_bytes=total)
    audio = voice.AndroidAudio(speaker)

    async def run():
        call = VoiceCall(object(), **voice.call_arguments(VoiceCall, NODE_ID))
        call._output = audio
        assert call._output_room() == 8 * len(FRAME)
        for _ in range(50):  # 2 seconds of speech
            call._queue_pcm(b"\x01\x10" * 960, "resp-1")
        player = asyncio.create_task(call._play())
        # Advance in 45 ms steps (simulating slow/jittery event-loop wakeups).
        for _ in range(60):
            clock.now += 0.005  # extra per-tick overhead
            await asyncio.sleep(0.040)
        player.cancel()
        await asyncio.gather(player, return_exceptions=True)

    try:
        loop.run_until_complete(run())
        loop.run_until_complete(loop.shutdown_asyncgens())
    finally:
        loop.close()

    assert speaker.written == 50 * len(FRAME)
    assert speaker.underruns == 0


def test_android_audio_falls_back_when_bridge_lacks_pending_playback(monkeypatch):
    """A bridge wrapper without pendingPlayback() disables room-aware playback instead of failing with AttributeError."""
    from musegadget import voice_call
    from musegadget.voice_call import VoiceCall

    class MinimalBridge:
        def __init__(self):
            self.written = []

        def isActive(self):  # noqa: N802
            return True

        def write(self, pcm):
            self.written.append(pcm)
            return len(pcm)

        def flush(self):
            return 0

    clock = _Clock()
    monkeypatch.setattr(voice_call, "time", clock)
    loop = _VirtualLoop(clock)
    bridge = MinimalBridge()
    audio = voice.AndroidAudio(bridge)
    assert audio.queue_bytes is None

    async def run():
        call = VoiceCall(object(), **voice.call_arguments(VoiceCall, NODE_ID))
        call._output = audio
        assert call._output_room() is None
        for _ in range(3):
            call._queue_pcm(b"\x01\x10" * 960, "resp-1")
        player = asyncio.create_task(call._play())
        await asyncio.sleep(0.20)
        player.cancel()
        await asyncio.gather(player, return_exceptions=True)

    try:
        loop.run_until_complete(run())
        loop.run_until_complete(loop.shutdown_asyncgens())
    finally:
        loop.close()

    assert len(bridge.written) == 3


def test_upstream_play_stops_when_speaker_stalls_at_capacity(monkeypatch):
    """Once a stalled speaker stays full past the stall window, write() refuses over-capacity audio and ends playback."""
    from musegadget import voice_call
    from musegadget.voice_call import VoiceCall

    class StalledSpeaker:
        capacity = 8 * len(FRAME)

        def __init__(self):
            self.pending = 0

        def isActive(self):  # noqa: N802
            return True

        def isSpeaking(self):  # noqa: N802
            return True

        def getStopReason(self):  # noqa: N802
            return None

        def playbackCapacity(self):  # noqa: N802
            return self.capacity

        def pendingPlayback(self):  # noqa: N802
            return self.pending

        def write(self, pcm):
            if self.pending + len(pcm) > self.capacity:
                return -1
            self.pending += len(pcm)
            return self.pending

        def flush(self):
            dropped, self.pending = self.pending, 0
            return dropped

    clock = _Clock()
    monkeypatch.setattr(voice_call, "time", clock)
    loop = _VirtualLoop(clock)
    speaker = StalledSpeaker()
    audio = voice.AndroidAudio(speaker)

    async def run():
        call = VoiceCall(object(), **voice.call_arguments(VoiceCall, NODE_ID))
        call._output = audio
        for _ in range(10):
            call._queue_pcm(b"\x01\x10" * 960, "resp-1")
        await call._play()

    try:
        with pytest.raises(voice.AudioStopped) as exc:
            loop.run_until_complete(run())
        loop.run_until_complete(loop.shutdown_asyncgens())
    finally:
        loop.close()

    assert exc.value.text == voice.CALL_AUDIO_STOPPED
    assert speaker.pending == speaker.capacity
