# Runtime boundaries and permissions

Normal remote commands are schema-checked, capped at 128 KiB of parameters and 220 KiB of serialized result. Files live in a workspace separate from account tokens, private settings and event databases. Only the local settings UI can enable shell access, home actions, MQTT publishing, event forwarding and Hey Muse. Camera and microphone need Android's permission. The camera works only on a visible screen; for the microphone, see [below](#when-the-microphone-is-on). Backup is disabled in the manifest.

The Android UID is the credential boundary. Enabling trusted developer mode intentionally gives `system.run` that UID's full access, including tokens; a separate `:gadget` process would not provide a different UID. The service now shares the app process for the native media/voice/display bridge and stops cooperatively instead of killing the UI process.

The upstream SDK owns authentication, encryption, token rotation and cloud protocol. Vendor files are unchanged. Since 0.4.0 the SDK itself refuses to connect while the CA list is unreadable or holds a compromised root, accepts only Muse's own API and link hosts from the pairing phone, and discards a token rotation that finishes after the pairing was reset. Resetting or pairing again removes the account binding; scenes, recent events and the SDK token stay on the device. Since the SDK of 18 December 2026 (in 0.5.0), a token renewal that a lost connection or a restart interrupts no longer ends the pairing: the server still accepts the token from one renewal before. Two interrupted renewals in a row can still require re-pairing.

Regression instrumentation disables the cloud run loop by default and uses local generated fixtures. It must not rotate real credentials as a side effect of a test runner exiting. Explicit cloud tests must be separate, with the account owner available to re-pair. Do not copy account tokens between test devices.

## When the microphone is on

The app uses the microphone only:

- on the push-to-talk screen, for a voice note and for dictation, after you press the button for it;
- during a voice or video call. If a call goes on after you leave its screen, a notification shows it and has a **Hang up** button. On a TV, and where that notification can't be seen, the call ends instead. When Muse shows a card during a call on a TV, the call screen stays under it, and a small sign on the card says that you are on a call;
- while [Hey Muse](FEATURES.md#hey-muse) listens.

**Muse can ring this device, but not open its microphone.** When it [asks for a call](FEATURES.md#when-muse-calls-you), the call starts only when a person presses **Answer**, or answers with a connected Bluetooth headset. The screen can come up while somebody is pressing keys for something else, so presses in its first second don't count, the remote's focus is on **Decline**, and another app's window over the button does not pass a touch on. The notification's **Answer** carries a secret that is made for that one call, so no command or other app can stand in for the press. On a TV, and wherever the call's notification is hidden, the call ends if its screen doesn't come up. Trusted developer mode is the exception here, too.

Hey Muse is the only one that keeps the microphone on while nobody uses the device. So it has rules of its own:

- **It is off until you turn it on** in Settings, where a notice first says what it does.
- **You can always see it.** A phone or tablet shows a notification while it listens, a TV a small sign above everything else. If that can't be shown, the microphone stays off. If you take the permission for it away, listening stops within a few seconds.
- **Nothing is sent before the words are heard.** The sound is checked on the device, and it is not saved or logged. Once the words are heard, a call starts. It begins with the last second before that moment, which holds the words themselves.
- **Only a person at the device can start it.** Muse can open this app's screens with a command, so an open screen does not prove that anybody is there. That is why, after a restart, an update or a failure, opening the app is not enough: it waits until you touch the screen, press a key or tap its own notice. No command from Muse can do that, and none can turn the switch on. Trusted developer mode is the exception to every such rule, because its shell has the app's own rights.

Two things the rules for Hey Muse don't prevent:

- While it listens, any sound with the words in it can start a call with nobody there: a film or song in another app, media cast to another device, a TV programme, or another device. What the app itself says with `speech.say`, and the music or video that it plays, can't.
- A TV stick that stays awake while the TV is off goes on listening, and nobody sees the sign. [How to avoid that](FEATURES.md#good-to-know).

## What other people can see

The [standby screen](FEATURES.md#standby-screen) shows Muse's latest card, for up to 12 hours, to everybody in the room. A locked phone or tablet hides it, and it is kept in memory only, not stored. You can turn that off in Settings. An alarm shows its name on a locked phone; a call from Muse does not show its reason there, and can be answered only after unlocking or with a connected Bluetooth headset.

## Why each permission is present

- Internet and network/Wi-Fi state support the Muse link, media URLs, selected LAN integrations and network diagnostics. `CHANGE_WIFI_MULTICAST_STATE` permits a short multicast lock during Cast mDNS discovery. It also satisfies the legitimate connected-device foreground-service prerequisite.
- Bluetooth advertise/connect permissions are used for the setup peripheral, and connect also to send a call's sound through a Bluetooth headset (`MODIFY_AUDIO_SETTINGS` switches the sound over). GATT startup waits for service and advertising callbacks, binds writes/notifications/MTU to one setup peer, limits queued packets, rejects prepared writes and cleans partial startup. BLE cryptography and framing remain upstream. While setup is open, nearby Bluetooth devices can see `MuseGadget` and the last 6 characters of the device ID, because that is the device's Bluetooth name for that time.
- Foreground-service permissions describe what the running service does: the long-running Muse connection, actual media/speech playback, and the microphone during a call or while Hey Muse is on. The notification reports observed connection state. Android's notification permission controls whether you see it; on a phone or tablet, Hey Muse and calls in the background need that.
- Camera and record-audio permissions are optional hardware capabilities, requested when you first use them. The camera never runs in the background. The microphone does so only for a call or for Hey Muse, and [always with a visible sign](#when-the-microphone-is-on). Camera, autofocus and microphone features are declared optional so TVs remain installable.
- Exact alarms (`USE_EXACT_ALARM`, and `SCHEDULE_EXACT_ALARM` up to Android 12) let alarms and timers ring at their minute. Full-screen notifications show an alarm or a call from Muse on a locked phone. The wake lock keeps the device awake while it rings. `VIBRATE` lets a call from Muse vibrate, and `MANAGE_OWN_CALLS` lets a Bluetooth headset's button answer it and hang up; it gives no access to your phone calls.
- Overlay access is a user-granted exemption allowing remotely requested screens/app launches when the app is in the background. On a TV, it also shows the Hey Muse sign, opens the call screen after the words, and shows alarms and calls from Muse. It is not used to read another app's screen or inject input. Apart from Hey Muse on a TV, foreground use does not require it.
- Ignore-battery-optimizations is used only when you press **Battery settings** in Diagnostics & setup: it lets Android show its own Allow dialog for this app, so the connection isn't stopped to save power. The app never asks by itself.
- Boot-completed permits restarting an already paired connection. The boot receiver starts neither native media playback nor the microphone. A second receiver sets the alarms again.

Cleartext HTTP is enabled for explicitly chosen LAN media/Home Assistant endpoints. This is a functional tradeoff, not certificate bypass: HTTPS continues to validate certificates, media redirects cannot downgrade HTTPS, and HA redirects are refused. Prefer HTTPS and MQTT TLS on networks you do not control.

No accessibility service, notification-listener access, screen recording, root, broad storage permission, or arbitrary app-screen scraping is added. A default shell command returns an error; it cannot be enabled remotely through this command interface.

## Certificate authorities

Python connections, including the Muse link, trust the CA list packaged in the APK, not Android's. It changes only when the app is updated.

Published 0.2 and 0.3.0 trust `emSign ECC Root CA - G3`. Private keys of intermediates under that root leaked ([CVE-2026-144304](https://osv.dev/vulnerability/PYSEC-2026-4320)), so someone able to intercept the network could impersonate a server, including the Muse service. **Update to 0.3.1 or later.** 0.3.1 ships Chaquopy 17.2.0 and certifi 2026.11.20 without that root. An in-place update also replaces the list already extracted on the device. `scripts/check_apk.py` now rejects an APK containing a compromised root, and CI runs it on both builds.

## Dependency audit, 2026-12-12

The audit is **not clean**. `pip-audit` reports 11 entries representing seven
unique advisories for `cryptography==42.0.8`. The Android wheel index currently
provides 42.0.8 for the supported Python/ABI combinations; merely changing the
version pin to a current PyPI release does not produce an Android native wheel.
See the [Chaquopy package index](https://chaquo.com/pypi-13.1/cryptography/).

| Advisory | Current assessment |
|---|---|
| [GHSA-r6ph-v2qm-q3c2](https://github.com/pyca/cryptography/security/advisories/GHSA-r6ph-v2qm-q3c2) | Affects SECT curves. The unchanged SDK uses SECP256R1 for BLE and X25519 for Noise. No affected curve is selected in these paths. |
| [GHSA-m959-cc7f-wv43](https://github.com/pyca/cryptography/security/advisories/GHSA-m959-cc7f-wv43), [GHSA-jwv3-5hgf-82ww](https://github.com/pyca/cryptography/security/advisories/GHSA-jwv3-5hgf-82ww), [GHSA-m2h6-j472-rp4c](https://github.com/pyca/cryptography/security/advisories/GHSA-m2h6-j472-rp4c) | Concern PyCA's X.509 verifier. Application/SDK paths do not call that verifier; HTTPS uses Python `ssl` or Android TLS. This is reachability analysis, not a patched dependency. |
| [GHSA-79v4-65xg-pq4g](https://github.com/pyca/cryptography/security/advisories/GHSA-79v4-65xg-pq4g), [GHSA-h4gh-qq45-vh27](https://github.com/pyca/cryptography/security/advisories/GHSA-h4gh-qq45-vh27), [GHSA-537c-gmf6-5ccf](https://github.com/pyca/cryptography/security/advisories/GHSA-537c-gmf6-5ccf) | Describe OpenSSL bundled in PyCA's PyPI wheels. Chaquopy builds its own wheels, so the Python package version alone cannot resolve these findings. Actual packaged OpenSSL versions are reported by `device.capabilities.runtime`; native OpenSSL advisories require separate review. |

The tested modern runtime reports Python 3.13.16; the default runtime reports
Python 3.11.17. Both report OpenSSL 3.5.9 for `ssl` and cryptography, replacing
3.0.18 in 0.3.0. The cryptography 42.0.8 wheels were compiled against OpenSSL 3.0
and now run on 3.5.9; device tests cover the pairing and Noise operations the SDK
uses, on ARM64 only.
OpenSSL 3.5.9 is not current either. The
[3.5 advisory list](https://openssl-library.org/news/vulnerabilities-3.5/index.html)
shows later fixes in 3.5.10, released 2026-12-01; those listed on 2026-12-12 are
all rated Low. Chaquopy 17.2.0 does not include them, so these native
dependencies remain unresolved. A maintained Android build of current
cryptography/OpenSSL, followed by all ABI, pairing, Noise and TLS regression
tests, remains a release-hardening requirement. Findings have not been globally
ignored or relabeled as passes.

The old zeroconf 0.39.4 dependency was replaced with 0.149.16. Its pure-Python
wheel uses the upstream build option and contains no modified runtime source;
provenance, hash and reproduction instructions are in [app/wheels](../app/wheels/README.md).
The repeat audit reported no zeroconf findings. This audit covers pinned Python
requirements, not a complete Android/OS SBOM or every bundled native dependency.
It does not cover the two native libraries added in 0.5.0, the Hey Muse
engine and Opus 1.5.2, which are [built from pinned sources](BUILD.md).
