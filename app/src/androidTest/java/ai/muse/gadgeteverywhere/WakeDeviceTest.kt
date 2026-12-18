package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.View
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
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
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
        @Volatile private var stopped = false

        override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
            mostGoing = maxOf(mostGoing, going.incrementAndGet())
            try {
                stopped = false
                this.audio = audio; this.listener = listener; options = JSONObject(optionsJson)
                runs.incrementAndGet()
                listener.onEvent("""{"type":"listening"}""")
                while (!stopped) {
                    results.poll(5, TimeUnit.MILLISECONDS)?.let { return it }
                    if (!audio.isActive()) { if (!stopped) Thread.sleep(50); break }
                }
                late?.await(20, TimeUnit.SECONDS)
                return if (stopped) JSONObject().put("ok", true).put("reason", "stopped") else failure("AudioStopped")
            } finally { going.decrementAndGet() }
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
        const val NEEDS_MIC = "Voice calls and voice notes need a microphone (USB headset)."
        const val NEEDS_OVERLAY = "On a TV, Hey Muse shows a small sign while it listens. Allow Display over other apps first."
        const val NEEDS_NOTIFICATIONS = "Hey Muse shows a notification while it listens. Allow notifications first."
        const val STOPPED_LINE = "Listening stopped. Turn Hey Muse off and on to start it again."
        const val DISCLOSURE = "Hey Muse is experimental. Measured on synthetic voices, it wakes by mistake about 0.3 to 1.4 times an hour " +
            "(low to high sensitivity); real voices haven't been measured. Each wake starts a call that sends audio to Muse, and a call " +
            "that hears no speech in its first 5 seconds ends. It also ends a call that's going on in the Muse app. " +
            "The microphone stays on while listening."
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
    private val savedNotifications = GadgetService.notificationCheck
    private val savedTyped = GadgetService.startForegroundTyped
    private val savedRequest = SettingsActivity.requestMic
    private val savedRecorder = ChatPage.recorderFactory
    private val savedSender = ChatClient.sender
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
        GadgetService.notificationCheck = { true }
        ChatClient.sender = Sender(); onMain { ChatModel.reset() }
        WakeWord.engine = wake
        WakeWord.audioFactory = { app -> CallAudio(app, WavCapture(silence())).also { captures += it } }
    }

    @After fun tearDown() {
        wake.late?.countDown()
        onMain {
            WakeWord.setEnabled(context, false)
            WakeWord.resume(WakeWord.VOICE_NOTE); WakeWord.resume(WakeWord.DICTATION)
            CallSession.hangUp()
            GadgetService.stop(context)
        }
        eventually(10000) { GadgetService.foregroundTypeForTest() < 0 }
        eventually { wake.going.get() == 0 }
        assertTrue("listening was released", WakeWord.awaitReleased(3000))
        assertTrue("never two listening runs at once", wake.mostGoing <= 1)
        assertFalse("status() is never asked on the main thread", wake.statusOnMain)
        pushState?.let { service().put("_update", it) }
        captures.forEach { it.close() }; extra.forEach { it.close() }
        WakeWord.engine = savedEngine; WakeWord.audioFactory = savedFactory
        WakeWord.retryDelayMs = savedRetry; WakeWord.steadyMs = savedSteady; WakeWord.watchMs = savedWatch
        CallSession.permissionCheck = savedCheck; CallSession.engine = savedCallEngine; CallSession.audioFactory = savedCallAudio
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
    private fun hasMicType() = Build.VERSION.SDK_INT < 30 || GadgetService.foregroundTypeForTest() and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
    private fun noMicType() = Build.VERSION.SDK_INT < 30 || GadgetService.foregroundTypeForTest() and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE == 0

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

    @Test fun refusedPermissionLeavesTheSwitchOff() {
        CallSession.permissionCheck = { false }
        SettingsActivity.requestMic = { a ->
            a.onRequestPermissionsResult(SettingsActivity.REQUEST_MIC, arrayOf(Manifest.permission.RECORD_AUDIO), intArrayOf(PackageManager.PERMISSION_DENIED))
        }
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_word") }
            click(current(), "wake_word")
            eventually { text(current(), "wake_line") == "Hey Muse needs microphone permission." }
            assertFalse(checked(current()))
            assertFalse(WakeWord.enabled(context))
            // Granted in the system's settings meanwhile, and taken away again with the switch on.
            val screen = current()
            fun refresh() = instrumentation.runOnMainSync { screen.deviceCallback.onAudioDevicesAdded(emptyArray()) }
            CallSession.permissionCheck = { true }; refresh()
            assertFalse(shown(current(), "wake_line"))
            writeSwitch(true); CallSession.permissionCheck = { false }; refresh()
            assertTrue(shown(current(), "wake_line") && text(current(), "wake_line") == "Hey Muse needs microphone permission.")
        }
    }

    @Test fun tvNeedsOverlayToTurnOn() {
        assumeTrue("only a TV needs the overlay", isTv)
        disclosureSeen(false)
        overlay(false)
        withActivity(SettingsActivity::class.java) { scenario, current ->
            eventually { shown(current(), "wake_word") }
            assertEquals(NEEDS_OVERLAY, text(current(), "wake_line"))
            assertTrue(shown(current(), "wake_overlay"))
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
        GadgetService.notificationCheck = { false }
        withActivity(SettingsActivity::class.java) { _, current ->
            eventually { shown(current(), "wake_word") }
            assertEquals(NEEDS_NOTIFICATIONS, text(current(), "wake_line"))
            assertFalse(shown(current(), "wake_overlay"))
            click(current(), "wake_word")
            Thread.sleep(300)
            assertFalse(checked(current())); assertFalse(WakeWord.enabled(context))
        }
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

    @Test fun swipingTheNotificationStopsListeningButKeepsTheSwitch() {
        whileListening { _, _ ->
            eventually { notification(LISTENING) != null }
            val audio = captures.single()
            val dismissed = notification(LISTENING)!!.deleteIntent
            assertNotNull("Android 14 lets the user swipe it away", dismissed)
            dismissed.send()
            eventually(3000) { !audio.isActive() && !WakeWord.isArmed() && noMicType() }
            assertTrue("the switch stays", WakeWord.enabled(context))
            assertNull("the user chose it: no notice", resumeNotice())
        }
        // Opening the app listens again.
        withActivity(ControlActivity::class.java) { _, _ -> eventually { WakeWord.isListening() } }
    }

    @Test fun hidingTheNotificationStopsListening() {
        assumeFalse("a TV shows a sign instead", isTv)
        WakeWord.watchMs = 100
        whileListening { _, _ ->
            GadgetService.notificationCheck = { false }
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
        override fun hangUp(): Boolean { release.countDown(); return true }
    }

    @Test fun manualCallEndingWhileArmedKeepsTheMicrophoneType() {
        val call = FakeCall()
        CallSession.engine = call
        CallSession.audioFactory = { CallAudio(it, WavCapture(silence())) }
        whileListening { _, _ ->
            eventually { hasMicType() }
            assertTrue(CallSession.start(context))
            eventually { call.runs.get() == 1 && notifications.activeNotifications.any { body(it.notification) == "On a call with Muse" } }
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
            assertEquals("Listening stopped. Open the app to start it again.", body(resumeNotice()!!))
        }
        withActivity(ControlActivity::class.java) { _, _ ->
            eventually { WakeWord.isListening() && hasMicType() }
            eventually { resumeNotice() == null }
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
                assertEquals("Listening stopped. Open the app to start it again.", body(resumeNotice()!!))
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
        whileListening { _, _ ->
            wake.results.add(failure("InputStalled"))
            eventually { !WakeWord.isArmed() && !WakeWord.isListening() }
            stays(300, "no retry") { wake.runs.get() == 1 }
            if (!isTv) eventually { resumeNotice() != null }
            assertTrue("Settings says so", WakeWord.stoppedByItself())
            // Back in the app, but not connected yet: it waits, so it has not stopped any more.
            connection("reconnecting")
            onMain { WakeWord.startIfEnabled(context) }
            assertTrue(WakeWord.isArmed()); assertFalse(WakeWord.stoppedByItself())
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
        writeSwitch(true)
        withActivity(VoiceActivity::class.java) { scenario, current ->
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
