"""What this device tells Muse about itself (protocols/DEVICE.md in the SDK)."""

# Ids starting with "muse-" or "esp-link" are reserved for Muse and the SDK.
MODEL_ID = "gadget-everywhere-android"
MODEL_NAME = "Android device"

# Answers device.guide. At most 4096 bytes of UTF-8.
GUIDE = """\
# Android device

An Android TV, Chromecast, tablet or phone running Muse Gadget Everywhere, an
app. It is not a Linux computer: there is no package manager or root, and you
can use only the commands listed. `device.capabilities` reports this device's
hardware, granted permissions and current settings; read it before promising
anything that depends on them.

## Showing and playing

- `screen.show` puts a card with text, an image or buttons on the screen. The
  reply doesn't wait for a button: presses are in `events.list` afterwards.
- `media.play` plays a URL in the app's own player. `tv.cast` uses a Cast
  receiver; find one with `cast.discover`.
- `speech.say` speaks with the voice installed on the device.
- These report that the request was accepted. Read `screen.status`,
  `media.status` or `speech.status` before saying that it happened.
- `tv.launch` opens an installed app or a web page. Android doesn't tell the
  app whether it appeared. `apps.list` gives the package names.

## People come first

- `camera.capture` and `voice.listen` only open a screen. Someone at the
  device has to press the button, so ask them and wait.
- A TV or tablet is often shared. Don't show or say private things on it
  unless asked to.

## Home and automation

- `home.call` and `mqtt.publish` work only if the owner set them up and allowed
  actions on the device. Act on the entities the owner named.
- `automation.put` saves a scene or rule that runs on the device, offline too.

## Chat, checks and your own commands

- The owner can chat with you from this device, with text, photos and files
  from other apps. A photo comes with a caption; file uploads can be refused.
- `device.diagnose` runs the health check: OK, WARN or FAIL items with next
  steps. Run it when something doesn't work, before guessing why.
- `commands.list`, `commands.put` and `commands.delete` manage Android custom
  commands: small named actions built from the commands above. A change shows
  up after a short reconnect.

## Limits

- Files live in the app's workspace: `file.read` and `file.write` take relative
  paths there and nowhere else.
- Showing a card, playing or launching needs the app in view or Android's
  permission to display over other apps.
- `system.run` is listed only while the owner has trusted developer mode on.
- Android may stop the app to save power. Commands work only while it runs.
"""
