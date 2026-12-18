"""Hey Muse: listen for the wake word, then run a voice call, as upstream's live wake loop does (cli.cmd_voice_call).

``run`` blocks on a worker thread until ``stop`` or an error that cannot be recovered from. Each round makes a new
upstream WakeWordInput over Kotlin's CallAudio (capture only); on a wake the CallAudio moves to its call phase
(``beginCall``: audio focus and the speaker), the call runs as its own task through ``voice._invoke``, and the
CallAudio goes back to listening (``endCall``). ``voice.hang_up`` ends only the call. One WakeWordDetector lives for
the whole run.

Nothing here logs audio, transcripts, tokens or node ids: logs and errors carry state changes and class names.
"""

from __future__ import annotations

import asyncio
import json
import logging
import threading
import warnings

# Applies the library-location hooks; must come before upstream's wakeword module loads.
from androidtv import natives  # noqa: F401
from musegadget import wakeword
from musegadget.wakeword_input import WakeWordInput

from androidtv import service, voice

log = logging.getLogger(__name__)

WAKE_SPEECH_TIMEOUT_S = 5.0   # upstream cli.WAKE_SPEECH_TIMEOUT: a wake that hears no speech ends its call
SENSITIVITIES = frozenset({"low", "default", "high"})
CONNECTED_CHECK_S = 2         # per wake; capture keeps queueing inside upstream's 5 s slack
FAILURE_PAUSE_S = 1.0         # after call_failed, so a failure that repeats at once is not a busy loop
DEFAULT_OPTIONS = {"sensitivity": "default", "full_duplex": False}
NO_CALL_AUDIO = "Couldn't start call audio"
LISTEN_POLL_S = 0.02          # while only the words are waited for, which is all day; CallAudio keeps 320 ms

STOPPED = {"ok": True, "reason": "stopped"}

_lock = threading.Lock()
_running = False
_stop_requested = False
_loop = None
_stop_event = None
_listening = False
_in_call = False        # from the wake event until the call is over: voice.hang_up is accepted
_hung = False
_call_task = None


class _NoCallAudio(Exception):
    pass


def run(audio, listener, options_json: str) -> str:
    """Listen for Hey Muse until ``stop``. Worker threads only; returns JSON."""
    global _running, _stop_requested
    try:
        options = _options(options_json)
    except (TypeError, ValueError):   # ValueError includes bad JSON
        return _error_name("ValueError")
    with _lock:
        if _running or not voice.claim(_hang_up):
            return _error_name("InProgress")
        _running, _stop_requested = True, False
    detector = None
    try:
        try:
            detector = _create_detector(options["sensitivity"])
        except Exception as exc:
            return _error(exc)
        with _lock:
            stopped = _stop_requested
        if stopped:   # stop() came while the detector was being created
            return _result(STOPPED)
        return _result(asyncio.run(_main(audio, listener, detector, options)))
    except Exception as exc:
        return _error(exc)
    finally:
        if detector is not None:
            try:
                detector.close()
            except Exception as exc:
                log.warning("could not close wake word detector (%s)", type(exc).__name__)
        with _lock:
            _running = _listening = _in_call = False
        voice.release()


def stop() -> bool:
    """Stop listening and end a call in progress (from any thread). False if nothing is running."""
    global _stop_requested
    with _lock:
        if not _running:
            return False
        _stop_requested = True
        loop, event = _loop, _stop_event
    if loop is not None:
        try:
            loop.call_soon_threadsafe(event.set)
        except RuntimeError:   # the loop just closed: the run is ending
            pass
    return True


def listening() -> bool:
    """True only while waiting for the wake word."""
    with _lock:
        return _listening


def _hang_up() -> bool:
    """voice.hang_up while this run owns the busy state: end the wake call only."""
    global _hung
    with _lock:
        if not _in_call:
            return False
        if _hung:
            return True
        _hung = True
        loop = _loop
    try:
        loop.call_soon_threadsafe(_cancel_call)
    except RuntimeError:   # the loop just closed
        pass
    return True


def _cancel_call() -> None:
    with _lock:
        task = _call_task
    if task is not None:
        task.cancel()


def _options(options_json: str) -> dict:
    options = json.loads(options_json)
    if not isinstance(options, dict) or set(options) - set(DEFAULT_OPTIONS):
        raise ValueError("unknown wake options")
    options = {**DEFAULT_OPTIONS, **options}
    if options["sensitivity"] not in SENSITIVITIES:   # also keeps a non-string out of the set test
        raise ValueError("sensitivity must be low, default or high")
    if not isinstance(options["full_duplex"], bool):
        raise ValueError("full_duplex must be true or false")
    return options


def _create_detector(sensitivity: str):
    # The settings screen already explains that Hey Muse is experimental (C5).
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", wakeword.ResearchWakeWordWarning)
        return wakeword.WakeWordDetector(sensitivity=sensitivity)


def _result(outcome: dict) -> str:
    return json.dumps(outcome)


def _error_name(name: str) -> str:
    log.warning("hey muse: %s", name)
    return json.dumps({"ok": False, "error": name})


def _error(exc: BaseException) -> str:
    return _error_name(type(exc).__name__)


def _failure(exc: BaseException) -> dict:
    return {"ok": False, "error": type(exc).__name__}


async def _main(audio, listener, detector, options) -> dict:
    global _loop, _stop_event, _listening, _in_call
    stop_event = asyncio.Event()
    with _lock:
        _loop, _stop_event = asyncio.get_running_loop(), stop_event
        if _stop_requested:
            stop_event.set()
    try:
        while True:
            if stop_event.is_set():
                return STOPPED
            source = voice.AndroidAudio(audio, LISTEN_POLL_S)
            wake_input = WakeWordInput(source.frames(), detector, realtime=True)
            try:
                final, pause = await _round(source, wake_input, listener, options, stop_event)
            finally:
                await wake_input.aclose()
            if final is not None:
                return final
            if pause and await _stopped_within(stop_event, FAILURE_PAUSE_S):
                return STOPPED
    except Exception as exc:
        # Kotlin may close the audio at the same moment as it stops: that is still a stop.
        if stop_event.is_set():
            return STOPPED
        log.warning("hey muse stopped: %s", type(exc).__name__)
        return _failure(exc)
    finally:
        with _lock:
            _loop = _stop_event = None
            _listening = _in_call = False


async def _stopped_within(stop_event: asyncio.Event, seconds: float) -> bool:
    try:
        await asyncio.wait_for(stop_event.wait(), seconds)
    except asyncio.TimeoutError:
        return False
    return True


async def _until_stop(task: asyncio.Task, stop_event: asyncio.Event) -> bool:
    """Wait for ``task``. On a stop, cancel it and wait until it is over (a call sends its end-call): True."""
    stopper = asyncio.ensure_future(stop_event.wait())
    try:
        await asyncio.wait({task, stopper}, return_when=asyncio.FIRST_COMPLETED)
    finally:
        stopper.cancel()
    if task.done():
        return False
    task.cancel()
    await asyncio.wait({task})
    if not task.cancelled():
        task.exception()   # seen: nobody else will read it
    return True


async def _round(source, wake_input, listener, options, stop_event):
    """One listening round and the call it may lead to. Returns (final result or None, pause before listening)."""
    global _listening
    with _lock:
        _listening = True
    voice._emit(listener, {"type": "listening"})
    log.info("hey muse: listening")
    waiting = asyncio.ensure_future(wake_input.wait())
    try:
        stopped = await _until_stop(waiting, stop_event)
    finally:
        with _lock:
            _listening = False
    if stopped:
        return STOPPED, False
    if not waiting.result():   # the capture ended without a wake
        raise voice.AudioStopped("audio capture ended")
    return await _wake_call(source, wake_input, listener, options, stop_event)


async def _wake_call(source, wake_input, listener, options, stop_event):
    global _in_call, _hung, _call_task
    with _lock:
        _in_call, _hung, _call_task = True, False, None
    source.poll_s = voice.FRAME_POLL_S   # the call goes on with the same capture
    try:
        log.info("hey muse: wake")
        voice._emit(listener, {"type": "wake"})
        state = {}
        task = asyncio.ensure_future(_call(source, wake_input, listener, options, state, stop_event))
        with _lock:
            _call_task = task   # a hang-up since the wake is cancelled by its callback, which runs after this
        await _until_stop(task, stop_event)
        with _lock:
            hung = _hung
        return _outcome(task, state.get("call"), hung, stop_event, listener, source._bridge)
    finally:
        with _lock:
            _in_call, _call_task = False, None


def _outcome(task, call, hung: bool, stop_event, listener, bridge):
    if stop_event.is_set():
        voice._emit(listener, {"type": "call_ended", "reason": "stopped"})
        return STOPPED, False
    # A call whose end-call was not confirmed may still be open: no second call after it. (cleanup_cancelled
    # alone is not that: upstream sets it when a hang-up reaches a clean-up that then completes.)
    unconfirmed = getattr(call, "cleanup_error", None)
    if unconfirmed is not None:
        _call_failed(listener, unconfirmed, f"The call failed ({type(unconfirmed).__name__})")
        return _failure(unconfirmed), False
    if task.cancelled():
        if hung:
            return _call_ended(listener, "hung_up"), False
        _call_failed(listener, asyncio.CancelledError())
        return None, True
    exc = task.exception()
    if exc is None:
        return _call_ended(listener, task.result()), False
    if isinstance(exc, voice.AudioStopped):
        if hung:   # Kotlin hangs up and then closes the audio at once
            return _call_ended(listener, "hung_up"), False
        if bridge.isActive():   # only the call phase ended (the speaker lost its focus): capture goes on
            _call_failed(listener, exc, voice.CALL_AUDIO_STOPPED)
            return None, True
        _call_failed(listener, exc)   # the capture is gone
        return _failure(exc), False
    _call_failed(listener, exc)
    return None, True


def _call_ended(listener, reason: str):
    log.info("hey muse: call ended: %s", reason)
    voice._emit(listener, {"type": "call_ended", "reason": reason})
    return None


def _call_failed(listener, exc: BaseException, text: str | None = None) -> None:
    log.warning("hey muse: call failed (%s)", type(exc).__name__)
    if text is None:
        text = NO_CALL_AUDIO if isinstance(exc, _NoCallAudio) else voice.error_text(exc)
    voice._emit(listener, {"type": "call_failed", "error": text})


async def _call(source, wake_input, listener, options, state, stop_event) -> str:
    """One wake call: the connection check, the CallAudio's call phase, then upstream's call."""
    voice._emit(listener, {"type": "state", "state": "connecting"})
    # Not on the loop: capture keeps queueing meanwhile. Before beginCall, so a wake without a connection never
    # takes audio focus from the TV's media.
    try:
        await _in_thread(lambda: service.with_session(voice._nothing, CONNECTED_CHECK_S))
    except Exception:
        raise voice._NotConnected from None
    began = False
    try:
        began = True   # endCall follows every started beginCall, which is waited for even when cancelled
        if not await _in_thread(source._bridge.beginCall, uninterruptible=True):
            raise _NoCallAudio
        call_options = {**voice.DEFAULT_OPTIONS, "full_duplex": options["full_duplex"]}
        return await voice._invoke(
            source, True, listener, call_options, source=wake_input,
            call_extra={"speech_timeout": WAKE_SPEECH_TIMEOUT_S, "speech_after_bytes": wake_input.preroll_bytes},
            on_call=lambda call: _call_made(call, state, stop_event))
    finally:
        if began:
            try:
                source._bridge.endCall()
            except Exception as exc:
                log.warning("could not end the call audio (%s)", type(exc).__name__)


def _call_made(call, state, stop_event) -> None:
    """Python 3.11's wait_for can swallow a cancel that arrives as its inner await finishes: a hang-up or stop
    that was asked for must not start the call."""
    state["call"] = call
    with _lock:
        hung = _hung
    if hung or stop_event.is_set():
        raise asyncio.CancelledError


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
