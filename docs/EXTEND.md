# Extending the gadget

Other apps and scripts can send things to your Muse through the Android share menu or an automation broadcast, and you can add your own commands in two ways. Everything here is also covered by the [security notes](#security).

## Share to Muse

Choose **Muse** in the Android share menu to send text, a photo or a file from another app.

- Text and photos are sent as a chat message. A photo can carry a caption. Photos are shrunk to a JPEG with a long edge of 1600 px and at most 2 MiB first.
- Shared text can be up to 32 KiB, and the screen shows all of it before you send. Longer text is refused on the same screen and nothing is sent; save it to a file and share the file instead.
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
| `image_uri` | Optional. A `content://` image to send with the message. The provider must belong to another app (not this one), and the caller must let `ai.muse.gadgeteverywhere` read it: call `grantUriPermission("ai.muse.gadgeteverywhere", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)` first, or put the URI in the broadcast's `ClipData` and add `FLAG_GRANT_READ_URI_PERMISSION`. |
| `wait_s` | Optional. How long to wait for Muse's answer, 0 to 120 seconds; default 60. With 0 the message is sent without waiting: the result has `ok` true and an empty `reply` once it is out. |
| `reply` | Optional. A `PendingIntent` that receives the result. |

To get the answer back, pass `reply` as a **broadcast** `PendingIntent`. On Android 12 (API 31) and later it must be created with `FLAG_MUTABLE` so the result can be added, and on Android 14 (API 34) and later it must be explicit (`setPackage` or a component). Only broadcast `PendingIntent`s are fired on Android 12 and later. The result carries `ok` (boolean) and either `reply` (Muse's answer) or `error` (a short reason). An empty `reply` with `ok` true can mean Muse sent no answer within `wait_s`.

Things to know:

- A broadcast has about 10 seconds before Android may stop the receiver. The app reads and shrinks `image_uri` inside that window, because read access granted through the broadcast's flags (`ClipData` with `FLAG_GRANT_READ_URI_PERMISSION`) can end as soon as the receiver finishes; a `grantUriPermission` grant lasts until you revoke it. So the image must be readable and small enough to prepare in time; the wait for Muse's answer happens afterwards.
- At most 30 messages per minute are accepted once the key has checked out. Further messages get an error reply (if you passed `reply`) and are not sent.
- A wrong key, or automation turned off, sends nothing; the reply says why only if a `reply` was given. Android 10 and 11 (API 29 and 30) get no reply in these two cases.
- Replies that refuse a message before it is accepted (automation off, wrong key, too many messages) are capped at 10 per minute; past that the message is still refused, silently.
- A broadcast that already carries an `ok` extra is ignored: it is a result coming back, for example from a `reply` aimed at this receiver. On Android 12 and later an immutable `reply` is never fired, since it couldn't carry the result.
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

A file has the same shape as an upstream drop-in (above), with `action` and `args` in place of `exec`:

| Key | Meaning |
| --- | --- |
| `description` | Required. What the command does; Muse reads it. |
| `required`, `optional` | Optional. Parameters as in upstream: `{"name": {"type": ..., "description": ...}}`, exactly those two keys, with type `string`, `integer`, `number`, `boolean`, `object` or `array`. A name can't be in both. Parameter names are letters, digits and `_` (up to 32), so they work as placeholders. |
| `timeout_ms` | Optional. 1 to 600000, default 30000, as for drop-ins: Muse waits this long plus 5 seconds for the result. The value is passed on to the target command, but the target's own limits apply; a scene, for example, runs to its end even after Muse has stopped waiting. |
| `action` | Required. What to run, from the table below. |
| `args` | The parameters of that command, with `{name}` placeholders. |

Any other key is refused.

Open a page, with a parameter filled in:

```json
{
  "description": "Open a web page on the TV.",
  "required": {"page": {"type": "string", "description": "Full http(s) address."}},
  "action": "url",
  "args": {"url": "{page}"}
}
```

Run a saved scene, with Muse waiting up to two minutes for it:

```json
{
  "description": "Start the movie night scene.",
  "timeout_ms": 120000,
  "action": "scene",
  "args": {"id": "movie-night"}
}
```

`{name}` in any text value of `args` is replaced with that parameter's value, inserted as plain text exactly as `str()` would print it: a number 3 becomes `3`, a boolean true becomes `True`, and nothing is URL-encoded. A placeholder may only name a parameter declared in `required` or `optional`. A missing required parameter is an error and nothing runs; a missing optional parameter becomes empty text. If the filled-in command would exceed 128 KiB, nothing runs.

| action | runs | `args` |
| --- | --- | --- |
| `launch` | `tv.launch` | `package` |
| `url` | `tv.launch` (http or https only) | `url` |
| `scene` | `automation.run` | `id` |
| `home` | `home.call` | `domain`, `service`, `entity_id`, optional `data` |
| `mqtt` | `mqtt.publish` | `topic`, `payload` |
| `speech` | `speech.say` | `text`, optional `language`, `rate` |
| `screen` | `screen.show` | the `screen.show` fields |
| `intent` | `intent.send` | `action`, optional `data`, `package`, `extras`, `target`, `component` (developer mode only) |

The command then runs exactly as if Muse had called the target itself, so the target's own checks and your local settings still apply: Home Assistant actions and MQTT publishing stay off until you allow them.

In normal mode only the actions above `intent` work. `intent` starts an Android activity, sends a broadcast or starts a service from an intent, and needs trusted developer mode, both when saving and when running; without it, such files are skipped.

`intent` takes two more optional arguments. `target` is `activity` (the default), `broadcast` or `service`. `component` is `<package>/<class>` and makes the intent explicit; a class that starts with `.` is under that package, as with `am`. Both must be fixed text in the file: they can't contain `{placeholders}`, so the target is the same on every run. A `service` needs a `component`. Neither `component` nor `package` may name this app. Anything else is refused. A service can be started only while the app is on screen; otherwise the command reports "this service can't be started from the background". The result is `{"state": "dispatched", "target": ...}`. Example, a broadcast to one receiver:

```json
{
  "description": "Tell my receiver to switch the lights.",
  "optional": {"scene": {"type": "string", "description": "Scene name."}},
  "action": "intent",
  "args": {
    "action": "com.example.lights.SET_SCENE",
    "target": "broadcast",
    "component": "com.example.lights/.SceneReceiver",
    "extras": {"scene": "{scene}"}
  }
}
```

Files must be plain files (no symlinks), at most 64 KiB each, and at most 50 of them. They count toward the same registration size limit as other commands; ones that don't fit are skipped and logged by name. `commands.list` shows whether each one was included.

## Security

- Other apps can reach Muse only in two ways: the share menu, where you press send yourself, and the automation broadcast, which is off until you turn it on and needs the key every time. The key is compared in constant time. Messages that pass the key check are rate limited to 30 per minute, and replies that refuse a message are capped at 10 per minute.
- Anything an app sends goes to your Muse as if you had typed it, so treat the key like a password. Make a new key in Settings if it leaks.
- Android custom commands only call things the app already does, with the same local checks as before. Home Assistant actions and MQTT publishing stay off until allowed. The `intent` action and the drop-in folder `commands.d` need trusted developer mode, which already allows running shell commands.
- Because `file.write` can write into the workspace, a command from Muse in developer mode can add a drop-in command. It loads only at the next service start and is offered only while developer mode is on.
- Outside trusted developer mode, nothing on this page can turn Hey Muse on; [only a person at the device can](SECURITY.md#when-the-microphone-is-on). Once it listens, what the app says and the media that it plays do not start a call; other apps, media cast to another device, TV programmes and other devices still can if they say the words.
- The automation key, messages and replies are not written to logs. Tokens are kept out of logs and health check reports. Device ids show only their last six characters.
