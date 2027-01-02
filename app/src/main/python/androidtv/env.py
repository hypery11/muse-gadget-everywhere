"""Shared app setup: state paths and logging, configured once.

Both the service and pairing entry points go through here so the state
directory layout and log format can't drift between them.
"""

from __future__ import annotations

import logging
import os
from pathlib import Path


def _set_proxy(proxy: str, no_proxy: str) -> None:
    """Point the SDK at the device's proxy, or forget one that was removed.

    The process outlives a service restart, so an empty value must clear what
    an earlier start set.
    """
    for names, value in ((("https_proxy", "http_proxy", "HTTPS_PROXY", "HTTP_PROXY"), proxy),
                         (("no_proxy", "NO_PROXY"), no_proxy)):
        for name in names:
            if value:
                os.environ[name] = value
            else:
                os.environ.pop(name, None)


def configure(files_dir: str, cache_dir: str | None = None,
              proxy: str | None = None, no_proxy: str = "") -> None:
    """``proxy`` is Android's, "" where it has none; None leaves what is set, which a running service may be using."""
    from androidtv import lifecycle
    lifecycle.tighten(files_dir)
    if proxy is not None:
        _set_proxy(proxy, no_proxy)
    state = os.path.join(files_dir, "musegadget")
    os.environ["MUSEGADGET_STATE_DIR"] = state
    # Unpairing empties a state directory the SDK made, and only drops the
    # pairing from one it didn't. Ours also holds the device's scenes.
    os.makedirs(state, mode=0o700, exist_ok=True)
    # The SDK compares ours with its own default, /var/lib/musegadget, and takes
    # the pairing for unreadable where Android refuses that look. Nothing is here.
    from musegadget import config
    config.DEFAULT_STATE_DIR = Path(files_dir, "musegadget-default")
    # Upstream-format custom commands. Only offered in developer mode, which
    # already allows system.run, so keeping them in the workspace adds no access.
    os.environ["MUSEGADGET_COMMANDS_DIR"] = os.path.join(files_dir, "workspace", "commands.d")
    # Chaquopy loads its CA list by patching SSLContext, so OpenSSL's default
    # paths name nothing. The SDK checks those paths and won't connect without one.
    bundle = os.path.join(files_dir, "chaquopy", "cacert.pem")
    if os.path.isfile(bundle):
        os.environ["SSL_CERT_FILE"] = bundle
    if cache_dir is not None:
        os.environ["MUSEGADGET_SOCKET"] = os.path.join(cache_dir, "musegadget.sock")
    if not logging.getLogger().handlers:
        logging.basicConfig(
            level=logging.INFO,
            format="%(asctime)s %(levelname)s %(name)s: %(message)s",
        )


def adopt_pairing() -> None:
    """Give a pairing saved by 0.1 to 0.3 the node id its tokens were issued for.

    Those releases always paired as "homelink-" plus the identity's suffix but
    didn't store it, and the SDK now refuses a pairing that doesn't name its id.
    """
    from musegadget import config, identity

    with config.owner_lock():
        saved = config.load_json(config.PAIRING_FILE)
        if saved is not None and "node_id" not in saved:
            saved["node_id"] = f"homelink-{identity.load_or_create().suffix}"
            config.save_json(config.PAIRING_FILE, saved)
