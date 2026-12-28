# Upstream policy

Upstream (`meta/muse-gadget-sdk`) is a git submodule under
`vendor/` and is **never patched**. All Android adaptation lives in
`app/src/main/python/androidtv/` (compat shims, service/pairing entry
points, `tv.*`) and `app/src/main/java/` (BLE transport, service, UI).

Upstream publishes no versions of the Python SDK, so we pin a commit.

## Keeping up

- **Weekly:** the [`upstream` workflow](../.github/workflows/upstream.yml) runs
  the tests and packages the app with the newest upstream commit. Its summary
  lists what changed in the parts we use. If it fails, it opens an issue. It
  never moves the pin.
- **Every 2 to 4 weeks:** move the pin, even when nothing is broken. Small steps
  are easier to review than 500 commits at once.
- **The same day:** security fixes, and changes to the control stream, pairing or
  token handling. An old client may stop connecting when the service changes.

GitHub pauses scheduled workflows after 60 days without repository activity; the
workflow can also be started by hand.

## Moving the pin

```sh
git submodule update --remote vendor/muse-gadget-sdk
git -C vendor/muse-gadget-sdk log --oneline "$(git rev-parse HEAD:vendor/muse-gadget-sdk)..HEAD" -- linux/src protocols
```

Then verify, in order, before committing the bump:

1. Overlay tests, including the SDK contract in `test_sdk.py`:
   `PYTHONPATH=vendor/muse-gadget-sdk/linux/src:app/src/main/python python3 -m pytest app/src/main/python/androidtv/tests/ -q`.
2. `./gradlew :app:assembleDebug` (Chaquopy pip still resolves), then the isolated
   instrumentation suite. Chaquopy sets up certificates differently from a
   desktop Python, so some breakage shows only on Android.
3. Update the previous release in place with a saved pairing. A pairing the new
   SDK refuses means every user has to pair again.
4. Test actual cloud registration separately; do not let test-runner shutdown
   interrupt a production credential rotation. Pair with the phone app when
   pairing, identity or the saved record changed.
5. Check `compat.py` against upstream `executor.py`: if upstream changed
   `system_run` timeout/kill semantics or added file ops, mirror them. `file.read`
   and `file.write` never reach upstream's executor. Verify default `system.run`
   denial.
6. Remove the device in the Muse app while the service runs, then use a scene or
   a button: the SDK must not have closed the runtime.

## What we depend on

Upstream supports the interfaces under "Building a gadget" in
`linux/AGENTS.md`; everything else can change. Prefer those. These uses are
internal, so look at them first when a bump fails:

| We use | Where | Why |
|---|---|---|
| `pair._verify_and_save` | `pairing.py` | Saves every field the SDK expects in a pairing |
| `pairing`, `ble_setup`, `ble_framing` | `pairing.py` | Android supplies its own Bluetooth transport |
| `Service._stop`, `Service._current` | `service.py` | Connection state and event delivery |
| `config._SDK_TOKEN` | `pairing.py` | Validates a pasted token |
| `config.owner_lock` | `env.py` | Converts a pairing from 0.1 to 0.3 |
| `VideoCall`, `VoiceCall`'s clean-up fields and `speech_timeout` | `voice.py`, `wake.py` | Video calls, confirmed call ends, and calls nobody speaks in |
| `VoiceCall`'s and `VideoCall`'s arguments, `streaming.HTTPStatusError`, the text of `video_call.CallRejected` | `voice.py` | Passes the device only to an SDK that takes it, and tells a refused call from other failures |
| `/chat/history` and `/fs/upload`, with `/api/gadget/*` once those are gone | `chat.py` | Chat history and file upload, before and after upstream's move |
| `wakeword`, `wakeword_input`, `rtc.opus` | `wake.py`, `natives.py` | Hey Muse, and whether both features work here |
| `linux/wakeword/build.sh` | `scripts/build_native.py` | Same sources and flags for the Android library; a test compares them |
| `pair._SystemNetwork`, `pair.FIRST_PROBE_WAIT_S` | `pairing.py` | The network check setup reads, answered from a cache so `get_device_info` isn't held up |
| `muse_turn._bare_message_id` and the other private helpers of `muse_turn` | `live_chat.py` | Live chat is a port of `terminal_chat.py`, which needs `curses` |
| `executor.COMMAND_SPECS` and helpers | `commands.py`, `compat.py` | Base command descriptions and limits |
| What `Service` does with its executor (`specs`, `run`, `release`, `close`) | `service.py` | The SDK lets go of its executor when the pairing goes; scenes and buttons belong to the device and stay |
| `config.DEFAULT_STATE_DIR` | `env.py` | The SDK looks at it to read a pairing, and Android may refuse to show it |

The app creates the SDK's state directory itself. The SDK empties a directory it
created when the device is unpaired, and the app's scenes are in there.
