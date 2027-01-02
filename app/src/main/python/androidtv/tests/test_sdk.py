"""The overlay against the real SDK: its fake Muse VM and fake phone on the other end.

The rest of the suite tests the overlay alone, so an SDK bump could pass it and
still not start, connect or pair. These drive the two entry points Kotlin calls.
"""
import asyncio
import base64
import datetime
import functools
import json
import os
import re
import sys
import threading
import time
from pathlib import Path

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

sys.path.insert(0, str(Path(__file__).resolve().parents[6] / "vendor/muse-gadget-sdk/linux/tests"))

import test_pairing as phone  # noqa: E402  (the SDK's phone side)
from test_link_client import FakeVm, Pipe  # noqa: E402  (the SDK's Muse VM)

from musegadget import config, identity, muse_api, tls  # noqa: E402

TOKEN = "mgst_" + "A" * 43
VM = {"vm_id": "vm1", "vm_name": "vm1", "vm_auth_token": "t", "is_default": True}


def ca_bundle() -> bytes:
    key, name = ec.generate_private_key(ec.SECP256R1()), x509.Name(
        [x509.NameAttribute(x509.NameOID.COMMON_NAME, "Test root")])
    now = datetime.datetime(2026, 1, 1)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
            .serial_number(1).not_valid_before(now).not_valid_after(now + datetime.timedelta(days=3650))
            .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
            .sign(key, hashes.SHA256()))
    return cert.public_bytes(serialization.Encoding.PEM)


@pytest.fixture
def files(tmp_path, monkeypatch):
    """An app files directory as Chaquopy leaves it, with no CA list outside it."""
    for name in ("MUSEGADGET_STATE_DIR", "MUSEGADGET_SOCKET", "SSL_CERT_FILE"):
        monkeypatch.setenv(name, "")   # configure() sets these: restore them afterwards
    monkeypatch.delenv("MUSEGADGET_SDK_TOKEN", raising=False)
    monkeypatch.setenv("SSL_CERT_FILE", str(tmp_path / "missing.pem"))
    monkeypatch.setenv("SSL_CERT_DIR", str(tmp_path / "missing"))
    monkeypatch.setattr(tls, "_context", None)
    monkeypatch.setattr(muse_api, "fetch_vms_with_status", lambda *a, **k: ([VM], 200))
    files = tmp_path / "files"
    (files / "chaquopy").mkdir(parents=True)
    (files / "chaquopy" / "cacert.pem").write_bytes(ca_bundle())
    return files


def earlier_pairing(files) -> dict:
    """What 0.1 to 0.3 saved: no node id, for tokens issued to homelink-<suffix>."""
    state = files / "musegadget"
    state.mkdir(mode=0o700)
    (state / "identity.json").write_text('{"mac": "02:00:00:00:00:01"}')
    record = {"access_token": "a", "refresh_token": "r", "token_type": "device", "username": "u",
              "api_url": "", "api_url_v2": "", "noise_host": "", "access_token_saved_at": int(time.time())}
    (state / "pairing.json").write_text(json.dumps(record))
    return record


def serve(files, tmp_path, monkeypatch, talk, again=None):
    """Run the service entry point with ``talk(vm, request, register)`` as the Muse it reaches.

    With ``again``, the service may connect a second time: that connection is
    answered by ``again(vm, request, register)`` and ends the run, and the
    first connection leaves the service running when ``talk`` returns.
    """
    from androidtv import service
    from musegadget import service as sdk_service

    outcome = []
    connections = []

    async def connect(_url, _headers):
        number = len(connections)
        connections.append(number)
        device, muse = asyncio.Queue(), asyncio.Queue()
        vm = FakeVm(Pipe(muse, device))

        async def scenario():
            failed = False
            try:
                await vm.handshake()
                request = await vm.accept_control_stream()
                register = await vm.next_message()
                await vm.send_message({"type": "res", "id": register["id"], "ok": True})
                if number == 0:
                    outcome.append(await talk(vm, request, register["params"]))
                else:
                    await again(vm, request, register["params"])
            except Exception as exc:
                outcome.append(exc)
                failed = True
            finally:
                if again is None or number != 0 or failed:
                    service.stop()

        connect.task = asyncio.ensure_future(scenario())
        return Pipe(device, muse)

    monkeypatch.setattr(sdk_service, "LinkSession", functools.partial(sdk_service.LinkSession, connect=connect))
    service.prepare_start()
    watchdog = threading.Timer(15, service.stop)
    watchdog.start()
    try:
        # Unix socket paths are short on macOS, and pytest's directories aren't.
        monkeypatch.chdir(tmp_path)
        service.main(str(files), ".", "Test TV")
    finally:
        watchdog.cancel()
    assert outcome, "the service never registered with the Muse"
    if isinstance(outcome[0], Exception):
        raise outcome[0]
    return outcome[0]


def test_a_pairing_from_an_earlier_release_connects_and_runs_commands(files, tmp_path, monkeypatch):
    earlier_pairing(files)

    async def talk(vm, request, device):
        await vm.send_message({"method": "link.invoke", "id": "1", "command": "file.write", "params": {
            "path": "hello.txt", "data_b64": "aGk=", "offset": 0, "final": True}})
        wrote = await asyncio.wait_for(vm.next_message(), 5)
        await vm.send_message({"method": "link.invoke", "id": "2", "command": "system.run",
                               "params": {"command": "id"}})
        return request.value.path, device, wrote, await asyncio.wait_for(vm.next_message(), 5)

    path, device, wrote, shell = serve(files, tmp_path, monkeypatch, talk)
    assert path == "/api/gadget/control"
    assert device["node_id"] == "homelink-000001"
    assert device["display_name"] == "Test TV"
    assert wrote["ok"], wrote
    assert (files / "workspace" / "hello.txt").read_text() == "hi"
    assert not shell["ok"]


def test_a_file_sent_in_chunks_arrives_whole(files, tmp_path, monkeypatch):
    earlier_pairing(files)
    chunks = [b"a" * 65536, b"b" * 65536, b"end"]

    async def talk(vm, _request, _device):
        answers, offset = [], 0
        for number, chunk in enumerate(chunks):
            await vm.send_message({"method": "link.invoke", "id": str(number), "command": "file.write", "params": {
                "path": "notes/long.txt", "create_parents": True, "offset": offset,
                "data_b64": base64.b64encode(chunk).decode(), "final": chunk is chunks[-1]}})
            answers.append(await asyncio.wait_for(vm.next_message(), 5))
            offset += len(chunk)
        return answers

    answers = serve(files, tmp_path, monkeypatch, talk)
    assert [a["ok"] for a in answers] == [True, True, True], answers
    assert answers[-1]["payload"]["complete"] is True
    assert (files / "workspace" / "notes" / "long.txt").read_bytes() == b"".join(chunks)


def test_removing_the_device_in_muse_leaves_its_own_scenes_and_buttons_working(files, tmp_path, monkeypatch):
    """The SDK lets go of the last owner's work; the runtime belongs to the device and stays open for the next one."""
    from androidtv import service
    from musegadget import service as sdk_service

    monkeypatch.setattr(sdk_service, "UNPAIRED_POLL_S", 0.1)
    earlier_pairing(files)
    local = []

    def press(command, params):
        return json.loads(service.invoke(command, json.dumps(params)))

    async def talk(vm, _request, _device):
        await registered(service)
        await vm.send_message({"type": "event", "event": "link.unpaired"})
        for _ in range(100):
            if config.load_json(config.PAIRING_FILE) is None:
                break
            await asyncio.sleep(0.05)
        await asyncio.sleep(0.5)   # past the SDK's own hand-over
        local.append(config.load_json(config.PAIRING_FILE))
        local.append(await asyncio.to_thread(press, "automation.put", {"id": "welcome", "actions": [
            {"command": "speech.stop", "params": {}}]}))
        config.save_pairing({"access_token": "b", "refresh_token": "s", "node_id": "gadget-000001",
                             "access_token_saved_at": int(time.time())})   # someone pairs it again

    async def again(vm, _request, params):
        await vm.send_message({"method": "link.invoke", "id": "1", "command": "automation.list", "params": {}})
        local.append((params["node_id"], await asyncio.wait_for(vm.next_message(), 5)))

    serve(files, tmp_path, monkeypatch, talk, again)
    gone, put, (node_id, scenes) = local
    assert gone is None
    assert put["ok"], put
    assert node_id == "gadget-000001"
    assert scenes["ok"] and "welcome" in json.dumps(scenes["payload"]), scenes


def test_the_runtime_closes_once_and_only_after_the_service_has_ended(files, tmp_path, monkeypatch):
    from androidtv import service
    from androidtv.runtime import Runtime

    earlier_pairing(files)
    closed, close = [], Runtime.close

    def watched(runtime):
        closed.append(service._service)
        close(runtime)

    monkeypatch.setattr(Runtime, "close", watched)

    async def talk(_vm, _request, device):
        return device

    serve(files, tmp_path, monkeypatch, talk)
    assert closed == [None]


@pytest.mark.skipif(os.geteuid() == 0, reason="root may look everywhere")
def test_a_system_that_hides_the_sdks_own_directory_keeps_its_pairing(files, tmp_path, monkeypatch):
    from androidtv.env import adopt_pairing, configure

    hidden = tmp_path / "var"
    hidden.mkdir()
    monkeypatch.setattr(config, "DEFAULT_STATE_DIR", hidden / "lib" / "musegadget")
    hidden.chmod(0)
    try:
        earlier_pairing(files)
        configure(str(files))
        adopt_pairing()
        assert config.pairing_state()[0] == config.VALID
        config.save_pairing({"access_token": "b", "refresh_token": "s", "node_id": "gadget-000001"})
        assert config.pairing_state()[0] == config.VALID
        config.forget_owner()
        assert config.pairing_state()[0] == config.GONE
    finally:
        hidden.chmod(0o700)


def test_it_describes_an_android_device(files, tmp_path, monkeypatch):
    earlier_pairing(files)

    async def talk(vm, _request, device):
        await vm.send_message({"method": "link.invoke", "id": "1", "command": "device.guide", "params": {}})
        return device, await asyncio.wait_for(vm.next_message(), 5)

    device, answer = serve(files, tmp_path, monkeypatch, talk)
    commands = set(device["commands_v2"])
    assert {"screen.show", "media.play", "tv.launch", "device.guide"} <= commands
    assert "system.run" not in commands
    assert device["model_id"] == "gadget-everywhere-android"
    assert device["metadata"] == {"model_name": "Android device"}
    guide = answer["payload"]["guide"]
    assert guide.startswith("# Android device")
    named = {name for name in re.findall(r"`([a-z]+\.[a-z]+)`", guide)}
    assert named and named <= commands | {"system.run"}
    assert "`event_id`" in guide   # an event can be sent again; Muse should act on it once


def test_an_earlier_pairing_keeps_its_tokens_and_a_new_one_keeps_its_id(files):
    from androidtv.env import adopt_pairing, configure

    saved = earlier_pairing(files)
    configure(str(files))
    adopt_pairing()
    adopted = config.load_json(config.PAIRING_FILE)
    assert adopted == {**saved, "node_id": "homelink-000001"}
    assert config.pairing_problem(adopted) is None

    config.save_json(config.PAIRING_FILE, {**saved, "node_id": "gadget-000001"})
    adopt_pairing()
    assert config.load_json(config.PAIRING_FILE)["node_id"] == "gadget-000001"

    config.delete_json(config.PAIRING_FILE)
    adopt_pairing()
    assert config.load_json(config.PAIRING_FILE) is None


def test_the_packaged_ca_list_is_the_trust_store(files):
    from androidtv.env import configure

    assert tls.check_trust_store() is None
    configure(str(files))
    assert tls.check_trust_store() == []


class NativeTransport:
    """The Kotlin GATT server, with the SDK's simulated phone connected to it."""

    def __init__(self, vector, provision):
        self.phone, self.vector, self.provision = phone.Mobile(vector), vector, provision
        self.replies, self.open = [], True
        self.started = time.monotonic()
        self.device_info_after_s = None
        from musegadget.ble_framing import ChunkAssembler
        self.assembler = ChunkAssembler()

    def attach_controller(self, controller):
        self.controller = controller
        threading.Thread(target=self._pair, daemon=True).start()

    def _write(self, message):
        from musegadget.ble_framing import encode_chunks
        for packet in encode_chunks(json.dumps(message).encode(), self.mtu()):
            self.controller.on_write(packet)

    def _pair(self):
        time.sleep(0.05)
        self._write({"action": "get_device_info"})
        self._write(phone.hello(self.vector))
        self._write(phone.client_finished_record(self.vector))
        self.phone.tx_counter = 1
        self._write(self.phone.seal(self.provision))

    def send_packet(self, packet):
        message = self.assembler.feed(packet)
        if message is not None:
            self.replies.append(json.loads(message))
            if self.device_info_after_s is None and self.replies[-1].get("type") == "device_info":
                self.device_info_after_s = time.monotonic() - self.started
        return True

    def statuses(self):
        opened = [self.phone.open(m) for m in self.replies if m.get("type") == "pairing_encrypted"]
        return [m for m in opened if m["type"] == "status"]

    def mtu(self):
        return 185

    def is_open(self):
        return self.open

    def shutdown(self):
        self.open = False

    def disconnect(self, _delay):
        pass


def pair(files, monkeypatch, online=lambda: True, **network_settings):
    """Pair through the entry point Kotlin calls, with the SDK's published handshake."""
    import musegadget
    from musegadget import ble_setup, network, pairing as sdk_pairing
    from androidtv.pairing import run_pairing

    vector = phone.APP_GADGET
    (files / "musegadget").mkdir(mode=0o700, exist_ok=True)
    (files / "musegadget" / "identity.json").write_text(json.dumps({"mac": vector["mac"]}))
    key = ec.derive_private_key(int(vector["device_private_scalar_hex"], 16), ec.SECP256R1())
    # The vector fixes what a real device draws at random.
    monkeypatch.setattr(sdk_pairing, "PairingSession", functools.partial(
        sdk_pairing.PairingSession, generate_key=lambda: key,
        random_bytes=lambda _n: phone.unb64(vector["device_nonce"])))
    monkeypatch.setattr(musegadget, "__version__", vector["firmware_version"])
    monkeypatch.setattr(network, "is_online", lambda *a, **k: online())
    native = NativeTransport(vector, {
        "action": "provision_v2", "ssid": "Home", "password": "", "access_token": "device-access",
        "refresh_token": "device-refresh", "token_type": "device", "username": "someone",
        "api_url": "https://hatch-api.meta.ai", "api_url_v2": "https://api.muse.ai",
        "noise_host": "hatch.metaaivm.com", "preferred_vm_id": "vm-7"})
    assert run_pairing(native, str(files), TOKEN, timeout_s=10, **network_settings), native.statuses()
    return native


def test_pairing_with_the_phone_saves_what_the_service_needs(files, monkeypatch):
    native = pair(files, monkeypatch)
    info = next(m for m in native.replies if m["type"] == "device_info")
    assert info["node_id"] == "gadget-000001"
    statuses = native.statuses()
    assert statuses[0]["sdk_token"] == TOKEN
    assert statuses[-1]["status"] == "auth_ok"

    saved = config.load_json(config.PAIRING_FILE)
    assert config.pairing_problem(saved) is None
    assert (saved["access_token"], saved["refresh_token"]) == ("device-access", "device-refresh")
    assert saved["node_id"] == "gadget-000001"
    assert saved["preferred_vm_id"] == "vm-7"
    assert saved["sdk_token_hint"] == config.sdk_token_hint(TOKEN)
    assert identity.load_or_create().node_id == "gadget-000001"


@pytest.fixture
def proxy_names(monkeypatch):
    for name in ("https_proxy", "http_proxy", "HTTPS_PROXY", "HTTP_PROXY", "no_proxy", "NO_PROXY"):
        monkeypatch.setenv(name, "")   # configure() sets these: restore them afterwards


def test_pairing_goes_through_the_proxy_android_has(files, monkeypatch, proxy_names):
    """Where Muse is only reachable through the proxy, a check that passes it by ends setup at the phone's last step."""
    from musegadget import network

    used = {}

    def fetch(*_args, **_kwargs):
        used["token check"] = network.api_proxy()
        return [VM], 200

    def online():
        used["network check"] = network.api_proxy()
        return True

    monkeypatch.setattr(muse_api, "fetch_vms_with_status", fetch)
    pair(files, monkeypatch, online=online, proxy="http://proxy.test:8080", no_proxy="localhost")
    assert used == {"network check": "http://proxy.test:8080", "token check": "http://proxy.test:8080"}
    assert os.environ["no_proxy"] == "localhost"


def test_the_pair_screen_leaves_a_running_service_its_proxy(files, proxy_names):
    from androidtv import pairing
    from androidtv.env import configure
    from musegadget import network

    configure(str(files), proxy="http://proxy.test:8080")   # the service, in the same process
    for look in (pairing.get_ble_name, pairing.is_paired, pairing.get_sdk_token, pairing.reset_pairing,
                 lambda directory: pairing.save_sdk_token(directory, TOKEN)):
        look(str(files))
        assert network.api_proxy() == "http://proxy.test:8080"


def test_a_slow_network_check_does_not_hold_up_device_info(files, monkeypatch):
    # The check takes 4 s; the phone gives up on device_info after about 3.4 s.
    native = pair(files, monkeypatch, online=lambda: time.sleep(4) or True)
    # Measured from the call of run_pairing, so the phone may connect before the probe's first wait ends.
    assert native.device_info_after_s < 3


def test_scenes_outlive_pairing_again_and_resetting(files, monkeypatch):
    """The SDK empties a state directory it made itself; scenes belong to the device."""
    from androidtv.compat import AndroidExecutor, android_account
    from androidtv.pairing import get_ble_name, reset_pairing
    from androidtv.runtime import Runtime

    get_ble_name(str(files))   # what a fresh install does first: the pairing screen
    runtime = Runtime(AndroidExecutor(android_account(str(files))))
    try:
        assert runtime.run("automation.put", {"id": "welcome", "actions": [
            {"command": "speech.stop", "params": {}}]})["ok"]
    finally:
        runtime.close()

    def scenes():
        reopened = Runtime(AndroidExecutor(android_account(str(files))))
        try:
            return [rule["id"] for rule in reopened.store.rules()]
        finally:
            reopened.close()

    pair(files, monkeypatch)
    assert scenes() == ["welcome"]
    reset_pairing(str(files))
    assert config.load_json(config.PAIRING_FILE) is None
    assert scenes() == ["welcome"]


def test_resetting_during_a_token_rotation_stays_reset(files, monkeypatch):
    from androidtv.pairing import reset_pairing
    from musegadget.service import Service

    earlier_pairing(files)
    from androidtv.env import adopt_pairing, configure
    configure(str(files))
    adopt_pairing()

    def rotate(*_args):
        reset_pairing(str(files))   # the user removes the pairing while the request is out
        return {"access_token": "new", "refresh_token": "new"}, 200

    monkeypatch.setattr(muse_api, "refresh_device_token", rotate)
    from androidtv.compat import AndroidExecutor, android_account
    service = Service(identity.load_or_create(), AndroidExecutor(android_account(str(files))))
    asyncio.run(service._maybe_refresh(config.load_json(config.PAIRING_FILE), force=True))
    assert config.load_json(config.PAIRING_FILE) is None


def test_a_stop_during_a_token_rotation_keeps_the_new_tokens(files, tmp_path, monkeypatch):
    """The stop waits for the request only so long (8 s upstream), and the rotation saves its pair on its own."""
    from androidtv import service
    from androidtv.env import adopt_pairing, configure

    record = earlier_pairing(files)
    record["access_token_saved_at"] = int(time.time()) - 4 * 3600   # due for a rotation
    (files / "musegadget" / "pairing.json").write_text(json.dumps(record))
    configure(str(files))
    adopt_pairing()
    asked = threading.Event()

    def refresh(*_args):
        asked.set()
        time.sleep(11)   # the answer comes well after the stop
        return {"access_token": "new-access", "refresh_token": "new-refresh"}, 200

    monkeypatch.setattr(muse_api, "refresh_device_token", refresh)
    service.prepare_start()
    monkeypatch.chdir(tmp_path)
    runner = threading.Thread(target=service.main, args=(str(files), ".", "Test TV"), daemon=True)
    runner.start()
    assert asked.wait(10), "the service never asked for new tokens"
    stopped_at = time.monotonic()
    service.stop()
    runner.join(15)
    assert not runner.is_alive()
    assert time.monotonic() - stopped_at < 10   # it didn't wait out the whole request

    journal = config.state_dir() / ".rotation.json"
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline and journal.exists():
        time.sleep(0.1)
    assert config.load_json(config.PAIRING_FILE)["refresh_token"] == "new-refresh"
    assert not journal.exists()


def test_a_crash_is_reported_once_on_the_next_connection(files, tmp_path, monkeypatch):
    earlier_pairing(files)
    from androidtv import service

    async def explode(_service, _runtime):
        raise RuntimeError("boom")

    with monkeypatch.context() as patch:
        patch.setattr(service, "_serve", explode)
        service.prepare_start()
        patch.chdir(tmp_path)
        with pytest.raises(RuntimeError, match="boom"):
            service.main(str(files), ".", "Test TV")

    async def collect(vm, _request, _device):
        seen = []
        try:
            while True:
                seen.append(await asyncio.wait_for(vm.next_message(), 3))
        except asyncio.TimeoutError:
            return seen

    def reports(messages):
        return [m for m in messages if "link.error_report" in (m.get("method"), m.get("type"))]

    second = reports(serve(files, tmp_path, monkeypatch, collect))
    assert len(second) == 1
    assert second[0]["report"]["kind"] == "crash"
    assert second[0]["report"]["fault"]["cause"] == "RuntimeError"
    assert "boom" not in json.dumps(second[0])
    assert reports(serve(files, tmp_path, monkeypatch, collect)) == []


async def registered(service):
    """Wait until the live session has registered with the fake Muse."""
    for _ in range(100):
        session = service._service._current if service._service else None
        if session is not None and session.registered_at is not None:
            return
        await asyncio.sleep(0.05)
    raise AssertionError("the session never registered")


def test_with_session_runs_on_the_registered_session(files, tmp_path, monkeypatch):
    earlier_pairing(files)
    from androidtv import service
    from musegadget.noise import ApplicationResponse, ServiceFrame

    async def talk(vm, _request, _device):
        await registered(service)
        for _ in range(60):   # the observer notes it within a second
            if "registered_at" in service._runtime.state:
                break
            await asyncio.sleep(0.05)
        assert isinstance(service._runtime.state["registered_at"], int)
        call = asyncio.ensure_future(asyncio.to_thread(
            service.with_session, lambda session: session.request("GET", "/ping"), 5))
        frame = await asyncio.wait_for(vm.next_frame(), 5)
        assert frame.value.path == "/ping"
        await vm.send_frame(ServiceFrame.response(frame.stream_id, ApplicationResponse(
            status=200, body=b'{"pong": true}', end_body=True)))
        return await asyncio.wait_for(call, 5)

    reply = serve(files, tmp_path, monkeypatch, talk)
    assert reply["ok"] and reply["status"] == 200
    assert reply["response"] == {"pong": True}


def test_with_session_without_a_session_fails_fast():
    from androidtv import service
    started = time.monotonic()
    with pytest.raises(ConnectionError, match="Not connected to Muse"):
        service.with_session(lambda session: session.request("GET", "/ping"), 5)
    assert time.monotonic() - started < 1
    assert service.reconnect() is False


def test_reconnect_registers_again(files, tmp_path, monkeypatch):
    earlier_pairing(files)
    from androidtv import service
    second = []

    async def talk(vm, _request, _device):
        await registered(service)
        assert await asyncio.to_thread(service.reconnect) is True
        with pytest.raises(ConnectionError):
            while True:   # the Muse sees the device hang up
                await asyncio.wait_for(vm.ws.recv(), 5)
        await vm.ws.close()

    async def again(vm, _request, params):
        second.append(params)

    serve(files, tmp_path, monkeypatch, talk, again)
    assert len(second) == 1 and second[0]["node_id"] == "homelink-000001"


def test_drop_ins_reach_the_registration_in_developer_mode(files, tmp_path, monkeypatch):
    import json

    class Developer:
        def settings(self):
            return json.dumps({"developer": True})

        def drainEvents(self):
            return "[]"

        def __getattr__(self, name):   # state and observer callbacks the app would receive
            return lambda *a, **k: "{}"

    earlier_pairing(files)
    commands_dir = files / "workspace" / "commands.d"
    commands_dir.mkdir(parents=True)
    (commands_dir / "pump.set.json").write_text(json.dumps({
        "description": "Switch the garden pump on or off.", "exec": ["/bin/cat"],
        "required": {"on": {"type": "boolean", "description": "true for on."}}}))

    async def talk(vm, _request, device):
        return device

    from androidtv import service
    original = service.main
    monkeypatch.setattr(service, "main", lambda *a, **k: original(*a, native=Developer(), **k))
    device = serve(files, tmp_path, monkeypatch, talk)
    assert "pump.set" in device["commands_v2"]
    assert "system.run" in device["commands_v2"]
