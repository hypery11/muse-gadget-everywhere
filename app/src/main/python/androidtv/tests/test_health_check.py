"""The on-device health check: ordering, redaction, clock and proxy handling."""
import json
import os
import re
import socket
import threading
import time
from email.utils import formatdate
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import xml.etree.ElementTree as ET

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
    """A server whose clock is [offset] seconds ahead; with None, one that sends no Date."""
    class Handler(BaseHTTPRequestHandler):
        def do_HEAD(self):
            self.send_response_only(200)
            if offset is not None:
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
        env.configure(str(tmp_path))   # says nothing about a proxy
        assert os.environ["https_proxy"] == "http://proxy.test:8080"
        env.configure(str(tmp_path), proxy="")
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


# The app shows each row by these keys (HealthText.kt); the English text stays for the report.
KEYS = {"pairing", "sdk_token", "service", "network", "root_cas", "clock"}
DETAIL_KEYS = {"service_connected", "service_waiting", "service_unpaired", "service_stopped", "service_error",
               "service_unknown", "clock_unreachable", "clock_missing", "clock_off", "clock_ok"}
NEXT_KEYS = {"pairing_ok", "pairing_fix", "token_ok", "token_fix", "tcp_ok", "tcp_fix", "cas_ok", "cas_fix",
             "generic_fix", "service_wait", "service_pair", "service_start", "service_start_report",
             "service_start_if", "clock_fix_network", "clock_check", "clock_auto"}
UPSTREAM = {"check_pairing": "Pairing", "check_sdk_token": "SDK token",
            "check_network": "Muse API TCP", "check_trust_store": "Root CAs"}


def clock_from(offset):
    server = serve_date(offset)
    try:
        return doctor.check_clock(f"http://127.0.0.1:{server.server_port}")
    finally:
        server.shutdown()


def every_branch(files, monkeypatch):
    """A row from every branch of doctor.py."""
    from musegadget import doctor as upstream
    monkeypatch.setenv("no_proxy", "127.0.0.1")
    monkeypatch.setattr(network, "is_online", lambda timeout=5.0: True)
    rows = [doctor.check_clock(f"http://127.0.0.1:{closed_port()}")] + [clock_from(o) for o in (None, 600, 5)]
    monkeypatch.setattr(doctor, "check_clock", lambda api_root=None: rows[0])
    for state in ("connected", "running", "connecting", "reconnecting", "starting", "unpaired", "stopped", "error", None):
        rows.append(doctor.check_service({"state": state}))
    rows.append(doctor.check_service({"state": "connected", "registered_at": int(time.time()) - 300}))
    pair(files, node_id="gadget-abcdef")
    rows += doctor.diagnose([], {})[:5]   # upstream's own checks, as they are
    for status in ("OK", "WARN", "FAIL"):
        for function, name in UPSTREAM.items():
            monkeypatch.setattr(upstream, function, lambda *a, n=name, s=status: {
                "name": n, "status": s, "detail": "upstream's words", "hint": "h"})
        rows += doctor.diagnose([], {})[:5]
    # A check upstream named in a way the app does not know.
    monkeypatch.setattr(upstream, "check_network", lambda: {"name": "Muse API", "status": "FAIL", "detail": "d", "hint": "h"})
    rows.append(doctor.check_network())
    return rows


def test_every_check_has_keys(files, monkeypatch):
    rows = every_branch(files, monkeypatch)
    for row in rows:
        assert row["key"] in KEYS, row
        assert row["next_key"] in NEXT_KEYS if row["next"] else row["next_key"] == "", row
        assert isinstance(row["args"], list), row
        if row["key"] in ("service", "clock"):   # our own words
            assert row["detail_key"] in DETAIL_KEYS, row
        else:   # upstream's words have no key
            assert row["detail_key"] == "", row
    assert {r["key"] for r in rows} == KEYS
    assert {r["detail_key"] for r in rows} - {""} == DETAIL_KEYS
    assert {r["next_key"] for r in rows} - {""} == NEXT_KEYS
    assert next(r for r in rows if r["detail_key"] == "service_waiting")["args"] == ["connecting"]
    off = next(r for r in rows if r["detail_key"] == "clock_off")["args"]
    assert len(off) == 1 and isinstance(off[0], int) and 9 <= off[0] <= 10
    registered = [r["registered_at"] for r in rows if "registered_at" in r]
    assert len(registered) == 1 and isinstance(registered[0], int) and abs(time.time() - 300 - registered[0]) < 10
    assert {r.get("device_tail") for r in rows if r["key"] == "pairing"} == {"abcdef"}


def test_english_report_is_unchanged(files, monkeypatch):
    """The report says word for word what it said before the rows had keys."""
    from musegadget import doctor as upstream
    monkeypatch.setenv("no_proxy", "127.0.0.1")
    pair(files, node_id="gadget-abcdef")
    monkeypatch.setattr(upstream, "check_network", lambda: {
        "name": "Muse API TCP", "status": "FAIL", "detail": "Could not connect.", "hint": "h"})
    monkeypatch.setattr(upstream, "check_trust_store", lambda: {
        "name": "Root CAs", "status": "OK", "detail": "Found 140 roots.", "hint": "h"})
    android = [{"name": "Notifications", "status": "ok", "detail": "Notifications are allowed.", "next": ""}]
    server = serve_date(630)
    try:
        checks = doctor.diagnose(android, {"state": "reconnecting", "registered_at": int(time.time()) - 300},
                                 f"http://127.0.0.1:{server.server_port}")
    finally:
        server.shutdown()
    assert doctor.report(checks, "1.0") == (
        "Muse Gadget 1.0 health check\n"
        "OK Pairing: Device tokens are saved. Device id ends abcdef. — This checks the saved pairing, not whether Muse accepts it.\n"
        "OK SDK token: SDK token format is valid. — This does not check expiry or revocation.\n"
        "WARN Service: The service is reconnecting. Last registered with Muse 5 minutes ago. — Wait a minute; if it stays this way, check the network below.\n"
        "FAIL Network: Could not connect. — Check this device's network connection, date and time, and any proxy.\n"
        "OK Root CAs: Found 140 roots. — The certificate list comes with this app; keep the app up to date.\n"
        "WARN Clock: This device's clock is off by 10 minutes. — Turn on automatic date and time in the system settings.\n"
        "OK Notifications: Notifications are allowed.")


MAIN = Path(__file__).resolve().parents[3]


def android_table(kotlin, name):
    block = re.search(rf"val {name} = mapOf\((.*?)\n    \)", kotlin, re.S)
    assert block, f"{name} in HealthText.kt"
    return dict(re.findall(r'"(\w+)" to R\.(?:string|plurals)\.(\w+)', block.group(1)))


def english_strings():
    """strings.xml: name -> text, or for plurals name -> {quantity: text}."""
    unescape = lambda text: re.sub(r"\\(.)", r"\1", text)
    found = {}
    for element in ET.parse(MAIN / "res/values/strings.xml").getroot():
        if element.tag == "string":
            found[element.get("name")] = unescape("".join(element.itertext()))
        elif element.tag == "plurals":
            found[element.get("name")] = {i.get("quantity"): unescape("".join(i.itertext())) for i in element}
    return found


def fill(text, args):
    return re.sub(r"%(\d)\$[sd]", lambda m: str(args[int(m.group(1)) - 1]), text)


def test_every_key_has_android_text(files, monkeypatch):
    """Each key doctor.py sends is in HealthText.kt's tables, and its English text there is what doctor.py says."""
    kotlin = (MAIN / "java/ai/muse/gadgeteverywhere/HealthText.kt").read_text(encoding="utf-8")
    names, details, nexts = (android_table(kotlin, t) for t in ("NAMES", "DETAILS", "NEXTS"))
    assert set(names) == KEYS and set(details) == DETAIL_KEYS and set(nexts) == NEXT_KEYS
    strings = english_strings()
    for row in every_branch(files, monkeypatch):
        assert strings[names[row["key"]]] == row["name"], row
        if row["detail_key"]:
            text = strings[details[row["detail_key"]]]
            if isinstance(text, dict):   # plurals
                text = text["one" if row["args"][0] == 1 else "other"]
            text = fill(text, row["args"])
            if "registered_at" in row:   # the app says when in the system's words
                assert strings["health_registered"].startswith("%1$s ") and row["detail"].startswith(text + " "), row
            else:
                assert text == row["detail"], row
        if row.get("device_tail"):
            assert row["detail"].endswith(fill(strings["health_device_tail"], ["", row["device_tail"]])), row
        if row["next_key"]:
            assert strings[nexts[row["next_key"]]] == row["next"], row
