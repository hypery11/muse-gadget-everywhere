"""Android lifecycle adapter for upstream, with real status and graceful stop."""
from __future__ import annotations

import asyncio
import concurrent.futures
import json
import threading
import time
import uuid

_guard = threading.Lock()
_loop = None
_service = None
_runtime = None
_stop_requested = False


def prepare_start():
    global _stop_requested
    with _guard:
        _stop_requested = False


def stop():
    global _stop_requested
    with _guard:
        _stop_requested = True
        if _loop is not None and _service is not None:
            _loop.call_soon_threadsafe(_service.stop)


def invoke(command: str, params_json: str) -> str:
    with _guard:
        runtime = _runtime
    if runtime is None:
        return json.dumps({"ok": False, "error": "Start the gadget service first"})
    return json.dumps(runtime.run(command, json.loads(params_json)), allow_nan=False)


def _running():
    with _guard:
        return _loop, _service


def _live(service):
    """The registered session whose pairing is still the saved one (upstream's Service._routable)."""
    from musegadget import config
    session = service._current
    if session is None or session.registered_at is None or not config.pairing_is(service._owner):
        return None
    return session


def with_session(fn, timeout: float):
    """Run ``await fn(session)`` on the service loop with the live session, from any thread."""
    return with_service(lambda _service, session: fn(session), timeout)


def with_service(fn, timeout: float):
    """Like ``with_session``, but runs ``await fn(service, session)``."""
    loop, service = _running()
    if loop is None or service is None:
        raise ConnectionError("Not connected to Muse")

    async def call():
        session = _live(service)
        if session is None:
            raise ConnectionError("Not connected to Muse")
        return await fn(service, session)

    try:
        future = asyncio.run_coroutine_threadsafe(call(), loop)
    except RuntimeError:   # the loop closed as the service stopped
        raise ConnectionError("Not connected to Muse") from None
    try:
        return future.result(timeout)
    except concurrent.futures.TimeoutError:
        future.cancel()
        raise TimeoutError("The Muse did not answer in time") from None


def reconnect() -> bool:
    """Drop the live connection: the service loop connects and registers again. True if there was one."""
    loop, service = _running()
    if loop is None or service is None:
        return False

    async def drop():
        session = service._current
        ws = getattr(session, "_ws", None)
        if ws is None:
            return False
        # LinkSession has no public close(); ending its socket ends run() with CLOSED, so the loop reconnects.
        await ws.close()
        return True

    try:
        return asyncio.run_coroutine_threadsafe(drop(), loop).result(5)
    except (RuntimeError, concurrent.futures.TimeoutError):
        return False


class _Commands:
    """The runtime as the SDK's Service may use it: to list and run commands.

    The Service closes its executor when it stops, and one without release() also when the pairing goes. The
    runtime holds the device's own scenes and serves its buttons, so it outlives a pairing, and main() closes it.
    """

    def __init__(self, runtime) -> None:
        self._runtime = runtime
        self.account = runtime.account

    def specs(self, **device):
        return self._runtime.specs(**device)

    def run(self, command, params, timeout_ms=None):
        return self._runtime.run(command, params, timeout_ms)

    def release(self) -> None:
        """Another owner, or none: files stay in the workspace, and an unfinished one is overwritten by the next."""


def main(files_dir: str, cache_dir: str, display_name: str, native=None,
         proxy: str = "", no_proxy: str = "", app_version: str = "") -> None:
    from androidtv.env import adopt_pairing, configure
    configure(files_dir, cache_dir, proxy, no_proxy)
    from musegadget import __version__, config, error_report, identity
    from musegadget.service import Service
    from androidtv.compat import AndroidExecutor, android_account
    from androidtv.guide import GUIDE, MODEL_ID, MODEL_NAME
    from androidtv.runtime import Runtime

    adopt_pairing()
    from musegadget import commands as drop_in_commands
    drop_ins = drop_in_commands.load(config.commands_dir())
    runtime = Runtime(AndroidExecutor(android_account(files_dir), native, drop_ins), native)
    try:
        sdk_token = config.sdk_token()
    except ValueError:
        sdk_token = None
    service = Service(identity=identity.load_or_create(), executor=_Commands(runtime),
                      sdk_token=sdk_token, display_name=display_name,
                      model_id=MODEL_ID, model_name=MODEL_NAME, guide=GUIDE)
    if app_version:
        from androidtv.lifecycle import forget_run_from_another_version
        forget_run_from_another_version(app_version)
    try:
        with error_report.watch_run(__version__):
            asyncio.run(_serve(service, runtime))
    finally:
        runtime.close()


async def _serve(service, runtime):
    global _loop, _service, _runtime
    from musegadget import config
    with _guard:
        _loop, _service, _runtime = asyncio.get_running_loop(), service, runtime
        if _stop_requested:
            service.stop()
    server = None
    tasks = []
    try:
        server = await service.serve_local(config.socket_path())
        runtime.mqtt.start()
        tasks = [asyncio.create_task(_observe(service, runtime)),
                 asyncio.create_task(_tick(service, runtime)),
                 asyncio.create_task(runtime.home.watch(service._stop))]
        await service.run()
    finally:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        if server:
            server.close()
            await server.wait_closed()
        _update(runtime, "stopped")
        with _guard:
            _runtime, _service, _loop = None, None, None


def _update(runtime, state, registered_at=None):
    now = int(time.time())
    registered_at = registered_at or runtime.state.get("registered_at")
    runtime.state = {"state": state, "updated_at": now}
    if registered_at:
        runtime.state["registered_at"] = registered_at
    if runtime.native is not None:
        runtime.native.updateState(json.dumps(runtime.state))


async def _observe(service, runtime):
    from musegadget import config
    last_delivery = 0.0
    registered = None
    # The SDK accepts a human label, but Muse's chat endpoint requires a UUID.
    # Keep one stable side-chat per device across reconnects and app restarts.
    event_session = str(uuid.uuid5(uuid.NAMESPACE_URL, f"muse-gadget:{service.identity.node_id}:events"))
    while not service._stop.is_set():
        try:
            session = service._current
            if not config.load_json(config.PAIRING_FILE):
                state = "unpaired"
            elif session is not None and session.registered_at is not None:
                state = "connected"
            elif session is not None:
                state = "connecting"
            else:
                state = "reconnecting"
            fresh = None
            if state == "connected" and session is not registered:
                registered, fresh = session, int(time.time())
            _update(runtime, state, fresh)
            pending = runtime.store.pending()
            if pending and state == "connected" and time.monotonic() - last_delivery >= 5 and runtime.settings().get("notify_muse", False):
                last_delivery = time.monotonic()
                # Stable event ID lets the recipient recognize an ambiguous retry.
                # Network acknowledgements do not guarantee exactly-once delivery.
                message = json.dumps({"event_id": pending["id"], "type": pending["type"],
                                      "data": json.loads(pending["data"])})
                try:
                    reply = await session.send_chat(message, event_session)
                    accepted = bool(reply.get("ok"))
                    runtime.store.delivered(pending["id"], accepted,
                                            None if accepted else f"HTTP {reply.get('status', 'unknown')}")
                except Exception as exc:
                    runtime.store.delivered(pending["id"], False, type(exc).__name__)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            import logging
            logging.getLogger(__name__).warning("observer recovered from %s", type(exc).__name__)
        try:
            await asyncio.wait_for(service._stop.wait(), 1)
        except asyncio.TimeoutError:
            pass


async def _tick(service, runtime):
    while not service._stop.is_set():
        try:
            await asyncio.to_thread(runtime.tick)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            import logging
            logging.getLogger(__name__).warning("event worker recovered from %s", type(exc).__name__)
        try:
            await asyncio.wait_for(service._stop.wait(), 1)
        except asyncio.TimeoutError:
            pass
