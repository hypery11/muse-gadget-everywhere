"""Pairing entry points, called from PairActivity on a worker thread.

Mirrors `musegadget pair` with the transport injected: on Debian that is the
BlueZ server, here it is the Kotlin GATT server. Pairing crypto, framing and
provisioning logic are upstream and untouched.
"""

from __future__ import annotations

import threading
import time

from androidtv.env import configure


def get_ble_name(files_dir: str) -> str:
    configure(files_dir)
    from musegadget import identity

    return identity.load_or_create().ble_name


def is_paired(files_dir: str) -> bool:
    configure(files_dir)
    from musegadget import config

    return config.load_json(config.PAIRING_FILE) is not None


def reset_pairing(files_dir: str) -> None:
    """Forget the Muse account binding, keep everything else.

    Same as upstream's ``cmd_unpair``: identity and SDK token survive, so the
    BLE name stays stable across re-pairs and no token re-import is needed.
    """
    configure(files_dir)
    from musegadget import config

    config.forget_owner()


def save_sdk_token(files_dir: str, token: str) -> None:
    configure(files_dir)
    from musegadget import config

    token = token.strip()
    if not token:
        raise ValueError("empty SDK token")
    # Validate against upstream's own shape (not a local copy): if the
    # shape ever changes we follow it, or fail loudly here per UPSTREAM.md.
    if not config._SDK_TOKEN.fullmatch(token):
        raise ValueError(
            f"SDK token has wrong shape ({len(token)} chars); "
            "copy it again from gadgets.muse.ai"
        )
    path = config.state_dir() / config.SDK_TOKEN_FILE
    config.state_dir().mkdir(mode=0o700, parents=True, exist_ok=True)
    import os
    import tempfile
    fd, temporary = tempfile.mkstemp(prefix=".sdk-token-", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as output:
            output.write(token)
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def get_sdk_token(files_dir: str) -> str | None:
    configure(files_dir)
    from musegadget import config
    return config.sdk_token()


class _TransportAdapter:
    """Bridge Chaquopy's Java conversion gap for chunked sends.

    Chaquopy cannot convert a Python ``list`` to ``java.util.List``, so a
    direct ``transport.send_packets(list)`` raises ``TypeError`` and every
    setup reply crashes. This adapter satisfies upstream's transport
    protocol by looping the native ``send_packet(bytes)`` instead; the
    stagger pacing mirrors ``CHUNK_STAGGER_S`` from ``ble_framing``.
    """

    def __init__(self, native) -> None:
        self._native = native

    def send_packets(self, packets) -> None:
        import logging

        from musegadget.ble_framing import CHUNK_STAGGER_S

        log = logging.getLogger("androidtv.pairing")
        packets = list(packets)
        for i, packet in enumerate(packets):
            if i:
                time.sleep(CHUNK_STAGGER_S)
            if not self._native.send_packet(bytes(packet)):
                log.warning("setup reply packet %d/%d dropped", i + 1, len(packets))

    def mtu(self) -> int:
        return int(self._native.mtu())

    def attach_controller(self, controller) -> None:
        class _BytesBoundary:
            """Convert Chaquopy jarray to real bytes before upstream sees it.

            Java hands RX values over as ``jarray('B')``. Bulk ``bytes()``
            conversion preserves every octet, but scalar indexing returns
            SIGNED values, so a chunked frame's magic ``0xFE`` reads as -2
            and upstream's ``packet[0] != CHUNK_MAGIC`` check misfires —
            every chunked inbound message dies as "invalid command JSON".
            Normalising here keeps upstream untouched.
            """

            def on_write(self, value) -> None:
                controller.on_write(bytes(value))

            def __getattr__(self, name):
                # on_disconnect and any future controller hooks pass through.
                return getattr(controller, name)

        self._native.attach_controller(_BytesBoundary())

    def disconnect(self, delay: float = 0.0) -> None:
        self._native.disconnect(float(delay))

    def shutdown(self) -> None:
        self._native.shutdown()


def run_pairing(transport, files_dir: str, sdk_token: str | None, timeout_s: int = 600,
                proxy: str = "", no_proxy: str = "") -> bool:
    """Open setup until the app pairs or the window closes. Blocking.

    The caller passes the proxy the service uses: the phone's last step waits
    for this device to check its new tokens with Muse.
    """
    import logging

    configure(files_dir, proxy=proxy, no_proxy=no_proxy)
    from musegadget import __version__, identity
    from musegadget.ble_setup import SetupController
    # Private, but a copy here would miss fields the SDK adds to the record, or fall behind on the network check.
    from musegadget.pair import FIRST_PROBE_WAIT_S, _SystemNetwork, _verify_and_save
    from musegadget.pairing import PairingSession

    log = logging.getLogger("androidtv.pairing")
    ident = identity.load_or_create()
    pairing = PairingSession(
        node_id=ident.setup_node_id,
        device_id=ident.device_id,
        mac=ident.mac,
        firmware_version=__version__,
        sdk_token=sdk_token,
    )
    completed = threading.Event()
    # The phone gives up on get_device_info after about 3 s, so setup reads a cached answer, not a live check.
    system_network = _SystemNetwork()
    native = transport
    transport = _TransportAdapter(transport)
    controller = SetupController(
        pairing=pairing,
        identity=ident,
        version=__version__,
        transport=transport,
        network=system_network,
        provision=lambda credentials, commit: _verify_and_save(
            credentials, commit, ident.setup_node_id, sdk_token),
        on_complete=completed.set,
    )
    window = threading.Timer(timeout_s, transport.shutdown)
    window.daemon = True
    try:
        # Before the phone can connect: the first answer decides what get_device_info says.
        system_network.start(FIRST_PROBE_WAIT_S)
        transport.attach_controller(controller)
        log.info("setup open for %ds", timeout_s)
        controller.start()
        window.start()
        deadline = time.monotonic() + timeout_s
        while not completed.wait(0.2):
            if not native.is_open() or time.monotonic() >= deadline:
                break
    finally:
        window.cancel()
        if completed.is_set():
            # Mirror upstream's 1.5s shutdown delay so the phone reads auth_ok
            # before we tear down the transport.
            time.sleep(1.5)
        controller.stop()
        system_network.stop()
    return completed.is_set()
