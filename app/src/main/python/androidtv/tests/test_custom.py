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
