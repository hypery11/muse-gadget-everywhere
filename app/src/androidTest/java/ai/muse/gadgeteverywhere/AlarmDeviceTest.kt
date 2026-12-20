package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.AlarmManager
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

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
    }

    @Before fun start() {
        clear()
        Alarms.report = { type, data -> reports += type to data }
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
            page { it.findViewWithTag<View>("alarms_delete").performClick() }
            assertTrue(onMain { Alarms.all(context) }.isEmpty())
            assertNull(scenario.let { var v: View? = null; it.onActivity { a -> v = a.window.decorView.findViewWithTag("alarms_delete") }; v })
        }
    }
}
