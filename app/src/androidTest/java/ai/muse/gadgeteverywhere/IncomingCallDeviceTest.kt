package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Muse asks for a call. What matters most: nothing but a press on Answer starts one. */
@RunWith(AndroidJUnit4::class)
class IncomingCallDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val reports = CopyOnWriteArrayList<Pair<String, JSONObject>>()
    private val runs = AtomicInteger()
    private val videoRuns = AtomicInteger()
    private val microphones = AtomicInteger()
    private val release = CountDownLatch(1)

    private val engine = CallSession.engine
    private val audio = CallSession.audioFactory
    private val permission = CallSession.permissionCheck
    private val video = CallSession.videoFactory
    private val videoCheck = CallSession.videoCheck
    private val report = IncomingCall.report
    private val open = CallActivity.openScreen
    private val wait = CallSession.screenWaitMs
    private val notifications = GadgetService.notificationCheck
    private fun notice(read: Boolean) = context.getSharedPreferences(CallActivity.PREFS, Context.MODE_PRIVATE).edit().putBoolean(CallActivity.NOTICE_KEY, read).commit()
    private fun shell(command: String): String =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }
    private val disturb = IncomingCall.doNotDisturb
    private val times = listOf(IncomingCall.ringMs, IncomingCall.afterMissedMs, IncomingCall.afterDeclinedMs, IncomingCallActivity.settleMs)

    private object Silence : CaptureSource {
        override val sampleRate = 24000
        override fun start() = true
        override fun read(into: ShortArray): Int { Thread.sleep(20); into.fill(0); return into.size }
        override fun stop() {}
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
    private fun eventually(what: String, millis: Long = 10_000, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + millis
        while (SystemClock.elapsedRealtime() < end) { if (check()) return; Thread.sleep(50) }
        assertTrue("$what within $millis ms", check())
    }

    @Before fun start() {
        Hardware.micOverride = true
        CallSession.permissionCheck = { true }
        CallSession.audioFactory = { microphones.incrementAndGet(); CallAudio(it, Silence) }
        CallSession.engine = object : CallEngine {
            override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
                runs.incrementAndGet(); release.await(30, TimeUnit.SECONDS)
                return JSONObject().put("ok", true).put("reason", "hung_up")
            }
            override fun runVideo(audio: CallAudio, video: CallVideo, listener: CallListener, optionsJson: String): JSONObject { videoRuns.incrementAndGet(); return run(audio, listener, optionsJson) }
            override fun hangUp(): Boolean { release.countDown(); return true }
        }
        IncomingCall.report = { type, data -> reports += type to data }
        notice(true)
        IncomingCall.doNotDisturb = { false }
        IncomingCall.afterMissedMs = 0; IncomingCall.afterDeclinedMs = 0; IncomingCallActivity.settleMs = 0
        onMain { IncomingCall.decline() }
        reports.clear()
    }

    @After fun end() {
        onMain { IncomingCall.decline(); Ringer.stop(); CallSession.hangUp() }
        release.countDown()
        eventually("the call is over") { !CallSession.isActive() }
        onMain { (GadgetApplication.visibleActivity.get() as? CallActivity)?.finish() }
        Hardware.micOverride = null
        CallSession.engine = engine; CallSession.audioFactory = audio; CallSession.permissionCheck = permission
        CallSession.videoFactory = video; CallSession.videoCheck = videoCheck
        CallActivity.openScreen = open; CallSession.screenWaitMs = wait; GadgetService.notificationCheck = notifications
        IncomingCall.report = report; IncomingCall.doNotDisturb = disturb
        IncomingCall.ringMs = times[0]; IncomingCall.afterMissedMs = times[1]; IncomingCall.afterDeclinedMs = times[2]; IncomingCallActivity.settleMs = times[3]
    }

    private fun screen() = GadgetApplication.visibleActivity.get() as? IncomingCallActivity
    private fun ring(reason: String = "Your laundry is done", withVideo: Boolean = false) = onMain { IncomingCall.request(context, reason, withVideo) }
    private fun awaitScreen() = eventually("the screen") { screen()?.hasWindowFocus() == true }
    private fun click(tag: String) = onMain { screen()!!.window.decorView.findViewWithTag<View>(tag).performClick() }
    private fun refusal(block: () -> Unit): String = runCatching(block).exceptionOrNull()?.message ?: "it rang"
    private fun withApp(block: () -> Unit) = ActivityScenario.launch<Activity>(Intent(context, AlarmsActivity::class.java)).use {
        eventually("the app is in front") { GadgetApplication.visibleActivity.get()?.hasWindowFocus() == true }
        instrumentation.setInTouchMode(false)   // as with a remote; Android takes it only from the app in front
        block()
    }
    private fun nothingStarted() {
        assertEquals("no call", 0, runs.get()); assertEquals("no microphone", 0, microphones.get()); assertFalse(CallSession.isActive())
    }

    @Test fun itRingsAndSaysWhyWithoutTheMicrophone() = withApp {
        val reply = ring()
        assertEquals("ringing", reply.getString("state"))
        awaitScreen()
        assertEquals("Your laundry is done", onMain { screen()!!.window.decorView.findViewWithTag<TextView>("incoming_reason").text.toString() })
        assertEquals("not on Answer", "incoming_decline", onMain { screen()!!.currentFocus?.tag })
        Thread.sleep(1000)
        nothingStarted()
        assertTrue(reports.isEmpty())
    }

    /** With no ringtone the plain tone rings, and Android can take seconds to let go of one. */
    @Test fun decliningDoesNotHoldUpTheScreen() = withApp {
        ring()
        Thread.sleep(300)   // in the middle of a beep, which is when letting go can stall
        val took = onMain { val from = SystemClock.elapsedRealtime(); IncomingCall.decline(); SystemClock.elapsedRealtime() - from }
        assertTrue("declined within 200 ms: $took", took <= 200)
    }

    @Test fun answerStartsTheCallAndShowsIt() = withApp {
        val id = ring().getString("id")
        awaitScreen(); click("incoming_answer")
        eventually("the call") { runs.get() == 1 }
        assertEquals(0, videoRuns.get())
        eventually("its screen") { GadgetApplication.visibleActivity.get() is CallActivity }
        assertEquals("call.answered" to id, reports.single().let { it.first to it.second.getString("id") })
        assertTrue("it goes on", CallSession.isLive())
        onMain { CallSession.hangUp() }
        eventually("the screen goes with the call") { GadgetApplication.visibleActivity.get() !is CallActivity }
    }

    @Test fun declineBackAndNobodyThereStartNothing() = withApp {
        ring(); awaitScreen(); click("incoming_decline")
        eventually("closed") { screen() == null }
        ring(); awaitScreen(); instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        eventually("closed") { screen() == null }
        IncomingCall.ringMs = 500
        ring()
        eventually("missed") { reports.size == 3 }
        assertEquals(listOf("call.declined", "call.declined", "call.missed"), reports.map { it.first })
        eventually("closed") { screen() == null }
        nothingStarted()
    }

    @Test fun theNextCallIsNotDeclinedByTheLastOnesScreen() = withApp {
        ring(); awaitScreen(); click("incoming_decline")
        eventually("the first screen is on its way out") { screen() == null }
        ring("Second")
        Thread.sleep(2500)
        assertEquals("Second", onMain { IncomingCall.ringing?.reason })
    }

    @Test fun aPressThatWasMeantForSomethingElseDoesNotCount() = withApp {
        IncomingCallActivity.settleMs = 60_000
        ring(); awaitScreen(); click("incoming_answer"); click("incoming_decline")
        Thread.sleep(500)
        nothingStarted()
        assertTrue("it still rings", onMain { IncomingCall.ringing != null })
    }

    @Test fun anIntentWithoutTheKeyDoesNotAnswer() = withApp {
        ring(); awaitScreen()
        onMain { context.startActivity(IncomingCallActivity.intent(context).setAction(IncomingCallActivity.ANSWER).putExtra(IncomingCallActivity.KEY, "guess")) }
        Thread.sleep(1000)
        nothingStarted()
        val key = onMain { IncomingCall.ringing!!.key }
        onMain { context.startActivity(IncomingCallActivity.intent(context).setAction(IncomingCallActivity.ANSWER).putExtra(IncomingCallActivity.KEY, key)) }
        eventually("the notification's own Answer does") { runs.get() == 1 }
    }

    /** Whoever finds a locked phone must not get to talk to its owner's Muse, nor read what it wants. */
    @Test fun aLockedDeviceHasToBeUnlockedFirst() = withApp {
        val ask = IncomingCallActivity.askToUnlock
        var unlocked: (() -> Unit)? = null
        IncomingCallActivity.askToUnlock = { _, then -> unlocked = then }
        Hardware.lockedOverride = true
        try {
            ring("Your test results are here"); awaitScreen()
            assertFalse(onMain { screen()!!.window.decorView.findViewWithTag<TextView>("incoming_reason").text.toString() }.contains("results"))
            click("incoming_answer")
            onMain { context.startActivity(IncomingCallActivity.intent(context).setAction(IncomingCallActivity.ANSWER).putExtra(IncomingCallActivity.KEY, IncomingCall.ringing!!.key)) }
            Thread.sleep(800)
            nothingStarted()
            onMain { unlocked!!() }   // the unlock screen was left, and it is still locked
            nothingStarted()
            Hardware.lockedOverride = false
            onMain { unlocked!!() }
            eventually("the call") { runs.get() == 1 }
        } finally { Hardware.lockedOverride = null; IncomingCallActivity.askToUnlock = ask }
    }

    @Test fun itDoesNotRingWhenItShouldNot() = withApp {
        fun refused(expected: String, reason: String = "Hi", withVideo: Boolean = false) {
            val said = refusal { ring(reason, withVideo) }
            assertTrue("$said should say $expected", said.contains(expected))
            assertNull(onMain { IncomingCall.ringing })
        }
        refused("reason", " "); refused("reason", "x".repeat(201))
        IncomingCall.doNotDisturb = { true }; refused("Do Not Disturb"); IncomingCall.doNotDisturb = { false }
        Hardware.micOverride = false; refused("No microphone"); Hardware.micOverride = true
        CallSession.permissionCheck = { false }; refused("may not use the microphone"); CallSession.permissionCheck = { true }
        notice(false); refused("first call"); notice(true)
        CallSession.videoCheck = { JSONObject().put("ok", false).put("error", "x") }; CallSession.videoStatus.check()
        refused("Video calls", withVideo = true)
        val stored = AppSettings.read(context)
        try {
            AppSettings.write(context, JSONObject(stored.toString()).put(IncomingCall.BLOCKED, true))
            refused("turned off")
        } finally { AppSettings.write(context, stored) }
        assertTrue(onMain { CallSession.start(context) })
        refused("already")
    }

    @Test fun itLeavesPeopleAloneAfterwards() = withApp {
        IncomingCall.afterDeclinedMs = 60_000
        ring()
        assertTrue(refusal { ring() }.contains("already ringing"))
        awaitScreen(); click("incoming_decline")
        assertTrue(refusal { ring() }.contains("Wait"))
        IncomingCall.afterDeclinedMs = 0
        assertEquals(1, reports.size)
        onMain { IncomingCall::class.java.getDeclaredField("quietUntil").apply { isAccessible = true }.setLong(IncomingCall, 0L) }
    }

    @Test fun anAlarmTakesItsPlace() = withApp {
        ring(); awaitScreen()
        onMain { Ringer.ring(context, Alarm("now", "Tea", null, 0, emptySet(), 0)) }
        assertEquals("call.missed", reports.single().first)
        eventually("the alarm's screen") { GadgetApplication.visibleActivity.get() is AlarmActivity }
        assertTrue(refusal { ring() }.contains("alarm"))
        nothingStarted()
    }

    @Test fun aVideoCallIsAVideoCall() = withApp {
        CallSession.videoCheck = { JSONObject().put("ok", true).put("error", "") }; CallSession.videoStatus.check()
        ring(withVideo = true); awaitScreen(); click("incoming_answer")
        eventually("the video call") { videoRuns.get() == 1 }
    }

    /** The microphone must not stay open where nothing shows it. */
    @Test fun anAnsweredCallWhoseScreenDoesNotComeUpEnds() = withApp {
        CallActivity.openScreen = { _, _ -> }; CallSession.screenWaitMs = 1000; GadgetService.notificationCheck = { _, _ -> false }
        ring(); awaitScreen(); click("incoming_answer")
        eventually("the call") { runs.get() == 1 }
        eventually("it ends") { !CallSession.isLive() }
        assertEquals("no_screen", CallSession.endReason)
    }

    @Test fun theStandbyScreenSaysThatACallIsOn() = withApp {
        val view = onMain { StandbyView(context) }
        fun line() = onMain { view.refresh(); view.findViewWithTag<TextView>("standby_microphone").takeIf { it.visibility == View.VISIBLE }?.text?.toString() }
        assertNull(line())
        assertTrue(onMain { CallSession.start(context) })
        assertEquals(context.getString(R.string.standby_call), line())
        onMain { CallSession.hangUp() }
        assertNull(line())
    }

    /** With the channel of these calls blocked, a phone would ring and show nothing. */
    @Test fun aBlockedNotificationChannelIsNoWayToShowTheCall() {
        GadgetService.notificationCheck = { _, name -> name != IncomingCall.CHANNEL }
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW ignore"); shell("input keyevent KEYCODE_HOME")
        try {
            eventually("no screen of the app") { GadgetApplication.visibleActivity.get() == null }
            assertTrue(refusal { ring() }.contains("Open the app"))
            assertNull(onMain { IncomingCall.ringing })
        } finally { shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW default") }
    }

    @Test fun aCardFromMuseDoesNotDeclineItsOwnCall() = withApp {
        val bridge = onMain { DeviceBridge(context) }
        try {
            ring(); awaitScreen()
            assertEquals("waiting", JSONObject(bridge.invoke("screen.show", """{"text":"The list"}""")).getJSONObject("payload").getString("state"))
            Thread.sleep(2000)
            assertTrue("it still rings", onMain { IncomingCall.ringing != null }); assertTrue(reports.isEmpty())
            click("incoming_answer")
            eventually("the call's screen") { (GadgetApplication.visibleActivity.get() as? CallActivity)?.hasWindowFocus() == true }
            Thread.sleep(1500)
            assertTrue("the card does not end the call either", CallSession.isLive())
            assertTrue(GadgetApplication.visibleActivity.get() is CallActivity)
            onMain { CallSession.hangUp() }
            if (!Hardware.isTv(context)) {   // a TV's call screen may have shown it already
                eventually("then comes the card") { GadgetApplication.visibleActivity.get() is DisplayActivity }
                onMain { GadgetApplication.visibleActivity.get()?.finish() }
            }
        } finally { onMain { bridge.close() } }
    }

    @Test fun itWakesTheDisplayAndGoesOnRinging() {
        val power = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        try {
            // Again if needed: the system can still open the notice of the test before, which turns the display on.
            eventually("asleep") { if (power.isInteractive) { shell("input keyevent KEYCODE_SLEEP"); Thread.sleep(1000) }; !power.isInteractive }
            ring()
            eventually("the display is on") { power.isInteractive }
            awaitScreen()
            Thread.sleep(2000)
            assertTrue(onMain { IncomingCall.ringing != null }); assertTrue(reports.isEmpty())
            nothingStarted()
        } finally { shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard"); shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW default") }
    }

    @Test fun callingMuseFromHereWhileItRingsAnswersIt() = withApp {
        ring(); awaitScreen()
        assertTrue(onMain { CallSession.start(context) })
        eventually("it stops ringing") { onMain { IncomingCall.ringing == null } }
        assertEquals("call.answered", reports.single().first)
    }
}
