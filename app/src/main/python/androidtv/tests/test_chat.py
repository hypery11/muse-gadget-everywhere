"""Chat tests: a fake local socket server and a fake session; no network."""

from __future__ import annotations

import ast
import json
import os
import pathlib
import re
import socket
import sys
import threading
import time

import pytest

sys.path.insert(0, "vendor/muse-gadget-sdk/linux/src")
sys.path.insert(0, "app/src/main/python")

from musegadget.link_client import MAX_IMAGE_BYTES  # noqa: E402

from androidtv import chat, service, voice  # noqa: E402


@pytest.fixture
def short_cwd(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)  # AF_UNIX paths are short on macOS
    monkeypatch.setenv("MUSEGADGET_SOCKET", "s.sock")
    return tmp_path


def fake_server(reply: dict, seen: list):
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind("s.sock")
    srv.listen(1)

    def run():
        conn, _ = srv.accept()
        buf = b""
        while not buf.endswith(b"\n"):
            buf += conn.recv(65536)
        seen.append(json.loads(buf))
        conn.sendall(json.dumps(reply).encode() + b"\n")
        conn.close()
        srv.close()

    t = threading.Thread(target=run, daemon=True)
    t.start()
    return t


def test_send_relays_the_reply_from_muse(short_cwd):
    seen: list = []
    t = fake_server({"ok": True, "reply": "hello back"}, seen)
    image = chat.image_payload(b"\x89PNG", "image/png", "a.png")
    out = chat.send("hi", image=image, session_id="side-1", wait_s=30)
    t.join(5)
    assert out == {"ok": True, "reply": "hello back"}
    assert seen == [{"message": "hi", "image": image, "session_id": "side-1", "wait": 30}]
    assert json.loads(chat.send_json("x"))["ok"] is False  # server is gone now


def test_send_keeps_a_missing_answer_as_none(short_cwd):
    # Kotlin's ChatClient.replyText relies on this: None (JSON null) means no answer came.
    reply = {"ok": True, "reply": None, "detail": "no answer within 120 seconds"}
    t = fake_server(reply, [])
    assert json.loads(chat.send_json("hi")) == reply
    t.join(5)


def test_send_without_a_registered_session_fails_fast(short_cwd):
    started = time.monotonic()
    out = chat.send("hi")
    assert time.monotonic() - started < 15
    assert out == {"ok": False, "error": "Not connected to Muse"}


def test_send_maps_the_services_not_connected_error(short_cwd):
    t = fake_server({"ok": False, "error": "not connected to the Muse"}, [])
    assert chat.send("hi") == {"ok": False, "error": "Not connected to Muse"}
    t.join(5)


def test_zero_wait_sends_without_waiting(short_cwd, monkeypatch):
    # Upstream refuses "wait" below 1 second; without "wait" it sends and answers at once.
    seen: list = []
    t = fake_server({"ok": True}, seen)
    assert chat.send("hi", wait_s=0) == {"ok": True}
    t.join(5)
    assert seen == [{"message": "hi"}]
    timeouts = []
    monkeypatch.setattr(chat, "_socket_request", lambda request, timeout: timeouts.append((request.get("wait"), timeout)) or {})
    chat.send("hi", wait_s=0)
    chat.send("hi", wait_s=-3)
    chat.send("hi", wait_s=30)
    assert timeouts == [(None, 15), (None, 15), (30, 45)]


def test_an_empty_reply_means_not_connected(short_cwd):
    # The service stopped mid-send: the socket closes without a line.
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind("s.sock")
    srv.listen(1)

    def run():
        conn, _ = srv.accept()
        buf = b""
        while not buf.endswith(b"\n"):
            buf += conn.recv(65536)
        conn.close()
        srv.close()

    t = threading.Thread(target=run, daemon=True)
    t.start()
    assert chat.send("hi", wait_s=5) == {"ok": False, "error": "Not connected to Muse"}
    t.join(5)


def test_image_payload_rejects_large_and_unknown_types():
    with pytest.raises(ValueError):
        chat.image_payload(b"x" * (MAX_IMAGE_BYTES + 1), "image/png", "a.png")
    with pytest.raises(ValueError):
        chat.image_payload(b"x", "image/heic", "a.heic")
    assert chat.image_payload(b"x", "image/webp", "a.webp")["mime_type"] == "image/webp"


class FakeSession:
    def __init__(self, reply):
        self.reply = reply
        self.calls = []

    @staticmethod
    def _http_headers(headers=()):
        return list(headers)

    async def request(self, method, path, body=b"", **kw):
        self.calls.append((method, path, body, kw))
        return self.reply


def patch_session(monkeypatch, session):
    import asyncio

    monkeypatch.setattr(service, "with_session",
                        lambda fn, timeout: asyncio.run(fn(session)))


def test_history_maps_a_403_to_unavailable(monkeypatch):
    patch_session(monkeypatch, FakeSession({"ok": False, "status": 403, "response": None}))
    assert chat.history() == {"ok": False, "status": 403,
                              "error": "History isn't available to this device"}


def test_history_parses_known_rows_and_skips_the_rest(monkeypatch):
    rows = {"messages": [
        {"role": "user", "text": "hi"},
        {"event": "message.assistant", "payload": {"display_text": "hello"}},
        {"role": "tool", "text": "x"}, 5, {"role": "user"},
    ]}
    s = FakeSession({"ok": True, "status": 200, "response": rows})
    patch_session(monkeypatch, s)
    assert chat.history(5) == {"ok": True, "messages": [
        {"role": "user", "text": "hi"}, {"role": "assistant", "text": "hello"}]}
    assert s.calls[0][:2] == ("GET", "/chat/history?limit=5")


def test_history_when_not_connected(monkeypatch):
    def boom(fn, timeout):
        raise ConnectionError("Not connected to Muse")
    monkeypatch.setattr(service, "with_session", boom)
    out = chat.history()
    assert out["ok"] is False and out["error"] == "Not connected to Muse"


def test_upload_sanitizes_the_name(monkeypatch):
    s = FakeSession({"ok": True, "status": 200, "response": {}})
    patch_session(monkeypatch, s)
    out = chat.upload("../../x.txt", b"data", "text/plain")
    method, path, body, _ = s.calls[0]
    assert (method, path) == ("POST", "/fs/upload")
    assert b"gadget-data/x.txt" in body and b"../" not in body
    assert b'name="overwrite"\r\n\r\nfalse' in body
    assert b'name="create_parent"\r\n\r\ntrue' in body
    assert out == {"ok": True, "path": "gadget-data/x.txt"}


def test_upload_overwrites_only_when_asked(monkeypatch):
    s = FakeSession({"ok": True, "status": 200, "response": {}})
    patch_session(monkeypatch, s)
    assert json.loads(chat.upload_json("a.txt", b"data", "text/plain")) == {"ok": True, "path": "gadget-data/a.txt"}
    assert json.loads(chat.upload_json("a.txt", b"data", "text/plain", True))["ok"] is True
    first, second = s.calls[0][2], s.calls[1][2]
    assert b'name="overwrite"\r\n\r\nfalse\r\n' in first and b'name="overwrite"\r\n\r\ntrue' not in first
    assert b'name="overwrite"\r\n\r\ntrue\r\n' in second and b'name="overwrite"\r\n\r\nfalse' not in second


def test_upload_reports_an_existing_file(monkeypatch):
    for reply in ({"ok": False, "status": 409, "response": {"error": "conflict"}},
                  {"ok": False, "status": 400, "response": {"error": "file exists and overwrite is false"}}):
        patch_session(monkeypatch, FakeSession(reply))
        out = chat.upload("a.txt", b"data", "text/plain")
        assert out["ok"] is False and out["error"] == "A file with this name is already in Muse's files"
    # Replacing is allowed to succeed, and other refusals keep their own text.
    patch_session(monkeypatch, FakeSession({"ok": False, "status": 500, "response": None}))
    assert "HTTP 500" in chat.upload("a.txt", b"data", "text/plain")["error"]
    patch_session(monkeypatch, FakeSession({"ok": False, "status": 409, "response": None}))
    assert "already in Muse's files" not in chat.upload("a.txt", b"data", "text/plain", True)["error"]


def test_an_unrelated_refusal_that_says_exists_is_not_a_name_clash(monkeypatch):
    for body in ({"error": "path exists outside the allowed folders"}, "the parent exists but is read-only"):
        patch_session(monkeypatch, FakeSession({"ok": False, "status": 403, "response": body}))
        out = chat.upload("a.txt", b"data", "text/plain")
        assert out == {"ok": False, "status": 403, "error": "The Muse refused the upload (HTTP 403)"}


def test_upload_name_clash_matches_only_the_phrase(monkeypatch):
    # "profile exists" contains the letters "file exists" but is not the phrase.
    for body in ({"error": "profile exists"}, "the profile exists already"):
        patch_session(monkeypatch, FakeSession({"ok": False, "status": 400, "response": body}))
        out = chat.upload("a.txt", b"data", "text/plain")
        assert out == {"ok": False, "status": 400, "error": "The Muse refused the upload (HTTP 400)"}
    for body in ({"error": "File exists"}, "error: file exists and overwrite is false"):
        patch_session(monkeypatch, FakeSession({"ok": False, "status": 400, "response": body}))
        assert chat.upload("a.txt", b"data", "text/plain")["error"] == "A file with this name is already in Muse's files"
    patch_session(monkeypatch, FakeSession({"ok": False, "status": 409, "response": "anything"}))
    assert chat.upload("a.txt", b"data", "text/plain")["error"] == "A file with this name is already in Muse's files"


def test_upload_strips_crlf_from_mime(monkeypatch):
    s = FakeSession({"ok": True, "status": 200, "response": {}})
    patch_session(monkeypatch, s)
    chat.upload("a.txt", b"data", "text/plain\r\nX-Evil: 1")
    body = s.calls[0][2]
    assert b"X-Evil" not in body and b"Content-Type: text/plainX-Evil" not in body
    assert b"Content-Type: application/octet-stream\r\n" in body  # not a valid type/subtype after stripping
    chat.upload("a.txt", b"data", "image/png\r\n")
    assert b"Content-Type: image/png\r\n" in s.calls[1][2]
    chat.upload("a.txt", b"data", "not a type")
    assert b"Content-Type: application/octet-stream\r\n" in s.calls[2][2]


def test_upload_refuses_over_8_mib():
    assert chat.upload("a", b"x" * (8 * 1024 * 1024 + 1), "text/plain")["ok"] is False


def test_history_parses_the_documented_upstream_reply(monkeypatch):
    reply = {"ok": True, "result": {"chat_events": [
        {"role": "user", "display_text": "hello", "event_name": "message.user", "message_id": "m1"},
        {"role": "system", "display_text": "dropped", "event_name": "message.system", "message_id": "m2"},
        {"role": "assistant", "event_name": "message.assistant", "message_id": "m3"},
        {"role": "assistant", "display_text": "hi there", "text": "raw",
         "event_name": "message.assistant", "message_id": "m4"},
        {"role": "tool", "display_text": "dropped too", "event_name": "tool.call", "message_id": "m5"},
    ]}}
    patch_session(monkeypatch, FakeSession({"ok": True, "status": 200, "response": reply}))
    assert chat.history() == {"ok": True, "messages": [
        {"role": "user", "text": "hello", "id": "m1"}, {"role": "assistant", "text": "hi there", "id": "m4"}]}


def test_history_id_is_carried_only_when_it_is_a_non_empty_string(monkeypatch):
    reply = {"messages": [
        {"role": "user", "text": "a", "message_id": ""},
        {"role": "user", "text": "b", "message_id": 7},
        {"role": "user", "text": "c", "message_id": None},
        {"role": "user", "text": "d", "message_id": "m9"},
        {"role": "assistant", "payload": {"display_text": "e", "message_id": "m10"}},
    ]}
    patch_session(monkeypatch, FakeSession({"ok": True, "status": 200, "response": reply}))
    assert chat.history() == {"ok": True, "messages": [
        {"role": "user", "text": "a"}, {"role": "user", "text": "b"}, {"role": "user", "text": "c"},
        {"role": "user", "text": "d", "id": "m9"}, {"role": "assistant", "text": "e", "id": "m10"}]}


class MovedSession(FakeSession):
    """A Muse whose old routes answer [old]; what it has moved to answers [new]."""

    def __init__(self, old, new):
        super().__init__(None)
        self.old, self.new = old, new

    async def request(self, method, path, body=b"", **kw):
        self.calls.append((method, path, body, kw))
        return self.new if path.startswith("/api/gadget/") else self.old


GONE = {"ok": False, "status": 404, "response": None}


@pytest.mark.parametrize("status", [404, 410])
def test_history_goes_to_the_gadget_api_once_the_old_route_is_gone(monkeypatch, status):
    rows = {"messages": [{"role": "user", "text": "hi"}]}
    s = MovedSession({"ok": False, "status": status, "response": None}, {"ok": True, "status": 200, "response": rows})
    patch_session(monkeypatch, s)
    assert chat.history(200) == {"ok": True, "messages": [{"role": "user", "text": "hi"}]}
    assert [c[:2] for c in s.calls] == [("GET", "/chat/history?limit=200"),
                                        ("GET", "/api/gadget/chat/history?limit=50")]   # its pages hold 50
    assert "service" not in s.calls[0][3] and s.calls[1][3]["service"] == "gadget"


def test_history_stays_on_a_route_that_answers(monkeypatch):
    s = MovedSession({"ok": False, "status": 403, "response": None}, {"ok": True, "status": 200, "response": []})
    patch_session(monkeypatch, s)
    assert chat.history()["status"] == 403
    assert len(s.calls) == 1


def test_history_reports_the_first_refusal_when_neither_route_is_there(monkeypatch):
    s = MovedSession(GONE, {"ok": False, "status": 403, "response": None})
    patch_session(monkeypatch, s)
    assert chat.history() == {"ok": False, "status": 404, "error": "History isn't available to this device"}


@pytest.mark.parametrize("overwrite", [False, True])
def test_upload_goes_to_the_gadget_api_once_the_old_route_is_gone(monkeypatch, overwrite):
    s = MovedSession(GONE, {"ok": True, "status": 200, "response": {}})
    patch_session(monkeypatch, s)
    assert chat.upload("a b.txt", b"data", "text/plain", overwrite) == {"ok": True, "path": "gadget-data/a_b.txt"}
    method, path, body, kw = s.calls[1]
    assert (method, body, kw["service"]) == ("PUT", b"data", "gadget")   # the bytes themselves, no form
    assert path == ("/api/gadget/files?path=gadget-data%2Fa_b.txt&create_parent=true"
                    + ("&overwrite=true" if overwrite else ""))


def test_upload_over_the_gadget_api_still_tells_an_existing_file(monkeypatch):
    patch_session(monkeypatch, MovedSession(GONE, {"ok": False, "status": 409, "response": None}))
    assert chat.upload("a.txt", b"data", "text/plain")["error"] == chat.EXISTS


def _captured_row(role, text, seq, content=None, ready=True):
    """One chat_events row in the shape a real Muse returned (key names and types; values are made up)."""
    context = {"chat_id": "chat-1", "chat_kind": "main", "delivery_channel": "app", "device_id": "dev-1",
               "event_kind": "message", "originating_channel": "app", "require_mention": False}
    return {
        "agent_id": None, "chat_context": context, "display_text": text, "display_text_ready": ready,
        "display_text_updated_at_ms": 1000 + seq, "event_name": f"message.{role}", "message_id": f"m{seq}",
        "occurred_at_ms": 1000 + seq, "parent_agent_id": "agent-1", "parent_message_id": None,
        "payload": {
            "chat_context": context, "chat_event_seq": seq,
            "content": text if content is None else content, "display_text": text,
            "display_text_ready": ready, "display_text_updated_at_ms": 1000 + seq, "is_thread": False,
            "message_id": f"m{seq}",
            "metadata": {"can_broadcast_share": False, "context_seq": seq, "message_kind": "text",
                         "root_message_execution_id": "x-1", "started_at_ms": 1000 + seq},
            "parent_agent_id": "agent-1", "reply_to_message_id": "", "role": role, "seq": seq,
            "session_id": "s-1", "source": "app", "status": "done", "transcript_surface": "chat",
            "visibility": "visible"},
        "reaction_emoji": None, "reply_to_message_id": "", "resources": [], "role": role, "seq": seq,
        "transcript_surface": "chat", "visibility": "visible",
    }


def test_history_parses_the_shape_a_real_muse_returned(monkeypatch):
    # Captured from a real Muse through a paired Chromecast: oldest first, every row nests a payload.
    reply = {"ok": True, "result": {"channel": "main", "has_more": True, "transcript_revision": 7,
                                    "chat_events": [
                                        _captured_row("user", "first question", 1),
                                        _captured_row("assistant", "", 2, content="raw answer", ready=False),
                                        _captured_row("assistant", "shown answer", 3, content="raw"),
                                    ]}}
    patch_session(monkeypatch, FakeSession({"ok": True, "status": 200, "response": reply}))
    assert chat.history() == {"ok": True, "messages": [
        {"role": "user", "text": "first question", "id": "m1"},
        {"role": "assistant", "text": "raw answer", "id": "m2"},
        {"role": "assistant", "text": "shown answer", "id": "m3"}]}


# --- voice notes ---

def wav_bytes(n=100):
    return b"RIFF" + (n).to_bytes(4, "little") + b"WAVE" + b"\0" * n


class VoiceSession:
    """A session whose send_voice is upstream's own, with the network stubbed."""
    class _Device:
        node_id = "node-1"
    _device = _Device()

    def __init__(self):
        self.bodies = []

    async def _post_chat(self, *args, **kwargs):
        self.bodies.append(next(a for a in args if isinstance(a, dict)))
        return {"ok": True, "status": 200}

    def __getattr__(self, name):
        """Upstream splits its sending into private steps, and renames them: all but the posting itself is the SDK's."""
        from musegadget.link_client import LinkSession
        if name.startswith("_post") and name != "_post_with_items":
            return self._post_chat
        return getattr(LinkSession, name).__get__(self)


class VoiceService:
    def __init__(self, session, reply, gate=None):
        self.session, self.reply, self.gate, self.waited = session, reply, gate, []

    def _routable(self):
        return self.session

    async def _send_and_wait(self, session, send, session_id, wait_s):
        self.waited.append((session_id, wait_s))
        if self.gate is not None:
            await self.gate()
        sent = await send()
        return {**sent, "reply": self.reply}


def patch_service(monkeypatch, svc):
    import asyncio
    monkeypatch.setattr(service, "with_service",
                        lambda fn, timeout: asyncio.run(fn(svc, svc.session)))


def test_send_voice_relays_the_reply(monkeypatch):
    session = VoiceSession()
    svc = VoiceService(session, "I heard you")
    patch_service(monkeypatch, svc)
    wav = wav_bytes()
    out = chat.send_voice(wav, 30)
    assert out["ok"] is True and out["reply"] == "I heard you"
    item = session.bodies[0]["items"][-1]
    assert item["type"] == "file" and item["mime_type"] == "audio/wav"
    import base64
    assert base64.b64decode(item["data_base64"]) == wav
    assert svc.waited == [(None, 30.0)]
    assert json.loads(chat.send_voice_json(wav, 30))["reply"] == "I heard you"


def test_send_voice_does_not_send_when_the_pairing_changed(monkeypatch):
    session = VoiceSession()
    svc = VoiceService(session, "x")
    svc._routable = lambda: None
    patch_service(monkeypatch, svc)
    assert chat.send_voice(wav_bytes(), 5) == {"ok": False, "error": "Not connected to Muse"}
    assert session.bodies == []


def test_send_voice_rejects_non_wav_and_oversize():
    from musegadget.link_client import MAX_VOICE_BYTES
    for bad in (b"", b"not a wav at all", b"RIFF\0\0\0\0AVI " + b"\0" * 8,
                wav_bytes(MAX_VOICE_BYTES)):
        with pytest.raises(ValueError):
            chat.send_voice(bad)
    assert json.loads(chat.send_voice_json(b"nope", 5))["ok"] is False


def test_send_voice_without_a_session_fails_fast():
    started = time.monotonic()
    assert chat.send_voice(wav_bytes(), 120) == {"ok": False, "error": "Not connected to Muse"}
    assert time.monotonic() - started < 15


def test_send_voice_counts_as_in_flight(monkeypatch):
    seen = []

    def fake(fn, timeout):
        seen.append(chat.in_flight())
        return {"ok": True, "reply": "r"}
    monkeypatch.setattr(service, "with_service", fake)
    assert chat.in_flight() == 0
    chat.send_voice(wav_bytes(), 5)
    assert seen == [1] and chat.in_flight() == 0

    def boom(fn, timeout):
        raise TimeoutError("x")
    monkeypatch.setattr(service, "with_service", boom)
    assert chat.send_voice(wav_bytes(), 5)["ok"] is False and chat.in_flight() == 0


def test_every_shown_error_is_known_to_the_app():
    """The screens translate these sentences by their exact English text (ErrorText in ChatClient.kt)."""
    app = pathlib.Path(__file__).resolve().parents[3]
    kotlin = (app / "java/ai/muse/gadgeteverywhere/ChatClient.kt").read_text()
    known = set(re.findall(r'^\s*"(.+)" to R\.string\.\w+,', kotlin, re.M))
    patterns = re.findall(r'Regex\("""(.+?)"""\) to R\.string\.\w+,', kotlin)
    sentences: set[str] = set()
    for name in ("chat.py", "voice.py", "wake.py", "service.py"):
        tree = ast.parse((app / "python/androidtv" / name).read_text())
        constants = {t.id: node.value.value for node in tree.body
                     if isinstance(node, ast.Assign) and isinstance(node.value, ast.Constant)
                     for t in node.targets if isinstance(t, ast.Name)}

        def text(node):
            if isinstance(node, ast.Constant) and isinstance(node.value, str):
                return node.value
            return constants.get(node.id) if isinstance(node, ast.Name) else None

        found = []
        for node in ast.walk(tree):
            if isinstance(node, ast.Dict):
                found += [v for k, v in zip(node.keys, node.values) if isinstance(k, ast.Constant) and k.value == "error"]
            elif isinstance(node, ast.Call) and getattr(node.func, "id", "") in ("_failed", "ConnectionError", "TimeoutError"):
                found += node.args[:1]
        sentences.update(filter(None, map(text, found)))
        # Reach the screens through error_text or an exception's text rather than one of the calls above.
        sentences.update(v for k, v in constants.items() if k in (
            "NOT_CONNECTED", "IN_PROGRESS", "NO_VM", "NO_PICKUP", "MIC_STOPPED", "CALL_AUDIO_STOPPED", "BAD_OPTIONS",
            "NO_VIDEO", "NO_CALL_AUDIO", "HISTORY_UNAVAILABLE", "EXISTS"))
    assert len(sentences) >= 15, sentences
    # Never on a screen: send_voice answers NOT_CONNECTED for the first; the second is the call session's answer to Muse.
    sentences -= {"the pairing changed before the message went; it was not sent", "unsupported command"}
    assert sentences - known == set()
    for formatted in (voice.REFUSED.format(403), voice.REFUSED.format(404), "The Muse refused the upload (HTTP 500)"):
        assert any(re.fullmatch(p, formatted) for p in patterns), formatted

