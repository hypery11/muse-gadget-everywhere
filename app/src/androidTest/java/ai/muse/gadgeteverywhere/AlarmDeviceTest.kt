package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.AlarmManager
import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.LocaleList
import android.os.Looper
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Alarms and timers with Android's own alarm clock and sound, and without the service or Muse. */
@RunWith(AndroidJUnit4::class)
class AlarmDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val reports = CopyOnWriteArrayList<Pair<String, JSONObject>>()
    private val clock = Alarms.now
    private val report = Alarms.report
    private val snooze = Alarms.snoozeMs
    private val limit = Ringer.limitMs

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
    private fun eventually(what: String, millis: Long = 15_000, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + millis
        while (SystemClock.elapsedRealtime() < end) { if (check()) return; Thread.sleep(50) }
        assertTrue("$what within $millis ms", check())
    }
    private fun clear() = onMain {
        Ringer.stop()
        Alarms.all(context).forEach { Alarms.delete(context, it.id) }
        Alarms.missedSeen(context); Alarms.tellMissed(context)
    }
    private fun shell(command: String): String =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }
    private fun withBridge(block: (DeviceBridge) -> Unit) {
        val bridge = onMain { DeviceBridge(context) }
        try { block(bridge) } finally { onMain { bridge.close() } }
    }

    @Before fun start() {
        clear()
        Alarms.report = { type, data -> reports.add(type to data) }
    }
    @After fun end() {
        Alarms.now = clock; Alarms.snoozeMs = snooze; Ringer.limitMs = limit
        clear()
        Alarms.report = report
        onMain { (GadgetApplication.visibleActivity.get() as? AlarmActivity)?.finish() }
    }

    private fun ringing() = onMain { Ringer.ringing }
    private fun said(type: String) = reports.count { it.first == type }
    private fun screen() = GadgetApplication.visibleActivity.get() as? AlarmActivity
    private fun view(tag: String): View? = onMain { screen()?.window?.decorView?.findViewWithTag(tag) }
    private fun click(tag: String) = onMain { screen()!!.window.decorView.findViewWithTag<View>(tag).performClick() }
    private fun withApp(block: () -> Unit) =
        ActivityScenario.launch<Activity>(Intent(context, AlarmsActivity::class.java)).use {
            // As with a remote, because by touch nothing has the focus. Android takes this only from the app in front.
            eventually("the app is in front") { GadgetApplication.visibleActivity.get()?.hasWindowFocus() == true }
            instrumentation.setInTouchMode(false)
            block()
        }

    @Test fun aTimerRingsWithSoundAndAScreenUntilItIsStopped() = withApp {
        assertFalse("no service is needed", GadgetService.running)
        onMain { Alarms.setTimer(context, 1, "Tea") }
        eventually("the screen") { view("alarm_label") != null }
        val label = view("alarm_label") as TextView
        eventually("its name") { onMain { label.text.toString() } == "Tea" }
        eventually("the sound") { onMain { Ringer.sounding } }
        assertEquals("Stop is what the remote's OK key presses", "alarm_stop", onMain { screen()!!.currentFocus?.tag })
        click("alarm_stop")
        assertTrue(ringing().isEmpty())
        assertFalse(onMain { Ringer.sounding })
        eventually("the screen closes") { screen() == null }
        assertTrue("a timer rings once", onMain { Alarms.all(context) }.isEmpty())
        assertEquals(1, said("alarm.ringing")); assertEquals(1, said("alarm.stopped"))
    }

    @Test fun snoozeRingsAgain() = withApp {
        Alarms.snoozeMs = 1500
        onMain { Alarms.setTimer(context, 1, "Up") }
        eventually("the screen") { view("alarm_snooze") != null }
        click("alarm_snooze")
        assertTrue(ringing().isEmpty())
        assertEquals("Up", onMain { Alarms.all(context) }.single().label)
        eventually("it rings again") { ringing().singleOrNull()?.label == "Up" }
        assertEquals(2, said("alarm.ringing"))
    }

    @Test fun backIsASnoozeAndNotAnEnd() = withApp {
        onMain { Alarms.setTimer(context, 1, "Up") }
        eventually("the screen") { screen()?.hasWindowFocus() == true }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        eventually("it is quiet") { ringing().isEmpty() }
        assertEquals("Up", onMain { Alarms.all(context) }.single().label)
    }

    @Test fun nobodyThereAndItStopsByItself() = withApp {
        Ringer.limitMs = 1000
        onMain { Alarms.setTimer(context, 1, "") }
        eventually("it rings") { said("alarm.ringing") == 1 }
        eventually("it stops") { ringing().isEmpty() }
        assertEquals(1, said("alarm.unanswered"))
        assertFalse(onMain { Ringer.sounding })
    }

    @Test fun twoAtOnceRingTogetherAndStopTogether() = withApp {
        onMain { Alarms.setTimer(context, 1, "Tea"); Alarms.setTimer(context, 1, "Eggs") }
        eventually("both") { ringing().size == 2 }
        eventually("both names") { (view("alarm_label") as? TextView)?.text?.toString()?.split(", ")?.toSet() == setOf("Tea", "Eggs") }
        click("alarm_stop")
        assertTrue(ringing().isEmpty()); assertEquals(2, said("alarm.stopped"))
    }

    /** The screen of the one before it stops a moment after that was stopped, and on a TV a screen that stops means snooze. */
    @Test fun aNewAlarmRightAfterTheLastOneKeepsRinging() = withApp {
        onMain { Ringer.ring(context, Alarm("a", "Tea", null, 0, emptySet(), 0)) }
        eventually("the screen") { screen()?.hasWindowFocus() == true }
        click("alarm_stop")
        eventually("the first screen is on its way out") { screen() == null }
        onMain { Ringer.ring(context, Alarm("b", "Eggs", null, 0, emptySet(), 0)) }
        Thread.sleep(2500)
        assertEquals("Eggs", ringing().singleOrNull()?.label)
        assertEquals(0, said("alarm.snoozed"))
    }

    @Test fun leavingTheScreenIsASnoozeOnATvAndGoesOnOnAPhone() = withApp {
        onMain { Ringer.ring(context, Alarm("a", "Tea", null, 0, emptySet(), 0)) }
        eventually("the screen") { screen()?.hasWindowFocus() == true }
        instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        if (Hardware.isTv(context)) eventually("snoozed") { said("alarm.snoozed") == 1 && ringing().isEmpty() }
        else { Thread.sleep(2500); assertEquals("Tea", ringing().singleOrNull()?.label) }
    }

    @Test fun anAlarmWithDaysWaitsForItsNextOneAndAnotherIsGone() {
        val every = onMain { Alarms.setAlarm(context, "07:30", listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun"), "Every") }
        val once = onMain { Alarms.setAlarm(context, "07:30", emptyList(), "Once") }
        assertEquals(every.at, once.at)
        Alarms.now = { every.at }
        onMain { Alarms.fired(context, every.id); Alarms.fired(context, once.id) }
        assertEquals(setOf("Every", "Once"), ringing().map { it.label }.toSet())
        val left = onMain { Alarms.all(context) }.single()
        assertEquals("Every", left.label)
        assertTrue("a day later, give or take a clock change", left.at - every.at in 22 * 3_600_000L..26 * 3_600_000L)
    }

    /** Android has forgotten everything, as after a restart. */
    private fun forget() = onMain {
        val intent = { id: String -> android.app.PendingIntent.getBroadcast(context, 0,
            Intent(context, AlarmReceiver::class.java).setAction(AlarmReceiver.RING).setData(android.net.Uri.parse("alarm:$id")),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE) }
        Alarms.all(context).forEach { (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(intent(it.id)) }
    }
    private fun nextOfTheSystem() = (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).nextAlarmClock?.triggerTime

    @Test fun aRestartSetsThemAgain() {
        val alarm = onMain { Alarms.setAlarm(context, "07:30", emptyList(), "Up") }
        eventually("Android knows it") { nextOfTheSystem() == alarm.at }
        forget()
        eventually("Android has forgotten it") { nextOfTheSystem() != alarm.at }
        onMain { AlarmReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED)) }
        eventually("and knows it again") { nextOfTheSystem() == alarm.at }
    }

    @Test fun anAlarmThatCameWhileItWasOffRingsIfThatIsNotLongAgo() = withApp {
        val alarm = onMain { Alarms.setAlarm(context, "07:30", emptyList(), "Up") }
        forget()
        Alarms.now = { alarm.at + 5 * 60_000 }
        // Android's clock is the real one, so what is set for "a moment from now" is asked for directly.
        onMain { Alarms.fired(context, alarm.id) }
        assertEquals("Up", ringing().single().label)
        assertEquals(0, said("alarm.missed"))
    }

    @Test fun anAlarmFromLongAgoIsMissedAndDoesNotRing() {
        val alarm = onMain { Alarms.setAlarm(context, "07:30", emptyList(), "Up") }
        Alarms.now = { alarm.at + 3 * 3_600_000 }
        onMain { Alarms.restore(context) }
        assertTrue(ringing().isEmpty()); assertTrue(onMain { Alarms.all(context) }.isEmpty())
        eventually("Android does not keep it either") { nextOfTheSystem() != alarm.at }
        assertEquals("Up", reports.single { it.first == "alarm.missed" }.second.getString("label"))
    }

    /** A box without a battery for its clock starts in the past, and hears the time from the network a little later. */
    @Test fun aWrongClockAtTheStartLosesNoAlarm() {
        val once = onMain { Alarms.setAlarm(context, "07:30", emptyList(), "Once") }
        val monday = onMain { Alarms.setAlarm(context, "07:30", listOf("mon"), "Monday") }
        Alarms.now = { once.at - 200 * 86_400_000L }
        onMain { Alarms.restore(context) }
        assertTrue("it follows the clock that the device shows", onMain { Alarms.all(context) }.all { it.at < once.at - 190 * 86_400_000L })
        Alarms.now = { once.at - 3_600_000 }
        onMain { Alarms.restore(context) }
        assertEquals(mapOf("Once" to once.at, "Monday" to monday.at), onMain { Alarms.all(context) }.associate { it.label to it.at })
        assertEquals(0, said("alarm.missed"))
        Alarms.now = { once.at - 200 * 86_400_000L }
        onMain { Alarms.restore(context) }
        Alarms.now = { once.at + 3 * 3_600_000 }
        onMain { Alarms.restore(context) }
        // The day before a Monday the other one is missed as well.
        val told = reports.filter { it.first == "alarm.missed" }.map { it.second }.single { it.getString("label") == "Once" }
        assertEquals("but one that really was missed is told", Alarm.date(once.at), told.getString("was_due"))
    }

    @Test fun inAnotherTimeZoneItRingsAtThatPlacesTime() {
        val home = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Taipei"))
            val before = onMain { Alarms.setAlarm(context, "07:30", emptyList(), "Up") }
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Los_Angeles"))
            Alarms.now = { before.at - 60_000 }
            onMain { Alarms.restore(context) }
            val after = onMain { Alarms.all(context) }.single()
            assertTrue("later, not at the old moment", after.at > before.at)
            assertEquals("07:30", java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date(after.at)))
            Alarms.now = { before.at + 30 * 60_000 }   // the old moment means nothing any more
            onMain { Alarms.restore(context) }
            assertEquals(0, said("alarm.missed")); assertEquals(after.at, onMain { Alarms.all(context) }.single().at)
        } finally { java.util.TimeZone.setDefault(home) }
    }

    /** After a restart the alarms come before the service, and a TV has no notification that would show it. */
    @Test fun aMissedOneIsToldOnceTheServiceIsThereAndIsInTheList() {
        var service = false
        Alarms.report = { type, data -> service && reports.add(type to data) }
        val alarm = onMain { Alarms.setAlarm(context, "07:30", emptyList(), "Up") }
        Alarms.now = { alarm.at + 3 * 3_600_000 }
        onMain { Alarms.restore(context) }
        assertEquals(0, said("alarm.missed"))
        service = true
        withBridge { }
        assertEquals(1, said("alarm.missed"))
        withBridge { }
        assertEquals("only once", 1, said("alarm.missed"))
        fun listed(): String? = ActivityScenario.launch<Activity>(Intent(context, AlarmsActivity::class.java)).use { scenario ->
            var text: String? = null
            scenario.onActivity { text = it.window.decorView.findViewWithTag<TextView>("alarms_missed")?.text?.toString() }
            text
        }
        assertTrue(listed()!!.endsWith("Up"))
        eventually("seen once, it goes") { onMain { Alarms.missed(context) }.isEmpty() }
        assertNull(listed())
    }

    @Test fun androidTellsTheAppAboutARestartAnUpdateAndAnotherClock() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED))
            assertTrue(action, context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0).any { it.activityInfo.name == AlarmReceiver::class.java.name })
    }

    /** On a TV a screen that covers the alarm's is a snooze, so one that Muse opens has to wait, and not only there. */
    @Test fun aCardFromMuseWaitsUntilTheAlarmIsStopped() = withApp {
        withBridge { bridge ->
            onMain { Ringer.ring(context, Alarm("a", "Tea", null, 0, emptySet(), 0)) }
            eventually("the screen") { screen()?.hasWindowFocus() == true }
            val reply = JSONObject(bridge.invoke("screen.show", """{"title":"Today","text":"Rain from three"}"""))
            assertEquals(reply.toString(), "waiting", reply.getJSONObject("payload").getString("state"))
            for ((command, params) in listOf("media.play" to """{"url":"https://example.com/a.mp3"}""", "voice.listen" to "{}", "camera.capture" to "{}"))
                assertTrue(command, JSONObject(bridge.invoke(command, params)).optString("error").contains("ringing"))
            assertFalse(bridge.launch("https://example.com").ok)
            Thread.sleep(2000)
            assertEquals("Tea", ringing().singleOrNull()?.label); assertNotNull(screen())
            click("alarm_stop")
            eventually("the card comes now") { (GadgetApplication.visibleActivity.get() as? DisplayActivity)?.hasWindowFocus() == true }
            assertEquals(0, said("alarm.snoozed"))
            onMain { GadgetApplication.visibleActivity.get()!!.finish() }
        }
    }

    @Test fun aCardThatMuseTakesBackDoesNotComeAfterwards() = withApp {
        withBridge { bridge ->
            onMain { Ringer.ring(context, Alarm("a", "Tea", null, 0, emptySet(), 0)) }
            eventually("the screen") { screen()?.hasWindowFocus() == true }
            bridge.invoke("screen.show", """{"text":"Old"}"""); bridge.invoke("screen.clear", "{}")
            click("alarm_stop")
            Thread.sleep(1500)
            assertFalse(GadgetApplication.visibleActivity.get() is DisplayActivity)
        }
    }

    @Test fun theDeviceStaysAwakeForAsLongAsItRings() = withApp {
        onMain { Ringer.ring(context, Alarm("a", "Tea", null, 0, emptySet(), 0)) }
        assertTrue(onMain { Ringer.keepsAwake })
        onMain { Ringer.stop() }
        assertFalse(onMain { Ringer.keepsAwake })
    }

    /** With no alarm sound the plain tone rings, and Android can take seconds to let go of one. */
    @Test fun stoppingItDoesNotHoldUpTheScreen() = withApp {
        onMain { Ringer.ring(context, Alarm("a", "Tea", null, 0, emptySet(), 0)) }
        eventually("the sound") { onMain { Ringer.sounding } }
        Thread.sleep(300)   // in the middle of a beep, which is when letting go can stall
        val took = onMain { val from = SystemClock.elapsedRealtime(); Ringer.stop(); SystemClock.elapsedRealtime() - from }
        assertTrue("stopped within 200 ms: $took", took <= 200)
        assertFalse(onMain { Ringer.sounding })
    }

    /** Its first start of a screen can be stopped again by the display that it wakes. */
    @Test fun itWakesTheDisplayAndGoesOnRinging() {
        val power = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        try {
            // Again if needed: the system can still open the notice of the test before, which turns the display on.
            eventually("asleep") { if (power.isInteractive) { shell("input keyevent KEYCODE_SLEEP"); Thread.sleep(1000) }; !power.isInteractive }
            onMain { Ringer.ring(context, Alarm("a", "Tea", null, 0, emptySet(), 0)) }
            eventually("the display is on") { power.isInteractive }
            eventually("the screen") { screen()?.hasWindowFocus() == true }
            Thread.sleep(2000)
            assertEquals("Tea", ringing().singleOrNull()?.label); assertEquals(0, said("alarm.snoozed"))
        } finally { shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard"); shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW default") }
    }

    @Test fun stoppedAtOnceItLeavesNeitherAServiceNorANotification() = withApp {
        val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        fun there() = notifications.activeNotifications.any { it.id == RingerService.ID }
        onMain { Ringer.ring(context, Alarm("a", "Tea", null, 0, emptySet(), 0)); Ringer.stop() }
        Thread.sleep(1500)
        assertFalse(there())
        // Where Android refuses the service, the notification is there without it.
        onMain { Ringer.ring(context, Alarm("b", "Eggs", null, 0, emptySet(), 0)) }
        eventually("its notification") { there() }
        onMain {
            @Suppress("DEPRECATION") val plain = android.app.Notification.Builder(context).setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            if (android.os.Build.VERSION.SDK_INT >= 26) plain.setChannelId(RingerService.CHANNEL)
            context.stopService(Intent(context, RingerService::class.java))
            plain.build()
        }.let { plain -> eventually("the service is gone") { !there() }; notifications.notify(RingerService.ID, plain) }
        eventually("and the notification is not") { there() }
        onMain { Ringer.stop() }
        eventually("no notification") { !there() }
    }

    @Test fun aTimerKeepsWhatIsLeftWhenTheClockIsSet() {
        onMain { Alarms.setTimer(context, 600, "Tea") }
        val later = clock() + 3 * 3_600_000
        Alarms.now = { later }
        onMain { Alarms.restore(context) }
        val left = onMain { Alarms.all(context) }.single().at - later
        assertTrue("$left ms left", left in 570_000..600_000)
        assertEquals(0, said("alarm.missed"))
    }

    @Test fun aDeletedOneDoesNotRing() {
        val alarm = onMain { Alarms.setTimer(context, 3600, "Tea") }
        assertTrue(onMain { Alarms.delete(context, alarm.id) }); assertFalse(onMain { Alarms.delete(context, alarm.id) })
        onMain { Alarms.fired(context, alarm.id) }
        assertTrue(ringing().isEmpty())
    }

    @Test fun wrongValuesAreRefusedAndLeaveNothingBehind() {
        fun refused(block: () -> Unit) = assertTrue(runCatching { onMain(block) }.exceptionOrNull() is IllegalArgumentException)
        refused { Alarms.setAlarm(context, "25:00", emptyList(), "") }
        refused { Alarms.setAlarm(context, "07:30", listOf("someday"), "") }
        refused { Alarms.setTimer(context, 0, "") }
        refused { Alarms.setTimer(context, Alarms.MAX_TIMER_S + 1, "") }
        refused { Alarms.setTimer(context, 60, "x".repeat(101)) }
        assertTrue(onMain { Alarms.all(context) }.isEmpty())
        repeat(Alarms.MAX) { onMain { Alarms.setTimer(context, 3600 + it, "") } }
        refused { Alarms.setTimer(context, 60, "") }
        onMain { Ringer.ring(context, Alarm("a", "Tea", null, 0, emptySet(), 0)); Ringer.snooze() }
        assertTrue("one that rings is not lost for that", onMain { Alarms.all(context) }.any { it.label == "Tea" })
    }

    /** During a call an alarm only hints, once and softly; its tone is let go of beside the main thread too. */
    @Test fun theHintDuringACallLetsGoOfItsToneBesideTheMainThread() {
        val released = CountDownLatch(1)
        var onMainThread: Boolean? = null
        toneReleased = { onMainThread = Looper.myLooper() == Looper.getMainLooper(); released.countDown() }
        try {
            onMain { RingSound(context).hint() }
            assertTrue("the tone is let go of", released.await(5, TimeUnit.SECONDS))
            assertEquals(false, onMainThread)
        } finally { toneReleased = null }
    }

    /** The app's language is the pseudo-locale en-XA, in which every translated string is accented, while [body] runs. */
    private fun inAnotherLanguage(body: () -> Unit) {
        assumeTrue("an app language of its own: Android 13 and later", Build.VERSION.SDK_INT >= 33)
        val manager = context.getSystemService(LocaleManager::class.java)
        val before = manager.applicationLocales
        fun now() = context.resources.configuration.locales[0].toLanguageTag()
        try {
            manager.applicationLocales = LocaleList.forLanguageTags("en-XA")
            eventually("the app speaks en-XA") { now() == "en-XA" }
            body()
        } finally {
            manager.applicationLocales = before
            eventually("the app's language is back") { now() != "en-XA" || before.toLanguageTags() == "en-XA" }
        }
    }

    /** The page says in its own language why an alarm or timer was not set; Muse, which sets them too, gets the English. */
    @Test fun thePageSaysWhatIsWrongInItsLanguage() = inAnotherLanguage {
        ActivityScenario.launch<Activity>(Intent(context, AlarmsActivity::class.java)).use { scenario ->
            fun <T> page(block: (Activity) -> T): T { var out: T? = null; scenario.onActivity { out = block(it) }; return out!! }
            fun type(tag: String, text: String) = page { it.window.decorView.findViewWithTag<TextView>(tag).text = text }
            fun press(tag: String) = page { it.window.decorView.findViewWithTag<View>(tag).performClick() }
            fun line() = page { it.window.decorView.findViewWithTag<TextView>("alarms_line").text.toString() }
            fun words(id: Int, vararg args: Any) = page { it.getString(id, *args) }

            type("alarms_time", "7:61"); press("alarms_add")
            assertEquals(words(R.string.error_alarm_time), line())
            type("alarms_time", "07:30"); type("alarms_label", "x".repeat(101)); press("alarms_add")
            assertEquals(words(R.string.error_alarm_label), line())
            type("alarms_label", "")
            repeat(Alarms.MAX) { onMain { Alarms.setTimer(context, 3600 + it, "") } }
            type("alarms_minutes", "5"); press("alarms_timer")
            assertEquals(words(R.string.error_alarm_count, Alarms.MAX), line())
            assertEquals(Alarms.MAX, onMain { Alarms.all(context) }.size)
            // The page never asks for a timer out of range, but its sentence is there too.
            val seconds = runCatching { onMain { Alarms.setTimer(context, 0, "") } }.exceptionOrNull()?.message!!
            assertEquals(words(R.string.error_timer_seconds, Alarms.MAX_TIMER_S), page { ErrorText.translated(it, seconds) })
        }
        // What Muse is told stays English.
        fun refusal(block: () -> Unit) = runCatching { onMain(block) }.exceptionOrNull()?.message
        assertEquals("time must be HH:MM on the 24-hour clock", refusal { Alarms.setAlarm(context, "7:61", emptyList(), "") })
        assertEquals("label must be 100 characters or less", refusal { Alarms.setTimer(context, 60, "x".repeat(101)) })
        assertEquals("at most ${Alarms.MAX} alarms and timers", refusal { Alarms.setTimer(context, 60, "") })
        assertEquals("seconds must be 1..${Alarms.MAX_TIMER_S}", refusal { Alarms.setTimer(context, 0, "") })
    }

    @Test fun withARemoteThePageAlwaysHasAPlaceToGoOn() = withApp {
        for (label in listOf("One", "Two")) onMain { Alarms.setTimer(context, 3600, label) }
        val before = GadgetApplication.visibleActivity.get()!!
        onMain { before.startActivity(Intent(before, AlarmsActivity::class.java)) }
        eventually("the page") { GadgetApplication.visibleActivity.get().let { it != null && it !== before && it.hasWindowFocus() } }
        val page = GadgetApplication.visibleActivity.get()!!
        fun focus() = onMain { page.currentFocus?.tag }
        fun deletes() = onMain {
            val list = page.window.decorView.findViewWithTag<android.view.ViewGroup>("alarms_list")
            (0 until list.childCount).mapNotNull { list.getChildAt(it).findViewWithTag<View>("alarms_delete") }
        }
        assertEquals(2, deletes().size)
        eventually("not on a Delete, where one press too many costs an alarm") { focus() == "alarms_label" }
        deletes().first().let { first -> onMain { assertTrue(first.requestFocus()); first.performClick() } }
        assertEquals("on the other one", listOf(true), deletes().map { onMain { it.isFocused } })
        deletes().single().let { last -> onMain { last.performClick() } }
        assertEquals("nothing is left to delete", "alarms_label", focus())
        onMain { page.finish() }
    }

    @Test fun thePageSetsListsAndDeletes() {
        ActivityScenario.launch<Activity>(Intent(context, AlarmsActivity::class.java)).use { scenario ->
            fun <T> page(block: (View) -> T): T { var out: T? = null; scenario.onActivity { out = block(it.window.decorView) }; return out!! }
            page { it.findViewWithTag<TextView>("alarms_time").text = "7:61"; it.findViewWithTag<View>("alarms_add").performClick() }
            assertTrue(page { it.findViewWithTag<TextView>("alarms_line").text.toString() }.contains("HH:MM"))
            page { it.findViewWithTag<TextView>("alarms_time").text = "07:30"; it.findViewWithTag<TextView>("alarms_label").text = "Up"; it.findViewWithTag<View>("alarms_mon").performClick(); it.findViewWithTag<View>("alarms_add").performClick() }
            val alarm = onMain { Alarms.all(context) }.single()
            assertEquals("Up", alarm.label); assertEquals(setOf(1), alarm.days)
            assertNotNull(page { it.findViewWithTag<View>("alarms_delete") })
            val card = page { it.findViewWithTag<View>("alarms_delete").parent as android.view.ViewGroup }
            assertTrue("it says on which days", onMain { (card.getChildAt(1) as TextView).text.toString() }.endsWith(java.text.DateFormatSymbols.getInstance().shortWeekdays[java.util.Calendar.MONDAY]))
            page { it.findViewWithTag<View>("alarms_delete").performClick() }
            assertTrue(onMain { Alarms.all(context) }.isEmpty())
            assertNull(scenario.let { var v: View? = null; it.onActivity { a -> v = a.window.decorView.findViewWithTag("alarms_delete") }; v })
        }
    }
}
