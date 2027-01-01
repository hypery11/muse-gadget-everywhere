# Validation summary

## 0.6.0-beta.3 — 2027-01-01

This update adds Bluetooth headsets in calls and Simplified Chinese, and moves the Muse SDK to its commit `8b63a27d` of 1 January 2027. Checks used host tests on macOS and four emulators with arm64-v8a system images (API 34, API 34 TV, API 35, and API 35 with 16 KiB pages), without Muse account credentials. The device tests ran on the published APK files. Afterwards only two tests, as described below, and this page changed.

| Check | Result and scope |
| --- | --- |
| Overlay tests | 401 passed |
| Android unit tests (JVM) | 92 passed per variant |
| Builds and lint | Debug, instrumentation and unsigned release APK built for both variants; 0 lint errors, 59 warnings and 2 baseline warnings per variant |
| Packaged files | CA lists, native libraries and 16 KiB alignment (modern) passed; versionCode 15; the same signing certificate as the published 0.6.0-beta.2; three new permissions: `MODIFY_AUDIO_SETTINGS`, `MANAGE_OWN_CALLS` and `VIBRATE` |
| Repository checks | Public-file policy, documentation links, translation check (0 errors, 0 warnings) and script tests passed; no credentials found in the published tree |
| Device tests, API 34 TV emulator (modern) | 531 passed, 50 skipped, 1 failed: `simplifiedChineseGetsEnglish` still expected English. It now expects Simplified Chinese in China and Singapore, and the 10 language tests passed |
| Device tests, API 34 emulator (universal) | 506 passed, 75 skipped, 1 failed: `anEngineThatWasUpdatedIsStartedAgain`. The test's stand-in for a speech engine could go on "speaking" for ever when the test ended a text too early. With that corrected, all Hey Muse tests ran again: 132 passed, 22 skipped, none failed |
| In-place update from the published 0.5.0, 0.6.0-beta.1 and 0.6.0-beta.2 APKs, API 35 emulator (universal) and 16 KiB emulator (modern) | A stand-in pairing record and a scene were saved in the old version, with the network off. After the update both were there and the scene ran. No crash |
| Bluetooth headset | The contributor used the headset support of [#23](https://github.com/hypery11/muse-gadget-everywhere/pull/23) with their glasses on an OPPO Find X9 Pro: ringing, answering, talking, hanging up and declining worked. Emulators have no headset |

## 0.6.0-beta.2 — 2026-12-31

This update fixes gaps in Muse's voice during calls, moves the Muse SDK to its commit `cda38d43` of 28 December 2026 and adds Brazilian Portuguese. Checks used host tests on macOS and five emulators with arm64-v8a system images (API 24, API 34, API 34 TV, API 35, and API 35 with 16 KiB pages), without Muse account credentials. The device tests ran on builds of the commit before the version change. The published APK files differ from those builds only in `AndroidManifest.xml`, where the version changed; every other packaged file is identical.

| Check | Result and scope |
| --- | --- |
| Overlay tests | 401 passed |
| Android unit tests (JVM) | 91 passed per variant |
| Builds and lint | Debug, instrumentation and unsigned release APK built for both variants; 0 lint errors, 56 warnings and 2 baseline warnings per variant |
| Packaged files | CA lists, native libraries and 16 KiB alignment (modern) passed; versionCode 14; the same signing certificate and the same permissions as the published 0.6.0-beta.1 |
| Repository checks | Public-file policy, documentation links, translation check (0 errors, 0 warnings) and script tests passed; no credentials found in the published tree |
| Device tests, API 34 TV emulator (modern) | 532 passed, 50 skipped, none failed |
| Device tests, API 34 emulator (modern) | 507 passed, 75 skipped, none failed |
| Device tests, API 24 emulator (universal) | 470 passed, 110 skipped, 2 failed: `micCaptureDeliversFrames` and `voiceNoteRecordsAWavUnderTheCap`, because that emulator's microphone delivers sound faster than real time, as in earlier versions |
| Speaker that takes no sound for 300, 400, 500 and 1,000 ms, API 34 TV and API 24 emulators (universal) | Every voice call went on and played the rest of the speech. Before the fix, on the TV emulator, a call ended after 400 to 500 ms |
| In-place update from the published 0.5.0 and 0.6.0-beta.1 APKs, API 35 emulator (universal) and 16 KiB emulator (modern) | A stand-in pairing record and a scene were saved in the old version, with the network off. After the update both were there and the scene ran. No crash |

## 0.6.0-beta.1 — 2026-12-23

This update adds **Report this device**, with an optional self-test, QR codes on a TV and a public device list, and Traditional Chinese and Japanese interfaces. Long texts wrap instead of being cut off, and on a TV without a ringtone the screen no longer pauses when an alarm is stopped. Checks used host tests on macOS and four emulators with arm64-v8a system images (API 24, API 34 TV, API 35, and API 35 with 16 KiB pages), without Muse account credentials. Both variants were built from the committed tree, and the device tests ran on those APK files. Afterwards only one test, as described below, and this page changed.

| Check | Result and scope |
| --- | --- |
| Overlay tests | 393 passed with Python 3.11; 393 passed with Python 3.13 |
| Android unit tests (JVM) | 91 passed per variant |
| Builds and lint | Debug, instrumentation and unsigned release APK built for both variants; 0 lint errors, 51 warnings and 2 baseline warnings per variant |
| Packaged files | CA lists, native libraries and 16 KiB alignment (modern) passed; versionCode 13; the same signing certificate as the published 0.5.0 |
| Repository checks | Public-file policy, documentation links, translation check (0 errors, 0 warnings) and 100 script tests passed; no credentials found in the published tree |
| Device tests, API 34 TV emulator (universal) | All 20 test classes, one after another: 532 passed, 50 skipped, none failed |
| Device tests, API 35 emulator (universal) | 509 passed, 73 skipped, none failed |
| Device tests, API 35 emulator with 16 KiB pages (modern) | 509 passed, 73 skipped, none failed |
| Device tests, API 24 emulator (universal) | 472 passed, 108 skipped, 2 failed. `micCaptureDeliversFrames` got 34 frames in one second (15 to 30 expected) and `voiceNoteRecordsAWavUnderTheCap` recorded 44,844 bytes (about 32,044 expected): that emulator's microphone delivers sound faster than real time, as in earlier versions, and the recording code is the same as in 0.5.0. `advertisingIsUnknownWhereAndroidRefusesToSay` now skips below Android 12, where Android does not check the Bluetooth permissions at run time; after that change its class, `ReportDeviceTest`, ran again on this emulator and on the API 35 emulator (universal) with no failure, and the counts here include that run |
| Report with DNS that gets no answer, API 35 emulator | With the self-test skipped, **Continue** was enabled within 20 seconds of opening the report; the report said "Health check: did not finish" and was plain ASCII |
| Report preview in Japanese with the real health check, API 35 emulator | The report was in English and plain ASCII, with no character replaced |
| QR codes on the send page, API 34 TV emulator | The screenshots of both codes decode to the filled-in GitHub form and to the report as text |
| In-place update from the published 0.5.0 APKs, API 35 emulator (universal) and 16 KiB emulator (modern) | In 0.5.0, two settings were changed, two scenes saved and a stand-in pairing record written, with the network off. After the update the 9 compared files were byte-identical, both settings and scenes were there, the first scene ran and the app was still paired. With the connection state set to connected by the test, the home screen showed the invitation to report once, and not again after **No thanks**. No crash |

## 0.5.0 — 2026-12-22

The app is the same as 0.5.0-beta.5, whose full results are in the next section. These checks show that only the version changed, and that both earlier versions update to it.

| Check | Result and scope |
| --- | --- |
| Comparison with the published 0.5.0-beta.5 APKs, both variants | Same files; no difference in the disassembled Kotlin and Java code or in the native libraries; the packaged Python files differ only in their time stamps; in the manifest only the version code and name changed |
| Overlay tests | 389 passed; also 389 passed with the newest upstream SDK commit of 20 December 2026 |
| Android unit tests (JVM) | 70 passed per variant |
| Builds and lint | Debug, instrumentation and unsigned release APK built for both variants; 0 lint errors, 47 warnings and 2 baseline warnings per variant |
| Packaged files | CA lists, native libraries and 16 KiB alignment (modern) passed; versionCode 12; the same signing certificate as 0.5.0-beta.5 |
| Device tests for alarms, the native controls and the runtime | API 35 emulator (universal) and API 35 emulator with 16 KiB pages (modern): 44 passed and 4 skipped on each |
| In-place update from the published 0.5.0-beta.5 and 0.3.1 APKs, on the same two emulators and builds | Settings and saved scenes were there afterwards and ran; the compared files were byte-identical; no crash |
| Weekly upstream check | Repaired: it lacked the NDK and CMake that the main build installs. It now tests and packages the app with the newest upstream commit |

## 0.5.0-beta.5 — 2026-12-21

This update adds alarms and timers, a standby screen, calls from Muse that ring until someone answers, and scenes at a set time of day. When Muse refuses a call, the app now says so, and Hey Muse goes on listening. Muse can speak again after the device's speech engine was updated. With a remote, the settings, voice and camera pages now open with something selected. Scenes that answer a spoken message run again, and the camera page no longer stretches the picture. Checks used host tests on Linux and four emulators with arm64-v8a system images (API 24, API 34 TV, API 35, and API 35 with 16 KiB pages), without Muse account credentials. Both variants were built from a clean checkout, and the device tests ran on those APK files. Afterwards only three tests, as described below, and this page changed.

| Check | Result and scope |
| --- | --- |
| Host Python regression, overlay and upstream SDK tests | On Linux (Python 3.11): 2,654 passed, 27 skipped, none failed |
| Overlay tests alone | 389 passed; 390 passed with the SDK code of an open pull request that moves the chat history and upload addresses |
| Android unit tests (JVM) | 70 passed |
| Builds and lint | Debug, instrumentation and unsigned release APK built for both variants; 0 lint errors, 47 warnings and 2 baseline warnings per variant |
| Packaged files | Both CA lists passed; both native libraries are there for every ABI; the modern build's 152 native libraries met 16 KiB alignment; versionCode 11; the same signing certificate as the published 0.5.0-beta.4 |
| Repository checks | Public-file policy, documentation links and 53 script tests passed; no credentials found in the published tree |
| Broken on purpose | The safeguards of alarms, calls from Muse and the standby screen were taken out one at a time, and the tests noticed every one but one. The exception is the rule that an alarm or call screen counts as left only after it had the focus: the tests also pass without it on these emulators, so it is a precaution and not a tested behavior |

### Device tests

Each cell is passed / skipped. A "Failed" count is given only where tests failed. On each emulator the app was installed fresh, and then each class ran once, one after another. The Play Store was turned off meanwhile, because its updates had ended the speech engine in the middle of a test.

| Device | Build | Runtime | Parity | Alarms | Calls | Calls from Muse | Video calls | Hey Muse | Standby | Bluetooth name | Native libraries | Cloud |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Emulator, API 24 (Android 7.0) | Universal | 10 / 6, 1 failed | 82 / 22 | 25 / 0 | 82 / 18, 1 failed | 17 / 0 | 41 / 4 | 122 / 32 | 10 / 0 | 23 / 7 | 4 / 2 | 1 / 7 |
| Emulator, API 34 TV | Universal | 13 / 4 | 92 / 12 | 25 / 0 | 96 / 5 | 17 / 0 | 43 / 2 | 142 / 12 | 8 / 2 | 29 / 1 | 6 / 0 | 1 / 7 |
| Emulator, API 35 | Universal | 13 / 4 | 85 / 19 | 25 / 0 | 87 / 14 | 16 / 0, 1 failed | 42 / 3 | 132 / 22 | 10 / 0 | 29 / 1 | 6 / 0 | 1 / 7 |
| Emulator, API 35 with 16 KiB pages | Modern | 13 / 4 | 85 / 19 | 25 / 0 | 87 / 14 | 16 / 0, 1 failed | 42 / 3 | 132 / 22 | 10 / 0 | 29 / 1 | 6 / 0 | 1 / 7 |

Three tests failed. `voiceNoteRecordsAWavUnderTheCap` failed on API 24, as in 0.5.0-beta.2 to 0.5.0-beta.4: in one second it recorded 41,644 bytes instead of about 32,044. It failed in two of three repeats and passed in one. That emulator's microphone delivers sound faster than real time. The code that records is the same as in 0.5.0-beta.4.

`itWakesTheDisplayAndGoesOnRinging` for a call from Muse failed on both API 35 emulators, before anything rang: the test turns the display off, and Android turned it on again to open the notice that the test before had already taken back. The app closed that screen at once. The test pressed the sleep key only once and waited in vain; alone it passed in three repeats on each of them. It and the same test for an alarm now press the key again if needed.

`theCameraPreviewHasTheShapeOfThePhoto` failed on API 24, also in three repeats. That emulator's camera doesn't write into the photo how it was held, so the test took an upright photo for a wide one. The preview was right, as pictures of the page show. The test now goes by how the camera sits in the device, and still fails on the build before the correction.

After these changes to the tests, this one and all of the classes for alarms and calls from Muse, 43 tests, passed three times on API 35 and once on each of the other emulators, on the same APK files.

These checks found four mistakes, which were corrected before this build. The tests for each fail on a build without the correction and pass on this one.

- With a remote, the settings, voice, camera and alarms pages opened with the focus on the page itself, so all of it was lit up and nothing was selected. Three of these pages have been like that in earlier versions.
- The first correction of that made the keyboard open by itself on a TV.
- Once the device's speech engine had been updated or stopped by force, Muse could not speak until the app's service was started again. Earlier versions do that too. On the API 35 emulator this was seen with the real engine, after it was installed again over itself as an update does, and after a forced stop. Now the engine is started again and the text is said then. In the device tests Muse spoke again after a forced stop of the real engine on all four emulators. A text is still lost when the engine ends while it is being said.
- A speech engine that has just started can take more than a second before it begins. Hey Muse then listened again while Muse spoke. Earlier versions do that too.

Two more came from people who use the app, and are corrected as well. The new test for each fails on the build before and passes on this one.

- A scene with the event `voice.text` was kept but never ran, because 0.5.0-beta.1 stopped creating that event. The test sends a message from the speech page and waits for the scene's card.
- The camera page stretched the picture over the whole frame. The test takes a photo and compares its shape with the preview's. On the API 35 emulator the preview was also compared with photos by eye, held upright and turned to both sides: shape and direction were the same.

The skips are by design:

- The opt-in tests, the no-microphone check, and the tests that run only on a TV or only on a phone or tablet are the same as in 0.5.0-beta.4.
- The two tests of an alarm and a call from Muse over the screen saver need a rooted image, which the TV image is not. So on a TV this is not shown.
- On API 24, the tests that need a newer Android, a speech recognizer, a Bluetooth adapter that can advertise or another voice are the same as in 0.5.0-beta.4. New among them is the check that the app's Python follows the device's time zone: that image has no command to change the zone.

On the API 35 emulator with a PIN set, three more tests ran on this build: an alarm rings and can be stopped over the lock screen, and a call from Muse can be answered only after the PIN and doesn't show its reason before, with and without the permission to display over other apps. All three passed in each of six runs. Runs before these had failures that came from the tests' own cleaning up: it asked Android only once to open the lock screen. Once Android was still opening it when the next PIN was set, and opened that lock as well; other times it ignored the request, and the lock screen stayed. The tests now ask until the device is open, and begin when a new lock stays. The alarm test waits up to a minute for the alarm's screen, because right after an emulator had started Android took 12 to 17 seconds to show it. They are not part of the app's test files. The TV image has no lock screen.

What these tests use in place of the real thing: a stand-in for Muse; the emulators' own Bluetooth adapter, with nothing listening; speech from each device's text-to-speech engine instead of people; generated video clips, decoded by the emulators' own decoders; in the tests about missed alarms, a time given to the app instead of a night's wait. Whether Muse itself sets an alarm or calls the device when asked needs an account, and was not part of these tests.

### Updates

| Check | Result and scope |
| --- | --- |
| In-place update from the published 0.5.0-beta.4 APK, API 35 emulator (universal) and 16 KiB emulator (modern) | In 0.5.0-beta.4, two settings were changed and two scenes saved, one of them repeating at an interval. After the update the settings and both scenes were there, and the first scene ran. The files were compared as well. On both emulators the settings, the identity and the database were byte-identical, 5 of 8 files; the error report and the two files beside the database had changed. In another run on the API 35 emulator, with a pause before the comparison, all 8 were identical. A scene for a set time could be saved and a timer set; that they go off is shown by the device tests and not here. There was no crash report. Nothing was paired and the network was off, so connecting to Muse again after an update was not tested |
| In-place update from the published 0.3.1 APK, on the same two emulators and builds | In 0.3.1, a setting was changed and two scenes saved, one of them for the event `voice.text`. After the update the setting and both scenes were there, and a message sent from the speech page ran the scene. There was no crash report. The published 0.3.0 APK was updated the same way on the API 35 emulator, with the same result. That failed once before, when a test had left the lock screen open and the speech page could not be shown over it; with the lock screen the failure came again, and without it the test passed. Nothing was paired |

Bluetooth headsets and the remote's microphone are not in this version.

## 0.5.0-beta.4 — 2026-12-20

This update makes the device's Bluetooth name one that the Muse app lists while pairing, shows Muse's cards inside a TV's call screen, pauses "Hey Muse" while the app plays music or video, and moves to the Muse SDK of 18 December 2026. Checks used host tests on Linux and four emulators with arm64-v8a system images (API 24, API 34 TV, API 35, and API 35 with 16 KiB pages), without Muse account credentials. Both variants were built from a fresh clone, and the device tests ran on those APK files. Afterwards only one test and this page changed.

| Check | Result and scope |
| --- | --- |
| Host Python regression, overlay and upstream SDK tests | On Linux (Python 3.11): 2,615 passed, 27 skipped, none failed |
| Overlay tests alone | 350 passed |
| Android unit tests (JVM) | 49 passed |
| Builds and lint | Debug, instrumentation and unsigned release APK built for both variants; 0 lint errors, 43 warnings and 2 baseline warnings per variant |
| Packaged files | Both CA lists passed; both native libraries are there for every ABI; the modern build's 152 native libraries met 16 KiB alignment; versionCode 10; the same signing certificate as the published 0.5.0-beta.3 |
| Repository checks | Public-file policy, documentation links and 53 script tests passed; the workflow lint had no errors and five style notes on older lines; no credentials found in the published tree |

### Device tests

Each cell is passed / skipped. A "Failed" count is given only where tests failed. On each emulator the app was installed fresh, and then each class ran once, one after another.

| Device | Build | Runtime | Parity | Calls | Video calls | Hey Muse | Bluetooth name | Native libraries | Cloud |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Emulator, API 24 (Android 7.0) | Universal | 8 / 5 | 82 / 21 | 77 / 18, 2 failed | 41 / 4 | 120 / 32 | 23 / 7 | 4 / 2 | 1 / 7 |
| Emulator, API 34 TV | Universal | 8 / 5 | 91 / 12 | 92 / 5 | 43 / 2 | 140 / 12 | 29 / 1 | 6 / 0 | 1 / 7 |
| Emulator, API 35 | Universal | 8 / 5 | 85 / 18 | 83 / 14 | 42 / 3 | 130 / 22 | 29 / 1 | 6 / 0 | 1 / 7 |
| Emulator, API 35 with 16 KiB pages | Modern | 7 / 5, 1 failed | 85 / 18 | 83 / 14 | 42 / 3 | 130 / 22 | 29 / 1 | 6 / 0 | 1 / 7 |

The failed runtime test on the 16 KiB emulator was a mistake in the test, `aCardDoesWhatItDidBefore`. It took a card's events from the same queue that the running service empties every second, and failed when the service was first. With that interval cut to 20 ms in a trial build, the old test failed five times out of five. It now reads the events with `events.list`, as Muse does, and passed five times out of five on the same trial build; it failed, as it should, on a build that left one event out. The app was built again together with the corrected test. For both variants its content was the same as that of the tested APK, except for the source files' time in the compiled Python files and the two checksums made from them. With that build the runtime class ran three times on each of the four emulators: 8 passed, 5 skipped, none failed, every time. The published APK files are the ones from the table.

The two failed call tests on the API 24 emulator are the two that failed there in 0.5.0-beta.3, with the same numbers: `micCaptureDeliversFrames` ("frames 33", expected 15 to 30 in one second) and `voiceNoteRecordsAWavUnderTheCap` (a 44,844-byte recording, expected about 32,044). All emulators ran with a silent audio backend. On API 24 it delivers audio faster than real time, which these two tests reject; on the other three they passed. So recording at the right speed is still not shown on API 24 for the final code.

The skips are by design:

- Opt-in tests: 9 parity tests and 7 cloud tests against the real Muse (not run in this version), the TLS, Cast receiver and cloud runtime tests, the 2 live-proxy tests, the camera fixture test, and the one that leaves the device with a lent Bluetooth name for a test across two app starts.
- The no-microphone check needs a device without a microphone.
- Tests for a remote, the sign on a TV, the TV's call screen and the cards in it run only on a TV; tests for the notification, rotation or a call in the background run only on a phone or tablet.
- On API 24, the tests of the call's audio-focus loss, its microphone service type, refused service types, see-through screens, HEIC photos and automation replies need a newer Android. Nine tests need a speech recognizer, which that image lacks. Six tests of the Bluetooth name need a device that can advertise, which that emulator can't. The two tests that let the engine hear "Hey Muse" need another voice than that image's own, which the wake word model does not recognize.
- The BLE advertising test needs Bluetooth permissions, which a fresh installation does not have. After they were granted it ran by itself and passed on the API 34 TV, API 35 and 16 KiB emulators. The Bluetooth name class ran with the same permissions.

What these tests use in place of the real thing: a stand-in for Muse; the emulators' own Bluetooth adapter, with nothing listening; speech from each device's text-to-speech engine instead of people; generated video clips, decoded by the emulators' own decoders. Whether the Muse app lists a device under its lent name needs a phone with the Muse app, and was not part of these tests. On API 24 the clips are written by hand, because that emulator's own H.264 encoder, which only the tests use, crashes.

### Updates

| Check | Result and scope |
| --- | --- |
| In-place update from the published 0.5.0-beta.3 APK, API 35 emulator (universal) and 16 KiB emulator (modern) | In 0.5.0-beta.3, a setting was changed, an automation key made, and a scene and an Android custom command saved. It was then updated while its service was running. Afterwards the settings file with the key, the custom command, the scene, the pairing file and the device's identity were byte-identical. The service was back about 1 second after the installation, Hey Muse was off, and there was no crash report. The scene and the custom command ran. The pairing was made up and the network was off, so connecting to Muse again after an update was not tested |

Bluetooth headsets and the remote's microphone are not in this version.

## 0.5.0-beta.3 — 2026-12-19

This update adds "Hey Muse", a wake phrase that starts a voice call, and video calls. Checks used host tests on Linux and four emulators with arm64-v8a system images (API 24, API 34 TV, API 35, and API 35 with 16 KiB pages), without Muse account credentials. Everything below ran on one commit, the one that sets this version. Both variants were built from a fresh clone of it, and the device tests ran on those APK files.

| Check | Result and scope |
| --- | --- |
| Host Python regression, overlay and upstream SDK tests | On Linux (Python 3.11): 2,263 passed, 27 skipped, none failed |
| Overlay tests alone | 332 passed |
| Android unit tests (JVM) | 47 passed |
| Builds and lint | Debug, instrumentation and unsigned release APK built for both variants; 0 lint errors, 43 warnings and 2 baseline warnings per variant |
| Packaged files | Both CA lists passed; both native libraries are there for every ABI; the modern build's 152 native libraries met 16 KiB alignment; versionCode 9; the same signing certificate as the published 0.5.0-beta.2 |
| Repository checks | Public-file policy, documentation links and 53 script tests passed; the workflow lint had no errors and five style notes on older lines; no credentials found in the published tree |

### Device tests

Each cell is passed / skipped. A "Failed" count is given only where tests failed. On each emulator the app was installed fresh, and then each class ran once, one after another.

| Device | Build | Runtime | Parity | Calls | Video calls | Hey Muse | Native libraries | Cloud |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Emulator, API 24 (Android 7.0) | Universal | 6 / 5 | 78 / 18 | 74 / 6, 2 failed | 40 / 3 | 107 / 22 | 4 / 2 | 1 / 7 |
| Emulator, API 34 TV | Universal | 6 / 5 | 84 / 12 | 78 / 4 | 41 / 2 | 117 / 12 | 6 / 0 | 1 / 7 |
| Emulator, API 35 | Universal | 6 / 5 | 81 / 15 | 80 / 2 | 41 / 2 | 110 / 19 | 6 / 0 | 1 / 7 |
| Emulator, API 35 with 16 KiB pages | Modern | 6 / 5 | 81 / 15 | 80 / 2 | 41 / 2 | 110 / 19 | 6 / 0 | 1 / 7 |

The two failed call tests on the API 24 emulator are the two that failed there in 0.5.0-beta.2, with the same numbers: `micCaptureDeliversFrames` ("frames 33", expected 15 to 30 in one second) and `voiceNoteRecordsAWavUnderTheCap` (a 44,844-byte recording, expected about 32,044). All emulators ran with a silent audio backend. On API 24 it delivers audio faster than real time, which these two tests reject; on the other three they passed. So recording at the right speed is still not shown on API 24 for the final code.

The skips are by design:

- Opt-in tests: 9 parity tests and 7 cloud tests against the real Muse (not run in this version), the TLS, Cast receiver and cloud runtime tests, the 2 live-proxy tests, and the camera fixture test.
- The no-microphone check needs a device without a microphone.
- Tests for a remote, the sign on a TV or the TV's call screen run only on a TV; tests for the notification, rotation or a call in the background run only on a phone or tablet.
- On API 24, the tests of the call's audio-focus loss, its microphone service type, refused service types, see-through screens, HEIC photos and automation replies need a newer Android. Two tests need a speech recognizer, which that image lacks. The two tests that let the engine hear "Hey Muse" need another voice than that image's own, which the wake word model does not recognize.
- The BLE advertising test needs Bluetooth permissions, which a fresh installation does not have. After they were granted it ran by itself and passed on the API 34 TV, API 35 and 16 KiB emulators. The API 24 emulator can't advertise.

No other test was run a second time.

What these tests use in place of the real thing: a stand-in for Muse; speech from each device's text-to-speech engine instead of people; generated video clips, decoded by the emulators' own decoders. On API 24 the clips are written by hand, because that emulator's own H.264 encoder, which only the tests use, crashes.

### What listening and video calls cost

Measured on one emulator at a time, with no other test or build running. These are emulated cores of a desktop computer, so the numbers say nothing about a TV stick or a phone.

| Check | API 34 TV emulator | API 35 emulator |
| --- | --- | --- |
| Listening for "Hey Muse", CPU time per second of audio | The engine 10.2 to 12.3 ms, the whole app 13.9 to 17.1 ms | The engine 9.9 to 10.6 ms, the whole app 14.1 to 14.8 ms |
| Microphone frames lost in a minute of speech and a minute of silence | None | None |
| Receiving a video call (about 1 Mbit/s, with sound), CPU time per second | 44 to 51 ms, without decoding the picture | 44 to 45 ms, without decoding the picture |

### Updates

| Check | Result and scope |
| --- | --- |
| In-place update from the published 0.5.0-beta.2 APK, API 24 emulator (universal) and 16 KiB emulator (modern) | In 0.5.0-beta.2, a setting was changed, an automation key made, and a scene and an Android custom command saved. It was then updated while its service was running. Afterwards the settings file with the key, the custom command, the scene, the pairing file and the device's identity were byte-identical. The service was back about 1 second after the installation, Hey Muse was off, there was no new notice and no crash report. The scene and the custom command ran, and the scene's card was on the screen. The pairing was made up and the network was off, so connecting to Muse again after an update was not tested |

Bluetooth headsets and the remote's microphone are not in this version.

## 0.5.0-beta.2 — 2026-12-16

This update adds voice calls, voice notes, dictation on the Chat page, replies shown as Muse writes them, and the `intent` targets for custom commands. Checks used host tests on Linux and four emulators with arm64-v8a system images (API 24, API 34 TV, API 35, and API 35 with 16 KiB pages), without Muse account credentials. Every run in the device test table used the final code. This version was not run on a Chromecast and was not checked against the real Muse.

| Check | Result and scope |
| --- | --- |
| Host Python regression, overlay and upstream SDK tests | On Linux (Python 3.11): 2,140 passed, 27 skipped, none failed |
| Overlay tests alone | 209 passed |
| Android unit tests (JVM) | 32 passed |
| Builds and lint | Debug and instrumentation APK built for both variants; 0 lint errors, 39 warnings and 2 baseline warnings per variant |
| Packaged files | Both CA lists passed; the modern build's 148 native libraries met 16 KiB alignment; versionCode 8 |
| Repository checks | Public-file policy, documentation links, script tests and workflow lint passed; no credentials found in the published tree |

### Device tests

Each cell is passed / skipped. A "Failed" count is given only where tests failed.

| Device | Build | Runtime tests | Parity tests | Call tests | Cloud tests |
| --- | --- | --- | --- | --- | --- |
| Emulator, API 24 (Android 7.0) | Universal | 6 / 5 | 75 / 18 | 50 / 5, 2 failed | 1 / 4 |
| Emulator, API 34 TV | Universal | 6 / 5 | 81 / 12 | 55 / 2 | 1 / 4 |
| Emulator, API 35 | Universal | 7 / 4 | 78 / 15 | 56 / 1 | 1 / 4 |
| Emulator, API 35 with 16 KiB pages | Modern | 6 / 5 | 78 / 15 | 56 / 1 | 1 / 4 |

The two failed call tests on the API 24 emulator are `micCaptureDeliversFrames` ("frames 33", expected 15 to 30 in one second) and `voiceNoteRecordsAWavUnderTheCap` (a 44,844-byte recording, expected about 32,044). They record from the emulator's microphone and expect it to run in real time. They failed the same way in every full run of the class on that emulator. They are the only tests that read the emulator's real microphone input.

How that came about. When these runs were made, the Mac's audio devices were not usable by newly started emulators. On the API 24 emulator, with the host audio devices, the first of these tests did not finish and everything after it was disturbed. So the API 24, API 35 and 16 KiB emulators were started with a silent audio backend. The two tests passed with that backend on API 35 and on the 16 KiB emulator, but on API 24 it delivers audio faster than real time, which these two tests reject. The same two tests passed on the API 34 TV emulator, which had been started earlier with the host's audio, and they passed on the API 24 emulator in an earlier pass with host audio. This version has therefore not been run on API 24 with a real-time microphone at the final code. Voice calls, voice notes and dictation use that path.

The other skips are by design:

- Opt-in tests: 9 parity tests and 4 cloud tests against the real Muse (not run in this version), the TLS, Cast receiver and cloud runtime tests, the 2 live-proxy tests, and the camera fixture test.
- The no-microphone check needs a device without a microphone.
- The 3 TV keyboard tests run only on a TV. The call test for leaving the call screen runs only on a TV, and the 2 phone notification tests run only on a phone or tablet.
- On API 24, the HEIC test needs Android 9, and the tests of the call's audio-focus loss, its microphone service type and a refused service type change need Android 8 or 11. The automation reply checks need Android 12.
- The BLE advertising test was skipped on the API 24 emulator, which can't advertise. On the TV and 16 KiB emulators, Bluetooth permissions were not granted.

Re-runs. On the API 24 emulator the call tests ran three times in this order: first the full class (2 failed, as above), then once more when the screen had gone to sleep, which added 2 focus failures in the voice note tests (`cancelSendsNothing`, `voiceNoteSendShowsTheReply`; "focus back on the record button", "focus is on Stop and send"), and then again after waking the screen, which gave the 2 failures above. Both sleep-related tests passed when run alone after the screen was woken. No other test was re-run.

The device tests cover the call screen and its rules (one call at a time, the microphone rule, hang-up when a TV leaves the call or when a phone's notification is dismissed), voice notes (cache-only recording, cancel, size cap, stale-file sweep), streaming replies and history merging with a stand-in for Muse, the health check, the share screen, and the automation broadcast's off switch, key check and rate limit.

### Updates

| Check | Result and scope |
| --- | --- |
| In-place update from 0.5.0-beta.1, API 24 emulator | A debug build of the 0.5.0-beta.1 tag (versionCode 7), with a scene, a setting and an automation key made in it, was updated in place to 0.5.0-beta.2 (versionCode 8) while the service was running. The scene, the settings file and the key were byte-identical afterwards, and the app listed and ran the scene. This used a 0.5.0-beta.2 build from before the last fixes. The published 0.5.0-beta.1 APK and the 0.5.0-beta.2 builds tested here carry the same signing certificate, checked with apksigner; the update check itself used a beta.1 built locally. The emulator isn't paired, so the service did not restart by itself after the update: that needs a paired device |

Voice calls and voice notes have run only on emulators, with recorded speech and a stand-in for Muse; they have not run against the real Muse or on a TV with a real microphone. Bluetooth headsets, the remote's microphone, the wake word and video calls are not in this version.

## 0.5.0-beta.1 — 2026-12-15

This update adds chat, sharing, the automation broadcast, the health check and custom commands. Checks used host tests, three emulators with arm64-v8a system images (API 24, API 35, and API 35 with 16 KiB pages), without Muse account credentials, and one Chromecast with Google TV, Android 14 (32-bit), universal, paired to a Muse account. Every device run used the final code.

| Check | Result and scope |
| --- | --- |
| Host Python regression, overlay and upstream SDK tests | On Linux (Python 3.11): 2,075 passed, 27 skipped, none failed |
| Overlay tests alone | 144 passed |
| Builds and lint | Debug and instrumentation APK built for both variants; 0 lint errors, 35 warnings and 2 baseline warnings per variant |
| Packaged files | Both CA lists passed; the modern build's 148 native libraries met 16 KiB alignment; versionCode 7 |

### Device tests

| Device | Build | Runtime tests | Parity tests |
| --- | --- | --- | --- |
| Emulator, API 24 (Android 7.0) | Universal | 6 passed, 5 skipped | 43 passed, 18 skipped |
| Emulator, API 35 | Universal | 7 passed, 4 skipped | 46 passed, 15 skipped |
| Emulator, API 35 with 16 KiB pages | Modern | 6 passed, 5 skipped | 46 passed, 15 skipped |
| Chromecast with Google TV, API 34 (32-bit), paired | Universal | 7 passed, 4 skipped | 49 passed, 12 skipped; with the tests against the real Muse turned on, 59 passed, 2 skipped |

No test failed. The skips are by design:

- Opt-in tests: the 9 tests against the real Muse (run on the Chromecast), the 2 live-proxy tests (run separately on API 35, below), the no-microphone check (run on the Chromecast), and the 4 runtime tests that need a TLS host, a Cast receiver, a camera fixture or the cloud.
- The 3 TV keyboard tests run only on a TV.
- On API 24, the HEIC test needs Android 9 and 2 automation reply checks need Android 12.
- The BLE advertising test was skipped on the API 24 emulator, which can't advertise, and on the 16 KiB emulator, where Bluetooth permissions were not granted.

The device tests cover the health check screen with the service stopped, chat and share screens with a stand-in for Muse, and the automation broadcast's off switch, key check, rate limit and reply-loop guard on every device. The check that the default chat sender works as the first chat call in a fresh process passed when run alone on API 35.

### Against the real Muse

On the Chromecast. Every message started with "[gadget test]" and went to the main chat.

| Check | Result |
| --- | --- |
| Chat | Muse answered in 23 s with the requested word |
| Photo | Muse read a random number drawn into a test image, prepared as the Chat page does (a 25,830-byte JPEG) |
| Chat history | Loaded 20 rows |
| File upload | Saved, overwriting the same test file |
| Share target | The confirmation screen showed the shared text and sent nothing until Send was pressed. After Send, Muse's reply, with the requested word, appeared on the screen in 8 s |
| Automation broadcast | Delivered with a newly generated key; the reply came back through a broadcast `PendingIntent` |
| Android custom command | Created with `commands.put`; Muse ran it from chat 10 s after the request; `commands.delete` removed it and Muse no longer saw it |
| Health check (`device.diagnose`) while connected | No item failed. Pairing, SDK token, service, network, root CAs, clock and the proxy setting were ok. Battery optimization and microphone were warnings: the app is not exempt from battery optimization on this device, and the device has no usable microphone |
| Microphone detection | No usable microphone was found, so voice features stay hidden |

### Proxy, updates and crash reports

| Check | Result and scope |
| --- | --- |
| Live proxy, API 35 emulator | A local HTTP `CONNECT` proxy was set as Android's global proxy. The health check showed it, and its network check reached `api.muse.ai` on port 443 through it; the proxy logged `CONNECT api.muse.ai:443` during the run. With the setting pointing at a closed port, the same test failed, as it should. The Muse connection itself was not run through a proxy, because the emulator is not paired |
| In-place update on the Chromecast, paired | From a development build at versionCode 6 (named 0.4.0-beta.2), running over the device's real 0.4.0-beta.2 data, to 0.5.0-beta.1 (versionCode 7). This is not the published 0.4.0-beta.2 APK; that path is the emulator check below. The pairing, identity, SDK token, scenes and settings files were unchanged. After Start service was pressed, it registered with the Muse in 6 s. As in earlier versions, an update stops the service until the app is opened or the device restarts |
| In-place update from the published 0.4.0-beta.2 APK, API 35 emulator, universal | A scene and a setting were made in 0.4.0-beta.2. After the update, the scenes and settings files were unchanged, and 0.5.0-beta.1 listed and ran the scene and showed the setting. No pairing on the emulator |
| Crash report | Host test with the SDK's simulated Muse: after the service failed with an error, the next connection sent exactly one report, naming the error type but not its message, and the connection after that sent none. On the Chromecast, a run that ended without a clean stop (an update or the test runner ends the process) was reported once to the real Muse, right after the next registration. So an update in place also sends one such report |
| Custom commands in the upstream format | Host tests: offered and run only in developer mode, with parameters passed as JSON on standard input, upstream validation, built-in names kept and the registration size limit applied. Not run on a device in this version |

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
