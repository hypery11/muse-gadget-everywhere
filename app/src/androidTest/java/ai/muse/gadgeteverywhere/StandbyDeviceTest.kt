package ai.muse.gadgeteverywhere

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StandbyDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val clock = LastCard.now
    private val settings = AppSettings.read(context)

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
    private fun card(json: String) = onMain { LastCard.keep(JSONObject(json)) }
    private fun kept() = onMain { LastCard.current(context) }
    private fun clearAlarms() = onMain { Alarms.all(context).forEach { Alarms.delete(context, it.id) } }

    @Before fun start() { clearAlarms(); onMain { LastCard.clear() } }
    @After fun end() { LastCard.now = clock; AppSettings.write(context, settings); clearAlarms(); onMain { LastCard.clear() } }

    @Test fun itShowsTheNextAlarmTheCardAndTheConnection() {
        card("""{"title":"Today","text":"Rain from three"}""")
        onMain { Alarms.setAlarm(context, "07:30", emptyList(), "Up") }
        ActivityScenario.launch(StandbyActivity::class.java).use { scenario ->
            fun text(tag: String): String? { var t: String? = null; scenario.onActivity { t = it.window.decorView.findViewWithTag<TextView>(tag)?.takeIf { v -> v.visibility == View.VISIBLE }?.text?.toString() }; return t }
            assertEquals("Today", text("standby_title")); assertEquals("Rain from three", text("standby_text"))
            assertTrue(text("standby_alarm")!!, text("standby_alarm")!!.contains("30") && text("standby_alarm")!!.endsWith("Up"))
            assertNotNull(text("standby_connection"))
            onMain { LastCard.clear() }
            eventually("the card goes") { text("standby_title") == null && text("standby_text") == null }
        }
    }

    @Test fun aLockedDeviceKeepsTheCardAndTheAlarmsNameToItself() {
        card("""{"title":"Today","text":"Rain from three"}""")
        onMain { Alarms.setAlarm(context, "07:30", emptyList(), "Clinic") }
        Hardware.lockedOverride = true
        try {
            onMain {
                val view = StandbyView(context).apply { refresh() }
                fun shown(tag: String) = view.findViewWithTag<TextView>(tag).takeIf { it.visibility == View.VISIBLE }?.text?.toString()
                assertNull(shown("standby_title")); assertNull(shown("standby_text"))
                assertTrue(shown("standby_alarm")!!.contains("30")); assertTrue(!shown("standby_alarm")!!.contains("Clinic"))
                Hardware.lockedOverride = false
                view.refresh()
                assertEquals("Rain from three", shown("standby_text"))
            }
        } finally { Hardware.lockedOverride = null }
    }

    @Test fun aLongCardAndEveryPlaceStayOnTheScreen() {
        card(JSONObject().put("title", "T ".repeat(150)).put("text", "word ".repeat(4000)).toString())
        onMain { Alarms.setAlarm(context, "07:30", emptyList(), "x".repeat(100)) }
        ActivityScenario.launch(StandbyActivity::class.java).use { scenario ->
            eventually("laid out") { var w = 0; scenario.onActivity { w = it.findViewById<ViewGroup>(android.R.id.content).getChildAt(0).width }; w > 0 }
            scenario.onActivity {
                val view = it.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as StandbyView
                val column = view.getChildAt(0)
                assertTrue("${column.width}x${column.height} in ${view.width}x${view.height}", column.width <= view.width && column.height <= view.height)
                assertTrue(column.x >= 0 && column.x + column.width <= view.width && column.y >= 0 && column.y + column.height <= view.height)
            }
        }
        val places = (0L..200L).map { StandbyView.wander(it, 7, 100) }
        assertEquals(0, places.min()); assertEquals(100, places.max())
        assertTrue("small steps", places.zipWithNext().all { (a, b) -> a != b && kotlin.math.abs(a - b) <= 15 })
        assertEquals("no room, no move", 0, StandbyView.wander(5, 7, -40))
    }

    @Test fun aCardLeavesWhenItsTimeIsUp() {
        var now = 1000L
        LastCard.now = { now }
        card("""{"text":"Short","ttl_s":60}""")
        now += 59_999; assertEquals("Short", kept()?.text)
        now += 1; assertNull(kept())
        card("""{"text":"Long","ttl_s":86400}""")
        now += 12 * 3_600_000L - 1; assertEquals("Long", kept()?.text)
        now += 1; assertNull(kept())
    }

    @Test fun aPictureAloneReplacesTheCardBefore() {
        card("""{"text":"Old"}"""); card("""{"image":"a.png"}"""); assertNull(kept())
    }

    @Test fun theOwnerCanTurnTheCardOff() {
        card("""{"text":"Private"}""")
        AppSettings.write(context, JSONObject(settings.toString()).put(LastCard.OFF, true))
        assertNull(kept())
        AppSettings.write(context, settings)
        assertNull("and it does not come back", kept())
    }

    @Test fun anyKeyEndsIt() {
        ActivityScenario.launch(StandbyActivity::class.java).use {
            eventually("it is there") { (GadgetApplication.visibleActivity.get() as? StandbyActivity)?.hasWindowFocus() == true }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            eventually("it goes") { GadgetApplication.visibleActivity.get() !is StandbyActivity }
        }
    }

    private fun shell(command: String): String =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    /** With this app's screen saver on and no screen of the app in front. Android starts one on request only for root. */
    private fun dreaming(block: () -> Unit) {
        org.junit.Assume.assumeTrue("needs adb root", shell("id -u").trim() == "0")
        val names = listOf("screensaver_enabled", "screensaver_components")
        val asksByCommand = "start-dreaming" in shell("cmd dreams help")
        val saved = names.map { shell("settings get secure $it").trim() }
        try {
            shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")   // as the app asks for on a TV
            shell("settings put secure ${names[0]} 1"); shell("settings put secure ${names[1]} ${ComponentName(context, StandbyDream::class.java).flattenToString()}")
            shell("input keyevent KEYCODE_HOME")
            eventually("no screen of the app") { GadgetApplication.visibleActivity.get() == null }
            // Android 7 has no command for it, only the screen that a launcher's shortcut opens.
            shell(if (asksByCommand) "cmd dreams start-dreaming" else "am start -n com.android.systemui/.Somnambulator")
            eventually("the screen saver") { shell("dumpsys power").contains("mWakefulness=Dreaming") && shell("dumpsys dreams").contains("StandbyDream") }
            block()
            eventually("the display is awake again") { shell("dumpsys power").contains("mWakefulness=Awake") }
        } finally {
            onMain { Ringer.stop(); IncomingCall.decline() }
            shell(if (asksByCommand) "cmd dreams stop-dreaming" else "input keyevent KEYCODE_WAKEUP"); shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW default")
            names.zip(saved).forEach { (name, value) -> shell(if (value == "null") "settings delete secure $name" else "settings put secure $name $value") }
        }
    }

    @Test fun anAlarmComesUpOverTheScreenSaver() = dreaming {
        onMain { Alarms.setTimer(context, 1, "Tea") }
        eventually("the alarm's screen") { (GadgetApplication.visibleActivity.get() as? AlarmActivity)?.hasWindowFocus() == true }
    }

    @Test fun aCallFromMuseComesUpOverTheScreenSaver() {
        val permission = CallSession.permissionCheck
        val calls = context.getSharedPreferences(CallActivity.PREFS, Context.MODE_PRIVATE)
        calls.edit().putBoolean(CallActivity.NOTICE_KEY, true).commit()
        Hardware.micOverride = true; CallSession.permissionCheck = { true }
        try {
            dreaming {
                onMain { IncomingCall.request(context, "Hello", false) }
                eventually("the call's screen") { (GadgetApplication.visibleActivity.get() as? IncomingCallActivity)?.hasWindowFocus() == true }
            }
        } finally { Hardware.micOverride = null; CallSession.permissionCheck = permission }
    }

    @Test fun androidCanUseItAsAScreenSaver() {
        val found = context.packageManager.queryIntentServices(Intent("android.service.dreams.DreamService"), PackageManager.GET_META_DATA)
            .map { it.serviceInfo }.single { it.packageName == context.packageName }
        assertEquals(ComponentName(context, StandbyDream::class.java).className, found.name)
        assertTrue(found.exported); assertEquals("android.permission.BIND_DREAM_SERVICE", found.permission)
    }
}
