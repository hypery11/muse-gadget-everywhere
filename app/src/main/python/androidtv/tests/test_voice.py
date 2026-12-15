"""Voice call tests: upstream's VoiceCall and LinkSession are faked; no network, no audio device."""

from __future__ import annotations

import asyncio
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

    def __init__(self, frames=(), active=True, write_result=1920):
        self.frames = list(frames)
        self.active = active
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
