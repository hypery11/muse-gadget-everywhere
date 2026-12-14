# Extending the gadget

## Custom commands (developer mode)

In trusted developer mode you can add your own commands without changing the app. Put one JSON file per command in:

    <app files>/workspace/commands.d/

The file name is the command name, for example `pump.set.json` registers `pump.set`. Names are lowercase words joined by dots, and the prefixes `system.`, `file.`, `device.` and `link.` are reserved. The format is the same as the upstream Muse gadget SDK:

```json
{
  "description": "Switch the garden pump on or off.",
  "exec": ["/system/bin/cat"],
  "required": {"on": {"type": "boolean", "description": "true for on."}},
  "optional": {},
  "timeout_ms": 10000
}
```

- `exec` is the program and its arguments. It starts with an absolute path and runs with no shell, as the app's user.
- The declared parameters arrive as one JSON object on stdin, for example `{"on": true}`. There is no argument templating.
- A JSON object on stdout becomes the result; any other output is returned as `{"output": ...}`. A non-zero exit, or running past `timeout_ms` (default 30 seconds), is an error.
- The folder is read once, when the service starts. A file with a problem is logged and skipped.
- A name that matches a built-in command keeps the built-in; the clash is logged by name.

Commands are offered to Muse, and can run, only while developer mode is on. Developer mode already allows `system.run`, so keeping the folder in the workspace does not widen what the app permits.

The registration sent to Muse has a size limit. Built-in commands are always included, then custom commands in name order while they fit. Commands that don't fit are skipped and logged by name.

## Android custom commands

Android custom commands are small commands made from the things the app can already do: open an app or page, run a scene, call Home Assistant, publish to MQTT, speak, or show a card. They work in normal mode, with no developer mode needed. Put one JSON file per command in:

    <app files>/workspace/android-commands.d/

The file name is the command name, for example `lamp.on.json` registers `lamp.on`. Names follow the same rules as above, and a name that matches a built-in command is skipped. Muse can create and remove them too, with `commands.put`, `commands.list` and `commands.delete`. Changes appear after a short reconnect, a second or two after the reply.

Open a page, with a parameter filled in:

```json
{
  "description": "Open a web page on the TV.",
  "params": {"page": {"type": "string", "description": "Full http(s) address.", "required": true}},
  "action": "url",
  "args": {"url": "{page}"}
}
```

Run a saved scene:

```json
{
  "description": "Start the movie night scene.",
  "params": {},
  "action": "scene",
  "args": {"id": "movie-night"}
}
```

`{name}` in any text value of `args` is replaced with that parameter's value. A placeholder that isn't declared in `params`, or a missing required parameter, is an error and nothing runs.

| action | runs | `args` |
| --- | --- | --- |
| `launch` | `tv.launch` | `package` |
| `url` | `tv.launch` (http or https only) | `url` |
| `scene` | `automation.run` | `id` |
| `home` | `home.call` | `domain`, `service`, `entity_id`, optional `data` |
| `mqtt` | `mqtt.publish` | `topic`, `payload` |
| `speech` | `speech.say` | `text`, optional `language`, `rate` |
| `screen` | `screen.show` | the `screen.show` fields |
| `intent` | `intent.send` | `action`, optional `data`, `package`, `extras` (developer mode only) |

The command then runs exactly as if Muse had called the target itself, so the target's own checks and your local settings still apply: Home Assistant actions and MQTT publishing stay off until you allow them.

In normal mode only the actions above `intent` work. `intent` starts an Android activity from an intent and needs trusted developer mode, both when saving and when running; without it, such files are skipped.

Files must be plain files (no symlinks), at most 64 KiB each, and at most 50 of them. They count toward the same registration size limit as other commands; ones that don't fit are skipped and logged by name. `commands.list` shows whether each one was included.
