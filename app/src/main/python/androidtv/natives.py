"""Whether the native libraries load on this device.

Hey Muse needs libmuse_wakeword.so and video calls need libopus.so. A feature
whose library does not load is hidden (and listed in diagnostics), so each
status really loads its library. Results are cached; only the class name of a
failure is reported, never a path or a message.
"""

from __future__ import annotations

import threading
import warnings

# Applies the library-location hooks; must come before upstream's wakeword and rtc modules load.
from androidtv import compat  # noqa: F401

_lock = threading.Lock()
_results: dict[str, dict] = {}


def _status(key: str, probe) -> dict:
    with _lock:
        if key not in _results:
            try:
                probe()
                _results[key] = {"ok": True, "error": ""}
            except Exception as exc:
                _results[key] = {"ok": False, "error": type(exc).__name__}
        return dict(_results[key])


def _probe_wake() -> None:
    from musegadget import wakeword

    with warnings.catch_warnings():
        warnings.simplefilter("ignore", wakeword.ResearchWakeWordWarning)
        wakeword.WakeWordDetector().close()


def _probe_opus() -> None:
    from musegadget.rtc import opus

    opus.ensure_available()


def wake_status() -> dict:
    """{"ok": bool, "error": class name or ""} for the Hey Muse engine."""
    return _status("wake", _probe_wake)


def opus_status() -> dict:
    """{"ok": bool, "error": class name or ""} for Opus (video calls)."""
    return _status("opus", _probe_opus)
