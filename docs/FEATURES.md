# Using the Android device runtime

The same validated command interface serves Muse, **Device controls**, and local scenes. Run `device.capabilities` first: available hardware, permissions, speech engine readiness and command names are returned from this device.

## Display, media and speech

| Command | Parameters | Observed outcome |
|---|---|---|
| `screen.show` | Optional `title`, `text`, `image`, `buttons: [{id,label}]`, `ttl_s` | Requested job; `screen.status` confirms rendering and image completion |
| `screen.clear`, `screen.status` | None | Hidden/rendered state of this app's screen |
| `media.play` | `url`; optional `queue`, `subtitle`, `mime`, `title` | Native player job, then `media.status` shows playing/buffering/error |
| `media.control` | `action`: pause/resume/stop/next/previous/seek/volume; `value` for seek seconds or volume 0–1 | Observed player state, position and queue index |
| `media.cache` | HTTP(S) `url`, relative destination `path` | Atomic workspace download, up to 64 MiB per file |
| `speech.say` | `text`; optional BCP-47 `language`, `rate` 0.5–2 | Queued utterance; `speech.status` confirms speaking/completed/error |
| `speech.stop`, `speech.status` | None | Installed engine and utterance state |

Native playback works without a Cast receiver. HLS, DASH, normal media files, VTT/SRT subtitles, queues, seeking, audio focus and Android MediaSession are supported; DRM provisioning is not implemented. Codecs depend on the device. MediaSession controls this app's player, not arbitrary apps.

`screen.show`, `media.play`, `tv.launch`, camera and voice screens need a visible app or Android's overlay exemption. `tv.launch` reports **dispatched**: Android does not provide confirmation that another app rendered successfully. HTTP(S) URLs and installed package names are accepted; arbitrary `intent://` URIs are rejected.

A useful first command:

```json
{"command":"screen.show","params":{"title":"Muse is ready","text":"Native display on this Android device","buttons":[{"id":"continue","label":"Continue"}],"ttl_s":60}}
```

An offline scene, saved with `automation.put` and run with `automation.run`:

```json
{"id":"welcome","actions":[{"command":"screen.show","params":{"title":"Welcome","text":"Everything in this scene runs locally."}},{"command":"speech.say","params":{"text":"Welcome","language":"en-US"}}]}
```

## Alarms and timers

Open **Home → Alarms and timers**, or ask Muse. Both use the same list.

| Command | Parameters | Result |
|---|---|---|
| `alarm.set` | `time` as `HH:MM` on the 24-hour clock; optional `days` (`mon` to `sun`) and `label` | Its `id`, `rings_at`, the time zone, `exact`, and `screen`: false means that it can only sound |
| `timer.set` | `seconds` (1 to 604800); optional `label` | The same |
| `alarm.list` | None | All alarms and timers, and what is ringing now |
| `alarm.delete` | `id` | Whether there was one |
| `alarm.stop` | None | Whether something was ringing |

Without `days`, an alarm rings once. There can be 50 alarms and timers.

- They ring without a network, without Muse and while the service is stopped. The sound is the device's own alarm sound.
- The screen that comes up has **Stop** and **Snooze**, which rings again after 9 minutes. Back means snooze. On a TV, leaving the screen does, too. If nobody reacts, the sound stops after 10 minutes.
- On a TV, the screen needs **Display over other apps**. Without it you only hear the alarm: open the app to stop it, or ask Muse to.
- An alarm that comes during a call gives a short sound and rings when the call is over.
- While an alarm or a call from Muse rings, nothing that Muse opens covers it. A card waits until it is over (`screen.show` then answers `waiting`); the player, the camera, voice input and other apps are refused.
- After a restart, an app update or a change of the clock or the time zone, they are set again. An alarm is for the time that the device shows; a timer keeps running whatever the clock says.
- If the device was off at the time, an alarm still rings up to 10 minutes late. After that it counts as missed: the alarm list shows it once, a phone or tablet shows a notification too, and Muse gets the event `alarm.missed` when **Forward device events to Muse** is on.
- A phone or tablet with a screen lock has to be unlocked once after a restart before alarms ring. If you force-stop the app in Android's settings, they ring again only after you have opened it.

## Standby screen

**Home → Standby screen** shows the time, the date, the next alarm, the connection and Muse's latest card on black. It moves a little every minute, so that nothing burns into the display. Any key or touch ends it.

It is also a screen saver for Android: choose **Muse standby** in the system's screen saver settings. Many TVs list only their own there. You can choose it once [from a computer](GETTING_STARTED.md#install):

```sh
adb shell settings put secure screensaver_components ai.muse.gadgeteverywhere/ai.muse.gadgeteverywhere.StandbyDream
adb shell settings put secure screensaver_enabled 1
```

A card stays for 12 hours at most, or as long as its `ttl_s` says. `screen.clear` removes it. Only its title and text are shown, it is kept only in memory, and a locked device hides it. If other people see the screen, you can switch on **Don't keep Muse's last card on the standby screen** under **Settings → Events & advanced access**.

## Cast receivers and installed apps

`apps.list` returns visible launchable package names. `tv.launch` accepts one as `target`. `cast.discover` performs a bounded LAN mDNS discovery; `cast.devices` retains the results across restarts. Set an alias and room with `cast.name` using the discovered `id`.

`tv.cast` accepts `action` (`status`, `play_url`, `play`, `pause`, `stop`, `volume`), an optional `host` or remembered `device` ID/name/room, and action parameters `url`, `mime`, `stream`, or `value`. Ambiguous names are rejected. With no target, Cast-to-self uses the Android device's IPv4 address; this requires an actual Cast receiver on that device.

Cast commands are serialized. Play/pause/stop and volume require receiver state confirmation. A buffering or paused `play_url` response says **accepted**, not playing. Cast protocol acknowledgements cannot prove audible sound or what a physical TV panel displays.

## Camera, OCR and push-to-talk

`camera.capture` opens a visible camera screen. The user grants permission and taps **Take photo**; the JPEG is stored beneath `workspace/camera/`. `vision.analyze` accepts a workspace image `path` and `mode` (`text`, `barcode`, `both`). OCR and barcode models are bundled and run on device. Images are not uploaded by these commands. OCR supports Chinese and Latin text; this is not a general image-captioning model.

`voice.listen` opens a visible push-to-talk screen. Recording begins only after the user taps **Listen** and grants microphone access. On-device recognition is offered only when Android reports it available. The other speech engine may send audio to its provider, as stated on screen. Review/edit the transcript before sending it to Muse. Sending it also creates the local event `voice.text`, so a scene can confirm it at once. Local phrases pause/resume/stop (English or Chinese) or `scene NAME` invoke the local player/scenes. This screen does not listen for a wake phrase; [Hey Muse](#hey-muse) does. [When the microphone is on](SECURITY.md#when-the-microphone-is-on) lists every use of it.

Chromecast has no app microphone/camera in the tested configuration. A remote's Assistant microphone is not treated as an ordinary app microphone.

## Voice and video calls

Open **Chat → Call Muse** and choose **Call** or **Video call**. The device has to be paired, and Home has to say **Connected to your Muse**. Both kinds need a microphone. A TV without one needs a USB, wired or Bluetooth headset.

With a Bluetooth headset connected, you talk and listen through it, in calls and voice notes. On Android 12 and later this needs the **Nearby devices** permission, which pairing asks for. Hey Muse keeps using the device's own microphone, so it doesn't drain the headset.

| | Voice call | Video call |
|---|---|---|
| On the screen | What Muse says, as text | Muse's picture, without text |
| Camera | Not used | Not used: you see Muse, Muse doesn't see you |
| You leave the call screen on a phone or tablet | The call goes on, with a notification and **Hang up** | The same; the picture is back when you return |
| You leave it on a TV | The call ends | The call ends |
| On a TV, Muse shows a card | The call goes on, with a small sign in the top corner | The same; the picture is back when you close the card |
| On a TV, Muse or another app opens another screen, for example a film | The call ends | The call ends |

If the app's notifications are off, leaving the screen ends the call on a phone or tablet, too.

A call also ends after about 45 seconds in which nobody speaks, after 5 minutes, when the only microphone is unplugged, and when the service stops.

It ends, too, when something else takes over the sound, as music and video apps do when they start to play, or a video that Muse plays on this device. The app then says "Call audio stopped". A short sound, such as a notification, does not end it.

- Muse can be on one call at a time. Calling from here ends a call that's going on in the Muse app.
- Muse doesn't hear you while it speaks. **Device → Settings → Voice calls → Full duplex (use headphones)** changes that for all calls. Without headphones, Muse may then hear itself.
- **Muse refused the call (HTTP 404)** means that Muse's servers did not open the call. Calls may not be turned on for your account yet; whether the Muse app on your phone offers calls can tell you more. The call screen then has a button for push-to-talk or, without a speech recognizer, for a voice note. Both go to the chat.
- **Video stopped** means that this device could not show the picture. The call goes on with sound.
- No **Video call** button? The health check under **Device → Diagnostics & setup** says why, in the line "Video calls".

### When Muse calls you

With `call.request`, Muse makes this device ring and shows its `reason` (up to 200 characters); `video: true` asks for a video call. That is all it can do: **the microphone stays off until somebody presses Answer.**

- After 45 seconds it stops ringing. Muse then has to wait a minute before it can ring again, and 5 minutes if you declined.
- It does not ring during a call or an alarm, while Do Not Disturb is on, without a microphone, or before somebody has made the first call from this device. Muse is told the reason and can write to you instead. If the device is on silent, the call only shows; on vibrate, it vibrates too.
- On a TV, the screen needs **Display over other apps**, unless the app is open. Ringing can wake a TV that sleeps.
- On a locked device, unlock it to see the reason and to answer, because whoever answers can ask Muse about you. A connected Bluetooth headset can answer without unlocking, as with any phone call.
- With a Bluetooth headset, its call button or gesture answers, declines and hangs up a call from Muse (Android 8 and later). The headset also rings while the phone is on silent or vibrate (Android 9 and later).
- The result is an event: `call.answered`, `call.declined` or `call.missed`. Muse gets it by itself only if **Forward device events to Muse** is on.
- You can turn this off: **Device → Settings → Voice calls → Don't let Muse call this device**.

## Hey Muse

Say "Hey Muse" and a voice call starts, without touching the device. It starts voice calls only, not video calls.

It is **off until you turn it on**, and it is experimental. The Muse SDK's own figures say how often it hears the words (measured with synthetic voices) and how often it starts by mistake (measured with 23.5 hours of recorded speech, music and noise). [Tell us how well it hears you](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).

| Sensitivity | "Hey Muse" heard | Starts by mistake |
|---|---|---|
| Low | 71 of 100 times | About 0.3 times an hour |
| Default | 74 of 100 times | About 0.4 times an hour |
| High | 80 of 100 times | About 1.4 times an hour |

### Turn it on

1. Pair the device. Hey Muse listens only while the service is connected to Muse.
2. Open **Device → Settings → Hey Muse**.
3. Allow the app to show you when it listens. On a TV, choose **Grant overlay** there and allow **Display over other apps**. If your TV has no such page, run `adb shell appops set ai.muse.gadgeteverywhere SYSTEM_ALERT_WINDOW allow` once [from a computer](GETTING_STARTED.md#install). On a phone or tablet, the app's notifications have to be allowed; if you refused them before, choose **Notification settings** there.
4. Switch on **Listen for Hey Muse**. Read the notice, choose **Turn on**, and allow the microphone.

The switch and the sensitivity apply at once, without **Save settings**. Pressing it as well does no harm: it stops the service only when something else on the page has changed. If Settings has no Hey Muse section, the health check under **Device → Diagnostics & setup** says why, in the line "Hey Muse".

### What you see

- **While it listens**, a phone or tablet shows the notification "Listening for Hey Muse", and a TV shows a small sign with the same words in the top corner. Without them it isn't listening.
- **On a TV**, the call screen opens over whatever is on. It closes 3 seconds after the call, or 6 seconds after an error. Press any key after the call to keep it open.
- **On a phone or tablet**, no screen opens. The notification changes to "On a call with Muse" and has **Hang up**. Tap the notification to see the call.
- **If it hears nobody** in the first 5 seconds, the call ends with "No speech heard". Other loud sound, such as a film, can count as speech.

### When it pauses or stops

It **pauses** and goes on by itself:

- during a voice note, dictation or a call you start, while the app itself speaks (`speech.say`), while it plays music or video (`media.play`), and while an alarm or a call from Muse rings;
- without a connection to Muse, or without a microphone;
- while a TV sleeps. Hey Muse does not wake a sleeping TV. It keeps listening during a TV's screen saver, and on a phone with the screen off.

It **stops** until you turn the switch on again when you choose **Stop listening** in the notification. Swiping the notification away (possible on Android 14 and later) does the same.

It **stops, with the switch still on,** after a restart, an app update or a failure, when the service stops (also because you saved a change in Settings), and when you take away a permission it needs. To bring it back:

- Open the app and touch the screen or press a key. Opening it is not enough; [here is why](SECURITY.md#when-the-microphone-is-on). If the service is stopped, choose **Start service** on Home; until then, Settings says that it is missing.
- If you use TalkBack and touching the screen does not bring it back, turn the switch off and on, or tap the notice.
- Or, on a phone or tablet, tap the notice **Tap to resume Hey Muse** if it is there. A TV shows no notice.

### Good to know

- Every start, also one by mistake, opens a call that sends sound to Muse. It also ends a call that's going on in the Muse app.
- On a TV, a card that Muse shows during the call does not end it. The call screen closes after the call, but not before you close the card.
- On a TV, the call ends when Muse or another app opens another screen. That includes what you ask for in the call, for example a film.
- A film or song in another app, media cast to another device, a TV programme or another device that says the words can start a call, too. Music and video that this app plays do not.
- The microphone is on all the time while it listens. That uses battery. Android 12 and later also show their own microphone indicator.
- A TV stick can stay awake while the TV itself is off. It then goes on listening, and nobody sees the sign. To avoid that, let the stick go to sleep with the TV, unplug the headset, or turn the switch off.
- On Android 9 and earlier, no other app can record while Hey Muse listens.
- During a call, also one that Hey Muse started, you can't start another call, a voice note, dictation or **Listen** on the push-to-talk screen.
- With Hey Muse on, a call you start right after opening the app can show "Connecting…" for up to 10 seconds.

## Sensors, events and offline rules

`sensors.read` reports battery, charging, network readiness and any available ambient light, proximity, accelerometer or temperature samples. Sampling is brief, with sample age included; absent hardware produces absent values.

`events.emit` creates a local event; `events.list` shows recent events. Muse forwarding requires both a requesting event and **Forward events to Muse** in local settings. Built-in home, MQTT, battery/power, end-of-media and button events, and the end of an alarm or of a call from Muse, request forwarding by default only when that local setting is enabled. Camera events and speech completion remain local. Retained MQTT snapshots never trigger rules or cloud forwarding.

Events are persisted with stable IDs, expiry and delivery state. The store keeps 200 events, identical bursts are deduplicated for two seconds, retries wait 30 seconds, and cloud sends are limited to one per five seconds. A received network acknowledgement is not an assistant reply. Delivery is at least an attempt with bounded retries/expiry, **not exactly once**; use event IDs to recognize duplicates.

`automation.put` saves 1–10 allowed actions, plus one of these: an `event` with exact-field `match` and `cooldown_s`, `interval_s` (minimum 60), or a `time` such as `"07:30"` with optional `days` (`mon` to `sun`). An omitted trigger creates a manually run scene. There are at most 100 scenes; actions run in order and stop on the first failure. Missed interval runs are not replayed after a restart. A `time` is the device's own; if the service was not running then, it still runs up to 10 minutes late, and not after that. `automation.list`, `automation.run` and `automation.delete` manage them. Scheduled work requires the service to remain running; Android may suspend or kill apps.

A card every weekday morning:

```json
{"id":"morning","time":"07:30","days":["mon","tue","wed","thu","fri"],"actions":[{"command":"screen.show","params":{"title":"Good morning","text":"The bins go out today.","ttl_s":3600}}]}
```

## Home Assistant and MQTT

Enter credentials directly under **Device controls → Settings**. Saving a change stops the service; start it again to apply it. Commands cannot edit these settings or read their secrets.

| Integration | Setup | Commands and controls |
|---|---|---|
| Home Assistant | Final base URL, token; optional event entity list | `home.status`, `home.states` with optional `entity_id`; `home.call` requires local action opt-in and explicit entity IDs |
| MQTT | Host, port, prefix, optional username/password, TLS | `mqtt.status`; subscribe to `prefix/#`; `mqtt.publish` requires local publish opt-in and a topic beneath that prefix |

Use HTTPS/TLS when available. Certificate validation stays enabled. Plain HTTP or unencrypted MQTT may be necessary on an explicitly configured private LAN and provides no transport confidentiality. Home Assistant HTTP and WebSocket redirects are refused to protect its token.

Home actions report accepted/changed states; physical completion depends on the integration. MQTT success means the broker acknowledged QoS 1, not that an appliance acted. No actual household automation is enabled by default.

## Workspace, diagnostics and trusted developer mode

`file.read`/`file.write` accept paths inside `files/workspace`, preferably relative. Chunks are at most 64 KiB, files at most 64 MiB; writes finalize atomically. Parent/file symlinks and hidden segments are rejected by the file API. Existing scripts using arbitrary absolute app paths must migrate.

`device.health` reads available system health. `device.status` shows the connection, event delivery states and recent command outcomes. Failed event delivery records a short HTTP status or exception class in `last_error`, without storing the server response body. Events target a stable UUID side-chat per device. The bounded command audit stores names, success flags and durations, not command parameters or output. Event bodies may contain transcript or configured home state, so treat them as user data.

`system.run` is absent from the normal command catalog. **Trusted developer mode** is a local opt-in with an explanation: a shell runs under the app UID and can read app credentials. It is not sandboxed away from those credentials. Its output and execution time are bounded. Keep the mode off for normal household use.
