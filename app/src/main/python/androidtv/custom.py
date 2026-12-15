"""Android custom commands: small JSON definitions that expand into existing commands.

One file per command in <workspace>/android-commands.d/<name>.json. Muse can
create them with commands.put. The shape is upstream's drop-in format
(``description``, ``required``, ``optional``, ``timeout_ms``, validated by
upstream's own rules) with ``action`` and ``args`` in place of ``exec``. Only
the actions in ALLOWED work in normal mode; DEVELOPER ones need trusted
developer mode. Definitions are never logged.
"""
from __future__ import annotations

import json
import logging
import os
import re
import secrets
import stat
from pathlib import Path

from musegadget.commands import (DEFAULT_TIMEOUT_MS, MAX_FILE_BYTES, MAX_NAME_LEN, MAX_TIMEOUT_MS,
                                 RESERVED_PREFIXES, TIMEOUT_GRACE_MS, InvalidCommand, _NAME_RE, _params)

log = logging.getLogger(__name__)

ALLOWED = {"launch": "tv.launch", "url": "tv.launch", "scene": "automation.run",
           "home": "home.call", "mqtt": "mqtt.publish", "speech": "speech.say", "screen": "screen.show"}
DEVELOPER = {"intent"}
MAX_FILES = 50
MAX_EXPANDED_BYTES = 128 * 1024
_PARAM_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]{0,31}")
_PLACEHOLDER = re.compile(r"\{([A-Za-z_][A-Za-z0-9_]*)\}")
_TARGETS = ("activity", "broadcast", "service")
_COMPONENT_RE = re.compile(r"[A-Za-z0-9_.]{1,256}/\.?[A-Za-z0-9_.$]{1,256}")
_KEYS = {"description", "required", "optional", "timeout_ms", "action", "args"}


class InvalidDefinition(ValueError):
    pass


def check_name(name, reserved=()):
    if (not isinstance(name, str) or len(name) > MAX_NAME_LEN or not _NAME_RE.fullmatch(name)
            or name.startswith(RESERVED_PREFIXES + ("commands.",))):
        raise InvalidDefinition("the name must be lowercase words joined by dots, like lamp.on, "
                                "and not start with system., file., device., link. or commands.")
    if name in reserved:
        raise InvalidDefinition("that name belongs to a built-in command")


def _placeholders(value):
    if isinstance(value, str):
        yield from _PLACEHOLDER.findall(value)
    elif isinstance(value, dict):
        for item in value.values():
            yield from _placeholders(item)
    elif isinstance(value, list):
        for item in value:
            yield from _placeholders(item)


def _declared(definition):
    return {**definition.get("required", {}), **definition.get("optional", {})}


def validate(definition, developer):
    """Check one definition's shape. Raises InvalidDefinition with a short reason."""
    if not isinstance(definition, dict):
        raise InvalidDefinition("the definition must be a JSON object")
    if set(definition) - _KEYS:
        raise InvalidDefinition("unknown keys; use description, required, optional, timeout_ms, action and args")
    description = definition.get("description")
    if not isinstance(description, str) or not description.strip():
        raise InvalidDefinition("description must be non-empty text")
    # Parameters and timeout follow upstream's drop-in rules exactly.
    try:
        required = _params(definition.get("required", {}), "required")
        optional = _params(definition.get("optional", {}), "optional")
    except InvalidCommand as exc:
        raise InvalidDefinition(str(exc)[:200]) from None
    both = set(required) & set(optional)
    if both:
        raise InvalidDefinition(f"both required and optional: {', '.join(sorted(both))}"[:200])
    for pname in (*required, *optional):
        if not _PARAM_RE.fullmatch(pname):
            raise InvalidDefinition("parameter names are letters, digits and _, up to 32, like room")
    timeout = definition.get("timeout_ms", DEFAULT_TIMEOUT_MS)
    if not isinstance(timeout, int) or isinstance(timeout, bool) or not 0 < timeout <= MAX_TIMEOUT_MS:
        raise InvalidDefinition(f"timeout_ms must be an integer from 1 to {MAX_TIMEOUT_MS}")
    action = definition.get("action")
    if not isinstance(action, str):
        raise InvalidDefinition("action must be text; use one of " + ", ".join(sorted(ALLOWED)))
    if action not in ALLOWED and action not in DEVELOPER:
        raise InvalidDefinition("unknown action; use one of " + ", ".join(sorted(ALLOWED)))
    if action in DEVELOPER and not developer:
        raise InvalidDefinition(f"the {action} action needs trusted developer mode")
    args = definition.get("args", {})
    if not isinstance(args, dict):
        raise InvalidDefinition("args must be an object")
    for key, need in (("url", "url"), ("launch", "package")):
        if action == key and not isinstance(args.get(need), str):
            raise InvalidDefinition(f"the {action} action needs args.{need} as text")
    if action == "intent":
        check_intent_args(args)
    unknown = set(_placeholders(args)) - set(_declared(definition))
    if unknown:
        raise InvalidDefinition("args use placeholders that are not declared in required or optional: "
                                + ", ".join(sorted(unknown)))
    if len(json.dumps(definition, allow_nan=False).encode()) > MAX_FILE_BYTES:
        raise InvalidDefinition(f"the definition exceeds {MAX_FILE_BYTES} bytes")
    return definition


OWN_PACKAGE = "ai.muse.gadgeteverywhere"


def check_intent_args(args, filled=False):
    """Checks of the intent's target, component and package.

    target and component must be literal text (a placeholder would let whoever fills it, Muse,
    choose where the intent goes); package may use a placeholder, so it is checked again once filled.
    Nothing may point at this app itself: its private components would answer.
    """
    target = args.get("target")
    if target is not None and target not in _TARGETS:
        raise InvalidDefinition("intent target must be activity, broadcast or service")
    component = args.get("component")
    if component is not None:
        if not isinstance(component, str) or _PLACEHOLDER.search(component) or not _valid_component(component):
            raise InvalidDefinition("intent component must be fixed text <package>/<class>, like com.example/.Receiver")
        if component.split("/")[0] == OWN_PACKAGE:
            raise InvalidDefinition("intent can't target this app")
    if target == "service" and component is None:
        raise InvalidDefinition("intent service needs a component")
    package = args.get("package")
    if isinstance(package, str) and (filled or not _PLACEHOLDER.search(package)) and package == OWN_PACKAGE:
        raise InvalidDefinition("intent can't target this app")


def _valid_component(component):
    if not _COMPONENT_RE.fullmatch(component):
        return False
    package, cls = component.split("/")
    return bool(package) and cls.lstrip(".") != "" and not package.startswith(".")


def timeout_ms(definition):
    """How long the command may run, as for an upstream drop-in."""
    return definition.get("timeout_ms", DEFAULT_TIMEOUT_MS)


def _read(directory_fd, filename):
    fd = os.open(filename, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory_fd)
    with os.fdopen(fd, "rb") as f:
        if not stat.S_ISREG(os.fstat(f.fileno()).st_mode):
            raise InvalidDefinition("not a regular file")
        raw = f.read(MAX_FILE_BYTES + 1)
    if len(raw) > MAX_FILE_BYTES:
        raise InvalidDefinition("file is too large")
    return json.loads(raw.decode("utf-8"))


def load(directory, developer, reserved):
    """Valid definitions by name. Anything wrong with a file skips that file only."""
    directory = Path(directory)
    result = {}
    try:
        dir_fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    except OSError:
        return result
    try:
        names = sorted(n for n in os.listdir(dir_fd) if n.endswith(".json") and not n.startswith("."))[:MAX_FILES]
        for filename in names:
            name = filename[:-len(".json")]
            try:
                check_name(name, reserved)
                result[name] = validate(_read(dir_fd, filename), developer)
            except Exception as exc:
                log.warning("skipping android command %s: %s", name[:MAX_NAME_LEN], exc if isinstance(exc, InvalidDefinition) else type(exc).__name__)
    finally:
        os.close(dir_fd)
    return result


def expand(definition, params):
    """The existing command and params this custom command stands for.

    A missing required parameter is an error; a missing optional one is "".
    """
    declared = _declared(definition)
    missing = [n for n in definition.get("required", {}) if n not in params]
    if missing:
        raise ValueError("missing: " + ", ".join(sorted(missing)))
    budget = [MAX_EXPANDED_BYTES]

    def spend(text):
        # Stop as soon as the output is too big: many placeholders times a long value add up fast.
        budget[0] -= len(text.encode("utf-8", "surrogatepass"))
        if budget[0] < 0:
            raise ValueError("the expanded command exceeds 128 KiB")
        return text

    def fill(value):
        if isinstance(value, str):
            parts, last = [], 0
            for match in _PLACEHOLDER.finditer(value):
                name = match.group(1)
                if name not in declared:
                    raise ValueError(f"unknown placeholder {{{name}}}")
                parts.append(spend(value[last:match.start()]))
                parts.append(spend(str(params[name]) if name in params else ""))
                last = match.end()
            parts.append(spend(value[last:]))
            return "".join(parts)
        if isinstance(value, dict):
            return {k: fill(v) for k, v in value.items()}
        if isinstance(value, list):
            return [fill(v) for v in value]
        return value

    action, args = definition["action"], fill(definition.get("args", {}))
    if action == "url":
        if not re.match(r"https?://[^\s/]", args["url"]):
            raise ValueError("url must be an http:// or https:// address")
        return "tv.launch", {"target": args["url"]}
    if action == "launch":
        return "tv.launch", {"target": args["package"]}
    if action == "intent":
        try:
            check_intent_args(args, filled=True)
        except InvalidDefinition as exc:
            raise ValueError(str(exc)) from None
    return ALLOWED.get(action) or "intent.send", args


def command_spec(definition):
    """Registered like an upstream drop-in: params as they are, timeout plus upstream's grace."""
    from androidtv.commands import spec
    return spec(definition["description"], definition.get("required", {}), definition.get("optional", {}),
                timeout_ms(definition) + TIMEOUT_GRACE_MS)


def _checked_dir(directory, create):
    directory = Path(directory)
    if directory.is_symlink():
        raise InvalidDefinition("the commands folder is a symlink")
    if create:
        directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    if directory.is_symlink() or not directory.is_dir():
        raise InvalidDefinition("the commands folder is not usable")
    return directory


def save(directory, name, definition, developer, reserved):
    """Validate fully, then write atomically. Returns a short summary."""
    check_name(name, reserved)
    validate(definition, developer)
    directory = _checked_dir(directory, True)
    target = directory / f"{name}.json"
    if target.is_symlink() or (target.exists() and not target.is_file()):
        raise InvalidDefinition("that file is not a regular file")
    existing = [n for n in os.listdir(directory) if n.endswith(".json") and not n.startswith(".")]
    if f"{name}.json" not in existing and len(existing) >= MAX_FILES:
        raise InvalidDefinition(f"at most {MAX_FILES} Android commands")
    data = json.dumps(definition, allow_nan=False, indent=1).encode()
    if len(data) > MAX_FILE_BYTES:
        data = json.dumps(definition, allow_nan=False, separators=(",", ":")).encode()
    if len(data) > MAX_FILE_BYTES:
        raise InvalidDefinition(f"the definition exceeds {MAX_FILE_BYTES} bytes")
    temp = directory / f".{name}.{secrets.token_hex(6)}.tmp"
    fd = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.replace(temp, target)
    except BaseException:
        temp.unlink(missing_ok=True)
        raise
    return {"name": name, "description": definition["description"], "action": definition["action"]}


def delete(directory, name):
    """Remove one definition. False if there was none; refuses symlinks."""
    check_name(name)
    directory = _checked_dir(directory, False) if Path(directory).exists() or Path(directory).is_symlink() else None
    if directory is None:
        return False
    target = directory / f"{name}.json"
    if target.is_symlink():
        raise InvalidDefinition("that file is a symlink")
    if not target.exists():
        return False
    if not target.is_file():
        raise InvalidDefinition("that file is not a regular file")
    target.unlink()
    return True
