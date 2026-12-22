"""On-device health check: the SDK's checks plus what only the app can see.

Nothing here prints a token or a whole node id. Values are masked where each
check is built, and the report is scrubbed once more before it leaves.

Each row keeps its English name, detail and next step for the report, and adds
keys the app shows it by in the device's language (HealthText.kt): key names
the check, detail_key and next_key the app's own sentences (upstream's details
have none), args fill them in.
"""

from __future__ import annotations

import email.utils
import json
import re
import time
import urllib.error
import urllib.request
from pathlib import Path

NETWORK_NAME = "Network"
CLOCK_LIMIT_SECONDS = 120
CLOCK_TIMEOUT = 5

_TOKEN = re.compile(r"mgst_[A-Za-z0-9_-]+")
_NODE_ID = re.compile(r"\b[a-z]+-([0-9a-f]{6,})\b")
_STATUS = {"OK": "ok", "WARN": "warn", "FAIL": "fail"}


def _check(name: str, status: str, detail: str, next_step: str = "", *, key: str = "",
           detail_key: str = "", next_key: str = "", args: list | None = None) -> dict:
    return {"name": name, "status": status, "detail": detail, "next": next_step,
            "key": key, "detail_key": detail_key, "next_key": next_key, "args": list(args or [])}


# Upstream's hints name Linux commands and paths; these are the app's own, as (next_key, next step).
_NEXT = {
    "Pairing": (("pairing_ok", "This checks the saved pairing, not whether Muse accepts it."),
                ("pairing_fix", "Unpair, then pair again from this app's Pair screen with the Muse phone app.")),
    "SDK token": (("token_ok", "This does not check expiry or revocation."),
                  ("token_fix", "Enter a fresh SDK token from gadgets.muse.ai in this app's settings.")),
    "Muse API TCP": (("tcp_ok", "TLS, token validity and the Muse connection are not tested."),
                     ("tcp_fix", "Check this device's network connection, date and time, and any proxy.")),
    # The CA list the service uses ships inside the app (SSL_CERT_FILE).
    "Root CAs": (("cas_ok", "The certificate list comes with this app; keep the app up to date."),
                 ("cas_fix", "Check this device's date and time, and update this app to the latest version.")),
}
_ANY_NEXT = (("", ""), ("generic_fix", "Check this device's network, date and time."))


def _from_upstream(result: dict, key: str) -> dict:
    status = _STATUS[result["status"]]
    ok_step, problem_step = _NEXT.get(result["name"], _ANY_NEXT)
    next_key, next_step = ok_step if status == "ok" else problem_step
    return _check(result["name"], status, result["detail"], next_step, key=key, next_key=next_key)


def _tail(node_id: object) -> str:
    return str(node_id)[-6:] if isinstance(node_id, str) and node_id else ""


def _secrets(directory: Path) -> list[str]:
    """Every secret value held in the state directory, to keep out of output."""
    from musegadget import config

    found: list[str] = []
    try:
        saved = json.loads((directory / config.PAIRING_FILE).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        saved = None
    if isinstance(saved, dict):
        for key in ("access_token", "refresh_token", "node_id"):
            value = saved.get(key)
            if isinstance(value, str) and len(value) >= 6:
                found.append(value)
    try:
        token = (directory / config.SDK_TOKEN_FILE).read_text(encoding="utf-8").strip()
        if token:
            found.append(token)
    except OSError:
        pass
    return sorted(set(found), key=len, reverse=True)


def _scrub(text: str, secrets: list[str]) -> str:
    for secret in secrets:
        text = text.replace(secret, "…" + secret[-6:] if _NODE_ID.fullmatch(secret) else "[hidden]")
    text = _TOKEN.sub("[hidden]", text)
    return _NODE_ID.sub(lambda m: "…" + m.group(1)[-6:], text)


def check_pairing_android(directory: Path) -> dict:
    from musegadget import config, doctor

    result = _from_upstream(doctor.check_pairing(directory), "pairing")
    try:
        saved = json.loads((directory / config.PAIRING_FILE).read_text(encoding="utf-8"))
        tail = _tail(saved.get("node_id")) if isinstance(saved, dict) else ""
    except (OSError, ValueError):
        tail = ""
    if tail:
        result["detail"] += f" Device id ends {tail}."
        result["device_tail"] = tail
    return result


def _ago(seconds: int) -> str:
    for unit, size in (("day", 86400), ("hour", 3600), ("minute", 60)):
        if seconds >= size:
            count = seconds // size
            return f"{count} {unit}{'s' if count != 1 else ''} ago"
    return "less than a minute ago"


def _last_registered(state) -> str:
    at = state.get("registered_at") if isinstance(state, dict) else None
    if isinstance(at, bool) or not isinstance(at, (int, float)) or at <= 0:
        return ""
    return f" Last registered with Muse {_ago(max(0, int(time.time() - at)))}."


def check_service(state: dict) -> dict:
    name = state.get("state") if isinstance(state, dict) else None
    last = _last_registered(state)
    since = {"registered_at": int(state["registered_at"])} if last else {}   # for the app to say in its own words
    if name in ("connected", "running"):
        return _check("Service", "ok", "The service is connected to Muse." + last,
                      key="service", detail_key="service_connected") | since
    if name in ("connecting", "reconnecting", "starting"):
        return _check("Service", "warn", f"The service is {name}.{last}",
                      "Wait a minute; if it stays this way, check the network below.",
                      key="service", detail_key="service_waiting", next_key="service_wait", args=[name]) | since
    if name == "unpaired":
        return _check("Service", "fail", "The service has no pairing.",
                      "Pair this device from the Muse app.",
                      key="service", detail_key="service_unpaired", next_key="service_pair")
    if name == "stopped":
        return _check("Service", "fail", "The service is stopped.", "Press Start service.",
                      key="service", detail_key="service_stopped", next_key="service_start")
    if name == "error":
        return _check("Service", "fail", "The service stopped after an error.",
                      "Press Start service. If it fails again, report the device model.",
                      key="service", detail_key="service_error", next_key="service_start_report")
    return _check("Service", "warn", "The service has not reported a state yet.",
                  "Press Start service if it is not running.",
                  key="service", detail_key="service_unknown", next_key="service_start_if")


def check_network() -> dict:
    from musegadget import doctor

    result = _from_upstream(doctor.check_network(), "network")
    result["name"] = NETWORK_NAME
    return result


def check_trust_store() -> dict:
    from musegadget import doctor

    return _from_upstream(doctor.check_trust_store(), "root_cas")


def check_clock(api_root: str | None = None) -> dict:
    """Compare this device's clock with the Date header of the Muse API."""
    from musegadget import muse_api

    url = api_root or muse_api.api_root()
    request = urllib.request.Request(url, method="HEAD")
    try:
        try:
            with urllib.request.urlopen(request, timeout=CLOCK_TIMEOUT) as reply:
                date = reply.headers.get("Date")
        except urllib.error.HTTPError as exc:   # an error reply still carries Date
            date = exc.headers.get("Date")
    except (OSError, ValueError):
        return _check("Clock", "warn", "Could not read the time from Muse.",
                      "Fix the network first; then check the date and time settings.",
                      key="clock", detail_key="clock_unreachable", next_key="clock_fix_network")
    try:
        server = email.utils.parsedate_to_datetime(date).timestamp()
    except (TypeError, ValueError):
        return _check("Clock", "warn", "Muse did not report the time.",
                      "Check the date and time settings if connecting fails.",
                      key="clock", detail_key="clock_missing", next_key="clock_check")
    skew = int(time.time() - server)
    if abs(skew) > CLOCK_LIMIT_SECONDS:
        minutes = abs(skew) // 60
        return _check("Clock", "warn", f"This device's clock is off by {minutes} minutes.",
                      "Turn on automatic date and time in the system settings.",
                      key="clock", detail_key="clock_off", next_key="clock_auto", args=[minutes])
    return _check("Clock", "ok", "The clock agrees with Muse.", key="clock", detail_key="clock_ok")


def diagnose(android_checks: list[dict], state: dict, api_root: str | None = None) -> list[dict]:
    from musegadget import config, doctor

    directory = config.state_dir()
    checks = [
        check_pairing_android(directory),
        _from_upstream(doctor.check_sdk_token(directory), "sdk_token"),
        check_service(state),
        check_network(),
        check_trust_store(),
        check_clock(api_root),
    ]
    checks.extend(dict(item) for item in android_checks)
    secrets = _secrets(directory)
    for item in checks:
        for key in ("name", "detail", "next"):
            item[key] = _scrub(str(item.get(key, "")), secrets)
    return checks


def report(checks: list[dict], version: str) -> str:
    lines = [f"Muse Gadget {version} health check"]
    for item in checks:
        line = f"{str(item['status']).upper()} {item['name']}: {item['detail']}"
        if item.get("next"):
            line += f" — {item['next']}"
        lines.append(line)
    return _scrub("\n".join(lines), [])


def diagnose_json(files_dir: str, android_json: str, state_json: str,
                  proxy: str = "", no_proxy: str = "") -> str:
    from androidtv.env import configure
    from musegadget import __version__

    # The caller passes the proxy the service uses; empty clears it.
    configure(files_dir, proxy=proxy, no_proxy=no_proxy)
    checks = diagnose(json.loads(android_json or "[]"), json.loads(state_json or "{}"))
    return json.dumps({"checks": checks, "report": report(checks, __version__)})
