"""Live chat tests: the port against upstream, and the subscription against a fake local socket."""

from __future__ import annotations

import json
import socket
import sys
import threading
import time

import pytest

sys.path.insert(0, "vendor/muse-gadget-sdk/linux/src")
sys.path.insert(0, "app/src/main/python")

from androidtv import live_chat  # noqa: E402


@pytest.fixture
def short_cwd(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)  # AF_UNIX paths are short on macOS
    monkeypatch.setenv("MUSEGADGET_SOCKET", "s.sock")
    return tmp_path


def ev(name, seq=None, session=None, **payload):
    if session:
        payload["session_id"] = session
    event = {"type": "event", "event": name, "payload": payload}
    if seq is not None:
        event["seq"] = seq
    return event


EVENTS = [
    ev("message.user", 1, message_id="u1", display_text="hello"),
    ev("message.user", 1, message_id="u2", display_text="duplicate seq"),
    ev("message.user", 2, session="other", message_id="u3", display_text="other session"),
    ev("message.user", 3, message_id="u4", display_text="not ready", display_text_ready=False),
    ev("message.user", 4, message_id="u1", display_text="same id again"),
    ev("message.user", 5, message_id="u5", content="from content\x07"),
    ev("message.user", 6, message_id="u6", display_text="x" * 10, role="assistant"),
    ev("delta.message_start", 1, message_id="a1"),
    ev("delta.text_append", 2, message_id="a1", text="Hel"),
    ev("delta.text_append", 2, message_id="a1", text="skipped, same seq"),
    ev("delta.text_append", 3, message_id="a1", text="lo"),
    ev("delta.text_append", 4, message_id="a2", text="other message"),
    ev("delta.message_done", 5, message_id="a1", display_text="Hello there"),
    ev("delta.message_done", 6, message_id="a1", display_text="Hello there"),
    ev("message.assistant", 1, message_id="a1", display_text="Hello there, updated"),
    ev("message.assistant", 2, message_id="a3", display_text="late", display_text_ready=False),
    ev("message.assistant", 3, message_id="a3", display_text="late", display_text_ready=True),
    ev("delta.text_append", 7, session="other", message_id="a9", text="nope"),
    # One message under both id forms: the canonical rows' "assistant-msg-" prefix or not.
    ev("delta.message_start", 8, message_id="b1"),
    ev("delta.text_append", 9, message_id="b1", text="One"),
    ev("message.assistant", 4, message_id="assistant-msg-b1", display_text="One message"),
    ev("message.assistant", 5, message_id="assistant-msg-", display_text="names no message"),
    {"type": "other"},
]


def test_ported_classes_match_upstream():
    try:
        from musegadget import terminal_chat
    except ImportError as exc:  # curses is missing on this host
        pytest.skip(f"upstream terminal_chat can't be imported here: {exc}")
    for session in (None, "s1"):
        up_users, up_replies = terminal_chat.LiveUsers(session), terminal_chat.LiveReplies(session)
        my_users, my_replies = live_chat.LiveUsers(session), live_chat.LiveReplies(session)
        for event in EVENTS:
            assert my_users.feed(event) == up_users.feed(event)
            assert my_replies.feed(event) == up_replies.feed(event)
            assert my_replies.last_reply == up_replies.last_reply
    # Sending: the echo of our own message is held back until the acknowledgement.
    up, mine = terminal_chat.LiveUsers(), live_chat.LiveUsers()
    up.sending = mine.sending = True
    for event in EVENTS[:6]:
        assert mine.feed(event) == up.feed(event) == []
    response = {"ok": True, "message_id": "u1"}
    assert mine.finish_send(response) == up.finish_send(response)
    assert mine.sending is up.sending is False


# What chat.send / chat.send_voice return for an accepted message (upstream send_and_wait: {**result, "reply": ...}).
SEND_RESULT = {"ok": True, "status": 200, "response": {"message_id": "mine-1"}, "reply": "hi"}


class FakeService:
    """A local socket that sends what the test gives it after reading the subscribe request."""

    def __init__(self):
        self.srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.srv.bind("s.sock")
        self.srv.listen(1)
        self.request = None
        self.conn = None
        self.connected = threading.Event()
        threading.Thread(target=self._accept, daemon=True).start()

    def _accept(self):
        self.conn, _ = self.srv.accept()
        buf = b""
        while not buf.endswith(b"\n"):
            chunk = self.conn.recv(65536)
            if not chunk:
                return
            buf += chunk
        self.request = json.loads(buf)
        self.connected.set()

    def send(self, record):
        assert self.connected.wait(5)
        self.conn.sendall(json.dumps(record).encode() + b"\n")

    def event(self, event):
        self.send({"type": "chat_event", "event": event})

    def close(self):
        if self.conn:
            self.conn.close()
        self.srv.close()


class Listener:
    def __init__(self):
        self.users, self.replies, self.ended = [], [], []
        self.changed = threading.Condition()

    def _add(self, store, value):
        with self.changed:
            store.append(value)
            self.changed.notify_all()

    def onUser(self, text):
        self._add(self.users, text)

    def onReply(self, message_id, text, done):
        self._add(self.replies, (message_id, text, done))

    def onEnded(self, text):
        self._add(self.ended, text)

    def wait(self, predicate, timeout=5):
        with self.changed:
            return self.changed.wait_for(predicate, timeout)


@pytest.fixture
def service(short_cwd):
    svc = FakeService()
    yield svc
    svc.close()


def test_subscription_streams_reply_text(service):
    listener = Listener()
    sub = live_chat.subscribe(listener)
    try:
        service.send({"type": "ready"})
        service.event(ev("delta.message_start", 1, message_id="abc123def"))
        service.event(ev("delta.text_append", 2, message_id="abc123def", text="Hel"))
        service.event(ev("delta.text_append", 3, message_id="abc123def", text="lo"))
        service.event(ev("delta.message_done", 4, message_id="abc123def"))
        assert listener.wait(lambda: any(done for _, _, done in listener.replies))
        assert service.request == {"op": "subscribe_chat"}
        texts = [text for _, text, _ in listener.replies]
        assert texts == ["Hel", "Hello", "Hello"] or texts == ["Hel", "Hello"]
        assert all(len(b) >= len(a) for a, b in zip(texts, texts[1:]))
        assert listener.replies[-1] == ("abc123def", "Hello", True)
        assert listener.replies[0][2] is False
    finally:
        sub.close()


def test_our_own_message_is_not_echoed(service):
    listener = Listener()
    sub = live_chat.subscribe(listener)
    try:
        service.send({"type": "ready"})
        sub.sending()
        service.event(ev("message.user", 1, message_id="mine-1", display_text="ours"))
        service.event(ev("message.user", 2, message_id="theirs-1", display_text="from the phone"))
        time.sleep(0.3)  # both are held while the send is unacknowledged
        assert listener.users == []
        sub.sent(json.dumps(SEND_RESULT))
        assert listener.wait(lambda: listener.users)
        assert listener.users == ["from the phone"]
        # After the send, a new message shows at once and the echo stays hidden.
        service.event(ev("message.user", 3, message_id="theirs-2", display_text="later"))
        service.event(ev("message.user", 4, message_id="mine-1", display_text="ours"))
        assert listener.wait(lambda: len(listener.users) == 2)
        time.sleep(0.2)
        assert listener.users == ["from the phone", "later"]
    finally:
        sub.close()


def test_a_failed_send_still_releases_held_messages(service):
    listener = Listener()
    sub = live_chat.subscribe(listener)
    try:
        service.send({"type": "ready"})
        sub.sending()
        service.event(ev("message.user", 1, message_id="x1", display_text="held"))
        time.sleep(0.2)
        sub.sent(json.dumps({"ok": False, "error": "Not connected to Muse"}))
        assert listener.wait(lambda: listener.users)
        assert listener.users == ["held"]
    finally:
        sub.close()


def test_an_error_record_ends_the_subscription(service):
    listener = Listener()
    sub = live_chat.subscribe(listener)
    service.send({"type": "ready"})
    service.send({"type": "error", "error": "private detail that must not be shown"})
    assert listener.wait(lambda: listener.ended)
    time.sleep(0.2)
    assert listener.ended == [live_chat.ENDED_BY_SERVICE]
    assert "private" not in listener.ended[0]
    sub.close()


def test_a_dropped_connection_ends_the_subscription(service):
    listener = Listener()
    sub = live_chat.subscribe(listener)
    service.send({"type": "ready"})
    service.conn.close()
    assert listener.wait(lambda: listener.ended)
    assert listener.ended == [live_chat.ENDED_BY_DISCONNECT]
    sub.close()


def test_no_service_ends_the_subscription(short_cwd):
    listener = Listener()
    sub = live_chat.subscribe(listener)
    assert listener.wait(lambda: listener.ended)
    assert listener.ended == [live_chat.ENDED_BY_DISCONNECT]
    sub.close()


def test_close_stops_within_a_second_and_says_nothing(service):
    listener = Listener()
    sub = live_chat.subscribe(listener)
    service.send({"type": "ready"})
    service.event(ev("delta.text_append", 1, message_id="m1", text="x"))
    assert listener.wait(lambda: listener.replies)
    started = time.monotonic()
    sub.close()
    assert time.monotonic() - started < 1
    assert not sub.thread.is_alive()
    time.sleep(0.2)
    assert listener.ended == []


def test_close_while_waiting_for_ready(service):
    listener = Listener()
    sub = live_chat.subscribe(listener)
    assert service.connected.wait(5)
    started = time.monotonic()
    sub.close()
    assert time.monotonic() - started < 1
    assert not sub.thread.is_alive()
    assert listener.ended == []


def test_a_wrong_first_record_ends_the_subscription(service):
    listener = Listener()
    sub = live_chat.subscribe(listener)
    service.send({"type": "chat_event", "event": {}})
    assert listener.wait(lambda: listener.ended)
    sub.close()


def test_a_bad_record_of_any_kind_ends_the_subscription(service, monkeypatch):
    def boom(self, stream):
        raise RecursionError("deep")
    monkeypatch.setattr(live_chat.Subscription, "_record", boom)
    listener = Listener()
    sub = live_chat.subscribe(listener)
    assert listener.wait(lambda: listener.ended)
    assert listener.ended == [live_chat.ENDED_BY_BAD_DATA]
    sub.close()


def test_a_send_result_without_an_acknowledgement_releases_held_messages(service):
    listener = Listener()
    sub = live_chat.subscribe(listener)
    try:
        service.send({"type": "ready"})
        sub.sending()
        service.event(ev("message.user", 1, message_id="x1", display_text="held"))
        time.sleep(0.2)
        sub.sent(json.dumps({"ok": True, "status": 200, "reply": "hi"}))
        assert listener.wait(lambda: listener.users)
        assert listener.users == ["held"]
    finally:
        sub.close()
