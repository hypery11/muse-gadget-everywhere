"""App-update bookkeeping for the state directory.

Installing an update kills the service without letting it end its run, which
upstream's crash record reads as an unclean exit. Reporting that to the Muse
would blame every update on a crash, so the first start of a new app build
forgets such a record.
"""
from __future__ import annotations

import logging
import os
import stat
from pathlib import Path

from musegadget import config, error_report

log = logging.getLogger(__name__)

VERSION_FILE = "android-app-version.json"


def forget_run_from_another_version(app_version: str, directory: Path | None = None) -> bool:
    """Drop the previous run's record if a different app build left it without a fault.

    A recorded fault is a real crash and a pending report is already decided, so both stay.
    ``app_version`` is an opaque string that changes with every install. True if a record was dropped.
    """
    with config.owner_lock(directory):
        marker = config.load_json(VERSION_FILE, directory) or {}
        forgot = False
        if marker.get("version") != app_version:
            record = config.load_json(error_report.RECORD_FILE, directory) or {}
            run = record.get("run")
            if isinstance(run, dict) and "fault" not in run:
                del record["run"]
                if record:
                    config.save_json(error_report.RECORD_FILE, record, directory)
                else:
                    config.delete_json(error_report.RECORD_FILE, directory)
                forgot = True
            config.save_json(VERSION_FILE, {"version": app_version}, directory)
        return forgot


def tighten(files_dir: str) -> None:
    """Make the app's data directory and the state directory owner-only, as earlier releases left them looser."""
    for path in (files_dir, os.path.join(files_dir, "musegadget")):
        try:
            if stat.S_IMODE(os.stat(path).st_mode) & 0o077:
                os.chmod(path, 0o700)
        except FileNotFoundError:
            pass
        except OSError as exc:
            log.warning("could not tighten a directory: %s", type(exc).__name__)
