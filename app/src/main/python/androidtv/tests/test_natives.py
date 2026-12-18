"""Loading the wake word engine and Opus from the app's native library directory."""

from __future__ import annotations

import ctypes.util
import importlib
import os
import sys

import pytest

sys.path.insert(0, "vendor/muse-gadget-sdk/linux/src")
sys.path.insert(0, "app/src/main/python")

from androidtv import compat, natives  # noqa: E402


@pytest.fixture
def native_dir(tmp_path, monkeypatch):
    monkeypatch.setenv("MUSE_NATIVE_LIB_DIR", str(tmp_path))
    # install_native_hooks() writes os.environ directly. delenv(raising=False) records nothing
    # for a variable that is absent, so set it first: monkeypatch then restores the true original.
    monkeypatch.setenv("MUSE_WAKEWORD_LIBRARY", "placeholder")
    monkeypatch.delenv("MUSE_WAKEWORD_LIBRARY")
    return tmp_path


@pytest.fixture
def fresh_status(monkeypatch):
    monkeypatch.setattr(natives, "_results", {})


def test_find_library_opus_points_into_the_native_dir(native_dir):
    (native_dir / "libopus.so").write_bytes(b"x")
    assert ctypes.util.find_library("opus") == str(native_dir / "libopus.so")


def test_other_find_library_names_are_untouched(native_dir, monkeypatch):
    (native_dir / "libopus.so").write_bytes(b"x")
    seen = []
    monkeypatch.setattr(compat, "_original_find_library", lambda name: seen.append(name) or f"orig:{name}")
    assert ctypes.util.find_library("m") == "orig:m"
    assert ctypes.util.find_library("opusfile") == "orig:opusfile"
    assert seen == ["m", "opusfile"]


def test_find_library_opus_falls_back_when_the_file_is_missing(native_dir, monkeypatch):
    monkeypatch.setattr(compat, "_original_find_library", lambda name: f"orig:{name}")
    assert ctypes.util.find_library("opus") == "orig:opus"
    monkeypatch.delenv("MUSE_NATIVE_LIB_DIR")
    assert ctypes.util.find_library("opus") == "orig:opus"


def test_find_library_hook_does_not_wrap_itself_twice():
    hooked = ctypes.util.find_library
    compat.install_native_hooks()
    compat.install_native_hooks()
    assert ctypes.util.find_library is hooked
    importlib.reload(compat)
    assert not hasattr(compat._original_find_library, "_muse_original")
    assert ctypes.util.find_library._muse_original is compat._original_find_library


def test_wake_library_env_is_set_only_when_the_file_exists(native_dir):
    compat.install_native_hooks()
    assert "MUSE_WAKEWORD_LIBRARY" not in os.environ
    (native_dir / "libmuse_wakeword.so").write_bytes(b"x")
    compat.install_native_hooks()
    assert os.environ["MUSE_WAKEWORD_LIBRARY"] == str(native_dir / "libmuse_wakeword.so")


def test_wake_library_env_that_is_already_set_is_kept(native_dir, monkeypatch):
    (native_dir / "libmuse_wakeword.so").write_bytes(b"x")
    monkeypatch.setenv("MUSE_WAKEWORD_LIBRARY", "/somewhere/else.so")
    compat.install_native_hooks()
    assert os.environ["MUSE_WAKEWORD_LIBRARY"] == "/somewhere/else.so"


def test_missing_library_hides_the_feature_without_raising(native_dir, monkeypatch, fresh_status):
    monkeypatch.setenv("MUSE_WAKEWORD_LIBRARY", str(native_dir / "absent.so"))
    assert natives.wake_status() == {"ok": False, "error": "WakeWordUnavailableError"}


def test_missing_opus_reports_the_class_name_only(monkeypatch, fresh_status):
    from musegadget.rtc import opus

    monkeypatch.setattr(opus, "_lib", None)
    monkeypatch.setattr(opus.ctypes.util, "find_library", lambda name: None)
    monkeypatch.setattr(opus.ctypes, "CDLL", lambda name: (_ for _ in ()).throw(OSError("/secret/path: gone")))
    status = natives.opus_status()
    assert status == {"ok": False, "error": "OpusUnavailable"}


def test_loader_oserror_is_reported_as_a_class_name(monkeypatch, fresh_status):
    import musegadget.wakeword as wakeword

    def boom():
        raise OSError("/private/path: nope")

    monkeypatch.setattr(wakeword, "WakeWordDetector", boom)
    assert natives.wake_status() == {"ok": False, "error": "OSError"}


def test_status_is_cached_and_returns_independent_dicts(monkeypatch, fresh_status):
    import musegadget.wakeword as wakeword

    calls = []

    class Detector:
        def __init__(self):
            calls.append("open")

        def close(self):
            calls.append("close")

    monkeypatch.setattr(wakeword, "WakeWordDetector", Detector)
    first = natives.wake_status()
    first["ok"] = "tampered"
    assert natives.wake_status() == {"ok": True, "error": ""}
    assert calls == ["open", "close"]


def test_wake_status_does_not_leak_the_research_warning(monkeypatch, fresh_status):
    import warnings

    import musegadget.wakeword as wakeword

    class Detector:
        def __init__(self):
            warnings.warn("research", wakeword.ResearchWakeWordWarning)

        def close(self):
            pass

    monkeypatch.setattr(wakeword, "WakeWordDetector", Detector)
    with warnings.catch_warnings():
        warnings.simplefilter("error")
        assert natives.wake_status()["ok"] is True


def test_opus_status_loads_the_library(monkeypatch, fresh_status):
    from musegadget.rtc import opus

    called = []
    monkeypatch.setattr(opus, "ensure_available", lambda: called.append(1))
    assert natives.opus_status() == {"ok": True, "error": ""}
    assert called == [1]
