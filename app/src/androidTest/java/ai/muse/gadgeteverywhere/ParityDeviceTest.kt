package ai.muse.gadgeteverywhere

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Parity features checked on a real Android runtime. */
@RunWith(AndroidJUnit4::class)
class ParityDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun eventually(timeout: Long = 10000, test: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (test()) return
            Thread.sleep(150)
        }
        assertTrue("condition was not observed within ${timeout}ms", test())
    }

    private fun texts(view: View, into: MutableList<String> = mutableListOf()): List<String> {
        if (view is TextView) into.add(view.text.toString())
        if (view is ViewGroup) for (i in 0 until view.childCount) texts(view.getChildAt(i), into)
        return into
    }

    @Test fun healthCheckRunsWithoutTheService() {
        instrumentation.runOnMainSync { GadgetService.stop(context) }
        instrumentation.runOnMainSync {
            context.startActivity(Intent(context, ProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        eventually { GadgetApplication.visibleActivity.get() is ProbeActivity }
        val activity = GadgetApplication.visibleActivity.get()!!
        eventually {
            var rows = emptyList<String>()
            instrumentation.runOnMainSync { rows = texts(activity.window.decorView) }
            rows.any { it == "Pairing" } && rows.any { it == "Network" }
        }
    }

    private fun tagged(activity: android.app.Activity, tag: String): View? {
        var found: View? = null
        instrumentation.runOnMainSync { found = activity.window.decorView.findViewWithTag(tag) }
        return found
    }

    private fun isEnabled(activity: android.app.Activity, tag: String): Boolean? {
        var on: Boolean? = null
        instrumentation.runOnMainSync { on = activity.window.decorView.findViewWithTag<View>(tag)?.isEnabled }
        return on
    }

    /** Runs [body] on a Health check whose diagnosis waits for [gate] and returns [outcome]; counts the runs. */
    private fun <T> withHealthCheck(gate: java.util.concurrent.CountDownLatch, outcome: Any, runs: java.util.concurrent.atomic.AtomicInteger,
                                    body: (android.app.Activity) -> T): T {
        val old = ProbeActivity.diagnoser
        ProbeActivity.diagnoser = { runs.incrementAndGet(); gate.await(20, java.util.concurrent.TimeUnit.SECONDS); outcome }
        try {
            androidx.test.core.app.ActivityScenario.launch<ProbeActivity>(Intent(context, ProbeActivity::class.java)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                return body(activity!!)
            }
        } finally { gate.countDown(); ProbeActivity.diagnoser = old }
    }

    @Test fun healthCheckRunsOnceAtATime() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val runs = java.util.concurrent.atomic.AtomicInteger()
        val report = org.json.JSONObject().put("report", "r").put("checks", org.json.JSONArray())
        withHealthCheck(gate, report, runs) { activity ->
            eventually { runs.get() == 1 }
            assertEquals("Run again is off while checking", false, isEnabled(activity, "health_run_again"))
            instrumentation.runOnMainSync { activity.window.decorView.findViewWithTag<View>("health_run_again").performClick() }
            Thread.sleep(300)
            assertEquals("a second run did not start", 1, runs.get())
            gate.countDown()
            eventually { isEnabled(activity, "health_run_again") == true }
            instrumentation.runOnMainSync { activity.window.decorView.findViewWithTag<View>("health_run_again").performClick() }
            eventually { runs.get() == 2 }
        }
    }

    @Test fun saveAndShareWaitForAReport() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val runs = java.util.concurrent.atomic.AtomicInteger()
        val report = org.json.JSONObject().put("report", "r").put("checks", org.json.JSONArray())
        withHealthCheck(gate, report, runs) { activity ->
            eventually { runs.get() == 1 }
            assertEquals(false, isEnabled(activity, "health_save"))
            if (!Hardware.isTv(context)) assertEquals(false, isEnabled(activity, "health_share"))
            gate.countDown()
            eventually { isEnabled(activity, "health_save") == true }
            if (!Hardware.isTv(context)) assertEquals(true, isEnabled(activity, "health_share"))
        }
        // A check that could not run leaves no report, so there is nothing to save or share.
        val failing = java.util.concurrent.CountDownLatch(0)
        withHealthCheck(failing, "IOException", java.util.concurrent.atomic.AtomicInteger()) { activity ->
            eventually { isEnabled(activity, "health_run_again") == true }
            assertEquals(false, isEnabled(activity, "health_save"))
            if (!Hardware.isTv(context)) assertEquals(false, isEnabled(activity, "health_share"))
        }
    }

    /** Merges nothing, saves nothing: restores the exact settings JSON that was there. */
    private fun <T> keepingSettings(body: () -> T): T {
        val prefs = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        val oldSettings = prefs.getString("json", null)
        try { return body() } finally {
            val restored = prefs.edit().apply { if (oldSettings == null) remove("json") else putString("json", oldSettings) }.commit()
            check(restored) { "could not restore the settings" }
        }
    }

    @Test fun newKeyExplainsSave() {
        keepingSettings {
            val before = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).getString("json", null)
            androidx.test.core.app.ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                val hint = tagged(activity!!, "automation_key_hint") as TextView
                assertEquals(View.GONE, hint.visibility)
                instrumentation.runOnMainSync { activity!!.window.decorView.findViewWithTag<View>("automation_new_key").performClick() }
                instrumentation.runOnMainSync {
                    assertEquals(View.VISIBLE, hint.visibility)
                    assertEquals("Press Save to use the new key. Saving stops the service; start it again to apply.", hint.text.toString())
                }
            }
            // Generating a key does not save it.
            assertEquals(before, context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).getString("json", null))
        }
    }

    private fun blocksOf(list: android.widget.ListView): List<String> {
        val rows = (list.adapter as android.widget.HeaderViewListAdapter).wrappedAdapter
        return (0 until rows.count).map { rows.getItem(it) as String }
    }

    private fun licensesList(activity: android.app.Activity): android.widget.ListView? = tagged(activity, "licenses_list") as? android.widget.ListView

    @Test fun licensesScreenListsTheNativeComponents() {
        keepingSettings {
            androidx.test.core.app.ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java)).use { scenario ->
                var settings: android.app.Activity? = null
                scenario.onActivity { settings = it }
                // Something typed and not saved must still be there after the licenses screen was open.
                var field: android.widget.EditText? = null
                instrumentation.runOnMainSync {
                    field = findEdit(settings!!.window.decorView)!!.apply { setText("typed, not saved") }
                    settings!!.window.decorView.findViewWithTag<View>("open_licenses").performClick()
                }
                eventually { GadgetApplication.visibleActivity.get() is LicensesActivity }
                val licenses = GadgetApplication.visibleActivity.get()!!
                eventually { licensesList(licenses) != null }
                val list = licensesList(licenses)!!
                // Every name is in the text, and each one is really on the screen once scrolled to.
                for (name in listOf("ExecuTorch", "esp-nn", "Opus")) {
                    var index = -1
                    instrumentation.runOnMainSync {
                        index = blocksOf(list).indexOfFirst { it.contains(name) }
                        assertTrue("$name is not in the text", index >= 0)
                        list.setSelectionFromTop(index + list.headerViewsCount, 0)
                    }
                    eventually {
                        var rows = emptyList<String>()
                        instrumentation.runOnMainSync { rows = texts(list) }
                        rows.any { it.contains(name) }
                    }
                }
                // The project's notice comes first, then the native components'.
                instrumentation.runOnMainSync {
                    val all = blocksOf(list)
                    assertTrue(all.indexOfFirst { it.contains("Muse Gadget Everywhere") } < all.indexOfFirst { it.contains("Third-party notices") })
                }
                instrumentation.runOnMainSync { licenses.finish() }
                eventually { GadgetApplication.visibleActivity.get() is SettingsActivity }
                instrumentation.runOnMainSync { assertEquals("typed, not saved", field!!.text.toString()) }
            }
        }
    }

    @Test fun licensesScreenScrollsWithTheDpad() {
        androidx.test.core.app.ActivityScenario.launch<LicensesActivity>(Intent(context, LicensesActivity::class.java)).use { scenario ->
            var activity: android.app.Activity? = null
            scenario.onActivity { activity = it }
            eventually { licensesList(activity!!) != null }
            val list = licensesList(activity!!)!!
            fun position(): Int { var at = 0; instrumentation.runOnMainSync { at = list.firstVisiblePosition * 100000 - (list.getChildAt(0)?.top ?: 0) }; return at }
            val start = position()
            // The first press may only move the focus out of touch mode; later ones scroll.
            repeat(8) { instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_DOWN) }
            eventually { position() > start }
            val down = position()
            repeat(8) { instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_UP) }
            eventually { position() < down }
        }
    }

    @Test fun shareShowsTheExistingFileError() {
        val stub = ShareStub(org.json.JSONObject().put("ok", false).put("status", 409)
            .put("error", "A file with this name is already in Muse's files"))
        withShare(stub, sendIntent("application/octet-stream", sharedFile("exists.bin", byteArrayOf(9))), true) { activity ->
            eventually { enabled(activity, "share_save") }
            click(activity, "share_save")
            eventually { chatTexts(activity).any { it.contains("A file with this name is already in Muse's files") } }
        }
    }

    @Test fun micDetectionIgnoresAStubBuiltInMic() {
        val builtIn = android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
        assertFalse(Hardware.micAvailable(false, intArrayOf(builtIn)))
        assertFalse(Hardware.micAvailable(false, intArrayOf()))
        assertTrue(Hardware.micAvailable(true, intArrayOf()))
        assertTrue(Hardware.micAvailable(true, intArrayOf(builtIn)))
        val external = listOf(
            android.media.AudioDeviceInfo.TYPE_USB_DEVICE, android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET)
        for (type in external) assertTrue("type $type", Hardware.micAvailable(false, intArrayOf(builtIn, type)))
        // A Bluetooth headset's microphone reaches a call, a voice note and dictation (ScoRoute
        // selects it), but not all-day Hey Muse listening, which never holds the SCO link open.
        val bluetooth = mutableListOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        if (android.os.Build.VERSION.SDK_INT >= 31) bluetooth.add(android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)
        for (type in bluetooth) {
            assertFalse("type $type", Hardware.micAvailable(false, intArrayOf(builtIn, type)))
            assertTrue("type $type", Hardware.callMicAvailable(false, intArrayOf(builtIn, type)))
        }
        assertFalse(Hardware.callMicAvailable(false, intArrayOf(builtIn)))
        // The Context overload delegates to the same rule.
        val declared = context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
        if (declared) assertTrue(Hardware.micAvailable(context))
    }

    @Test fun updateBroadcastStartsTheServiceOnlyWhenPaired() {
        org.junit.Assume.assumeFalse("needs an unpaired device",
            java.io.File(context.filesDir, "musegadget/pairing.json").exists())
        val before = GadgetService.lastState
        BootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        SystemClock.sleep(1500)
        assertEquals(before, GadgetService.lastState)
        assertTrue(BootReceiver.shouldStart(Intent.ACTION_MY_PACKAGE_REPLACED, true))
    }

    /** Opt-in on a device known to have no usable microphone, like the Chromecast: -e expectNoMic true. */
    @Test fun micIsAbsentWhereExpected() {
        org.junit.Assume.assumeTrue("needs a device without a microphone", InstrumentationRegistry.getArguments().getString("expectNoMic") == "true")
        assertFalse(Hardware.micAvailable(context))
    }

    /** Opt-in: set `settings put global http_proxy host:port` and pass -e expectProxy http://host:port. */
    @Test fun proxyFollowsTheGlobalSetting() {
        val expected = InstrumentationRegistry.getArguments().getString("expectProxy")
        org.junit.Assume.assumeTrue("needs a global proxy set from the shell", expected != null)
        assertEquals(expected, ProxyEnv.current(context).first)
    }

    /**
     * Opt-in, with a live HTTP CONNECT proxy behind the global setting (as for the test above): the health
     * screen names the proxy, and its network check reaches the Muse API through it. The proxy's own log
     * shows the CONNECT; this test only sees the screen.
     */
    @Test fun healthCheckReachesMuseThroughTheProxy() {
        val expected = InstrumentationRegistry.getArguments().getString("expectProxy")
        org.junit.Assume.assumeTrue("needs a live proxy set from the shell", expected != null)
        val shown = android.net.Uri.parse(expected).let { "${it.host}:${it.port}" }
        instrumentation.runOnMainSync {
            context.startActivity(Intent(context, ProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        eventually { GadgetApplication.visibleActivity.get() is ProbeActivity }
        val activity = GadgetApplication.visibleActivity.get()!!
        try {
            var rows = emptyList<String>()
            eventually(30000) {
                instrumentation.runOnMainSync { rows = texts(activity.window.decorView) }
                rows.any { it == "Network" } && rows.any { it.startsWith(context.getString(R.string.doctor_proxy_set, shown)) }
            }
            val network = rows.firstOrNull { it.contains("port 443") }
            assertNotNull("no network check result in $rows", network)
            assertTrue("network check: $network", network!!.contains("is reachable on port 443 through the proxy http://$shown"))
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }

    private fun shellOutput(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    /** Runs [body] with this app on (or off) the battery exemption list, and puts the list back as it was found. */
    private fun <T> withBatteryExemption(exempt: Boolean, body: () -> T): T {
        val power = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        fun set(on: Boolean) { shellOutput("dumpsys deviceidle whitelist ${if (on) "+" else "-"}${context.packageName}") }
        val before = power.isIgnoringBatteryOptimizations(context.packageName)
        set(exempt)
        try {
            assertEquals(exempt, power.isIgnoringBatteryOptimizations(context.packageName))
            return body()
        } finally { set(before) }
    }

    @Test fun batterySettingsAskAboutThisApp() = withBatteryExemption(false) {
        // The filter holds the data too, so a hit means the request named this app and no other.
        val filter = android.content.IntentFilter(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            addDataScheme("package"); addDataSchemeSpecificPart(context.packageName, android.os.PatternMatcher.PATTERN_LITERAL)
        }
        val monitor = instrumentation.addMonitor(filter, null, true)
        try {
            instrumentation.runOnMainSync {
                context.startActivity(Intent(context, ProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            eventually { GadgetApplication.visibleActivity.get() is ProbeActivity }
            val activity = GadgetApplication.visibleActivity.get()!!
            val button = tagged(activity, "probe_battery")!!
            instrumentation.runOnMainSync { button.performClick() }
            eventually { monitor.hits == 1 }
        } finally {
            instrumentation.removeMonitor(monitor)
            instrumentation.runOnMainSync { GadgetApplication.visibleActivity.get()?.finish() }
        }
    }

    @Test fun diagnosticsFollowTheBatteryStateWhenYouComeBackFromItsButton() = withBatteryExemption(false) {
        val runs = java.util.concurrent.atomic.AtomicInteger()
        val real = ProbeActivity.diagnoser
        ProbeActivity.diagnoser = { app -> runs.incrementAndGet(); real(app) }
        val filter = android.content.IntentFilter(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            addDataScheme("package")
        }
        val monitor = instrumentation.addMonitor(filter, null, true)
        try {
            instrumentation.runOnMainSync {
                context.startActivity(Intent(context, ProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            eventually { GadgetApplication.visibleActivity.get() is ProbeActivity }
            val activity = GadgetApplication.visibleActivity.get()!!
            fun rows(): List<String> { var all = emptyList<String>(); instrumentation.runOnMainSync { all = texts(activity.window.decorView) }; return all }
            fun resume() = instrumentation.runOnMainSync { instrumentation.callActivityOnResume(activity) }
            val limited = context.getString(R.string.doctor_battery_limited)
            val free = context.getString(R.string.doctor_battery_free)
            eventually(30000) { isEnabled(activity, "health_run_again") == true && rows().any { it.startsWith(limited) } }
            assertEquals(1, runs.get())

            // Coming back to the screen by itself is not a reason to look again.
            resume()
            Thread.sleep(500)
            assertEquals(1, runs.get())

            val button = tagged(activity, "probe_battery")!!
            instrumentation.runOnMainSync { button.performClick() }
            eventually { monitor.hits == 1 }
            shellOutput("dumpsys deviceidle whitelist +${context.packageName}")   // the user pressed Allow
            resume()
            eventually(30000) { rows().any { it.startsWith(free) } && isEnabled(activity, "health_run_again") == true }
            assertFalse(rows().any { it.startsWith(limited) })
            assertEquals(2, runs.get())
            assertTrue("the battery row of the prerequisites card must follow too: ${rows()}", rows().zipWithNext().any { it == context.getString(R.string.probe_row_battery) to context.getString(R.string.probe_true) })

            // Only once per press.
            resume()
            Thread.sleep(500)
            assertEquals(2, runs.get())
        } finally {
            ProbeActivity.diagnoser = real
            instrumentation.removeMonitor(monitor)
            instrumentation.runOnMainSync { GadgetApplication.visibleActivity.get()?.finish() }
        }
    }

    /** Back from the battery dialog while a check is still running: no second check at once, and one more when it is done. */
    @Test fun comingBackDuringACheckRunsExactlyOneMore() = withBatteryExemption(false) {
        val runs = java.util.concurrent.atomic.AtomicInteger()
        val gate = java.util.concurrent.Semaphore(0)
        val real = ProbeActivity.diagnoser
        ProbeActivity.diagnoser = { app -> runs.incrementAndGet(); gate.acquire(); real(app) }
        val filter = android.content.IntentFilter(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            addDataScheme("package")
        }
        val monitor = instrumentation.addMonitor(filter, null, true)
        try {
            instrumentation.runOnMainSync {
                context.startActivity(Intent(context, ProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            eventually { GadgetApplication.visibleActivity.get() is ProbeActivity }
            val activity = GadgetApplication.visibleActivity.get()!!
            fun resume() = instrumentation.runOnMainSync { instrumentation.callActivityOnResume(activity) }
            eventually { runs.get() == 1 }
            val button = tagged(activity, "probe_battery")!!
            instrumentation.runOnMainSync { button.performClick() }
            eventually { monitor.hits == 1 }
            resume()   // back from the dialog, with the first check still waiting
            Thread.sleep(500)
            assertEquals("never two checks at once", 1, runs.get())
            gate.release(2)
            eventually(30000) { runs.get() == 2 && isEnabled(activity, "health_run_again") == true }
            Thread.sleep(500)
            assertEquals("exactly one more", 2, runs.get())
        } finally {
            gate.release(10)
            ProbeActivity.diagnoser = real
            instrumentation.removeMonitor(monitor)
            instrumentation.runOnMainSync { GadgetApplication.visibleActivity.get()?.finish() }
        }
    }

    @Test fun batterySettingsFallBackToTheList() {
        instrumentation.runOnMainSync {
            context.startActivity(Intent(context, ProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        eventually { GadgetApplication.visibleActivity.get() is ProbeActivity }
        val activity = GadgetApplication.visibleActivity.get()!!
        try {
            withBatteryExemption(false) {
                val sent = mutableListOf<Intent>()
                instrumentation.runOnMainSync {
                    Startup.openBatterySettings(activity) { intent ->
                        sent.add(intent)
                        if (intent.action == android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            throw android.content.ActivityNotFoundException()
                    }
                }
                assertEquals(listOf(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), sent.map { it.action })
                assertEquals("package:${context.packageName}", sent[0].dataString)
            }
            withBatteryExemption(true) {
                val sent = mutableListOf<Intent>()
                instrumentation.runOnMainSync { Startup.openBatterySettings(activity) { sent.add(it) } }
                assertEquals(listOf(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), sent.map { it.action })
            }
            // A device with neither page says so and carries on.
            withBatteryExemption(false) {
                val sent = mutableListOf<Intent>()
                instrumentation.runOnMainSync {
                    Startup.openBatterySettings(activity) { sent.add(it); throw android.content.ActivityNotFoundException() }
                }
                assertEquals(2, sent.size)
            }
            // A vendor page that exists but is closed to other apps is the same as one that is missing.
            withBatteryExemption(false) {
                val sent = mutableListOf<Intent>()
                instrumentation.runOnMainSync {
                    Startup.openBatterySettings(activity) { sent.add(it); throw SecurityException() }
                }
                assertEquals(2, sent.size)
                instrumentation.runOnMainSync {
                    Startup.openSettings(activity, Intent(android.provider.Settings.ACTION_SETTINGS)) { throw SecurityException() }
                }
            }
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }

    /** The pairing screen on a TV: hiding "Open setup" must not throw the focus to the top of the screen. */
    @Test fun openSetupHandsItsFocusToCancel() {
        org.junit.Assume.assumeTrue("focus follows the D-pad only on a TV", Hardware.isTv(context))
        androidx.test.core.app.ActivityScenario.launch<PairActivity>(Intent(context, PairActivity::class.java)).use { scenario ->
            var screen: PairActivity? = null
            scenario.onActivity { screen = it }
            val pair = screen!!
            fun onMain(body: () -> Unit) = instrumentation.runOnMainSync(body)
            /** Main thread only. */
            fun view(tag: String) = pair.window.decorView.findViewWithTag<View>(tag)!!
            fun focused(tag: String): Boolean { var has = false; onMain { has = view(tag).hasFocus() }; return has }
            fun visibility(tag: String): Int { var v = -1; onMain { v = view(tag).visibility }; return v }

            // The start button had the focus: Cancel takes it, and it stays there when the start button returns.
            onMain { view("pair_start").requestFocus() }
            assertTrue(focused("pair_start"))
            onMain { pair.hideStartButton() }
            assertEquals(View.GONE, visibility("pair_start"))
            assertTrue("Cancel should have the focus", focused("pair_cancel"))
            onMain { pair.showStartButton() }
            assertEquals(View.VISIBLE, visibility("pair_start"))
            assertTrue("coming back must not take the focus", focused("pair_cancel"))

            // A user who moved on keeps their place.
            onMain { view("pair_token_input").requestFocus() }
            assertTrue(focused("pair_token_input"))
            onMain { pair.hideStartButton() }
            assertTrue(focused("pair_token_input"))
            onMain { pair.showStartButton() }
            assertTrue(focused("pair_token_input"))
        }
    }

    /** Paired, and Cancel has the focus: OK must start the service, not close the screen, and the button must be on screen. */
    @Test fun afterPairingTheFocusGoesToTheButtonThatStartsTheService() {
        org.junit.Assume.assumeTrue("focus follows the D-pad only on a TV", Hardware.isTv(context))
        androidx.test.core.app.ActivityScenario.launch<PairActivity>(Intent(context, PairActivity::class.java)).use { scenario ->
            var screen: PairActivity? = null
            scenario.onActivity { screen = it }
            val pair = screen!!
            fun onMain(body: () -> Unit) = instrumentation.runOnMainSync(body)
            fun view(tag: String) = pair.window.decorView.findViewWithTag<View>(tag)!!
            fun focused(tag: String): Boolean { var has = false; onMain { has = view(tag).hasFocus() }; return has }
            fun span(tag: String): Pair<Int, Int> {
                var r = 0 to 0
                onMain { val v = view(tag); val at = IntArray(2); v.getLocationInWindow(at); r = at[1] to at[1] + v.height }
                return r
            }

            // The order of a pairing: Open setup hides, the pairing ends with the button, then Open setup returns.
            onMain { view("pair_start").requestFocus() }
            onMain { pair.hideStartButton() }
            assertTrue(focused("pair_cancel"))
            onMain { pair.showContinueButton(); pair.showStartButton() }
            instrumentation.waitForIdleSync()
            Thread.sleep(500)
            assertTrue("the button that starts the service should have the focus", focused("pair_continue"))
            val area = span("pair_scroll"); val button = span("pair_continue")
            assertTrue("it must be on screen: area=$area button=$button", button.first >= area.first && button.second <= area.second)

            // A user who moved on keeps their place.
            onMain { view("pair_token_input").requestFocus() }
            onMain { pair.showContinueButton() }
            assertTrue(focused("pair_token_input"))
        }
    }

    /** After Open setup the status text grows by several lines; it and the focused Cancel must stay on a TV screen. */
    @Test fun setupTextAndCancelStayOnTheTvScreen() {
        org.junit.Assume.assumeTrue("focus follows the D-pad only on a TV", Hardware.isTv(context))
        val longName = "MuseGadget-" + "Living room TV on the second floor ".repeat(3).trim()
        for (text in listOf(
            context.getString(R.string.pair_setup_open, "MuseGadget-1a2b3c"),
            context.getString(R.string.pair_setup_rename, "MuseGadget-1a2b3c", longName),
        )) {
            androidx.test.core.app.ActivityScenario.launch<PairActivity>(Intent(context, PairActivity::class.java)).use { scenario ->
                var screen: PairActivity? = null
                scenario.onActivity { screen = it }
                val pair = screen!!
                fun onMain(body: () -> Unit) = instrumentation.runOnMainSync(body)
                onMain { pair.window.decorView.findViewWithTag<View>("pair_start").requestFocus() }
                onMain { pair.hideStartButton(); pair.setStatus(text) }
                instrumentation.waitForIdleSync()
                Thread.sleep(500)
                // [top, bottom] on the screen of the scroll area, the status text and Cancel.
                fun span(tag: String): Pair<Int, Int> {
                    var r = 0 to 0
                    onMain {
                        val v = pair.window.decorView.findViewWithTag<View>(tag)
                        val at = IntArray(2); v.getLocationInWindow(at); r = at[1] to at[1] + v.height
                    }
                    return r
                }
                val area = span("pair_scroll"); val status = span("pair_status"); val cancel = span("pair_cancel")
                val where = "area=$area status=$status cancel=$cancel for \"${text.take(20)}\""
                assertTrue("the text must start on screen: $where", status.first >= area.first && status.first < area.second)
                if (cancel.second - status.first <= area.second - area.first) {
                    assertTrue("the whole text must be on screen: $where", status.second <= area.second)
                    assertTrue("Cancel must be on screen: $where", cancel.second <= area.second)
                }
            }
        }
    }

    @Test fun proxyExclusionsDropTheLeadingWildcard() {
        // Android writes *.example.com; no_proxy matches subdomains with .example.com.
        assertEquals(".example.com,localhost,10.0.0.1,*", ProxyEnv.noProxy(arrayOf("*.example.com", "localhost", "10.0.0.1", "*")))
        assertEquals("", ProxyEnv.noProxy(emptyArray()))
        assertEquals("", ProxyEnv.noProxy(null))
    }

    private fun checkPrepared(result: Pair<ByteArray, String>) {
        val (bytes, mime) = result
        assertEquals("image/jpeg", mime)
        assertTrue("size ${bytes.size}", bytes.size <= 2 * 1024 * 1024)
        assertEquals(0xFF, bytes[0].toInt() and 0xFF)
        assertEquals(0xD8, bytes[1].toInt() and 0xFF)
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        assertTrue("long edge ${bounds.outWidth}x${bounds.outHeight}", maxOf(bounds.outWidth, bounds.outHeight) in 1..1600)
    }

    /** A 6000x4000 gray PNG streamed row by row, so small test heaps (API 24) never hold the full bitmap. */
    private fun writeBigPng(file: java.io.File) {
        val width = 6000; val height = 4000
        fun chunk(out: java.io.DataOutputStream, type: String, data: ByteArray) {
            val crc = java.util.zip.CRC32().apply { update(type.toByteArray(Charsets.US_ASCII)); update(data) }
            out.writeInt(data.size); out.write(type.toByteArray(Charsets.US_ASCII)); out.write(data); out.writeInt(crc.value.toInt())
        }
        java.io.DataOutputStream(file.outputStream().buffered()).use { out ->
            out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            val header = java.io.ByteArrayOutputStream()
            java.io.DataOutputStream(header).apply { writeInt(width); writeInt(height); write(byteArrayOf(8, 0, 0, 0, 0)) }
            chunk(out, "IHDR", header.toByteArray())
            val packed = java.io.ByteArrayOutputStream()
            val deflater = java.util.zip.DeflaterOutputStream(packed, java.util.zip.Deflater(1))
            val row = ByteArray(width + 1)
            val random = java.util.Random(7)
            for (y in 0 until height) {
                for (x in 1..width) row[x] = (((x / 40 + y / 40) * 7) + random.nextInt(2)).toByte()
                deflater.write(row)
            }
            deflater.finish()
            chunk(out, "IDAT", packed.toByteArray())
            chunk(out, "IEND", ByteArray(0))
        }
    }

    @Test fun imagePrepShrinksLargeAndConvertsHeic() {
        val png = java.io.File(context.cacheDir, "prep-test.png")
        writeBigPng(png)
        checkPrepared(ImagePrep.forMuse(context, android.net.Uri.fromFile(png)))
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            val bitmap = Modern.halfSize(png)
            val webp = java.io.File(context.cacheDir, "prep-test.webp")
            @Suppress("DEPRECATION")
            webp.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.WEBP, 90, it) }
            checkPrepared(ImagePrep.forMuse(context, android.net.Uri.fromFile(webp)))
        }
        val junk = java.io.File(context.cacheDir, "junk.png").apply { writeText("not an image") }
        try { ImagePrep.forMuse(context, android.net.Uri.fromFile(junk)); fail("expected a failure") }
        catch (e: IllegalArgumentException) { assertEquals("Can't read this image", e.message) }
    }

    @Test fun heicPhotoBecomesAShrunkenJpeg() {
        org.junit.Assume.assumeTrue("HEIC needs ImageDecoder (API 28+)", android.os.Build.VERSION.SDK_INT >= 28)
        val heic = java.io.File(context.cacheDir, "fixture.heic")
        instrumentation.context.assets.open("large.heic").use { input -> heic.outputStream().use { input.copyTo(it) } }
        checkPrepared(ImagePrep.forMuse(context, android.net.Uri.fromFile(heic)))
    }

    /** [reply] may be JSONObject.NULL: what the Muse sends when no answer came in time. */
    private class Stub(val gate: java.util.concurrent.CountDownLatch? = null, val reply: Any = "stub reply", val partial: Boolean = false) : ChatSender {
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): org.json.JSONObject {
            sent.add(text); gate?.await(20, java.util.concurrent.TimeUnit.SECONDS)
            // The shape upstream's send_and_wait gives: the acknowledgement is under "response", Muse's id under its "result".
            return org.json.JSONObject().put("ok", true).put("status", 200)
                .put("response", org.json.JSONObject().put("result", org.json.JSONObject().put("message_id", "mine-1")))
                .put("reply", reply).put("partial", partial)
        }
        override fun sendVoice(wav: ByteArray, waitS: Int) = org.json.JSONObject().put("ok", true)
        override fun upload(name: String, bytes: ByteArray, mime: String) = org.json.JSONObject().put("ok", true)
        @Volatile var historyRows: List<String> = emptyList()
        override fun history(limit: Int) = org.json.JSONObject().put("ok", true).put("messages",
            org.json.JSONArray(historyRows.map { org.json.JSONObject().put("role", "assistant").put("text", it) }))
    }

    private fun chatTexts(activity: android.app.Activity): List<String> {
        var rows = emptyList<String>()
        instrumentation.runOnMainSync { rows = texts(activity.window.decorView) }
        return rows
    }
    private fun chatView(activity: android.app.Activity, tag: String): View? {
        var v: View? = null
        instrumentation.runOnMainSync { v = activity.window.decorView.findViewWithTag(tag) }
        return v
    }

    @Test fun ackPrefersOwnMessageIdAndNeverMatchesByReplyToAlone() {
        fun ok(response: org.json.JSONObject) = org.json.JSONObject().put("ok", true).put("response", response)
        fun ids(own: String?, replyTo: String?) = org.json.JSONObject().also { o ->
            own?.let { o.put("message_id", it) }; replyTo?.let { o.put("reply_to_message_id", it) }
        }
        // Both shapes: {"response": {"result": {...}}} and the flat {"response": {...}}.
        for (wrap in listOf<(org.json.JSONObject) -> org.json.JSONObject>({ ok(org.json.JSONObject().put("result", it)) }, { ok(it) })) {
            assertNull("reply_to alone is no acknowledgement", ChatClient.acknowledgedId(wrap(ids(null, "m1"))))
            assertEquals("m9", ChatClient.acknowledgedId(wrap(ids("m9", "m1"))))
            assertEquals("m9", ChatClient.acknowledgedId(wrap(ids("m9", null))))
            assertNull("an empty id is none", ChatClient.acknowledgedId(wrap(ids("", "m1"))))
        }
        assertNull("only an ok result counts", ChatClient.acknowledgedId(
            org.json.JSONObject().put("ok", false).put("response", ids("m9", "m1"))))
        // End to end: the ack goes into the line and the older row it follows up stays.
        val older = ChatLine(true, "the first question", seq = 1).also { it.raw = it.text; it.historic = true; it.id = "m1" }
        val own = ChatLine(true, "again please", seq = 2).also { it.raw = it.text; it.historic = true; it.id = "m9" }
        val line = ChatLine(true, "again please", seq = 3).also {
            it.raw = it.text
            it.ack = ChatClient.acknowledgedId(ok(org.json.JSONObject().put("result", ids("m9", "m1"))))
        }
        assertEquals(listOf("m1"), HistoryMerge.merge(listOf(older, own), listOf(line)).filter { it.historic }.map { it.id })
        val onlyReplyTo = ChatLine(true, "again please", seq = 4).also {
            it.raw = it.text
            it.ack = ChatClient.acknowledgedId(ok(org.json.JSONObject().put("result", ids(null, "m1"))))
        }
        val kept = HistoryMerge.merge(listOf(older, own), listOf(onlyReplyTo)).filter { it.historic }.map { it.id }
        assertTrue("the older row stays: $kept", "m1" in kept)
    }

    @Test fun chatSurvivesSaveInstanceStateWhileStopped() {
        val old = ChatClient.sender; val stub = Stub()
        ChatClient.sender = stub; ChatModel.reset()
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                eventually { chatView(activity!!, "chat_send") != null }
                // What happens each time another screen (picker, recognizer) covers the activity.
                instrumentation.runOnMainSync { instrumentation.callActivityOnSaveInstanceState(activity!!, android.os.Bundle()) }
                instrumentation.runOnMainSync {
                    val box = findEdit(activity!!.window.decorView)!!
                    box.setText("[gadget test] caption")
                    activity!!.window.decorView.findViewWithTag<View>("chat_send").performClick()
                }
                eventually { chatTexts(activity!!).contains("stub reply") }
                val rows = chatTexts(activity!!)
                assertTrue(rows.any { it.contains("[gadget test] caption") })
                assertEquals(listOf("[gadget test] caption"), stub.sent.toList())
            }
        } finally { ChatClient.sender = old; ChatModel.reset() }
    }

    private fun findEdit(view: View): android.widget.EditText? {
        if (view is android.widget.EditText) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findEdit(view.getChildAt(i))?.let { return it }
        return null
    }

    @Test fun chatReplySurvivesRecreateMidSend() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val old = ChatClient.sender; val stub = Stub(gate)
        ChatClient.sender = stub; ChatModel.reset()
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                eventually { chatView(activity!!, "chat_send") != null }
                instrumentation.runOnMainSync {
                    findEdit(activity!!.window.decorView)!!.setText("[gadget test] mid-send")
                    activity!!.window.decorView.findViewWithTag<View>("chat_send").performClick()
                }
                eventually { stub.sent.size == 1 }
                assertFalse("Send is disabled in flight", chatView(activity!!, "chat_send")!!.isEnabled)
                scenario.recreate()
                scenario.onActivity { activity = it }
                eventually { chatView(activity!!, "chat_send") != null }
                assertFalse("still disabled after recreate", chatView(activity!!, "chat_send")!!.isEnabled)
                assertTrue(chatTexts(activity!!).any { it.contains("answering") })
                // A second tap must not send again.
                instrumentation.runOnMainSync { activity!!.window.decorView.findViewWithTag<View>("chat_send").performClick() }
                gate.countDown()
                eventually { chatTexts(activity!!).contains("stub reply") }
                assertEquals(1, chatTexts(activity!!).count { it == "stub reply" })
                assertEquals(1, stub.sent.size)
                eventually { chatView(activity!!, "chat_send")!!.isEnabled }
            }
        } finally { gate.countDown(); ChatClient.sender = old; ChatModel.reset() }
    }

    /** Stands in for the live subscription: the test pushes events through [listener] from its own thread. */
    private class FakeSubscriber : ChatSubscriber {
        @Volatile var listener: ChatListener? = null
        @Volatile var opened = 0
        val log = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sentJson = java.util.concurrent.CopyOnWriteArrayList<String?>()
        override fun subscribe(listener: ChatListener): ChatSubscription? {
            this.listener = listener; opened++
            return object : ChatSubscription {
                override fun sending() { log.add("sending") }
                override fun sent(responseJson: String?) { sentJson.add(responseJson); log.add("sent") }
                override fun close() { log.add("closed") }
            }
        }
        fun push(block: ChatListener.() -> Unit) { Thread { listener!!.block() }.also { it.start(); it.join() } }
    }

    @Test fun chatShowsTheReplyAsItStreams() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val old = ChatClient.sender; val stub = Stub(gate); val fake = FakeSubscriber()
        val oldSubscriber = ChatModel.subscriber
        ChatClient.sender = stub; ChatModel.reset(); ChatModel.subscriber = fake
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                eventually { chatView(activity!!, "chat_send") != null && fake.listener != null }
                instrumentation.runOnMainSync {
                    findEdit(activity!!.window.decorView)!!.setText("[gadget test] stream")
                    activity!!.window.decorView.findViewWithTag<View>("chat_send").performClick()
                }
                eventually { stub.sent.size == 1 }
                assertTrue(fake.log.contains("sending"))
                assertTrue(chatTexts(activity!!).any { it.contains("answering") })
                fake.push { onReply("r-stream-1", "First part", false) }
                eventually { chatTexts(activity!!).contains("First part") }
                assertFalse("the pending line became the reply", chatTexts(activity!!).any { it.contains("answering") })
                fake.push { onReply("r-stream-1", "First part, second part", false) }
                eventually { chatTexts(activity!!).contains("First part, second part") }
                assertFalse(chatTexts(activity!!).contains("First part"))
                assertEquals("one line, not one per chunk", 1, chatTexts(activity!!).count { it.startsWith("First part") })
                gate.countDown()
                eventually { chatTexts(activity!!).contains("stub reply") }
                assertFalse(chatTexts(activity!!).contains("First part, second part"))
                eventually { fake.log.contains("sent") }
                // The page hands over the whole send result; its acknowledgement is what live_chat reads.
                val handed = org.json.JSONObject(fake.sentJson.single()!!)
                assertEquals("mine-1", handed.getJSONObject("response").getJSONObject("result").getString("message_id"))
                // A late event for the same message must not add a second line.
                fake.push { onReply("r-stream-1", "stub reply", true) }
                Thread.sleep(300)
                assertEquals(1, chatTexts(activity!!).count { it == "stub reply" })
            }
            eventually { fake.log.contains("closed") }
        } finally { gate.countDown(); ChatClient.sender = old; ChatModel.subscriber = oldSubscriber; ChatModel.reset() }
    }

    @Test fun aReplyOfSeveralMessagesIsShownOnceEach() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val whole = "Part one\n\nPart two"
        val old = ChatClient.sender; val stub = Stub(gate, whole); val fake = FakeSubscriber()
        val oldSubscriber = ChatModel.subscriber
        ChatClient.sender = stub; ChatModel.reset(); ChatModel.subscriber = fake
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                eventually { chatView(activity!!, "chat_send") != null && fake.listener != null }
                instrumentation.runOnMainSync {
                    findEdit(activity!!.window.decorView)!!.setText("[gadget test] two messages")
                    activity!!.window.decorView.findViewWithTag<View>("chat_send").performClick()
                }
                eventually { stub.sent.size == 1 }
                fake.push { onReply("r-two-1", "Part one", true) }
                fake.push { onReply("r-two-2", "Part two", false) }
                eventually { chatTexts(activity!!).contains(whole) }
                assertFalse(chatTexts(activity!!).contains("Part two"))
                gate.countDown()
                eventually { fake.log.contains("sent") }
                // Replies reaching the page after the result are already in the final text.
                fake.push { onReply("r-two-2", "Part two", true) }
                fake.push { onReply("r-two-3", "Part two", true) }
                Thread.sleep(400)
                assertEquals(listOf(whole), ChatModel.lines.filter { !it.mine }.map { it.text })
                assertEquals(1, chatTexts(activity!!).count { it == whole })
            }
        } finally { gate.countDown(); ChatClient.sender = old; ChatModel.subscriber = oldSubscriber; ChatModel.reset() }
    }

    private fun sendAndAwaitResult(activity: android.app.Activity, stub: Stub, fake: FakeSubscriber, gate: java.util.concurrent.CountDownLatch, text: String) {
        eventually { chatView(activity, "chat_send") != null && fake.listener != null }
        instrumentation.runOnMainSync {
            findEdit(activity.window.decorView)!!.setText(text)
            activity.window.decorView.findViewWithTag<View>("chat_send").performClick()
        }
        eventually { stub.sent.size == 1 }
    }

    @Test fun aNewReplyJustAfterTheResultIsKeptUnlessTheResultHadIt() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val old = ChatClient.sender; val stub = Stub(gate, "I think so"); val fake = FakeSubscriber()
        val oldSubscriber = ChatModel.subscriber
        ChatClient.sender = stub; ChatModel.reset(); ChatModel.subscriber = fake
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                sendAndAwaitResult(activity!!, stub, fake, gate, "[gadget test] grace")
                gate.countDown()
                eventually { chatTexts(activity!!).contains("I think so") }
                // The result's own message arrives late, short chunk first: never shown twice.
                fake.push { onReply("late-own", "I", false) }
                fake.push { onReply("late-own", "I think so", true) }
                // A different answer starting within the grace period streams in as its own line.
                fake.push { onReply("late-new", "I", false) }
                Thread.sleep(300)
                assertFalse("held until it is done", chatTexts(activity!!).contains("I"))
                fake.push { onReply("late-new", "I am", false) }
                fake.push { onReply("late-new", "I am a different answer", true) }
                eventually { chatTexts(activity!!).contains("I am a different answer") }
                assertEquals(listOf("I think so", "I am a different answer"), ChatModel.lines.filter { !it.mine }.map { it.text })
                fake.push { onReply("late-new", "I am a different answer, really", true) }
                eventually { chatTexts(activity!!).contains("I am a different answer, really") }
                assertEquals(2, ChatModel.lines.count { !it.mine })
            }
        } finally { gate.countDown(); ChatClient.sender = old; ChatModel.subscriber = oldSubscriber; ChatModel.reset() }
    }

    @Test fun aPartialResultDoesNotCutTheStreamOff() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val old = ChatClient.sender; val stub = Stub(gate, "Half", partial = true); val fake = FakeSubscriber()
        val oldSubscriber = ChatModel.subscriber
        ChatClient.sender = stub; ChatModel.reset(); ChatModel.subscriber = fake
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                sendAndAwaitResult(activity!!, stub, fake, gate, "[gadget test] partial")
                fake.push { onReply("p1", "Half", false) }
                gate.countDown()
                eventually { fake.log.contains("sent") }
                fake.push { onReply("p1", "Half and the rest", true) }
                eventually { chatTexts(activity!!).contains("Half and the rest") }
                assertEquals(1, ChatModel.lines.count { !it.mine })
            }
        } finally { gate.countDown(); ChatClient.sender = old; ChatModel.subscriber = oldSubscriber; ChatModel.reset() }
    }

    @Test fun theSubscriptionPausesWhileTheAppIsStopped() {
        val old = ChatClient.sender; val fake = FakeSubscriber(); val oldSubscriber = ChatModel.subscriber
        val stub = Stub(); ChatClient.sender = stub; ChatModel.reset(); ChatModel.subscriber = fake
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                eventually { fake.opened == 1 }
                stub.historyRows = listOf("while stopped")
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)   // stopped
                eventually { fake.log.contains("closed") }
                ChatModel.retryMs = 50
                Thread.sleep(300)
                assertEquals("no retries while stopped", 1, fake.opened)
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                eventually { fake.opened == 2 }
                eventually { ChatModel.lines.any { it.text == "while stopped" } }
            }
        } finally { ChatModel.retryMs = 3000; ChatClient.sender = old; ChatModel.subscriber = oldSubscriber; ChatModel.reset() }
    }

    @Test fun messagesFromElsewhereAppear() {
        val old = ChatClient.sender; val stub = Stub(); val fake = FakeSubscriber()
        val oldSubscriber = ChatModel.subscriber
        ChatClient.sender = stub; ChatModel.reset(); ChatModel.subscriber = fake
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                eventually { fake.listener != null }
                fake.push { onUser("from the phone app") }
                fake.push { onReply("r-elsewhere", "an answer", true) }
                eventually { chatTexts(activity!!).any { it.contains("from the phone app") } && chatTexts(activity!!).contains("an answer") }
                assertTrue("no send is pending", ChatModel.lines.none { it.pending })
                // The subscription ends while the page is open: it opens again after the retry delay.
                val opened = fake.opened
                ChatModel.retryMs = 100
                fake.push { onEnded("Live chat disconnected") }
                eventually { fake.opened == opened + 1 }
                assertTrue(fake.log.contains("closed"))
                // Leaving the page closes it and stops the retries.
                instrumentation.runOnMainSync { activity!!.window.decorView.findViewWithTag<View>("nav_0").performClick() }
                eventually { fake.log.count { it == "closed" } >= 2 }
                val after = fake.opened
                Thread.sleep(400)
                assertEquals(after, fake.opened)
            }
        } finally { ChatModel.retryMs = 3000; ChatClient.sender = old; ChatModel.subscriber = oldSubscriber; ChatModel.reset() }
    }

    /** Run alone (-e class ...#defaultSenderNeedsNoEarlierChatClientCall) it is the very first use of ChatClient in the process. */
    @Test fun defaultSenderNeedsNoEarlierChatClientCall() {
        val idle = GadgetService.lastState == "stopped" || GadgetService.lastState == "error"
        val result = ChatClient.sender.history(20)
        assertNotEquals("UninitializedPropertyAccessException", result.optString("error"))
        assertTrue(result.has("ok"))
        // In a cloud run an earlier test may have connected the real service; then history can load.
        if (idle) assertFalse(result.optBoolean("ok"))
    }

    @Test fun chatHistoryIsFetchedEachTimeThePageOpens() {
        val old = ChatClient.sender; val stub = Stub()
        stub.historyRows = listOf("history A")
        ChatClient.sender = stub; ChatModel.reset()
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                eventually { chatTexts(activity!!).contains("history A") }
                instrumentation.runOnMainSync { activity!!.window.decorView.findViewWithTag<View>("nav_0").performClick() }
                stub.historyRows = listOf("history B")
                instrumentation.runOnMainSync { activity!!.window.decorView.findViewWithTag<View>("nav_5").performClick() }
                eventually { chatTexts(activity!!).contains("history B") }
                val rows = chatTexts(activity!!)
                assertFalse("A must be replaced, not kept", rows.contains("history A"))
                assertEquals(1, rows.count { it == "history B" })
            }
        } finally { ChatClient.sender = old; ChatModel.reset() }
    }

    @Test fun chatPageHidesDictationWithoutMic() {
        instrumentation.runOnMainSync {
            context.startActivity(Intent(context, ControlActivity::class.java).putExtra("page", 5).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        eventually { GadgetApplication.visibleActivity.get() is ControlActivity }
        val activity = GadgetApplication.visibleActivity.get()!!
        eventually {
            var found = false
            instrumentation.runOnMainSync { found = activity.window.decorView.findViewWithTag<View>("chat_send") != null }
            found
        }
        var dictate: View? = null
        instrumentation.runOnMainSync { dictate = activity.window.decorView.findViewWithTag("chat_dictate") }
        assertEquals(Hardware.callMicAvailable(context), dictate != null && dictate!!.visibility == View.VISIBLE)
    }

    @Test fun chatClientUsesTheReplaceableSender() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val old = ChatClient.sender
        ChatClient.sender = object : ChatSender {
            override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): org.json.JSONObject {
                calls.incrementAndGet(); return org.json.JSONObject().put("ok", true).put("reply", "stub")
            }
            override fun sendVoice(wav: ByteArray, waitS: Int) = org.json.JSONObject().put("ok", true)
            override fun upload(name: String, bytes: ByteArray, mime: String): org.json.JSONObject = org.json.JSONObject().put("ok", true)
            override fun history(limit: Int): org.json.JSONObject = org.json.JSONObject().put("ok", true).put("messages", org.json.JSONArray())
        }
        try {
            val latch = java.util.concurrent.CountDownLatch(1)
            var reply = ""
            instrumentation.runOnMainSync {
                ChatClient.send(context, "[gadget test] hi", null, null) { reply = it.optString("reply"); latch.countDown() }
            }
            assertTrue(latch.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("stub", reply); assertEquals(1, calls.get())
        } finally { ChatClient.sender = old }
    }

    private class ShareStub(val uploadReply: org.json.JSONObject = org.json.JSONObject().put("ok", true), val sendReply: Any = "share reply") : ChatSender {
        val sends = java.util.concurrent.atomic.AtomicInteger()
        val uploads = java.util.concurrent.atomic.AtomicInteger()
        val texts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sessions = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val waits = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val mimes = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val imageSizes = java.util.concurrent.CopyOnWriteArrayList<Int>()
        override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): org.json.JSONObject {
            sessions.add(sessionId); waits.add(waitS); mimes.add(mime); imageSizes.add(image?.size ?: 0)
            texts.add(text); sends.incrementAndGet(); return org.json.JSONObject().put("ok", true).put("reply", sendReply)
        }
        override fun sendVoice(wav: ByteArray, waitS: Int) = org.json.JSONObject().put("ok", true)
        override fun upload(name: String, bytes: ByteArray, mime: String): org.json.JSONObject { uploads.incrementAndGet(); return uploadReply }
        override fun history(limit: Int) = org.json.JSONObject().put("ok", true).put("messages", org.json.JSONArray())
    }

    private fun <T> withShare(stub: ChatSender, intent: Intent, running: Boolean? = null, body: (android.app.Activity) -> T): T =
        withShareScenario(stub, intent, running) { scenario -> body(scenario.activity()) }

    private fun <T> withShareScenario(stub: ChatSender, intent: Intent, running: Boolean? = null,
                                      body: (androidx.test.core.app.ActivityScenario<ShareActivity>) -> T): T {
        val old = ChatClient.sender
        ChatClient.sender = stub; ShareModel.reset()
        val oldRunning = ShareModel.serviceRunning
        ShareModel.serviceRunning = { running ?: false }
        try {
            androidx.test.core.app.ActivityScenario.launch<ShareActivity>(intent.setClass(context, ShareActivity::class.java)).use { scenario ->
                return body(scenario)
            }
        } finally { ChatClient.sender = old; ShareModel.reset(); ShareModel.serviceRunning = oldRunning }
    }
    private fun click(activity: android.app.Activity, tag: String) =
        instrumentation.runOnMainSync { activity.window.decorView.findViewWithTag<View>(tag).performClick() }

    @Test fun shareTextWaitsForConfirmation() {
        val stub = ShareStub()
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "[gadget test] shared words")
        withShare(stub, intent, true) { activity ->
            eventually { chatView(activity, "share_send") != null }
            Thread.sleep(3000)
            assertEquals(0, stub.sends.get()); assertEquals(0, stub.uploads.get())
            assertNotNull(chatView(activity, "share_send"))
            assertTrue(chatTexts(activity).any { it.contains("[gadget test] shared words") })
            click(activity, "share_send")
            eventually { chatTexts(activity).contains("share reply") }
            assertEquals(1, stub.sends.get())
        }
    }

    /** Exactly 32 KiB of UTF-8, in two-byte characters, so a count of characters would not reach the limit. */
    private val text32KiB = "[gadget test] ".let { it + "\u00e9".repeat((32 * 1024 - it.length) / 2) }

    @Test fun shareTextOf32KiBIsShownInFullAndSent() {
        assertEquals(32 * 1024, text32KiB.toByteArray(Charsets.UTF_8).size)
        val stub = ShareStub()
        withShare(stub, sendIntent("text/plain", text = text32KiB), true) { activity ->
            eventually { chatView(activity, "share_send") != null }
            // The preview is the only consent on this path: all of the text is on screen.
            assertTrue(chatTexts(activity).any { it == text32KiB })
            click(activity, "share_send")
            eventually { stub.sends.get() == 1 }
            assertEquals(listOf(text32KiB), stub.texts.toList())
        }
    }

    @Test fun shareTextOver32KiBIsRefusedAndNothingIsSent() {
        val stub = ShareStub()
        withShare(stub, sendIntent("text/plain", text = text32KiB + "a"), true) { activity ->
            eventually { chatTexts(activity).contains("This text is too long to send as a message (32 KB limit).") }
            assertNull(chatView(activity, "share_send")); assertNull(chatView(activity, "share_save"))
            Thread.sleep(1000)
        }
        assertEquals(0, stub.sends.get() + stub.uploads.get())
    }

    /** A content:// source owned by the test package (see TestFileProvider); the body is generated. */
    private fun sharedFile(name: String, bytes: ByteArray? = null, length: Long? = null): android.net.Uri {
        val query = if (bytes != null) "hex=" + bytes.joinToString("") { "%02x".format(it) } else "size=${length ?: 0}"
        return android.net.Uri.parse("content://ai.muse.gadgeteverywhere.test.files/$name?$query")
    }
    private fun sendIntent(type: String, stream: android.net.Uri? = null, text: String? = null) =
        Intent(Intent.ACTION_SEND).setType(type).apply {
            if (stream != null) putExtra(Intent.EXTRA_STREAM, stream)
            if (text != null) putExtra(Intent.EXTRA_TEXT, text)
        }
    private fun visibility(activity: android.app.Activity, tag: String): Int? {
        var v: Int? = null
        instrumentation.runOnMainSync { v = activity.window.decorView.findViewWithTag<View>(tag)?.visibility }
        return v
    }
    private fun enabled(activity: android.app.Activity, tag: String): Boolean {
        var v = false
        instrumentation.runOnMainSync { v = activity.window.decorView.findViewWithTag<View>(tag)?.isEnabled ?: false }
        return v
    }
    private fun waitIdle(activity: android.app.Activity) = eventually { !(activity as ShareActivity).state.busy }

    @Test fun shareOtherFileOffersSaveToMuseFiles() {
        val intent = sendIntent("application/pdf", sharedFile("doc.pdf", byteArrayOf(1, 2, 3)))
        withShare(ShareStub(), intent) { activity ->
            eventually { chatTexts(activity).contains("Save to Muse files") }
            assertFalse(chatTexts(activity).any { it.contains("Send to Muse") })
            assertTrue(chatTexts(activity).any { it.contains("doc.pdf") })
        }
    }

    @Test fun shareFileUploadsOnlyAfterTheButton() {
        val stub = ShareStub()
        withShare(stub, sendIntent("application/octet-stream", sharedFile("small.txt", "hi".toByteArray())), true) { activity ->
            eventually { chatView(activity, "share_save") != null }
            Thread.sleep(1000); assertEquals(0, stub.uploads.get())
            click(activity, "share_save")
            eventually { stub.uploads.get() == 1 }
        }
    }

    @Test fun readCappedStopsAtEightMiB() {
        val limit = 8L * 1024 * 1024
        assertEquals(limit.toInt(), ShareModel.readCapped(context, sharedFile("exact.bin", length = limit))!!.size)
        assertNull(ShareModel.readCapped(context, sharedFile("over.bin", length = limit + 1)))
        assertEquals(3, ShareModel.readCapped(context, sharedFile("tiny.bin", byteArrayOf(1, 2, 3)))!!.size)
    }

    @Test fun shareTooLargeFileNeverUploads() {
        val stub = ShareStub()
        withShare(stub, sendIntent("application/octet-stream", sharedFile("huge.bin", length = 8L * 1024 * 1024 + 1)), true) { activity ->
            eventually { enabled(activity, "share_save") }
            click(activity, "share_save")
            eventually { chatTexts(activity).contains("This file is too large (8 MB max)") }
            waitIdle(activity)
            assertEquals(0, stub.uploads.get())
        }
    }

    @Test fun shareRefusedUploadExplainsTheMuseDoesNotAcceptFiles() {
        val stub = ShareStub(org.json.JSONObject().put("ok", false).put("status", 403).put("error", "The Muse refused the upload (HTTP 403)"))
        withShare(stub, sendIntent("application/octet-stream", sharedFile("refused.bin", byteArrayOf(9))), true) { activity ->
            eventually { enabled(activity, "share_save") }
            click(activity, "share_save")
            eventually { chatTexts(activity).contains("Your Muse doesn't accept files from this device.") }
        }
    }

    @Test fun shareWithoutServiceOffersToOpenTheApp() {
        val stub = ShareStub()
        val intent = sendIntent("text/plain", text = "[gadget test] x")
        withShare(stub, intent, false) { activity ->
            eventually { visibility(activity, "share_open_app") == View.VISIBLE }
            assertEquals(View.VISIBLE, visibility(activity, "share_notice"))
            assertFalse(enabled(activity, "share_send"))
            click(activity, "share_send")
            Thread.sleep(1500); waitIdle(activity)
            assertEquals(0, stub.sends.get())
        }
        withShare(stub, intent, true) { activity ->
            eventually { enabled(activity, "share_send") }
            assertEquals(View.GONE, visibility(activity, "share_notice"))
            assertEquals(View.GONE, visibility(activity, "share_open_app"))
        }
    }

    @Test fun dpadReachesOpenTheAppWhenTheServiceIsStopped() {
        withShare(ShareStub(), sendIntent("text/plain", text = "[gadget test] x"), false) { activity ->
            eventually { visibility(activity, "share_open_app") == View.VISIBLE }
            eventually { chatView(activity, "share_caption")?.isFocused == true }
            // A real input event from the shell, as a TV remote would produce.
            eventually {
                instrumentation.uiAutomation.executeShellCommand("input keyevent 20").close()
                chatView(activity, "share_open_app")?.isFocused == true
            }
        }
    }

    @Test fun shareBadIntentsShowAnErrorInsteadOfCrashing() {
        val stub = ShareStub()
        val bad = listOf(
            sendIntent("text/plain"),
            sendIntent("text/plain", text = "   "),
            sendIntent("image/png"),
            Intent(Intent.ACTION_SEND))
        for (intent in bad) withShare(stub, intent) { activity ->
            eventually { chatTexts(activity).contains("Nothing to share was found in this request.") }
            assertNull(chatView(activity, "share_send")); assertNull(chatView(activity, "share_save"))
        }
        assertEquals(0, stub.sends.get() + stub.uploads.get())
    }

    @Test fun shareTextPlainRules() {
        val stub = ShareStub()
        // EXTRA_TEXT wins; a preview stream is ignored.
        withShare(stub, sendIntent("text/plain", sharedFile("preview.txt", byteArrayOf(1)), "[gadget test] words"), true) { activity ->
            eventually { chatView(activity, "share_send") != null }
            assertNull(chatView(activity, "share_save"))
            assertTrue(chatTexts(activity).any { it.contains("[gadget test] words") })
        }
        // Only a stream: a file.
        withShare(stub, sendIntent("text/plain", sharedFile("notes.txt", "hello".toByteArray())), true) { activity ->
            eventually { chatView(activity, "share_save") != null }
            assertNull(chatView(activity, "share_send"))
            assertTrue(chatTexts(activity).any { it.contains("notes.txt") })
            click(activity, "share_save")
            eventually { stub.uploads.get() == 1 }
        }
        assertEquals(0, stub.sends.get())
    }

    @Test fun shareRefusesPrivateAndUnresolvableSources() {
        val stub = ShareStub()
        val secret = java.io.File(context.filesDir, "musegadget/pairing-test.json").apply { parentFile!!.mkdirs(); writeText("secret") }
        try {
            val sources = listOf(
                android.net.Uri.fromFile(secret),
                android.net.Uri.parse("content://no.such.authority.example/x"),
                android.net.Uri.parse("content://ai.muse.gadgeteverywhere.androidx-startup/x"),
                android.net.Uri.parse("content://0@ai.muse.gadgeteverywhere.test.files/x"),
                android.net.Uri.parse("file://" + secret.absolutePath))
            for (uri in sources) for (type in listOf("application/pdf", "image/jpeg", "text/plain")) {
                withShare(stub, sendIntent(type, uri), true) { activity ->
                    eventually { chatTexts(activity).contains("This item can't be shared from here.") }
                    assertNull(chatView(activity, "share_send")); assertNull(chatView(activity, "share_save"))
                }
            }
            assertEquals(0, stub.sends.get() + stub.uploads.get())
        } finally { secret.delete() }
    }

    private fun launchShare(text: String) = androidx.test.core.app.ActivityScenario.launch<ShareActivity>(
        sendIntent("text/plain", text = text).setClass(context, ShareActivity::class.java))
    /** Another share in its own task, so the first one stays alive behind it (ActivityScenario would replace the task). */
    private fun launchOther(text: String, first: android.app.Activity): ShareActivity {
        instrumentation.runOnMainSync {
            context.startActivity(sendIntent("text/plain", text = text).setClass(context, ShareActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        }
        eventually { val v = GadgetApplication.visibleActivity.get(); v is ShareActivity && v !== first }
        return GadgetApplication.visibleActivity.get() as ShareActivity
    }
    private fun <T : android.app.Activity> androidx.test.core.app.ActivityScenario<T>.activity(): T {
        var a: T? = null; onActivity { a = it }; return a!!
    }
    private fun typeCaption(activity: android.app.Activity, text: String) =
        instrumentation.runOnMainSync { findEdit(activity.window.decorView)!!.setText(text) }
    private fun state(activity: android.app.Activity) = (activity as ShareActivity).state

    @Test fun anOlderSharesReplyNeverLandsOnANewerShare() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val stub = object : ChatSender {
            val sends = java.util.concurrent.atomic.AtomicInteger()
            override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): org.json.JSONObject {
                sends.incrementAndGet(); gate.await(20, java.util.concurrent.TimeUnit.SECONDS)
                return org.json.JSONObject().put("ok", true).put("reply", "reply for A")
            }
            override fun sendVoice(wav: ByteArray, waitS: Int) = org.json.JSONObject().put("ok", true)
            override fun upload(name: String, bytes: ByteArray, mime: String) = org.json.JSONObject().put("ok", true)
            override fun history(limit: Int) = org.json.JSONObject().put("ok", true).put("messages", org.json.JSONArray())
        }
        val old = ChatClient.sender
        val oldRunning = ShareModel.serviceRunning
        ChatClient.sender = stub; ShareModel.reset(); ShareModel.serviceRunning = { true }
        var a: androidx.test.core.app.ActivityScenario<ShareActivity>? = null
        val others = mutableListOf<android.app.Activity>()
        try {
            a = launchShare("[gadget test] A")
            val activityA = a.activity()
            eventually { enabled(activityA, "share_send") }
            click(activityA, "share_send")
            eventually { stub.sends.get() == 1 }
            val activityB = launchOther("[gadget test] B", activityA); others.add(activityB)
            eventually { enabled(activityB, "share_send") }
            gate.countDown()
            eventually { state(activityA).done }
            assertFalse(chatTexts(activityB).contains("reply for A"))
            assertTrue("B's button must stay usable", enabled(activityB, "share_send"))
            assertFalse(state(activityB).done); assertFalse(state(activityB).busy); assertNull(state(activityB).status)
        } finally {
            gate.countDown(); instrumentation.runOnMainSync { others.forEach { it.finish() } }; a?.close()
            ChatClient.sender = old; ShareModel.serviceRunning = oldRunning
            eventually { ShareModel.size() == 0 }; ShareModel.reset()
        }
    }

    @Test fun resumingAnOlderShareShowsItsOwnStateAndCaption() {
        val stub = ShareStub()
        val old = ChatClient.sender; val oldRunning = ShareModel.serviceRunning
        ChatClient.sender = stub; ShareModel.reset(); ShareModel.serviceRunning = { true }
        var a: androidx.test.core.app.ActivityScenario<ShareActivity>? = null
        val others = mutableListOf<android.app.Activity>()
        try {
            a = launchShare("[gadget test] A text")
            val activityA = a.activity()
            eventually { enabled(activityA, "share_send") }
            typeCaption(activityA, "CA")
            val activityB = launchOther("[gadget test] B text", activityA); others.add(activityB)
            eventually { enabled(activityB, "share_send") }
            typeCaption(activityB, "CB")
            click(activityB, "share_send")
            eventually { state(activityB).done }
            assertEquals(listOf("CB\n\n[gadget test] B text"), stub.texts.toList())
            val bStatus = state(activityB).status
            // Back to A: it shows its own state, not B's, and its Send is usable.
            instrumentation.runOnMainSync { instrumentation.callActivityOnResume(activityA) }
            assertFalse(state(activityA).done)
            assertNull(state(activityA).status)
            assertTrue(enabled(activityA, "share_send"))
            assertEquals("CA", state(activityA).caption.ifEmpty { var t = ""; instrumentation.runOnMainSync { t = findEdit(activityA.window.decorView)!!.text.toString() }; t })
            click(activityA, "share_send")
            eventually { state(activityA).done }
            assertEquals(listOf("CB\n\n[gadget test] B text", "CA\n\n[gadget test] A text"), stub.texts.toList())
            // A cannot be sent twice; B was not touched.
            click(activityA, "share_send"); Thread.sleep(500)
            assertEquals(2, stub.sends.get())
            assertTrue(state(activityB).done); assertEquals(bStatus, state(activityB).status); assertEquals("CB", state(activityB).caption)
        } finally {
            instrumentation.runOnMainSync { others.forEach { it.finish() } }; a?.close()
            ChatClient.sender = old; ShareModel.serviceRunning = oldRunning
            eventually { ShareModel.size() == 0 }; ShareModel.reset()
        }
    }

    @Test fun recreatingAnOlderShareLeavesTheNewerOneAlone() {
        val stub = ShareStub()
        val old = ChatClient.sender; val oldRunning = ShareModel.serviceRunning
        ChatClient.sender = stub; ShareModel.reset(); ShareModel.serviceRunning = { true }
        var a: androidx.test.core.app.ActivityScenario<ShareActivity>? = null
        val others = mutableListOf<android.app.Activity>()
        try {
            a = launchShare("[gadget test] A text")
            val activityA = a.activity()
            eventually { enabled(activityA, "share_send") }
            typeCaption(activityA, "CA")
            val tokenA = state(activityA).token
            val activityB = launchOther("[gadget test] B text", activityA); others.add(activityB)
            eventually { enabled(activityB, "share_send") }
            click(activityB, "share_send")
            eventually { state(activityB).done }
            val bState = state(activityB); val bStatus = bState.status
            instrumentation.runOnMainSync { activityA.recreate() }
            eventually { a.activity() !== activityA }
            assertEquals(tokenA, state(a.activity()).token)
            val sizeNow = ShareModel.size()
            assertEquals(2, sizeNow)
            assertSame(bState, state(activityB)); assertTrue(bState.done); assertFalse(bState.busy); assertEquals(bStatus, bState.status)
            assertEquals(tokenA, ShareModel.entry(tokenA).token)
            assertEquals("CA", ShareModel.entry(tokenA).caption)
            assertEquals(1, stub.sends.get())
        } finally {
            instrumentation.runOnMainSync { others.forEach { it.finish() } }; a?.close()
            ChatClient.sender = old; ShareModel.serviceRunning = oldRunning
            eventually { ShareModel.size() == 0 }; ShareModel.reset()
        }
    }

    // ---- automation entry point ----
    private val replyAction = "ai.muse.gadgeteverywhere.test.REPLY"
    // A fixed test key, 0-f twice. Built at run time so the credential scan doesn't take it for a real one.
    private val goodKey = (0 until 32).joinToString("") { "%x".format(it % 16) }

    private class Replies : android.content.BroadcastReceiver() {
        val got = java.util.concurrent.LinkedBlockingQueue<android.os.Bundle>()
        override fun onReceive(c: android.content.Context, i: Intent) { got.add(i.extras ?: android.os.Bundle()) }
    }

    /** Runs [body], then [cleanup]. A cleanup failure after a failed body is attached to it as suppressed instead of replacing it. */
    private fun <T> thenCleanUp(body: () -> T, cleanup: () -> Unit): T {
        val result = try { body() } catch (primary: Throwable) {
            try { cleanup() } catch (secondary: Throwable) { primary.addSuppressed(secondary) }
            throw primary
        }
        cleanup()
        return result
    }

    /** A null [running] or [stub] keeps the real service check or the real sender. */
    private fun <T> withAutomation(enabled: Boolean, running: Boolean?, stub: ChatSender?, key: String = goodKey, body: (Replies) -> T): T {
        val prefs = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        val oldSettings = prefs.getString("json", null)
        // Only this test's keys change: a real device keeps its own settings, and gets the exact old JSON back.
        val merged = try { org.json.JSONObject(oldSettings ?: "{}") } catch (_: org.json.JSONException) { org.json.JSONObject() }
        val old = ChatClient.sender; val oldRunning = ShareModel.serviceRunning
        val replies = Replies()
        var registered = false
        return thenCleanUp({
            AppSettings.write(context, merged.put(Automation.KEY_ENABLED, enabled).put(Automation.KEY_SECRET, key))
            if (stub != null) ChatClient.sender = stub
            if (running != null) ShareModel.serviceRunning = { running }
            SendToMuseReceiver.resetLimiter()
            val filter = android.content.IntentFilter(replyAction)
            if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(replies, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(replies, filter)
            registered = true
            body(replies)
        }) {
            val restored = prefs.edit().apply { if (oldSettings == null) remove("json") else putString("json", oldSettings) }.commit()
            ChatClient.sender = old; ShareModel.serviceRunning = oldRunning
            SendToMuseReceiver.resetLimiter()
            if (registered) context.unregisterReceiver(replies)
            check(restored) { "could not restore the settings" }
        }
    }

    private var replyCode = 0
    private fun broadcast(key: String?, text: String? = "[gadget test] hello", reply: PendingIntent? = null, with: (Intent) -> Unit = {}) {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val reply = reply ?: PendingIntent.getBroadcast(context, replyCode++, Intent(replyAction).setPackage(context.packageName), flags)
        val intent = Intent("ai.muse.gadgeteverywhere.action.SEND_TO_MUSE").setClass(context, SendToMuseReceiver::class.java)
        if (key != null) intent.putExtra("key", key)
        if (text != null) intent.putExtra("text", text)
        intent.putExtra("reply", reply); with(intent)
        context.sendBroadcast(intent)
    }
    private fun next(r: Replies): android.os.Bundle = r.got.poll(15, java.util.concurrent.TimeUnit.SECONDS) ?: throw AssertionError("no reply")

    @Test fun automationRejectsWhenDisabled() {
        val stub = ShareStub()
        withAutomation(false, true, stub) { r ->
            broadcast(goodKey); val b = next(r)
            assertFalse(b.getBoolean("ok")); assertEquals("Automation is off", b.getString("error")); assertEquals(0, stub.sends.get())
        }
    }

    @Test fun automationRejectsWrongKey() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            for (k in listOf("wrong", "", null)) {
                broadcast(k); val b = next(r)
                assertFalse(b.getBoolean("ok")); assertEquals("Wrong key", b.getString("error"))
                assertFalse(b.toString().contains(goodKey))
            }
            assertEquals(0, stub.sends.get())
        }
    }

    @Test fun automationForwardsAndReplies() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            broadcast(goodKey, "[gadget test] hello") { it.putExtra("session_id", "side1").putExtra("wait_s", 500) }
            val b = next(r)
            assertTrue(b.getBoolean("ok")); assertEquals("share reply", b.getString("reply"))
            assertEquals(listOf("[gadget test] hello"), stub.texts.toList())
            assertEquals("side1", stub.sessions.last()); assertEquals(120, stub.waits.last())
            broadcast(goodKey, "   "); assertEquals("No message text", next(r).getString("error"))
            assertEquals(1, stub.sends.get())
        }
    }

    @Test fun automationRateLimitsBursts() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            repeat(31) { broadcast(goodKey) }
            val replies = (0 until 31).map { next(r) }
            assertEquals(30, replies.count { it.getBoolean("ok") })
            val limited = replies.filter { !it.getBoolean("ok") }
            assertEquals(1, limited.size); assertEquals("Too many messages", limited[0].getString("error"))
            assertEquals(30, stub.sends.get())
        }
    }

    @Test fun automationWrongKeySpamDoesNotUseTheBudget() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            repeat(40) { broadcast("bad$it") }
            broadcast(goodKey)
            val replies = mutableListOf<android.os.Bundle>()
            while (replies.none { it.getBoolean("ok") }) replies.add(next(r))
            Thread.sleep(2000)
            while (true) replies.add(r.got.poll() ?: break)
            // Rejection replies have their own small budget; the good key is still delivered.
            val rejected = replies.filter { !it.getBoolean("ok") }
            assertTrue(rejected.all { it.getString("error") == "Wrong key" })
            assertEquals(10, rejected.size)
            assertEquals(1, replies.count { it.getBoolean("ok") }); assertEquals(1, stub.sends.get())
        }
    }

    @Test fun automationRejectsAWrongKeyOfTheSameLength() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            for (k in listOf("fedcba9876543210fedcba9876543210", goodKey.dropLast(1) + "e")) {
                assertEquals(goodKey.length, k.length)
                broadcast(k); val b = next(r)
                assertFalse(b.getBoolean("ok")); assertEquals("Wrong key", b.getString("error"))
            }
            assertEquals(0, stub.sends.get())
        }
    }

    /**
     * An app with no permissions aims a broadcast PendingIntent at this receiver and puts that same
     * PendingIntent in its own reply extra. Each reply would deliver the request again, forever.
     */
    private fun selfReplyingCalls(mutability: Int): Int {
        val request = Intent(Automation.ACTION).setClass(context, SendToMuseReceiver::class.java)
            .putExtra("key", "wrong").putExtra("text", "[gadget test] loop")
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or mutability
        val first = PendingIntent.getBroadcast(context, 4242, request, flags)
        val loop = PendingIntent.getBroadcast(context, 4242, Intent(request).putExtra("reply", first), flags)
        SendToMuseReceiver.resetLimiter(); SendToMuseReceiver.received.set(0)
        try {
            loop.send()
            Thread.sleep(3000)
            return SendToMuseReceiver.received.get()
        } finally { loop.cancel(); Thread.sleep(500) }
    }

    @Test fun automationReplyCannotLoopBackIntoTheReceiver() {
        val stub = ShareStub()
        val mutable = if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        withAutomation(false, true, stub) { _ ->
            for (mutability in listOf(mutable, PendingIntent.FLAG_IMMUTABLE)) {
                val calls = selfReplyingCalls(mutability)
                assertTrue("the receiver ran $calls times in 3 s (mutability $mutability)", calls in 1..11)
            }
            assertEquals(0, stub.sends.get())
        }
    }

    @Test fun automationDropsARequestThatAlreadyCarriesAResult() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            broadcast(goodKey) { it.putExtra("ok", false) }
            Thread.sleep(3000)
            assertNull(r.got.poll()); assertEquals(0, stub.sends.get())
            broadcast(goodKey); assertTrue(next(r).getBoolean("ok")); assertEquals(1, stub.sends.get())
        }
    }

    @Test fun automationDoesNotFireImmutableReplies() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 31)
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val immutable = PendingIntent.getBroadcast(context, 77, Intent(replyAction).setPackage(context.packageName), flags)
            for (k in listOf("wrong", goodKey)) broadcast(k, reply = immutable)
            eventually { stub.sends.get() == 1 }
            Thread.sleep(3000)
            assertNull(r.got.poll())
        }
    }

    @Test fun automationFailsWhenServiceStopped() {
        val stub = ShareStub()
        withAutomation(true, false, stub) { r ->
            val before = GadgetService.lastState
            broadcast(goodKey); val b = next(r)
            assertFalse(b.getBoolean("ok")); assertEquals("Service isn't running", b.getString("error"))
            assertEquals(0, stub.sends.get()); assertEquals(before, GadgetService.lastState)
        }
    }

    @Test fun automationIgnoresNonStringExtrasWithoutCrashing() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            broadcast(null) { it.putExtra("key", 12345) }
            assertEquals("Wrong key", next(r).getString("error"))
            broadcast(goodKey) { it.putExtra("text", 7).putExtra("wait_s", "x") }
            assertEquals("No message text", next(r).getString("error"))
            broadcast(goodKey); assertTrue(next(r).getBoolean("ok")); assertEquals(1, stub.sends.get())
        }
    }

    @Test fun automationDoesNotFireNonBroadcastReplies() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 31)
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val activityReply = PendingIntent.getActivity(context, 99, Intent(context, ShareActivity::class.java).setAction("x").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
            for (k in listOf("wrong", goodKey)) broadcast(k, reply = activityReply)
            eventually { stub.sends.get() == 1 }
            Thread.sleep(3000)
            assertFalse(GadgetApplication.visibleActivity.get() is ShareActivity)
            assertNull(r.got.poll())
        }
    }

    @Test fun automationRefusesUnsafeOrBrokenImages() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            val secret = java.io.File(context.filesDir, "automation-secret.png").apply { writeText("x") }
            try {
                for (u in listOf("file://" + secret.absolutePath, "content://ai.muse.gadgeteverywhere.androidx-startup/x", "content://no.such.authority.example/x")) {
                    broadcast(goodKey) { it.putExtra("image_uri", u) }
                    val b = next(r); assertFalse(b.getBoolean("ok")); assertEquals("Can't use this image", b.getString("error"))
                }
                broadcast(goodKey) { it.putExtra("image_uri", sharedFile("junk.png", byteArrayOf(1, 2, 3)).toString()) }
                val b = next(r); assertFalse(b.getBoolean("ok")); assertEquals("Can't read this image", b.getString("error"))
                assertEquals(0, stub.sends.get())
            } finally { secret.delete() }
        }
    }

    @Test fun automationSendsAPreparedImage() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            val bmp = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
            val png = java.io.ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            broadcast(goodKey) { it.putExtra("image_uri", sharedFile("ok.png", png).toString()) }
            assertTrue(next(r).getBoolean("ok"))
            assertEquals("image/jpeg", stub.mimes.last()); assertTrue(stub.imageSizes.last() > 0)
        }
    }

    // ---- a send Muse acknowledged without an answer: the reply is JSON null ----

    /** Android's org.json, where optString turns JSON null into "null"; a host JVM has no such org.json. */
    @Test fun replyTextIsEmptyForMissingOrNull() {
        fun parsed(json: String) = org.json.JSONObject(json)
        assertEquals("", ChatClient.replyText(parsed("""{"ok":true,"reply":null,"detail":"no answer"}""")))
        assertEquals("", ChatClient.replyText(parsed("""{"ok":true}""")))
        assertEquals("", ChatClient.replyText(org.json.JSONObject().put("reply", org.json.JSONObject.NULL)))
        assertEquals("", ChatClient.replyText(parsed("""{"ok":true,"reply":""}""")))
        assertEquals("pong", ChatClient.replyText(parsed("""{"ok":true,"reply":"pong"}""")))
        assertEquals("null", ChatClient.replyText(parsed("""{"ok":true,"reply":"null"}""")))
    }

    @Test fun chatPageShowsNoReplyInsteadOfNull() {
        val old = ChatClient.sender
        ChatClient.sender = Stub(reply = org.json.JSONObject.NULL); ChatModel.reset()
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                eventually { chatView(activity!!, "chat_send") != null }
                instrumentation.runOnMainSync {
                    findEdit(activity!!.window.decorView)!!.setText("[gadget test] no answer")
                    activity!!.window.decorView.findViewWithTag<View>("chat_send").performClick()
                }
                eventually { chatTexts(activity!!).contains(context.getString(R.string.chat_no_reply)) }
                assertFalse(chatTexts(activity!!).contains("null"))
            }
        } finally { ChatClient.sender = old; ChatModel.reset() }
    }

    @Test fun shareShowsNoReplyInsteadOfNull() {
        withShare(ShareStub(sendReply = org.json.JSONObject.NULL), sendIntent("text/plain", text = "[gadget test] no answer"), true) { activity ->
            eventually { enabled(activity, "share_send") }
            click(activity, "share_send")
            eventually { state(activity).done }
            assertEquals(context.getString(R.string.chat_no_reply), state(activity).status)
            assertFalse(chatTexts(activity).contains("null"))
        }
    }

    @Test fun voiceShowsNoReplyInsteadOfNull() {
        val old = ChatClient.sender
        ChatClient.sender = Stub(reply = org.json.JSONObject.NULL)
        try {
            androidx.test.core.app.ActivityScenario.launch<VoiceActivity>(Intent(context, VoiceActivity::class.java)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                instrumentation.runOnMainSync {
                    findEdit(activity!!.window.decorView)!!.setText("[gadget test] no answer")
                    findButton(activity!!.window.decorView, context.getString(R.string.voice_send))!!.performClick()
                }
                eventually { chatTexts(activity!!).contains(context.getString(R.string.chat_no_reply)) }
                assertFalse(chatTexts(activity!!).contains("null"))
            }
        } finally { ChatClient.sender = old }
    }

    private fun findButton(view: View, text: String): android.widget.Button? {
        if (view is android.widget.Button && view.text.toString() == text) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findButton(view.getChildAt(i), text)?.let { return it }
        return null
    }

    @Test fun automationRepliesEmptyTextForAMissingAnswer() {
        withAutomation(true, true, ShareStub(sendReply = org.json.JSONObject.NULL)) { r ->
            broadcast(goodKey); val b = next(r)
            assertTrue(b.getBoolean("ok")); assertEquals("", b.getString("reply"))
        }
    }

    // ---- the TV keyboard opens only when the user picks a text field ----

    private fun imeShown(): Boolean {
        val out = android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("dumpsys input_method"))
            .bufferedReader().use { it.readText() }
        return Regex("mInputShown=(true|false)").find(out)?.groupValues?.get(1) == "true"
    }
    private fun settledWithFocus(activity: android.app.Activity) {
        eventually { var focused = false; instrumentation.runOnMainSync { focused = activity.hasWindowFocus() }; focused }
        Thread.sleep(1500)   // the keyboard opens shortly after the window gains focus, if it is going to
    }
    private fun tvOnly() = org.junit.Assume.assumeTrue("the keyboard opens by itself only on large screens such as TVs", Hardware.isTv(context))

    @Test fun tvShareKeyboardOpensOnlyWhenTheCaptionIsPicked() {
        tvOnly()
        withShare(ShareStub(), sendIntent("text/plain", text = "[gadget test] x"), true) { activity ->
            eventually { chatView(activity, "share_caption")?.isFocused == true }
            settledWithFocus(activity)
            assertFalse("the keyboard opened by itself", imeShown())
            // OK on the remote picks the focused caption field.
            instrumentation.uiAutomation.executeShellCommand("input keyevent 23").close()
            eventually(5000) { imeShown() }
            instrumentation.uiAutomation.executeShellCommand("input keyevent 4").close()
            eventually(5000) { !imeShown() }
        }
    }

    @Test fun tvVoiceKeyboardStaysClosedAtStart() {
        tvOnly()
        androidx.test.core.app.ActivityScenario.launch<VoiceActivity>(Intent(context, VoiceActivity::class.java)).use { scenario ->
            var activity: android.app.Activity? = null
            scenario.onActivity { activity = it }
            settledWithFocus(activity!!)
            assertFalse("the keyboard opened by itself", imeShown())
        }
    }

    @Test fun tvNoPageOpensTheKeyboardAtStart() {
        tvOnly()
        for (page in listOf(AlarmsActivity::class.java, SettingsActivity::class.java, CameraActivity::class.java, VoiceActivity::class.java))
            androidx.test.core.app.ActivityScenario.launch<android.app.Activity>(Intent(context, page)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                settledWithFocus(activity!!)
                assertFalse("${page.simpleName}: the keyboard opened by itself", imeShown())
            }
    }

    @Test fun tvChatKeyboardStaysClosedAtStart() {
        tvOnly()
        val old = ChatClient.sender
        ChatClient.sender = Stub(); ChatModel.reset()
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                eventually { chatView(activity!!, "chat_send") != null }
                settledWithFocus(activity!!)
                assertFalse("the keyboard opened by itself", imeShown())
            }
        } finally { ChatClient.sender = old; ChatModel.reset() }
    }

    // ---- Task 9: polish ----

    private val tooLongText = "This text is too long to send as a message (32 KB limit)."

    @Test fun shareLimitCountsTheCaption() {
        // 20 bytes below the limit, so a caption decides whether the whole message fits.
        val body = "[gadget test] " + "a".repeat(32 * 1024 - 20 - 14)
        assertEquals(32 * 1024 - 20, body.toByteArray(Charsets.UTF_8).size)
        val stub = ShareStub()
        withShare(stub, sendIntent("text/plain", text = body), true) { activity ->
            eventually { chatView(activity, "share_send") != null }
            assertTrue("the text alone fits", enabled(activity, "share_send"))
            // Two-byte characters: 10 of them are 20 bytes + the 2-byte separator, over by 2 (10 characters + 2 would fit).
            typeCaption(activity, "é".repeat(10))
            eventually { chatTexts(activity).contains(tooLongText) }
            assertFalse(enabled(activity, "share_send"))
            click(activity, "share_send")
            Thread.sleep(500)
            assertEquals("nothing is sent over the limit", 0, stub.sends.get())
            // 9 characters are 18 bytes + 2: exactly 32 KiB.
            typeCaption(activity, "é".repeat(9))
            eventually { enabled(activity, "share_send") }
            assertFalse(chatTexts(activity).contains(tooLongText))
            click(activity, "share_send")
            eventually { stub.sends.get() == 1 }
            assertEquals(32 * 1024, stub.texts[0].toByteArray(Charsets.UTF_8).size)
        }
    }

    private fun scrollOf(activity: android.app.Activity): android.widget.ScrollView? {
        var found: android.widget.ScrollView? = null
        fun walk(v: View) { if (found == null && v is android.widget.ScrollView) found = v else if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }
        instrumentation.runOnMainSync { walk(activity.window.decorView) }
        return found
    }

    @Test fun sharePreviewOpensAtTheTop() {
        val stub = ShareStub()
        val long = "[gadget test] " + "line of shared text\n".repeat(1500)
        withShare(stub, sendIntent("text/plain", text = long), true) { activity ->
            eventually { chatView(activity, "share_caption") != null }
            val scroll = scrollOf(activity)!!
            Thread.sleep(1000)   // layout and any scroll-into-view for the focused field have settled
            var scrollY = -1; var focused = false
            instrumentation.runOnMainSync { scrollY = scroll.scrollY; focused = activity.window.decorView.findViewWithTag<View>("share_caption").isFocused }
            assertEquals("the preview starts at the first line", 0, scrollY)
            assertTrue("focus is on the first focusable view", focused)
        }
    }

    @Test fun shareReadsTheProviderOffTheMainThread() {
        val stub = ShareStub()
        // The test provider sleeps 3 s in query() and again in getType().
        val slow = android.net.Uri.parse("content://ai.muse.gadgeteverywhere.test.files/slow.bin?size=10&delay=3000")
        withShare(stub, sendIntent("application/octet-stream", stream = slow), true) { activity ->
            assertTrue("Loading… shows first", chatTexts(activity).contains("Loading…"))
            val start = SystemClock.elapsedRealtime()
            instrumentation.runOnMainSync { }
            assertTrue("the main thread answers at once", SystemClock.elapsedRealtime() - start < 1000)
            assertNull(chatView(activity, "share_save"))
            eventually(30000) { chatView(activity, "share_save") != null }
            assertFalse(chatTexts(activity).contains("Loading…"))
            assertTrue(chatTexts(activity).any { it.startsWith("slow.bin") })
            assertEquals(0, stub.uploads.get())
        }
    }

    @Test fun aRestoredSentShareCannotBeSentAgain() {
        val stub = ShareStub()
        withShareScenario(stub, sendIntent("text/plain", text = "[gadget test] once"), true) { scenario ->
            val first = scenario.activity()
            eventually { chatView(first, "share_send") != null }
            click(first, "share_send")
            eventually { chatTexts(first).contains("share reply") }
            assertEquals(1, stub.sends.get())
            // The system recycled the process: the saved state survives, the in-memory share does not.
            ShareModel.reset()
            scenario.recreate()
            val second = scenario.activity()
            eventually { chatView(second, "share_send") != null }
            assertFalse("a sent share can't be sent again", enabled(second, "share_send"))
            click(second, "share_send")
            Thread.sleep(500)
            assertEquals(1, stub.sends.get())
            assertTrue(chatTexts(second).contains("This was already sent."))
        }
        // The process is recycled while the reply is awaited: the message already reached Muse.
        val gate = java.util.concurrent.CountDownLatch(1)
        val slow = object : ChatSender {
            val sends = java.util.concurrent.atomic.AtomicInteger()
            override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): org.json.JSONObject {
                sends.incrementAndGet(); gate.await(20, java.util.concurrent.TimeUnit.SECONDS)
                return org.json.JSONObject().put("ok", true).put("reply", "late")
            }
            override fun sendVoice(wav: ByteArray, waitS: Int) = org.json.JSONObject().put("ok", true)
            override fun upload(name: String, bytes: ByteArray, mime: String) = org.json.JSONObject().put("ok", true)
            override fun history(limit: Int) = org.json.JSONObject().put("ok", true).put("messages", org.json.JSONArray())
        }
        try {
            withShareScenario(slow, sendIntent("text/plain", text = "[gadget test] in flight"), true) { scenario ->
                val first = scenario.activity()
                eventually { chatView(first, "share_send") != null }
                click(first, "share_send")
                eventually { slow.sends.get() == 1 }
                ShareModel.reset()
                scenario.recreate()
                val second = scenario.activity()
                eventually { chatView(second, "share_send") != null }
                assertFalse(enabled(second, "share_send"))
                assertTrue(chatTexts(second).contains("This may already have been sent."))
                click(second, "share_send")
                Thread.sleep(500)
                assertEquals(1, slow.sends.get())
            }
        } finally { gate.countDown() }
    }

    private fun pngHex(): String {
        val bitmap = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray().joinToString("") { "%02x".format(it) }
    }

    @Test fun sendWaitsForThePhotoAndPhotoCanBeRemoved() {
        val old = ChatClient.sender; val stub = Stub()
        ChatClient.sender = stub; ChatModel.reset()
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                val activity = scenario.activity()
                eventually { chatView(activity, "chat_send") != null }
                assertTrue(enabled(activity, "chat_send"))
                assertNull("nothing to remove yet", chatView(activity, "chat_remove_photo"))
                val slow = android.net.Uri.parse("content://ai.muse.gadgeteverywhere.test.files/p.png?hex=${pngHex()}&openDelay=1500")
                instrumentation.runOnMainSync { ChatModel.prepare(slow) }
                eventually { chatView(activity, "chat_remove_photo") != null }
                assertFalse("Send waits for the photo", enabled(activity, "chat_send"))
                instrumentation.runOnMainSync { findEdit(activity.window.decorView)!!.setText("[gadget test] waits") }
                click(activity, "chat_send")
                Thread.sleep(300)
                assertTrue("nothing is sent while the photo is prepared", stub.sent.isEmpty())
                // Removing it while it is prepared: the late result must not bring it back.
                click(activity, "chat_remove_photo")
                eventually { enabled(activity, "chat_send") }
                assertNull(chatView(activity, "chat_remove_photo"))
                Thread.sleep(2500)
                assertNull("the removed photo stays removed", ChatModel.image)
                assertTrue(enabled(activity, "chat_send"))
                assertNull(chatView(activity, "chat_remove_photo"))
                // A photo that finishes can be removed too.
                val quick = android.net.Uri.parse("content://ai.muse.gadgeteverywhere.test.files/q.png?hex=${pngHex()}")
                instrumentation.runOnMainSync { ChatModel.prepare(quick) }
                eventually { ChatModel.image != null }
                assertTrue(enabled(activity, "chat_send"))
                assertNotNull(chatView(activity, "chat_remove_photo"))
                click(activity, "chat_remove_photo")
                eventually { ChatModel.image == null && chatView(activity, "chat_remove_photo") == null }
                assertTrue(enabled(activity, "chat_send"))
            }
        } finally { ChatClient.sender = old; ChatModel.reset() }
    }

    /** True when the view's background draws differently with and without focus. */
    private fun focusChangesTheBackground(view: View): Boolean {
        val background = view.background?.constantState?.newDrawable()?.mutate() ?: return false
        val w = view.width.coerceAtLeast(40); val h = view.height.coerceAtLeast(40)
        fun drawn(state: IntArray): android.graphics.Bitmap {
            background.setBounds(0, 0, w, h); background.state = state
            val bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            background.draw(android.graphics.Canvas(bitmap)); return bitmap
        }
        val plain = drawn(intArrayOf(android.R.attr.state_enabled))
        val focused = drawn(intArrayOf(android.R.attr.state_enabled, android.R.attr.state_focused))
        return !plain.sameAs(focused)
    }

    @Test fun chatFocusIsVisible() {
        val old = ChatClient.sender
        ChatClient.sender = Stub(); ChatModel.reset()
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                val activity = scenario.activity()
                eventually { chatView(activity, "chat_send") != null }
                instrumentation.runOnMainSync {
                    val root = activity.window.decorView
                    val list = root.findViewWithTag<View>("chat_list")
                    assertNotNull("the message list", list)
                    assertTrue("the list can take focus", list.isFocusable)
                    assertTrue("the message list shows focus", focusChangesTheBackground(list))
                    for (tag in listOf("chat_send", "chat_attach", "chat_last_photo")) {
                        assertTrue("$tag shows focus", focusChangesTheBackground(root.findViewWithTag(tag)))
                    }
                }
            }
        } finally { ChatClient.sender = old; ChatModel.reset() }
    }

    /** History answers wait for the test to let them go; the rows come from the call's own list. */
    private class SlowHistory(private val calls: List<Pair<List<Pair<String, String>>, java.util.concurrent.CountDownLatch?>>,
                            val reply: String = "stub reply", val sendGate: java.util.concurrent.CountDownLatch? = null,
                            val ids: Map<String, String> = emptyMap(), val ack: String? = null) : ChatSender {
        val calledCount = java.util.concurrent.atomic.AtomicInteger()
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): org.json.JSONObject {
            sent.add(text); sendGate?.await(20, java.util.concurrent.TimeUnit.SECONDS)
            return result()
        }
        /** With [ack], upstream's acknowledgement: {"response": {"result": {"message_id": ack}}}. */
        private fun result() = org.json.JSONObject().put("ok", true).put("reply", reply).put("partial", false).apply {
            ack?.let { put("response", org.json.JSONObject().put("result", org.json.JSONObject().put("message_id", it))) }
        }
        override fun sendVoice(wav: ByteArray, waitS: Int) = result()
        override fun upload(name: String, bytes: ByteArray, mime: String) = org.json.JSONObject().put("ok", true)
        override fun history(limit: Int): org.json.JSONObject {
            val (rows, gate) = calls[minOf(calledCount.getAndIncrement(), calls.size - 1)]
            gate?.await(20, java.util.concurrent.TimeUnit.SECONDS)
            return org.json.JSONObject().put("ok", true).put("messages", org.json.JSONArray(rows.map { (role, text) ->
                org.json.JSONObject().put("role", role).put("text", text).apply { ids[text]?.let { put("id", it) } } }))
        }
    }

    private fun withChatHistory(sender: SlowHistory, body: (android.app.Activity, FakeSubscriber) -> Unit) {
        val old = ChatClient.sender; val fake = FakeSubscriber(); val oldSubscriber = ChatModel.subscriber
        ChatClient.sender = sender; ChatModel.reset(); ChatModel.subscriber = fake
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                val activity = scenario.activity()
                eventually { chatView(activity, "chat_send") != null && fake.listener != null && sender.calledCount.get() >= 1 }
                body(activity, fake)
            }
        } finally { ChatClient.sender = old; ChatModel.subscriber = oldSubscriber; ChatModel.reset() }
    }

    private fun countOf(activity: android.app.Activity, text: String) = chatTexts(activity).count { it == text }

    @Test fun historyDoesNotDuplicateOrOverwriteNewerLines() {
        // 1. Lines that arrive live while the history is on its way survive it, and a message the history
        //    also holds is shown once.
        var gate = java.util.concurrent.CountDownLatch(1)
        withChatHistory(SlowHistory(listOf(listOf("assistant" to "old answer", "user" to "from elsewhere", "assistant" to "answer from elsewhere") to gate))) { activity, fake ->
            fake.push { onUser("from elsewhere") }
            fake.push { onReply("r-live", "answer from elsewhere", true) }
            fake.push { onUser("typed after the request") }
            eventually { countOf(activity, "answer from elsewhere") == 1 && countOf(activity, "You: typed after the request") == 1 }
            gate.countDown()
            eventually { countOf(activity, "old answer") == 1 }
            Thread.sleep(300)
            assertEquals(1, countOf(activity, "You: from elsewhere"))
            assertEquals(1, countOf(activity, "answer from elsewhere"))
            assertEquals("a live line the history lacks survives", 1, countOf(activity, "You: typed after the request"))
        }
        // 2. The line just sent is not shown twice when the history already holds it.
        gate = java.util.concurrent.CountDownLatch(1)
        // The history was requested before the send but is answered after it, so it already lists the sent message and its reply.
        val sender = SlowHistory(listOf(listOf("assistant" to "older", "user" to "[gadget test] just sent", "assistant" to "stub reply") to gate))
        withChatHistory(sender) { activity, _ ->
            instrumentation.runOnMainSync {
                findEdit(activity.window.decorView)!!.setText("[gadget test] just sent")
                activity.window.decorView.findViewWithTag<View>("chat_send").performClick()
            }
            eventually { countOf(activity, "stub reply") == 1 }
            gate.countDown()
            eventually { countOf(activity, "older") == 1 }
            Thread.sleep(300)
            assertEquals(1, countOf(activity, "You: [gadget test] just sent"))
            assertEquals(1, countOf(activity, "stub reply"))
        }
        // 3. A live event for a message the history already showed does not add it again.
        withChatHistory(SlowHistory(listOf(listOf("user" to "asked earlier", "assistant" to "answered earlier") to null))) { activity, fake ->
            eventually { countOf(activity, "answered earlier") == 1 }
            fake.push { onUser("asked earlier") }
            fake.push { onReply("r-late", "answered earlier", true) }
            Thread.sleep(500)
            assertEquals(1, countOf(activity, "You: asked earlier"))
            assertEquals(1, countOf(activity, "answered earlier"))
            // Something new is still added.
            fake.push { onReply("r-new", "a fresh answer", true) }
            eventually { countOf(activity, "a fresh answer") == 1 }
        }
        // 5. Two history requests that are answered in order do not stack their rows.
        val gateA = java.util.concurrent.CountDownLatch(1); val gateB = java.util.concurrent.CountDownLatch(1)
        val pairs = (1..10).flatMap { listOf("user" to "question $it", "assistant" to "answer $it") }
        withChatHistory(SlowHistory(listOf(pairs to gateA, pairs to gateB))) { activity, _ ->
            instrumentation.runOnMainSync { ChatModel.loadHistory() }
            gateA.countDown()
            eventually { countOf(activity, "answer 1") == 1 }
            gateB.countDown()
            Thread.sleep(500)
            for (i in 1..10) assertEquals("answer $i", 1, countOf(activity, "answer $i"))
            assertEquals(20, ChatModel.lines.size)
        }
        // 6. A new reply whose first chunk is the start of an older reply is still shown, whole.
        withChatHistory(SlowHistory(listOf(listOf("user" to "q", "assistant" to "Sure, here it is") to null))) { activity, fake ->
            eventually { countOf(activity, "Sure, here it is") == 1 }
            fake.push { onReply("r-new", "Sure", false) }
            fake.push { onReply("r-new", "Sure thing, more to say", true) }
            eventually { countOf(activity, "Sure thing, more to say") == 1 }
            assertEquals(1, countOf(activity, "Sure, here it is"))
        }
        // 7. Several identical older replies: one live "Done." covers one history row, not all of them.
        gate = java.util.concurrent.CountDownLatch(1)
        val doneRows = listOf("user" to "lights on", "assistant" to "Done.", "user" to "lights off", "assistant" to "Done.",
                              "user" to "[gadget test] x", "assistant" to "Done.")
        withChatHistory(SlowHistory(listOf(doneRows to gate), reply = "Done.")) { activity, _ ->
            instrumentation.runOnMainSync {
                findEdit(activity.window.decorView)!!.setText("[gadget test] x")
                activity.window.decorView.findViewWithTag<View>("chat_send").performClick()
            }
            eventually { countOf(activity, "Done.") == 1 }
            gate.countDown()
            eventually { countOf(activity, "You: lights on") == 1 }
            Thread.sleep(300)
            assertEquals(3, countOf(activity, "Done."))
            assertEquals(1, countOf(activity, "You: [gadget test] x"))
        }
        // 8. The history of a send that is still pending does not put its reply above the question.
        gate = java.util.concurrent.CountDownLatch(1)
        val sendGate = java.util.concurrent.CountDownLatch(1)
        try {
            withChatHistory(SlowHistory(listOf(listOf("assistant" to "older", "user" to "[gadget test] pending", "assistant" to "early reply") to gate), sendGate = sendGate)) { activity, _ ->
                instrumentation.runOnMainSync {
                    findEdit(activity.window.decorView)!!.setText("[gadget test] pending")
                    activity.window.decorView.findViewWithTag<View>("chat_send").performClick()
                }
                eventually { ChatModel.busy }
                gate.countDown()
                eventually { countOf(activity, "older") == 1 }
                Thread.sleep(300)
                val shown = chatTexts(activity)
                assertFalse("the reply is not above the question", shown.contains("early reply"))
                assertTrue(shown.indexOf("older") < shown.indexOf("You: [gadget test] pending"))
                assertTrue(shown.indexOf("You: [gadget test] pending") < shown.indexOf("Muse is answering…"))
            }
        } finally { sendGate.countDown() }
        // 9. A held reply is not added again when a history that arrived meanwhile shows it.
        withChatHistory(SlowHistory(listOf(emptyList<Pair<String, String>>() to null,
            listOf("user" to "[gadget test] go", "assistant" to "stub reply", "assistant" to "late message") to null))) { activity, fake ->
            instrumentation.runOnMainSync {
                findEdit(activity.window.decorView)!!.setText("[gadget test] go")
                activity.window.decorView.findViewWithTag<View>("chat_send").performClick()
            }
            eventually { countOf(activity, "stub reply") == 1 }
            fake.push { onReply("r-late", "late mess", false) }   // held: just after a send's result
            instrumentation.runOnMainSync { ChatModel.loadHistory() }
            eventually { countOf(activity, "late message") == 1 }
            fake.push { onReply("r-late", "late message", true) }
            Thread.sleep(500)
            assertEquals(1, countOf(activity, "late message"))
            assertEquals(1, countOf(activity, "stub reply"))
        }
        // 4. An older history that comes back late does not replace a newer one.
        gate = java.util.concurrent.CountDownLatch(1)
        withChatHistory(SlowHistory(listOf(listOf("assistant" to "stale") to gate, listOf("assistant" to "fresh") to null))) { activity, _ ->
            instrumentation.runOnMainSync { ChatModel.loadHistory() }
            eventually { countOf(activity, "fresh") == 1 }
            gate.countDown()
            Thread.sleep(500)
            assertEquals(0, countOf(activity, "stale"))
            assertEquals(1, countOf(activity, "fresh"))
        }
    }

    private fun shownLines() = ChatModel.lines.map { it.text }

    @Test fun aPendingSendDoesNotMatchAnOlderIdenticalQuestion() {
        val gate = java.util.concurrent.CountDownLatch(1); val sendGate = java.util.concurrent.CountDownLatch(1)
        val rows = listOf("user" to "lights on", "assistant" to "A", "user" to "other", "assistant" to "A2")
        try {
            withChatHistory(SlowHistory(listOf(rows to gate), sendGate = sendGate)) { activity, _ ->
                instrumentation.runOnMainSync {
                    findEdit(activity.window.decorView)!!.setText("lights on")
                    activity.window.decorView.findViewWithTag<View>("chat_send").performClick()
                }
                eventually { ChatModel.busy }
                gate.countDown()
                eventually { shownLines().contains("A2") }
                Thread.sleep(300)
                assertEquals(listOf("lights on", "A", "other", "A2", "lights on", "Muse is answering…"), shownLines())
            }
        } finally { sendGate.countDown() }
    }

    @Test fun aLiveReplyCoversOneHistoryRowNotAll() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val rows = listOf("user" to "a", "assistant" to "Done.", "user" to "b", "assistant" to "Done.")
        withChatHistory(SlowHistory(listOf(rows to gate))) { activity, fake ->
            fake.push { onReply("r-live", "Done.", true) }
            eventually { countOf(activity, "Done.") == 1 }
            gate.countDown()
            eventually { countOf(activity, "You: a") == 1 }
            Thread.sleep(300)
            assertEquals("one history row is the live one, the other stays; the live line is not doubled", 2, shownLines().count { it == "Done." })
            assertEquals(listOf("a", "Done.", "b", "Done."), shownLines())
        }
    }

    @Test fun aHeldReplyIsNotAddedWhenTheTimerReleasesItAfterHistoryShowedIt() {
        val rows = listOf("user" to "[gadget test] go", "assistant" to "stub reply", "assistant" to "late message")
        withChatHistory(SlowHistory(listOf(emptyList<Pair<String, String>>() to null, rows to null))) { activity, fake ->
            instrumentation.runOnMainSync {
                findEdit(activity.window.decorView)!!.setText("[gadget test] go")
                activity.window.decorView.findViewWithTag<View>("chat_send").performClick()
            }
            eventually { countOf(activity, "stub reply") == 1 }
            fake.push { onReply("r-late", "late message", false) }   // held: just after a send's result, and never finished
            instrumentation.runOnMainSync { ChatModel.loadHistory() }
            eventually { countOf(activity, "late message") == 1 }
            Thread.sleep(6500)   // the 5 s release timer has fired
            assertEquals(1, shownLines().count { it == "late message" })
        }
    }

    @Test fun historyRowsAndLiveLinesAreMatchedByIdWhenBothHaveOne() {
        // A live line is there before the history lands; the row with its id is left out, whatever its wording.
        var gate = java.util.concurrent.CountDownLatch(1)
        withChatHistory(SlowHistory(listOf(listOf("user" to "q", "assistant" to "stored wording") to gate), ids = mapOf("stored wording" to "m1"))) { activity, fake ->
            fake.push { onReply("m1", "live wording", true) }
            eventually { countOf(activity, "live wording") == 1 }
            gate.countDown()
            eventually { countOf(activity, "You: q") == 1 }
            Thread.sleep(300)
            assertEquals(listOf("q", "live wording"), shownLines())
        }
        // The history lands first (it may hold a reply mid-answer); the live message with the same id is that line,
        // not a new one, and its newer text and later updates replace the stored text.
        withChatHistory(SlowHistory(listOf(listOf("user" to "q", "assistant" to "stored wording") to null), ids = mapOf("stored wording" to "m2"))) { activity, fake ->
            eventually { countOf(activity, "stored wording") == 1 }
            fake.push { onReply("m2", "other wording", false) }
            fake.push { onReply("m2", "other wording, finished", true) }
            eventually { shownLines() == listOf("q", "other wording, finished") }
            fake.push { onReply("m2", "other wording, finished, and more", true) }
            eventually { shownLines() == listOf("q", "other wording, finished, and more") }
        }
    }

    @Test fun aSentMessageIsMatchedByTheAcknowledgementUpstreamGives() {
        // A voice note's line has no text of its own: only the id the Muse acknowledged it with
        // (response.result.message_id) finds its row in a history requested before the note and answered after it.
        val gate = java.util.concurrent.CountDownLatch(1)
        val rows = listOf("assistant" to "older", "user" to "what the recording said", "assistant" to "stub reply")
        val sender = SlowHistory(listOf(rows to gate), ids = mapOf("older" to "m5", "what the recording said" to "m7", "stub reply" to "m8"), ack = "m7")
        withChatHistory(sender) { _, _ ->
            instrumentation.runOnMainSync { ChatModel.sendVoice(ByteArray(64), 3) }
            eventually { !ChatModel.busy && shownLines().contains("stub reply") }
            gate.countDown()
            eventually { shownLines().contains("older") }
            Thread.sleep(300)
            assertEquals(listOf("older", context.getString(R.string.chat_voice_line, 3), "stub reply"), shownLines())
        }
    }

    @Test fun aMessageTheFinalLineAlreadyShowsIsMatchedByItsId() {
        // m1 streams onto the pending line; the result joins m1 and m2; m2's own event comes just after, and the final line
        // already shows it. A history requested before the send holds both rows by id: neither shows again.
        val gate = java.util.concurrent.CountDownLatch(1); val sendGate = java.util.concurrent.CountDownLatch(1)
        val rows = listOf("user" to "older", "assistant" to "older answer", "user" to "[gadget test] q", "assistant" to "A1", "assistant" to "B")
        val sender = SlowHistory(listOf(rows to gate), reply = "A1\n\nB", sendGate = sendGate,
            ids = mapOf("older" to "u0", "older answer" to "a0", "[gadget test] q" to "u1", "A1" to "m1", "B" to "m2"))
        try {
            withChatHistory(sender) { activity, fake ->
                instrumentation.runOnMainSync {
                    findEdit(activity.window.decorView)!!.setText("[gadget test] q")
                    activity.window.decorView.findViewWithTag<View>("chat_send").performClick()
                }
                eventually { sender.sent.size == 1 }
                fake.push { onReply("m1", "A1", true) }
                eventually { shownLines() == listOf("[gadget test] q", "A1") }
                sendGate.countDown()
                eventually { !ChatModel.busy && shownLines() == listOf("[gadget test] q", "A1\n\nB") }
                fake.push { onReply("m2", "B", true) }
                Thread.sleep(300)
                assertEquals(listOf("[gadget test] q", "A1\n\nB"), shownLines())
                gate.countDown()
                eventually { shownLines().contains("older") }
                Thread.sleep(300)
                assertEquals(listOf("older", "older answer", "[gadget test] q", "A1\n\nB"), shownLines())
            }
        } finally { sendGate.countDown() }
    }

    /** Answers every send, voice note and upload with the same failure. */
    private class Failing(val error: String) : ChatSender {
        override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int) = org.json.JSONObject().put("ok", false).put("error", error)
        override fun sendVoice(wav: ByteArray, waitS: Int) = org.json.JSONObject().put("ok", false).put("error", error)
        override fun upload(name: String, bytes: ByteArray, mime: String) = org.json.JSONObject().put("ok", false).put("error", error)
        override fun history(limit: Int) = org.json.JSONObject().put("ok", true).put("messages", org.json.JSONArray())
    }

    @Test fun screensNeverShowExceptionClassNames() {
        val table = listOf(
            "Not connected to Muse" to "Not connected to Muse",
            "The Muse did not answer in time" to "The Muse did not answer in time",
            "The service gave an unreadable reply" to "The service gave an unreadable reply",
            "Couldn't send the voice note" to "Couldn't send the voice note",
            "That recording can't be sent" to "That recording can't be sent",
            "Can't use this image" to "Can't use this image",
            "The Muse refused the upload (HTTP 500)" to "The Muse refused the upload (HTTP 500)",
            "A call is already in progress" to "A call is already in progress",
            "Couldn't start call audio" to "Couldn't start call audio",
            "Call audio stopped" to "Call audio stopped",
            "Video calls aren't available on this device" to "Video calls aren't available on this device",
            "Couldn't start the microphone or speaker" to "Couldn't start the microphone or speaker",
            "the reply stream failed (ClientConnectorError)" to "Something went wrong",
            "PyException: boom" to "Something went wrong",
            "com.chaquo.python.PyException" to "Something went wrong",
            "IllegalStateException" to "Something went wrong",
            "The call failed (CancelledError)" to "Something went wrong",
            "Not connected to Muse (ConnectionResetError)" to "Something went wrong",
            "" to "Something went wrong",
        )
        for ((raw, shown) in table) assertEquals(raw, shown, ErrorText.safe(context, raw))

        // The chat page, for a text message and for a voice note.
        val old = ChatClient.sender
        try {
            for ((raw, shown) in listOf("the reply stream failed (ClientConnectorError)" to "Something went wrong", "Not connected to Muse" to "Not connected to Muse")) {
                ChatClient.sender = Failing(raw); ChatModel.reset()
                androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                    val activity = scenario.activity()
                    eventually { chatView(activity, "chat_send") != null }
                    instrumentation.runOnMainSync {
                        findEdit(activity.window.decorView)!!.setText("[gadget test] boom")
                        activity.window.decorView.findViewWithTag<View>("chat_send").performClick()
                    }
                    eventually { chatTexts(activity).contains("Couldn't send: $shown") }
                    assertTrue(chatTexts(activity).none { it.contains("ClientConnector") })
                    eventually { enabled(activity, "chat_send") }
                    instrumentation.runOnMainSync { ChatModel.sendVoice(ByteArray(64), 2) }
                    eventually { chatTexts(activity).count { it == "Couldn't send: $shown" } == 2 }
                    assertTrue(chatTexts(activity).none { it.contains("ClientConnector") })
                }
            }
            // The share screen, for a message and for a file.
            ChatModel.reset()
            val bad = "the reply stream failed (ClientConnectorError)"
            withShare(Failing(bad), sendIntent("text/plain", text = "[gadget test] shared"), true) { activity ->
                eventually { chatView(activity, "share_send") != null }
                click(activity, "share_send")
                eventually { chatTexts(activity).contains("Couldn't send: Something went wrong") }
            }
            withShare(Failing("PyException: nope"), sendIntent("application/octet-stream", stream = sharedFile("a.bin", byteArrayOf(1, 2, 3))), true) { activity ->
                eventually { chatView(activity, "share_save") != null }
                click(activity, "share_save")
                eventually { chatTexts(activity).contains("Couldn't save: Something went wrong") }
            }
        } finally { ChatClient.sender = old; ChatModel.reset() }
    }

    // ---- the real Muse: opt-in with -e cloud true on a paired device ----
    // Every message starts with "[gadget test]". Logs (tag GadgetCloudTest) carry outcomes, sizes,
    // statuses and key names only, never message or reply content.

    private fun cloud() = org.junit.Assume.assumeTrue("cloud verification is opt-in (-e cloud true)",
        InstrumentationRegistry.getArguments().getString("cloud") == "true")
    private fun record(line: String) { android.util.Log.i(CLOUD_TAG, line) }
    private fun command(name: String, params: org.json.JSONObject = org.json.JSONObject()) = org.json.JSONObject(
        Python.getInstance().getModule("androidtv.service").callAttr("invoke", name, params.toString()).toString())
    private fun payload(name: String, params: org.json.JSONObject = org.json.JSONObject()): org.json.JSONObject {
        val result = command(name, params)
        assertTrue("$name failed: ${result.optString("error").take(160)}", result.optBoolean("ok"))
        return result.getJSONObject("payload")
    }
    /** The service's own connection state; reading it runs no command, so the audit log stays as Muse left it. */
    private fun connection(): org.json.JSONObject? = DeviceBridge.current?.connection
    private fun registeredAt() = connection()?.optLong("registered_at", 0L) ?: 0L
    private fun reregistered(after: Long) = eventually(60000) { connection()?.optString("state") == "connected" && registeredAt() > after }

    /** The real service, registered with the Muse. Started here when it isn't running (another test may stop it). */
    private fun connected() {
        Startup.ensurePython(context)
        if (GadgetService.lastState == "stopped" || GadgetService.lastState == "error") {
            instrumentation.runOnMainSync {
                context.startActivity(Intent(context, ControlActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            eventually { GadgetApplication.visibleActivity.get() is ControlActivity }
            instrumentation.runOnMainSync { GadgetService.start(context) }
        }
        eventually(90000) { connection()?.optString("state") == "connected" }
    }

    /** The answer's text; fails when the message wasn't accepted or no answer came. */
    private fun answer(result: org.json.JSONObject): String {
        assertTrue("send failed: ${result.optString("error").take(160)}", result.optBoolean("ok"))
        assertFalse("no answer: ${result.optString("detail").take(160)}", result.isNull("reply"))
        return result.getString("reply")
    }

    @Test fun cloudHistoryShape() {
        cloud(); connected()
        val builtins = Python.getInstance().getModule("builtins")
        val scope = builtins.callAttr("dict")
        builtins.callAttr("exec", HISTORY_SHAPE, scope)
        val shape = org.json.JSONObject(requireNotNull(scope.callAttr("get", "history_shape")).call(20).toString())
        record("history shape: $shape")
        val status = shape.getInt("status")
        assertTrue("history status $status", status in 200..299 || status == 403 || status == 404)
    }

    @Test fun cloudChatGetsAReply() {
        cloud(); connected()
        val started = SystemClock.elapsedRealtime()
        val text = answer(ChatClient.sender.send("[gadget test] Reply with the single word: pong", null, null, null, 120))
        val seconds = (SystemClock.elapsedRealtime() - started) / 1000
        record("chat: answered in ${seconds}s, ${text.length} chars, pong=${text.contains("pong", ignoreCase = true)}")
        assertTrue("the answer (${text.length} chars) has no pong", text.contains("pong", ignoreCase = true))
        assertTrue("answered after ${seconds}s", seconds <= 120)
    }

    /** The share entry as a user meets it: a confirmation screen, nothing sent before Send, then Muse's reply on screen. */
    @Test fun cloudShareShowsTheReplyAfterSend() {
        cloud(); connected()
        val message = "[gadget test] Reply with the single word: pong"
        // The real sender and the real service check; this wrapper only counts the sends.
        val real = ChatClient.sender
        val sends = java.util.concurrent.atomic.AtomicInteger()
        ChatClient.sender = object : ChatSender by real {
            override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): org.json.JSONObject {
                sends.incrementAndGet(); return real.send(text, image, mime, sessionId, waitS)
            }
        }
        ShareModel.reset()
        try {
            launchShare(message).use { scenario ->
                val activity = scenario.activity()
                eventually { enabled(activity, "share_send") }
                assertTrue("the text is not shown for confirmation", chatTexts(activity).contains(message))
                Thread.sleep(2000)
                assertEquals("sent before Send was pressed", 0, sends.get())
                assertNull(state(activity).status)
                val started = SystemClock.elapsedRealtime()
                click(activity, "share_send")
                eventually(125000) { !state(activity).busy && state(activity).status != null }
                val seconds = (SystemClock.elapsedRealtime() - started) / 1000
                val status = state(activity).status ?: ""
                record("share: done=${state(activity).done} in ${seconds}s, ${status.length} chars, pong=${status.contains("pong", ignoreCase = true)}")
                assertEquals(1, sends.get())
                assertTrue("the share failed (${status.length} chars)", state(activity).done && !state(activity).statusFailed)
                assertTrue("the reply (${status.length} chars) has no pong", status.contains("pong", ignoreCase = true))
                assertTrue("answered after ${seconds}s", seconds <= 120)
                assertTrue("the reply is not on screen", chatTexts(activity).contains(status))
            }
        } finally {
            ChatClient.sender = real
            eventually { ShareModel.size() == 0 }; ShareModel.reset()
        }
    }

    @Test fun cloudImageIsSeen() {
        cloud(); connected()
        // A new number each run: the chat already holds earlier runs, and a fixed number could be guessed.
        val number = kotlin.random.Random.nextInt(100, 1000).toString()
        val bitmap = android.graphics.Bitmap.createBitmap(1200, 600, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(bitmap).apply {
            drawColor(android.graphics.Color.WHITE)
            drawText("MUSE $number", 600f, 380f, android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.BLACK; textSize = 220f
                typeface = android.graphics.Typeface.DEFAULT_BOLD; textAlign = android.graphics.Paint.Align.CENTER
            })
        }
        val png = java.io.File(context.cacheDir, "muse-number.png")
        png.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        // The same preparation as the Chat page's photo button.
        val (bytes, mime) = ImagePrep.forMuse(context, android.net.Uri.fromFile(png))
        val text = answer(ChatClient.sender.send("[gadget test] What number is in this image?", bytes, mime, null, 120))
        record("image: ${bytes.size} bytes $mime, answer ${text.length} chars, number found=${text.contains(number)}")
        assertTrue("the answer (${text.length} chars) has no $number", text.contains(number))
    }

    @Test fun cloudHistoryLoadsOrIsUnavailable() {
        cloud(); connected()
        val history = ChatClient.sender.history(20)
        if (history.optBoolean("ok")) {
            val rows = history.getJSONArray("messages").length()
            record("history: available, $rows rows")
            assertTrue("history came back with no rows", rows >= 1)
        } else {
            val status = history.optInt("status")
            record("history: unavailable, HTTP $status")
            assertTrue("history failed (HTTP $status): ${history.optString("error").take(160)}", status == 403 || status == 404)
        }
    }

    @Test fun cloudUploadSavesOrIsRefused() {
        cloud(); connected()
        // The same Python upload as the share screen's, with overwrite: every run saves the same file again.
        val result = org.json.JSONObject(Python.getInstance().getModule("androidtv.chat").callAttr("upload_json",
            "gadget-test.txt", "[gadget test] upload check\n".toByteArray(), "text/plain", true).toString())
        if (result.optBoolean("ok")) {
            record("upload: saved as ${result.optString("path")}")
            assertEquals("gadget-data/gadget-test.txt", result.optString("path"))
        } else {
            val status = result.optInt("status")
            record("upload: refused, HTTP $status")
            assertTrue("upload was neither saved nor refused (HTTP $status): ${result.optString("error").take(160)}", status == 403 || status == 404)
        }
    }

    @Test fun cloudAutomationBroadcastDelivers() {
        cloud(); connected()
        // A fresh key: if the run dies before the settings come back, no known key is left switched on.
        val key = Automation.newKey()
        withAutomation(true, null, null, key) { r ->
            broadcast(key, "[gadget test] Automation check. Reply with the single word: ok") { it.putExtra("wait_s", 120) }
            val b = r.got.poll(150, java.util.concurrent.TimeUnit.SECONDS) ?: throw AssertionError("no reply within 150 s")
            assertTrue("automation failed: ${b.getString("error")?.take(160)}", b.getBoolean("ok"))
            val text = b.getString("reply") ?: ""
            record("automation: ok, answer ${text.length} chars, ok=${text.contains("ok", ignoreCase = true)}")
            assertTrue("the answer (${text.length} chars) has no ok", text.contains("ok", ignoreCase = true))
        }
    }

    private fun auditRows(): List<org.json.JSONObject> {
        val rows = payload("device.status").getJSONArray("commands")
        return (0 until rows.length()).map { rows.getJSONObject(it) }
    }
    /** SQLite keeps the audit's ok as 1 or 0. */
    private fun succeeded(row: org.json.JSONObject) = when (val ok = row.opt("ok")) {
        is Boolean -> ok
        is Number -> ok.toInt() == 1
        else -> false
    }

    @Test fun cloudMuseRunsACustomCommand() {
        cloud(); connected()
        val name = "gadget.test.say"
        val definition = org.json.JSONObject()
            .put("description", "Speak the given text out loud on this TV. Used by the gadget test.")
            .put("required", org.json.JSONObject().put("text", org.json.JSONObject()
                .put("type", "string").put("description", "The text to speak.")))
            .put("action", "speech").put("args", org.json.JSONObject().put("text", "{text}"))
        fun offered(): Boolean {
            val commands = payload("device.capabilities").getJSONArray("commands")
            return (0 until commands.length()).any { commands.getString(it) == name }
        }
        var put = false
        thenCleanUp({
            val before = registeredAt()
            payload("commands.put", org.json.JSONObject().put("name", name).put("definition", definition))
            put = true
            reregistered(before)
            assertTrue("$name is not offered to Muse", offered())
            val baseline = auditRows().maxOfOrNull { it.optLong("id") } ?: 0L
            val reply = java.util.concurrent.atomic.AtomicReference<org.json.JSONObject?>()
            val asking = Thread {
                reply.set(ChatClient.sender.send("[gadget test] Please run the gadget command $name with text \"pong\".", null, null, null, 120))
            }.apply { start() }
            val started = SystemClock.elapsedRealtime()
            var row: org.json.JSONObject? = null
            // Slow polling: every device.status is itself audited, and the log shows the latest 30 rows.
            while (row == null && SystemClock.elapsedRealtime() - started < 120000) {
                row = auditRows().firstOrNull { it.optString("command") == name && it.optLong("id") > baseline }
                if (row == null) Thread.sleep(2000)
            }
            val seconds = (SystemClock.elapsedRealtime() - started) / 1000
            asking.join(150000)
            val outcome = when { row == null -> "not run"; succeeded(row) -> "ran ok"; else -> "ran and failed" }
            record("custom command: $outcome after ${seconds}s; chat ok=${reply.get()?.optBoolean("ok")}")
            assertNotNull("Muse did not run $name within 120 s", row)
            assertTrue("$name failed on the device", succeeded(row!!))
        }) {
            // The user's device must not keep the test command: once it was saved, its removal is part of the test.
            val before = registeredAt()
            val result = command("commands.delete", org.json.JSONObject().put("name", name))
            val deleted = result.optJSONObject("payload")?.optBoolean("deleted") == true
            record("custom command: deleted=$deleted")
            if (put) {
                assertTrue("could not delete $name: ${result.optString("error").take(160)}", deleted)
                reregistered(before)
                assertFalse("$name is still offered to Muse", offered())
            }
        }
    }

    @Test fun cloudDiagnoseIsAllOkWhenConnected() {
        cloud(); connected()
        val checks = payload("device.diagnose").getJSONArray("checks")
        val status = (0 until checks.length()).map { checks.getJSONObject(it) }.associate { it.getString("name") to it.getString("status") }
        record("diagnose: $status")
        for (name in listOf("Pairing", "SDK token", "Service", "Network", "Root CAs")) assertEquals("$name in $status", "ok", status[name])
    }

    /** Developer mode on (or off) for [body]; merges the key and restores the exact previous settings JSON. */
    private fun <T> withDeveloperMode(on: Boolean, body: (DeviceBridge) -> T): T {
        val prefs = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        val oldSettings = prefs.getString("json", null)
        val merged = try { org.json.JSONObject(oldSettings ?: "{}") } catch (_: org.json.JSONException) { org.json.JSONObject() }
        var bridge: DeviceBridge? = null
        return thenCleanUp({
            AppSettings.write(context, merged.put("developer", on))
            instrumentation.runOnMainSync { bridge = DeviceBridge(context) }
            body(bridge!!)
        }) {
            val restored = prefs.edit().apply { if (oldSettings == null) remove("json") else putString("json", oldSettings) }.commit()
            instrumentation.runOnMainSync { bridge?.close() }
            check(restored) { "could not restore the settings" }
        }
    }

    private val probePackage: String get() = instrumentation.context.packageName
    private val probeUri = android.net.Uri.parse("content://ai.muse.gadgeteverywhere.test.probe")

    private fun probeReset() { context.contentResolver.call(probeUri, "reset", null, null) }

    /** What the probe in the test package received, or null if nothing arrived in [millis]. */
    private fun probeAwait(millis: Long): android.os.Bundle? =
        context.contentResolver.call(probeUri, "await", millis.toString(), null)?.takeIf { it.getBoolean("received") }

    @Test fun intentBroadcastReachesAnExplicitReceiver() {
        withDeveloperMode(true) { bridge ->
            probeReset()
            val params = org.json.JSONObject().put("action", "ai.muse.gadgeteverywhere.test.PING").put("target", "broadcast")
                .put("component", "$probePackage/ai.muse.gadgeteverywhere.IntentProbeReceiver")
                .put("extras", org.json.JSONObject().put("k", "v"))
            val result = org.json.JSONObject(bridge.invoke("intent.send", params.toString()))
            assertTrue(result.toString(), result.optBoolean("ok"))
            assertEquals("broadcast", result.getJSONObject("payload").getString("target"))
            assertEquals("dispatched", result.getJSONObject("payload").getString("state"))
            val seen = probeAwait(3000)
            assertNotNull("receiver was not reached in 3s", seen)
            assertEquals("ai.muse.gadgeteverywhere.test.PING", seen!!.getString("action"))
            val extras = seen.getBundle("extras")!!
            assertEquals(setOf("k"), extras.keySet())
            assertEquals("v", extras.getString("k"))
        }
    }

    @Test fun intentServiceStartsAnExplicitService() {
        withDeveloperMode(true) { bridge ->
            probeReset()
            // A leading "." puts the class under the package, so the full class name is spelled out here.
            // Services start only while the app is in the foreground, so keep a screen up.
            androidx.test.core.app.ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java)).use {
            val params = org.json.JSONObject().put("action", "ai.muse.gadgeteverywhere.test.START").put("target", "service")
                .put("component", "$probePackage/ai.muse.gadgeteverywhere.IntentProbeService")
                .put("extras", org.json.JSONObject().put("k", "s"))
            val result = org.json.JSONObject(bridge.invoke("intent.send", params.toString()))
            assertTrue(result.toString(), result.optBoolean("ok"))
            assertEquals("service", result.getJSONObject("payload").getString("target"))
            val seen = probeAwait(3000)
            assertNotNull("service was not started in 3s", seen)
            assertEquals("s", seen!!.getBundle("extras")!!.getString("k"))
            }
        }
    }

    @Test fun intentRejectsABadTargetOrComponentWithAFixedError() {
        withDeveloperMode(true) { bridge ->
            for (bad in listOf("""{"action":"x","target":"provider"}""", """{"action":"x","target":"broadcast","component":"nope"}""",
                    """{"action":"x","target":"broadcast","component":"a.b/"}""", """{"action":"x","target":"broadcast","component":"a.b/."}""",
                    """{"action":"x","target":"broadcast","component":5}""")) {
                val result = org.json.JSONObject(bridge.invoke("intent.send", bad))
                assertFalse(result.toString(), result.optBoolean("ok", true))
                assertTrue(result.toString(), result.getString("error").startsWith("intent "))
            }
        }
    }

    @Test fun intentServiceNeedsAComponentAndNeverEchoesTheIntent() {
        withDeveloperMode(true) { bridge ->
            val result = org.json.JSONObject(bridge.invoke("intent.send",
                """{"action":"secret.action.name","target":"service","data":"https://secret.example/path"}"""))
            assertFalse(result.toString(), result.optBoolean("ok", true))
            assertEquals("intent service needs a component", result.getString("error"))
        }
    }

    @Test fun intentServiceThatDoesNotExistIsReportedAsNotFound() {
        withDeveloperMode(true) { bridge ->
            androidx.test.core.app.ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java)).use {
                val result = org.json.JSONObject(bridge.invoke("intent.send",
                    """{"action":"x","target":"service","component":"$probePackage/ai.muse.gadgeteverywhere.NoSuchService"}"""))
                assertFalse(result.toString(), result.optBoolean("ok", true))
                assertEquals("no app can handle this intent", result.getString("error"))
            }
        }
    }

    @Test fun intentCannotTargetThisApp() {
        withDeveloperMode(true) { bridge ->
            androidx.test.core.app.ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java)).use {
                val own = context.packageName
                val running = { GadgetService.lastState }
                val before = running()
                for (bad in listOf("""{"action":"x","target":"service","component":"$own/.GadgetService"}""",
                        """{"action":"x","target":"broadcast","component":"$own/.SendToMuseReceiver"}""",
                        """{"action":"x","target":"activity","component":"$own/.CallActivity"}""",
                        """{"action":"x","target":"broadcast","package":"$own"}""",
                        """{"action":"x","package":"$own"}""")) {
                    val result = org.json.JSONObject(bridge.invoke("intent.send", bad))
                    assertFalse(result.toString(), result.optBoolean("ok", true))
                    assertEquals("intent can't target this app", result.getString("error"))
                }
                assertEquals("nothing may have been started", before, running())
            }
        }
    }

    @Test fun intentNeedsDeveloperMode() {
        withDeveloperMode(false) { bridge ->
            probeReset()
            val params = org.json.JSONObject().put("action", "ai.muse.gadgeteverywhere.test.PING").put("target", "broadcast")
                .put("component", "$probePackage/ai.muse.gadgeteverywhere.IntentProbeReceiver")
            val result = org.json.JSONObject(bridge.invoke("intent.send", params.toString()))
            assertFalse(result.toString(), result.optBoolean("ok", true))
            assertNull("nothing may be sent without developer mode", probeAwait(1000))
        }
    }

    companion object {
        private const val CLOUD_TAG = "GadgetCloudTest"

        /** Key names and value types of the raw /chat/history reply; never values. Long or id-like keys are masked. */
        private val HISTORY_SHAPE = """
            import json
            import re
            from androidtv import service

            def _key(k):
                k = str(k)
                return "<id>" if len(k) > 40 or re.fullmatch(r"[0-9a-fA-F-]{12,}", k) else k

            def _shape(value, depth=0):
                if isinstance(value, dict):
                    if depth > 5:
                        return "dict"
                    return {_key(k): _shape(v, depth + 1) for k, v in value.items()}
                if isinstance(value, list):
                    return {"list_len": len(value), "first": _shape(value[0], depth + 1) if value else None}
                return type(value).__name__

            def _rows(response):
                result = response.get("result") if isinstance(response, dict) else None
                rows = result.get("chat_events") if isinstance(result, dict) else None
                return [r for r in rows if isinstance(r, dict)] if isinstance(rows, list) else []

            def history_shape(limit):
                async def call(session):
                    return await session.request("GET", "/chat/history?limit=%d" % int(limit),
                                                 headers=session._http_headers())
                reply = service.with_session(call, 30)
                rows = _rows(reply.get("response"))
                times = [r.get("occurred_at_ms") for r in rows if isinstance(r.get("occurred_at_ms"), int)]
                order = None if len(times) < 2 else "oldest first" if times == sorted(times) else \
                    "newest first" if times == sorted(times, reverse=True) else "mixed"
                roles = {}
                for r in rows:
                    role = r.get("role") if isinstance(r.get("role"), str) else type(r.get("role")).__name__
                    roles[role[:20]] = roles.get(role[:20], 0) + 1
                return json.dumps({"status": reply.get("status", 0), "order": order, "roles": roles,
                                   "shape": _shape(reply.get("response"))})
        """.trimIndent()

        /** A cloud run ends with a cooperative stop, so the runner never kills a live session in the middle of a write. */
        @org.junit.AfterClass @JvmStatic fun stopTheRealService() {
            if (InstrumentationRegistry.getArguments().getString("cloud") != "true" || !Python.isStarted()) return
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.runOnMainSync { GadgetService.stop(instrumentation.targetContext) }
            val service = Python.getInstance().getModule("androidtv.service")
            fun running() = org.json.JSONObject(service.callAttr("invoke", "device.status", "{}").toString()).optBoolean("ok")
            val deadline = SystemClock.elapsedRealtime() + 30000
            while (running() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(500)
        }
    }
}

/** API 28+ calls live here: the test runner reflects over the test class, which must load on API 24. */
@androidx.annotation.RequiresApi(28)
private object Modern {
    fun halfSize(file: java.io.File): android.graphics.Bitmap =
        android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(file)) { decoder, _, _ -> decoder.setTargetSampleSize(2) }
}
