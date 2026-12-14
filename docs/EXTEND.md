# Extending the gadget

Other apps and scripts can send things to your Muse through the Android share menu or an automation broadcast, and you can add your own commands in two ways. Everything here is also covered by the [security notes](#security).

## Share to Muse

Choose **Muse** in the Android share menu to send text, a photo or a file from another app.

- Text and photos are sent as a chat message. A photo can carry a caption. Photos are shrunk to a JPEG with a long edge of 1600 px and at most 2 MiB first.
- Any other file is uploaded to your Muse's file storage, up to 8 MiB. Muse may refuse an upload; the screen says so.
- Nothing is read or sent until you press the send button. The reply from Muse is shown on the same screen.
- The service must be running. The screen works with a remote on a TV.

## Automation broadcast

Another app, or `adb`, can send one message to Muse with a broadcast. It is off by default. Turn it on in **Settings** (Allow other apps to message Muse); the same page shows the key and can make a new one.

```sh
adb shell 'am broadcast -n ai.muse.gadgeteverywhere/.SendToMuseReceiver -a ai.muse.gadgeteverywhere.action.SEND_TO_MUSE --es key YOUR_KEY --es text "Turn the lights off" --ei wait_s 30'
```

The single quotes keep your computer's shell from touching the command; the double quotes are for the shell on the device, which would otherwise split the message into separate words. Use `--es` for string extras (`key`, `text`, `session_id`, `image_uri`) and `--ei` for the number `wait_s`.

Extras:

| Extra | Meaning |
| --- | --- |
| `key` | Required. The automation key from Settings. |
| `text` | Required. The message. |
| `session_id` | Optional. Continue a specific chat session; the default is the main chat. |
| `image_uri` | Optional. A `content://` image to send with the message. |
| `wait_s` | Optional. How long to wait for Muse's answer, 0 to 120 seconds; default 60. |
| `reply` | Optional. A `PendingIntent` that receives the result. |

To get the answer back, pass `reply` as a **broadcast** `PendingIntent`. On Android 12 (API 31) and later it must be created with `FLAG_MUTABLE` so the result can be added, and on Android 14 (API 34) and later it must be explicit (`setPackage` or a component). Only broadcast `PendingIntent`s are fired on Android 12 and later. The result carries `ok` (boolean) and either `reply` (Muse's answer) or `error` (a short reason). An empty `reply` with `ok` true can mean Muse sent no answer within `wait_s`.

Things to know:

- A broadcast has about 10 seconds before Android may stop the receiver. The app reads and shrinks `image_uri` inside that window, so the image must be readable and small enough to prepare in time; the wait for Muse's answer happens afterwards.
- At most 30 messages per minute are accepted once the key has checked out. Further messages get an error reply (if you passed `reply`) and are not sent.
- A wrong key, or automation turned off, sends nothing; the reply says why only if a `reply` was given.
- The key is stored in the app's private settings and shown in Settings. It is never written to logs, and neither are messages or replies.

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
- The folder is read once, when the service starts, and used only in developer mode. A file with a problem is logged and skipped.
- `file.write` can write into the workspace, including `commands.d`. A file written there is picked up only at the next service start, and only while developer mode is on.
- A name that matches a built-in command keeps the built-in; the clash is logged by name.

Commands are offered to Muse, and can run, only while developer mode is on. Developer mode already allows `system.run`, so keeping the folder in the workspace does not widen what the app permits.

The registration sent to Muse has a size limit. Built-in commands are always included, then custom commands in name order while they fit. Commands that don't fit are skipped and logged by name.

## Android custom commands

Android custom commands are small commands made from the things the app can already do: open an app or page, run a scene, call Home Assistant, publish to MQTT, speak, or show a card. They work in normal mode, with no developer mode needed. Put one JSON file per command in:

    <app files>/workspace/android-commands.d/

The file name is the command name, for example `lamp.on.json` registers `lamp.on`. Names follow the same rules as above, and a name that matches a built-in command is skipped. Muse can create and remove them too, with `commands.put`, `commands.list` and `commands.delete`. Changes appear after a short reconnect, a second or two after the reply. If you edit the folder by hand, the change applies at the next registration: reconnect or restart the service.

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

`{name}` in any text value of `args` is replaced with that parameter's value, inserted as plain text exactly as `str()` would print it: a number 3 becomes `3`, a boolean true becomes `True`, and nothing is URL-encoded. A placeholder that isn't declared in `params`, or a missing required parameter, is an error and nothing runs.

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

## Security

- Other apps can reach Muse only in two ways: the share menu, where you press send yourself, and the automation broadcast, which is off until you turn it on and needs the key every time. The key is compared in constant time and rate limited.
- Anything an app sends goes to your Muse as if you had typed it, so treat the key like a password. Make a new key in Settings if it leaks.
- Android custom commands only call things the app already does, with the same local checks as before. Home Assistant actions and MQTT publishing stay off until allowed. The `intent` action and the drop-in folder `commands.d` need trusted developer mode, which already allows running shell commands.
- Because `file.write` can write into the workspace, a command from Muse in developer mode can add a drop-in command. It loads only at the next service start and is offered only while developer mode is on.
- The automation key, messages and replies are not written to logs. Tokens are kept out of logs and health check reports. Device ids show only their last six characters.
