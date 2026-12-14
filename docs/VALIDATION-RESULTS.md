# Validation summary

## 0.5.0-beta.1 — 2026-12-15

This update adds chat, sharing, the automation broadcast, the health check and custom commands. Checks so far are host tests, builds, and one Chromecast with Google TV, Android 14 (32-bit), universal, paired to a Muse account. The emulator runs and the in-place update check are not part of this section yet.

| Check | Result and scope |
| --- | --- |
| Host Python regression, overlay and upstream SDK tests | On Linux (Docker, Python 3.11): 2,049 passed, 27 skipped, and the 4 upstream tests that only fail on macOS passed. The one other failure was a wake-word build test that needs a C++ compiler, which the minimal Python image does not include; it is outside this app's code |
| Overlay tests alone | 119 passed |
| Builds and lint | Debug and instrumentation APK built for both variants; 0 lint errors, 35 warnings and 2 baseline warnings per variant |
| Packaged files | Both CA lists passed; the modern build's 148 native libraries met 16 KiB alignment; versionCode 7 |
| Chat history on the Chromecast, against the real Muse | Loaded 20 rows |
| File upload | Accepted, including an overwrite of the same file |
| Photo | Muse read the number in a test image correctly |
| Chat | Muse answered a text message |
| Automation broadcast | Delivered with a key, and the reply came back through a broadcast `PendingIntent` |
| Android custom command | Created with `commands.put`; Muse listed it, ran it from chat, and `commands.delete` removed it |
| Health check (`device.diagnose`) while connected | Every item was ok |
| Microphone detection | The Chromecast's built-in microphone was detected as absent, so voice features stay hidden |

Voice calls, voice notes, the remote's microphone, the wake word and video calls are not in this version.

## 0.4.0-beta.2 — 2026-12-13

This update changes Cast discovery only.

| Check | Result and scope |
| --- | --- |
| Cast discovery on a Chromecast with Google TV, Android 14 (32-bit), universal | Before the fix, the new device test found no receivers. After it, all three receivers on the network were found, and Cast playback, pause, resume and stop on the Chromecast itself passed, as did speech |
| Device tests on that Chromecast | 9 passed, 2 skipped (cloud, camera); the Muse pairing was untouched |
| Device tests on API 35 with 16 KiB pages (modern) | 6 passed, 5 skipped (BLE, Cast, cloud, camera, network TLS) |
| Android 7.0 emulator | Discovery still resolves one service at a time and completed a scan; the device tests passed as in 0.4.0-beta.1 |
| Builds and lint | Both variants built; 0 lint errors; both packaged CA lists, the modern 16 KiB alignment and zipalign passed |

## 0.4.0-beta.1 — 2026-12-13

This update moves the upstream SDK forward by two months. Checks used emulators, the SDK's simulated Muse and phone, synthetic pairings, and one Chromecast with Google TV paired to a Muse account.

| Check | Result and scope |
| --- | --- |
| Host Python regression | 1,998 passed, 26 skipped on Linux; overlay and upstream SDK tests |
| Pairing from an earlier release | Connects to the simulated Muse as the same device and runs a command |
| New pairing | Completes the SDK's published handshake with the simulated phone and saves every field the service needs |
| Builds and lint | Debug, instrumentation APK and unsigned release built for both variants; 0 lint errors; both packaged CA lists and the modern 16 KiB alignment passed |
| In-place update from the published 0.3.1 APKs | API 24 and 35 (universal) and API 35 with 16 KiB pages (modern), offline: pairing converted, scene kept, service reached its connection step |
| Device tests | API 24, 34 (TV), 35 and 35 with 16 KiB pages: 6 executed and passed, 4 skipped (BLE, cloud, camera, network TLS) per run |
| Chromecast with Google TV, Android 14 (32-bit), universal | Paired with the Muse app on 0.3.1, then updated in place: the pairing was converted and the Muse service accepted it, registering within seconds; it reconnected on its own after a reboot. Tokens, identity and saved receivers were kept, and going back to 0.3.1 kept them too |
| Device tests on that Chromecast | 7 passed, 2 skipped (cloud, camera), 1 failed: Cast discovery found no receivers in its 7-second scan, and 0.3.1 fails the same way on this device. Media, OCR, barcodes, scenes, screens, BLE advertising, rapid restarts and a TLS connection to `api.muse.ai` passed |

New `gadget-` pairings and commands sent from Muse are what the test release is for. [Share a device report](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).

## 0.3.1 — 2026-12-12

This update changes the packaged Python, OpenSSL and CA list, not app features. Checks used ARM64 emulators without Muse account credentials.

| Check | Result and scope |
| --- | --- |
| Host Python regression | 197 passed; overlay and upstream SDK tests |
| Builds and lint | Debug, instrumentation APK and unsigned release built for both variants; 0 lint errors, 19 warnings and 2 baseline warnings |
| Packaged CA lists | Neither build contains the compromised root; the same check rejects the published 0.2 and 0.3.0 APKs |
| Modern native packaging | All 148 packaged native ELF libraries met 16 KiB alignment; zipalign passed |
| In-place update from the published 0.3.0 APKs | API 24 and 35 (universal) and API 35 with 16 KiB pages (modern): update installed, synthetic app data kept and the extracted CA list replaced |
| Device tests on the same three emulators | 6 executed and passed, 3 skipped (BLE, cloud, camera) per run. Includes the upstream pairing vector, a Noise handshake and a verified TLS connection to `api.muse.ai` |

Hardware, pairing, cloud and Cast results are from 0.3.0, below. [Share a device report](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml) to extend the 0.3.1 coverage.

## 0.3.0

Results were collected on 2026-10-04, with copy/artwork and release-package checks on 2026-10-05. This is a maintainer-reported summary. CI provides independently inspectable build results; private account sessions and raw device captures are not distributed. [Reproduce the checks](VALIDATION.md) · [Compatibility](COMPATIBILITY.md) · [Security limits](SECURITY.md).

| Check | Result and scope |
| --- | --- |
| Host Python regression | 197 passed; overlay and upstream SDK tests |
| Universal and modern builds | Debug, instrumentation APK and unsigned release built for both variants; ongoing results are in the [CI build history](https://github.com/hypery11/muse-gadget-everywhere/actions/workflows/ci.yml) |
| Android lint | 0 errors; 18 warnings and 2 existing baseline warnings |
| Modern native packaging | All 146 packaged native ELF libraries met 16 KiB alignment; zipalign passed |
| Minimum/target API fixtures | API 24 and 35 ARM64 emulator runtime checks, including a 16 KiB API 35 image |
| Current UI regression | Chromecast and API 35 phone emulator each passed 3 executed tests; 2 opt-in cloud/camera tests skipped in each run |
| Real Chromecast with Google TV, API 31 | BLE pairing, Muse commands, cards, TTS, Cast play/pause/resume/stop and reboot reconnection verified separately from cloud-isolated regression |
| Adaptive layout | TV D-pad navigation, phone layout, 1.3× font scaling and tablet-sized emulator layout inspected |
| Branding follow-up, 2026-10-05 | Universal debug build and lint passed after the device-neutral Home copy and launcher banner update; no new physical-device run |
| Published 0.3.0 packages, 2026-10-05 | Universal and modern rebuilt and linted; both signatures match published 0.2. Universal updated a clean API 35 fixture from the actual 0.2 download using `adb install -r`, preserving synthetic app data. Packaged runtime/UI regression passed on API 35 with 4 KiB (universal) and 16 KiB (modern): 3 executed, 2 opt-in tests skipped per build. Modern's 146 native libraries and ZIP packaging passed 16 KiB checks. |

The UI regression verifies navigation, draft retention and rejection of an invalid scene ID before dispatch. Runtime checks cover native media, OCR/barcode fixtures, local scenes and lifecycle. A passing local test does not prove cloud transport, hardware camera quality or a physical phone/tablet installation.

Release-package checks used fresh fixtures without Muse account credentials. The upgrade test establishes installer/data continuity, not a new cloud pairing or refresh-token migration test. Both installable APKs and `SHA256SUMS` are attached to [0.3.0](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.3.0); CI artifacts have different signing keys.

Still open: physical phone/tablet reports, real Home Assistant/MQTT installations, a 72-hour soak, production signing and the dependency advisories documented in [SECURITY.md](SECURITY.md). Tablet layouts are emulator fixtures. No blanket compatibility, security or long-term stability claim is made.
