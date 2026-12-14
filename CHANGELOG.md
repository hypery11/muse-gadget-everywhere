# Changelog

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
- Keep the TV on-screen keyboard closed when the share screen opens.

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
