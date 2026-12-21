package ai.muse.gadgeteverywhere

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chaquo.python.Python
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Runs the packaged Python, native libraries, player and service on a real Android runtime. */
@RunWith(AndroidJUnit4::class)
class RuntimeDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun command(name: String, params: JSONObject = JSONObject()): JSONObject = JSONObject(
        Python.getInstance().getModule("androidtv.service").callAttr("invoke", name, params.toString()).toString(),
    )
    private fun good(name: String, params: JSONObject = JSONObject()): JSONObject {
        val result = command(name, params)
        assertTrue("$name: $result", result.getBoolean("ok"))
        return result.getJSONObject("payload")
    }
    private fun eventually(timeout: Long = 15000, test: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (test()) return
            Thread.sleep(150)
        }
        assertTrue("condition was not observed within ${timeout}ms", test())
    }
    private fun openScreen(screenClass: Class<out android.app.Activity>): android.app.Activity {
        // NEW_TASK can bring an existing root activity forward without creating
        // one. startActivitySync waits for creation and times out in that case.
        instrumentation.runOnMainSync {
            context.startActivity(Intent(context, screenClass).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        instrumentation.waitForIdleSync()
        eventually { GadgetApplication.visibleActivity.get()?.let { screenClass.isInstance(it) && !it.isFinishing } == true }
        return requireNotNull(GadgetApplication.visibleActivity.get())
    }
    /** Otherwise Android gives the focus to the page itself, which lights up all of it and leaves nothing to press. */
    @Test fun aPageOpenedWithARemoteHasSomethingToPress() {
        fun <T> onMain(block: () -> T): T { var result: Result<T>? = null; instrumentation.runOnMainSync { result = runCatching(block) }; return result!!.getOrThrow() }
        val first = openScreen(AlarmsActivity::class.java)
        eventually { onMain { first.hasWindowFocus() } }
        instrumentation.setInTouchMode(false)   // Android takes it only from the app in front
        for (page in listOf(SettingsActivity::class.java, VoiceActivity::class.java, CameraActivity::class.java, AlarmsActivity::class.java)) {
            onMain { GadgetApplication.visibleActivity.get()!!.startActivity(Intent(first, page)) }
            eventually { onMain { GadgetApplication.visibleActivity.get().let { it !== first && page.isInstance(it) && it!!.hasWindowFocus() } } }
            val screen = GadgetApplication.visibleActivity.get()!!
            val end = SystemClock.elapsedRealtime() + 5000
            fun focused() = onMain { screen.currentFocus }
            while (SystemClock.elapsedRealtime() < end && focused().let { it == null || it is android.widget.ScrollView }) Thread.sleep(50)
            val focus = focused()
            assertTrue("${page.simpleName}: the focus is on $focus", focus is android.widget.Button || focus is android.widget.EditText)
            val around = generateSequence(focus!!.parent) { it.parent }.filterIsInstance<android.widget.ScrollView>().first()
            if (android.os.Build.VERSION.SDK_INT >= 26) assertFalse("${page.simpleName} is lit up while it scrolls", around.defaultFocusHighlightEnabled)
            onMain { screen.finish() }
            eventually { onMain { GadgetApplication.visibleActivity.get() === first && first.hasWindowFocus() } }
        }
        onMain { first.finish() }
    }

    private fun start() {
        Startup.ensurePython(context)
        // Regression tests never rotate or revoke a real account's tokens.
        // Cloud verification is a separate opt-in run after local tests pass.
        if (InstrumentationRegistry.getArguments().getString("cloud") != "true") {
            Python.getInstance().getModule("builtins").callAttr("exec",
                "from musegadget.service import Service\nasync def _local_test_run(self):\n    await self._stop.wait()\nService.run = _local_test_run", Python.getInstance().getModule("builtins").callAttr("dict"))
        }
        openScreen(ControlActivity::class.java)
        instrumentation.waitForIdleSync()
        eventually { GadgetApplication.visibleActivity.get() != null }
        instrumentation.runOnMainSync { GadgetService.start(context) }
        eventually(30000) { Python.isStarted() && command("device.status").optBoolean("ok") }
    }

    /** Calls one function of assets/runtime_checks.py; a failed assertion there fails the test. */
    private fun packagedPython(function: String, vararg arguments: Any) {
        Startup.ensurePython(context)
        val builtins = Python.getInstance().getModule("builtins")
        val scope = builtins.callAttr("dict")
        builtins.callAttr("exec", asset("runtime_checks.py"), scope)
        requireNotNull(scope.callAttr("get", function)).call(*arguments)
    }
    private fun asset(name: String) = instrumentation.context.assets.open(name).bufferedReader().use { it.readText() }

    @Test fun packagedCryptoMatchesUpstreamPairingVector() = packagedPython("check_pairing", asset("link_pairing_v5.json"))

    @Test fun packagedCryptoCompletesNoiseHandshake() = packagedPython("check_noise")

    @Test fun packagedSdkStartsWithAPairingFromAnEarlierRelease() = packagedPython("check_sdk_start", context.filesDir.absolutePath)

    /** Rules for a time of day run on Python's clock, which has to be the device's, also after the owner has moved. */
    @Test fun packagedClockFollowsTheDevicesTimeZone() {
        Startup.ensurePython(context)
        val clock = Python.getInstance().getModule("time")
        fun python() = clock.callAttr("localtime", 1_800_000_000).asList().slice(0..4).map { it.toInt() }
        fun android() = java.util.Calendar.getInstance().apply { timeInMillis = 1_800_000_000_000 }.let {
            listOf(it.get(java.util.Calendar.YEAR), it.get(java.util.Calendar.MONTH) + 1, it.get(java.util.Calendar.DAY_OF_MONTH), it.get(java.util.Calendar.HOUR_OF_DAY), it.get(java.util.Calendar.MINUTE)) }
        fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }
        assertEquals(android(), python())
        val before = java.util.TimeZone.getDefault().id
        val other = if (before == "America/New_York") "Asia/Taipei" else "America/New_York"
        try {
            shell("cmd alarm set-timezone $other")
            val end = SystemClock.elapsedRealtime() + 5000
            while (java.util.TimeZone.getDefault().id != other && SystemClock.elapsedRealtime() < end) Thread.sleep(100)
            org.junit.Assume.assumeTrue("this Android has no command for it", java.util.TimeZone.getDefault().id == other)
            assertEquals(android(), python())
        } finally { shell("cmd alarm set-timezone $before") }
    }

    @Test fun packagedTrustStoreExcludesCompromisedRoot() = packagedPython("check_trust_store")

    @Test fun packagedTrustStoreReachesHostWhenExplicitlyRequested() {
        val host = InstrumentationRegistry.getArguments().getString("tlsHost")
        org.junit.Assume.assumeTrue("network TLS verification is opt-in", host != null)
        packagedPython("check_tls", host!!)
    }

    @Test fun packagedRuntimeMediaScreenVisionAndLifecycle() {
        org.junit.Assume.assumeTrue("cloud tests run separately", InstrumentationRegistry.getArguments().getString("cloud") != "true")
        start()
        val caps = good("device.capabilities")
        assertEquals("android", caps.getString("platform"))
        assertTrue(caps.getJSONArray("commands").length() >= 30)
        assertFalse(caps.getBoolean("developer_mode"))
        assertFalse(command("system.run", JSONObject().put("command", "id")).getBoolean("ok"))
        assertFalse(command("file.read", JSONObject().put("path", "../musegadget/pairing.json")).getBoolean("ok"))
        assertTrue(good("apps.list").getJSONArray("apps").length() > 0)
        good("sensors.read")
        good("screen.show", JSONObject().put("title", "Muse verification").put("text", "Chromecast / Android native runtime").put("ttl_s", 30))
        eventually { good("screen.status").optString("state") == "rendered" }
        good("screen.clear")
        openScreen(ControlActivity::class.java)

        // A real decodable offline audio stream verifies ExoPlayer and packaged codecs.
        val workspace = File(context.filesDir, "workspace/validation").apply { mkdirs() }
        val rate = 16000
        val size = rate * 2 * 8
        val wave = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
        wave.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
        wave.putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        wave.put("data".toByteArray()).putInt(size)
        repeat(size / 2) { wave.putShort(0) }
        File(workspace, "silence.wav").writeBytes(wave.array())
        good("media.play", JSONObject().put("url", "validation/silence.wav").put("queue", JSONArray().put("validation/silence.wav")))
        eventually { good("media.status").optString("state") == "playing" }
        good("media.control", JSONObject().put("action", "pause"))
        eventually { good("media.status").optString("state") == "paused" }
        good("media.control", JSONObject().put("action", "seek").put("value", 2))
        assertTrue(good("media.status").getDouble("position_s") >= 1.9)
        good("media.control", JSONObject().put("action", "next"))
        assertEquals(1, good("media.status").getInt("index"))
        good("media.control", JSONObject().put("action", "stop"))
        assertEquals("idle", good("media.status").getString("state"))

        // Bundled OCR must recognize pixels without a network model download.
        val bitmap = Bitmap.createBitmap(1200, 300, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        canvas.drawText("MUSE 2026", 60f, 190f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 120f })
        File(workspace, "ocr.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val vision = good("vision.analyze", JSONObject().put("path", "validation/ocr.png"))
        assertTrue(vision.getString("text"), vision.getString("text").contains("2026"))
        assertEquals("on_device", vision.getString("processing"))
        instrumentation.context.assets.open("validation-qr.png").use { input -> File(workspace, "qr.png").outputStream().use { input.copyTo(it) } }
        val barcodes = good("vision.analyze", JSONObject().put("path", "validation/qr.png").put("mode", "barcode")).getJSONArray("barcodes")
        assertTrue(barcodes.toString(), (0 until barcodes.length()).any { barcodes.getJSONObject(it).optString("value") == "MUSE-VALIDATION-2026" })
        if (!caps.getBoolean("camera")) assertFalse(command("camera.capture").getBoolean("ok"))
        if (!caps.getBoolean("microphone") || !caps.getBoolean("speech_recognizer")) assertFalse(command("voice.listen").getBoolean("ok"))

        val scene = JSONObject().put("id", "validation_scene").put("actions", JSONArray().put(JSONObject().put("command", "screen.show").put("params", JSONObject().put("text", "Scene verified"))))
        good("automation.put", scene)
        assertTrue(good("automation.run", JSONObject().put("id", "validation_scene")).getBoolean("completed"))
        good("automation.delete", JSONObject().put("id", "validation_scene"))
        good("events.emit", JSONObject().put("type", "validation.complete").put("notify", false))
        assertTrue(good("events.list").getJSONArray("events").length() > 0)
        good("screen.clear")
        val screens = mutableListOf<Class<out android.app.Activity>>(ControlActivity::class.java, SettingsActivity::class.java)
        if (Startup.missingBlePermissions(context).isEmpty()) screens.add(PairActivity::class.java)
        for (screenClass in screens) {
            val screen = openScreen(screenClass)
            instrumentation.waitForIdleSync()
            if (screenClass == ControlActivity::class.java) {
                instrumentation.uiAutomation.takeScreenshot()?.let { shot ->
                    File(workspace, "controls.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    shot.recycle()
                }
            }
            instrumentation.runOnMainSync { screen.finish() }
        }
        val report = JSONObject().put("capabilities", caps).put("vision", vision).put("status", good("device.status"))
        File(workspace, "device-report.json").writeText(report.toString(2))

        // Exercise the rapid stop/start race, preserving all credentials.
        repeat(3) {
            val previous = DeviceBridge.current
            instrumentation.runOnMainSync { GadgetService.stop(context); GadgetService.start(context) }
            eventually(30000) { DeviceBridge.current != null && DeviceBridge.current !== previous && command("device.capabilities").optBoolean("ok") }
        }
        good("device.capabilities")
        val castHost = InstrumentationRegistry.getArguments().getString("castHost")
        if (castHost != null) {
            val discovery = good("cast.discover")
            assertTrue("Cast discovery must find a receiver", discovery.getJSONArray("devices").length() > 0)
            val castResults = JSONArray()
            fun cast(action: String, extra: JSONObject = JSONObject()): JSONObject {
                val result = good("tv.cast", extra.put("host", castHost).put("action", action))
                castResults.put(result)
                return result
            }
            val initial = cast("status")
            cast("play_url", JSONObject().put("url", "https://www.w3schools.com/html/mov_bbb.mp4"))
            assertEquals("PAUSED", cast("pause").getString("player"))
            assertEquals("PLAYING", cast("play").getString("player"))
            cast("volume", JSONObject().put("value", initial.getDouble("volume")))
            assertEquals("IDLE", cast("stop").getString("player"))
            good("speech.say", JSONObject().put("text", "Muse 測試完成").put("language", "zh-TW"))
            eventually(20000) { good("speech.status").optString("state") == "completed" }
            if (InstrumentationRegistry.getArguments().getString("cloud") == "true")
                eventually(30000) { good("device.status").getString("state") == "connected" }
            File(workspace, "cast-report.json").writeText(JSONObject().put("discovery", discovery)
                .put("cast", castResults).put("speech", good("speech.status")).put("connection", good("device.status").getString("state")).toString(2))
        }
    }

    /** The card as Muse sees it, before and after it moved into its own part. */
    @Test fun aCardDoesWhatItDidBefore() {
        org.junit.Assume.assumeTrue("cloud tests run separately", InstrumentationRegistry.getArguments().getString("cloud") != "true")
        start()
        val workspace = File(context.filesDir, "workspace/validation").apply { mkdirs() }
        val picture = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        File(workspace, "card.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        picture.recycle()
        // Where Muse reads them: the running service takes them from the bridge every second, so a test that did the same would race it.
        fun events(type: String, job: String): List<JSONObject> = good("events.list").getJSONArray("events")
            .let { list -> (0 until list.length()).map { list.getJSONObject(it) } }
            .filter { it.getString("type") == type && it.getJSONObject("data").optString("job_id") == job }
        fun status() = good("screen.status")
        fun findButton(view: android.view.View, label: String): android.widget.Button? {
            if (view is android.widget.Button && view.text.toString() == label) return view
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) findButton(view.getChildAt(i), label)?.let { return it }
            return null
        }
        try {
            good("screen.clear")
            // Buttons and a workspace picture.
            val shown = good("screen.show", JSONObject().put("title", "Card").put("text", "Body").put("image", "validation/card.png")
                .put("buttons", JSONArray().put(JSONObject().put("id", "yes").put("label", "Yes please")).put(JSONObject().put("id", "no").put("label", "No thanks"))))
            val job = shown.getString("job_id")
            eventually { status().let { it.optString("state") == "rendered" && it.optString("job_id") == job } }
            assertEquals("card", status().getString("mode"))
            eventually { status().optString("image_state") == "rendered" }
            val activity = requireNotNull(GadgetApplication.visibleActivity.get())
            assertTrue(activity is DisplayActivity)
            eventually { events("screen.shown", job).isNotEmpty() }
            instrumentation.runOnMainSync { requireNotNull(findButton(activity.window.decorView, "Yes please")).performClick() }
            eventually { events("screen.action", job).isNotEmpty() }
            assertEquals("yes", events("screen.action", job).single().getJSONObject("data").getString("id"))
            good("screen.clear")
            eventually { status().optString("state") == "hidden" }

            // A card with a time limit closes itself.
            good("screen.show", JSONObject().put("text", "Short").put("ttl_s", 1))
            eventually { status().optString("state") == "rendered" }
            eventually { status().optString("state") == "hidden" }

            // A new card takes over: the old one's time limit must not close it.
            good("screen.show", JSONObject().put("text", "First").put("ttl_s", 2))
            eventually { status().optString("state") == "rendered" }
            val second = good("screen.show", JSONObject().put("text", "Second")).getString("job_id")
            eventually { status().optString("job_id") == second }
            Thread.sleep(3500)
            assertEquals("rendered", status().getString("state"))
            assertEquals(second, status().getString("job_id"))
            good("screen.clear")
            eventually { status().optString("state") == "hidden" }

            // A picture that cannot be fetched is reported, and the card stays.
            val broken = good("screen.show", JSONObject().put("text", "No picture").put("image", "http://muse-card-test.invalid/x.png")).getString("job_id")
            eventually { status().optString("image_state") == "error" }
            assertEquals("rendered", status().getString("state"))
            eventually { events("screen.error", broken).isNotEmpty() }
        } finally {
            command("screen.clear")
            File(workspace, "card.png").delete()
        }
    }

    /** Upstream's stop can take up to 8 s (a token rotation under way): a start right after it must still run. */
    @Test fun startRightAfterASlowStopRunsAgain() {
        org.junit.Assume.assumeTrue("cloud tests run separately", InstrumentationRegistry.getArguments().getString("cloud") != "true")
        Startup.ensurePython(context)
        val builtins = Python.getInstance().getModule("builtins")
        // A main that ignores the stop and ends after 6 s, and the calls it got; the real one goes back afterwards.
        val scope = builtins.callAttr("dict")
        builtins.callAttr("exec", "import time\nimport androidtv.service as service\noriginal = service.main\ncalls = []\n" +
            "def slow_main(*args, **kwargs):\n    calls.append(time.monotonic())\n    time.sleep(6)\nservice.main = slow_main", scope)
        fun calls() = builtins.callAttr("len", scope.callAttr("get", "calls")).toInt()
        try {
            // An earlier test may have left the real service running: it has to be gone for the first start.
            instrumentation.runOnMainSync { GadgetService.stop(context) }
            eventually(30000) { !GadgetService.running }
            instrumentation.runOnMainSync { GadgetService.start(context) }
            eventually(30000) { calls() == 1 }
            instrumentation.runOnMainSync { GadgetService.stop(context); GadgetService.start(context) }
            eventually(15000) { calls() >= 2 }
        } finally {
            builtins.callAttr("exec", "service.main = original", scope)
            instrumentation.runOnMainSync { GadgetService.stop(context) }
            eventually(30000) { !GadgetService.running }
        }
    }

    @Test fun controlsKeepDraftsAndValidateBeforeDispatch() {
        val activity = openScreen(ControlActivity::class.java)
        fun find(view: android.view.View, match: (android.view.View) -> Boolean): android.view.View? {
            if (match(view)) return view
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), match)?.let { return it }
            return null
        }
        fun nav(index: Int) = requireNotNull(find(activity.window.decorView) { it.tag == "nav_$index" })
        fun field(label: Int) = requireNotNull(find(activity.window.decorView) {
            it is android.widget.EditText && it.contentDescription == context.getString(label)
        }) as android.widget.EditText
        instrumentation.runOnMainSync {
            nav(1).performClick()
            field(R.string.control_message).setText("Keep this draft across tabs")
            nav(2).performClick()
            field(R.string.control_media_url).setText("validation/silence.wav")
            nav(1).performClick()
            assertEquals("Keep this draft across tabs", field(R.string.control_message).text.toString())
            nav(2).performClick()
            assertEquals("validation/silence.wav", field(R.string.control_media_url).text.toString())
            nav(3).performClick()
            field(R.string.scene_name).setText("../invalid")
            requireNotNull(find(activity.window.decorView) { it is android.widget.Button && it.text == context.getString(R.string.control_scene) }).performClick()
            assertNotNull("Invalid names must stay in the form with an error", field(R.string.scene_name).error)
            for (index in 0..4) {
                nav(index).performClick()
                assertTrue("Current destination must remain selected", nav(index).isSelected)
            }
            nav(0).performClick()
        }
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync { activity.finish() }
    }

    @Test fun castDiscoveryFindsTheRequestedReceiver() {
        val castHost = InstrumentationRegistry.getArguments().getString("castHost")
        org.junit.Assume.assumeTrue("Cast discovery needs a receiver selected with castHost", castHost != null)
        val devices = CastDiscovery.discover(context).getJSONArray("devices")
        val hosts = (0 until devices.length()).map { devices.getJSONObject(it).getString("host") }
        assertTrue("$castHost not among discovered receivers $hosts", castHost in hosts)
    }

    @Test fun cloudRegistrationWhenExplicitlyRequested() {
        org.junit.Assume.assumeTrue("cloud verification is opt-in", InstrumentationRegistry.getArguments().getString("cloud") == "true")
        start()
        eventually(45000) { good("device.status").getString("state") == "connected" }
        good("device.capabilities")
        // Wait for cooperative shutdown before the runner terminates the process.
        instrumentation.runOnMainSync { GadgetService.stop(context) }
        eventually(30000) { !command("device.status").optBoolean("ok") }
    }

    @Test fun cameraCaptureOnExplicitEmulatorFixture() {
        org.junit.Assume.assumeTrue("requires an explicitly selected emulator camera fixture", InstrumentationRegistry.getArguments().getString("cameraFixture") == "true")
        org.junit.Assume.assumeTrue("grant CAMERA to the emulator before starting instrumentation", context.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED)
        start()
        val directory = File(context.filesDir, "workspace/camera")
        val before = directory.list()?.toSet() ?: emptySet()
        val activity = openScreen(CameraActivity::class.java)
        fun findButton(view: android.view.View): android.widget.Button? {
            if (view is android.widget.Button && view.text.toString() == context.getString(R.string.camera_take)) return view
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) findButton(view.getChildAt(i))?.let { return it }
            return null
        }
        try {
            eventually(15000) {
                instrumentation.runOnMainSync { findButton(activity.window.decorView)?.performClick() }
                directory.list()?.any { it !in before && File(directory, it).length() > 1000 } == true
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    private fun findButton(view: android.view.View, text: Int): android.widget.Button? {
        if (view is android.widget.Button && view.text.toString() == context.getString(text)) return view
        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) findButton(view.getChildAt(i), text)?.let { return it }
        return null
    }
    private fun <T : android.view.View> find(view: android.view.View, type: Class<T>): T? {
        if (type.isInstance(view)) return type.cast(view)
        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), type)?.let { return it }
        return null
    }

    @Test fun theCameraPreviewHasTheShapeOfThePhoto() {
        val manager = context.getSystemService(android.hardware.camera2.CameraManager::class.java)
        org.junit.Assume.assumeTrue("this device has no camera", manager.cameraIdList.isNotEmpty())
        org.junit.Assume.assumeTrue("CAMERA was not granted", context.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED)
        val directory = File(context.filesDir, "workspace/camera")
        val before = directory.list()?.toSet() ?: emptySet()
        val activity = openScreen(CameraActivity::class.java)
        try {
            fun photo() = directory.listFiles()?.firstOrNull { it.name !in before && it.length() > 1000 }
            eventually(30000) {
                instrumentation.runOnMainSync { findButton(activity.window.decorView, R.string.camera_take)?.performClick() }
                Thread.sleep(1000); photo() != null
            }
            val file = photo()!!
            val size = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(file.path, size)
            // From how the camera sits in the device, not from the file: the API 24 emulator's camera doesn't write the direction down.
            val info = manager.cameraIdList.map { manager.getCameraCharacteristics(it) }
            val camera = info.firstOrNull { it.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK } ?: info.first()
            @Suppress("DEPRECATION") val screen = activity.windowManager.defaultDisplay.rotation * 90
            val turned = ((camera.get(android.hardware.camera2.CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) - screen) % 180 != 0
            val long = maxOf(size.outWidth, size.outHeight).toFloat(); val short = minOf(size.outWidth, size.outHeight).toFloat()
            val expected = if (turned) short / long else long / short
            val picture = android.graphics.RectF(); val view = android.graphics.RectF()
            instrumentation.runOnMainSync {
                val preview = find(activity.window.decorView, android.view.TextureView::class.java)!!
                view.set(0f, 0f, preview.width.toFloat(), preview.height.toFloat())
                preview.getTransform(null).mapRect(picture, view)
            }
            assertEquals("photo ${size.outWidth}x${size.outHeight}, turned $turned; preview $picture in $view", expected, picture.width() / picture.height(), 0.02f)
            assertTrue("$picture in $view", picture.width() <= view.width() + 1 && picture.height() <= view.height() + 1)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            directory.listFiles()?.filter { it.name !in before }?.forEach { it.delete() }
        }
    }

    /** People have scenes since 0.3 that speak or show something when a spoken message is sent. */
    @Test fun aSentVoiceMessageRunsItsScene() {
        org.junit.Assume.assumeTrue("cloud tests run separately", InstrumentationRegistry.getArguments().getString("cloud") != "true")
        start()
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        val old = ChatClient.sender
        ChatClient.sender = object : ChatSender {
            override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): JSONObject { sent.add(text); return JSONObject().put("ok", true).put("reply", "heard") }
            override fun sendVoice(wav: ByteArray, waitS: Int) = JSONObject().put("ok", false)
            override fun upload(name: String, bytes: ByteArray, mime: String) = JSONObject().put("ok", false)
            override fun history(limit: Int) = JSONObject().put("ok", false)
        }
        fun heard() = good("events.list").getJSONArray("events").let { all -> (0 until all.length()).map { all.getJSONObject(it) }.filter { it.getString("type") == "voice.text" } }
        try {
            good("automation.put", JSONObject("""{"id":"validation_heard","event":"voice.text","cooldown_s":1,"actions":[{"command":"screen.show","params":{"text":"Message sent"}}]}"""))
            // The longest one is over what an event may carry: it still runs the scene and reaches Muse whole.
            for (text in listOf("[gadget test] water the plants", "[gadget test] " + "花".repeat(4000))) {
                val count = heard().size
                good("screen.clear")
                val activity = openScreen(VoiceActivity::class.java)
                instrumentation.runOnMainSync {
                    find(activity.window.decorView, android.widget.EditText::class.java)!!.setText(text)
                    findButton(activity.window.decorView, R.string.voice_send)!!.performClick()
                }
                eventually { heard().size == count + 1 }
                assertTrue(text.startsWith(heard().first().getJSONObject("data").getString("text").take(500)))
                assertEquals("Muse gets the message from the chat, not a second time as an event", "local", heard().first().getString("delivery"))
                eventually { good("screen.status").toString().contains("Message sent") }
                eventually { sent.lastOrNull() == text }
                instrumentation.runOnMainSync { activity.finish() }
                Thread.sleep(1500)   // the scene's cooldown
            }
            assertEquals(2, sent.size)
        } finally {
            ChatClient.sender = old
            command("automation.delete", JSONObject().put("id", "validation_heard")); command("screen.clear")
            instrumentation.runOnMainSync { GadgetService.stop(context) }
            eventually(30000) { !command("device.status").optBoolean("ok") }
        }
    }

    @Test fun bleAdvertisingLifecycleWhenSupported() {
        org.junit.Assume.assumeTrue("BLE permissions not granted", Startup.missingBlePermissions(context).isEmpty())
        val manager = context.getSystemService(android.bluetooth.BluetoothManager::class.java)
        org.junit.Assume.assumeTrue("BLE advertising hardware unavailable", manager?.adapter?.isEnabled == true && manager.adapter.bluetoothLeAdvertiser != null)
        val own = manager.adapter.name
        try {
            repeat(2) {
                val transport = BleTransport()
                try { transport.open(context, "Muse validation"); assertTrue(transport.is_open()) }
                finally { transport.shutdown() }
                assertFalse(transport.is_open())
            }
        } finally { eventually { manager.adapter.name == own } }
    }
}
