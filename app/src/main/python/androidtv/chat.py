"""Talk to the Muse from the device: send a message, read the history, upload a file.

Kotlin calls the ``*_json`` functions from worker threads. ``send`` goes through
upstream's local socket (the service answers at once with an error when it has no
registered session); ``history`` and ``upload`` use the live session through
``service.with_session``.
"""

from __future__ import annotations

import json
import re
import socket
import threading
import uuid
from urllib.parse import urlencode

from musegadget import config
from musegadget.link_client import MAX_IMAGE_BYTES, MAX_VOICE_BYTES

from androidtv import service

NOT_CONNECTED = "Not connected to Muse"
HISTORY_UNAVAILABLE = "History isn't available to this device"
CONNECT_TIMEOUT_S = 15
MAX_UPLOAD_BYTES = 8 * 1024 * 1024
UPLOAD_DIR = "gadget-data"
_IMAGE_TYPES = ("image/jpeg", "image/png", "image/gif", "image/webp")

# Sends waiting on the service right now. A reconnect would lose their reply, so
# the runtime holds a command-list reconnect back while this is above zero.
_in_flight = 0
_in_flight_lock = threading.Lock()


def in_flight() -> int:
    with _in_flight_lock:
        return _in_flight


def _socket_request(request: dict, read_timeout: float) -> dict:
    """One JSON line to the service's local socket, one JSON line back."""
    global _in_flight
    with _in_flight_lock:
        _in_flight += 1
    try:
        return _exchange(request, read_timeout)
    finally:
        with _in_flight_lock:
            _in_flight -= 1


def _exchange(request: dict, read_timeout: float) -> dict:
    try:
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        try:
            sock.settimeout(CONNECT_TIMEOUT_S)
            sock.connect(str(config.socket_path()))
            sock.sendall(json.dumps(request).encode() + b"\n")
            sock.settimeout(read_timeout)
            buf = bytearray()
            while not buf.endswith(b"\n"):
                chunk = sock.recv(65536)
                if not chunk:
                    break
                buf += chunk
        finally:
            sock.close()
    except socket.timeout:
        return {"ok": False, "error": "The Muse did not answer in time"}
    except OSError:  # no socket file, refused, reset
        return {"ok": False, "error": NOT_CONNECTED}
    if not buf:  # the service closed the socket without answering: it stopped
        return {"ok": False, "error": NOT_CONNECTED}
    try:
        reply = json.loads(buf)
    except ValueError:
        return {"ok": False, "error": "The service gave an unreadable reply"}
    if not isinstance(reply, dict):
        return {"ok": False, "error": "The service gave an unreadable reply"}
    if reply.get("ok") is False and "not connected" in str(reply.get("error", "")).lower():
        return {"ok": False, "error": NOT_CONNECTED}
    return reply


def image_payload(data: bytes, mime: str, filename: str) -> dict:
    if mime not in _IMAGE_TYPES:
        raise ValueError("images must be JPEG, PNG, GIF or WebP")
    if not data:
        raise ValueError("the image is empty")
    if len(data) > MAX_IMAGE_BYTES:
        raise ValueError("images must be 2 MiB or less")
    import base64
    return {"mime_type": mime, "data_base64": base64.b64encode(data).decode("ascii"),
            "filename": filename}


def send(message: str, image: dict | None = None, session_id: str | None = None,
         wait_s: int = 120) -> dict:
    """Upstream's reply as is: ``"reply"`` is None when Muse gave no answer in time (then
    ``"detail"`` says why) and "" when it finished without text. Kotlin reads it with
    ``ChatClient.replyText``, which turns both into "".

    ``wait_s`` of 0 or less sends without waiting: upstream then answers as soon
    as the message is out, with no ``"reply"``."""
    request: dict = {"message": message}
    if wait_s > 0:
        request["wait"] = wait_s
    if image is not None:
        request["image"] = image
    if session_id:
        request["session_id"] = session_id
    return _socket_request(request, max(wait_s, 0) + CONNECT_TIMEOUT_S)


def send_voice(wav: bytes, wait_s: int = 120) -> dict:
    """Send a WAV voice note on the service's session and wait for Muse's reply, as ``send`` does.

    Raises ValueError for an empty, oversize or non-WAV recording."""
    global _in_flight
    if not wav:
        raise ValueError("the voice note is empty")
    if len(wav) > MAX_VOICE_BYTES:
        raise ValueError("voice notes must be 2 MiB or less")
    if wav[:4] != b"RIFF" or wav[8:12] != b"WAVE":
        raise ValueError("voice notes must be WAV audio")
    wait_s = max(int(wait_s), 1)

    async def call(svc, session):
        async def send():
            # As upstream does for text: the note goes only to the session of the pairing there is now.
            if svc._routable() is not session:
                raise ConnectionError("the pairing changed before the message went; it was not sent")
            return await session.send_voice(wav)
        # Private on purpose: it carries the per-chat lock that serializes waiting requests with the
        # local socket's; the public send_and_wait doesn't.
        return await svc._send_and_wait(session, send, None, float(wait_s))

    with _in_flight_lock:
        _in_flight += 1
    try:
        return service.with_service(call, wait_s + CONNECT_TIMEOUT_S)
    except ConnectionError:
        return {"ok": False, "error": NOT_CONNECTED}
    except TimeoutError:
        return {"ok": False, "error": "The Muse did not answer in time"}
    except Exception:
        return {"ok": False, "error": "Couldn't send the voice note"}
    finally:
        with _in_flight_lock:
            _in_flight -= 1


def _history_rows(response) -> list:
    """The list of rows in a history reply, wherever it sits."""
    if isinstance(response, dict):
        for key in ("result", "chat_events", "messages", "items", "history", "events"):
            inner = _history_rows(response.get(key))
            if inner:
                return inner
        return []
    return response if isinstance(response, list) else []


def parse_history(response) -> list[dict]:
    """Rows to ``{"role", "text"}`` (plus ``"id"`` when the row has a non-empty string message_id); rows this does not understand are skipped.

    Documented shape (esp32 muse_apps_chat.c): ``{"ok": true, "result":
    {"chat_events": [{"role", "display_text", "event_name", "message_id"}]}}``;
    text prefers display_text, then content, then text, as the ESP32 does.
    Other shapes are tried defensively. Adjust here once
    the real shape is known.
    """
    messages = []
    for row in _history_rows(response):
        if not isinstance(row, dict):
            continue
        payload = row.get("payload") if isinstance(row.get("payload"), dict) else row
        role = payload.get("role") or row.get("role")
        if not isinstance(role, str):
            name = row.get("event_name") or row.get("event")
            role = name.rsplit(".", 1)[-1] if isinstance(name, str) else None
        if role not in ("user", "assistant"):
            continue
        text = next((payload[key] for key in ("display_text", "content", "text")
                     if isinstance(payload.get(key), str) and payload[key].strip()), None)
        if text is None:
            continue
        message = {"role": role, "text": text}
        message_id = next((v for v in (payload.get("message_id"), row.get("message_id"))
                           if isinstance(v, str) and v), None)
        if message_id is not None:
            message["id"] = message_id   # lets the app match a row with the same message from the live stream
        messages.append(message)
    return messages


# The old routes are still the ones that answer; upstream is moving to these (its PR 879) without keeping the old.
MOVED = frozenset({404, 410})
GADGET_HISTORY_PAGE = 50


def history(limit: int = 20) -> dict:
    limit = max(1, min(int(limit), 200))

    async def call(session):
        reply = await session.request("GET", f"/chat/history?limit={limit}",
                                      headers=session._http_headers())
        if reply.get("status") not in MOVED:
            return reply
        newer = await session.request("GET", f"/api/gadget/chat/history?limit={min(limit, GADGET_HISTORY_PAGE)}",
                                      headers=session._http_headers(), service="gadget")
        return newer if newer.get("ok") else reply

    try:
        reply = service.with_session(call, 30)
    except (ConnectionError, TimeoutError) as exc:
        return {"ok": False, "status": 0, "error": str(exc) or NOT_CONNECTED}
    if not reply.get("ok"):
        return {"ok": False, "status": reply.get("status", 0), "error": HISTORY_UNAVAILABLE}
    return {"ok": True, "messages": parse_history(reply.get("response"))}


def _safe_name(name: str) -> str:
    base = re.split(r"[\\/]", name or "")[-1]
    base = re.sub(r"[^A-Za-z0-9._-]", "_", base).lstrip(".")
    return base[:100] or "file"


def _multipart(fields: dict, file_name: str, data: bytes, mime: str) -> tuple[bytes, str]:
    boundary = uuid.uuid4().hex
    out = bytearray()
    for key, value in fields.items():
        out += (f'--{boundary}\r\nContent-Disposition: form-data; name="{key}"\r\n\r\n'
                f"{value}\r\n").encode()
    out += (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; '
            f'filename="{file_name}"\r\nContent-Type: {mime}\r\n\r\n').encode()
    out += data + f"\r\n--{boundary}--\r\n".encode()
    return bytes(out), f"multipart/form-data; boundary={boundary}"


_MIME = re.compile(r"[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,126}/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,126}")
EXISTS = "A file with this name is already in Muse's files"


def _clean_mime(mime: str | None) -> str:
    """CR and LF would let a caller add part headers; only ``type/subtype`` (RFC 6838 token characters) is kept."""
    text = (mime or "").replace("\r", "").replace("\n", "").strip()
    return text if _MIME.fullmatch(text) else "application/octet-stream"


def _already_exists(reply: dict) -> bool:
    """The Muse documents no code for this: HTTP 409, or a refusal with upstream fileops' "file exists" text
    ("file exists and overwrite is false"), as a phrase: "profile exists" is not it. Any other refusal that happens to
    say "exists" keeps its own text."""
    if reply.get("status") == 409:
        return True
    body = reply.get("response")
    return isinstance(body, (dict, str)) and re.search(r"\bfile exists\b", json.dumps(body), re.I) is not None


def upload(name: str, data: bytes, mime: str, overwrite: bool = False) -> dict:
    """Save into gadget-data/. By default the Muse keeps an existing file; ``overwrite`` asks it to replace it."""
    if not data:
        return {"ok": False, "error": "the file is empty"}
    if len(data) > MAX_UPLOAD_BYTES:
        return {"ok": False, "error": "files must be 8 MiB or less"}
    safe = _safe_name(name)
    path = f"{UPLOAD_DIR}/{safe}"
    body, content_type = _multipart(
        {"path": path, "overwrite": "true" if overwrite else "false", "create_parent": "true"},
        safe, data, _clean_mime(mime))

    async def call(session):
        from musegadget.link_client import Header
        reply = await session.request(
            "POST", "/fs/upload", body, timeout=120,
            headers=session._http_headers([Header("Content-Type", content_type)]))
        if reply.get("status") not in MOVED:
            return reply
        query = {"path": path, "create_parent": "true", **({"overwrite": "true"} if overwrite else {})}
        return await session.request(
            "PUT", "/api/gadget/files?" + urlencode(query), data, timeout=120, service="gadget",
            headers=session._http_headers([Header("Content-Type", _clean_mime(mime))]))

    try:
        reply = service.with_session(call, 130)
    except (ConnectionError, TimeoutError) as exc:
        return {"ok": False, "error": str(exc) or NOT_CONNECTED}
    if not reply.get("ok"):
        if not overwrite and _already_exists(reply):
            return {"ok": False, "status": reply.get("status", 0), "error": EXISTS}
        return {"ok": False, "status": reply.get("status", 0),
                "error": f"The Muse refused the upload (HTTP {reply.get('status', 0)})"}
    return {"ok": True, "path": path}


def send_json(message: str, image_json: str | None = None, session_id: str | None = None,
              wait_s: int = 120) -> str:
    image = json.loads(image_json) if image_json else None
    return json.dumps(send(message, image, session_id or None, int(wait_s)))


def image_payload_json(data: bytes, mime: str, filename: str) -> str:
    return json.dumps(image_payload(bytes(data), mime, filename))


def history_json(limit: int = 20) -> str:
    return json.dumps(history(int(limit)))


def upload_json(name: str, data: bytes, mime: str, overwrite: bool = False) -> str:
    return json.dumps(upload(name, bytes(data), mime, bool(overwrite)))


def send_voice_json(wav: bytes, wait_s: int = 120) -> str:
    try:
        return json.dumps(send_voice(bytes(wav), int(wait_s)))
    except ValueError:
        return json.dumps({"ok": False, "error": "That recording can't be sent"})
