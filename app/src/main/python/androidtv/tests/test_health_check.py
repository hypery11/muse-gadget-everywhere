"""The on-device health check: ordering, redaction, clock and proxy handling."""
import json
import os
import socket
import threading
import time
from email.utils import formatdate
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from androidtv import doctor, env
from musegadget import config, network

PROXY_VARS = ("https_proxy", "http_proxy", "HTTPS_PROXY", "HTTP_PROXY", "no_proxy", "NO_PROXY")
SDK = "mgst_" + "A" * 43


@pytest.fixture
def files(tmp_path, monkeypatch):
    for name in PROXY_VARS + ("MUSEGADGET_SDK_TOKEN",):
        monkeypatch.delenv(name, raising=False)
    monkeypatch.setenv("MUSEGADGET_STATE_DIR", "")
    monkeypatch.setenv("MUSEGADGET_SOCKET", "")
    monkeypatch.setenv("SSL_CERT_FILE", "")
    env.configure(str(tmp_path))
    yield tmp_path
    for name in PROXY_VARS:
        os.environ.pop(name, None)


@pytest.fixture
def offline(monkeypatch):
    """No test reaches the internet: the clock and the TCP probe are stubbed."""
    monkeypatch.setattr(doctor, "check_clock", lambda api_root=None: doctor._check("Clock", "ok", "fine"))
    monkeypatch.setattr(network, "is_online", lambda timeout=5.0: True)


def by_name(checks, name):
    return next(c for c in checks if c["name"] == name)


def pair(files, **extra):
    saved = {"access_token": "ACCESS-CANARY", "refresh_token": "REFRESH-CANARY",
             "node_id": "gadget-abcdef123456", **extra}
    (files / "musegadget" / config.PAIRING_FILE).write_text(json.dumps(saved))
    (files / "musegadget" / config.SDK_TOKEN_FILE).write_text(SDK)


def test_report_never_contains_secrets(files, offline):
    pair(files)
    state = {"state": "connected", "note": SDK}
    android = [{"name": "Link", "status": "warn",
                "detail": f"token {SDK} node gadget-abcdef123456 ACCESS-CANARY", "next": "REFRESH-CANARY"}]
    text = doctor.report(doctor.diagnose(android, state), "1.0")
    for canary in (SDK, "ACCESS-CANARY", "REFRESH-CANARY", "abcdef123456"):
        assert canary not in text
    assert "123456" in text


def test_missing_pairing_is_a_fail_with_a_next_step(files, offline):
    checks = doctor.diagnose([], {"state": "unpaired"})
    pairing = checks[0]
    assert pairing["status"] == "fail" and pairing["next"]
    assert [c["name"] for c in checks[:6]] == [
        "Pairing", "SDK token", "Service", "Network", "Root CAs", "Clock"]


def test_android_checks_come_last_and_pass_through(files, offline):
    pac = {"name": "proxy", "status": "warn", "detail": "PAC script", "next": "Use a manual proxy."}
    checks = doctor.diagnose([pac], {"state": "connected"})
    assert checks[-1] == pac


def test_pac_proxy_is_reported_as_unsupported(files, offline):
    pac = {"name": "proxy", "status": "warn", "detail": "A PAC proxy is not supported.", "next": "Use a manual proxy."}
    assert by_name(doctor.diagnose([pac], {}), "proxy") == pac


def serve_date(offset):
    class Handler(BaseHTTPRequestHandler):
        def do_HEAD(self):
            self.send_response_only(200)
            self.send_header("Date", formatdate(time.time() + offset, usegmt=True))
            self.end_headers()

        def log_message(self, *args):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


@pytest.mark.parametrize("offset,status", [(600, "warn"), (5, "ok")])
def test_clock_skew_over_two_minutes_warns(offset, status, monkeypatch):
    monkeypatch.setenv("no_proxy", "127.0.0.1")
    monkeypatch.delenv("https_proxy", raising=False)
    monkeypatch.delenv("http_proxy", raising=False)
    server = serve_date(offset)
    try:
        result = doctor.check_clock(f"http://127.0.0.1:{server.server_port}")
    finally:
        server.shutdown()
    assert result["status"] == status


def closed_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def test_unreachable_proxy_fails_network_with_next_step(tmp_path, monkeypatch):
    for name in PROXY_VARS:
        monkeypatch.delenv(name, raising=False)
    monkeypatch.setenv("MUSEGADGET_STATE_DIR", "")
    env.configure(str(tmp_path), proxy=f"http://127.0.0.1:{closed_port()}")
    try:
        result = doctor.check_network()
    finally:
        for name in PROXY_VARS:
            os.environ.pop(name, None)
    assert result["status"] == "fail"
    assert "proxy" in result["next"].lower()


def test_configure_sets_and_clears_proxy(tmp_path, monkeypatch):
    for name in PROXY_VARS:
        monkeypatch.delenv(name, raising=False)
    monkeypatch.setenv("MUSEGADGET_STATE_DIR", "")
    env.configure(str(tmp_path), proxy="http://proxy.test:8080", no_proxy="localhost")
    try:
        for name in PROXY_VARS[:4]:
            assert os.environ[name] == "http://proxy.test:8080"
        assert os.environ["no_proxy"] == os.environ["NO_PROXY"] == "localhost"
        assert network.api_proxy() == "http://proxy.test:8080"
        env.configure(str(tmp_path))
        assert not any(name in os.environ for name in PROXY_VARS)
    finally:
        for name in PROXY_VARS:
            os.environ.pop(name, None)


def test_diagnose_json_uses_the_proxy_it_is_given(files, offline):
    out = json.loads(doctor.diagnose_json(str(files), "[]", '{"state": "stopped"}',
                                          "http://proxy.test:8080", "localhost"))
    assert os.environ["https_proxy"] == "http://proxy.test:8080"
    assert os.environ["no_proxy"] == "localhost"
    assert out["checks"][0]["name"] == "Pairing"
    assert out["report"].startswith("Muse Gadget ")
    doctor.diagnose_json(str(files), "[]", "{}")
    assert not any(name in os.environ for name in PROXY_VARS)


def test_upstream_next_steps_are_android_ones(files, offline, monkeypatch):
    from musegadget import doctor as upstream
    state_dir = str(files / "musegadget")
    bad = lambda name: {"name": name, "status": "FAIL", "detail": "broken",
                        "hint": f"Run sudo musegadget pair; bash install.sh; {state_dir}"}
    monkeypatch.setattr(upstream, "check_pairing", lambda d: bad("Pairing"))
    monkeypatch.setattr(upstream, "check_sdk_token", lambda d: bad("SDK token"))
    monkeypatch.setattr(upstream, "check_network", lambda: bad("Muse API TCP"))
    monkeypatch.setattr(upstream, "check_trust_store", lambda: bad("Root CAs"))
    checks = doctor.diagnose([], {"state": "stopped"})
    assert any(c["status"] == "fail" and c["next"] for c in checks)
    for item in checks:
        for text in (item["next"], item["detail"]):
            assert "sudo" not in text and "install.sh" not in text
            assert "musegadget " not in text and state_dir not in text
    assert not any(c["next"] == "" and c["status"] != "ok" for c in checks)


def test_upstream_checks_are_scrubbed_before_report(files, offline, monkeypatch):
    from musegadget import doctor as upstream
    node = "gadget-abcdef"   # upstream's format: letters, a dash, six hex digits
    pair(files, node_id=node)
    leak = f"token {SDK} node {node} ACCESS-CANARY"
    row = lambda name: {"name": name, "status": "WARN", "detail": leak, "hint": leak}
    monkeypatch.setattr(upstream, "check_pairing", lambda d: row("Pairing"))
    monkeypatch.setattr(upstream, "check_sdk_token", lambda d: row("SDK token"))
    checks = doctor.diagnose([], {"state": "connected"})
    blob = json.dumps(checks) + doctor.report(checks, "1.0")
    for secret in (SDK, node, "ACCESS-CANARY", "REFRESH-CANARY"):
        assert secret not in json.dumps(checks)
        assert secret not in blob


def test_well_formed_pairing_passes(files, offline):
    pair(files, node_id="gadget-abcdef")
    assert doctor.diagnose([], {})[0]["status"] == "ok"


@pytest.mark.parametrize("state,status", [
    ("connected", "ok"), ("running", "ok"),
    ("connecting", "warn"), ("reconnecting", "warn"), ("starting", "warn"),
    ("stopped", "fail"), ("unpaired", "fail"), ("error", "fail"),
])
def test_service_states_map_consistently(state, status):
    result = doctor.check_service({"state": state})
    assert result["status"] == status
    assert (result["status"] == "ok") == (result["next"] == "")


def test_service_row_shows_the_last_registration(files, offline):
    now = int(time.time())
    row = doctor.check_service({"state": "connected", "registered_at": now - 300})
    assert row["status"] == "ok" and "Last registered with Muse 5 minutes ago." in row["detail"]
    assert "Last registered" not in doctor.check_service({"state": "connected"})["detail"]
    assert "2 hours ago" in doctor.check_service({"state": "reconnecting", "registered_at": now - 7200})["detail"]
    assert "less than a minute ago" in doctor.check_service({"state": "connected", "registered_at": now})["detail"]
    # The app passes the registration time it got from the service.
    out = json.loads(doctor.diagnose_json(str(files), "[]", json.dumps({"state": "connected", "registered_at": now - 120})))
    assert "Last registered with Muse 2 minutes ago." in by_name(out["checks"], "Service")["detail"]


def test_root_ca_next_step_says_to_update_the_app(files, offline, monkeypatch):
    from musegadget import doctor as upstream
    # The CA list the service uses ships inside the app (SSL_CERT_FILE), not with the system.
    for status in ("OK", "WARN", "FAIL"):
        monkeypatch.setattr(upstream, "check_trust_store",
                            lambda s=status: {"name": "Root CAs", "status": s, "detail": "d", "hint": "h"})
        step = doctor.check_trust_store()["next"]
        assert "app" in step and "system" not in step, (status, step)
