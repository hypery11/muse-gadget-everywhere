"""Video call tests: upstream's VideoCall runs for real against a scripted session and a fake media session; the
Kotlin CallAudio and CallVideo are fakes. No network, no libopus, no audio device."""

from __future__ import annotations

import asyncio
import json
import sys
import threading
import time
from types import SimpleNamespace

import pytest

sys.path.insert(0, "vendor/muse-gadget-sdk/linux/src")
sys.path.insert(0, "app/src/main/python")

from musegadget import video_call  # noqa: E402
from musegadget.rtc.join import ENDPOINT_TYPES  # noqa: E402
from musegadget.video_call import VideoCall  # noqa: E402

from androidtv import voice  # noqa: E402
from test_voice import (FRAME, VMS, Bridge, FakeSession, Listener, NODE_ID, _Clock, _VirtualLoop,  # noqa: E402,F401
                        world)

UNAVAILABLE = "Video calls aren't available on this device"
OK = {"ok": True, "status": 200, "response": {"ok": True, "result": {}}}


class Video:
    """CallVideo as Chaquopy shows it to Python."""

    def __init__(self):
        self.units = []
        self.stopped = False
        self.wants_keyframe = False

    def writeUnit(self, unit):  # noqa: N802
        if self.stopped:
            raise RuntimeError("video stopped")
        self.units.append(bytes(unit))

    def needsKeyframe(self):  # noqa: N802
        return self.wants_keyframe


@pytest.fixture(autouse=True)
def opus(monkeypatch):
    monkeypatch.setattr(voice.natives, "opus_status", lambda: {"ok": True, "error": ""})


def run_video(audio=None, video=None, options="{}", listener=None):
    return json.loads(voice.start_video(audio or Bridge(), video or Video(), listener or Listener(), options))


# ---- AndroidVideo -------------------------------------------------------------------------------------------

def test_android_video_hands_units_to_kotlin_and_turns_its_errors_into_oserror():
    video = Video()
    output = voice.AndroidVideo(video)
    output.write_unit(b"\x00\x00\x00\x01unit")
    assert video.units == [b"\x00\x00\x00\x01unit"]
    video.stopped = True
    with pytest.raises(OSError, match="video stopped"):
        output.write_unit(b"more")
    assert len(video.units) == 1


def test_needs_keyframe_reads_through_to_kotlin():
    video = Video()
    output = voice.AndroidVideo(video)
    assert output.needs_keyframe is False
    video.wants_keyframe = True
    assert output.needs_keyframe is True   # a live read, not a copy
    video.wants_keyframe = False
    assert output.needs_keyframe is False

    def broken():
        raise RuntimeError("closed")

    video.needsKeyframe = broken
    assert output.needs_keyframe is False   # a stopped video asks for nothing


def test_closing_android_video_stops_it_without_touching_kotlin():
    video = Video()
    output = voice.AndroidVideo(video)
    output.close()
    output.close()
    with pytest.raises(OSError):
        output.write_unit(b"x")
    assert video.units == []


def test_a_video_output_error_keeps_the_call():
    # Upstream's own VideoCall._video: a failing output stops the video, not the call.
    video = Video()
    call = VideoCall(SimpleNamespace(), device_id=NODE_ID, video_output=voice.AndroidVideo(video))
    keyframes = []
    call.media = SimpleNamespace(request_keyframe=lambda: keyframes.append(1))

    async def feed():
        call._video(b"one", None)
        assert call.video_stopped is False and video.units == [b"one"]
        video.stopped = True
        call._video(b"two", None)
        assert call.video_stopped is True
        call._video(b"three", None)   # ignored from now on

    asyncio.run(feed())
    assert call.video_frames == 2


# ---- the call over upstream's VideoCall ---------------------------------------------------------------------

class FakeVideoCall:
    def __init__(self, world, session, **kwargs):
        self.session, self.kwargs = session, kwargs
        self.video_frames = 0
        world.calls.append(self)

    async def run(self, source, output, *, realtime_input=False):
        self.source, self.output, self.realtime_input = source, output, realtime_input
        return "remote_end"


def test_video_call_uses_upstream_video_call_with_the_same_session_rules(world, monkeypatch):
    monkeypatch.setattr(voice, "VideoCall", lambda session, **kwargs: FakeVideoCall(world, session, **kwargs))
    listener, bridge, video = Listener(), Bridge(), Video()
    out = run_video(bridge, video, '{"full_duplex": true, "idle_timeout": 20, "overall_timeout": 120}', listener)
    assert out == {"ok": True, "reason": "remote_end"}
    session = world.sessions[0]
    assert session.kwargs["vm_id"] == "vm-second"      # the pairing's preferred VM, as a voice call
    assert session.kwargs["register_device"] is False
    assert session.kwargs["app_id"] == voice.APP_ID
    assert session.kwargs["owner_guard"]()
    (call,) = world.calls
    assert call.session is session
    assert call.kwargs["device_id"] == NODE_ID
    assert call.kwargs["half_duplex"] is False
    assert (call.kwargs["idle_timeout"], call.kwargs["overall_timeout"]) == (20, 120)
    assert isinstance(call.kwargs["video_output"], voice.AndroidVideo)
    assert "on_event" not in call.kwargs                # upstream's VideoCall has none
    assert call.realtime_input is True
    assert call.output.__class__ is voice.AndroidAudio
    assert bridge.closed == 0 and video.units == []     # Kotlin owns both


def test_video_defaults_are_the_voice_defaults(world, monkeypatch):
    monkeypatch.setattr(voice, "VideoCall", lambda session, **kwargs: FakeVideoCall(world, session, **kwargs))
    assert run_video()["ok"]
    kwargs = world.calls[0].kwargs
    assert kwargs["half_duplex"] is True
    assert (kwargs["idle_timeout"], kwargs["overall_timeout"]) == (45, 300)


def test_video_call_reports_ready_when_the_call_first_reads_its_source(world, monkeypatch):
    seen = []

    class Reading(FakeVideoCall):
        async def run(self, source, output, *, realtime_input=False):
            seen.append(list(listener.events))      # nothing before the read
            bridge.frames = [FRAME]
            bridge.queuedCaptureBytes = lambda: 7
            assert hasattr(source, "backlog_bytes")  # upstream paces live capture only with it
            assert source.backlog_bytes == 7
            async for frame in source:
                assert frame == FRAME
                break
            seen.append(list(listener.events))
            return "remote_end"

    monkeypatch.setattr(voice, "VideoCall", lambda session, **kwargs: Reading(world, session, **kwargs))
    listener, bridge = Listener(), Bridge()
    assert run_video(bridge, listener=listener)["ok"]
    assert seen[0] == [{"type": "state", "state": "connecting"}]
    assert seen[1] == [{"type": "state", "state": "connecting"}, {"type": "state", "state": "ready"}]


def test_no_opus_refuses_the_video_call_with_a_clear_error(world, monkeypatch):
    monkeypatch.setattr(voice.natives, "opus_status", lambda: {"ok": False, "error": "OpusUnavailable"})
    touched = []
    monkeypatch.setattr(voice.service, "with_session", lambda fn, timeout: touched.append(1))
    assert voice.video_available() is False
    assert run_video() == {"ok": False, "error": UNAVAILABLE}
    assert touched == [] and world.lookups == [] and world.sessions == []   # nothing was asked of anyone
    assert not voice.active()


def test_video_available_follows_opus(monkeypatch):
    assert voice.video_available() is True
    monkeypatch.setattr(voice.natives, "opus_status", lambda: {"ok": False, "error": "OSError"})
    assert voice.video_available() is False


def test_a_voice_call_blocks_a_video_call(world):
    async def block(call):
        call.ready.set()
        world.entered.set()
        await asyncio.Event().wait()

    world.behaviour = block
    results = {}
    thread = threading.Thread(target=lambda: results.update(
        voice=json.loads(voice.start(Bridge(), Listener(), "{}"))), daemon=True)
    thread.start()
    assert world.entered.wait(2)
    assert run_video() == {"ok": False, "error": voice.IN_PROGRESS}
    assert voice.hang_up()
    thread.join(3)
    assert results["voice"] == {"ok": True, "reason": "hung_up"}


def test_a_video_call_blocks_a_voice_call_and_a_hang_up_ends_it(world, monkeypatch):
    entered = threading.Event()

    class Blocking(FakeVideoCall):
        async def run(self, source, output, *, realtime_input=False):
            entered.set()
            await asyncio.Event().wait()

    monkeypatch.setattr(voice, "VideoCall", lambda session, **kwargs: Blocking(world, session, **kwargs))
    results = {}
    thread = threading.Thread(target=lambda: results.update(video=run_video()), daemon=True)
    thread.start()
    assert entered.wait(2)
    assert voice.active()
    assert json.loads(voice.start(Bridge(), Listener(), "{}")) == {"ok": False, "error": voice.IN_PROGRESS}
    assert voice.hang_up()
    thread.join(3)
    assert results["video"] == {"ok": True, "reason": "hung_up"}


def test_video_options_are_validated_like_a_voice_call(world):
    assert run_video(options='{"bogus": 1}') == {"ok": False, "error": voice.BAD_OPTIONS}
    assert run_video(options="not json") == {"ok": False, "error": voice.BAD_OPTIONS}


def test_a_video_call_that_is_not_connected_says_so(world, monkeypatch):
    def refuse(fn, timeout):
        raise RuntimeError("no service")

    monkeypatch.setattr(voice.service, "with_session", refuse)
    assert run_video() == {"ok": False, "error": voice.NOT_CONNECTED}


# ---- the video event ----------------------------------------------------------------------------------------

def test_video_frames_event_is_rate_limited():
    clock = _Clock()
    loop = _VirtualLoop(clock)
    call = SimpleNamespace(video_frames=0)
    events = []

    class Timed:
        def onEvent(self, text):  # noqa: N802
            events.append((loop.time(), json.loads(text)))

    async def scenario():
        reporter = asyncio.create_task(voice._report_video(call, Timed()))
        start = loop.time()
        for _ in range(105):          # ten frames a second for 10.5 s
            call.video_frames += 1
            await asyncio.sleep(0.1)
        await asyncio.sleep(1.5)      # the last frames are reported
        quiet = len(events)
        await asyncio.sleep(5)        # no new frame: no new event
        assert len(events) == quiet
        reporter.cancel()
        await asyncio.gather(reporter, return_exceptions=True)
        return start

    try:
        start = loop.run_until_complete(scenario())
    finally:
        loop.close()
    assert 9 <= len(events) <= 11
    times = [t for t, _ in events]
    assert all(b - a >= 1.0 - 1e-6 for a, b in zip(times, times[1:]))
    counts = [e["frames"] for _, e in events]
    assert counts == sorted(set(counts))   # only when the number changed
    assert all(e["type"] == "video" for _, e in events)
    assert counts[-1] <= 105


def test_the_video_event_reaches_the_listener_and_its_task_ends_with_the_call(world, monkeypatch):
    monkeypatch.setattr(voice, "VIDEO_EVENT_S", 0.01)

    class Counting(FakeVideoCall):
        async def run(self, source, output, *, realtime_input=False):
            self.video_frames = 3
            deadline = time.monotonic() + 2
            while not any(e["type"] == "video" for e in listener.events) and time.monotonic() < deadline:
                await asyncio.sleep(0.005)
            return "remote_end"

    monkeypatch.setattr(voice, "VideoCall", lambda session, **kwargs: Counting(world, session, **kwargs))
    listener = Listener()
    assert run_video(listener=listener)["ok"]
    assert {"type": "video", "frames": 3} in listener.events


def test_no_task_outlives_a_video_call(world, monkeypatch):
    monkeypatch.setattr(voice, "VIDEO_EVENT_S", 0.01)
    monkeypatch.setattr(voice, "VideoCall", lambda session, **kwargs: FakeVideoCall(world, session, **kwargs))

    async def scenario():
        before = asyncio.all_tasks()
        options = voice._options("{}")
        assert await voice._invoke(voice.AndroidAudio(Bridge()), True, Listener(), options,
                                   video=voice.AndroidVideo(Video())) == "remote_end"
        return asyncio.all_tasks() - before - {asyncio.current_task()}

    assert asyncio.run(scenario()) == set()


# ---- upstream's real VideoCall under a hang-up --------------------------------------------------------------

class Gate:
    """Where the scripted call waits, and what the test learned about it."""

    def __init__(self, stage):
        self.stage = stage
        self.reached = threading.Event()
        self.release = None          # asyncio.Event, made on the call's loop
        self.end_calls = 0
        self.session_finished = threading.Event()
        self.media_closed = 0
        self.capture_reads = threading.Event()
        self.lost = None
        self.call = self.media = self.loop = None


class ScriptedMedia:
    gate = None

    def __init__(self, offer, answer, host, port, on_audio, on_video):
        self.stats = SimpleNamespace(transport="udp", started=time.monotonic(), bytes_in=0)
        self.lost = asyncio.Event()
        self.on_video = on_video
        gate = ScriptedMedia.gate
        gate.lost, gate.media, gate.loop = self.lost, self, asyncio.get_running_loop()
        self.sent = 0

    @property
    def last_media(self):
        return time.monotonic()

    async def connect(self, timeout=10):
        gate = ScriptedMedia.gate
        if gate.stage == "connect":
            await block(gate)
        if gate.stage == "swallowed":
            # The hang-up lands as the last await of the call's start finishes: Python 3.11's wait_for returns the
            # finished result and the cancel is gone.
            assert voice.hang_up()

    def send_audio(self, frame):
        self.sent += 1

    def request_keyframe(self):
        pass

    async def close(self):
        ScriptedMedia.gate.media_closed += 1


async def block(gate):
    gate.release = gate.release or asyncio.Event()
    gate.reached.set()
    await gate.release.wait()


class ScriptedSession(FakeSession):
    gate = None

    async def run(self, stop):
        try:
            await stop.wait()
        finally:
            self.gate.session_finished.set()

    def owned(self):
        return True

    async def request(self, method, path, body=None, headers=None, timeout=None):
        gate = self.gate
        if path == "/voice/calls/media-endpoint":
            if gate.stage == "endpoint":
                await block(gate)
            return {"ok": True, "status": 200, "response": {"ok": True, "result": {
                "host": "edge.example", "port": 4000, "vip_type": next(iter(ENDPOINT_TYPES))}}}
        if path == "/voice/calls/join":
            if gate.stage == "join":
                await block(gate)
            return {"ok": True, "status": 200, "response": {"ok": True, "result": {"payload_b64": "AAAA"}}}
        assert path == "/voice/end-call"
        gate.end_calls += 1
        if gate.stage == "cleanup":
            await block(gate)
        return {"ok": True, "status": 200, "response": {"ok": True, "result": {"ok": True}}}


class WatchedBridge(Bridge):
    def __init__(self, gate):
        super().__init__()
        self.gate = gate

    def readFrame(self):  # noqa: N802
        self.gate.capture_reads.set()
        return super().readFrame()

    def queuedCaptureBytes(self):  # noqa: N802
        return 0


@pytest.fixture
def scripted(world, monkeypatch):
    """Upstream's real VideoCall on a scripted session; only the media socket and libopus are replaced."""
    monkeypatch.setattr(video_call, "ensure_opus", lambda: None)
    monkeypatch.setattr(video_call, "build_join", lambda **kwargs: SimpleNamespace(payload=b"offer"))
    monkeypatch.setattr(video_call, "parse_join_response", lambda payload: object())
    monkeypatch.setattr(video_call, "MediaSession", ScriptedMedia)

    def make(stage):
        gate = Gate(stage)

        def real_call(session, **kwargs):
            gate.call = VideoCall(session, **kwargs)
            return gate.call

        monkeypatch.setattr(voice, "VideoCall", real_call)
        ScriptedMedia.gate = ScriptedSession.gate = gate
        monkeypatch.setattr(voice, "LinkSession", lambda **kwargs: ScriptedSession(world, **kwargs))
        return gate

    yield make
    ScriptedMedia.gate = ScriptedSession.gate = None


STAGES = ["endpoint", "join", "connect", "swallowed", "running", "cleanup"]


@pytest.mark.parametrize("stage", STAGES)
def test_a_hang_up_at_any_moment_ends_a_real_video_call_as_hung_up(scripted, stage):
    gate = scripted(stage)
    bridge, video = WatchedBridge(gate), Video()
    result = {}
    thread = threading.Thread(target=lambda: result.update(out=run_video(bridge, video)), daemon=True)
    thread.start()
    if stage == "swallowed":
        pass   # the scripted media hangs up by itself
    elif stage == "running":
        assert gate.capture_reads.wait(3)
        assert voice.hang_up()
    elif stage == "cleanup":
        assert gate.capture_reads.wait(3)
        gate.lost.set()                  # the media is lost: the call ends and cleans up
        assert gate.reached.wait(3)      # ... and waits for Muse to acknowledge the end-call
        assert voice.hang_up()
        loop_release(gate)
    else:
        assert gate.reached.wait(3)
        assert voice.hang_up()
    thread.join(5)
    if thread.is_alive():
        voice.hang_up()
        loop_release(gate)
        pytest.fail(f"the call outlived a hang-up at {stage}")
    assert result["out"] == {"ok": True, "reason": "hung_up"}
    assert gate.session_finished.is_set()
    assert not voice.active()
    assert bridge.closed == 0
    # Once the JOIN was sent the VM may have admitted the call, so the end-call goes out.
    assert gate.end_calls == (0 if stage == "endpoint" else 1)


def loop_release(gate):
    if gate.release is not None:
        gate.release._loop.call_soon_threadsafe(gate.release.set)


def test_a_lost_speaker_ends_a_real_video_call_through_its_source(scripted):
    gate = scripted("running")
    bridge = WatchedBridge(gate)
    result = {}
    thread = threading.Thread(target=lambda: result.update(out=run_video(bridge)), daemon=True)
    thread.start()
    assert gate.capture_reads.wait(3)
    bridge.active = False   # upstream's _play only logs an OSError: the source is what ends the call
    thread.join(5)
    assert not thread.is_alive()
    assert result["out"] == {"ok": False, "error": voice.MIC_STOPPED}
    assert gate.end_calls == 1


def test_a_failing_video_output_does_not_end_a_real_video_call(scripted):
    gate = scripted("running")
    video = Video()
    video.stopped = True   # Kotlin's video is gone when Muse's first access unit arrives
    bridge = WatchedBridge(gate)
    result = {}
    thread = threading.Thread(target=lambda: result.update(out=run_video(bridge, video)), daemon=True)
    thread.start()
    assert gate.capture_reads.wait(3)
    gate.loop.call_soon_threadsafe(gate.media.on_video, b"\x00\x00\x00\x01unit", None)
    deadline = time.monotonic() + 3
    while not gate.call.video_stopped and time.monotonic() < deadline:
        time.sleep(0.005)
    assert gate.call.video_stopped is True
    assert thread.is_alive()   # the call goes on
    assert voice.hang_up()
    thread.join(5)
    assert result["out"] == {"ok": True, "reason": "hung_up"}
