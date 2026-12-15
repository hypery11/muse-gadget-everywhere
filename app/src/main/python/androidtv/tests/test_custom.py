"""Upstream-format custom commands (commands.d), offered only in developer mode."""
import json
import logging

from musegadget import commands as drop_in_commands
from musegadget.link_client import MAX_CONTROL_MESSAGE_BYTES

from androidtv.compat import AndroidExecutor, android_account
from androidtv.runtime import Runtime
from test_runtime import Native

PUMP = {
    "description": "Switch the garden pump on or off.",
    "exec": ["/bin/cat"],
    "required": {"on": {"type": "boolean", "description": "true for on."}},
    "timeout_ms": 10000,
}


def make(tmp_path, definitions, **settings):
    directory = tmp_path / "workspace" / "commands.d"
    directory.mkdir(parents=True, exist_ok=True)
    for name, body in definitions.items():
        (directory / f"{name}.json").write_text(json.dumps(body))
    drop_ins = drop_in_commands.load(directory)
    return Runtime(AndroidExecutor(android_account(str(tmp_path)), None, drop_ins), Native(**settings))


def test_drop_ins_are_offered_only_in_developer_mode(tmp_path):
    off = make(tmp_path, {"pump.set": PUMP})
    try:
        assert "pump.set" not in off.specs()
        refused = off.run("pump.set", {"on": True})
        assert not refused["ok"]
    finally:
        off.close()
    on = make(tmp_path, {"pump.set": PUMP}, developer=True)
    try:
        assert on.specs()["pump.set"]["required"] == PUMP["required"]
        result = on.run("pump.set", {"on": True})
        # Parameters arrive as one JSON object on stdin; /bin/cat returns it.
        assert result["ok"], result
        assert result["payload"] == {"on": True}
        assert not on.run("pump.set", {"on": "yes"})["ok"]
    finally:
        on.close()


def test_a_drop_in_named_like_a_built_in_keeps_the_built_in(tmp_path, caplog):
    runtime = make(tmp_path, {"screen.clear": {**PUMP, "required": {}}, "tv.launch": PUMP}, developer=True)
    try:
        with caplog.at_level(logging.WARNING):
            specs = runtime.specs()
        assert specs["screen.clear"]["description"].startswith("Close the current")
        assert "screen.clear" not in runtime.executor.drop_ins
        assert "screen.clear" in caplog.text
        assert runtime.run("screen.clear", {})["payload"] == {"observed": "screen.clear"}
    finally:
        runtime.close()


def test_a_drop_in_named_like_an_internal_command_is_not_offered(tmp_path, caplog):
    runtime = make(tmp_path, {"intent.send": {**PUMP, "required": {}}}, developer=True)
    try:
        with caplog.at_level(logging.WARNING):
            specs = runtime.specs()
        assert "intent.send" not in specs and "intent.send" not in runtime.executor.drop_ins
        assert "intent.send" in caplog.text
        # Muse can't reach the internal command through the drop-in's name.
        assert not runtime.run("intent.send", {})["ok"]
        assert runtime.native.calls == []
    finally:
        runtime.close()


def test_drop_ins_that_do_not_fit_the_registration_are_left_out(tmp_path, caplog):
    big = {"description": "x" * 20000, "exec": ["/bin/cat"]}
    runtime = make(tmp_path, {f"big.cmd{i:03d}": big for i in range(60)}, developer=True)
    try:
        from musegadget.link_client import DeviceDescription, REGISTER_ID_BYTES, encode_message
        with caplog.at_level(logging.WARNING):
            specs = runtime.specs(node_id="homelink-000001", display_name="Test TV", version="1")
        from androidtv.commands import catalog
        assert set(catalog(True)) <= set(specs)
        admitted = [n for n in specs if n.startswith("big.")]
        assert 0 < len(admitted) < 60
        assert admitted == sorted(admitted) == sorted(runtime.executor.drop_ins)
        encoded = encode_message(DeviceDescription("homelink-000001", "Test TV", "1", specs)
                                 .register_message("0" * REGISTER_ID_BYTES))
        assert len(encoded) <= MAX_CONTROL_MESSAGE_BYTES
        assert "big.cmd059" in caplog.text
        assert "xxxx" not in caplog.text
        # A command that was left out can't run; validation uses the same set.
        assert not runtime.run("big.cmd059", {})["ok"]
        assert runtime.run(admitted[0], {})["ok"]
    finally:
        runtime.close()


# ---- Android custom commands (android-commands.d) ----
import os
import socket
import threading

import pytest

from androidtv import custom
from androidtv.commands import catalog

URL_DEF = {"description": "Open a page.", "required": {"u": {"type": "string", "description": "URL."}},
           "action": "url", "args": {"url": "{u}"}}


def android(tmp_path, definitions=None, **settings):
    directory = tmp_path / "workspace" / "android-commands.d"
    directory.mkdir(parents=True, exist_ok=True)
    for name, body in (definitions or {}).items():
        (directory / f"{name}.json").write_text(json.dumps(body))
    runtime = Runtime(AndroidExecutor(android_account(str(tmp_path))), Native(**settings))
    runtime.reconnect_delay = 0
    return runtime, directory


def test_android_command_runs_through_the_target_rules(tmp_path):
    from test_tv import FakeTv
    runtime, _ = android(tmp_path, {"open.page": URL_DEF})
    tv = FakeTv()
    runtime.executor._tv_control = tv
    try:
        assert "open.page" in runtime.specs()
        assert runtime.run("open.page", {"u": "https://example.com"})["ok"]
        assert tv.launched == ["https://example.com"]
        refused = runtime.run("open.page", {"u": "javascript:alert(1)"})
        assert not refused["ok"]
        assert tv.launched == ["https://example.com"] and runtime.native.calls == []
        assert not runtime.run("open.page", {})["ok"]
    finally:
        runtime.close()


def test_expand_substitutes_everywhere_and_maps_actions():
    d = {"description": "x", "required": {"a": {"type": "string", "description": "d"}},
         "action": "mqtt", "args": {"topic": "t/{a}", "payload": ["{a}", {"k": "{a}"}], "n": 3}}
    assert custom.expand(d, {"a": "v"}) == ("mqtt.publish", {"topic": "t/v", "payload": ["v", {"k": "v"}], "n": 3})
    assert custom.expand({**d, "action": "launch", "args": {"package": "{a}"}}, {"a": "p"}) == ("tv.launch", {"target": "p"})
    assert custom.expand({**d, "action": "url", "args": {"url": "{a}"}}, {"a": "http://x.org/"}) == ("tv.launch", {"target": "http://x.org/"})
    with pytest.raises(ValueError):
        custom.expand({**d, "action": "url", "args": {"url": "{a}"}}, {"a": "intent://x"})
    with pytest.raises(ValueError):
        custom.expand({**d, "args": {"topic": "{zzz}"}}, {"a": "v"})
    with pytest.raises(ValueError):
        custom.expand(d, {})


def test_scene_action_reaches_automation_run(tmp_path):
    scene = {"description": "Movie.", "action": "scene", "args": {"id": "movie"}}
    runtime, _ = android(tmp_path, {"movie.night": scene})
    try:
        assert runtime.run("automation.put", {"id": "movie", "actions": [{"command": "screen.clear"}]})["ok"]
        assert runtime.run("movie.night", {})["ok"]
        assert [c[0] for c in runtime.native.calls] == ["screen.clear"]
    finally:
        runtime.close()


def test_intent_actions_need_developer_mode(tmp_path):
    intent = {"description": "Send.", "action": "intent", "args": {"action": "android.intent.action.VIEW"}}
    runtime, directory = android(tmp_path, {"send.it": intent})
    try:
        assert "send.it" not in runtime.specs()
        refused = runtime.run("commands.put", {"name": "other.one", "definition": intent})
        assert not refused["ok"] and not (directory / "other.one.json").exists()
        assert custom.load(directory, False, set()) == {}
        assert "send.it" in custom.load(directory, True, set())
    finally:
        runtime.close()
    runtime, directory = android(tmp_path, {"send.it": intent}, developer=True)
    try:
        assert runtime.run("send.it", {})["ok"]
        assert runtime.native.calls == [("intent.send", {"action": "android.intent.action.VIEW"})]
        # Muse can't call the internal command directly, or put it in a scene.
        assert "intent.send" not in runtime.specs()
        assert not runtime.run("intent.send", {"action": "x"})["ok"]
        assert runtime.run("commands.put", {"name": "other.one", "definition": intent})["ok"]
    finally:
        runtime.close()


def test_intent_target_and_component_are_validated():
    base = {"description": "Send.", "action": "intent", "args": {"action": "com.example.GO"}}

    def with_args(**extra):
        return {**base, "args": {**base["args"], **extra}}

    for target in ("activity", "broadcast"):
        assert custom.validate(with_args(target=target), True)
    assert custom.validate(with_args(target="service", component="com.example/.Svc"), True)
    for component in ("com.example/.Receiver", "com.example/com.example.Receiver", "com.example/a.b.C$Inner"):
        assert custom.validate(with_args(target="broadcast", component=component), True)
    assert custom.expand(with_args(target="service", component="com.example/.Svc"), {})[1] == {
        "action": "com.example.GO", "target": "service", "component": "com.example/.Svc"}
    for bad in ({"target": "provider"}, {"target": 3}, {"component": "com.example"}, {"component": "com.example/"},
                {"component": "/Receiver"}, {"component": "com.example/."}, {"component": "a/b/c"},
                {"component": "com.example/Re ceiver"}, {"component": 7}):
        try:
            custom.validate(with_args(**bad), True)
        except custom.InvalidDefinition as exc:
            assert "intent" in str(exc)
        else:
            raise AssertionError(bad)


def test_intent_target_and_component_must_be_fixed_and_not_this_app():
    base = {"description": "Send.", "action": "intent", "optional": {"to": {"type": "string", "description": "x."}}}

    def args(**extra):
        return {**base, "args": {"action": "com.example.GO", **extra}}

    for bad in ({"component": "{to}"}, {"target": "{to}", "component": "a.b/.C"}, {"component": "a.b/{to}"},
                {"target": "service"}, {"component": "ai.muse.gadgeteverywhere/.GadgetService"},
                {"target": "broadcast", "component": "ai.muse.gadgeteverywhere/ai.muse.gadgeteverywhere.SendToMuseReceiver"},
                {"package": "ai.muse.gadgeteverywhere"}, {"target": "service", "package": "ai.muse.gadgeteverywhere", "component": "a.b/.C"}):
        try:
            custom.validate(args(**bad), True)
        except custom.InvalidDefinition as exc:
            assert "intent" in str(exc)
            assert "com.example.GO" not in str(exc)
        else:
            raise AssertionError(bad)
    assert custom.validate(args(target="service", component="a.b/.C"), True)
    assert custom.validate(args(package="com.example"), True)
    # A package placeholder is allowed, but its value is checked when the command runs.
    templated = args(package="{to}")
    assert custom.validate(templated, True)
    assert custom.expand(templated, {"to": "com.example"})[1]["package"] == "com.example"
    try:
        custom.expand(templated, {"to": "ai.muse.gadgeteverywhere"})
    except ValueError as exc:
        assert "this app" in str(exc)
    else:
        raise AssertionError("own package accepted at run time")


def test_intent_is_still_developer_only(tmp_path):
    intent = {"description": "Ping.", "action": "intent",
              "args": {"action": "com.example.GO", "target": "broadcast", "component": "com.example/.R"}}
    runtime, directory = android(tmp_path, {"ping.it": intent})
    try:
        assert "ping.it" not in runtime.specs()
        assert not runtime.run("commands.put", {"name": "other.one", "definition": intent})["ok"]
        assert custom.load(directory, False, set()) == {}
    finally:
        runtime.close()
    runtime, directory = android(tmp_path, {"ping.it": intent}, developer=True)
    try:
        result = runtime.run("ping.it", {})
        assert result["ok"], result
        assert runtime.native.calls == [("intent.send", intent["args"])]
    finally:
        runtime.close()


def test_malformed_and_colliding_files_are_skipped(tmp_path):
    directory = tmp_path / "d"
    directory.mkdir()
    (directory / "good.one.json").write_text(json.dumps(URL_DEF))
    (directory / "bad.json.json").write_text("{nope")
    (directory / "tv.launch.json").write_text(json.dumps(URL_DEF))
    (directory / "huge.one.json").write_text(json.dumps({**URL_DEF, "description": "x" * 65 * 1024}))
    outside = tmp_path / "outside.json"
    outside.write_text(json.dumps(URL_DEF))
    os.symlink(outside, directory / "link.one.json")
    loaded = custom.load(directory, False, {"tv.launch"})
    assert list(loaded) == ["good.one"]
    assert custom.load(tmp_path / "missing", False, set()) == {}
    link = tmp_path / "linkdir"
    os.symlink(directory, link)
    assert custom.load(link, False, set()) == {}


def test_put_and_delete_reconnect_to_register_again(tmp_path, monkeypatch):
    runtime, directory = android(tmp_path)
    order, done = [], threading.Event()
    monkeypatch.setattr("androidtv.service.reconnect", lambda: (order.append("reconnect"), done.set()) and True)
    runtime.reconnect_delay = 0.3
    try:
        result = runtime.run("commands.put", {"name": "open.page", "definition": URL_DEF})
        order.append("reply")
        assert result["ok"], result
        assert not done.is_set()  # the reply is out before the session is dropped
        assert done.wait(5) and order == ["reply", "reconnect"]
        listed = runtime.run("commands.list", {})["payload"]["commands"]
        assert listed == [{"name": "open.page", "description": "Open a page.", "action": "url", "admitted": True}]
        assert "open.page" in runtime.specs()
        done.clear()
        assert runtime.run("commands.delete", {"name": "open.page"})["payload"]["deleted"]
        assert done.wait(5)
        assert runtime.run("commands.list", {})["payload"]["commands"] == []
        assert not (directory / "open.page.json").exists()
        assert not runtime.run("commands.put", {"name": "tv.launch", "definition": URL_DEF})["ok"]
        assert not runtime.run("commands.put", {"name": "Bad Name", "definition": URL_DEF})["ok"]
        assert not runtime.run("commands.put", {"name": "x.y", "definition": {**URL_DEF, "action": "nope"}})["ok"]
        assert not runtime.run("commands.put", {"name": "x.y", "definition": {**URL_DEF, "args": {"url": "{q}"}}})["ok"]
    finally:
        runtime.close()


def test_put_refuses_a_symlinked_folder_and_delete_refuses_symlinks(tmp_path):
    runtime, directory = android(tmp_path)
    try:
        directory.rmdir()
        target = tmp_path / "elsewhere"
        target.mkdir()
        os.symlink(target, directory)
        assert not runtime.run("commands.put", {"name": "open.page", "definition": URL_DEF})["ok"]
        assert list(target.iterdir()) == []
        directory.unlink()
        directory.mkdir()
        outside = tmp_path / "keep.json"
        outside.write_text("{}")
        os.symlink(outside, directory / "open.page.json")
        assert not runtime.run("commands.put", {"name": "open.page", "definition": URL_DEF})["ok"]
        assert not runtime.run("commands.delete", {"name": "open.page"})["ok"]
        assert outside.read_text() == "{}"
        assert not runtime.run("commands.delete", {"name": "../x"})["ok"]
    finally:
        runtime.close()


def test_custom_commands_respect_the_registration_budget(tmp_path):
    from musegadget.link_client import DeviceDescription, REGISTER_ID_BYTES, encode_message
    big = {**URL_DEF, "description": "y" * 20000}
    runtime, _ = android(tmp_path, {f"big.cmd{i:03d}": big for i in range(50)})
    try:
        specs = runtime.specs(node_id="homelink-000001", display_name="Test TV", version="1")
        admitted = [n for n in specs if n.startswith("big.")]
        assert 0 < len(admitted) < 50
        assert admitted == [f"big.cmd{i:03d}" for i in range(len(admitted))]
        encoded = encode_message(DeviceDescription("homelink-000001", "Test TV", "1", specs)
                                 .register_message("0" * REGISTER_ID_BYTES))
        assert len(encoded) <= MAX_CONTROL_MESSAGE_BYTES
        listed = runtime.run("commands.list", {})["payload"]["commands"]
        assert [c["admitted"] for c in listed].count(True) == len(admitted)
        assert not runtime.run("big.cmd049", {"u": "https://x.org"})["ok"]
    finally:
        runtime.close()


WRONG_TYPES = [
    {**URL_DEF, "action": ["url"]}, {**URL_DEF, "action": {"a": 1}}, {**URL_DEF, "action": 5},
    {**URL_DEF, "description": ["x"]}, {**URL_DEF, "required": []}, {**URL_DEF, "required": {"u": "string"}},
    {**URL_DEF, "required": {"u": {"type": ["string"], "description": "d"}}},
    {**URL_DEF, "required": {"u": {"type": "string", "description": 3}}},
    {**URL_DEF, "optional": {"v": {"type": "text", "description": "d"}}},
    {**URL_DEF, "timeout_ms": "5000"}, {**URL_DEF, "timeout_ms": True}, {**URL_DEF, "timeout_ms": 2.5},
    {**URL_DEF, "args": []}, {**URL_DEF, "args": {"url": ["{u}"]}},
]


def test_wrongly_typed_fields_are_skipped_refused_and_never_break_registration(tmp_path):
    runtime, directory = android(tmp_path, {"good.one": URL_DEF})
    try:
        for i, bad in enumerate(WRONG_TYPES):
            (directory / f"bad.n{i}.json").write_text(json.dumps(bad))
            result = runtime.run("commands.put", {"name": f"put.n{i}", "definition": bad})
            assert not result["ok"] and "command failed" not in result["error"], (i, result)
            assert not (directory / f"put.n{i}.json").exists()
        assert list(custom.load(directory, True, set())) == ["good.one"]
        specs = runtime.specs(node_id="homelink-000001", display_name="Test TV", version="1")
        assert "good.one" in specs and not [n for n in specs if n.startswith("bad.")]
    finally:
        runtime.close()


def test_commands_prefix_is_exact_and_reserved(tmp_path):
    runtime, directory = android(tmp_path, {"open.page": URL_DEF})
    try:
        assert not runtime.run("commands.put", {"name": "commands.foo", "definition": URL_DEF})["ok"]
        (directory / "commands.foo.json").write_text(json.dumps(URL_DEF))
        assert "commands.foo" not in custom.load(directory, False, set())
        assert not runtime.run("commands.foo", {"name": "open.page"})["ok"]
        assert (directory / "open.page.json").exists()
    finally:
        runtime.close()


def test_intent_send_name_is_reserved_and_intent_still_reaches_native(tmp_path):
    intent = {"description": "Send.", "action": "intent", "args": {"action": "android.intent.action.VIEW"}}
    shadow = {**URL_DEF}
    runtime, directory = android(tmp_path, {"send.it": intent, "intent.send": shadow}, developer=True)
    try:
        assert not runtime.run("commands.put", {"name": "intent.send", "definition": URL_DEF})["ok"]
        assert "intent.send" not in runtime.specs()
        assert runtime.run("send.it", {})["ok"]
        assert runtime.native.calls == [("intent.send", {"action": "android.intent.action.VIEW"})]
    finally:
        runtime.close()


# ---- the definition shape: upstream's drop-in format, with action and args instead of exec ----
from musegadget.commands import DEFAULT_TIMEOUT_MS, MAX_TIMEOUT_MS, PARAM_TYPES, TIMEOUT_GRACE_MS


def test_definitions_use_the_upstream_drop_in_shape():
    every_type = {f"p_{kind}": {"type": kind, "description": kind} for kind in PARAM_TYPES}
    full = {"description": "All types.", "required": {"u": {"type": "string", "description": "URL."}},
            "optional": every_type, "timeout_ms": MAX_TIMEOUT_MS, "action": "url", "args": {"url": "{u}"}}
    assert custom.validate(full, False) is full
    assert custom.command_spec(full) == {"description": "All types.", "required": full["required"],
                                         "optional": every_type, "timeout_ms": MAX_TIMEOUT_MS + TIMEOUT_GRACE_MS}
    # Like a drop-in: no params and no timeout_ms are fine, and the default timeout is upstream's.
    bare = {"description": "Bare.", "action": "scene", "args": {"id": "x"}}
    assert custom.command_spec(custom.validate(bare, False)) == {
        "description": "Bare.", "required": {}, "optional": {}, "timeout_ms": DEFAULT_TIMEOUT_MS + TIMEOUT_GRACE_MS}


@pytest.mark.parametrize("bad", [
    # The earlier "params" shape and upstream's own "exec" are not part of this format.
    {"description": "x", "params": {"u": {"type": "string", "description": "d", "required": True}},
     "action": "url", "args": {"url": "{u}"}},
    {**URL_DEF, "exec": ["/system/bin/sh"]},
    {**URL_DEF, "extra": 1},
    # Parameters are exactly {"type", "description"}, as in upstream.
    {**URL_DEF, "required": {"u": {"type": "string"}}},
    {**URL_DEF, "required": {"u": {"type": "string", "description": "d", "required": True}}},
    # A name can't be both required and optional.
    {**URL_DEF, "optional": {"u": {"type": "string", "description": "d"}}},
    # Upstream's timeout bounds.
    {**URL_DEF, "timeout_ms": 0}, {**URL_DEF, "timeout_ms": MAX_TIMEOUT_MS + 1},
    # Placeholders name declared parameters only.
    {**URL_DEF, "args": {"url": "{nope}"}},
    {"description": "  ", "action": "scene", "args": {"id": "x"}},
])
def test_definitions_outside_the_shape_are_refused(bad):
    with pytest.raises(custom.InvalidDefinition):
        custom.validate(bad, True)


def test_a_missing_optional_parameter_becomes_empty_text():
    d = {"description": "Say.", "required": {"a": {"type": "string", "description": "d"}},
         "optional": {"b": {"type": "integer", "description": "d"}},
         "action": "speech", "args": {"text": "{a}-{b}"}}
    assert custom.expand(d, {"a": "x"}) == ("speech.say", {"text": "x-"})
    assert custom.expand(d, {"a": "x", "b": 3}) == ("speech.say", {"text": "x-3"})
    with pytest.raises(ValueError):
        custom.expand(d, {"b": 3})


def test_timeout_is_registered_like_a_drop_in_and_passed_to_the_target(tmp_path, monkeypatch):
    say = {"description": "Say.", "required": {"t": {"type": "string", "description": "d"}},
           "timeout_ms": 45000, "action": "speech", "args": {"text": "{t}"}}
    runtime, _ = android(tmp_path, {"say.it": say, "say.default": {**say, "timeout_ms": DEFAULT_TIMEOUT_MS}})
    seen = []
    execute = runtime._execute
    monkeypatch.setattr(runtime, "_execute", lambda c, p, t=None, i=False: seen.append((c, t, i)) or execute(c, p, t, i))
    try:
        specs = runtime.specs()
        assert specs["say.it"]["timeout_ms"] == 45000 + TIMEOUT_GRACE_MS
        assert specs["say.default"]["timeout_ms"] == DEFAULT_TIMEOUT_MS + TIMEOUT_GRACE_MS
        assert runtime.run("say.it", {"t": "hi"})["ok"]
        assert seen == [("say.it", None, False), ("speech.say", 45000, True)]
        assert runtime.native.calls == [("speech.say", {"text": "hi"})]
        # Muse sees the shape it must send.
        put = specs["commands.put"]["description"]
        assert "required" in put and "optional" in put and "timeout_ms" in put and "params" not in put
    finally:
        runtime.close()


def test_expand_stops_once_the_output_passes_128_kib():
    d = {"description": "Say.", "required": {"a": {"type": "string", "description": "d"}},
         "action": "speech", "args": {"text": "{a}" * 100}}
    assert custom.expand(d, {"a": "x" * 1300})[1]["text"] == "x" * 130000
    with pytest.raises(ValueError, match="128 KiB"):
        custom.expand(d, {"a": "x" * 1400})
    many = {**d, "args": {"parts": ["{a}"] * 100}}
    with pytest.raises(ValueError, match="128 KiB"):
        custom.expand(many, {"a": "x" * 1400})


def test_the_internal_flag_is_keyword_only(tmp_path):
    runtime, _ = android(tmp_path, developer=True)
    try:
        with pytest.raises(TypeError):
            runtime.run("intent.send", {"action": "x"}, None, True)
        assert runtime.native.calls == []
    finally:
        runtime.close()


# ---- substituted values still meet the target's own rules and local settings ----

def test_a_home_command_is_refused_while_home_assistant_actions_are_off(tmp_path, monkeypatch):
    lamp = {"description": "Lamp.", "required": {"room": {"type": "string", "description": "d"}},
            "action": "home", "args": {"domain": "light", "service": "turn_on", "entity_id": "light.{room}"}}
    runtime, _ = android(tmp_path, {"lamp.on": lamp}, ha_url="http://127.0.0.1:9", ha_token="t", ha_actions=False)
    requests = []
    monkeypatch.setattr(runtime.home, "request", lambda *a, **k: requests.append(a))
    try:
        refused = runtime.run("lamp.on", {"room": "kitchen"})
        assert not refused["ok"] and "enable Home Assistant actions" in refused["error"]
        assert requests == [] and runtime.native.calls == []
    finally:
        runtime.close()
    runtime, _ = android(tmp_path, {"lamp.on": lamp}, ha_url="http://127.0.0.1:9", ha_token="t", ha_actions=True)
    monkeypatch.setattr(runtime.home, "request", lambda *a, **k: requests.append(a))
    try:
        # Allowed actions, but the substituted value breaks home.call's entity rule.
        refused = runtime.run("lamp.on", {"room": "*"})
        assert not refused["ok"] and "explicit entity IDs" in refused["error"]
        assert requests == [] and runtime.native.calls == []
    finally:
        runtime.close()


def test_an_mqtt_command_is_refused_while_publishing_is_off_or_outside_the_prefix(tmp_path, monkeypatch):
    note = {"description": "Note.", "required": {"room": {"type": "string", "description": "d"}},
            "action": "mqtt", "args": {"topic": "muse/{room}", "payload": "on"}}
    runtime, _ = android(tmp_path, {"note.room": note}, mqtt_host="127.0.0.1", mqtt_publish=False)
    try:
        refused = runtime.run("note.room", {"room": "kitchen"})
        assert not refused["ok"] and "enable MQTT publishing" in refused["error"]
        assert runtime.native.calls == [] and runtime.mqtt.client is None
    finally:
        runtime.close()
    runtime, directory = android(tmp_path, {"note.room": note}, mqtt_host="127.0.0.1", mqtt_publish=True, mqtt_prefix="muse")
    try:
        for room in ("#", "a/+"):
            refused = runtime.run("note.room", {"room": room})
            assert not refused["ok"] and "beneath the configured prefix" in refused["error"], room
        outside = {**note, "args": {"topic": "{room}/x", "payload": "on"}}
        (directory / "note.out.json").write_text(json.dumps(outside))
        runtime._reload_custom()
        refused = runtime.run("note.out", {"room": "other"})
        assert not refused["ok"] and "beneath the configured prefix" in refused["error"]
        assert runtime.native.calls == [] and runtime.mqtt.client is None
    finally:
        runtime.close()


# ---- reconnect after a command change: one timer, held back while a reply is pending ----
from androidtv import chat


class FakeTimer:
    def __init__(self, delay, fn):
        self.delay, self.fn = delay, fn
        self.daemon = self.started = self.cancelled = self.fired = False

    def start(self):
        self.started = True

    def cancel(self):
        self.cancelled = True


class Timers:
    """Stands in for threading.Timer: nothing runs until the test fires it."""

    def __init__(self):
        self.made = []

    def __call__(self, delay, fn):
        timer = FakeTimer(delay, fn)
        self.made.append(timer)
        return timer

    def live(self):
        return [t for t in self.made if t.started and not t.cancelled and not t.fired]

    def fire(self):
        live = self.live()
        assert len(live) == 1, live
        live[0].fired = True
        live[0].fn()


def controlled(tmp_path, monkeypatch, now=None):
    runtime, directory = android(tmp_path)
    runtime.reconnect_delay = 1.5
    timers, reconnects = Timers(), []
    runtime._new_timer = timers
    if now is not None:
        runtime._now = lambda: now[0]
    monkeypatch.setattr("androidtv.service.reconnect", lambda: reconnects.append(1) or True)
    return runtime, directory, timers, reconnects


def test_a_burst_of_changes_reconnects_once(tmp_path, monkeypatch):
    runtime, _, timers, reconnects = controlled(tmp_path, monkeypatch)
    try:
        assert runtime.run("commands.put", {"name": "a.one", "definition": URL_DEF})["ok"]
        assert runtime.run("commands.put", {"name": "b.two", "definition": URL_DEF})["ok"]
        assert runtime.run("commands.delete", {"name": "a.one"})["ok"]
        assert len(timers.live()) == 1 and timers.live()[0].delay == 1.5
        assert reconnects == []
        timers.fire()
        assert reconnects == [1] and timers.live() == []
    finally:
        runtime.close()


def test_reconnect_waits_for_a_chat_send_in_flight(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)  # AF_UNIX paths are short on macOS
    monkeypatch.setenv("MUSEGADGET_SOCKET", "s.sock")
    runtime, _, timers, reconnects = controlled(tmp_path, monkeypatch)
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind("s.sock")
    srv.listen(1)
    accepted, release, results = threading.Event(), threading.Event(), []

    def serve():
        conn, _ = srv.accept()
        buf = b""
        while not buf.endswith(b"\n"):
            buf += conn.recv(65536)
        accepted.set()
        release.wait(10)
        conn.sendall(b'{"ok": true, "reply": "made it"}\n')
        conn.close()
        srv.close()

    threading.Thread(target=serve, daemon=True).start()
    sender = threading.Thread(target=lambda: results.append(chat.send("make a command", wait_s=60)), daemon=True)
    try:
        sender.start()
        assert accepted.wait(5)
        assert runtime.run("commands.put", {"name": "a.one", "definition": URL_DEF})["ok"]
        timers.fire()
        timers.fire()
        assert reconnects == [] and len(timers.live()) == 1  # held back, not dropped
        release.set()
        sender.join(5)
        assert results == [{"ok": True, "reply": "made it"}] and chat.in_flight() == 0
        timers.fire()
        assert reconnects == [1] and timers.live() == []
    finally:
        release.set()
        runtime.close()


def test_reconnect_gives_up_waiting_after_130_seconds(tmp_path, monkeypatch):
    now = [1000.0]
    runtime, _, timers, reconnects = controlled(tmp_path, monkeypatch, now)
    held = False
    try:
        assert runtime.run("commands.put", {"name": "a.one", "definition": URL_DEF})["ok"]
        with runtime._lifecycle:
            runtime._active_commands += 1  # a command that never finishes
            held = True
        while not reconnects and now[0] < 1300:
            now[0] += 1.5
            timers.fire()
        assert reconnects == [1] and timers.live() == []
        assert 1130 <= now[0] < 1131.5
    finally:
        if held:
            with runtime._lifecycle:
                runtime._active_commands -= 1
        runtime.close()
