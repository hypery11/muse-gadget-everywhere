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
