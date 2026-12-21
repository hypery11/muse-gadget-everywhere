# Get your first card on screen

[Project](../README.md) · [Build](BUILD.md) · [繁體中文](../README.zh-TW.md)

This guide describes the test version **[0.5.0-beta.5](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.5.0-beta.5)**. The last stable version is [0.3.1](https://github.com/hypery11/muse-gadget-everywhere/releases/tag/v0.3.1). Both are available as installable APKs, or as a [source build](BUILD.md).

## Choose a build

| Device | Build |
| --- | --- |
| Chromecast with Google TV, including 32-bit userspace | Universal, Python 3.11 |
| Other Android 7.0+ devices with 4 KiB memory pages | Universal; check hardware capabilities after install |
| ARM64/x86_64 devices with 16 KiB pages | Modern, Python 3.13 |

If unsure, connect ADB and run `adb shell getconf PAGE_SIZE` (4096 or 16384) and `adb shell getprop ro.product.cpu.abi`. Universal and modern builds have the same package name; install one at a time. See [compatibility](COMPATIBILITY.md) and [build commands](BUILD.md).

## Install

Download `muse-gadget-0.5.0-beta.5-universal-debug.apk` or `muse-gadget-0.5.0-beta.5-modern-debug.apk` from the release above. `SHA256SUMS` is provided alongside the APKs. All published APKs since 0.2 use the same development signing certificate, so a new one installs over an old one.

**On a phone or tablet**, open the downloaded APK on the device and allow the installation when Android asks. You don't need a computer.

**On a TV, or if you prefer a computer**, use ADB. On a phone/tablet, enable Developer options and USB debugging, connect USB and accept the Android authorization prompt. On Chromecast with Google TV, open Settings → System → About and tap the Android TV OS build entry seven times. Enable the debugging option offered by that device.

For network ADB, use the address/port shown by Android. If the device offers wireless pairing, run `adb pair HOST:PAIR_PORT`, then `adb connect HOST:CONNECT_PORT`. Older TV builds may offer debugging on port 5555 without a separate pairing-code flow. Ports and menu labels vary by Android version; do not assume the pairing port is the connection port.

```sh
adb devices
adb install -r muse-gadget-0.5.0-beta.5-universal-debug.apk
```

Use the modern filename instead if that is your selected build; source builds are at `app/build/outputs/apk/debug/app-debug.apk`. The `-r` option updates in place and preserves app data. Open the app and start the service after updating.

An incompatible signing key blocks an in-place update, including some local builds and CI artifacts. Do not uninstall reflexively: uninstalling erases pairing and local settings. Keep the original signing key for updates. Production signing is not established yet; these APKs remain development-signed.

## Try local controls

1. Open Muse Gadget Everywhere and select **Start service**.
2. Select **Try a card**. The message field includes an editable example.
3. Select **Show card**. Confirm the text appears, then choose **Close**.
4. Optionally select **Speak text**. TTS needs an installed language/voice engine.

Local actions require the running service. A job being accepted does not prove playback, speech or rendering finished; use **Check display**, **Check speech** or **Check playback** to inspect progress.

## Connect Muse

1. Get your SDK token from [gadgets.muse.ai → Settings → SDK tokens](https://gadgets.muse.ai/settings/sdk-tokens). Read the [SDK terms](https://gadgets.muse.ai/sdk-terms).
2. Home → **Pair with Muse** → paste the token → **Save SDK token**. It stays in private app storage. Never include it in a screenshot or issue.
3. Select **Open setup (10 min)** and allow nearby-device access when asked. Bluetooth must be on, and the hardware must support BLE peripheral mode.
4. In the Muse phone app, open Settings → Devices, enable Developer mode if required, then Add Device.
5. Select the `MuseGadget…` name that this device shows. While setup is open, that is its Bluetooth name; afterwards it gets its own name back. If the Muse app doesn't list it, rename this device by hand to the `MuseGadget…` name, in Android's Bluetooth or device-name settings, and open setup again. You can change the name back after pairing.
6. When paired, select **Start service & open controls**. Wait for **Connected to your Muse**.
7. In a Muse chat, ask: “Show a welcome message on this device.” Specify the paired device’s name if you have several. Confirm the card on its screen.

For ADB-only setup, the legacy `muse_token.txt` import in the app’s external `files/import` directory is still supported. Open Pair once to create the directory. A successful import moves the token into private storage and removes the external file; keep credentials out of shell history.

## Optional Android permissions

**Device → Diagnostics & setup** links to overlay and battery settings. Overlay access permits background screen/app launches and, on a TV, Hey Muse, the screen of an alarm and calls from Muse. **Battery settings** asks Android to let this app run in the background (an Allow dialog on most phones); where there is no such dialog it opens the system's battery list instead. That can help with vendor task killers. These settings are not required just to try a visible local card. Some TVs do not expose a battery settings page; the app reports that limitation.

Camera and microphone permission are requested in their visible flows. Capture requires a tap; speech transcripts are reviewed before sending, except voice notes and calls. Test version 0.5.0-beta.3 adds [Hey Muse](FEATURES.md#hey-muse), which listens without a tap, but only after you turn it on. Home Assistant, MQTT publishing, event forwarding and the trusted developer shell are configured separately in **Device → Settings**. Saving a change there stops the service; return Home and start it again.

## Troubleshooting

| What you see | What to try |
| --- | --- |
| Service stopped / action asks to start service | Home → Start service; check the status line |
| No device in the pairing scan | Check Bluetooth, nearby-device permission, BLE peripheral support, proximity and the on-air name shown in Pair |
| Permission denied after declining the prompt | Tap Open setup to retry, or allow Nearby devices in Android app settings |
| Connected locally, Muse reconnecting | Check network access and saved pairing; do not reset pairing as the first troubleshooting step |
| No Cast receivers | Keep both devices on the same Wi-Fi; guest networks or multicast isolation can block discovery |
| Media URL fails | Use a direct playable media URL or workspace file, not a webpage URL; inspect Check playback |
| Background app launch blocked | Grant overlay access under Diagnostics & setup |
| Cast video is black in screenshots | Some receivers use a hardware overlay; film the physical TV for video evidence |
| Call ends at once with "Muse refused the call (HTTP 404)" | Muse did not open the call; calls may not be turned on for your account yet. Use push-to-talk or a voice note. [More](FEATURES.md#voice-and-video-calls) |
| An alarm sounds, but nothing shows | Open the app to stop it. On a TV, grant overlay access under Diagnostics & setup |
| Hey Muse stopped after a restart or an update | Open the app and touch the screen or press a key. [More about Hey Muse](FEATURES.md#when-it-pauses-or-stops) |
| Camera/voice unavailable | This hardware may not have a camera, microphone or speech recognizer. Check Device capabilities |

To intentionally remove the Muse binding: **Device → Diagnostics & setup → Reset pairing**, then confirm. The SDK token and device identity remain saved. Clearing app data erases more, so prefer the in-app reset when re-pairing is the intended action.

Still stuck? [Ask in Discussions](https://github.com/hypery11/muse-gadget-everywhere/discussions) or [report a bug](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=bug_report.yml). Include app version, device/Android version, exact steps and a redacted screenshot or log. See [SECURITY](../SECURITY.md) before sharing logs.
