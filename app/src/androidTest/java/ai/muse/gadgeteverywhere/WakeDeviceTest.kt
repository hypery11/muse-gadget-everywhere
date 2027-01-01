package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.widget.CompoundButton
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Hey Muse switch, its service type and notifications, the TV's sign, and who gets the microphone. A fake engine
 * stands in for Python, so nothing is recognised and nothing connects; the service and the screens are the real ones.
 */
@RunWith(AndroidJUnit4::class)
class WakeDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val isTv get() = Hardware.isTv(context)
    private val notifications get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /** Runs as Python's wake flow does: until a stop, a result the test hands in, or the capture going away. */
    private class FakeWake : WakeEngine {
        val runs = AtomicInteger()
        val stops = AtomicInteger()
        /** Runs that have not returned; more than one at a time would be a second listener. */
        val going = AtomicInteger()
        @Volatile var mostGoing = 0
        @Volatile var audio: CallAudio? = null
        @Volatile var listener: CallListener? = null
        @Volatile var options: JSONObject? = null
        @Volatile var statusResult: JSONObject = JSONObject().put("ok", true).put("error", "")
        @Volatile var statusOnMain = false
        /** What each run ends with by itself; a run with nothing here goes on until it is stopped. */
        val results = LinkedBlockingQueue<JSONObject>()
        /** While this is set, a stopped run returns only once it is counted down. */
        @Volatile var late: CountDownLatch? = null
        /** While this is set, a run has the microphone but does not listen yet, as while Python builds the detector. */
        @Volatile var building: CountDownLatch? = null
        /** Events a test has the run send, on its own worker as Python does. Around a call they come with what Python does there. */
        val say = LinkedBlockingQueue<String>()
        /** Python's own view of a call: it accepts a hang-up from the wake until the call is over. */
        @Volatile private var inCall = false
        @Volatile private var hung = false
        val hangUps = AtomicInteger()
        /** While this is set, a call that was hung up is over only once it is counted down, as while Python ends it at Muse. */
        @Volatile var ending: CountDownLatch? = null
        @Volatile private var stopped = false

        /** What voice.hang_up does while the wake flow runs. */
        fun hangUp(): Boolean { hangUps.incrementAndGet(); if (inCall) hung = true; return inCall }

        private fun send(json: String, audio: CallAudio, listener: CallListener) {
            val type = JSONObject(json).getString("type")
            val over = type == "call_ended" || type == "call_failed"
            if (type == "wake") { inCall = true; hung = false }
            if (over) audio.endCall()
            listener.onEvent(json)
            if (type == "wake") audio.beginCall()
            if (over) { inCall = false; if (!stopped) listener.onEvent("""{"type":"listening"}""") }
        }

        override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
            mostGoing = maxOf(mostGoing, going.incrementAndGet())
            try {
                stopped = false
                this.audio = audio; this.listener = listener; options = JSONObject(optionsJson)
                runs.incrementAndGet()
                while (!stopped && audio.isActive() && building?.await(5, TimeUnit.MILLISECONDS) == false) { }
                if (!stopped) listener.onEvent("""{"type":"listening"}""")
                while (!stopped) {
                    results.poll(5, TimeUnit.MILLISECONDS)?.let { return it }
                    say.poll()?.let { send(it, audio, listener) }
                    if (inCall && hung && ending?.count != 1L) send("""{"type":"call_ended","reason":"hung_up"}""", audio, listener)
                    if (!audio.isActive()) { if (!stopped) Thread.sleep(50); break }
                }
                late?.await(20, TimeUnit.SECONDS)
                if (stopped && inCall) send("""{"type":"call_ended","reason":"stopped"}""", audio, listener)
                return if (stopped) JSONObject().put("ok", true).put("reason", "stopped") else failure("AudioStopped")
            } finally { inCall = false; going.decrementAndGet() }
        }

        override fun stop(): Boolean {
            if (going.get() == 0) return false
            stops.incrementAndGet()
            stopped = true
            return true
        }

        override fun status(): JSONObject {
            if (Looper.myLooper() == Looper.getMainLooper()) statusOnMain = true
            return statusResult
        }
    }

    private companion object {
        const val LISTENING = "Listening for Hey Muse"
        const val PAUSED = "Hey Muse is paused"
        const val NEEDS_MIC = "Calls, voice notes and Hey Muse need a microphone. On a TV, plug in a USB or wired headset."
        const val NEEDS_OVERLAY = "On a TV, Hey Muse shows a small sign while it listens. Allow Display over other apps first."
        const val NEEDS_NOTIFICATIONS = "Hey Muse shows a notification while it listens. Allow notifications first."
        const val STOPPED_LINE = "Listening stopped. Turn Hey Muse off and on to start it again."
        const val NEEDS_PERMISSION = "Hey Muse needs microphone permission."
        const val NEEDS_SERVICE = "Hey Muse listens only while the service runs. Start the service on Home."
        const val CALL_FIRST = "You're on a call with Muse. Hang up first."
        const val CALL_ENDING = "The call is ending…"
        const val RECORDING = "Listening…"
        const val DISCLOSURE = "Hey Muse is experimental. In the SDK's own tests it heard 71 to 80 of 100 synthetic voices, and woke by " +
            "mistake about 0.3 to 1.4 times an hour (low to high sensitivity); real voices haven't been measured. Each wake starts a call " +
            "that sends audio to Muse, beginning with the last second before it. A call that hears no speech in its first 5 seconds ends. " +
            "It also ends a call that's going on in the Muse app. The microphone stays on while listening, which uses battery."
        const val WAKE = """{"type":"wake"}"""
        const val READY = """{"type":"state","state":"ready"}"""
        const val IN_CALL = "On a call with Muse"
        fun over(reason: String) = """{"type":"call_ended","reason":"$reason"}"""
        fun failed(error: String) = """{"type":"call_failed","error":"$error"}"""
        fun failure(name: String): JSONObject = JSONObject().put("ok", false).put("error", name)
    }

    // ---- Setup ----

    private val wake = FakeWake()
    private val captures = CopyOnWriteArrayList<CallAudio>()
    private val extra = mutableListOf<CallAudio>()
    private val savedEngine = WakeWord.engine
    private val savedFactory = WakeWord.audioFactory
    private val savedRetry = WakeWord.retryDelayMs
    private val savedSteady = WakeWord.steadyMs
    private val savedWatch = WakeWord.watchMs
    private val savedCheck = CallSession.permissionCheck
    private val savedCallEngine = CallSession.engine
    private val savedCallAudio = CallSession.audioFactory
    private val savedVideoCheck = CallSession.videoCheck
    private val savedNotifications = GadgetService.notificationCheck
    private val savedTyped = GadgetService.startForegroundTyped
    private val savedRequest = SettingsActivity.requestMic
    private val savedRecorder = ChatPage.recorderFactory
    private val savedSender = ChatClient.sender
    private val savedWait = CallSession.screenWaitMs
    private val savedRelease = CallSession.releaseMs
    private val savedClose = CallActivity.closeMs
    private val savedErrorClose = CallActivity.errorCloseMs
    private val savedOpen = CallActivity.openScreen
    private val savedSpeech = NativeMedia.speechEngine
    private var savedSettings = "{}"
    private var pushState: PyObject? = null

    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command)
        .let { ParcelFileDescriptor.AutoCloseInputStream(it).use { s -> s.readBytes().decodeToString() } }

    private fun overlay(allowed: Boolean) {
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW ${if (allowed) "allow" else "ignore"}")
        eventually { android.provider.Settings.canDrawOverlays(context) == allowed }
    }

    @Before fun setUp() {
        shell("pm grant ${context.packageName} ${Manifest.permission.RECORD_AUDIO}")
        if (Build.VERSION.SDK_INT >= 33) shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        if (isTv) overlay(true)
        savedSettings = AppSettings.read(context).toString()
        // From the defaults, whatever the device had.
        AppSettings.write(context, JSONObject(savedSettings).apply { for (key in listOf("wake_word", "wake_sensitivity", "call_full_duplex")) remove(key) })
        disclosureSeen(true)
        Hardware.micOverride = true
        CallSession.permissionCheck = { true }
        GadgetService.notificationCheck = { _, _ -> true }
        ChatClient.sender = Sender(); onMain { ChatModel.reset() }
        WakeWord.engine = wake
        WakeWord.audioFactory = { app -> CallAudio(app, WavCapture(silence())).also { captures += it } }
        CallSession.engine = WakeCalls()
    }

    /** The call engine while only Hey Muse calls: it is asked to hang up, and never to run a second call. */
    private inner class WakeCalls : CallEngine {
        override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject = throw AssertionError("a wake call has no engine run of its own")
        override fun runVideo(audio: CallAudio, video: CallVideo, listener: CallListener, optionsJson: String): JSONObject = run(audio, listener, optionsJson)
        override fun hangUp() = wake.hangUp()
    }

    @After fun tearDown() {
        wake.late?.countDown(); wake.building?.countDown(); wake.ending?.countDown()
        shell("input keyevent KEYCODE_WAKEUP")
        onMain {
            WakeWord.setEnabled(context, false)
            WakeWord.resume(WakeWord.VOICE_NOTE); WakeWord.resume(WakeWord.DICTATION); WakeWord.resume(WakeWord.SPEECH); WakeWord.resume(WakeWord.MEDIA)
            WakeWord.resume(WakeWord.SPEECH_SCREEN)
            CallSession.hangUp()
            GadgetService.stop(context)
        }
        eventually(10000) { GadgetService.foregroundTypeForTest() < 0 }
        eventually { wake.going.get() == 0 }
        assertTrue("listening was released", WakeWord.awaitReleased(3000))
        assertTrue("never two listening runs at once", wake.mostGoing <= 1)
        assertFalse("status() is never asked on the main thread", wake.statusOnMain)
        eventually(what = "the call is over") { !CallSession.isActive() }
        // A screen that a wake opened may still be up, or on its way.
        eventually(10000, "no call screen is left") { onMain { (inFront() as? CallActivity)?.finish(); inFront() !is CallActivity } }
        CallSession.screenWaitMs = savedWait; CallSession.releaseMs = savedRelease
        CallActivity.closeMs = savedClose; CallActivity.errorCloseMs = savedErrorClose; CallActivity.openScreen = savedOpen
        NativeMedia.speechEngine = savedSpeech
        mediaFiles.forEach { it.delete() }
        pushState?.let { service().put("_update", it) }
        captures.forEach { it.close() }; extra.forEach { it.close() }
        WakeWord.engine = savedEngine; WakeWord.audioFactory = savedFactory
        WakeWord.retryDelayMs = savedRetry; WakeWord.steadyMs = savedSteady; WakeWord.watchMs = savedWatch
        CallSession.permissionCheck = savedCheck; CallSession.engine = savedCallEngine; CallSession.audioFactory = savedCallAudio
        CallSession.videoCheck = savedVideoCheck
        GadgetService.notificationCheck = savedNotifications; GadgetService.startForegroundTyped = savedTyped
        SettingsActivity.requestMic = savedRequest
        ChatPage.recorderFactory = savedRecorder; ChatClient.sender = savedSender; onMain { ChatModel.reset() }
        Hardware.micOverride = null
        notifications.cancelAll()
        AppSettings.write(context, JSONObject(savedSettings))
        if (isTv) overlay(true)
    }

    private class Sender : ChatSender {
        val wavs = CopyOnWriteArrayList<ByteArray>()
        override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int) = JSONObject().put("ok", true)
        override fun sendVoice(wav: ByteArray, waitS: Int): JSONObject { wavs += wav; return JSONObject().put("ok", true).put("reply", "heard") }
        override fun upload(name: String, bytes: ByteArray, mime: String) = JSONObject().put("ok", true)
        override fun history(limit: Int) = JSONObject().put("ok", true).put("messages", JSONArray())
    }

    private fun silence(): File = File(context.cacheDir, "wake-silence.wav").also { if (!it.exists()) it.writeBytes(Wav.encode(ByteArray(4800), 24000)) }

    /** The stored switch, as an earlier session left it: nothing starts. */
    private fun writeSwitch(on: Boolean) = AppSettings.write(context, AppSettings.read(context).put("wake_word", on))

    private fun disclosureSeen(seen: Boolean) = context.getSharedPreferences(CallActivity.PREFS, Context.MODE_PRIVATE).edit()
        .putBoolean(SettingsActivity.DISCLOSURE_KEY, seen).commit()

    private fun eventually(millis: Long = 5000, what: String = "condition", check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + millis
        while (!check()) {
            if (SystemClock.elapsedRealtime() > end) throw AssertionError("$what not met in $millis ms")
            Thread.sleep(20)
        }
    }

    private fun stays(millis: Long, what: String, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + millis
        while (SystemClock.elapsedRealtime() < end) { assertTrue(what, check()); Thread.sleep(20) }
    }

    private fun <T> onMain(block: () -> T): T {
        var out: Any? = null
        instrumentation.runOnMainSync { out = block() }
        @Suppress("UNCHECKED_CAST") return out as T
    }

    private fun view(activity: Activity, tag: String): View? = onMain { activity.window.decorView.findViewWithTag<View>(tag) }
    private fun shown(activity: Activity, tag: String): Boolean = onMain {
        var v: View? = activity.window.decorView.findViewWithTag(tag)
        // The section starts folded; what counts is whether the entry itself is there.
        v != null && v.visibility == View.VISIBLE
    }
    private fun text(activity: Activity, tag: String): String =
        onMain { (activity.window.decorView.findViewWithTag<View>(tag) as? TextView)?.text?.toString().orEmpty() }
    private fun click(activity: Activity, tag: String) =
        instrumentation.runOnMainSync { activity.window.decorView.findViewWithTag<View>(tag).performClick() }
    private fun checked(activity: Activity, tag: String = "wake_word"): Boolean =
        onMain { activity.window.decorView.findViewWithTag<CompoundButton>(tag).isChecked }

    private fun <A : Activity> withActivity(cls: Class<A>, intent: Intent = Intent(context, cls), body: (ActivityScenario<A>, () -> A) -> Unit) {
        ActivityScenario.launch<A>(intent).use { scenario ->
            body(scenario) { var a: A? = null; scenario.onActivity { a = it }; a!! }
        }
    }

    /** A real key press, to the window in front. */
    /** Pressed twice: in touch mode Android takes the first press of an arrow key for itself, and only its release reaches the screen. */
    private fun key(activity: Activity) {
        eventually(what = "window focus") { onMain { activity.hasWindowFocus() } }
        repeat(2) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN) }
    }

    /** A real touch, in the middle of [view]; [held] runs between the press and the release. */
    private fun touch(activity: Activity, view: View, held: () -> Unit = {}) {
        eventually(what = "window focus") { onMain { activity.hasWindowFocus() } }
        val at = IntArray(2)
        onMain { view.getLocationOnScreen(at) }
        val start = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, at[0] + view.width / 2f, at[1] + view.height / 2f, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            instrumentation.sendPointerSync(event)
            event.recycle()
            if (action == MotionEvent.ACTION_DOWN) held()
        }
    }

    private fun inFront(): Activity? = GadgetApplication.visibleActivity.get()
    private fun closeFront() = onMain { inFront()?.finish() }

    private fun chat() = Intent(context, ControlActivity::class.java).putExtra("page", 5)

    private fun service(): PyObject = Python.getInstance().getModule("androidtv.service")

    /** The runtime reports its connection every second; the tests report it instead, through the same call as the runtime. */
    private fun holdConnectionReports() {
        if (pushState != null) return
        Startup.ensurePython(context)
        pushState = service().get("_update")
        val builtins = Python.getInstance().builtins
        service().put("_update", builtins.callAttr("eval", "lambda *a, **k: None", builtins.callAttr("dict")))
    }

    private fun connection(state: String) = onMain { GadgetService.connectionChanged(state) }

    private fun startService() {
        holdConnectionReports()
        onMain { GadgetService.start(context) }
        eventually(15000, "service running") { GadgetService.foregroundTypeForTest() >= 0 }
        connection("connected")
    }

    /** The app open on [intent]'s page, the service connected, and Hey Muse listening. */
    private fun whileListening(intent: Intent = Intent(context, ControlActivity::class.java), body: (ActivityScenario<ControlActivity>, () -> ControlActivity) -> Unit) {
        startService()
        withActivity(ControlActivity::class.java, intent) { scenario, current ->
            onMain { WakeWord.setEnabled(context, true) }
            eventually(15000, "listening") { WakeWord.isListening() }
            body(scenario, current)
        }
    }

    private fun title(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
    private fun body(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    private fun notification(title: String): Notification? = notifications.activeNotifications.map { it.notification }.firstOrNull { title(it) == title }
    private fun resumeNotice() = notification("Tap to resume Hey Muse")
    private fun callNotification(): Notification? = notifications.activeNotifications.map { it.notification }.firstOrNull { body(it) == IN_CALL }
    private fun hasMicType() = Build.VERSION.SDK_INT < 30 || GadgetService.foregroundTypeForTest() and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
    private fun noMicType() = Build.VERSION.SDK_INT < 30 || GadgetService.foregroundTypeForTest() and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE == 0

    // ---- Whether the engine works here ----

    /** Says what [answer] says once [gate] is open, and counts how often it is asked. */
    private inner class Asked(val gate: CountDownLatch = CountDownLatch(0), val answer: () -> JSONObject) : WakeEngine by wake {
        val times = AtomicInteger()
        override fun status(): JSONObject { times.incrementAndGet(); gate.await(20, TimeUnit.SECONDS); return answer() }
    }

    @Test fun theEngineIsAskedOnceHoweverManyWantToKnow() {
        val engine = Asked(CountDownLatch(1)) { throw IllegalStateException("secret") }
        WakeWord.engine = engine
        val told = AtomicInteger()
        val answers = CopyOnWriteArrayList<String>()
        val callers = List(4) { Thread { answers += WakeWord.checkStatus().toString() }.apply { start() } }
        assertFalse("not known yet", onMain { WakeWord.loadStatus { if (Looper.myLooper() == Looper.getMainLooper()) told.incrementAndGet() } })
        eventually { engine.times.get() > 0 }
        stays(300, "not known yet") { !onMain { WakeWord.available(context) } && told.get() == 0 && answers.isEmpty() }
        engine.gate.countDown()
        callers.forEach { it.join(5000) }
        assertEquals("the class name only", List(4) { failure("IllegalStateException").toString() }, answers.toList())
        eventually { told.get() == 1 }
        assertTrue("known", onMain { WakeWord.loadStatus() })
        assertFalse(onMain { WakeWord.available(context) })
        assertEquals("not available on this device (IllegalStateException)", onMain { WakeWord.canEnable(context) })
        assertEquals("asked once", 1, engine.times.get())
    }

    @Test fun anotherEngineIsAskedAnew() {
        val old = Asked(CountDownLatch(1)) { failure("LateError") }
        WakeWord.engine = old
        val late = CopyOnWriteArrayList<String>()
        val caller = Thread { late += WakeWord.checkStatus().optString("error") }.apply { start() }
        eventually { old.times.get() == 1 }
        val new = Asked { JSONObject().put("ok", true).put("error", "") }
        WakeWord.engine = new
        assertFalse("not known yet", onMain { WakeWord.available(context) })
        assertTrue("it does not wait for the old one", WakeWord.checkStatus().getBoolean("ok"))
        old.gate.countDown()
        caller.join(5000)
        assertEquals("who asked the old one hears what it says", listOf("LateError"), late.toList())
        stays(300, "its late answer is not the new one's") { onMain { WakeWord.available(context) } && WakeWord.checkStatus().getBoolean("ok") }
        assertEquals(1, new.times.get())
        WakeWord.engine = old
        assertFalse("forgotten", onMain { WakeWord.available(context) })
        assertEquals("LateError", WakeWord.checkStatus().getString("error")); assertEquals(2, old.times.get())
    }

    // ---- The switch in Settings ----

    @Test fun switchIsHiddenWithoutAMicrophone() {
        Hardware.micOverride = false
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_line") }
            assertEquals(NEEDS_MIC, text(current(), "wake_line"))
            assertFalse(shown(current(), "wake_word")); assertFalse(shown(current(), "wake_sensitivity"))
            assertFalse(onMain { WakeWord.available(context) })
            assertEquals(NEEDS_MIC, onMain { WakeWord.canEnable(context) })
            // A headset plugged in while the screen is open brings the switch.
            Hardware.micOverride = true
            val screen = current()
            instrumentation.runOnMainSync { screen.deviceCallback.onAudioDevicesAdded(emptyArray()) }
            eventually { shown(current(), "wake_word") }
            assertEquals("Listen for Hey Muse", text(current(), "wake_word"))
            assertFalse(shown(current(), "wake_line"))
            assertTrue(onMain { WakeWord.available(context) })
        }
    }

    @Test fun unavailableWakeWordHidesTheSwitch() {
        wake.statusResult = failure("WakeWordUnavailableError")
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { view(current(), "open_licenses") != null }
            stays(1000, "no Hey Muse entry") { !shown(current(), "wake_section") && !shown(current(), "wake_word") }
            assertFalse(onMain { WakeWord.available(context) })
        }
        fun row(): JSONObject = Doctor.androidChecks(context).let { all -> (0 until all.length()).map { all.getJSONObject(it) }.first { it.getString("name") == "Hey Muse" } }
        assertEquals("not available on this device (WakeWordUnavailableError)", row().getString("detail"))
        assertEquals("warn", row().getString("status"))
        WakeWord.engine = FakeWake()
        assertEquals("available", row().getString("detail"))
        assertEquals("ok", row().getString("status"))
        Hardware.micOverride = false
        assertEquals("not available on this device (no microphone)", row().getString("detail"))
    }

    @Test fun aSwitchThatIsOnCanBeTurnedOffWhenTheEngineIsGone() {
        writeSwitch(true)
        wake.statusResult = failure("WakeWordUnavailableError")
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_section") }
            assertTrue(shown(current(), "wake_word") && checked(current()))
            assertTrue(shown(current(), "wake_line"))
            assertEquals("not available on this device (WakeWordUnavailableError)", text(current(), "wake_line"))
            assertFalse("nothing to set", shown(current(), "wake_sensitivity"))
            click(current(), "wake_word")
            eventually { !WakeWord.enabled(context) }
            eventually(what = "with the switch off it is hidden") { !shown(current(), "wake_section") && !shown(current(), "wake_word") }
        }
    }

    /** Muse asks for the same rows; the library must not load on the main thread then either (checked in tearDown). */
    @Test fun diagnosticsForMuseListHeyMuse() {
        val bridge = onMain { DeviceBridge(context) }
        try {
            val result = JSONObject(bridge.invoke("doctor.android", "{}"))
            assertTrue(result.toString(), result.getBoolean("ok"))
            val checks = result.getJSONObject("payload").getJSONArray("checks")
            assertTrue((0 until checks.length()).any { checks.getJSONObject(it).getString("name") == "Hey Muse" && checks.getJSONObject(it).getString("detail") == "available" })
        } finally { onMain { bridge.close() } }
    }

    private fun dialog(activity: SettingsActivity): AlertDialog { eventually(5000, "dialog") { activity.wakeDialog?.isShowing == true }; return activity.wakeDialog!! }
    private fun press(dialog: AlertDialog, button: Int) = instrumentation.runOnMainSync { dialog.getButton(button).performClick() }

    @Test fun turningOnShowsTheDisclosureFirst() {
        disclosureSeen(false)
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_word") }
            assertFalse("off by default", checked(current()))
            click(current(), "wake_word")
            val first = dialog(current())
            assertEquals(DISCLOSURE, onMain { first.findViewById<TextView>(android.R.id.message).text.toString() })
            assertEquals("Turn on", onMain { first.getButton(AlertDialog.BUTTON_POSITIVE).text.toString() })
            assertEquals("Cancel", onMain { first.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString() })
            assertFalse("not on while the text is up", WakeWord.enabled(context))
            press(first, AlertDialog.BUTTON_NEGATIVE)
            eventually { !checked(current()) }
            assertFalse("Cancel changes nothing", WakeWord.enabled(context))
            click(current(), "wake_word")
            press(dialog(current()), AlertDialog.BUTTON_POSITIVE)
            eventually { WakeWord.enabled(context) && checked(current()) }
            // Off and on again: the text has been read.
            click(current(), "wake_word")
            eventually { !WakeWord.enabled(context) && !checked(current()) }
            click(current(), "wake_word")
            eventually { WakeWord.enabled(context) && checked(current()) }
        }
    }

    /** On a TV with the largest text the notice is higher than the screen. Nobody can agree to what they cannot reach. */
    @Test fun theNoticeCanBeReadToItsEndWithARemote() {
        assumeTrue("needs a remote", isTv)
        assumeTrue("changes the text size, so it runs on emulators only", Build.HARDWARE in setOf("ranchu", "goldfish"))
        disclosureSeen(false)
        val usual = android.provider.Settings.System.getFloat(context.contentResolver, android.provider.Settings.System.FONT_SCALE, 1f)
        fun textSize(scale: Float) {
            shell("settings put system font_scale $scale")
            eventually(15000, "text size $scale") { context.resources.configuration.fontScale == scale }
        }
        try {
            textSize(2f)
            instrumentation.setInTouchMode(false)
            withActivity(SettingsActivity::class.java) { _, current ->
                eventually { shown(current(), "wake_word") }
                click(current(), "wake_word")
                val notice = dialog(current())
                eventually(what = "window focus") { onMain { notice.window!!.decorView.hasWindowFocus() } }
                val message = onMain { notice.findViewById<TextView>(android.R.id.message) }
                fun seen(): Rect = onMain { Rect().also { message.getLocalVisibleRect(it) } }
                assertTrue("it does not fit on the screen", seen().bottom < message.height)
                assertEquals("it begins at the top", 0, seen().top)
                fun button() = onMain { notice.window!!.currentFocus?.let { it === notice.getButton(AlertDialog.BUTTON_POSITIVE) || it === notice.getButton(AlertDialog.BUTTON_NEGATIVE) } ?: false }
                for (n in 1..40) { if (seen().bottom >= message.height) break; instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN); Thread.sleep(100) }
                assertTrue("down goes to its end", seen().bottom >= message.height)
                for (n in 1..5) { if (button()) break; instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN); Thread.sleep(100) }
                assertTrue("and then to a button", button())
                for (n in 1..40) { if (seen().top == 0) break; instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP); Thread.sleep(100) }
                assertEquals("up goes back", 0, seen().top)
                for (n in 1..40) { if (button()) break; instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN); Thread.sleep(100) }
                for (key in listOf(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN)) {
                    if (!onMain { notice.getButton(AlertDialog.BUTTON_POSITIVE).isFocused }) instrumentation.sendKeyDownUpSync(key)
                }
                assertTrue("Turn on has the focus", onMain { notice.getButton(AlertDialog.BUTTON_POSITIVE).isFocused })
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                eventually { WakeWord.enabled(context) && checked(current()) }
            }
        } finally { textSize(usual) }
    }

    @Test fun turningOnWithoutThePermissionAsksForIt() {
        disclosureSeen(false)
        var granted = false
        val asked = AtomicInteger()
        CallSession.permissionCheck = { granted }
        SettingsActivity.requestMic = { a ->
            asked.incrementAndGet(); granted = true
            a.onRequestPermissionsResult(SettingsActivity.REQUEST_MIC, arrayOf(Manifest.permission.RECORD_AUDIO), intArrayOf(PackageManager.PERMISSION_GRANTED))
        }
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_word") }
            click(current(), "wake_word")
            val dialog = dialog(current())
            assertEquals("the text comes before the permission", 0, asked.get())
            press(dialog, AlertDialog.BUTTON_POSITIVE)
            eventually { asked.get() == 1 && WakeWord.enabled(context) && checked(current()) }
        }
    }

    /** The system's dialog covers the screen, so its answer arrives while the screen is not in front yet. */
    @Test fun permissionGivenWhileTheScreenIsCoveredStartsAStoppedService() {
        holdConnectionReports()
        CallSession.permissionCheck = { false }
        SettingsActivity.requestMic = { }
        withActivity(SettingsActivity::class.java) { scenario, current ->
            eventually { shown(current(), "wake_word") }
            val screen = current()
            click(screen, "wake_word")
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)   // covered by a screen of another process, as by the dialog
            assertNull(inFront())
            CallSession.permissionCheck = { true }
            onMain { screen.onRequestPermissionsResult(SettingsActivity.REQUEST_MIC, arrayOf(Manifest.permission.RECORD_AUDIO), intArrayOf(PackageManager.PERMISSION_GRANTED)) }
            assertTrue("the service is stopped", GadgetService.foregroundTypeForTest() < 0)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            assertSame(screen, inFront())
            eventually(15000, "armed, with the service") { WakeWord.isArmed() && GadgetService.foregroundTypeForTest() >= 0 }
            assertTrue(WakeWord.enabled(context) && checked(screen))
            connection("connected")
            eventually { WakeWord.isListening() }
        }
    }

    @Test fun refusedPermissionLeavesTheSwitchOff() {
        CallSession.permissionCheck = { false }
        SettingsActivity.requestMic = { a ->
            a.onRequestPermissionsResult(SettingsActivity.REQUEST_MIC, arrayOf(Manifest.permission.RECORD_AUDIO), intArrayOf(PackageManager.PERMISSION_DENIED))
        }
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_word") }
            click(current(), "wake_word")
            eventually { text(current(), "wake_line") == NEEDS_PERMISSION }
            assertFalse(checked(current()))
            assertFalse(WakeWord.enabled(context))
            // Granted in the system's settings meanwhile, and taken away again with the switch on.
            val screen = current()
            fun refresh() = instrumentation.runOnMainSync { screen.deviceCallback.onAudioDevicesAdded(emptyArray()) }
            CallSession.permissionCheck = { true }; refresh()
            assertFalse(shown(current(), "wake_line"))
            writeSwitch(true); CallSession.permissionCheck = { false }; refresh()
            assertTrue(shown(current(), "wake_line") && text(current(), "wake_line") == NEEDS_PERMISSION)
        }
    }

    @Test fun tvNeedsOverlayToTurnOn() {
        assumeTrue("only a TV needs the overlay", isTv)
        disclosureSeen(false)
        overlay(false)
        withActivity(SettingsActivity::class.java) { scenario, current ->
            eventually { shown(current(), "wake_word") }
            assertEquals(NEEDS_OVERLAY, text(current(), "wake_line"))
            assertTrue(shown(current(), "wake_overlay")); assertFalse(shown(current(), "wake_notifications"))
            assertEquals("Grant overlay", text(current(), "wake_overlay"))
            click(current(), "wake_word")
            Thread.sleep(300)
            assertNull("the reason comes before anything else", current().wakeDialog)
            assertFalse(checked(current())); assertFalse(WakeWord.enabled(context))
            overlay(true)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)   // back from the system's page
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            eventually { !shown(current(), "wake_line") && !shown(current(), "wake_overlay") }
            click(current(), "wake_word")
            press(dialog(current()), AlertDialog.BUTTON_POSITIVE)
            eventually { WakeWord.enabled(context) }
        }
    }

    @Test fun phoneNeedsAVisibleNotificationToTurnOn() {
        assumeFalse("a TV shows a sign instead", isTv)
        GadgetService.notificationCheck = { _, _ -> false }
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_word") }
            assertEquals(NEEDS_NOTIFICATIONS, text(current(), "wake_line"))
            assertFalse(shown(current(), "wake_overlay"))
            click(current(), "wake_word")
            Thread.sleep(300)
            assertFalse(checked(current())); assertFalse(WakeWord.enabled(context))
        }
    }

    /** The system's own page for this app's notifications, or before Android 8 the one with everything about the app. */
    @Test fun theNotificationLineHasAButtonToTheSettings() {
        assumeFalse("a TV shows a sign instead", isTv)
        GadgetService.notificationCheck = { _, _ -> false }
        val page = if (Build.VERSION.SDK_INT >= 26) IntentFilter("android.settings.APP_NOTIFICATION_SETTINGS")
            else IntentFilter("android.settings.APPLICATION_DETAILS_SETTINGS").apply { addDataScheme("package") }
        val asked = Instrumentation.ActivityMonitor(page, null, false)
        instrumentation.addMonitor(asked)
        try {
            withActivity(SettingsActivity::class.java) { _, current ->
                eventually { shown(current(), "wake_notifications") && text(current(), "wake_line") == NEEDS_NOTIFICATIONS }
                assertEquals("Notification settings", text(current(), "wake_notifications"))
                val screen = current()
                click(screen, "wake_notifications")
                eventually(10000, "this app's page is in front") {
                    inFront() == null && instrumentation.uiAutomation.rootInActiveWindow.let {
                        it != null && it.packageName != context.packageName && it.findAccessibilityNodeInfosByText("Muse Gadget Everywhere").isNotEmpty()
                    }
                }
                assertTrue("it asked for that page", asked.hits > 0)
                GadgetService.notificationCheck = { _, _ -> true }
                shell("input keyevent KEYCODE_BACK")
                eventually(10000, "back on the screen") { inFront() === screen }
                eventually { !shown(screen, "wake_line") && !shown(screen, "wake_notifications") }
            }
        } finally { instrumentation.removeMonitor(asked) }
    }

    /** Hey Muse is on, and nothing else is missing: without the service it does not listen, and the page says so. */
    @Test fun settingsSayThatHeyMuseWaitsForTheService() {
        holdConnectionReports()
        writeSwitch(true)
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_line") && text(current(), "wake_line") == NEEDS_SERVICE }
            val screen = current()
            fun refresh() = instrumentation.runOnMainSync { screen.deviceCallback.onAudioDevicesAdded(emptyArray()) }
            CallSession.permissionCheck = { false }; refresh()
            assertEquals("what is missing comes first", NEEDS_PERMISSION, text(screen, "wake_line"))
            CallSession.permissionCheck = { true }; Hardware.micOverride = false; refresh()
            assertEquals(NEEDS_MIC, text(screen, "wake_line"))
            Hardware.micOverride = true; refresh()
            assertEquals(NEEDS_SERVICE, text(screen, "wake_line"))

            // It hears of the service while it stays in front, with nobody touching it.
            onMain { GadgetService.start(context) }
            eventually(15000, "the line goes") { GadgetService.foregroundTypeForTest() >= 0 && !shown(screen, "wake_line") }
            assertFalse("nobody is there", WakeWord.isArmed())
            onMain { GadgetService.stop(context) }
            eventually(10000, "the line comes back") { shown(screen, "wake_line") && text(screen, "wake_line") == NEEDS_SERVICE }

            // The switch starts the service, which takes a moment: no reason to send the user to Home.
            writeSwitch(false); refresh()
            assertFalse("nothing to say while it is off", shown(screen, "wake_line"))
            val flashed = onMain { screen.window.decorView.let { it.findViewWithTag<View>("wake_word").performClick(); it.findViewWithTag<View>("wake_line").visibility == View.VISIBLE } }
            assertFalse("not while the service starts", flashed)
            eventually(15000, "armed, with the service") { WakeWord.isArmed() && GadgetService.foregroundTypeForTest() >= 0 }
            assertFalse(shown(screen, "wake_line"))
        }
    }

    @Test fun settingsSayWhatTheCameraAndTheMicrophoneNeed() {
        withActivity(SettingsActivity::class.java) { _, current ->
            val all = onMain { texts(current().window.decorView) }
            assertTrue("Keep these off until you need them. Camera and microphone need Android permission, and the camera works only on a visible screen." in all)
        }
    }

    /** What the toast says that [act] brings up. Newer systems add the app's name, and throw away a fourth toast within 20 seconds. */
    private fun toast(act: () -> Unit): String = instrumentation.uiAutomation.executeAndWaitForEvent(act, {
        it.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && it.packageName == context.packageName &&
            it.className?.startsWith("android.widget.Toast") == true
    }, 10000).text.first().toString()

    private fun save(screen: Activity): String = toast { instrumentation.runOnMainSync { findButton(screen.window.decorView, "Save settings")!!.performClick() } }

    /** Turning the switch on and then pressing Save is what people do, and the first time nothing was ever stored before. */
    @Test fun saveWithoutAChangeLeavesHeyMuseListening() {
        AppSettings.write(context, JSONObject())
        startService()
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_word") }
            click(current(), "wake_word")
            eventually { WakeWord.isListening() }
            val screen = current()
            assertEquals("Saved.", save(screen))
            eventually { screen.isFinishing }
            stays(1000, "it goes on listening") { WakeWord.isListening() && wake.runs.get() == 1 && GadgetService.foregroundTypeForTest() >= 0 }
        }
    }

    @Test fun saveWithAChangeStopsTheService() {
        AppSettings.write(context, JSONObject())
        startService()
        withActivity(SettingsActivity::class.java) { _, current ->
            val screen = current()
            onMain { screen.window.decorView.findViewWithTag<CompoundButton>("call_full_duplex").isChecked = true }
            assertEquals("Saved. Start the service again to apply settings.", save(screen))
            eventually(10000, "the service stops") { screen.isFinishing && GadgetService.foregroundTypeForTest() < 0 }
        }
    }

    @Test fun settingsAreTheSameOnlyIfTheyMeanTheSame() {
        fun same(a: String, b: String) = AppSettings.same(JSONObject(a), JSONObject(b)).also { assertEquals("both ways", it, AppSettings.same(JSONObject(b), JSONObject(a))) }
        assertTrue("off is as good as not there", same("""{"wake_word":true,"developer":false,"ha_url":""}""", """{"wake_word":true}"""))
        assertTrue(same("{}", "{}"))
        assertFalse("on", same("""{"developer":true}""", "{}"))
        assertFalse("another address", same("""{"ha_url":"https://a.example"}""", """{"ha_url":"https://b.example"}"""))
        assertFalse("an address taken out", same("""{"ha_url":"https://a.example"}""", "{}"))
        assertFalse("a new key", same("""{"automation_api":true,"automation_key":"a"}""", """{"automation_api":true,"automation_key":"b"}"""))
        assertFalse("something this screen does not know, which Save drops", same("{}", """{"older":"1"}"""))
    }

    @Test fun saveKeepsTheWakeSettings() {
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_word") }
            // Changed after the form was filled in, and not through it: Save must write what is stored now.
            click(current(), "wake_word")
            click(current(), "wake_sensitivity_high")
            eventually { WakeWord.enabled(context) }
            val screen = current()
            instrumentation.runOnMainSync { findButton(screen.window.decorView, "Save settings")!!.performClick() }
            eventually { screen.isFinishing }
        }
        val stored = AppSettings.read(context)
        assertTrue(stored.toString(), stored.getBoolean("wake_word"))
        assertEquals("high", stored.getString("wake_sensitivity"))
        assertTrue("the form itself was saved", stored.has("call_full_duplex"))
    }

    private fun findButton(view: View, label: String): View? {
        if (view is android.widget.Button && view.text.toString() == label) return view
        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) findButton(view.getChildAt(i), label)?.let { return it }
        return null
    }

    @Test fun sensitivityAppliesAtOnce() {
        AppSettings.write(context, AppSettings.read(context).put("call_full_duplex", true))
        startService()
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_word") }
            assertTrue("Default is the default", checked(current(), "wake_sensitivity_default"))
            click(current(), "wake_word")
            eventually { WakeWord.isListening() }
            assertEquals("default", wake.options!!.getString("sensitivity"))
            assertTrue("a wake call follows the call setting", wake.options!!.getBoolean("full_duplex"))
            click(current(), "wake_sensitivity_low")
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
            assertEquals("low", wake.options!!.getString("sensitivity"))
            assertEquals("low", AppSettings.read(context).getString("wake_sensitivity"))
            assertTrue(checked(current(), "wake_sensitivity_low")); assertFalse(checked(current(), "wake_sensitivity_default"))
        }
    }

    // ---- Service type and notification ----

    @Test fun listeningAddsTheMicrophoneServiceTypeAndNotification() {
        whileListening { _, _ ->
            eventually { notification(LISTENING) != null && hasMicType() }
            assertEquals(listOf("Stop listening"), notification(LISTENING)!!.actions.map { it.title.toString() })
            assertNull("the notice is for when it does not listen", resumeNotice())
        }
    }

    /** The engine takes a while to load: the microphone is open all that time, so the sign is there before it opens. */
    @Test fun theSignComesBeforeTheMicrophone() {
        wake.building = CountDownLatch(1)
        val atOpening = CopyOnWriteArrayList<String>()
        WakeWord.audioFactory = { app ->
            CallAudio(app, object : CaptureSource {
                private val inner = WavCapture(silence())
                override val sampleRate = 24000
                override fun start(): Boolean { atOpening += "${WakeWord.sign()} badge=${WakeBadge.view != null}"; return inner.start() }
                override fun read(into: ShortArray) = inner.read(into)
                override fun stop() = inner.stop()
            }).also { captures += it }
        }
        startService()
        withActivity(ControlActivity::class.java) { _, _ ->
            onMain { WakeWord.setEnabled(context, true) }
            eventually(15000, "the microphone is open") { wake.runs.get() == 1 && captures.single().isActive() }
            assertEquals(listOf("LISTENING badge=$isTv"), atOpening)
            assertEquals(WakeWord.Sign.LISTENING, WakeWord.sign())
            eventually(2000, "the notification says so") { notification(LISTENING) != null && notification(PAUSED) == null }
            if (isTv) assertNotNull(badge())
            assertFalse("it does not hear yet", WakeWord.isListening())
            wake.building!!.countDown()
            eventually { WakeWord.isListening() }
            // The same at every start, not only the first.
            wake.building = CountDownLatch(1)
            connection("reconnecting"); eventually { WakeWord.sign() == WakeWord.Sign.PAUSED }
            connection("connected"); eventually { wake.runs.get() == 2 }
            assertEquals(WakeWord.Sign.LISTENING, WakeWord.sign()); assertEquals("LISTENING badge=$isTv", atOpening.last())
        }
    }

    @Test fun theSignGoesWhenTheMicrophoneCannotOpen() {
        WakeWord.retryDelayMs = 60_000
        WakeWord.audioFactory = { app -> CallAudio(app, object : CaptureSource {
            override val sampleRate = 24000
            override fun start() = false
            override fun read(into: ShortArray) = -1
            override fun stop() {}
        }).also { captures += it } }
        startService()
        withActivity(ControlActivity::class.java) { _, _ ->
            onMain { WakeWord.setEnabled(context, true) }
            eventually(15000) { captures.size == 1 && WakeWord.isArmed() && WakeWord.sign() == WakeWord.Sign.PAUSED }
            eventually { notification(PAUSED) != null && badge() == null }
            assertEquals(0, wake.runs.get())
        }
    }

    @Test fun turningOffReleasesTheMicrophoneWithinOneSecond() {
        whileListening { _, _ ->
            eventually { notification(LISTENING) != null && hasMicType() }
            val audio = captures.single()
            assertTrue(audio.isActive())
            onMain { WakeWord.setEnabled(context, false) }
            eventually(1000, "released") { !audio.isActive() && noMicType() && notification(LISTENING) == null }
            assertEquals("closed", audio.stopReason)
            assertNull(notification(PAUSED)); assertNull(resumeNotice())
            assertTrue("the service goes on", GadgetService.foregroundTypeForTest() >= 0)
            assertFalse(WakeWord.isListening()); assertFalse(WakeWord.enabled(context))
        }
    }

    @Test fun stoppingTheServiceStopsListening() {
        whileListening { _, _ ->
            val audio = captures.single()
            onMain { GadgetService.stop(context) }
            eventually(3000) { !audio.isActive() && !WakeWord.isListening() && GadgetService.foregroundTypeForTest() < 0 }
            assertFalse(WakeWord.isArmed())
            assertTrue("the switch stays", WakeWord.enabled(context))
            stays(500, "a stop the user chose posts nothing and starts nothing") { resumeNotice() == null && GadgetService.foregroundTypeForTest() < 0 }
            // Started again with the app open: it listens again.
            startService()
            eventually { WakeWord.isListening() }
            assertEquals(2, captures.size)
        }
    }

    @Test fun phoneStopActionStopsListening() {
        assumeFalse("a TV shows no notifications", isTv)
        whileListening { _, _ ->
            eventually { notification(LISTENING) != null }
            val audio = captures.single()
            notification(LISTENING)!!.actions.single().actionIntent.send()
            eventually(3000) { !audio.isActive() && !WakeWord.isListening() && notification(LISTENING) == null && noMicType() }
            assertTrue("the service goes on", GadgetService.foregroundTypeForTest() >= 0)
        }
    }

    @Test fun stopActionTurnsTheSwitchOff() {
        whileListening { _, _ ->
            eventually { notification(LISTENING) != null }
            notification(LISTENING)!!.actions.single().actionIntent.send()
            eventually(3000) { !WakeWord.enabled(context) && !WakeWord.isArmed() }
            assertNull(resumeNotice())
        }
    }

    @Test fun swipingTheNotificationTurnsTheSwitchOff() {
        whileListening { _, current ->
            eventually { notification(LISTENING) != null }
            val audio = captures.single()
            val dismissed = notification(LISTENING)!!.deleteIntent
            assertNotNull("Android 14 lets the user swipe it away", dismissed)
            dismissed.send()
            eventually(3000) { !audio.isActive() && !WakeWord.isArmed() && !WakeWord.enabled(context) && noMicType() }
            assertNull("the user chose it: no notice", resumeNotice())
            key(current())
            stays(300, "as after Stop listening") { !WakeWord.isArmed() }
        }
    }

    @Test fun hidingTheNotificationStopsListening() {
        assumeFalse("a TV shows a sign instead", isTv)
        WakeWord.watchMs = 100
        whileListening { _, _ ->
            GadgetService.notificationCheck = { _, _ -> false }
            eventually(3000) { !captures.single().isActive() && !WakeWord.isArmed() }
            assertTrue(WakeWord.enabled(context))
        }
    }

    @Test fun aRefusedMicrophoneTypeStopsListening() {
        assumeTrue("the type exists from Android 11 on", Build.VERSION.SDK_INT >= 30)
        startService()
        GadgetService.startForegroundTyped = { service, id, note, type ->
            if (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0) throw SecurityException("refused") else savedTyped(service, id, note, type)
        }
        withActivity(ControlActivity::class.java) { _, _ ->
            onMain { WakeWord.setEnabled(context, true) }
            if (isTv) stays(1000, "a TV has no notice") { resumeNotice() == null }
            else eventually { resumeNotice() != null }
            eventually { !WakeWord.isArmed() && captures.none { it.isActive() } }
            assertTrue(WakeWord.enabled(context))
            assertTrue("the service goes on", GadgetService.foregroundTypeForTest() >= 0)
        }
    }

    private class FakeCall : CallEngine {
        val release = CountDownLatch(1)
        val runs = AtomicInteger()
        override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
            runs.incrementAndGet(); release.await(20, TimeUnit.SECONDS)
            return JSONObject().put("ok", true).put("reason", "hung_up")
        }
        @Volatile var video: CallVideo? = null
        override fun runVideo(audio: CallAudio, video: CallVideo, listener: CallListener, optionsJson: String): JSONObject {
            this.video = video
            return run(audio, listener, optionsJson)
        }
        override fun hangUp(): Boolean { release.countDown(); return true }
    }

    @Test fun manualCallEndingWhileArmedKeepsTheMicrophoneType() {
        val call = FakeCall()
        CallSession.engine = call
        CallSession.audioFactory = { CallAudio(it, WavCapture(silence())) }
        whileListening { _, _ ->
            eventually { hasMicType() }
            assertTrue(CallSession.start(context))
            eventually { call.runs.get() == 1 && callNotification() != null }
            CallSession.hangUp()
            eventually { !CallSession.isActive() }
            eventually { notification(LISTENING) != null }
            stays(300, "Hey Muse still needs the type") { hasMicType() }
        }
    }

    // ---- When it listens ----

    @Test fun disconnectingPausesAndReconnectingResumes() {
        whileListening { _, _ ->
            val first = captures.single()
            connection("reconnecting")
            eventually(2000) { !first.isActive() && notification(PAUSED) != null }
            assertTrue("armed all the while", WakeWord.isArmed()); assertTrue(hasMicType())
            assertEquals("Stop listening", notification(PAUSED)!!.actions.single().title.toString())
            assertEquals(1, wake.runs.get())
            connection("connected")
            eventually { wake.runs.get() == 2 && WakeWord.isListening() && notification(LISTENING) != null }
        }
    }

    @Test fun unpluggedMicrophonePausesAndReturns() {
        whileListening { _, _ ->
            Hardware.micOverride = false
            instrumentation.runOnMainSync { WakeWord.deviceCallback.onAudioDevicesRemoved(emptyArray()) }
            eventually(2000) { !captures.single().isActive() && notification(PAUSED) != null }
            assertTrue(WakeWord.isArmed())
            Hardware.micOverride = true
            instrumentation.runOnMainSync { WakeWord.deviceCallback.onAudioDevicesAdded(emptyArray()) }
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
        }
    }

    @Test fun bootWithSwitchOnPostsTheResumeNotice() {
        writeSwitch(true)
        BootReceiver.handle(context, Intent.ACTION_BOOT_COMPLETED, true)
        eventually(15000) { GadgetService.foregroundTypeForTest() >= 0 }
        if (isTv) stays(1000, "a TV has no notice") { resumeNotice() == null }
        else {
            eventually { resumeNotice() != null }
            // The service that starts with it must not replace the text by the general one.
            stays(1000, "the text names the restart") { resumeNotice()?.let { body(it) } == "Listening stopped when the device restarted or the app updated." }
        }
        assertEquals(0, wake.runs.get()); assertFalse(WakeWord.isArmed()); assertTrue(noMicType())
    }

    @Test fun bootWithTheSwitchOffOrUnpairedPostsNothing() {
        BootReceiver.handle(context, Intent.ACTION_MY_PACKAGE_REPLACED, true)
        eventually(15000) { GadgetService.foregroundTypeForTest() >= 0 }
        stays(500, "nothing to resume") { resumeNotice() == null }
        onMain { GadgetService.stop(context) }
        eventually(10000) { GadgetService.foregroundTypeForTest() < 0 }
        writeSwitch(true)
        BootReceiver.handle(context, Intent.ACTION_BOOT_COMPLETED, false)
        stays(500, "an unpaired device starts nothing") { resumeNotice() == null && GadgetService.foregroundTypeForTest() < 0 }
    }

    @Test fun openingTheAppResumesListening() {
        writeSwitch(true)
        startService()   // as the system restarts it: no screen is open
        stays(500, "no listening without a screen") { !WakeWord.isArmed() && wake.runs.get() == 0 }
        if (!isTv) {
            eventually { resumeNotice() != null }
            assertEquals("Listening stopped. Tap here to start it again.", body(resumeNotice()!!))
        }
        withActivity(ControlActivity::class.java) { _, current ->
            stays(500, "a screen in front is no sign of a user") { !WakeWord.isArmed() }
            key(current())
            eventually { WakeWord.isListening() && hasMicType() }
            eventually { resumeNotice() == null }
        }
    }

    // ---- Only the user turns the microphone on ----

    private fun muse(command: String, params: String = "{}") {
        val answer = JSONObject(DeviceBridge.current!!.invoke(command, params))
        assertTrue(answer.toString(), answer.getBoolean("ok"))
    }

    @Test fun aScreenThatMuseOpensAndClosesDoesNotArm() {
        startService()
        withActivity(ControlActivity::class.java) { _, current ->
            key(current())   // an earlier touch, before the screen was covered, does not count afterwards
            writeSwitch(true)
            muse("screen.show", """{"text":"hello"}""")
            eventually(what = "the card") { inFront() is DisplayActivity }
            muse("screen.clear")
            eventually(what = "the app is back in front") { inFront() === current() }
            stays(700, "nobody is there") { !WakeWord.isArmed() && wake.runs.get() == 0 }
            key(current())
            eventually { WakeWord.isListening() }
        }
    }

    /** Until Muse's screen is drawn, keys and touches still go to the one it covers. */
    private fun <A : Activity> sentWhileCovered(type: Class<A>, send: (A) -> Unit) = withActivity(type) { _, current ->
        val screen = current()
        muse("screen.show", """{"text":"hello"}""")
        eventually(what = "the card") { inFront() is DisplayActivity }
        onMain { send(screen) }
        muse("screen.clear")
        eventually(what = "the app is back in front") { inFront() === screen }
        stays(700, "nobody is there (${type.simpleName})") { !WakeWord.isArmed() && wake.runs.get() == 0 }
    }
    private fun send(screen: Activity, vararg actions: Int) {
        val now = SystemClock.uptimeMillis()
        for (action in actions) MotionEvent.obtain(now, now, action, 1f, 1f, 0).let { screen.dispatchTouchEvent(it); it.recycle() }
    }

    @Test fun aKeyThatReachesACoveredScreenDoesNotArm() {
        startService()
        writeSwitch(true)
        val send = { screen: Activity -> for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) screen.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_DPAD_DOWN)) }
        sentWhileCovered(ControlActivity::class.java, send)
        sentWhileCovered(SettingsActivity::class.java, send)
    }

    @Test fun aTouchThatReachesACoveredScreenDoesNotArm() {
        startService()
        writeSwitch(true)
        val send = { screen: Activity -> send(screen, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL) }
        sentWhileCovered(ControlActivity::class.java, send)
        sentWhileCovered(SettingsActivity::class.java, send)
    }

    /** A finger or a key that was down before the screen came back is no new press. */
    @Test fun theRestOfAnOldPressDoesNotArm() {
        startService()
        writeSwitch(true)
        fun <A : Activity> check(type: Class<A>) = withActivity(type) { _, current ->
            val rest = mapOf<String, (Activity) -> Unit>(
                "a move" to { send(it, MotionEvent.ACTION_MOVE) },
                "a lifted finger" to { send(it, MotionEvent.ACTION_UP) },
                "a cancelled gesture" to { send(it, MotionEvent.ACTION_CANCEL) },
                "a key let go" to { it.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN)) },
                "a key still held" to { it.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, 1)) },
            )
            for ((what, send) in rest) {
                onMain { send(current()) }
                stays(200, "$what (${type.simpleName})") { !WakeWord.isArmed() }
            }
        }
        check(ControlActivity::class.java)
        check(SettingsActivity::class.java)
    }

    @Test fun aLaterPressArmsOnceAMicrophoneIsThere() {
        startService()
        writeSwitch(true)
        Hardware.micOverride = false
        withActivity(ControlActivity::class.java) { _, current ->
            key(current())
            stays(300, "there is no microphone") { !WakeWord.isArmed() }
            Hardware.micOverride = true   // plugged in
            touch(current(), view(current(), "nav_0")!!)
            eventually(what = "a new press tries again") { WakeWord.isListening() }
        }
    }

    @Test fun aServiceThatStartsUnderMusesScreenDoesNotArm() {
        startService()
        withActivity(ControlActivity::class.java) { _, current ->
            key(current())
            writeSwitch(true)
            muse("screen.show", """{"text":"hello"}""")
            eventually(what = "the card") { inFront() is DisplayActivity }
            val card = inFront()!!
            onMain { GadgetService.stop(context) }
            eventually(10000) { GadgetService.foregroundTypeForTest() < 0 }
            startService()
            stays(300, "nobody is there") { !WakeWord.isArmed() }
            onMain { card.finish() }
            eventually(what = "the app is back in front") { inFront() === current() }
            onMain { GadgetService.stop(context) }
            eventually(10000) { GadgetService.foregroundTypeForTest() < 0 }
            startService()
            stays(700, "nor when it starts under the app's own screen") { !WakeWord.isArmed() && wake.runs.get() == 0 }
        }
    }

    @Test fun launchingTheAppDoesNotArmButAKeyOrATouchDoes() {
        writeSwitch(true)
        startService()
        fun disarmed() { onMain { WakeWord.stop() }; eventually { !WakeWord.isArmed() && WakeWord.sign() == WakeWord.Sign.OFF } }
        // What a command can send: the plain screen, and one with whatever extras it likes.
        val made = Intent(context, ControlActivity::class.java).putExtra("notice", "1").putExtra("wake", true).putExtra("resume", "Tap to resume Hey Muse").setAction("resume")
        withActivity(ControlActivity::class.java, made) { _, current ->
            stays(500, "a launch proves nothing") { !WakeWord.isArmed() }
            key(current())
            eventually(what = "a key on the app's screen") { WakeWord.isArmed() }
        }
        disarmed()
        withActivity(ControlActivity::class.java) { _, current ->
            stays(300, "a launch proves nothing") { !WakeWord.isArmed() }
            touch(current(), view(current(), "nav_0")!!)
            eventually(what = "a touch on the app's screen") { WakeWord.isArmed() }
        }
        disarmed()
        withActivity(SettingsActivity::class.java) { _, current ->
            stays(300, "a launch proves nothing") { !WakeWord.isArmed() }
            key(current())
            eventually(what = "a key on the settings") { WakeWord.isArmed() }
        }
        assertTrue("it stays armed when the screen goes", WakeWord.isArmed())
    }

    @Test fun tappingTheNoticeArms() {
        assumeFalse("a TV has no notice", isTv)
        writeSwitch(true)
        startService()
        eventually { resumeNotice() != null }
        resumeNotice()!!.contentIntent.send()
        eventually(10000, "armed without another touch") { WakeWord.isListening() }
        eventually { resumeNotice() == null }
        onMain { WakeWord.stop() }
        eventually { !WakeWord.isArmed() }
        val tapped = inFront()!!
        withActivity(ControlActivity::class.java, Intent(tapped.intent)) { _, _ ->
            stays(700, "what it carried works once") { !WakeWord.isArmed() }
        }
        onMain { tapped.finish() }
        // Again, with the app already open behind the launcher, as after Home.
        withActivity(ControlActivity::class.java) { _, current ->
            current()
            onMain { WakeWord.deviceRestarted() }
            eventually { resumeNotice() != null }
            shell("input keyevent KEYCODE_HOME")
            eventually { inFront() == null }
            resumeNotice()!!.contentIntent.send()
            eventually(10000, "armed without another touch") { WakeWord.isListening() }
            onMain { WakeWord.stop() }
            // And on the app's own screen.
            onMain { WakeWord.deviceRestarted() }
            eventually { resumeNotice() != null && inFront() != null }
            resumeNotice()!!.contentIntent.send()
            eventually(10000, "armed without another touch") { WakeWord.isListening() }
            closeFront()
        }
    }

    @Test fun aServiceStartedFromItsButtonArms() {
        holdConnectionReports()
        writeSwitch(true)
        withActivity(ControlActivity::class.java) { _, current ->
            stays(300, "the service is stopped") { !WakeWord.isArmed() }
            touch(current(), findButton(current().window.decorView, "Start service")!!)
            eventually(15000, "armed by the press on Start") { WakeWord.isArmed() && GadgetService.foregroundTypeForTest() >= 0 }
            connection("connected")
            eventually { WakeWord.isListening() }
            assertNull(resumeNotice())
        }
    }

    private fun failService() {
        onMain { GadgetService.stop(context) }
        eventually(10000) { GadgetService.foregroundTypeForTest() < 0 }
        onMain { WakeWord.serviceStopped(failed = true) }
    }

    /** The press must not start it, or the "Start service" button, which acts on the release, would find it running and stop it. */
    @Test fun aServiceThatFailedStartsAgainOnlyForTheUser() {
        startService()
        writeSwitch(true)
        failService()
        withActivity(ControlActivity::class.java) { _, current ->
            stays(700, "a screen in front starts nothing") { !WakeWord.isArmed() && GadgetService.foregroundTypeForTest() < 0 }
            key(current())
            stays(700, "nor does a key") { !WakeWord.isArmed() && GadgetService.foregroundTypeForTest() < 0 }
            val start = findButton(current().window.decorView, "Start service")!!
            touch(current(), start) { stays(700, "nor the press on the button, before it is let go") { !WakeWord.isArmed() && GadgetService.foregroundTypeForTest() < 0 } }
            eventually(15000, "the button starts it") { WakeWord.isArmed() && GadgetService.foregroundTypeForTest() >= 0 }
            stays(700, "and it stays") { WakeWord.isArmed() && GadgetService.foregroundTypeForTest() >= 0 }
        }
    }

    @Test fun theNoticeStartsAServiceThatFailed() {
        assumeFalse("a TV has no notice", isTv)
        startService()
        writeSwitch(true)
        failService()
        onMain { WakeWord.deviceRestarted() }
        eventually { resumeNotice() != null }
        resumeNotice()!!.contentIntent.send()
        eventually(15000, "the tap starts it") { WakeWord.isArmed() && GadgetService.foregroundTypeForTest() >= 0 }
        closeFront()
    }

    /** The engine takes seconds to load the first time. A service that the user stopped meanwhile must not come back. */
    @Test fun aPressThatWaitsForTheEngineDoesNotStartAStoppedService() {
        startService()
        val loading = CountDownLatch(1)
        WakeWord.engine = object : WakeEngine by wake {
            override fun status(): JSONObject { loading.await(20, TimeUnit.SECONDS); return wake.status() }
        }
        writeSwitch(true)
        withActivity(ControlActivity::class.java) { _, current ->
            try {
                key(current())
                onMain { GadgetService.stop(context) }
                eventually(10000) { GadgetService.foregroundTypeForTest() < 0 }
            } finally { loading.countDown() }
            eventually(what = "the engine has answered") { onMain { WakeWord.available(context) } }
            stays(700, "it stays stopped") { !WakeWord.isArmed() && GadgetService.foregroundTypeForTest() < 0 }
        }
    }

    /** The notice waits its turn on the main thread; by then it may listen again. */
    @Test fun noNoticeOnceItListensAgain() {
        assumeFalse("a TV has no notice", isTv)
        whileListening { _, _ ->
            onMain { WakeWord.microphoneRefused(); WakeWord.setEnabled(context, true) }
            eventually { WakeWord.isListening() }
            stays(700, "it listens, so there is nothing to resume") { resumeNotice() == null }
        }
    }

    // ---- The screen off ----

    private fun interactive() = (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive

    @Test fun aSleepingTvPausesListening() {
        assumeTrue("a phone has its notification", isTv)
        whileListening { _, _ ->
            val audio = captures.single()
            shell("input keyevent KEYCODE_SLEEP")
            eventually(10000, "asleep") { !interactive() }
            eventually(3000, "the microphone closes") { !audio.isActive() && WakeWord.sign() == WakeWord.Sign.PAUSED && badge() == null }
            connection("reconnecting"); connection("connected")
            stays(700, "nothing opens it while the TV sleeps") { wake.runs.get() == 1 }
            assertTrue(WakeWord.isArmed())
            shell("input keyevent KEYCODE_WAKEUP")
            eventually(10000, "it goes on by itself") { interactive() && wake.runs.get() == 2 && WakeWord.isListening() && badge() != null }
        }
    }

    @Test fun aPhoneListensWithTheScreenOff() {
        assumeFalse("a TV pauses", isTv)
        whileListening { _, _ ->
            shell("input keyevent KEYCODE_SLEEP")
            eventually(10000, "asleep") { !interactive() }
            stays(1500, "its notification stays") { captures.single().isActive() && WakeWord.isListening() && notification(LISTENING) != null }
            shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard")
            eventually(10000) { interactive() }
            assertEquals(1, wake.runs.get())
        }
    }

    @Test fun turningTheSwitchOffRemovesTheNotice() {
        assumeFalse("a TV has no notice", isTv)
        writeSwitch(true)
        startService()
        eventually { resumeNotice() != null }
        onMain { WakeWord.setEnabled(context, false) }
        eventually { resumeNotice() == null }
    }

    // ---- Failures ----

    @Test fun aFailedRunIsRetriedThreeTimesThenDisarms() {
        WakeWord.retryDelayMs = 50
        repeat(4) { wake.results.add(failure("AudioStopped")) }
        startService()
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_word") }
            click(current(), "wake_word")
            eventually { wake.runs.get() == 4 && !WakeWord.isArmed() }
            stays(500, "no fifth run") { wake.runs.get() == 4 }
            assertTrue("the switch stays", WakeWord.enabled(context)); assertTrue(checked(current()))
            assertTrue(captures.none { it.isActive() }); eventually { noMicType() }
            eventually { text(current(), "wake_line") == STOPPED_LINE && shown(current(), "wake_line") }
            if (isTv) assertNull(resumeNotice())
            else {
                eventually { resumeNotice() != null }
                assertEquals("Listening stopped. Tap here to start it again.", body(resumeNotice()!!))
            }
            // Off and on, as the line says.
            click(current(), "wake_word"); eventually { resumeNotice() == null }
            click(current(), "wake_word")
            eventually { WakeWord.isListening() && !shown(current(), "wake_line") }
        }
    }

    @Test fun aRunThatListenedLongEnoughStartsTheCountAgain() {
        WakeWord.retryDelayMs = 20
        WakeWord.steadyMs = 0
        repeat(6) { wake.results.add(failure("AudioStopped")) }
        whileListening { _, _ -> eventually { wake.runs.get() == 7 && WakeWord.isListening() } }
    }

    @Test fun aRetryWaitsForItsDelay() {
        WakeWord.retryDelayMs = 1000
        whileListening { _, _ ->
            wake.results.add(failure("AudioStopped"))
            eventually { !WakeWord.isListening() }
            // Nothing that happens meanwhile shortens the wait.
            connection("reconnecting"); connection("connected")
            stays(300, "still waiting") { wake.runs.get() == 1 }
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
        }
    }

    @Test fun anyOtherFailureDisarmsAtOnce() {
        WakeWord.retryDelayMs = 20
        whileListening { _, current ->
            wake.results.add(failure("InputStalled"))
            eventually { !WakeWord.isArmed() && !WakeWord.isListening() }
            stays(300, "no retry") { wake.runs.get() == 1 }
            if (!isTv) eventually { resumeNotice() != null }
            assertTrue("Settings says so", WakeWord.stoppedByItself())
            // The user's next press, on the same screen, but not connected yet: it waits, so it has not stopped any more.
            connection("reconnecting")
            key(current())
            eventually(what = "a new press tries again") { WakeWord.isArmed() }
            assertFalse(WakeWord.stoppedByItself())
            eventually { resumeNotice() == null }
        }
    }

    @Test fun aMicrophoneThatCannotOpenIsRetried() {
        WakeWord.retryDelayMs = 50
        val dead = AtomicInteger()
        WakeWord.audioFactory = { app ->
            if (dead.incrementAndGet() == 1) CallAudio(app, object : CaptureSource {
                override val sampleRate = 24000
                override fun start() = false
                override fun read(into: ShortArray) = -1
                override fun stop() {}
            }) else CallAudio(app, WavCapture(silence())).also { captures += it }
        }
        whileListening { _, _ -> assertEquals(2, dead.get()); assertEquals("the engine ran only with a microphone", 1, wake.runs.get()) }
    }

    // ---- Sharing the microphone ----

    private fun openRecordings(): Int = (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).activeRecordingConfigurations.size

    @Test fun voiceNotePausesListeningAndResumesAfter() {
        // What this device's microphone gives without Hey Muse: an emulator without host audio delivers zeros, or nothing.
        Hardware.micOverride = null
        val baseline = VoiceNoteRecorder(context).let { r -> if (!r.start()) null else { Thread.sleep(600); r.stop() } }
        assumeTrue("this device's microphone records nothing", baseline != null && Wav.read(baseline).second.size > 4000)
        val audible = Wav.read(baseline!!).second.any { it.toInt() != 0 }
        Hardware.micOverride = true
        WakeWord.audioFactory = savedFactory   // the real microphone for listening too
        val sender = ChatClient.sender as Sender
        whileListening(chat()) { _, current ->
            eventually { view(current(), "chat_voice") != null }
            eventually { openRecordings() == 1 }
            val listening = wake.audio!!
            click(current(), "chat_voice")
            eventually { view(current(), "chat_voice_stop") != null }
            assertFalse("the listening capture is closed", listening.isActive())
            assertFalse(WakeWord.isListening())
            eventually { notification(PAUSED) != null }
            eventually { openRecordings() == 1 }
            val started = SystemClock.elapsedRealtime()
            stays(1500, "one capture, and it is heard") { openRecordings() == 1 && (Build.VERSION.SDK_INT < 29 || !Modern10.anySilenced(context)) }
            click(current(), "chat_voice_stop")
            val length = SystemClock.elapsedRealtime() - started
            eventually { sender.wavs.size == 1 }
            val (rate, samples) = Wav.read(sender.wavs[0])
            assertEquals(16000, rate)
            assertTrue("${samples.size} samples in $length ms", samples.size / 16 in (length * 0.6).toLong()..(length * 1.5 + 500).toLong())
            if (audible) assertTrue("the recording is not all zeros", samples.any { it.toInt() != 0 })
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
            eventually { openRecordings() == 1 }
        }
    }

    private fun wavRecorder() { ChatPage.recorderFactory = { VoiceNoteRecorder(it, WavCapture(silence(), 16000)) } }

    @Test fun everyWayOutOfARecordingResumesListening() {
        wavRecorder()
        whileListening(chat()) { scenario, current ->
            fun record() {
                val before = wake.runs.get()
                eventually { view(current(), "chat_voice") != null }
                click(current(), "chat_voice")
                eventually { view(current(), "chat_voice_stop") != null && !WakeWord.isListening() }
                assertEquals(before, wake.runs.get())
            }
            fun resumed(how: String) = eventually(5000, "$how resumes") { WakeWord.isListening() }
            record(); click(current(), "chat_voice_cancel"); resumed("cancel")
            record(); click(current(), "nav_0"); resumed("another page")
            click(current(), "nav_5")
            record(); scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED); resumed("leaving the app")
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            ChatPage.recorderFactory = { VoiceNoteRecorder(it, object : CaptureSource {
                override val sampleRate = 16000
                override fun start() = true
                override fun read(into: ShortArray): Int { Thread.sleep(300); return -6 }
                override fun stop() {}
            }) }
            record(); resumed("a microphone that died")
        }
    }

    @Test fun aRecorderThatCannotStartResumes() {
        ChatPage.recorderFactory = { VoiceNoteRecorder(it, object : CaptureSource {
            override val sampleRate = 16000
            override fun start() = false
            override fun read(into: ShortArray) = -1
            override fun stop() {}
        }) }
        whileListening(chat()) { _, current ->
            eventually { view(current(), "chat_voice") != null }
            click(current(), "chat_voice")
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
            assertNull(view(current(), "chat_voice_stop"))
            assertEquals("Couldn't start the microphone.", onMain { ChatModel.imageNote })
        }
    }

    /** Stands in for the system's speech screen, which answers at once with [code]. Only with the app's screen open: the filter also takes an intent without an action. */
    private fun withRecognizer(code: Int, body: (Instrumentation.ActivityMonitor) -> Unit) {
        val data = Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("spoken words"))
        val monitor = Instrumentation.ActivityMonitor(IntentFilter(RecognizerIntent.ACTION_RECOGNIZE_SPEECH), Instrumentation.ActivityResult(code, data), true)
        instrumentation.addMonitor(monitor)
        try { body(monitor) } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test fun dictationPausesListening() {
        wake.late = CountDownLatch(1)   // the listening run takes its time to end
        whileListening(chat()) { _, current ->
            withRecognizer(Activity.RESULT_OK) { monitor ->
                eventually { view(current(), "chat_dictate") != null }
                val audio = captures.single()
                click(current(), "chat_dictate")
                eventually(1000) { !audio.isActive() && !WakeWord.isListening() }
                assertEquals("the speech screen waits until listening has ended", 0, monitor.hits)
                wake.late!!.countDown()
                eventually { monitor.hits == 1 }
                eventually { wake.runs.get() == 2 && WakeWord.isListening() }
                assertTrue(onMain { texts(current().window.decorView).any { it.contains("spoken words") } })
            }
        }
    }

    private fun texts(view: View, into: MutableList<String> = mutableListOf()): List<String> {
        if (view is TextView) into.add(view.text.toString())
        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) texts(view.getChildAt(i), into)
        return into
    }

    @Test fun cancelledDictationResumes() {
        whileListening(chat()) { _, current ->
            withRecognizer(Activity.RESULT_CANCELED) { monitor ->
                eventually { view(current(), "chat_dictate") != null }
                click(current(), "chat_dictate")
                eventually { monitor.hits == 1 && wake.runs.get() == 2 && WakeWord.isListening() }
            }
        }
    }

    @Test fun leavingTheSpeechScreenResumesListening() {
        assumeTrue("needs a speech recognizer", SpeechRecognizer.isRecognitionAvailable(context))
        startService()
        withActivity(VoiceActivity::class.java) { scenario, current ->
            onMain { WakeWord.setEnabled(context, true) }
            eventually { WakeWord.isListening() }
            val screen = current()
            instrumentation.runOnMainSync { findButton(screen.window.decorView, "Listen")!!.performClick() }
            eventually { !captures[0].isActive() }
            // The recognizer may answer or fail at any time; leaving the screen ends it for certain.
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
            instrumentation.runOnMainSync { screen.onError(SpeechRecognizer.ERROR_NO_MATCH) }
            stays(300, "a late answer changes nothing") { WakeWord.isListening() }
        }
    }

    private fun listen(screen: Activity) = instrumentation.runOnMainSync { findButton(screen.window.decorView, "Listen")!!.performClick() }

    /** On a phone a call goes on behind this screen, and it has the microphone. */
    @Test fun listenDoesNotStartDuringACall() {
        val call = manualCalls()
        withActivity(VoiceActivity::class.java) { _, current ->
            assertTrue(CallSession.start(context))
            eventually { call.runs.get() == 1 }
            listen(current())
            assertTrue(CALL_FIRST in onMain { texts(current().window.decorView) })
            stays(1000, "nothing else happens") { CALL_FIRST in onMain { texts(current().window.decorView) } && CallSession.isActive() && extra.single().isActive() }
            CallSession.hangUp()
            eventually { !CallSession.isActive() }
            listen(current())
            assertFalse("after the call it may", CALL_FIRST in onMain { texts(current().window.decorView) })
        }
    }

    /** The microphone takes a moment to be freed, and a call may begin meanwhile. */
    @Test fun listenGivesWayToACallThatBeginsWhileTheMicrophoneIsFreed() {
        assumeTrue("needs a speech recognizer", SpeechRecognizer.isRecognitionAvailable(context))
        val call = manualCalls()
        wake.late = CountDownLatch(1)   // the listening run takes its time to end
        startService()
        withActivity(VoiceActivity::class.java) { _, current ->
            onMain { WakeWord.setEnabled(context, true) }
            eventually { WakeWord.isListening() }
            listen(current())
            assertTrue(CallSession.start(context))
            assertFalse("there was no call yet", CALL_FIRST in onMain { texts(current().window.decorView) })
            wake.late!!.countDown()
            eventually { CALL_FIRST in onMain { texts(current().window.decorView) } && call.runs.get() == 1 }
            CallSession.hangUp()
            eventually(what = "nobody keeps it paused") { WakeWord.isListening() }
        }
    }

    /** The speech screen's line before anything is pressed. */
    private val ready by lazy {
        context.getString(if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) R.string.voice_local_ready else R.string.voice_engine_online)
    }

    private fun findLine(view: View, text: String): TextView? {
        if (view is TextView && view.text.toString() == text) return view
        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) findLine(view.getChildAt(i), text)?.let { return it }
        return null
    }

    /** The speech screen in front, and Hey Muse listening. [body] also gets all that the screen's line says. */
    private fun onTheSpeechScreen(body: (ActivityScenario<VoiceActivity>, VoiceActivity, List<String>) -> Unit) {
        startService()
        withActivity(VoiceActivity::class.java) { scenario, current ->
            val screen = current()
            val said = CopyOnWriteArrayList<String>()
            onMain {
                findLine(screen.window.decorView, ready)!!.addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: android.text.Editable) { said += s.toString() }
                })
                WakeWord.setEnabled(context, true)
            }
            eventually { WakeWord.isListening() }
            body(scenario, screen, said)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)   // the test library takes 45 s to close a stopped screen
        }
    }

    /** As [onTheSpeechScreen], with a call that was hung up and that Python is still ending at Muse. */
    private fun whileACallEnds(body: (ActivityScenario<VoiceActivity>, VoiceActivity, List<String>) -> Unit) = onTheSpeechScreen { scenario, screen, said ->
        wake.ending = CountDownLatch(1)
        CallActivity.closeMs = 300   // on a TV the call's own screen is in front until then
        wakeUp()
        CallSession.hangUp()
        eventually(10000, "the speech screen is in front") { inFront() === screen && wake.hangUps.get() >= 1 }
        assertTrue("the call is not over", CallSession.isActive())
        body(scenario, screen, said)
    }

    /** Muse takes a moment to end a call, and until then the microphone is the call's. */
    @Test fun listenWaitsForACallThatIsEnding() {
        assumeTrue("needs a speech recognizer", SpeechRecognizer.isRecognitionAvailable(context))
        whileACallEnds { scenario, screen, said ->
            listen(screen); listen(screen)
            stays(500, "it says so, and waits") { said.distinct() == listOf(CALL_ENDING) && wake.stops.get() == 0 }
            wake.ending!!.countDown()
            eventually(2000, "it begins by itself") { RECORDING in said }
            stays(1000, "once") { said.count { it == RECORDING } == 1 }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            eventually(what = "nobody keeps it paused") { WakeWord.isListening() }
        }
    }

    /** Listen was pressed and waits; after [act] the line says [line], and the end of the call starts nothing. */
    private fun nothingStartsAfter(line: String, act: (ActivityScenario<VoiceActivity>, VoiceActivity) -> Unit) = whileACallEnds { scenario, screen, said ->
        listen(screen)
        assertEquals(listOf(CALL_ENDING), said.toList())
        act(scenario, screen)
        eventually(what = "the line is $line, not ${said.last()}") { said.last() == line }
        wake.ending!!.countDown()
        eventually { !CallSession.isActive() && WakeWord.isListening() }
        stays(700, "nothing starts by itself") { said.last() == line && WakeWord.isListening() && wake.runs.get() == 1 }
    }

    /** The same once the call is over, while Hey Muse is still letting go of the microphone: the start is on its way then. */
    private fun nothingStartsWhenFreeAfter(line: String, act: (ActivityScenario<VoiceActivity>, VoiceActivity) -> Unit) {
        assumeTrue("needs a speech recognizer", SpeechRecognizer.isRecognitionAvailable(context))
        whileACallEnds { scenario, screen, said ->
            wake.late = CountDownLatch(1)
            listen(screen)
            wake.ending!!.countDown()
            eventually { !CallSession.isActive() && wake.stops.get() == 1 }
            act(scenario, screen)
            wake.late!!.countDown()
            stays(1000, "nothing starts by itself") { RECORDING !in said }
            assertEquals(line, said.last())
            eventually(what = "nobody keeps it paused") { WakeWord.isListening() && wake.runs.get() == 2 }
        }
    }

    private val noReply get() = context.getString(R.string.chat_no_reply)
    private val localCommands get() = context.getString(R.string.voice_local_commands)
    private fun press(screen: Activity, label: String) = onMain { findButton(screen.window.decorView, label)!!.performClick() }
    private fun sendAText(screen: Activity) {
        onMain { (findLine(screen.window.decorView, "") as android.widget.EditText).setText("[gadget test] hello") }
        press(screen, "Send to Muse")
    }
    /** As under a dialog of another app: still visible, but nobody could press Listen there. */
    private fun cover(scenario: ActivityScenario<VoiceActivity>) { scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED) }

    @Test fun leavingTheSpeechScreenEndsTheWaitForACall() =
        nothingStartsAfter(ready) { scenario, _ -> scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED) }
    @Test fun coveringTheSpeechScreenEndsTheWaitForACall() = nothingStartsAfter(ready) { scenario, _ -> cover(scenario) }
    @Test fun finishListeningEndsTheWaitForACall() = nothingStartsAfter(ready) { _, screen -> press(screen, "Finish listening") }
    @Test fun sendingATextEndsTheWaitForACall() = nothingStartsAfter(noReply) { _, screen -> sendAText(screen) }
    @Test fun aLocalActionEndsTheWaitForACall() = nothingStartsAfter(localCommands) { _, screen -> press(screen, "Run local voice action") }

    @Test fun leavingTheSpeechScreenEndsAStartOnItsWay() =
        nothingStartsWhenFreeAfter(ready) { scenario, _ -> scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED) }
    @Test fun coveringTheSpeechScreenEndsAStartOnItsWay() = nothingStartsWhenFreeAfter(ready) { scenario, _ -> cover(scenario) }
    @Test fun finishListeningEndsAStartOnItsWay() = nothingStartsWhenFreeAfter(ready) { _, screen -> press(screen, "Finish listening") }
    @Test fun sendingATextEndsAStartOnItsWay() = nothingStartsWhenFreeAfter(noReply) { _, screen -> sendAText(screen) }
    @Test fun aLocalActionEndsAStartOnItsWay() = nothingStartsWhenFreeAfter(localCommands) { _, screen -> press(screen, "Run local voice action") }

    /** Without a call before it, too: and then Listen still works. */
    @Test fun aPlainPressOfListenIsGivenUpAndWorksAgain() {
        assumeTrue("needs a speech recognizer", SpeechRecognizer.isRecognitionAvailable(context))
        onTheSpeechScreen { scenario, screen, said ->
            fun pressAndThen(what: String, act: () -> Unit) {
                val late = CountDownLatch(1).also { wake.late = it }
                val stops = wake.stops.get()
                listen(screen)
                eventually { wake.stops.get() == stops + 1 }
                act()
                late.countDown()
                stays(700, "nothing starts after $what") { RECORDING !in said }
                eventually(what = "nobody keeps it paused after $what") { WakeWord.isListening() }
            }
            pressAndThen("Finish listening") { press(screen, "Finish listening") }
            pressAndThen("a local action") { press(screen, "Run local voice action") }
            pressAndThen("a text") { sendAText(screen) }
            assertEquals("what they said stays", listOf(localCommands, context.getString(R.string.chat_answering), noReply), said.toList())
            pressAndThen("a cover") { cover(scenario) }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            listen(screen)
            eventually(what = "a press that nothing disturbs") { RECORDING in said }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            eventually(what = "nobody keeps it paused") { WakeWord.isListening() }
        }
    }

    /** A press can still arrive after the screen was covered; when it then goes away, the call's end must not reach it. */
    @Test fun aWaitThatBeganUnderACoverEndsWithTheScreen() = whileACallEnds { scenario, screen, said ->
        cover(scenario)
        listen(screen)
        assertEquals(listOf(CALL_ENDING), said.toList())
        scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        wake.ending!!.countDown()
        eventually { !CallSession.isActive() && WakeWord.isListening() }
        stays(700, "nothing starts by itself") { said.last() == ready && WakeWord.isListening() && wake.runs.get() == 1 }
    }

    @Test fun givingUpKeepsAnAnswerFromMuse() = whileACallEnds { scenario, screen, said ->
        val answer = CountDownLatch(1)
        ChatClient.sender = object : ChatSender by Sender() {
            override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): JSONObject {
                answer.await(10, TimeUnit.SECONDS)
                return JSONObject().put("ok", true).put("reply", "heard")
            }
        }
        sendAText(screen)
        listen(screen)
        assertEquals(CALL_ENDING, said.last())
        answer.countDown()
        eventually { said.last() == "heard" }
        cover(scenario)
        assertEquals("heard", said.last())
    }

    @Test fun aNewCallIsNotWaitedFor() = whileACallEnds { _, screen, said ->
        listen(screen)
        assertEquals(listOf(CALL_ENDING), said.toList())
        val call = manualCalls()
        // All on the main thread, so the screen hears of the end only when there is a new call.
        val started = onMain {
            wake.ending!!.countDown()
            val end = SystemClock.elapsedRealtime() + 5000
            while (CallSession.isActive() && SystemClock.elapsedRealtime() < end) Thread.sleep(5)
            CallSession.start(context)
        }
        assertTrue("the new call", started)
        eventually { said.last() == CALL_FIRST && call.runs.get() == 1 }
        CallSession.hangUp()
        eventually { !CallSession.isActive() && WakeWord.isListening() }
        stays(700, "its end starts nothing either") { said.last() == CALL_FIRST && WakeWord.isListening() }
        assertFalse(RECORDING in said)
    }

    @Test fun listenDoesNotStartDuringAWakeCall() {
        assumeFalse("on a TV this screen ends the call", isTv)
        whileListening { _, current ->
            wakeUp()
            onMain { current().startActivity(Intent(context, VoiceActivity::class.java)) }
            eventually { inFront() is VoiceActivity }
            val screen = inFront()!!
            listen(screen)
            assertTrue(CALL_FIRST in onMain { texts(screen.window.decorView) })
            stays(2500, "the call goes on") { CALL_FIRST in onMain { texts(screen.window.decorView) } && CallSession.isActive() && wake.runs.get() == 1 && captures.single().isActive() }
            CallSession.hangUp()
            eventually(what = "nobody keeps it paused") { WakeWord.isListening() }
            closeFront()
        }
    }

    /** Leaving one screen that recognises speech does not end the pause of the other. */
    @Test fun eachSpeechScreenPausesForItself() {
        whileListening(chat()) { _, current ->
            WakeWord.pause(WakeWord.DICTATION)   // the chat page's speech screen is open
            eventually { !WakeWord.isListening() }
            onMain { current().startActivity(Intent(context, VoiceActivity::class.java)) }
            eventually { inFront() is VoiceActivity }
            closeFront()
            eventually { inFront() === current() }
            stays(700, "the chat page still has the microphone") { !WakeWord.isListening() && wake.runs.get() == 1 }
            WakeWord.resume(WakeWord.DICTATION)
            eventually { WakeWord.isListening() }
        }
    }

    @Test fun aRunThatReturnsLateLetsAVoiceNoteStartAnyway() {
        wavRecorder()
        wake.late = CountDownLatch(1)
        whileListening(chat()) { _, current ->
            eventually { view(current(), "chat_voice") != null }
            val audio = captures.single()
            click(current(), "chat_voice")
            eventually(1000) { !audio.isActive() }   // the microphone is free long before the run returns
            assertFalse("the run is still going", WakeWord.awaitReleased(100))
            stays(1000, "it waits for the run first") { view(current(), "chat_voice_stop") == null }
            eventually(4000) { view(current(), "chat_voice_stop") != null }
            assertEquals(1, wake.going.get())
            click(current(), "chat_voice_cancel")
            stays(500, "no new run while the last has not returned") { wake.runs.get() == 1 }
            wake.late!!.countDown()
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
        }
    }

    @Test fun aListeningCaptureThatStaysOpenIsNeverJoinedByASecondOne() {
        wavRecorder()
        val stuck = CountDownLatch(1)
        WakeWord.audioFactory = { app ->
            CallAudio(app, object : CaptureSource {
                private val inner = WavCapture(silence())
                override val sampleRate = 24000
                override fun start() = inner.start()
                override fun read(into: ShortArray) = inner.read(into)
                override fun stop() { stuck.await(20, TimeUnit.SECONDS); inner.stop() }
            }).also { captures += it }
        }
        try {
            whileListening(chat()) { _, current ->
                eventually { view(current(), "chat_voice") != null }
                click(current(), "chat_voice")
                eventually(4000) { onMain { ChatModel.imageNote } == "Couldn't start the microphone." }
                assertNull(view(current(), "chat_voice_stop"))
                assertFalse(WakeWord.isListening())
                assertEquals("the microphone is still on, so the sign stays", WakeWord.Sign.LISTENING, WakeWord.sign())
                stuck.countDown()
                eventually { WakeWord.isListening() }
            }
        } finally { stuck.countDown() }
    }

    @Test fun pausesAreCountedByOwner() {
        whileListening { _, _ ->
            WakeWord.pause("a"); WakeWord.pause("a"); WakeWord.pause("b")
            eventually { !WakeWord.isListening() }
            assertTrue(WakeWord.awaitReleased(3000))
            WakeWord.resume("a")
            stays(300, "b still needs it") { wake.runs.get() == 1 }
            WakeWord.resume("b")
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
            // Given back before it was free: the caller is not told to start any more.
            val told = AtomicInteger()
            wake.late = CountDownLatch(1)
            onMain { WakeWord.pause("a") { told.incrementAndGet() }; WakeWord.resume("a") }
            wake.late!!.countDown()
            eventually { wake.runs.get() == 3 && WakeWord.isListening() }
            assertEquals(0, told.get())
        }
    }

    /** Pauses, connection changes and the switch from several threads at once: the end state follows the last values. */
    @Test fun changesFromManyThreadsLeaveNothingHalfWay() {
        whileListening { _, _ ->
            val workers = (0 until 4).map { n ->
                Thread { repeat(40) { WakeWord.pause("t$n"); if (it % 5 == 0) Thread.sleep(3); WakeWord.resume("t$n") } }.apply { start() }
            }
            repeat(15) { connection("reconnecting"); connection("connected") }
            workers.forEach { it.join(20000) }
            eventually(10000) { WakeWord.isListening() && captures.count { it.isActive() } == 1 }
            eventually(2000, "the notification says what is true, after more changes than Android shows") { notification(LISTENING) != null }
            WakeWord.pause("last")
            eventually { !WakeWord.isListening() && captures.none { it.isActive() } }
            WakeWord.resume("last")
            eventually { WakeWord.isListening() }
        }
    }

    // ---- What the app says itself ----

    /** Makes no sound: the test says when it ends, and what the engine then tells, if anything. */
    private class FakeSpeech(context: Context, ready: OnInitListener) : TextToSpeech(object : ContextWrapper(context) {
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int) = false   // not the device's own engine
    }, {}) {
        lateinit var listener: UtteranceProgressListener
        val jobs = CopyOnWriteArrayList<String>()
        @Volatile var speaking = false
        @Volatile var refuses = false
        /** Takes a text and does not begin with it yet, like an engine that has just started. */
        @Volatile var late = false
        /** Android has dropped it, as it does when the engine is updated: every question fails. */
        @Volatile var gone = false
        @Volatile var speaksTheLanguage = true
        /** Runs as the sound begins, before [speak] returns. */
        @Volatile var atFirstSound: () -> Unit = {}
        init { ready.onInit(SUCCESS) }

        override fun speak(text: CharSequence, queueMode: Int, params: Bundle?, utteranceId: String): Int {
            if (refuses || gone) return ERROR
            if (!late) speaking = true   // first, because a test ends the text as soon as it sees the job
            jobs += utteranceId
            if (late) return SUCCESS
            atFirstSound()
            return SUCCESS
        }
        override fun isSpeaking() = speaking
        override fun stop(): Int { speaking = false; return SUCCESS }
        override fun shutdown() {}
        override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener): Int { this.listener = listener; return SUCCESS }
        override fun isLanguageAvailable(locale: Locale?) = if (gone || !speaksTheLanguage) LANG_NOT_SUPPORTED else LANG_COUNTRY_AVAILABLE
        override fun getVoices(): Set<Voice>? = if (gone) null else emptySet()
        override fun setLanguage(locale: Locale?) = LANG_COUNTRY_AVAILABLE
        override fun setSpeechRate(rate: Float) = SUCCESS
        override fun getVoice(): Voice? = null
        override fun getDefaultEngine() = "fake"
    }

    private fun command(name: String, params: JSONObject = JSONObject()) = JSONObject(DeviceBridge.current!!.invoke(name, params.toString()))
    private fun speak(text: String = "Say Hey Muse to call me") = command("speech.say", JSONObject().put("text", text))

    /** Hey Muse listens, and what Muse says goes to the fake engine. */
    private fun whileItCanSpeak(body: (FakeSpeech, () -> ControlActivity) -> Unit) {
        val engines = CopyOnWriteArrayList<FakeSpeech>()
        NativeMedia.speechEngine = { c, ready -> FakeSpeech(c, ready).also { engines += it } }
        whileListening { _, current -> body(engines.last(), current) }
    }

    @Test fun whatMuseSaysDoesNotWakeIt() {
        whileItCanSpeak { speech, _ ->
            val run = wake.listener!!
            var signAtFirstSound: Boolean? = null
            speech.atFirstSound = {
                signAtFirstSound = WakeWord.isListening()
                Thread { run.onEvent(WAKE); run.onEvent(READY) }.apply { start(); join() }   // it hears itself at once
            }
            assertTrue(speak().getBoolean("ok"))
            assertEquals("paused before the first sound", false, signAtFirstSound)
            eventually(what = "the microphone is closed") { captures.none { it.isActive() } }
            speech.listener.onStart(speech.jobs.single())
            stays(2500, "as long as it speaks") { !CallSession.isActive() && !WakeWord.isListening() && wake.runs.get() == 1 }
            assertTrue(WakeWord.isArmed()); assertEquals(WakeWord.Sign.PAUSED, WakeWord.sign())
            val quiet = SystemClock.elapsedRealtime()
            speech.speaking = false; speech.listener.onDone(speech.jobs.single())
            eventually(3000, "it listens again") { WakeWord.isListening() }
            assertTrue("not before the sound has died away", SystemClock.elapsedRealtime() - quiet > 300)
            assertEquals(2, wake.runs.get())
        }
    }

    @Test fun everyWayOutOfSpeakingResumesListening() {
        whileItCanSpeak { speech, _ ->
            var round = 1
            fun resumed(how: String) {
                eventually(3000, "$how resumes") { wake.runs.get() == round + 1 && WakeWord.isListening() }
                round++
            }
            fun begin() { assertTrue(speak().getBoolean("ok")); assertFalse(WakeWord.isListening()) }
            @Suppress("DEPRECATION")
            run { begin(); speech.speaking = false; speech.listener.onError(speech.jobs.last()); resumed("an error") }
            begin(); speech.speaking = false; speech.listener.onError(speech.jobs.last(), TextToSpeech.ERROR_SYNTHESIS); resumed("an error with a code")
            begin(); assertTrue(command("speech.stop").getBoolean("ok")); resumed("speech.stop")
            begin(); speech.speaking = false; resumed("an engine that died without a word")
            speech.refuses = true
            assertFalse(speak().getBoolean("ok")); resumed("a text the engine refused")
            assertFalse("no text", speak(" ").getBoolean("ok"))
            stays(300, "a text that never came to the engine changes nothing") { wake.runs.get() == round && WakeWord.isListening() }
        }
    }

    /** An engine that has just started takes a text, and for a while says that it does not speak. Then it does. */
    @Test fun anEngineThatBeginsLateIsNotHeardEither() {
        whileItCanSpeak { speech, _ ->
            speech.late = true
            assertTrue(speak().getBoolean("ok"))
            Thread.sleep(2500)
            speech.speaking = true; speech.listener.onStart(speech.jobs.single())
            eventually(1000, "paused once it speaks") { !WakeWord.isListening() }
            stays(2500, "as long as it speaks") { !WakeWord.isListening() }
            speech.speaking = false; speech.listener.onDone(speech.jobs.single())
            eventually(3000, "it listens again") { WakeWord.isListening() }
            val runs = wake.runs.get()
            speech.listener.onStart("a text from before")
            stays(1500, "only the text that is being said counts") { WakeWord.isListening() && wake.runs.get() == runs }
        }
    }

    /** Android drops an engine for good when it is updated or stopped by force. Nobody should have to restart the app for that. */
    @Test fun anEngineThatWasUpdatedIsStartedAgain() {
        val engines = CopyOnWriteArrayList<FakeSpeech>()
        val starting = CopyOnWriteArrayList<TextToSpeech.OnInitListener>()
        NativeMedia.speechEngine = { c, ready -> FakeSpeech(c) { if (engines.isEmpty()) ready.onInit(it) else starting += ready }.also { engines += it } }
        whileListening { _, _ ->
            engines[0].speaksTheLanguage = false
            assertFalse("a language it does not have", speak().getBoolean("ok")); assertEquals("is no reason to start another", 1, engines.size)
            engines[0].speaksTheLanguage = true
            engines[0].gone = true
            val said = speak("Good morning")
            assertTrue("$said", said.getBoolean("ok"))
            val job = said.getJSONObject("payload").getString("job_id")
            assertEquals(2, engines.size); assertEquals("queued", speechStatus().getString("state"))
            assertFalse("one at a time", speak("And another").getBoolean("ok"))
            onMain { starting[0].onInit(TextToSpeech.SUCCESS) }
            eventually(what = "it is said once the engine is ready") { engines[1].jobs.toList() == listOf(job) }
            assertFalse(WakeWord.isListening())
            engines[1].speaking = false; engines[1].listener.onDone(job)
            assertEquals("completed", speechStatus().getString("state"))
            eventually(3000, "it listens again") { WakeWord.isListening() }

            engines[1].gone = true
            assertTrue(speak().getBoolean("ok")); assertTrue(command("speech.stop").getBoolean("ok"))
            onMain { starting[1].onInit(TextToSpeech.SUCCESS) }
            stays(500, "stopped before it was ready") { engines[2].jobs.isEmpty() && WakeWord.isListening() }

            engines[2].gone = true
            assertTrue(speak().getBoolean("ok"))
            onMain { starting[2].onInit(TextToSpeech.ERROR) }
            eventually(what = "it does not start") { speechStatus().getString("state") == "unavailable" }
            assertFalse("not yet", speak().getBoolean("ok"))
            onMain { starting[3].onInit(TextToSpeech.SUCCESS) }   // asked for by the text that was refused
            assertTrue("later it does", speak().getBoolean("ok")); assertEquals(1, engines[4].jobs.size)
            engines[4].speaking = false

            engines[4].gone = true
            NativeMedia.speechEngine = { c, ready -> FakeSpeech(c) { ready.onInit(TextToSpeech.ERROR) } }   // no engine is left
            val lost = speak().getJSONObject("payload").getString("job_id")
            eventually(what = "Muse is told") { lost in com.chaquo.python.Python.getInstance().getModule("androidtv.service").callAttr("invoke", "events.list", "{}").toString() }
            assertEquals("unavailable", speechStatus().getString("state"))
        }
    }

    /** The end of the first text comes late, or while the second is being said. Only the end of the second counts. */
    @Test fun aNewerTextKeepsListeningPaused() {
        whileItCanSpeak { speech, _ ->
            assertTrue(speak().getBoolean("ok"))
            Thread.sleep(700)
            speech.speaking = false; speech.listener.onDone(speech.jobs[0])   // over, but not yet long enough
            assertTrue(speak("And another").getBoolean("ok"))
            speech.listener.onStart(speech.jobs[1]); speech.listener.onStop(speech.jobs[0], true)
            stays(2500, "the second is still being said") { !WakeWord.isListening() && wake.runs.get() == 1 }
            // A third that the engine refuses leaves the second one speaking.
            speech.refuses = true
            assertFalse(speak("Too much").getBoolean("ok"))
            stays(1500, "it still speaks") { !WakeWord.isListening() && wake.runs.get() == 1 }
            speech.speaking = false; speech.listener.onDone(speech.jobs[1])
            eventually(3000) { wake.runs.get() == 2 && WakeWord.isListening() }
        }
    }

    @Test fun theEndOfTheServiceEndsTheSpeechPause() {
        whileItCanSpeak { speech, _ ->
            assertTrue(speak().getBoolean("ok"))
            onMain { GadgetService.stop(context) }
            eventually(10000) { GadgetService.foregroundTypeForTest() < 0 && DeviceBridge.current == null }
            speech.speaking = true   // an engine that does not even stop
            onMain { WakeWord.setEnabled(context, true) }
            eventually(15000, "service running") { GadgetService.foregroundTypeForTest() >= 0 }
            connection("connected")
            eventually(10000, "nothing is left of the pause") { WakeWord.isListening() }
            stays(1500, "and it stays so") { WakeWord.isListening() && wake.runs.get() == 2 }
        }
    }

    @Test fun speakingLeavesAWakeCallAlone() {
        whileItCanSpeak { speech, _ ->
            wakeUp(); say(READY)
            eventually { CallSession.state == "listening" }
            assertTrue(speak().getBoolean("ok"))
            stays(1500, "the call goes on") { CallSession.state == "listening" && captures.single().isActive() && wake.stops.get() == 0 }
            say(over("remote_end"))
            eventually(what = "after it, the speech still counts") { !CallSession.isActive() && captures.none { it.isActive() } }
            stays(1500, "paused") { !WakeWord.isListening() && wake.runs.get() == 1 }
            speech.speaking = false
            eventually(3000) { wake.runs.get() == 2 && WakeWord.isListening() }
            // It ends during the call: then nothing is left to wait for.
            wakeUp(); say(READY)
            assertTrue(speak().getBoolean("ok")); speech.speaking = false
            stays(1500, "the call goes on") { CallSession.isActive() && captures.last().isActive() }
            say(over("remote_end"))
            eventually { WakeWord.isListening() }
            assertEquals("the same run", 2, wake.runs.get())
        }
    }

    private fun speechStatus() = command("speech.status").getJSONObject("payload")

    /** Says [text] with the device's own engine, or skips the test where none speaks English. */
    private fun speakForReal(text: String) {
        val end = SystemClock.elapsedRealtime() + 20_000
        while (speechStatus().getString("state") == "initializing" && SystemClock.elapsedRealtime() < end) Thread.sleep(100)
        val answer = command("speech.say", JSONObject().put("text", text).put("language", "en-US"))
        assumeTrue("no text-to-speech engine with an English voice here", answer.getBoolean("ok"))
    }

    /** The runs so far. An engine that takes long to begin is listened to until it does. */
    private fun pausedOnceItSpeaks(): Int {
        eventually(60_000, "it speaks") { speechStatus().getString("state") == "speaking" }
        eventually(1000, "paused once it speaks") { !WakeWord.isListening() }
        return wake.runs.get()
    }

    /** The device's own engine says that it speaks for as long as the sound lasts. */
    @Test fun listeningIsPausedForAsLongAsTheRealEngineSpeaks() {
        whileListening { _, _ ->
            speakForReal("One two three four five six seven eight nine ten.")
            val runs = pausedOnceItSpeaks()
            val started = SystemClock.elapsedRealtime()
            while (speechStatus().getString("state") == "speaking" && SystemClock.elapsedRealtime() - started < 30_000) {
                assertFalse("it listens while it speaks, after ${SystemClock.elapsedRealtime() - started} ms", WakeWord.isListening() || wake.runs.get() > runs)
                Thread.sleep(20)
            }
            assertEquals("completed", speechStatus().getString("state"))
            assertTrue("it has really spoken", SystemClock.elapsedRealtime() - started > 1500)
            eventually(3000) { wake.runs.get() == runs + 1 && WakeWord.isListening() }
        }
    }

    @Test fun listeningResumesWhenTheRealEngineIsKilled() {
        whileListening { _, _ ->
            // Far longer than this test. In words: an engine can need a minute to work out how 200 numbers are read.
            speakForReal("One two three four five six seven eight nine ten. ".repeat(10).trim())
            val runs = pausedOnceItSpeaks()
            stays(1500, "paused") { !WakeWord.isListening() && wake.runs.get() == runs }
            shell("am force-stop ${speechStatus().getString("engine")}")
            eventually(5000, "it listens again") { wake.runs.get() == runs + 1 && WakeWord.isListening() }
            assertEquals("the engine told nothing", "speaking", speechStatus().getString("state"))
            // Android has dropped the engine now, as it does after an update of it. A text is lost when the engine ends in the middle
            // of it, and the store may be updating it right now: what counts is that a later one is said.
            val end = SystemClock.elapsedRealtime() + 150_000
            do {
                command("speech.say", JSONObject().put("text", "One two three.").put("language", "en-US"))
                val next = SystemClock.elapsedRealtime() + 45_000
                while (speechStatus().getString("state") != "completed" && SystemClock.elapsedRealtime() < next) Thread.sleep(200)
            } while (speechStatus().getString("state") != "completed" && SystemClock.elapsedRealtime() < end)
            assertEquals("it speaks again", "completed", speechStatus().getString("state"))
        }
    }

    // ---- What the app plays ----

    /** A silent file in the workspace, which is where Muse's media comes from. */
    private val mediaFiles = mutableListOf<File>()
    private fun quietFile(name: String, seconds: Int): String {
        File(context.filesDir, "workspace").apply { mkdirs() }.resolve(name).also { mediaFiles += it }.writeBytes(Wav.encode(ByteArray(48000 * seconds), 24000))
        return name
    }

    private fun play(url: String, vararg queue: String) =
        command("media.play", JSONObject().put("url", url).put("queue", JSONArray(queue.toList()))).getBoolean("ok")

    private fun mediaState() = command("media.status").getJSONObject("payload").getString("state")

    @Test fun mediaThatMusePlaysDoesNotWakeIt() = whileListening { _, _ ->
        val file = quietFile("long.wav", seconds = 8)
        assertTrue(command("media.play", JSONObject().put("url", file)).getBoolean("ok"))
        assertFalse("paused before the first sound", WakeWord.isListening())
        eventually(1000, "the sign changes once the microphone is closed") { WakeWord.sign() == WakeWord.Sign.PAUSED }
        eventually { mediaState() == "playing" }
        stays(1500, "as long as it plays") { !WakeWord.isListening() && wake.runs.get() == 1 }
        val paused = SystemClock.elapsedRealtime()
        command("media.control", JSONObject().put("action", "pause"))
        eventually(3000, "it listens again") { WakeWord.isListening() }
        assertTrue("not at once", SystemClock.elapsedRealtime() - paused > 700)
    }

    @Test fun everyWayOutOfPlayingResumesListening() = whileListening { _, _ ->
        assertTrue(play(quietFile("long.wav", 8)))
        eventually { mediaState() == "playing" }
        assertTrue(command("media.control", JSONObject().put("action", "stop")).getBoolean("ok"))
        eventually(4000, "stop resumes") { WakeWord.isListening() }
        assertTrue(play(quietFile("short.wav", 1)))
        assertFalse(WakeWord.isListening())
        eventually(4000, "the end of the file resumes") { WakeWord.isListening() }
        File(context.filesDir, "workspace/broken.wav").also { mediaFiles += it }.writeBytes(ByteArray(2000) { 7 })
        assertTrue(play("broken.wav"))
        eventually(4000, "an error resumes") { mediaState() == "error" && WakeWord.isListening() }
    }

    @Test fun theNextItemInTheQueueKeepsItPaused() = whileListening { _, _ ->
        assertTrue(play(quietFile("one.wav", 1), quietFile("two.wav", 1)))
        val end = SystemClock.elapsedRealtime() + 8000
        while (mediaState() != "ended") {
            assertTrue("not over in time", SystemClock.elapsedRealtime() < end)
            assertFalse("it listens while the queue plays", WakeWord.isListening())
            assertEquals("it never listened between the two", 1, wake.runs.get())
            Thread.sleep(10)
        }
        assertEquals(1, wake.runs.get())
        eventually(4000, "it listens after the last") { WakeWord.isListening() }
    }

    /** The media session, the remote control and the system's controls call the player itself. */
    @Test fun playbackThatTheSystemResumesPausesListening() = whileListening { _, _ ->
        assertTrue(play(quietFile("long.wav", 8)))
        command("media.control", JSONObject().put("action", "pause"))
        eventually(4000, "it listens again") { WakeWord.isListening() }
        onMain { DeviceBridge.current!!.media.player.play() }
        eventually(1000, "it stops listening") { !WakeWord.isListening() }
        stays(1500, "as long as it plays") { !WakeWord.isListening() }
    }

    @Test fun stoppingTheServiceWhileMediaPlaysLeavesNoPause() = whileListening { _, _ ->
        assertTrue(play(quietFile("long.wav", 8)))
        eventually { mediaState() == "playing" }
        assertFalse("it is paused to begin with", WakeWord.isListening())
        // The player's own screen came up over the app; the service can only start again from a screen that is in front.
        command("screen.clear")
        eventually(5000, "the app is in front again") { inFront() is ControlActivity }
        onMain { GadgetService.stop(context) }
        eventually(10000) { GadgetService.foregroundTypeForTest() < 0 && DeviceBridge.current == null }
        onMain { WakeWord.setEnabled(context, true) }
        eventually(15000, "service running") { GadgetService.foregroundTypeForTest() >= 0 }
        connection("connected")
        eventually(10000, "nothing is left of the pause") { WakeWord.isListening() }
    }

    // ---- The call that Hey Muse starts ----

    private fun say(vararg events: String) { events.forEach { wake.say.add(it) } }

    private fun home() {
        shell("input keyevent KEYCODE_HOME")
        eventually(10000, "the launcher is in front") { inFront() == null }
    }

    private fun screen(): CallActivity? = (inFront() as? CallActivity)?.takeIf { !it.isFinishing }

    /** The words were heard and the call begins. On a TV its screen comes up by itself. */
    private fun wakeUp() {
        say(WAKE, """{"type":"state","state":"connecting"}""")
        eventually(what = "the wake call") { CallSession.isActive() && CallSession.origin == "wake" }
        if (isTv) eventually(10000, "the call screen") { screen() != null }
    }

    /** The call screen, opened by the user where no wake opens it. */
    private fun callScreen(from: Activity): CallActivity {
        if (!isTv) onMain { from.startActivity(Intent(context, CallActivity::class.java)) }
        eventually(10000, "the call screen") { screen() != null }
        return screen()!!
    }

    /** Runs a manual call; [onStart] is called when its microphone opens. */
    private fun manualCalls(onStart: () -> Unit = {}): FakeCall = FakeCall().also { call ->
        CallSession.engine = call
        CallSession.audioFactory = { app ->
            CallAudio(app, object : CaptureSource {
                private val inner = WavCapture(silence())
                override val sampleRate = 24000
                override fun start(): Boolean { onStart(); return inner.start() }
                override fun read(into: ShortArray) = inner.read(into)
                override fun stop() = inner.stop()
            }).also { extra += it }
        }
    }

    @Test fun aWakeOpensTheCallScreenOnATv() {
        assumeTrue("a phone shows a notification", isTv)
        context.getSharedPreferences(CallActivity.PREFS, Context.MODE_PRIVATE).edit().remove(CallActivity.NOTICE_KEY).commit()
        whileListening { _, current ->
            val app = current()
            eventually { badge() != null }
            home()
            wakeUp()
            val screen = screen()!!
            eventually { text(screen, "call_status") == "Connecting…" }
            assertTrue("above the app's own task, not in it", screen.taskId != app.taskId)
            assertNull("the switch has explained it already", screen.noticeDialog)
            eventually(what = "the screen is the sign now") { badge() == null }
            eventually { onMain { screen.currentFocus?.tag } == "call_hangup" }
            assertEquals("the same run and microphone", 1, wake.runs.get()); assertTrue(captures.single().isActive())
            assertFalse(WakeWord.isListening()); assertEquals(WakeWord.Sign.LISTENING, WakeWord.sign())
        }
    }

    @Test fun aWakeOnAPhoneShowsTheCallNotificationWithoutOpeningAScreen() {
        assumeFalse("a TV opens the screen", isTv)
        CallSession.screenWaitMs = 300   // the TV's rule is not for a phone
        whileListening { _, _ ->
            home()
            wakeUp()
            eventually { callNotification() != null && notification(LISTENING) == null }
            assertEquals(listOf("Hang up"), callNotification()!!.actions.map { it.title.toString() })
            stays(1500, "the call goes on without a screen") { inFront() == null && hasMicType() && CallSession.isActive() }
            callNotification()!!.actions.single().actionIntent.send()
            eventually(2000) { CallSession.state == "ended" }
            assertEquals("hung_up", CallSession.endReason)
            eventually { WakeWord.isListening() && notification(LISTENING) != null && callNotification() == null }
            assertTrue(hasMicType()); assertEquals(1, wake.runs.get()); assertTrue(WakeWord.enabled(context))
        }
    }

    @Test fun wakeCallTranscriptAndStateReachTheScreen() {
        val tone = File(context.cacheDir, "wake-tone.wav").also { f ->
            val pcm = ByteArray(48000 * 20)
            for (i in 0 until pcm.size / 2) { val v = if (i / 25 % 2 == 0) 8000 else -8000; pcm[2 * i] = v.toByte(); pcm[2 * i + 1] = (v shr 8).toByte() }
            f.writeBytes(Wav.encode(pcm, 24000))
        }
        WakeWord.audioFactory = { app -> CallAudio(app, WavCapture(tone)).also { captures += it } }
        whileListening { _, current ->
            assertEquals("no call, no level", 0f, CallSession.level())
            wakeUp()
            val screen = callScreen(current())
            eventually { text(screen, "call_status") == "Connecting…" && text(screen, "call_transcript") == "What Muse says will appear here." }
            say(READY)
            eventually { text(screen, "call_status") == "Listening" }
            eventually(what = "the level is the microphone's") { CallSession.level() > 0.1f && onMain { screen.window.decorView.findViewWithTag<android.widget.ProgressBar>("call_level").progress } > 10 }
            say("""{"type":"response","response_id":"r1"}""", """{"type":"transcript","response_id":"r1","text":"Hello "}""", """{"type":"transcript","response_id":"r1","text":"there"}""")
            eventually { text(screen, "call_transcript") == "Hello there" }
            say("""{"type":"working","working":true}""")
            eventually { text(screen, "call_status") == "Thinking…" }
            val audio = captures.single()
            eventually(what = "what is played shows") { audio.write(ByteArray(1920)); text(screen, "call_status") == "Muse is speaking" }
            say("""{"type":"working","working":false}""")
            eventually { text(screen, "call_status") == "Listening" }
            say(over("remote_end"))
            eventually { text(screen, "call_status") == "Call ended" && text(screen, "call_message") == "Muse ended the call" }
            assertEquals("Hello there", text(screen, "call_transcript"))
            eventually { WakeWord.isListening() && !CallSession.isActive() }
            assertEquals("the call is over, so its level is too", 0f, CallSession.level())
            // The next one starts afresh, on the same screen.
            say(WAKE)
            eventually { text(screen, "call_status") == "Connecting…" && text(screen, "call_transcript") == "What Muse says will appear here." && text(screen, "call_message") == "" }
            onMain { screen.finish() }
        }
    }

    @Test fun hangUpEndsTheWakeCallAndListeningResumes() {
        wake.ending = CountDownLatch(1)   // Python takes a while to end it at Muse
        whileListening { _, current ->
            wakeUp()
            val screen = callScreen(current())
            say(READY)
            eventually { text(screen, "call_status") == "Listening" }
            onMain { CallSession.hangUp(); CallSession.hangUp() }
            assertEquals("at once", "ended", CallSession.state)
            eventually { text(screen, "call_status") == "Call ended" }
            assertEquals("", text(screen, "call_message"))
            if (isTv) eventually(what = "the microphone is still on and the call is not, so the sign is back") { badge() != null }
            eventually { wake.hangUps.get() >= 1 }
            assertTrue("the engine winds down", CallSession.isActive())
            assertFalse("no second call meanwhile", CallSession.start(context))
            say("""{"type":"transcript","response_id":"late","text":"too late"}""")
            wake.ending!!.countDown()
            eventually { !CallSession.isActive() && WakeWord.isListening() }
            assertEquals("hung_up", CallSession.endReason); assertEquals("Call ended", CallSession.endMessage); assertEquals("", CallSession.transcript)
            val asked = wake.hangUps.get()
            CallSession.hangUp()
            stays(400, "a hang-up after the end does nothing") { WakeWord.isListening() && wake.hangUps.get() == asked }
            assertEquals("the run went on", 1, wake.runs.get()); assertEquals(0, wake.stops.get())
            wake.ending = null
            say(WAKE)
            eventually(what = "the next wake is a new call") { CallSession.state == "connecting" }
            stays(400, "which the old hang-up does not reach") { CallSession.state == "connecting" }
            onMain { screen.finish() }
        }
    }

    @Test fun hangingUpAWakeCallKeepsTheSameMicrophoneOpen() {
        val mics = CopyOnWriteArrayList<MicCapture>()
        WakeWord.audioFactory = { app -> MicCapture(app, shared = true).let { mic -> mics += mic; CallAudio(app, mic).also { captures += it } } }
        whileListening { _, _ ->
            eventually { openRecordings() == 1 }
            val record = mics.single().recordForTest!!
            fun same(what: String) {
                assertSame(what, record, mics.single().recordForTest)
                assertEquals(what, android.media.AudioRecord.RECORDSTATE_RECORDING, record.recordingState)
                assertEquals(what, 1, openRecordings())
            }
            wakeUp(); say(READY)
            eventually { CallSession.state == "listening" }
            same("during the call")
            CallSession.hangUp()
            stays(300, "while it ends") { mics.single().recordForTest === record && openRecordings() == 1 }
            eventually { WakeWord.isListening() && !CallSession.isActive() }
            same("after the call")
        }
    }

    @Test fun tvLeavingAWakeCallHangsUpAndListeningResumes() {
        assumeTrue("a phone's call goes on", isTv)
        whileListening { _, _ ->
            home(); wakeUp()
            val screen = screen()!!
            say(READY); eventually { CallSession.state == "listening" }
            shell("input keyevent KEYCODE_HOME")
            eventually(3000, "leaving hangs up") { CallSession.state == "ended" }
            assertEquals("left_screen", CallSession.endReason)
            eventually { WakeWord.isListening() && badge() != null && !CallSession.isActive() }
            assertEquals(1, wake.runs.get()); assertTrue(captures.single().isActive())
            eventually(what = "nothing of it stays behind") { screen.isDestroyed }
        }
    }

    @Test fun manualCallPausesListening() {
        val openAtStart = CopyOnWriteArrayList<Boolean>()
        val call = manualCalls { openAtStart += captures.any { it.isActive() } }
        whileListening { _, _ ->
            assertTrue(CallSession.start(context))
            assertEquals("manual", CallSession.origin)
            eventually { call.runs.get() == 1 }
            assertEquals("the listening microphone was closed before the call's opened", listOf(false), openAtStart)
            assertFalse(WakeWord.isListening()); assertTrue(WakeWord.isArmed())
            connection("reconnecting"); connection("connected")
            stays(500, "one microphone") { wake.runs.get() == 1 && extra.single().isActive() }
            CallSession.hangUp()
            eventually { !CallSession.isActive() && wake.runs.get() == 2 && WakeWord.isListening() }
            assertFalse(extra.single().isActive())
        }
    }

    /** The end of one call lets Hey Muse go on, and the next one pauses it again: in this order, however close they are. */
    @Test fun aRedialRightAfterTheEndKeepsHeyMusePaused() {
        val rounds = 20
        val openAtStart = CopyOnWriteArrayList<Boolean>()
        manualCalls { openAtStart += captures.any { it.isActive() } }
        val runs = AtomicInteger()
        val hangUps = java.util.concurrent.Semaphore(0)
        CallSession.engine = object : CallEngine {
            override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
                runs.incrementAndGet(); hangUps.tryAcquire(20, TimeUnit.SECONDS)
                return JSONObject().put("ok", true).put("reason", "hung_up")
            }
            override fun runVideo(audio: CallAudio, video: CallVideo, listener: CallListener, optionsJson: String) = run(audio, listener, optionsJson)
            override fun hangUp(): Boolean { hangUps.release(); return true }
        }
        whileListening { _, _ ->
            repeat(rounds) { round ->
                // No pause between the tries: the new call is dialled the moment the last one is over.
                val end = SystemClock.elapsedRealtime() + 5000
                while (!CallSession.start(context)) assertTrue("round $round", SystemClock.elapsedRealtime() < end)
                eventually { runs.get() == round + 1 }
                stays(100, "round $round: one microphone") { captures.none { it.isActive() } }
                CallSession.hangUp()
            }
            assertEquals(List(rounds) { false }, openAtStart)
            eventually { !CallSession.isActive() && WakeWord.isListening() }
        }
    }

    @Test fun noSpeechWakeCallEndsQuietly() {
        CallActivity.closeMs = 600; CallActivity.errorCloseMs = 60_000   // no error, so it does not wait for that
        whileListening { _, current ->
            wakeUp()
            val screen = callScreen(current())
            say(READY, over("no_speech"))
            eventually { text(screen, "call_message") == "No speech heard" }
            assertEquals("Call ended", text(screen, "call_status")); assertEquals("no_speech", CallSession.endReason)
            eventually { WakeWord.isListening() }
            if (isTv) eventually { screen.isDestroyed } else onMain { screen.finish() }
        }
    }

    @Test fun aManualCallDuringAWakeCallIsRefused() {
        whileListening { _, current ->
            wakeUp(); say(READY)
            eventually { CallSession.state == "listening" }
            val call = manualCalls()
            CallSession.engine = object : CallEngine by call { override fun hangUp() = wake.hangUp() }
            assertFalse(CallSession.start(context))
            val screen = callScreen(current())
            assertFalse("Call is off", onMain { screen.window.decorView.findViewWithTag<View>("call_dial").isEnabled })
            stays(400, "the wake call goes on") { CallSession.state == "listening" && CallSession.origin == "wake" && call.runs.get() == 0 && captures.single().isActive() }
            say(over("remote_end"))
            eventually { WakeWord.isListening() }
            CallSession.engine = call
            assertTrue("and then it can", CallSession.start(context))
            eventually { call.runs.get() == 1 && captures.none { it.isActive() } }
            onMain { screen.finish() }
        }
    }

    @Test fun aWakeLosesToAManualCallThatIsStarting() {
        wake.late = CountDownLatch(1)
        val call = manualCalls()
        whileListening { _, _ ->
            val old = wake.listener!!
            assertTrue(CallSession.start(context))
            Thread { old.onEvent(WAKE); old.onEvent(READY) }.apply { start(); join() }   // heard just before it was told to stop
            stays(500, "the manual call waits for the microphone") { CallSession.origin == "manual" && CallSession.state == "connecting" && call.runs.get() == 0 }
            wake.late!!.countDown()
            eventually { call.runs.get() == 1 }
            assertEquals("manual", CallSession.origin); assertEquals("connecting", CallSession.state)
            // The same before Hey Muse has been told at all: its call is ended, and no other is touched.
            wake.late = null
            WakeWord.resume(WakeWord.CALL)
            eventually { WakeWord.isListening() }
            say(WAKE)
            eventually(what = "the run that lost ends") { wake.stops.get() == 2 }
            assertTrue("the manual call goes on", CallSession.origin == "manual" && CallSession.state == "connecting" && call.release.count == 1L)
            eventually(what = "and it listens again") { WakeWord.isListening() && wake.runs.get() == 3 }
            assertNull("no screen of its own", screen())
        }
    }

    @Test fun aRunThatDiesMidCallEndsTheCallOnce() {
        WakeWord.retryDelayMs = 50
        val ends = AtomicInteger()
        whileListening { _, _ ->
            var last = ""
            val observer = { val now = CallSession.state; if (now == "ended" && last != "ended") ends.incrementAndGet(); last = now }
            CallSession.observe(observer)
            try {
                // Python says why, and the run ends right after it.
                wakeUp(); say(failed("Microphone stopped"))
                eventually { CallSession.state == "ended" }
                wake.results.add(failure("AudioStopped"))
                eventually { wake.runs.get() == 2 && WakeWord.isListening() }
                assertEquals("error", CallSession.endReason); assertEquals("Microphone stopped", CallSession.endMessage); assertEquals(1, ends.get())
                // It ends without a word.
                wakeUp(); say(READY); eventually { CallSession.state == "listening" }
                wake.results.add(failure("AudioStopped"))
                eventually { CallSession.state == "ended" && !CallSession.isActive() }
                assertEquals("error", CallSession.endReason); assertEquals("Something went wrong", CallSession.endMessage)
                eventually { wake.runs.get() == 3 && WakeWord.isListening() }
                assertEquals("once for each call", 2, ends.get())
            } finally { CallSession.unobserve(observer) }
        }
    }

    @Test fun aFailedManualCallResumesListening() {
        whileListening { _, _ ->
            var round = 1
            fun resumed(how: String, message: String) {
                eventually(what = "$how ends the call") { !CallSession.isActive() }
                assertEquals(how, message, CallSession.endMessage)
                eventually(what = "$how resumes") { wake.runs.get() == round + 1 && WakeWord.isListening() }
                round++
            }
            manualCalls()
            CallSession.engine = object : CallEngine {
                override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject = throw IllegalStateException("x")
                override fun runVideo(audio: CallAudio, video: CallVideo, listener: CallListener, optionsJson: String) = run(audio, listener, optionsJson)
                override fun hangUp() = true
            }
            assertTrue(CallSession.start(context)); resumed("an engine that throws", "Something went wrong")
            CallSession.audioFactory = { throw IllegalStateException("x") }
            assertTrue(CallSession.start(context)); resumed("no audio", "Something went wrong")
            CallSession.audioFactory = { app -> CallAudio(app, object : CaptureSource {
                override val sampleRate = 24000
                override fun start() = false
                override fun read(into: ShortArray) = -1
                override fun stop() {}
            }) }
            assertTrue(CallSession.start(context)); resumed("a microphone that cannot open", "Couldn't start the microphone or speaker")
            // Hung up while it still waits for Hey Muse to let go.
            val call = manualCalls()
            wake.late = CountDownLatch(1)
            assertTrue(CallSession.start(context)); CallSession.hangUp()
            assertEquals("ended", CallSession.state)
            wake.late!!.countDown()
            resumed("a hang-up at once", "Call ended")
            assertEquals(0, call.runs.get())
            // Refused before it began: nothing was paused, so nothing starts again.
            CallSession.permissionCheck = { false }
            assertFalse(CallSession.start(context))
            CallSession.permissionCheck = { true }
            stays(300, "a refused call leaves it alone") { wake.runs.get() == round && WakeWord.isListening() }
        }
    }

    /** Right after a start the run may still be loading Python's module, which nothing can interrupt; on a slow TV that takes seconds. */
    @Test fun aManualCallWaitsWhileHeyMuseIsStillLoading() {
        wake.late = CountDownLatch(1)
        val call = manualCalls()
        whileListening { _, _ ->
            assertTrue(CallSession.start(context))
            stays(3000, "it shows that it connects") { CallSession.state == "connecting" && call.runs.get() == 0 && extra.isEmpty() }
            wake.late!!.countDown()
            eventually { call.runs.get() == 1 && extra.single().isActive() }
            CallSession.hangUp()
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
        }
    }

    @Test fun aHangUpEndsTheWaitForHeyMuseAtOnce() {
        wake.late = CountDownLatch(1)
        val call = manualCalls()
        whileListening { _, _ ->
            assertTrue(CallSession.start(context))
            stays(300, "it waits") { CallSession.state == "connecting" }
            CallSession.hangUp()
            eventually(1000, "the wait is over") { !CallSession.isActive() }
            assertEquals("hung_up", CallSession.endReason); assertEquals("Call ended", CallSession.endMessage)
            // The old run is still there, so the next call waits for it in its turn.
            assertTrue(CallSession.start(context))
            stays(300, "it waits again") { CallSession.state == "connecting" && call.runs.get() == 0 && extra.isEmpty() }
            wake.late!!.countDown()
            eventually { call.runs.get() == 1 }
            CallSession.hangUp()
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
            assertEquals("the first call never began", 1, call.runs.get())
        }
    }

    /** Python would refuse the call as long as the listening run has not returned. */
    @Test fun aManualCallGivesUpWhenListeningDoesNotEnd() {
        CallSession.releaseMs = 1000
        wake.late = CountDownLatch(1)
        val call = manualCalls()
        whileListening { _, _ ->
            val asked = SystemClock.elapsedRealtime()
            assertTrue(CallSession.start(context))
            eventually(4000) { CallSession.state == "ended" }
            assertTrue("it waits, but not for long", SystemClock.elapsedRealtime() - asked in 1000..2500)
            assertEquals("error", CallSession.endReason); assertEquals("Couldn't start the microphone or speaker", CallSession.endMessage)
            eventually { !CallSession.isActive() }
            assertEquals("no second microphone", 0, extra.size); assertEquals(0, call.runs.get())
            stays(300, "the old run is still there") { wake.runs.get() == 1 }
            wake.late!!.countDown()
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
        }
    }

    private fun pictureThreads() = Thread.getAllStackTraces().keys.count { it.name == "call-video" && it.isAlive }

    /** As a voice call does. The picture is there from the start of the wait, for the screen to put its surface on. */
    @Test fun aVideoCallPausesHeyMuse() {
        wake.late = CountDownLatch(1)
        val call = manualCalls()
        whileListening { _, _ ->
            assertTrue(CallSession.start(context, video = true))
            eventually(what = "the picture") { CallSession.picture != null }
            val picture = CallSession.picture
            stays(1000, "it waits for Hey Muse") { CallSession.state == "connecting" && call.runs.get() == 0 && extra.isEmpty() && CallSession.picture === picture }
            assertTrue(CallSession.isVideo); assertEquals("manual", CallSession.origin); assertFalse(WakeWord.isListening())
            wake.late!!.countDown()
            eventually { call.runs.get() == 1 && extra.single().isActive() }
            assertSame("the same one", picture, call.video)
            stays(300, "one microphone") { captures.none { it.isActive() } && wake.runs.get() == 1 }
            CallSession.hangUp()
            eventually { !CallSession.isActive() && wake.runs.get() == 2 && WakeWord.isListening() }
            assertNull(CallSession.picture); assertEquals(0, pictureThreads())

            // Hey Muse does not let go in time, then the user does not wait: the engine never runs, and nothing is left.
            for ((how, message) in listOf("gives up" to "Couldn't start the microphone or speaker", "hang-up" to "Call ended")) {
                val runs = wake.runs.get()
                CallSession.releaseMs = if (how == "gives up") 700 else 60_000
                wake.late = CountDownLatch(1)
                assertTrue(CallSession.start(context, video = true))
                eventually(what = "$how: the picture") { CallSession.picture != null }
                if (how == "hang-up") CallSession.hangUp()
                eventually(3000, how) { !CallSession.isActive() }
                assertEquals(how, message, CallSession.endMessage)
                assertEquals("$how: never ran", 1, call.runs.get())
                assertNull(how, CallSession.picture); assertEquals("$how: closed", 0, pictureThreads())
                wake.late!!.countDown()
                eventually(what = "$how: it listens again") { wake.runs.get() == runs + 1 && WakeWord.isListening() }
            }
        }
    }

    /** A call dialled on the screen that a wake opened makes the screen the user's, also when no key or touch reached it, as with a screen reader. */
    @Test fun aCallDialledOnTheWakesScreenKeepsItOpen() {
        assumeTrue("a phone opens none", isTv)
        CallActivity.closeMs = 5000   // the press has to come before that, also on a slow machine
        val longer = CallActivity.closeMs + 1000
        context.getSharedPreferences(CallActivity.PREFS, Context.MODE_PRIVATE).edit().putBoolean(CallActivity.NOTICE_KEY, true).commit()
        CallSession.videoCheck = { JSONObject().put("ok", true).put("error", "") }
        for (tag in listOf("call_video", "call_dial")) {
            val call = manualCalls()
            CallSession.engine = object : CallEngine by call { override fun hangUp(): Boolean { wake.hangUp(); return call.hangUp() } }
            whileListening { _, _ ->
                home(); wakeUp()
                val screen = screen()!!
                say(over("remote_end"))
                eventually(what = "the $tag button") { onMain { screen.window.decorView.findViewWithTag<View>(tag)?.let { it.isShown && it.isEnabled } ?: false } }
                click(screen, tag)
                eventually(what = "the user's call") { call.runs.get() == 1 && CallSession.origin == "manual" }
                stays(longer, "it stays under the call") { screen() === screen && CallSession.isLive() }
                CallSession.hangUp()
                eventually { !CallSession.isActive() }
                stays(longer, "and after it") { screen() === screen }
                onMain { screen.finish() }
            }
            onMain { GadgetService.stop(context); WakeWord.setEnabled(context, false) }
            eventually(10000) { GadgetService.foregroundTypeForTest() < 0 && wake.going.get() == 0 }
        }
    }

    // ---- What else can happen during that call ----

    /** Ends a wake call that is going on with [act], and checks that it ended once, as [reason], and at once although the run returns late. */
    private fun endedBy(reason: String, message: String, act: () -> Unit) {
        wakeUp(); say(READY)
        eventually { CallSession.state == "listening" }
        val audio = captures.last()
        wake.late = CountDownLatch(1)
        act()
        eventually(3000, "$reason ends the call") { CallSession.state == "ended" && !audio.isActive() }
        assertEquals(reason, CallSession.endReason); assertEquals(message, CallSession.endMessage)
        assertTrue("Python still ends it at Muse", CallSession.isActive())
        assertFalse(CallSession.start(context))
        wake.late!!.countDown(); wake.late = null
        eventually { !CallSession.isActive() }
        assertEquals("the run's end changes nothing", reason, CallSession.endReason); assertEquals(message, CallSession.endMessage)
    }

    @Test fun whateverStopsListeningEndsTheWakeCall() {
        whileListening { _, _ ->
            endedBy("stopped", "Call ended") { onMain { WakeWord.setEnabled(context, false) } }
            onMain { (screen() ?: inFront())!!.finish() }
        }
        whileListening { _, _ ->
            endedBy("mic_lost", "Microphone disconnected") {
                Hardware.micOverride = false
                instrumentation.runOnMainSync { WakeWord.deviceCallback.onAudioDevicesRemoved(emptyArray()); CallSession.deviceCallback.onAudioDevicesRemoved(emptyArray()) }
            }
            Hardware.micOverride = true
            instrumentation.runOnMainSync { WakeWord.deviceCallback.onAudioDevicesAdded(emptyArray()) }
            eventually { WakeWord.isListening() }
            endedBy("service_stopped", "Call ended because the service stopped") { onMain { GadgetService.stop(context) } }
            assertFalse(WakeWord.isArmed())
        }
    }

    @Test fun aTvThatGoesToSleepEndsTheWakeCall() {
        assumeTrue("a phone's call goes on", isTv)
        whileListening { _, _ ->
            home(); wakeUp(); say(READY)
            eventually { CallSession.state == "listening" }
            shell("input keyevent KEYCODE_SLEEP")
            eventually(10000, "asleep") { !interactive() }
            eventually(3000) { CallSession.state == "ended" && !CallSession.isActive() && captures.single().let { !it.isActive() } }
            assertEquals("Call ended", CallSession.endMessage)
            shell("input keyevent KEYCODE_WAKEUP")
            eventually(10000) { interactive() && WakeWord.isListening() }
            assertNull("its screen is gone", screen())
        }
    }

    /** The call has its own connection, so it goes on as a manual one does. */
    @Test fun aServiceThatReconnectsLeavesTheWakeCallAlone() {
        whileListening { _, _ ->
            wakeUp(); say(READY)
            eventually { CallSession.state == "listening" }
            connection("reconnecting")
            stays(500, "the call goes on") { CallSession.state == "listening" && captures.single().isActive() }
            say(over("remote_end"))
            eventually(what = "then it waits for the connection") { CallSession.endReason == "remote_end" && !captures.single().isActive() && WakeWord.sign() == WakeWord.Sign.PAUSED }
            connection("connected")
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
        }
    }

    /** A call goes before voice notes and dictation, also the one that Hey Muse started. */
    @Test fun whoAsksForTheMicrophoneDuringAWakeCallDoesNotGetIt() {
        whileListening { _, _ ->
            wakeUp(); say(READY)
            eventually { CallSession.state == "listening" }
            val told = LinkedBlockingQueue<Boolean>()
            onMain { WakeWord.pause("x") { told += it } }
            assertEquals("the microphone is in use", false, told.poll(5, TimeUnit.SECONDS))
            assertTrue(CallSession.state == "listening" && captures.single().isActive())
            onMain { WakeWord.pause("y") { told += it } }
            say(over("remote_end"))   // while that one waits
            assertEquals("free after the call", true, told.poll(5, TimeUnit.SECONDS))
            assertTrue(captures.none { it.isActive() })
            WakeWord.resume("x"); WakeWord.resume("y")
            eventually { wake.runs.get() == 2 && WakeWord.isListening() }
        }
    }

    @Test fun aLateEventOfAnOldRunDoesNotTouchANewerCall() {
        whileListening { _, _ ->
            val old = wake.listener!!
            wakeUp()
            connection("reconnecting"); say(over("remote_end"))
            eventually { WakeWord.awaitReleased(10) }
            connection("connected")
            eventually { WakeWord.isListening() && wake.runs.get() == 2 }
            wakeUp(); say(READY)
            eventually { CallSession.state == "listening" }
            for (late in listOf("""{"type":"transcript","response_id":"r","text":"old"}""", over("remote_end"), failed("Microphone stopped"), """{"type":"listening"}""", WAKE)) old.onEvent(late)
            stays(300, "the call goes on") { CallSession.state == "listening" && CallSession.isActive() && CallSession.transcript == "" && !WakeWord.isListening() }
        }
    }

    /** The flow says when a call is over before the next one can begin; should it not, the first one is over with the second wake. */
    @Test fun aSecondWakeEndsTheCallOfTheFirst() {
        whileListening { _, _ ->
            wakeUp(); say(READY, """{"type":"transcript","response_id":"r1","text":"First"}""")
            eventually { CallSession.state == "listening" && CallSession.transcript == "First" }
            say(WAKE)
            eventually(what = "the second call") { CallSession.state == "connecting" && CallSession.transcript == "" }
            say(over("remote_end"))
            eventually(what = "it ends") { !CallSession.isActive() && CallSession.endReason == "remote_end" && WakeWord.isListening() }
            assertEquals("the same run", 1, wake.runs.get())
        }
    }

    /** The system's audio service can hang. Who asks the speaker then waits for it, and nobody else: not the screens, and not a hang-up. */
    @Test fun aSpeakerThatHangsHoldsUpNothingElse() {
        whileListening { _, _ ->
            wakeUp(); say(READY)
            eventually { CallSession.state == "listening" }
            val speaker = CallAudio::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(captures.single())!!
            val held = CountDownLatch(1); val free = CountDownLatch(1)
            val holder = Thread { synchronized(speaker) { held.countDown(); free.await(20, TimeUnit.SECONDS) } }.apply { start() }
            assertTrue(held.await(5, TimeUnit.SECONDS))
            val event = Thread { wake.listener!!.onEvent("""{"type":"working","working":true}""") }.apply { start() }
            try {
                eventually(what = "the event waits for it") {
                    event.state == Thread.State.BLOCKED && Thread.getAllStackTraces().values.any { stack -> stack.any { it.methodName == "pendingPlayback" } }
                }
                val done = CountDownLatch(1)
                android.os.Handler(Looper.getMainLooper()).post { WakeWord.sign(); CallSession.isLive(); CallSession.hangUp(); done.countDown() }
                assertTrue("the main thread waits for the speaker", done.await(2, TimeUnit.SECONDS))
                assertEquals("ended", CallSession.state)
            } finally { free.countDown(); holder.join(); event.join() }
            eventually { !CallSession.isActive() && WakeWord.isListening() }
            assertEquals("the late event changes nothing", "hung_up", CallSession.endReason)
        }
    }

    // ---- The TV's call screen ----

    @Test fun wakeCallScreenClosesItselfAfterTheCall() {
        assumeTrue("a phone opens none", isTv)
        CallActivity.closeMs = 1200; CallActivity.errorCloseMs = 2500
        whileListening { _, _ ->
            home(); wakeUp()
            var screen = screen()!!
            say(over("remote_end"))
            eventually { text(screen, "call_message") == "Muse ended the call" }
            var ended = CallSession.endedAt
            eventually(what = "it closes") { screen.isFinishing }
            assertTrue("not before its time", SystemClock.elapsedRealtime() - ended >= 1200)
            eventually(what = "what was on the screen is back") { screen.isDestroyed && inFront() == null }
            // An error stays longer.
            wakeUp(); screen = screen()!!
            say(failed("Not connected to Muse"))
            eventually { text(screen, "call_message") == "Not connected to Muse. Start the service first." }
            ended = CallSession.endedAt
            eventually(what = "it closes") { screen.isFinishing }
            assertTrue("time to read it", SystemClock.elapsedRealtime() - ended >= 2500)
            eventually { inFront() == null }
            // A new call takes the screen over, and the old one's time no longer counts.
            wakeUp(); screen = screen()!!
            say(over("remote_end")); eventually { CallSession.state == "ended" && WakeWord.isListening() }
            say(WAKE, READY)
            eventually { text(screen, "call_status") == "Listening" }
            stays(1800, "the new call keeps it") { screen() === screen && CallSession.state == "listening" }
            say(over("remote_end"))
            eventually(what = "and then it closes") { screen.isDestroyed && inFront() == null }
        }
    }

    @Test fun aKeyPressKeepsTheWakeCallScreenOpen() {
        assumeTrue("a phone opens none", isTv)
        CallActivity.closeMs = 1000
        whileListening { _, _ ->
            home(); wakeUp(); say(READY)
            val screen = screen()!!
            eventually { text(screen, "call_status") == "Listening" }
            key(screen)
            onMain { screen.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)) }
            say(over("remote_end"))
            eventually { CallSession.state == "ended" }
            onMain { screen.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, 1)); screen.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN)) }
            eventually(what = "a press during the call does not count, nor does the rest of it after the end") { screen.isDestroyed }
            wakeUp()
            val next = screen()!!
            say(over("remote_end"))
            eventually { CallSession.state == "ended" }
            key(next)
            stays(1500, "somebody is there") { screen() === next }
            onMain { next.recreate() }
            eventually { screen() != null && screen() !== next }
            val recreated = screen()!!
            stays(1500, "also after it was rebuilt") { screen() === recreated }
            onMain { recreated.finish() }
        }
    }

    /** Who hangs up wants back what was on. */
    @Test fun hangingUpAWakeCallOnATvLetsItsScreenClose() {
        assumeTrue("a phone opens none", isTv)
        CallActivity.closeMs = 1000
        whileListening { _, _ ->
            home()
            try {
                for (how in listOf("remote", "touch")) {
                    wakeUp(); say(READY)
                    val screen = screen()!!
                    eventually { text(screen, "call_status") == "Listening" }
                    if (how == "remote") {
                        instrumentation.setInTouchMode(false)
                        eventually(what = "Hang up has the focus") { onMain { screen.hasWindowFocus() && screen.currentFocus?.tag == "call_hangup" } }
                        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                    } else touch(screen, view(screen, "call_hangup")!!)
                    eventually(2000, "$how hangs up") { CallSession.state == "ended" }
                    assertEquals("hung_up", CallSession.endReason)
                    val ended = CallSession.endedAt
                    eventually(what = "$how: it closes") { screen.isFinishing }
                    assertTrue("$how: not before its time", SystemClock.elapsedRealtime() - ended >= 1000)
                    eventually(what = "$how: what was on is back") { screen.isDestroyed && inFront() == null }
                    eventually { WakeWord.isListening() && !CallSession.isActive() }
                }
            } finally { instrumentation.setInTouchMode(false) }
        }
    }

    /** The screen waits for the card, and the key that closes the card does not keep the screen. */
    @Test fun aWakesScreenClosesAfterItsCard() {
        assumeTrue("a phone opens none", isTv)
        CallActivity.closeMs = 1000
        whileListening { _, current ->
            wakeUp(); say(READY)
            val screen = screen()!!
            eventually { CallSession.state == "listening" }
            muse("screen.show", """{"text":"hello"}""")
            eventually(what = "the card") { view(screen, "call_card") != null }
            say(over("remote_end"))
            eventually { CallSession.state == "ended" }
            key(screen)
            stays(2000, "it waits for the card") { screen() === screen && view(screen, "call_card") != null }
            shell("input keyevent KEYCODE_BACK")
            eventually(1000, "then it closes") { screen.isFinishing }
            eventually(what = "what was on the screen is back") { screen.isDestroyed && inFront() === current() }
        }
    }

    /** Hey Muse listens under the card that a call has left, so the next call can start there. Each has its own sign. */
    @Test fun aWakeUnderACardShowsTheCallsSign() {
        assumeTrue("a phone opens none", isTv)
        CallActivity.closeMs = 500
        whileListening { _, _ ->
            wakeUp(); say(READY)
            val screen = screen()!!
            eventually { CallSession.state == "listening" }
            muse("screen.show", """{"text":"hello"}""")
            eventually(what = "the call's sign") { view(screen, "call_card_sign") != null && shown(screen, "call_card_sign") && badge() == null }
            repeat(2) {
                say(over("remote_end"))
                eventually(what = "Hey Muse's sign") { !shown(screen, "call_card_sign") && badge() != null }
                say(WAKE, READY)
                eventually(what = "the call's sign is back") { CallSession.isLive() && shown(screen, "call_card_sign") && badge() == null }
                stays(700, "the same card and screen") { screen() === screen && view(screen, "call_card") != null && CallSession.isLive() }
            }
            say(over("remote_end"))
            eventually { CallSession.state == "ended" }
            muse("screen.clear")
            eventually(what = "it closes") { screen.isDestroyed }
        }
    }

    /** There is one card at a time: the one that was on when the words were heard goes when the call brings another. */
    @Test fun aCardInAWakeCallTakesThePlaceOfTheOneUnderIt() {
        assumeTrue("a phone opens none", isTv)
        CallActivity.closeMs = 500
        whileListening { _, current ->
            muse("screen.show", """{"text":"the old one"}""")
            eventually(what = "the old card") { inFront() is DisplayActivity }
            val old = inFront()!!
            wakeUp(); say(READY)
            val screen = screen()!!
            eventually { CallSession.state == "listening" }
            assertFalse("a call alone leaves it", old.isFinishing)
            muse("screen.show", """{"text":"the new one"}""")
            eventually(what = "the new card") { view(screen, "call_card") != null }
            eventually(what = "the old one is gone") { old.isDestroyed }
            assertEquals("the new one's state", "rendered", command("screen.status").getJSONObject("payload").getString("state"))
            say(over("remote_end"))
            eventually { CallSession.state == "ended" }
            muse("screen.clear")
            eventually(what = "the app is back, without a card") { inFront() === current() }
        }
    }

    @Test fun aTvWakeCallWithoutItsScreenIsHungUp() {
        assumeTrue("a phone needs none", isTv)
        CallSession.screenWaitMs = 1000
        val asked = AtomicInteger()
        whileListening { _, _ ->
            home()
            CallActivity.openScreen = { _, _ -> asked.incrementAndGet() }   // the system does not show it
            say(WAKE, READY)
            eventually { CallSession.state == "listening" && asked.get() == 1 }
            assertNotNull("the sign stays until there is a screen", badge())
            eventually(3000) { CallSession.state == "ended" }
            assertEquals("no_screen", CallSession.endReason)
            eventually { WakeWord.isListening() && !CallSession.isActive() }
            // With its screen it goes on.
            CallActivity.openScreen = savedOpen
            wakeUp(); say(READY)
            eventually { CallSession.state == "listening" }
            stays(1500, "it has its screen") { CallSession.state == "listening" }
        }
    }

    /** Up to Android 9 the system holds a screen back for about 5 s when Home was pressed just before. */
    @Test fun aScreenThatIsHeldBackForAWhileStillCarriesTheWakeCall() {
        assumeTrue("a phone needs none", isTv)
        whileListening { _, _ ->
            home()
            CallActivity.openScreen = { app, intent -> android.os.Handler(Looper.getMainLooper()).postDelayed({ savedOpen(app, intent) }, 5500) }
            say(WAKE, READY)
            eventually { CallSession.state == "listening" }
            val asked = SystemClock.elapsedRealtime()
            eventually(10000, "the call screen") { assertEquals("listening", CallSession.state); screen() != null }
            stays(maxOf(500, asked + savedWait + 500 - SystemClock.elapsedRealtime()), "the call goes on") { CallSession.state == "listening" }
        }
    }

    /** The app listens, and over it is a call screen that another window covers: it is paused, and still started. */
    private fun withCoveredCallScreen(body: (ActivityScenario<CallActivity>, CallActivity) -> Unit) {
        startService()
        withActivity(ControlActivity::class.java) { _, _ ->
            onMain { WakeWord.setEnabled(context, true) }
            eventually(15000, "listening") { WakeWord.isListening() }
            withActivity(CallActivity::class.java) { scenario, current ->
                val screen = current()
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
                body(scenario, screen)
            }
        }
    }

    /** Takes away the window that [withCoveredCallScreen] put over the screen; it belongs to the test library, in another process. */
    private fun uncover() {
        val done = CountDownLatch(1)
        context.sendOrderedBroadcast(Intent("androidx.test.core.app.InstrumentationActivityInvoker.FINISH_EMPTY_ACTIVITIES"), null,
            object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = done.countDown() }, null, 0, null, null)
        assertTrue(done.await(10, TimeUnit.SECONDS))
    }

    /** A call that the user starts on [screen] ends when they leave it. */
    private fun callEndsWith(screen: CallActivity) {
        val call = manualCalls()
        assertSame(screen, screen())
        assertTrue(CallSession.start(context))
        eventually { call.runs.get() == 1 }
        home()
        eventually(5000, "leaving the screen ends the call") { CallSession.state == "ended" }
        assertEquals("left_screen", CallSession.endReason)
        eventually { !extra.last().isActive() && WakeWord.isListening() }
    }

    /** No screen came for the wake, and the covered one is in front again before it was ever stopped: it gets no start, only a resume. */
    @Test fun aCoveredCallScreenThatComesBackCarriesTheWakeCall() {
        assumeTrue("a phone opens none", isTv)
        CallSession.screenWaitMs = 2500
        CallActivity.openScreen = { _, _ -> }   // the system does not show it
        withCoveredCallScreen { scenario, screen ->
            say(WAKE, READY)
            eventually { CallSession.state == "listening" }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            repeat(2) {
                stays(3000, "the call has a screen") { CallSession.state == "listening" && screen() === screen }
                say(over("remote_end"))
                eventually { !CallSession.isActive() && WakeWord.isListening() }
                if (it == 0) { say(WAKE, READY); eventually(what = "the next one") { CallSession.state == "listening" } }
            }
            callEndsWith(screen)
        }
    }

    /** The wake's screen comes up over the covered one and goes again, and the covered one is never stopped: before that, or after it. */
    @Test fun aCallEndsWithTheScreenThatCameBackFromUnderTheWakes() {
        assumeTrue("needs a TV whose screens can be see-through", isTv && Build.VERSION.SDK_INT >= 30)
        val stopped = CopyOnWriteArrayList<Activity>()
        val watcher = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: android.os.Bundle?) {
                if (activity is CallActivity && activity.intent.hasExtra("by_wake")) activity.setTranslucent(true)   // so what is under it is not stopped
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) { stopped += activity }
            override fun onActivitySaveInstanceState(activity: Activity, out: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        for (backFirst in listOf(false, true)) {
            (context.applicationContext as android.app.Application).registerActivityLifecycleCallbacks(watcher)
            try {
                withCoveredCallScreen { _, screen ->
                    wakeUp(); say(READY)
                    val its = screen()!!
                    assertTrue(its !== screen)
                    eventually { CallSession.state == "listening" }
                    if (backFirst) {
                        uncover()
                        onMain { its.finish() }   // as Back does: the one under it is in front before this one stops
                        eventually { screen() === screen && its in stopped }
                        stays(500, "the call is on the screen in front") { CallSession.state == "listening" }
                        say(over("remote_end"))
                    } else {
                        onMain { its.finish() }
                        eventually { its in stopped && CallSession.state == "ended" }
                        assertEquals("left_screen", CallSession.endReason)
                        uncover()
                        eventually { screen() === screen }
                    }
                    eventually { !CallSession.isActive() && WakeWord.isListening() }
                    assertFalse("it was never stopped", screen in stopped)
                    callEndsWith(screen)
                }
            } finally { (context.applicationContext as android.app.Application).unregisterActivityLifecycleCallbacks(watcher) }
            onMain { GadgetService.stop(context); WakeWord.setEnabled(context, false) }
            eventually(10000) { GadgetService.foregroundTypeForTest() < 0 }
            CallSession.engine = WakeCalls()
        }
    }

    @Test fun aRecreatedCallScreenKeepsTheWakeCallAndItsTimer() {
        CallActivity.closeMs = 3000
        whileListening { _, current ->
            wakeUp()
            val first = callScreen(current())
            say(READY, """{"type":"transcript","response_id":"r1","text":"Still here"}""")
            eventually { text(first, "call_transcript") == "Still here" }
            onMain { first.recreate() }
            eventually { screen().let { it != null && it !== first } }
            val second = screen()!!
            eventually { text(second, "call_status") == "Listening" && text(second, "call_transcript") == "Still here" }
            stays(300, "the call goes on") { CallSession.state == "listening" && wake.hangUps.get() == 0 }
            if (!isTv) { onMain { second.finish() }; return@whileListening }
            say(over("remote_end"))
            eventually { CallSession.state == "ended" }
            val ended = CallSession.endedAt
            Thread.sleep(maxOf(0, ended + 1500 - SystemClock.elapsedRealtime()))   // half of its time
            onMain { second.recreate() }
            eventually { screen().let { it != null && it !== second } }
            val third = screen()!!
            eventually { third.isFinishing }
            assertTrue("the time went on: ${SystemClock.elapsedRealtime() - ended} ms", SystemClock.elapsedRealtime() - ended in 3000..4200)
        }
    }

    /** A call screen that was in front before the wake stops only after the new one has come up: that is not leaving the call. */
    @Test fun aCallScreenThatStopsLateDoesNotEndTheWakeCall() {
        assumeTrue("a phone opens none", isTv)
        startService()
        withActivity(ControlActivity::class.java) { _, _ ->
            onMain { WakeWord.setEnabled(context, true) }
            eventually(15000, "listening") { WakeWord.isListening() }
            withActivity(CallActivity::class.java) { scenario, current ->
                val old = current()
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)   // covered, and still started
                wakeUp(); say(READY)
                val screen = screen()!!
                assertTrue(screen !== old)
                eventually(10000, "the old one stops") { scenario.state == androidx.lifecycle.Lifecycle.State.CREATED }
                stays(700, "the call goes on") { CallSession.state == "listening" && screen() === screen }
            }
        }
    }

    /** The user is on the call screen already: the call shows there, and the screen is theirs, so it stays. */
    @Test fun aWakeUsesTheCallScreenThatIsInFront() {
        assumeTrue("a phone opens none", isTv)
        CallActivity.closeMs = 500
        CallActivity.openScreen = { _, _ -> throw AssertionError("a second screen") }
        startService()
        withActivity(SettingsActivity::class.java) { _, _ -> onMain { WakeWord.setEnabled(context, true) } }
        withActivity(CallActivity::class.java) { _, current ->
            val screen = current()
            eventually(15000, "listening") { WakeWord.isListening() }
            assertNotNull("no call yet, so the sign shows", badge())
            say(WAKE, READY)
            eventually { text(screen, "call_status") == "Listening" && badge() == null }
            say(over("remote_end"))
            eventually { text(screen, "call_status") == "Call ended" && badge() != null }
            stays(1000, "it stays") { screen() === screen }
        }
    }


    // ---- The TV's sign ----

    private fun badge(): View? = onMain { WakeBadge.view?.takeIf { it.isAttachedToWindow } }

    @Test fun tvShowsTheBadgeWhileListening() {
        assumeTrue("only a TV shows the sign", isTv)
        whileListening { _, _ ->
            eventually { badge() != null }
            val sign = badge() as TextView
            assertEquals(LISTENING, onMain { sign.text.toString() })
            assertFalse("it never takes the focus", onMain { sign.hasWindowFocus() })
            WakeWord.pause("x")
            eventually { badge() == null }
            WakeWord.resume("x")
            eventually { badge() != null }
            onMain { WakeWord.setEnabled(context, false) }
            eventually(1000) { badge() == null }
        }
    }

    @Test fun tvLosingTheOverlayStopsListening() {
        assumeTrue("only a TV needs the overlay", isTv)
        WakeWord.watchMs = 100
        whileListening { _, _ ->
            eventually { badge() != null }
            overlay(false)
            eventually(3000) { !captures.single().isActive() && !WakeWord.isArmed() && badge() == null }
            assertTrue(WakeWord.enabled(context))
        }
    }

    @Test fun theMicrophoneStaysClosedWhenTheSignCannotShow() {
        assumeTrue("only a TV needs the overlay", isTv)
        WakeWord.watchMs = 600_000   // the regular check does not get there first
        whileListening { _, _ ->
            WakeWord.pause("x")
            eventually { badge() == null && WakeWord.awaitReleased(100) }
            overlay(false)
            WakeWord.resume("x")
            eventually { !WakeWord.isArmed() }
            assertTrue(WakeWord.awaitReleased(3000))
            assertEquals("the engine never ran", 1, wake.runs.get())
            assertTrue("and no microphone opened", captures.drop(1).all { it.stopReason != "capture_failed" && it.readFrame() == null && !it.isActive() })
        }
    }

    @Test fun aPhoneShowsNoBadge() {
        assumeFalse(isTv)
        whileListening { _, _ -> stays(300, "the notification is the sign") { badge() == null } }
    }

    // ---- CallAudio's listening and call phases ----

    /** Holds audio focus as a player does, through the call every API level has; counts the losses. */
    @Suppress("DEPRECATION")
    private inner class Player : AudioManager.OnAudioFocusChangeListener {
        private val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val losses = AtomicInteger()
        override fun onAudioFocusChange(change: Int) { if (change < 0) losses.incrementAndGet() }
        fun play() = assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, manager.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN))
        fun stop() { manager.abandonAudioFocus(this) }
    }

    private fun listening(capture: CaptureSource = WavCapture(silence())): CallAudio =
        CallAudio(context, capture).also { extra += it; assertTrue("startListening", it.startListening()) }

    private fun assertCaptures(audio: CallAudio, what: String) {
        audio.clearCapture()
        eventually(2000, what) { audio.readFrame()?.size == 1920 }
    }

    @Test fun listeningDoesNotTakeAudioFocus() {
        withActivity(ControlActivity::class.java) { _, _ ->   // Android 15 grants focus only to an app on the screen
            val player = Player()
            player.play()
            try {
                val audio = listening()
                assertCaptures(audio, "listening")
                assertEquals("no speaker while listening", -1, audio.write(ByteArray(1920)))
                stays(500, "the player keeps its focus") { player.losses.get() == 0 }
                assertTrue(audio.beginCall())
                eventually(3000, "a call takes the focus") { player.losses.get() == 1 }
            } finally { player.stop() }
        }
    }

    @Test fun heyMuseDoesNotTakeAudioFocus() {
        whileListening { _, _ ->
            WakeWord.pause("x"); eventually { !WakeWord.isListening() }
            val player = Player()
            player.play()
            try {
                WakeWord.resume("x")
                eventually { WakeWord.isListening() }
                assertFalse(focusStack(), focusStack().contains("CallAudio"))
                stays(500, "the player keeps its focus") { player.losses.get() == 0 }
            } finally { player.stop() }
        }
    }

    /** Who holds or waits for the audio focus, from the system. */
    private fun focusStack(): String = shell("dumpsys audio").substringAfter("Audio Focus stack entries").substringBefore("\n\n").substringBefore("Notify on duck")

    /** The system grants the focus after the call has ended: it is given back all the same, or whatever was playing stays paused. */
    @Test fun focusGrantedAfterTheEndIsGivenBack() {
        withActivity(ControlActivity::class.java) { _, _ ->
            val player = Player()
            player.play()
            try {
                val call = CallAudio(context, WavCapture(silence())).also { extra += it }
                call.beforeFocus = { call.close() }   // hung up right after dialling
                assertFalse(call.start())
                assertFalse("a manual call: " + focusStack(), focusStack().contains("CallAudio"))
                val audio = listening()
                audio.beforeFocus = { audio.endCall() }
                assertFalse(audio.beginCall())
                assertFalse("a wake call: " + focusStack(), focusStack().contains("CallAudio"))
                assertCaptures(audio, "listening goes on")
                audio.beforeFocus = {}
                assertTrue(audio.beginCall())
                assertTrue("a call does take it: " + focusStack(), focusStack().contains("CallAudio"))
                audio.endCall()
                assertFalse(focusStack(), focusStack().contains("CallAudio"))
                audio.beforeFocus = { audio.close() }
                assertFalse(audio.beginCall())
                assertFalse("the service stopped: " + focusStack(), focusStack().contains("CallAudio"))
            } finally { player.stop() }
        }
    }

    @Test fun listeningCaptureIsNotPrivacySensitive() {
        val capture = MicCapture(context, shared = true)
        val opened = capture.start()
        try {
            assertTrue("the microphone opens", opened)
            val record = capture.recordForTest!!
            if (Build.VERSION.SDK_INT >= 30) {
                assertFalse("other apps may record meanwhile", record.isPrivacySensitive)
                assertEquals("echo cancelling for the call that reuses it", MediaRecorder.AudioSource.VOICE_COMMUNICATION, record.audioSource)
            } else assertEquals(MediaRecorder.AudioSource.VOICE_RECOGNITION, record.audioSource)
        } finally { capture.stop() }
        if (Build.VERSION.SDK_INT >= 30) {
            val call = MicCapture(context)
            try { assertTrue(call.start()); assertTrue("a manual call stays private", call.recordForTest!!.isPrivacySensitive) } finally { call.stop() }
        }
        // What Hey Muse really opens.
        WakeWord.audioFactory = savedFactory
        whileListening { _, _ ->
            eventually { openRecordings() == 1 }
            val config = (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).activeRecordingConfigurations.single()
            assertEquals(if (Build.VERSION.SDK_INT >= 30) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION, config.clientAudioSource)
        }
    }

    @Test fun wakeCallPhaseEndsOnFocusLossButCaptureContinues() {
        withActivity(ControlActivity::class.java) { _, _ ->
            val audio = listening()
            assertTrue(audio.beginCall())
            assertTrue(audio.write(ByteArray(1920)) >= 0)
            val player = Player()
            player.play()
            try {
                eventually(3000, "the call phase ends") { audio.write(ByteArray(2)) == -1 }
                assertTrue("the microphone goes on", audio.isActive()); assertNull(audio.stopReason)
                assertCaptures(audio, "capture after the loss")
                audio.endCall()
                assertTrue(audio.isActive())
            } finally { player.stop() }
        }
    }

    @Test fun beginAndEndCallTwiceOnOneCallAudio() {
        val starts = AtomicInteger()
        val audio = listening(object : CaptureSource {
            private val inner = WavCapture(silence())
            override val sampleRate = 24000
            override fun start(): Boolean { starts.incrementAndGet(); return inner.start() }
            override fun read(into: ShortArray) = inner.read(into)
            override fun stop() = inner.stop()
        })
        repeat(2) {
            assertTrue("call ${it + 1} begins", audio.beginCall())
            assertFalse("one call at a time", audio.beginCall())
            var pending = 0
            repeat(6) { pending = audio.write(ByteArray(1920)); assertTrue("write $pending", pending > 0); Thread.sleep(40) }
            eventually(2000, "it is played") { audio.pendingPlayback() == 0 }
            audio.endCall()
            assertEquals(-1, audio.write(ByteArray(1920)))
            assertEquals(0, audio.pendingPlayback())
            assertCaptures(audio, "capture after call ${it + 1}")
        }
        assertTrue(audio.playbackBytes >= 12 * 1920)
        assertEquals("the microphone was opened once", 1, starts.get())
        audio.close()
        assertFalse(audio.isActive()); assertEquals("closed", audio.stopReason); assertFalse(audio.beginCall())
    }

    @Test fun endCallIsSafeWithoutACall() {
        val audio = listening()
        audio.endCall(); audio.endCall()
        assertTrue(audio.isActive())
        audio.close()
        assertFalse("closed audio begins no call", audio.beginCall())
        audio.endCall()
        // A manual call has its speaker for its whole life: the phase calls do not touch it.
        val manual = CallAudio(context, WavCapture(silence())).also { extra += it }
        assertTrue(manual.start())
        assertFalse(manual.beginCall()); manual.endCall()
        assertTrue(manual.write(ByteArray(1920)) >= 0); assertTrue(manual.isActive())
    }

    @Test fun captureFailureWhileListeningEndsEverything() {
        val audio = listening(object : CaptureSource {
            override val sampleRate = 24000
            override fun start() = true
            override fun read(into: ShortArray): Int { Thread.sleep(200); return -6 }
            override fun stop() {}
        })
        assertTrue(audio.beginCall())
        eventually(2000) { !audio.isActive() }
        assertEquals("capture_failed", audio.stopReason)
        assertEquals(-1, audio.write(ByteArray(1920)))
        audio.endCall()
    }

    /** Python's import lock can be held for seconds; a stop must not wait for it, because the microphone closes after it. */
    @Test fun aStopWhilePythonLoadsTheFlowReturnsAtOnce() {
        Startup.ensurePython(context)
        val builtins = Python.getInstance().builtins
        val scope = builtins.callAttr("dict")
        builtins.callAttr("exec", """
            import sys, threading, importlib, importlib._bootstrap as boot
            NAME = 'androidtv.wake'
            flow = importlib.import_module(NAME)
            held, go = threading.Event(), threading.Event()
            def hold():
                with boot._ModuleLockManager(NAME):
                    sys.modules.pop(NAME)
                    held.set(); go.wait(20)
                    sys.modules[NAME] = flow
        """.trimIndent(), scope)
        fun python(expression: String) = builtins.callAttr("eval", expression, scope)
        val holder = Thread { python("hold()") }.apply { start() }
        val audio = listening()
        val runner = Thread { PythonWakeEngine.run(audio, { }, "{}") }
        val took = LinkedBlockingQueue<Long>()
        try {
            eventually(what = "the lock is held") { python("held.is_set()").toBoolean() }
            runner.start()
            eventually(what = "the run waits for it") { runner.stackTrace.any { it.methodName.startsWith("getModule") } }
            Thread { val start = SystemClock.elapsedRealtime(); PythonWakeEngine.stop(); took += SystemClock.elapsedRealtime() - start }.start()
            val millis = took.poll(3, TimeUnit.SECONDS)
            assertTrue("stop took ${millis ?: "over 3000"} ms", millis != null && millis < 500)
        } finally {
            python("go.set()"); holder.join(5000)
            audio.close(); runner.join(10000)
        }
        assertFalse("the run ended with its audio", runner.isAlive)
    }

    /**
     * A wake call belongs to the listening run, so [PythonCallEngine] has never run it, and must end it all the same. The packaged
     * flow, with a detector that hears the words when told and a connection check that gets no answer: nothing goes to the network.
     */
    @Test fun thePackagedCallEngineHangsUpACallItNeverRan() {
        Startup.ensurePython(context)
        val builtins = Python.getInstance().builtins
        val scope = builtins.callAttr("dict")
        builtins.callAttr("exec", """
            import threading
            from musegadget import wakeword
            from androidtv import service, voice, wake
            heard, go = threading.Event(), threading.Event()
            class Detector:
                def __init__(self, **options): pass
                def reset(self): pass
                def close(self): pass
                def feed(self, pcm):
                    if not heard.is_set(): return False
                    heard.clear()
                    return True
            saved = wakeword.WakeWordDetector, service.with_session
            wakeword.WakeWordDetector = Detector
            service.with_session = lambda fn, timeout: go.wait(20)
            def restore():
                go.set()
                wakeword.WakeWordDetector, service.with_session = saved
        """.trimIndent(), scope)
        fun python(expression: String) = builtins.callAttr("eval", expression, scope)
        val events = CopyOnWriteArrayList<JSONObject>()
        fun said(type: String) = events.count { it.getString("type") == type }
        val audio = listening()
        val runner = Thread { PythonWakeEngine.run(audio, { events += JSONObject(it) }, "{}") }
        try {
            assertFalse("nothing runs", PythonCallEngine.hangUp())
            runner.start()
            eventually(20000, "listening") { said("listening") == 1 }
            assertFalse("no call yet", PythonCallEngine.hangUp())
            python("heard.set()")
            eventually(what = "the call") { said("wake") == 1 && said("state") == 1 }
            assertTrue(PythonCallEngine.hangUp())
            eventually(what = "it listens again, in the same run") { said("listening") == 2 }
            assertEquals("hung_up", events.single { it.getString("type") == "call_ended" }.getString("reason"))
            assertFalse("the call is over", PythonCallEngine.hangUp())
        } finally {
            python("restore()"); PythonWakeEngine.stop(); audio.close(); runner.join(5000)
        }
        assertFalse("the run ended", runner.isAlive)
    }

    /** One round against the packaged Python wake flow: the interface, not the recognition. */
    @Test fun thePackagedEngineListensAndStops() {
        val status = PythonWakeEngine.status()
        assertTrue(status.toString(), status.getBoolean("ok"))
        val audio = listening()
        val events = CopyOnWriteArrayList<String>()
        val result = arrayOfNulls<JSONObject>(1)
        val runner = Thread {
            result[0] = PythonWakeEngine.run(audio, { events += JSONObject(it).getString("type") }, """{"sensitivity":"default","full_duplex":false}""")
        }.apply { start() }
        eventually(10000) { events.contains("listening") }
        assertTrue(PythonWakeEngine.stop())
        audio.close()
        runner.join(5000)
        assertEquals("stopped", result[0]?.optString("reason"))
        assertFalse("nothing to stop any more", PythonWakeEngine.stop())
    }
}

/** API 29 calls live here: the test runner reflects over the test class, which must load on API 24. */
@androidx.annotation.RequiresApi(29)
private object Modern10 {
    fun anySilenced(context: Context): Boolean =
        (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).activeRecordingConfigurations.any { it.isClientSilenced }
}
