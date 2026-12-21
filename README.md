# Muse Gadget Everywhere

**Turn the Android you already own into a gadget for Muse, Meta's personal assistant.** The tablet in the drawer, last year's phone, the TV in the living room: install one app, pair it with Muse, and it has a new job. No root. Free and open source.

[![Release](https://img.shields.io/github/v/release/hypery11/muse-gadget-everywhere?include_prereleases&color=6eb4ff)](https://github.com/hypery11/muse-gadget-everywhere/releases)
[![Build](https://github.com/hypery11/muse-gadget-everywhere/actions/workflows/ci.yml/badge.svg)](https://github.com/hypery11/muse-gadget-everywhere/actions/workflows/ci.yml)
[![Android](https://img.shields.io/badge/Android-7.0%2B-6eb4ff)](docs/COMPATIBILITY.md)
[![License](https://img.shields.io/github/license/hypery11/muse-gadget-everywhere)](LICENSE)

[**Download**](#get-it) · [**繁體中文**](README.zh-TW.md) · [What it can do](docs/FEATURES.md) · [Ask a question](https://github.com/hypery11/muse-gadget-everywhere/discussions)

![A tablet that rings at 7:00, shows a reminder with buttons, and rings when Muse calls](docs/img/hero.gif)

## What it does

| | |
| --- | --- |
| **Wakes you up** | Alarms and timers ring on the device itself, also without a network. Muse can set them for you. |
| **Shows what matters** | Cards with text, pictures and buttons. In between, a standby screen with the time, your next alarm and Muse's latest card. |
| **Rings when Muse calls** | You see why Muse is calling, then answer or decline. The microphone stays off until you answer. |
| **Answers to “Hey Muse”** | Say it, and a voice call starts. Experimental, and off until you turn it on. |
| **Talks, plays and looks** | Voice and video calls, chat, music and video, Cast, reading aloud, photos, and text and barcode reading on the device. |
| **Joins your home** | Scenes at a set time or after an event, Home Assistant and MQTT. Actions that go out are off until you allow them. |

What a device can do depends on its hardware and on the permissions you give. [All features, with their limits →](docs/FEATURES.md)

| On the desk | In your hand | In the living room |
| :-: | :-: | :-: |
| ![A tablet on standby with the time, the next alarm and a card](docs/img/tablet.jpg) | ![A phone with a reminder and buttons](docs/img/phone.jpg) | ![A TV that shows a call from Muse](docs/img/tv.jpg) |

*Real app screens (0.5.0-beta.5) with sample text, taken on emulators; the frames are drawn.*

## Get it

| | Most devices, also Chromecast | Devices with 16 KiB memory pages |
| --- | --- | --- |
| **0.5.0-beta.5**: everything on this page | [**Universal APK**](https://github.com/hypery11/muse-gadget-everywhere/releases/download/v0.5.0-beta.5/muse-gadget-0.5.0-beta.5-universal-debug.apk) | [Modern APK](https://github.com/hypery11/muse-gadget-everywhere/releases/download/v0.5.0-beta.5/muse-gadget-0.5.0-beta.5-modern-debug.apk) |
| **0.3.1**: the last stable version, without calls, chat, alarms, the standby screen and Hey Muse | [Universal APK](https://github.com/hypery11/muse-gadget-everywhere/releases/download/v0.3.1/muse-gadget-0.3.1-universal-debug.apk) | [Modern APK](https://github.com/hypery11/muse-gadget-everywhere/releases/download/v0.3.1/muse-gadget-0.3.1-modern-debug.apk) |

1. **Install.** On a phone or tablet, download the APK, open it and allow the installation. On a TV, [use ADB](docs/GETTING_STARTED.md#install). Android 7.0 or later.
2. **Try it without Muse.** Open the app → **Start service → Try a card → Show card**. No account is needed for this step.
3. **Pair it.** Get a token from [gadgets.muse.ai](https://gadgets.muse.ai/settings/sdk-tokens), then choose **Pair with Muse** in the app. On your phone, open the Muse app → Settings → Devices → Add Device. [Help with pairing →](docs/GETTING_STARTED.md#connect-muse)
4. **Ask for something.** When the app says **Connected to your Muse**, tell Muse: “Show a welcome message on my tablet.”

To let Muse open screens while you use another app, choose **Device → Diagnostics & setup → Grant overlay**.

<details>
<summary>Before you start: Muse account, updates and signing</summary>

- Muse needs an account, its phone app and an SDK token; the [Muse SDK terms](https://gadgets.muse.ai/sdk-terms) apply. Whether you can call Muse also depends on your account. Pairing needs a device that can advertise over Bluetooth LE.
- Updating keeps your pairing and settings: install the new APK over the old one. Published versions since 0.2 share one development signing key; production signing is still planned. [How to update](docs/GETTING_STARTED.md#install)
- Still on 0.2 or 0.3.0? Please update. Those versions trust a certificate authority that has been compromised. [Details](CHANGELOG.md)
- Checksums are on the [release pages](https://github.com/hypery11/muse-gadget-everywhere/releases).

</details>

**It works on your device, or it doesn't? [Tell us](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml).** Every report helps the next person with the same device.

## Build on it

Kotlin looks after the Android hardware and lifecycle. Python checks commands and runs scenes and integrations. The [Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk), unmodified, does the pairing and the connection. Muse, the buttons in the app and your scenes all use the same commands, and you can [add your own](docs/FEATURES.md#workspace-diagnostics-and-trusted-developer-mode).

```sh
git clone --recurse-submodules https://github.com/hypery11/muse-gadget-everywhere.git
cd muse-gadget-everywhere
./gradlew :app:assembleDebug   # JDK 17, Android SDK 35, NDK 28.2.13676358, CMake, Python 3.11, python3 3.9+ for the native build
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

[Architecture & extension points](docs/ARCHITECTURE.md) · [Build prerequisites / modern runtime](docs/BUILD.md) · [Checks & first contributions](CONTRIBUTING.md)

CI builds both universal and modern development APKs with checksums. Download artifacts from a successful [Actions run](https://github.com/hypery11/muse-gadget-everywhere/actions/workflows/ci.yml) while signed into GitHub; these are development builds, not production-signed releases.

<details>
<summary>Compared with the Muse Linux gadget SDK</summary>

How this app compares with the upstream Muse Linux gadget SDK. A check mark means 0.5.0-beta.1 verified it. For newer items, the table names the test version that added them.

| Feature | Status | Needs |
| --- | --- | --- |
| Crash report sent to Muse on the next connection | ✓ | |
| Health check and `device.diagnose`, including the proxy setting | ✓ | |
| Chat with Muse: text, photos, history and file upload | ✓ | A paired Muse |
| Android share target | ✓ | |
| Automation broadcast (`SEND_TO_MUSE`) | ✓ | Turned on in Settings |
| Custom commands in the upstream format | ✓ (host-tested) | Developer mode |
| Android custom commands that Muse can create (`commands.list`, `commands.put`, `commands.delete`) | ✓ | |
| Voice calls and voice notes | new in 0.5.0-beta.2 | A microphone; on a TV without one, a USB or wired headset. Bluetooth headsets aren't supported yet |
| Muse's replies shown as it writes them | new in 0.5.0-beta.2 | A paired Muse |
| Remote control microphone | being evaluated | A remote with a working microphone; if the remote's microphone can't be used, a USB or wired headset works, with no promise yet |
| Wake word: say “Hey Muse” to start a voice call | new in 0.5.0-beta.3, experimental | A microphone. Also a permission, so that you can see when it listens: notifications on a phone or tablet, “Display over other apps” on a TV |
| Video calls: see Muse while you talk | new in 0.5.0-beta.3 | A microphone; no camera |
| Alarms and timers on the device | new in 0.5.0-beta.5 | On a TV, “Display over other apps” to see them |
| Standby screen, also as a screen saver | new in 0.5.0-beta.5 | |
| Calls from Muse: it rings, you answer | new in 0.5.0-beta.5 | A microphone; on a TV, “Display over other apps” |

The wake word is off until you turn it on. [Tell us how well it hears you](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml). [How to use Hey Muse and video calls](docs/FEATURES.md#voice-and-video-calls).

Voice features are offered when the device declares a microphone or a USB or wired headset is attached; otherwise the app shows a line saying a microphone is needed. Linux-only parts (system services, installer, account isolation) are not part of this app.

</details>

## What is verified?

Real hardware testing centers on **Chromecast with Google TV (Android 14, 32-bit userspace)**. The native runtime was also tested on Android API 24 and 35 emulators, including a 16 KiB ARM64 image. This is not a claim that every Android device has been tested.

- Chromecast: BLE pairing, Muse cloud commands, Cast playback/pause/resume/stop, TTS, display cards and reboot reconnection.
- Device/emulator regression: native media, OCR/barcodes, local scenes, lifecycle and UI navigation.
- Still needs community testing: physical phones/tablets, real Home Assistant/MQTT installations and a 72-hour soak.

[Compatibility matrix](docs/COMPATIBILITY.md) · [Validation summary](docs/VALIDATION-RESULTS.md) · [Reproduce the checks](docs/VALIDATION.md) · [Report your device](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml)

The 0.3 upgrade restricts file commands to an app workspace and makes the trusted developer shell opt-in. Native cryptography dependency advisories remain open; see [security boundaries](docs/SECURITY.md) for the known limits.

## Help out

Report a device, improve a setup step, translate a guide or share a scene in [Discussions](https://github.com/hypery11/muse-gadget-everywhere/discussions). To write code, start with [CONTRIBUTING](CONTRIBUTING.md) and the [roadmap](docs/ROADMAP.md).

If your old tablet has a new job now, a ⭐ helps others find this project.

## License

[Apache-2.0](LICENSE). This is an independent community project, not affiliated with or endorsed by Meta. Muse is a trademark of its owner. Upstream SDK and third-party notices are preserved; see [NOTICE](NOTICE) and [upstream integration](docs/UPSTREAM.md).
