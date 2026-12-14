"""Android custom commands: small JSON definitions that expand into existing commands.

One file per command in <workspace>/android-commands.d/<name>.json. Muse can
create them with commands.put. Only the actions in ALLOWED work in normal mode;
DEVELOPER ones need trusted developer mode. Definitions are never logged.
"""
from __future__ import annotations

import json
import logging
import os
import re
import secrets
import stat
from pathlib import Path

from musegadget.commands import MAX_FILE_BYTES, MAX_NAME_LEN, RESERVED_PREFIXES, _NAME_RE

log = logging.getLogger(__name__)

ALLOWED = {"launch": "tv.launch", "url": "tv.launch", "scene": "automation.run",
           "home": "home.call", "mqtt": "mqtt.publish", "speech": "speech.say", "screen": "screen.show"}
DEVELOPER = {"intent"}
MAX_FILES = 50
PARAM_TYPES = ("string", "number", "boolean")
_PARAM_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]{0,31}")
_PLACEHOLDER = re.compile(r"\{([A-Za-z_][A-Za-z0-9_]*)\}")
_KEYS = {"description", "params", "action", "args"}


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


def validate(definition, developer):
    """Check one definition's shape. Raises InvalidDefinition with a short reason."""
    if not isinstance(definition, dict):
        raise InvalidDefinition("the definition must be a JSON object")
    if set(definition) - _KEYS:
        raise InvalidDefinition("unknown keys in the definition")
    description = definition.get("description")
    if not isinstance(description, str) or not description.strip():
        raise InvalidDefinition("description must be non-empty text")
    params = definition.get("params", {})
    if not isinstance(params, dict) or len(params) > 20:
        raise InvalidDefinition("params must be an object with at most 20 entries")
    for pname, p in params.items():
        if not _PARAM_RE.fullmatch(pname) or not isinstance(p, dict):
            raise InvalidDefinition(f"params.{str(pname)[:40]} must be an object with a simple name")
        if set(p) - {"type", "description", "required"}:
            raise InvalidDefinition(f"params.{pname} has unknown keys")
        if not isinstance(p.get("type"), str) or p["type"] not in PARAM_TYPES:
            raise InvalidDefinition(f"params.{pname}.type must be string, number or boolean")
        if not isinstance(p.get("description", ""), str):
            raise InvalidDefinition(f"params.{pname}.description must be text")
        if not isinstance(p.get("required", False), bool):
            raise InvalidDefinition(f"params.{pname}.required must be true or false")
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
    unknown = set(_placeholders(args)) - set(params)
    if unknown:
        raise InvalidDefinition("args use placeholders that are not declared in params: " + ", ".join(sorted(unknown)))
    if len(json.dumps(definition, allow_nan=False).encode()) > MAX_FILE_BYTES:
        raise InvalidDefinition(f"the definition exceeds {MAX_FILE_BYTES} bytes")
    return definition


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
    """The existing command and params this custom command stands for."""
    declared = definition.get("params", {})
    missing = [n for n, p in declared.items() if p.get("required") and n not in params]
    if missing:
        raise ValueError("missing: " + ", ".join(sorted(missing)))

    def fill(value):
        if isinstance(value, str):
            def sub(match):
                if match.group(1) not in declared:
                    raise ValueError(f"unknown placeholder {{{match.group(1)}}}")
                if match.group(1) not in params:
                    raise ValueError(f"missing: {match.group(1)}")
                return str(params[match.group(1)])
            return _PLACEHOLDER.sub(sub, value)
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
    return ALLOWED.get(action) or "intent.send", args


def command_spec(definition):
    from androidtv.commands import field, spec
    required, optional = {}, {}
    for pname, p in definition.get("params", {}).items():
        (required if p.get("required") else optional)[pname] = field(p["type"], p.get("description") or pname)
    timeout = 120000 if definition["action"] == "scene" else 30000
    return spec(definition["description"], required, optional, timeout)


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
