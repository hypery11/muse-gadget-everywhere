"""Calls that Muse refuses with an HTTP status: upstream's real VoiceCall on a session that answers like such a Muse."""

from __future__ import annotations

import inspect
import json
from types import SimpleNamespace

import pytest

from test_voice import NODE_ID, Bridge, FakeSession, Listener, world  # noqa: F401 - world is a fixture
from test_wake import rig  # noqa: F401 - a fixture

from musegadget import video_call
from musegadget.streaming import HTTPStatusError
from musegadget.voice_call import VoiceCall

from androidtv import voice, wake

REFUSED = "Muse refused the call (HTTP {}). Calls may not be turned on for your account yet."


class RefusingStream:
    """The call's request as upstream's StreamingRequest shows it once the answer is an error status."""

    def __init__(self, status):
        self.status = status

    async def send_body(self, data, check=None):
        pass

    async def wait_response(self):
        raise HTTPStatusError(self.status, b"private server text")

    async def half_close(self):
        pass

    async def aclose(self):
        pass

    def __aiter__(self):
        return self

    async def __anext__(self):
        raise StopAsyncIteration


class RefusingSession(FakeSession):
    """Refuses the call, and then its end-call too: to this Muse there was never a call."""

    status = 404

    async def stream_request(self, method, path, **kwargs):
        return RefusingStream(self.status)

    async def request(self, method, path, body=b"", **kwargs):
        self.world.paths.append(path)
        return {"ok": False, "status": self.status, "response": None}

    def owned(self):
        return True


@pytest.fixture
def refusing(world, monkeypatch):  # noqa: F811
    def make(status):
        world.paths = []
        session = type("Session", (RefusingSession,), {"status": status})
        monkeypatch.setattr(voice, "LinkSession", lambda **kwargs: session(world, **kwargs))
        monkeypatch.setattr(voice, "VoiceCall", VoiceCall)
        return world
    return make


@pytest.mark.parametrize("status", [403, 404])
def test_a_refused_call_says_so_and_not_that_its_end_was_not_confirmed(refusing, status, caplog):
    made = refusing(status)
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert out == {"ok": False, "error": REFUSED.format(status), "code": "calls_refused"}
    assert any("end" in path for path in made.paths)   # upstream did try to end it, and was refused again
    assert "private server text" not in caplog.text


def test_another_status_stays_a_failure_without_the_hint(refusing):
    refusing(500)
    out = json.loads(voice.start(Bridge(), Listener(), "{}"))
    assert out["ok"] is False and out["error"].startswith("The call failed (")
    assert "code" not in out


def test_a_refused_video_call_says_the_same(refusing, monkeypatch):
    refusing(404)
    monkeypatch.setattr(voice.natives, "opus_status", lambda: {"ok": True, "error": ""})
    monkeypatch.setattr(video_call, "ensure_opus", lambda: None)
    monkeypatch.setattr(video_call, "build_join", lambda **kwargs: SimpleNamespace(payload=b"offer"))
    monkeypatch.setattr(voice, "VideoCall", video_call.VideoCall)
    video = SimpleNamespace(writeUnit=lambda unit: None, needsKeyframe=lambda: False)
    out = json.loads(voice.start_video(Bridge(), video, Listener(), "{}"))
    assert out == {"ok": False, "error": REFUSED.format(404), "code": "calls_refused"}


def test_hey_muse_says_so_and_goes_on_listening(rig, monkeypatch):  # noqa: F811
    rig.world.paths = []
    monkeypatch.setattr(voice, "LinkSession", lambda **kwargs: RefusingSession(rig.world, **kwargs))
    monkeypatch.setattr(voice, "VoiceCall", VoiceCall)
    rig.start().wait_for(rig.saw("listening"))
    rig.trigger()
    rig.wait_for(rig.saw("listening", 2), timeout=6)
    assert {"type": "call_failed", "error": REFUSED.format(404), "code": "calls_refused"} in rig.listener.events
    assert wake.listening() is True
    assert rig.stop_and_join() == {"ok": True, "reason": "stopped"}


def test_the_call_gets_only_the_arguments_this_sdk_takes(world, monkeypatch):  # noqa: F811
    """Upstream takes device_id and thread_id away (PR 879); a stand-in that takes anything would hide that."""
    seen = []

    class Newer:
        def __init__(self, session, *, half_duplex=True, mic_threshold=0, idle_timeout=45, overall_timeout=300,
                     on_event=None):
            seen.append("newer")
            raise ConnectionError("made")

    class Older(Newer):
        def __init__(self, session, *, device_id, thread_id=None, **rest):
            seen.append((device_id, thread_id))
            raise ConnectionError("made")

    for call in (Newer, Older):
        monkeypatch.setattr(voice, "VoiceCall", call)
        out = json.loads(voice.start(Bridge(), Listener(), "{}"))
        assert out["error"] == "The call failed (ConnectionError)"
    assert seen == ["newer", (NODE_ID, None)]


def test_the_real_call_takes_what_is_passed_to_it():
    """Binds our arguments to the SDK's own signature, so that a removed one fails here and not on a device."""
    arguments = voice.call_arguments(VoiceCall, NODE_ID, half_duplex=True, mic_threshold=0, idle_timeout=45,
                                     overall_timeout=300, on_event=None, speech_timeout=5.0, speech_after_bytes=0)
    inspect.signature(VoiceCall).bind(object(), **arguments)
