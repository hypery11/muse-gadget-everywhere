"""Live chat: Muse's replies as they arrive, and messages sent from elsewhere.

``LiveUsers`` and ``LiveReplies`` are ported from upstream
``musegadget/terminal_chat.py`` at commit 31cc6f6c (vendor/muse-gadget-sdk). That
module imports ``curses`` at module level and Chaquopy's Python has no curses, so
it can't be imported on the device. The logic is kept identical; the host test
``test_ported_classes_match_upstream`` feeds both versions the same events so a
change upstream shows up as a failing test. The helpers come from
``musegadget.muse_turn``, which has no curses dependency.

``subscribe`` opens the service's local socket with ``{"op": "subscribe_chat"}``
and reports through a listener with ``onUser(text)``, ``onReply(message_id, text,
done)`` and ``onEnded(text)``. It never logs chat text, reply text or ids.
"""

from __future__ import annotations

import json
import socket
import threading
from collections import OrderedDict

from musegadget import config
from musegadget.muse_turn import (Reply, _acknowledged_message_ids, _bare_message_id, _strip_controls,
                                  _update_reply)

MAX_RECORD = 2 * 1024 * 1024  # JSON escaping can expand a 256 KiB upstream event.
MAX_INPUT = 64 * 1024
READY_TIMEOUT_S = 90
CLOSE_JOIN_S = 0.8

# What onEnded gets: fixed text only, never anything the service or Muse sent.
ENDED_BY_SERVICE = "Live chat stopped"
ENDED_BY_DISCONNECT = "Live chat disconnected"
ENDED_BY_BAD_DATA = "Live chat stopped after an unreadable message"


class LiveUsers:
    """Live user messages, with bounded ID-based suppression of local echoes."""

    def __init__(self, session_id=None):
        self.session_id = session_id
        self.seen = OrderedDict()
        self.pending = []
        self.sending = False
        self.sequence = None

    def remember(self, identifier):
        self.seen[identifier] = None
        self.seen.move_to_end(identifier)
        while len(self.seen) > 256:
            self.seen.popitem(last=False)

    def feed(self, event):
        payload = event.get('payload')
        if (event.get('type') != 'event' or event.get('event') != 'message.user'
                or not isinstance(payload, dict) or payload.get('role') not in (None, 'user')):
            return []
        session = payload.get('session_id') or event.get('session_id')
        if self.session_id and session and session != self.session_id:
            return []
        seq = event.get('seq')
        if isinstance(seq, int):
            if self.sequence is not None and seq <= self.sequence:
                return []
            self.sequence = seq
        identifier = payload.get('message_id') or event.get('message_id') or payload.get('id')
        if (not isinstance(identifier, str) or not identifier or len(identifier) > 512
                or identifier in self.seen or payload.get('display_text_ready') is False):
            return []
        text = payload.get('display_text')
        if not isinstance(text, str):
            text = payload.get('content')
        if not isinstance(text, str):
            text = payload.get('text')
        if not isinstance(text, str):
            return []
        text = _strip_controls(text)
        if len(text.encode('utf-8')) > MAX_INPUT:
            raise ValueError('Muse returned more than 64 KiB of user message text')
        if not text:
            return []
        if self.sending:
            # The acknowledgement supplies IDs; matching text could hide an
            # unrelated phone/web message with the same words.
            if len(self.pending) >= 64:
                raise ValueError('Too many user messages arrived before the send acknowledgement')
            self.pending.append((identifier, text))
            return []
        self.remember(identifier)
        return [text]

    def finish_send(self, response=None):
        if response is not None:
            for identifier in _acknowledged_message_ids(response):
                self.remember(identifier)
        self.sending = False
        pending, self.pending = self.pending, []
        messages = []
        for identifier, text in pending:
            if identifier not in self.seen:
                self.remember(identifier)
                messages.append(text)
        return messages


class LiveReplies:
    """A bounded view of all assistant replies on one subscription."""

    def __init__(self, session_id=None):
        self.session_id = session_id
        self.messages = OrderedDict()
        self.sequence = None
        self.row_sequence = None
        self.current = None
        self.last_reply = None

    def feed(self, event):
        payload = event.get("payload")
        if event.get("type") != "event" or not isinstance(payload, dict):
            return ""
        session = payload.get("session_id") or event.get("session_id")
        if self.session_id and session and session != self.session_id:
            return ""
        name = event.get("event")
        if name not in ("delta.message_start", "delta.text_append", "delta.message_done", "message.assistant"):
            return ""
        # Message rows (message.user, message.assistant) carry the chat's own
        # order, apart from live delta events, so each kind keeps its own.
        seq = event.get("seq")
        if isinstance(seq, int):
            last = self.row_sequence if name == "message.assistant" else self.sequence
            if last is not None and seq <= last:
                return ""
            if name == "message.assistant":
                self.row_sequence = seq
            else:
                self.sequence = seq
        if payload.get("role") not in (None, "assistant"):
            return ""
        identifier = payload.get("message_id") or event.get("message_id") or payload.get("id")
        if not isinstance(identifier, str) or not identifier or len(identifier) > 512:
            return ""
        # One message whichever form names it: the canonical rows' "assistant-msg-" prefix or not.
        identifier = _bare_message_id(identifier)
        if identifier is None:
            return ""
        previous = self.messages.pop(identifier, Reply(identifier))
        reply = _update_reply(previous, name, payload)
        self.messages[identifier] = reply
        while len(self.messages) > 32:
            self.messages.popitem(last=False)
        if reply == previous:
            return ""
        self.last_reply = reply
        output = ""
        if reply.text != previous.text:
            if self.current != identifier:
                output = "\nMuse: " + reply.text
            elif reply.text.startswith(previous.text):
                output = reply.text[len(previous.text):]
            else:
                output = "\nMuse (updated): " + reply.text
            self.current = identifier
        if reply.done and (not previous.done or reply.text != previous.text):
            output += "\n"
            self.current = None
        return output


class Subscription:
    """One subscription on its own thread; the listener's methods are called from that thread."""

    def __init__(self, listener):
        self._listener = listener
        self._lock = threading.Lock()
        self._users = LiveUsers()
        self._replies = LiveReplies()
        self._closed = threading.Event()
        self._ended = False
        self._sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.thread = threading.Thread(target=self._run, name="live-chat", daemon=True)

    # Called by the chat page around each send it makes.
    def sending(self):
        with self._lock:
            self._users.sending = True

    def sent(self, response_json=None):
        """The send's outcome: the whole result of ``chat.send`` / ``chat.send_voice`` as JSON, or None.

        As upstream's ``acknowledgement()`` does, only a result that is ok contributes its ``response``."""
        try:
            result = json.loads(response_json) if response_json else None
        except ValueError:
            result = None
        response = None
        if isinstance(result, dict) and result.get("ok") and isinstance(result.get("response"), dict):
            response = result["response"]
        with self._lock:
            try:
                texts = self._users.finish_send(response)
            except ValueError:  # no usable acknowledgement: still stop holding messages back
                texts = self._users.finish_send()
        for text in texts:
            self._call("onUser", text)

    def close(self):
        self._closed.set()
        for step in (lambda: self._sock.shutdown(socket.SHUT_RDWR), self._sock.close):
            try:
                step()
            except OSError:
                pass
        if self.thread is not threading.current_thread():
            self.thread.join(CLOSE_JOIN_S)

    def _call(self, name, *args):
        if self._closed.is_set():
            return
        try:
            getattr(self._listener, name)(*args)
        except Exception:
            pass  # a listener's failure must not end the subscription

    def _end(self, text):
        if self._ended or self._closed.is_set():
            return
        self._ended = True
        self._call("onEnded", text)

    def _record(self, stream):
        line = stream.readline(MAX_RECORD + 1)
        if not line:
            raise ConnectionError("closed")
        if len(line) > MAX_RECORD and not line.endswith(b"\n"):
            raise ValueError("record too long")
        value = json.loads(line)
        if not isinstance(value, dict):
            raise ValueError("invalid record")
        return value

    def _run(self):
        try:
            self._sock.settimeout(READY_TIMEOUT_S)
            self._sock.connect(str(config.socket_path()))
            self._sock.sendall(json.dumps({"op": "subscribe_chat"}).encode() + b"\n")
            stream = self._sock.makefile("rb")
            ready = self._record(stream)
            if ready.get("type") == "error":
                return self._end(ENDED_BY_SERVICE)
            if ready.get("type") != "ready":
                return self._end(ENDED_BY_SERVICE)
            self._sock.settimeout(None)
            while not self._closed.is_set():
                record = self._record(stream)
                if record.get("type") == "error" or record.get("ok") is False:
                    return self._end(ENDED_BY_SERVICE)
                if record.get("type") != "chat_event" or not isinstance(record.get("event"), dict):
                    return self._end(ENDED_BY_BAD_DATA)
                self._dispatch(record["event"])
        except ValueError:  # bad JSON or an oversize message
            self._end(ENDED_BY_BAD_DATA)
        except OSError:  # refused, reset, timed out, closed under us (ConnectionError too)
            self._end(ENDED_BY_DISCONNECT)
        except Exception:  # e.g. RecursionError or MemoryError from json.loads: end, don't die silently
            self._end(ENDED_BY_BAD_DATA)
        finally:
            try:
                self._sock.close()
            except OSError:
                pass

    def _dispatch(self, event):
        with self._lock:
            texts = self._users.feed(event)
            rendered = self._replies.feed(event)
            reply = self._replies.last_reply if rendered else None
        for text in texts:
            self._call("onUser", text)
        if reply is not None:
            self._call("onReply", reply.message_id, reply.text, reply.done)


def subscribe(listener) -> Subscription:
    subscription = Subscription(listener)
    subscription.thread.start()
    return subscription
