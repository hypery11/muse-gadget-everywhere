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
import threading

import pytest

from androidtv import custom
from androidtv.commands import catalog

URL_DEF = {"description": "Open a page.", "params": {"u": {"type": "string", "description": "URL.", "required": True}},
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
    d = {"description": "x", "params": {"a": {"type": "string", "description": "d", "required": True}},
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
    scene = {"description": "Movie.", "params": {}, "action": "scene", "args": {"id": "movie"}}
    runtime, _ = android(tmp_path, {"movie.night": scene})
    try:
        assert runtime.run("automation.put", {"id": "movie", "actions": [{"command": "screen.clear"}]})["ok"]
        assert runtime.run("movie.night", {})["ok"]
        assert [c[0] for c in runtime.native.calls] == ["screen.clear"]
    finally:
        runtime.close()


def test_intent_actions_need_developer_mode(tmp_path):
    intent = {"description": "Send.", "params": {}, "action": "intent", "args": {"action": "android.intent.action.VIEW"}}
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
    {**URL_DEF, "description": ["x"]}, {**URL_DEF, "params": []}, {**URL_DEF, "params": {"u": "string"}},
    {**URL_DEF, "params": {"u": {"type": ["string"], "description": "d"}}},
    {**URL_DEF, "params": {"u": {"type": "string", "description": 3}}},
    {**URL_DEF, "params": {"u": {"type": "string", "required": "yes"}}},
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
    intent = {"description": "Send.", "params": {}, "action": "intent", "args": {"action": "android.intent.action.VIEW"}}
    shadow = {**URL_DEF}
    runtime, directory = android(tmp_path, {"send.it": intent, "intent.send": shadow}, developer=True)
    try:
        assert not runtime.run("commands.put", {"name": "intent.send", "definition": URL_DEF})["ok"]
        assert "intent.send" not in runtime.specs()
        assert runtime.run("send.it", {})["ok"]
        assert runtime.native.calls == [("intent.send", {"action": "android.intent.action.VIEW"})]
    finally:
        runtime.close()
