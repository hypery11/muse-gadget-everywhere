# Changelog

## 0.6.0-beta.3 — 2027-01-01

**Pre-release. [0.5.0](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.5.0) stays the recommended download.**

- Talk to Muse through a Bluetooth headset, in [calls](docs/FEATURES.md#voice-and-video-calls)
  and voice notes. Thanks to xbgodxb for building this and trying it with their glasses
  ([#23](https://github.com/hypery11/muse-gadget-everywhere/pull/23)).
- When Muse calls you, the headset rings, and its button or gesture answers, declines
  and hangs up, also while the device is locked. This needs Android 8; ringing while
  the phone is on silent or vibrate needs Android 9.
- On vibrate, the phone vibrates when Muse calls.
- Use the app in Simplified Chinese. Thanks to xbgodxb for the translation, too
  ([#24](https://github.com/hypery11/muse-gadget-everywhere/pull/24)). Want another
  language? [Translate the app](CONTRIBUTING.md#translate-the-app).
- The app uses the Muse SDK of 1 January 2027.
- Update in place over 0.5.0 or an earlier 0.6.0 beta: pairing, scenes and settings are
  kept. Three new permissions let the app use the headset's microphone, react to its
  button and vibrate. Android grants them without asking, and they give no access to
  your phone calls. On Android 12 and later, a headset also needs **Nearby devices**,
  which pairing asks for.

## 0.6.0-beta.2 — 2026-12-31

**Pre-release. [0.5.0](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.5.0) stays the recommended download.**

- Muse's voice is smoother in calls and with Hey Muse. The app handed each piece of
  speech to the speaker a moment too late, and the delays added up to small gaps.
  Thanks to ivmreg for the fix
  ([#16](https://github.com/hypery11/muse-gadget-everywhere/pull/16)) and to osnahub
  for the detailed report
  ([#17](https://github.com/hypery11/muse-gadget-everywhere/issues/17)).
- A voice call no longer ends when the speaker gets stuck for up to a second.
- Use the app in Brazilian Portuguese. Thanks to vavaluiz1-png for the translation
  ([#22](https://github.com/hypery11/muse-gadget-everywhere/pull/22)). Want another
  language? [Translate the app](CONTRIBUTING.md#translate-the-app).
- Video calls connect when DNS is slow or fails, and drop damaged video data instead
  of showing it. The microphone waits until you have heard what Muse was saying.
- A storage error while the app renews its access is less likely to cost the pairing.
- The app uses the Muse SDK of 28 December 2026.
- Update in place over 0.5.0 or 0.6.0-beta.1: pairing, scenes and settings are kept.
  There are no new permissions.

## 0.6.0-beta.1 — 2026-12-23

**Pre-release. [0.5.0](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.5.0) stays the recommended download.**

- Report this device from the app, with **Report this device** under **Device →
  Diagnostics & setup**, on the Pair screen when pairing fails, or on a card that
  appears once on the home screen. An optional self-test of about two minutes says
  a sentence, records three seconds and plays them back, opens the camera, shows
  a card and rings the alarm; you can skip any step.
- You see the whole report before you send it. It is in English and holds no token,
  device ID, IP address or account. A phone opens the filled-in GitHub form, or
  shares the text; a TV shows QR codes.
- See what others reported in [Devices people have tried](docs/DEVICES.md).
- Use the app in Traditional Chinese or Japanese. Hong Kong and Macau get
  Traditional Chinese; Simplified Chinese and other languages get English. On
  Android 13 and later you can also pick the app's language in the system
  settings. Reports, logs and text sent to Muse or other apps stay in English.
  Want another language? [Translate the app](CONTRIBUTING.md#translate-the-app).
- On a TV with no ringtone, stopping an alarm or declining a call no longer pauses
  the screen for about three seconds. Leaving the self-test while it rings doesn't
  either.
- Long hints wrap instead of running off their box, long values in Diagnostics
  no longer squeeze their names, and side-by-side buttons stay inside their row.
- On a TV, the version line on the home screen is no longer cut in half, and the
  home page no longer turns gray under the remote's focus.
- Update in place over 0.5.0: pairing, scenes and settings are kept. There are no
  new permissions.

Running it on a Chromecast, TV, tablet or phone? [Tell us how it goes](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).

## 0.5.0 — 2026-12-22

**The new stable version, with everything from the test versions since 0.3.1.**
Coming from 0.5.0-beta.5? The app is the same.

Talk to Muse

- Chat with Muse in the app: text, photos, recent history and file upload. You see
  the reply as Muse writes it. Share text, photos and files to Muse from any app.
- Call Muse by voice, with a live transcript, or by video to see Muse while you
  talk. Record a voice note, or dictate a message.
- Muse can call you. The device rings and shows why; the microphone stays off
  until you press **Answer**.
- Say "Hey Muse" to start a call without touching the device. It is experimental,
  and off until you turn it on. See [Hey Muse](docs/FEATURES.md#hey-muse).

On the device

- Set [alarms and timers](docs/FEATURES.md#alarms-and-timers), yourself or by asking
  Muse. They ring on the device itself, also without a network.
- Turn the device into a clock when nobody uses it: time, date, next alarm and
  Muse's latest card, also as Android's screen saver.
- Let Muse show a card or speak at a set time, every day or on some weekdays.

Pairing and connection

- Pair without renaming the device by hand.
- Keep the pairing when a connection drops in the middle of a token renewal,
  unless it happens twice in a row.
- Connect through Muse's current Gadget API, with the Muse SDK of 18 December 2026.
  An existing pairing is converted on the first start.
- Find Cast receivers on Android 14 networks that also use IPv6
  ([#4](https://github.com/hypery11/muse-gadget-everywhere/issues/4)).
- Use the proxy set in Android for connections to Muse.

For your own ideas

- Let other apps and scripts message Muse with an automation broadcast, and add
  custom commands that you or Muse create. See [Extending the gadget](docs/EXTEND.md).
- Run a health check, or ask Muse to run `device.diagnose`: it lists what is fine
  and what to fix.

Update in place over 0.3.1 or any test version: pairing, scenes and settings are
kept. The app asks for three new permissions, which Android grants by itself: exact
alarms, showing an alarm or a call on a locked screen, and staying awake while it
rings.
Running it on a Chromecast, TV, tablet or phone? [Tell us how it goes](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).

## 0.5.0-beta.5 — 2026-12-21

**Test version. [0.3.1](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.3.1) stays the recommended download.**

- Set alarms and timers, yourself under **Home → Alarms and timers** or by asking
  Muse. They ring on the device itself, also without a network and while the
  service is stopped, and they are set again after a restart, an update or a
  change of the time zone. See
  [Alarms and timers](docs/FEATURES.md#alarms-and-timers).
- Turn the device into a clock when nobody uses it: time, date, next alarm and
  Muse's latest card. Open it under **Home → Standby screen**, or choose **Muse
  standby** as Android's screen saver.
- Muse can call you. The device rings and shows why; the microphone stays off
  until you press **Answer**. You can turn these calls off under **Settings →
  Voice calls**.
- Let Muse show a card or speak at a set time, every day or on some weekdays.
  Until now a saved scene could only repeat at an interval.
- When Muse refuses a call, the app now says so, and offers push-to-talk or a
  voice note instead. Calls may not be turned on for every account yet.
- After such a refusal, Hey Muse goes on listening. Before, it stopped.
- Muse can speak again after the device's speech engine was updated. Before, it
  stayed silent until the app's service was started again.
- Hey Muse no longer listens while Muse speaks when the speech engine takes long
  to begin.
- With a remote, the settings, voice and camera pages now open with something
  selected. Before, the whole page was lit up until you pressed a key.
- Scenes that answer a spoken message work again. Since 0.5.0-beta.1 a scene with
  the event `voice.text` was kept but never ran.
- The camera page shows the picture in its own shape and the right way up. Before,
  it was stretched.
- When an answer from Muse gets lost, the device sends the same button press or
  event again. Muse is now told to act on it only once.
- Chat history and file uploads are ready for the new addresses that the Muse
  SDK is moving to.
- Update in place over 0.3.1 or 0.5.0-beta.4: pairing, scenes, settings, the
  automation key and custom commands are kept.

The app asks for three new permissions, which Android grants by itself: exact
alarms, showing an alarm or a call on a locked screen, and staying awake while
it rings.
Running it on a Chromecast, TV, tablet or phone? [Tell us how it goes](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).

## 0.5.0-beta.4 — 2026-12-20

**Test version. [0.3.1](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.3.1) stays the recommended download.**

- Pair without renaming the device by hand. While setup is open, its Bluetooth
  name changes to one the Muse app lists, and afterwards it gets its own name
  back. Devices with long names can pair now.
- Hey Muse pauses while this app plays music or video, so what you hear can't
  start a call.
- On a TV, a card that Muse shows during a call comes up inside the call screen,
  and the call goes on. A small sign says that you are on a call. Another screen
  or app still ends the call.
- A lost connection or a restart in the middle of a token renewal no longer
  costs you the pairing, unless it happens twice in a row. This comes with the
  Muse SDK of 18 December 2026.
- Hang up while a call is still connecting, and it ends at once.
- On the push-to-talk screen, press Listen while a call is still ending, and it
  waits for the call and then begins by itself.
- Press Battery settings, and Android asks you directly to exempt this app.
  Diagnostics shows the new state when you come back.
- Learn from `voice.listen` whether the microphone or the speech recognizer is
  missing.
- Update in place over 0.5.0-beta.3: pairing, scenes, settings, the automation key
  and custom commands are kept.

Bluetooth headsets aren't supported yet. Whether the remote's microphone can be
used is still being evaluated.
Running it on a Chromecast, TV, tablet or phone? [Tell us how it goes](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).

## 0.5.0-beta.3 — 2026-12-19

**Test version. [0.3.1](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.3.1) stays the recommended download.**

- Say "Hey Muse" to start a voice call without touching the device. It is off
  until you turn it on in Settings, and it is experimental. See
  [Hey Muse](docs/FEATURES.md#hey-muse).
- See when it listens. The microphone stays on all that time, so a phone or
  tablet shows a notification with a Stop listening button, and a TV shows a
  small sign. For that, allow notifications on a phone or tablet, and "Display
  over other apps" on a TV. Listening pauses while a TV sleeps.
- After a restart, an update or a failure, start it again yourself: open the app
  and touch the screen or press a key, or tap the notice on a phone or tablet.
  Opening the app is not enough, because Muse can open it too; see
  [When the microphone is on](docs/SECURITY.md#when-the-microphone-is-on).
- Expect a call now and then that nobody asked for. It sends sound to Muse, and it
  ends a call that's going on in the Muse app. A film or another device that says
  the words can start one, too.
- Make a video call: Video call is next to Call on the call screen. You see Muse;
  no camera is used. There is no transcript. On phones and tablets the call can
  continue in the background without the picture; on a TV it ends when you leave
  the call screen, or when Muse or another app opens a screen over it.
- Hey Muse and video calls need a microphone, as voice calls do. Where one of them
  doesn't work, it isn't shown, and the health check says why.
- Hear very short sounds from Muse in a call at once; before, they could wait until
  more sound came. When Muse did not confirm the end of a call, the app now says
  that the call failed, not that Muse didn't pick up in time.
- Press Save in Settings without having changed anything, and the service goes on,
  and Hey Muse with it. Before, Save always stopped the service.
- When another app takes the sound and the call ends, the app now says "Call audio
  stopped", not "Microphone stopped". On the push-to-talk screen, Listen no longer
  takes the microphone away from a call.
- Read the open-source licenses in the app, under Settings.
- Update in place over 0.5.0-beta.2: pairing, scenes, settings, the automation key
  and custom commands are kept.

Bluetooth headsets aren't supported yet. Whether the remote's microphone can be
used is still being evaluated.
Running it on a Chromecast, TV, tablet or phone? [Tell us how it goes](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).

## 0.5.0-beta.2 — 2026-12-16

**Test version. [0.3.1](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.3.1) stays the recommended download.**

- Talk to Muse in a voice call. The call screen shows a live transcript and the
  microphone level. On phones and tablets the call can continue in the
  background with a notification and a Hang up button, if notifications are
  allowed; otherwise, and always on a TV, it ends when you leave the call
  screen. It also ends if the last microphone is unplugged.
- Record a voice note on the Chat page, or dictate a message. A voice note is
  recorded to a temporary file in the app's cache that is deleted when you stop
  or cancel. Dictation uses the speech recognizer installed on the device.
- Voice features need a microphone. On a TV without one, plug in a USB or wired
  headset; Bluetooth headsets aren't supported yet.
- See Muse's replies as it writes them, and see messages you sent from another
  device appear in the chat.
- Let a custom command's `intent` action send a broadcast or start a service
  (`target`, with a fixed `component`), not only open an activity. A service
  needs a `component` and can be started only while the app is on screen.
  Developer mode only; see [Extending the gadget](docs/EXTEND.md).
- Start the service again after an app update, when the device is paired. An
  update no longer shows up as a crash in the next report.
- Fix the chat history showing a message twice, count a share's caption toward
  the size limit, keep the share preview at the top, and stop the health check
  from starting a second run while one is under way.
- Say so when a file with the same name is already in Muse's files, instead of
  showing a general refusal.

Scenes, settings and the automation key were kept in the update check; pairing
was not checked on a device in this version. Bluetooth headsets, the wake word
and video calls are planned for the next test versions. Whether the remote's
microphone can be used is still being evaluated.
Running it on a Chromecast, TV, tablet or phone? [Tell us how it goes](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).

## 0.5.0-beta.1 — 2026-12-15

**Test version. [0.3.1](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.3.1) stays the recommended download.**

- Chat with Muse from the app: text, photos, recent history and file upload.
- Share text, photos and files to Muse from any app through the Android share menu.
- Let other apps and scripts message Muse with an automation broadcast. It is off
  by default and needs a key shown in Settings. See [Extending the gadget](docs/EXTEND.md).
- Run a health check from the app, or ask Muse to run `device.diagnose`. It lists
  what is fine and what to fix, and includes the proxy setting.
- Send a crash report to Muse on the next connection.
- Add custom commands: drop-in files in the upstream format (developer mode), and
  Android custom commands that you or Muse can create and remove.
- Use the proxy set in Android for connections to Muse.

Pairing, scenes and settings are kept. Voice calls, voice notes, the remote's
microphone, the wake word and video calls are planned for the next test versions.
Running it on a Chromecast, TV, tablet or phone? [Tell us how it goes](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).

## 0.4.0-beta.2 — 2026-12-13

**Test version. [0.3.1](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.3.1) stays the recommended download.**

- Find Cast receivers on Android 14 networks that also use IPv6. Android answered
  before it had a receiver's IPv4 address, so the scan came back empty
  ([#4](https://github.com/hypery11/muse-gadget-everywhere/issues/4)).

Everything else is as in 0.4.0-beta.1. Running it on a Chromecast, TV, tablet or
phone? [Tell us how it goes](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).

## 0.4.0-beta.1 — 2026-12-13

**Test version. [0.3.1](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.3.1) stays the recommended download.**

- Update the upstream SDK from October to 11 December 2026. The device now
  connects through Muse's current Gadget API instead of the older control path.
- Keep existing pairings: one made by an earlier version is converted on first
  start. New pairings use a `gadget-` id and connect to the Muse you were using
  in the phone app.
- Tell Muse what this device is: it registers as an Android device, with a guide
  to its commands and limits.
- Follow the SDK's stricter checks on the CA list and on server addresses.
- Reconnect about a second after a healthy connection drops.
- Try the newest SDK every week in CI, without changing the released one.

Scenes, settings and the SDK token are kept. Running it on a Chromecast, TV,
tablet or phone? [Tell us how it goes](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).

## 0.3.1 — 2026-12-12

**Security update. Please install it over 0.2 or 0.3.0.**

- Stop trusting `emSign ECC Root CA - G3` (CVE-2026-144304). Private keys of
  intermediates under that root leaked, so on an intercepted network 0.2 and
  0.3.0 could accept a forged server certificate, including for the Muse link.
  Updating in place also replaces the CA list already on the device.
- Update Chaquopy 17.0.0 → 17.2.0 and certifi 2026.7.22 → 2026.11.20. This moves
  Python to 3.11.17/3.13.16 and OpenSSL from 3.0.18 to 3.5.9.
- Fail the APK check, in CI for both builds, when a compromised root is packaged.
- Add device tests for upstream's pairing vector, a Noise handshake and the
  loaded CA list, run on ARM64 emulators.

App features and the upstream SDK version are unchanged. Remaining native
dependency advisories are listed in `docs/SECURITY.md`. Running it on a
Chromecast, TV, tablet or phone? [Tell us how it goes](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).

## 0.3.0 — 2026-10-05, native controls for Android hardware

- Add native message cards, media playback/queues, TTS, visible voice/camera flows,
  bundled OCR/barcodes, sensors, Cast discovery, local scenes, events and optional
  Home Assistant/MQTT integration. See `docs/FEATURES.md` for exact behavior.
- Replace the long controls list with Home, Display, Media, Scenes and Device
  destinations: TV side navigation, compact bottom navigation, persistent drafts,
  input validation, readable results and accessible focus states.
- Guide token setup and pairing, offer controls after successful pairing,
  confirm pairing/scene deletion, and group integration settings.
- Preserve the unchanged upstream SDK while fixing graceful service restart,
  BLE lifecycle, SDK-report deduplication and UUID event sessions.
- Restrict file operations to the workspace; make the trusted developer shell
  a local opt-in. Native cryptography advisories remain unresolved.
- Add a modern Python 3.13 build for 64-bit/16 KiB devices alongside the
  four-ABI Python 3.11 build required by 32-bit Chromecast userspace.
- Add real device/emulator verification, native alignment checks and CI artifacts.
- Refresh README visuals, add a Traditional Chinese guide, device/feature issue
  forms, a conduct policy and a practical community launch pack.

Published APKs use development signing. Production signing, physical
phone/tablet and integration coverage, and a 72-hour soak remain open.

## 0.2.0 — one APK for every Android device

- minSdk 28 → 24, targetSdk 34 → 35; all four ABIs ship
  (armeabi-v7a, arm64-v8a, x86, x86_64). API-gated service paths
  (legacy notification + `startService` on 24/25, channels + typed
  foreground service on 26+), booted on phone emulators at 24/34/35
  and a TV emulator at 34 (25 shares 24's path, unbooted).
- All `<uses-feature>` now `required=false`: the APK installs
  anywhere and degrades honestly — Probe reports BLE peripheral
  readiness, overlay grant, and battery exemption; Pair refuses on
  peripheral-less hardware with guidance instead of an exception.
- In-app prerequisite setup: Probe buttons deep-link the overlay
  grant and the battery-exemption list (no more adb-only setup), and
  Probe requests POST_NOTIFICATIONS on 33+ so service-error alerts
  can actually show.
- `deviceIp` falls back from Wi-Fi to interface enumeration
  (Ethernet-only boxes); generic (non-Chromecast) copy throughout;
  all UI strings extracted to resources.
- Android 15 edge-to-edge insets, scrollable button row on narrow
  phones, no-shared-storage guard in the token import.
- `lintDebug` clean: 0 errors, 0 NewApi (newer-target warnings accepted in
  `lint-baseline.xml`; newer target behavior was not validated).
- Compatibility matrix with per-API/ABI proof: `docs/COMPATIBILITY.md`.

## 0.1.0 — Chromecast with Google TV

- Native BLE pairing on Android TV (same service UUIDs and pairing v5 as
  upstream; phone app pairs unchanged).
- Foreground service (`:gadget` process) hosting the musegadget run loop,
  with boot restart once paired.
- `tv.launch` (open apps/URLs via intents) and `tv.cast` (Cast control,
  defaulting to the dongle itself).
- `tv.cast play_url` hard-won reliability: quit lingering session first
  (invisible-playback fix), BUFFERED default with `stream` override
  (pychromecast's LIVE default never leaves IDLE on VOD), one retry
  when the first LOAD races receiver boot, and post-play verification
  so dead loads report errors instead of fake "playing".
- Probe screen: BLE capability report plus Chaquopy import check.
- Pairing reset button; SDK-token import validation; honest error states.
