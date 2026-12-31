"""Realtime voice calls with the Muse: upstream's VoiceCall over the phone or TV's microphone and speaker.

The call runs as upstream ``musegadget voice-call`` runs one (cli.cmd_voice_call): its own LinkSession to the VM
the service uses (service.select_vm with the pairing's preferred VM), without registering the device, and a
VoiceCall on it. Kotlin calls ``start`` from a worker thread with its CallAudio; it blocks until the call ends and
returns JSON. ``hang_up`` ends it from any thread; upstream's run() still sends the explicit end-call.

Nothing here logs audio, transcripts, tokens or node ids: failures are logged and reported by class name only.
"""

from __future__ import annotations

import asyncio
import inspect
import json
import logging
import math
import re
import threading

# natives applies the library-location hooks, so it must come before upstream's rtc modules load.
from androidtv import natives  # isort: skip  # noqa: I001

from musegadget import __version__, config, identity, server_hosts
from musegadget.link_client import DeviceDescription, LinkSession
from musegadget.muse_api import FETCH_TIMEOUT_S, api_root, fetch_vms_with_status, vm_session_id
from musegadget.service import select_vm
from musegadget.streaming import HTTPStatusError
from musegadget.voice_audio import WavAudio
from musegadget.voice_call import (FRAME_BYTES, TRANSPORT_READY_TIMEOUT_S, PlaybackFlushed, ResponseStarted,
                                   TranscriptDelta, TranscriptDone, VoiceCall, Working, positive_seconds)
from musegadget.wakeword_input import WakeWordBacklogError

from androidtv import service

log = logging.getLogger(__name__)

VideoCall = None   # upstream's video call, loaded by the first video call (voice and wake calls never need it)

APP_ID = "hatch-web"          # upstream voice-call's default connection identity
DEVICE_NAME = "Muse voice"    # as upstream voice-call describes its connection
CONNECTED_CHECK_S = 5
MAX_TIMEOUT_S = 900
DEFAULT_OPTIONS = {"full_duplex": False, "idle_timeout": 45, "overall_timeout": 300}   # upstream CLI defaults

NOT_CONNECTED = "Not connected to Muse"
IN_PROGRESS = "A call is already in progress"
NO_VM = "Couldn't find your Muse's computer; pair again if this keeps happening"
NO_PICKUP = "Muse didn't pick up in time"
MIC_STOPPED = "Microphone stopped"
CALL_AUDIO_STOPPED = "Call audio stopped"   # the speaker went; the microphone did not
BAD_OPTIONS = "Invalid call options"
NO_VIDEO = "Video calls aren't available on this device"
# "may": Meta has not said why, but many devices get this from accounts whose own app shows no call button either.
REFUSED = "Muse refused the call (HTTP {}). Calls may not be turned on for your account yet."
CALLS_REFUSED = "calls_refused"             # the code beside that text, for the screens
REFUSED_STATUSES = frozenset({403, 404})
VIDEO_EVENT_S = 1.0   # the video event goes at most this often
FRAME_POLL_S = 0.01   # how often a call looks for the next captured frame (they come every 40 ms)

_lock = threading.Lock()
_busy = False
_hangup = False
_loop = None
_task = None
_external_hangup = None   # set while wake.py owns the busy state: it ends only the wake call in progress


class AudioStopped(OSError):
    """The Android audio stopped or can't take more playback (an OSError, as upstream LiveAudio raises).

    ``text`` is what a call says that ends with it.
    """

    def __init__(self, message: str, text: str = MIC_STOPPED) -> None:
        super().__init__(message)
        self.text = text


class _NotConnected(Exception):
    pass


class _NoVm(Exception):
    pass


class CallRefused(Exception):
    """Muse answered the request for a call with HTTP 403 or 404: there never was a call."""

    def __init__(self, status: int) -> None:
        super().__init__(f"HTTP {status}")
        self.status = status


class _EndNotConfirmed(Exception):
    """The call's end-call was not confirmed: Muse may still hold it open (D57). Carries the cleanup failure."""

    def __init__(self, cause: BaseException) -> None:
        super().__init__(type(cause).__name__)
        self.cause = cause


_VIDEO_REFUSAL = re.compile(r"(?!end-call).* failed \(HTTP (\d{3})\)")   # upstream's CallRejected has only this text


def _refused_status(exc: BaseException, video: bool) -> int | None:
    """The status with which Muse refused to open this call, or None when it failed in another way."""
    status = None
    if isinstance(exc, HTTPStatusError):
        status = exc.status
    elif video:
        from musegadget.video_call import CallRejected
        match = _VIDEO_REFUSAL.fullmatch(str(exc)) if isinstance(exc, CallRejected) else None
        status = int(match[1]) if match else None
    return status if status in REFUSED_STATUSES else None


def call_arguments(call_type, node_id: str, **rest) -> dict:
    """The arguments for ``call_type``. A newer SDK takes the device and the chat from the connection and refuses to be
    told them, so those two go only where they are still taken; anything else that is refused has to fail."""
    arguments = {"device_id": node_id, "thread_id": None, **rest}
    parameters = inspect.signature(call_type).parameters
    if any(p.kind is p.VAR_KEYWORD for p in parameters.values()):
        return arguments
    return {name: value for name, value in arguments.items()
            if name not in ("device_id", "thread_id") or name in parameters}


class AndroidAudio:
    """Upstream LiveAudio's interface over Kotlin's CallAudio (24 kHz PCM16LE mono, 40 ms frames).

    The call reads it as its source, not ``frames()`` alone, so upstream's VoiceCall sees ``backlog_bytes`` (the
    contract wakeword_input uses): it sends on a wall-clock schedule with at most one frame of credit, and queued
    capture three times as fast until one frame is left, instead of a slow send pushing every later frame back and
    CallAudio's 320 ms queue dropping audio. A live source without ``backlog_bytes`` isn't paced at all, so
    ``frames()`` alone keeps up too. The caller owns the CallAudio: a call never closes it.

    ``poll_s`` is how long it waits when no frame is there yet; it may change while ``frames()`` runs.
    """

    def __init__(self, bridge, poll_s: float = FRAME_POLL_S) -> None:
        self._bridge = bridge
        self.poll_s = poll_s

    @property
    def backlog_bytes(self) -> int:
        """Captured audio waiting in CallAudio, not yet taken by the call."""
        return int(self._bridge.queuedCaptureBytes())

    @property
    def queue_bytes(self) -> int | None:
        """Playback bytes VoiceCall may keep in flight (speaker buffer plus queue), as LiveAudio declares."""
        if getattr(self._bridge, "pendingPlayback", None) is None:
            return None
        cap = getattr(self._bridge, "playbackCapacity", None)
        return int(cap()) if cap is not None else 8 * FRAME_BYTES

    @property
    def queued_bytes(self) -> int:
        """Bytes queued or in the speaker and not yet played, as write() returns them."""
        speaking = getattr(self._bridge, "isSpeaking", None)
        active = speaking() if speaking is not None else self._bridge.isActive()
        if not active:
            raise self._stopped("audio device stopped")
        return max(0, int(self._bridge.pendingPlayback()))

    def __aiter__(self):
        # The call reads the audio itself, so it can see the backlog.
        return self.frames()

    async def frames(self):
        # Admission can take seconds: do not replay pre-call capture.
        self._bridge.clearCapture()
        while True:
            if _hang_up_requested():
                # Python 3.11's wait_for can swallow the cancel a hang-up sends as the call's start finishes; the
                # call reads this audio next, so it is the place to see that a hang-up was asked for.
                raise asyncio.CancelledError
            if not self._bridge.isActive():
                raise self._stopped("audio device stopped")
            frame = self._bridge.readFrame()
            if frame is None:
                await asyncio.sleep(self.poll_s)
            else:
                yield bytes(frame)   # a Java byte[] arrives as a jarray

    def write(self, pcm: bytes) -> int:
        """Queue PCM and return the bytes not yet heard."""
        if not pcm or len(pcm) > FRAME_BYTES or len(pcm) % 2:
            raise ValueError("playback needs 1–960 PCM16 samples")
        pending = self._bridge.write(pcm)
        if pending < 0:
            raise self._stopped("audio device playback queue full")
        return pending

    def _stopped(self, message: str) -> AudioStopped:
        # CallAudio says why it stopped; while it still runs, only the speaker can be the reason.
        stop_reason = getattr(self._bridge, "getStopReason", None)
        reason = stop_reason() if stop_reason is not None else None
        speaker = reason in (None, "focus_lost", "playback_failed")
        return AudioStopped(message, CALL_AUDIO_STOPPED if speaker else MIC_STOPPED)

    def flush(self) -> int:
        """Discard queued PCM and return the number of bytes removed."""
        return int(self._bridge.flush())

    def close(self) -> None:
        self._bridge.close()


class AndroidVideo:
    """Upstream's video output over Kotlin's CallVideo: H.264 access units go to the screen.

    ``write_unit`` raises once the video has stopped (upstream then stops the video and goes on with the audio).
    Kotlin creates and closes the CallVideo; a call never closes it.
    """

    def __init__(self, video) -> None:
        self._video = video
        self._closed = False

    def write_unit(self, unit: bytes) -> None:
        if self._closed:
            raise OSError("video stopped")
        try:
            self._video.writeUnit(unit)
        except Exception:
            raise OSError("video stopped") from None

    @property
    def needs_keyframe(self) -> bool:
        """Whether the decoder wants a keyframe now: read from Kotlin each time it is asked."""
        if self._closed:
            return False
        try:
            return bool(self._video.needsKeyframe())
        except Exception:
            return False

    def close(self) -> None:
        self._closed = True


class _ReadyOnRead:
    """The call's audio source, reporting "ready" when the call first reads it.

    Upstream's VideoCall has no ready signal; it starts reading its source only after its media is connected.
    ``backlog_bytes`` passes through (when the source has it), so upstream still paces live capture.
    """

    def __init__(self, source, on_read) -> None:
        self._source, self._on_read = source, on_read
        self.started = False

    @property
    def backlog_bytes(self) -> int:
        return self._source.backlog_bytes

    def __aiter__(self):
        self.started = True
        self._on_read()
        return self._source.__aiter__()


def video_available() -> bool:
    """Whether libopus loads on this device (video calls carry Opus audio)."""
    return bool(natives.opus_status()["ok"])


def _load_video_call():
    global VideoCall
    if VideoCall is None:
        from musegadget.video_call import VideoCall as upstream   # imports upstream's rtc; natives came first
        VideoCall = upstream
    return VideoCall


def _video_ready() -> bool:
    if not video_available():
        return False
    try:
        _load_video_call()
    except Exception as exc:
        log.warning("video call unavailable (%s)", type(exc).__name__)
        return False
    return True


def start_video(audio, video, listener, options_json: str) -> str:
    """A video call over Kotlin's CallAudio and CallVideo; otherwise as ``start``. Worker threads only."""
    return _run(lambda: AndroidAudio(audio), False, True, listener, options_json,
                video=lambda: AndroidVideo(video))


def start(audio, listener, options_json: str) -> str:
    """Call the Muse over Kotlin's CallAudio until the call ends. Worker threads only; returns JSON."""
    return _run(lambda: AndroidAudio(audio), False, True, listener, options_json)


def start_wav(in_path: str, out_path: str, listener, options_json: str) -> str:
    """A call from a 24 kHz WAV to a WAV (upstream WavAudio), for device tests; otherwise as ``start``."""
    return _run(lambda: WavAudio(in_path, out_path), True, False, listener, options_json)


def claim(hang_up_hook) -> bool:
    """Take the busy state for the wake flow (wake.py), which has its own hang-up. False if a call is busy."""
    global _busy, _hangup, _external_hangup
    with _lock:
        if _busy:
            return False
        _busy, _hangup, _external_hangup = True, False, hang_up_hook
    return True


def release() -> None:
    global _busy, _hangup, _external_hangup
    with _lock:
        _busy = _hangup = False
        _external_hangup = None


def hang_up() -> bool:
    """End the call in progress (from any thread). False if there is none.

    While the wake flow is listening this is False; during a wake call it ends only that call.
    """
    global _hangup
    with _lock:
        if not _busy:
            return False
        hook = _external_hangup
        if hook is None:
            _hangup = True
            if _loop is not None and _task is not None:
                try:
                    _loop.call_soon_threadsafe(_task.cancel)
                except RuntimeError:   # the loop just closed: the call is over
                    pass
            return True
    return hook()


def active() -> bool:
    with _lock:
        return _busy


def _options(options_json: str) -> dict:
    options = json.loads(options_json)
    if not isinstance(options, dict) or set(options) - set(DEFAULT_OPTIONS):
        raise ValueError("unknown call options")
    options = {**DEFAULT_OPTIONS, **options}
    if not isinstance(options["full_duplex"], bool):
        raise ValueError("full_duplex must be true or false")
    for name in ("idle_timeout", "overall_timeout"):
        value = options[name]
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            raise ValueError(f"{name} must be a number")
        if positive_seconds(value) > MAX_TIMEOUT_S:
            raise ValueError(f"{name} must be at most {MAX_TIMEOUT_S} s")
    return options


def _run(make_audio, owns_audio: bool, realtime: bool, listener, options_json: str, *, video=None) -> str:
    global _busy, _hangup
    try:
        options = _options(options_json)
    except (TypeError, ValueError):   # ValueError includes bad JSON
        return _failed(BAD_OPTIONS)
    if video is not None and not _video_ready():
        return _failed(NO_VIDEO)   # before any request: a missing libopus admits no call
    with _lock:
        if _busy:
            return _failed(IN_PROGRESS)
        _busy, _hangup = True, False
    audio = None
    try:
        try:
            # Pairing, proxy and state dir are the running service's: a call needs it connected and registered.
            service.with_session(_nothing, CONNECTED_CHECK_S)
        except Exception:
            return _hung_up() or _failed(NOT_CONNECTED)
        audio = make_audio()
        reason = asyncio.run(_call(audio, realtime, listener, options, video=video() if video else None))
        log.info("voice call ended: %s", reason)
        return json.dumps({"ok": True, "reason": reason})
    except _EndNotConfirmed as exc:
        # D57: the call failed by itself and Muse may still hold it open, so a hang-up since then doesn't hide it. A call
        # that the hang-up itself cancelled doesn't come here: it says hung_up, confirmed or not.
        return _failed(error_text(exc))
    except (asyncio.CancelledError, Exception) as exc:
        # After a hang-up any other failure only says what it met first: Kotlin closes the audio at once, and
        # Python 3.11's wait_for can swallow the cancel as the step it waits for fails by itself.
        return _hung_up() or _failed(error_text(exc), error_code(exc))
    finally:
        if owns_audio and audio is not None:
            try:
                audio.close()
            except Exception as exc:
                log.warning("could not close call audio (%s)", type(exc).__name__)
        with _lock:
            _busy = _hangup = False


def error_text(exc: BaseException) -> str:
    """What a failed call says, for a manual call's error and a wake call's call_failed alike."""
    if isinstance(exc, AudioStopped):
        return exc.text
    if isinstance(exc, _NotConnected):
        return NOT_CONNECTED
    if isinstance(exc, _NoVm):
        return NO_VM
    if isinstance(exc, CallRefused):
        return REFUSED.format(exc.status)
    if isinstance(exc, _EndNotConfirmed):
        return f"The call failed ({type(exc.cause).__name__})"
    if isinstance(exc, asyncio.TimeoutError):
        return NO_PICKUP
    # Exception text from network and device libraries may carry credentials or call content.
    return f"The call failed ({type(exc).__name__})"


def error_code(exc: BaseException) -> str | None:
    """What the screens go by, beside the text; most failures have none."""
    return CALLS_REFUSED if isinstance(exc, CallRefused) else None


async def _nothing(session) -> None:
    return None


def _hung_up() -> str | None:
    with _lock:
        requested = _hangup
    if not requested:
        return None
    log.info("voice call ended: hung_up")
    return json.dumps({"ok": True, "reason": "hung_up"})


def _failed(error: str, code: str | None = None) -> str:
    log.warning("voice call: %s", error)
    return json.dumps({"ok": False, "error": error, **({"code": code} if code else {})})


def _hang_up_requested() -> bool:
    with _lock:
        return _hangup


def _stop_if_hung_up() -> None:
    """For after a wait_for: Python 3.11's can swallow a hang-up's cancel. A wake call has its own (wake._call_made)."""
    if _hang_up_requested():
        raise asyncio.CancelledError


async def _call(audio, realtime: bool, listener, options: dict, *, video=None) -> str:
    global _loop, _task
    with _lock:
        _loop, _task = asyncio.get_running_loop(), asyncio.current_task()
        requested = _hangup
    try:
        if requested:   # hung up while the service check ran
            raise asyncio.CancelledError
        _emit(listener, {"type": "state", "state": "connecting"})
        return await _invoke(audio, realtime, listener, options, video=video)
    finally:
        with _lock:
            _loop = _task = None


async def _invoke(audio, realtime: bool, listener, options: dict, *, source=None, call_extra=None,
                  on_call=None, video=None) -> str:
    """Upstream cli.cmd_voice_call's invoke(), with the service's VM choice.

    ``source`` replaces the call's input (the wake word listener); ``call_extra`` adds VoiceCall arguments;
    ``on_call`` gets the VoiceCall once it exists (the wake flow reads its cleanup state). ``video`` (an
    AndroidVideo) makes it upstream's VideoCall instead: the same session and options, no events from the call.
    """
    # WebSocket debug logs include the Authorization header: never for a credentialed call.
    logging.getLogger("websockets").setLevel(logging.WARNING)
    pairing = config.load_json(config.PAIRING_FILE)
    if not pairing or not pairing.get("access_token"):
        raise _NotConnected
    # This call's pairing names the id its tokens are for.
    node_id = identity.load_or_create().paired_node_id(pairing)
    if node_id is None:
        raise _NotConnected
    try:
        # Not asyncio.to_thread: asyncio.run waits for its threads, so a hang-up would wait for the answer.
        vms, status = await asyncio.wait_for(_in_thread(lambda: fetch_vms_with_status(
            pairing["access_token"], api_root(pairing.get("api_url_v2", "")))), FETCH_TIMEOUT_S)
    except asyncio.TimeoutError:
        raise _NoVm from None
    _stop_if_hung_up()
    if status != 200:
        raise _NoVm
    vm = select_vm(vms, pairing.get("preferred_vm_id"))
    if vm is None or not vm_session_id(vm):
        raise _NoVm
    owner = config.pairing_owner(pairing)
    session = LinkSession(
        noise_host=server_hosts.noise_host(pairing.get("noise_host")),
        vm_id=vm_session_id(vm), vm_auth_token=vm["vm_auth_token"], app_id=APP_ID,
        register_device=False,
        device=DeviceDescription(node_id, DEVICE_NAME, __version__, {}),
        run_command=lambda *unused: {"ok": False, "error": "unsupported command"},
        # Audio goes only while this pairing is the saved one: an unpair or a new pairing ends the call.
        owner_guard=lambda: config.pairing_is(owner),
    )
    stop = asyncio.Event()
    connection = asyncio.create_task(session.run(stop))
    ready = report = None
    try:
        await session.wait_transport_ready(TRANSPORT_READY_TIMEOUT_S)
        if video is None:
            call = VoiceCall(session, **call_arguments(
                VoiceCall, node_id, half_duplex=not options["full_duplex"], mic_threshold=0,
                idle_timeout=options["idle_timeout"], overall_timeout=options["overall_timeout"],
                on_event=lambda event: _forward(listener, event), **(call_extra or {})))
        else:
            call = _load_video_call()(session, device_id=node_id, video_output=video,
                             half_duplex=not options["full_duplex"],
                             idle_timeout=options["idle_timeout"], overall_timeout=options["overall_timeout"])
        if on_call is not None:
            on_call(call)
        _stop_if_hung_up()   # before Muse hears of the call
        # The live audio is passed whole so upstream sees its backlog; a WAV file has none and goes as upstream's CLI sends it.
        own_source = source is None
        if own_source:
            source = audio if isinstance(audio, AndroidAudio) else audio.frames()
        if video is None:
            ready = asyncio.create_task(_announce_ready(call, listener))
        else:
            # Upstream starts reading its source only once the call is set up: that is "ready".
            report = _VideoReport(call, listener)
            ready = asyncio.create_task(report.run())
            source = _ReadyOnRead(source, lambda: _emit(listener, {"type": "state", "state": "ready"}))
        try:
            if video is None:
                return await call.run(source, audio, realtime_input=realtime)
            return await _run_video(call, source, audio, realtime)
        except WakeWordBacklogError:
            # As upstream's live wake loop: the call failed closed; listen again only if it really ended.
            if own_source:
                raise
            if call.cleanup_cancelled:
                raise asyncio.CancelledError from None
            if call.cleanup_error is not None:
                raise
            return "capture_backlog"
        except Exception as exc:
            status = _refused_status(exc, video is not None)
            if status is not None:
                # Upstream ends even a call that was never admitted, and is refused again. That leaves nothing open.
                raise CallRefused(status) from None
            # D57: a call whose end could not be confirmed failed, whatever else went wrong with it.
            unconfirmed = getattr(call, "cleanup_error", None)
            if unconfirmed is not None and not isinstance(exc, _EndNotConfirmed):
                raise _EndNotConfirmed(unconfirmed) from None
            raise
    finally:
        if ready is not None:
            ready.cancel()
        try:
            stop.set()
            try:
                await asyncio.wait_for(connection, 3)
            except asyncio.CancelledError:
                connection.cancel()
                await asyncio.gather(connection, return_exceptions=True)
                raise
            except Exception:
                connection.cancel()
                await asyncio.gather(connection, return_exceptions=True)
        finally:
            if ready is not None and video is not None:
                await asyncio.gather(ready, return_exceptions=True)   # it ends with the call
                report.flush()


async def _in_thread(fn, *, uninterruptible: bool = False):
    """``fn()`` on its own daemon thread, so a slow call neither blocks the loop nor delays the run's end."""
    loop = asyncio.get_running_loop()
    future = loop.create_future()

    def deliver(outcome):
        if future.done():
            return
        ok, value = outcome
        if ok:
            future.set_result(value)
        else:
            future.set_exception(value)

    def work():
        try:
            outcome = (True, fn())
        except Exception as exc:
            outcome = (False, exc)
        try:
            loop.call_soon_threadsafe(deliver, outcome)
        except RuntimeError:   # the loop closed: nobody waits
            pass

    threading.Thread(target=work, daemon=True).start()
    if not uninterruptible:
        return await future
    cancelled = False
    while not future.done():
        try:
            await asyncio.shield(future)
        except asyncio.CancelledError:
            cancelled = True
        except Exception:
            break
    if cancelled:
        raise asyncio.CancelledError
    return future.result()


async def _run_video(call, source, audio, realtime: bool):
    """Upstream's VideoCall.run in a task of its own, so that a hang-up cannot skip its clean-up.

    VideoCall.run shields its end-call only once its own body has ended; a cancel that lands in the unshielded waits
    before that skips it, and Muse keeps the call open. Kotlin closes the audio first and sends the hang-up a moment
    later, so that is the usual order. Therefore: until the call reads its source (it is still setting up, and a cancel
    ends that with the shielded clean-up), a hang-up cancels the task, once; after that the audio ends the call
    (``AndroidAudio.frames`` raises) and this waits for the clean-up, which upstream bounds by its cleanup_timeout.
    """
    task = asyncio.ensure_future(call.run(source, audio, realtime_input=realtime))
    cancelled = False
    while not task.done():
        try:
            await asyncio.wait({task})
        except asyncio.CancelledError:
            if not source.started and not cancelled:
                task.cancel()
            cancelled = True
    if cancelled:
        if not task.cancelled():
            task.exception()   # observed: it is not reported, the hang-up is
        raise asyncio.CancelledError
    return task.result()


class _VideoReport:
    """Tells the screen how many access units Muse has sent: at most once per VIDEO_EVENT_S, when it changed, and
    once more when the call ends if it changed since (D58), so that a short call is not taken for "no video"."""

    def __init__(self, call, listener) -> None:
        self._call, self._listener, self._last = call, listener, 0

    async def run(self) -> None:
        while True:
            await asyncio.sleep(VIDEO_EVENT_S)
            self.flush()

    def flush(self) -> None:
        frames = self._call.video_frames
        if frames != self._last:
            self._last = frames
            _emit(self._listener, {"type": "video", "frames": frames})


async def _announce_ready(call, listener) -> None:
    await call.ready.wait()
    _emit(listener, {"type": "state", "state": "ready"})


def _forward(listener, event) -> None:
    """Upstream VoiceEvents the call screen shows; reply audio (AudioChunk) and ResponseDone stay here."""
    if isinstance(event, ResponseStarted):
        message = {"type": "response", "response_id": event.response_id}
    elif isinstance(event, TranscriptDelta):
        message = {"type": "transcript", "response_id": event.response_id, "text": event.text}
    elif isinstance(event, TranscriptDone):
        message = {"type": "transcript_done", "response_id": event.response_id, "text": event.text}
    elif isinstance(event, Working):
        message = {"type": "working", "working": event.working}
    elif isinstance(event, PlaybackFlushed):
        message = {"type": "flushed"}
    else:
        return
    _emit(listener, message)


def _emit(listener, message: dict) -> None:
    if listener is None:
        return
    try:
        listener.onEvent(json.dumps(message))
    except Exception as exc:
        # The screen missing an event must not end the call.
        log.warning("call listener failed (%s)", type(exc).__name__)
