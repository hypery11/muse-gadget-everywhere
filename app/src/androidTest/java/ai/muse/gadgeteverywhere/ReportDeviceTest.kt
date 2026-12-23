package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReportDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext

    @Test fun qrRoundTrips() {
        val link = filled("${DeviceReport.FORM}?template=device_report.yml&app_report=", "Kind%3A%20phone%0A")
        val text = filled("[Device] Google Pixel 8, Android 15\n", "- Speaker: ok (quiet at first)\n")
        val scanner = BarcodeScanning.getClient()
        try {
            for (payload in listOf(link, text)) {
                assertEquals(DeviceReport.LIMIT, payload.length)
                val bitmap = Qr.bitmap(payload, 900)
                assertTrue("${bitmap.width} px", bitmap.width <= 900 && bitmap.height == bitmap.width)
                val codes = Tasks.await(scanner.process(InputImage.fromBitmap(bitmap, 0)), 30, TimeUnit.SECONDS)
                assertEquals(listOf(payload), codes.map { it.rawValue })
            }
        } finally {
            scanner.close()
        }
    }

    /** [head] followed by [line] over and over, cut to the longest report there can be. */
    private fun filled(head: String, line: String) = (head + line.repeat(DeviceReport.LIMIT)).take(DeviceReport.LIMIT)

    // The report screen. Its health check is a stand-in that answers at once, unless [gate] holds it; its details carry
    // an address, which must never reach the report.

    private var gate = CountDownLatch(0)
    private val health = listOf(HealthLine("ok", "Pairing"), HealthLine("warn", "Network"))
    private val skipped = Step.values().map { StepResult(it, Outcome.SKIPPED) }
    private val realDiagnoser = ProbeActivity.diagnoser
    private val realBrowse = ReportActivity.canBrowse
    private val realMic = Hardware.micOverride
    private val realState = GadgetService.lastState

    /** What the service would report. Only the service sets it, so the test goes to the field behind it. */
    private fun serviceSays(state: String) =
        GadgetService::class.java.getDeclaredField("lastState").apply { isAccessible = true }.set(null, state)

    private fun forgetInvite() = context.getSharedPreferences("report_invite", Context.MODE_PRIVATE).edit().clear().commit()

    @Before fun standIn() {
        forgetInvite()
        ProbeActivity.diagnoser = {
            gate.await(20, TimeUnit.SECONDS)
            val checks = JSONArray()
            for (line in health) checks.put(JSONObject().put("name", line.name).put("key", line.name.lowercase()).put("status", line.status).put("detail", "Seen from 192.168.1.20").put("next", ""))
            JSONObject().put("checks", checks).put("report", "r")
        }
    }

    @After fun restore() {
        gate.countDown()
        ProbeActivity.diagnoser = realDiagnoser
        ReportActivity.canBrowse = realBrowse
        Hardware.micOverride = realMic
        serviceSays(realState)
        forgetInvite()
    }

    private val tv get() = Hardware.isTv(context)

    /** The stand-in health check says the device is paired. */
    private fun facts() = DeviceFactsReader.read(context, true)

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

    private fun find(screen: Activity, tag: String): View? = screen.window.decorView.findViewWithTag(tag)
    private fun shown(screen: Activity, tag: String) = onMain { find(screen, tag)?.isShown == true }
    private fun text(screen: Activity, tag: String) = onMain { (find(screen, tag) as? TextView)?.takeIf { it.isShown }?.text?.toString() }
    private fun click(screen: Activity, tag: String) = onMain {
        val view = find(screen, tag)
        assertTrue("$tag can be pressed", view != null && view.isShown && view.isEnabled)
        view!!.performClick()
    }

    private fun <T> report(body: (ActivityScenario<ReportActivity>) -> T): T =
        ActivityScenario.launch<ReportActivity>(Intent(context, ReportActivity::class.java)).use(body)

    private fun ActivityScenario<ReportActivity>.screen(): ReportActivity {
        var screen: ReportActivity? = null
        onActivity { screen = it }
        return screen!!
    }

    private fun title(step: Step): String = context.getString(
        when (step) {
            Step.ADVERTISING -> R.string.report_step_advertising
            Step.CAST -> R.string.report_step_cast
            Step.SPEAKER -> R.string.report_step_speaker
            Step.MICROPHONE -> R.string.report_step_microphone
            Step.CAMERA -> R.string.report_step_camera
            Step.CARD -> R.string.report_step_card
            Step.ALARM -> R.string.report_step_alarm
        }
    )

    /** From the step on screen, Skip (or Next, where the step answered itself) up to [step]; with null, to the preview. */
    private fun walkTo(screen: Activity, step: Step?) {
        repeat(Step.values().size + 1) {
            if (step != null && text(screen, "report_step_title") == title(step)) return
            if (shown(screen, "report_continue")) { assertNull("$step was not on the way", step); return }
            click(screen, if (shown(screen, "report_skip")) "report_skip" else "report_next")
        }
        throw AssertionError("$step did not come")
    }

    private fun preview(screen: Activity): String {
        eventually("the preview") { shown(screen, "report_preview") }
        return text(screen, "report_preview")!!
    }

    private fun toSend(screen: Activity) {
        click(screen, "report_skip_test")
        preview(screen)
        click(screen, "report_continue")
        eventually("the send page") { shown(screen, if (tv) "report_qr" else "report_share") }
    }

    private fun opens(activity: Class<out Activity>, press: () -> Unit) {
        val monitor = instrumentation.addMonitor(activity.name, null, false)
        try {
            press()
            val opened = instrumentation.waitForMonitorWithTimeout(monitor, 10_000)
            assertNotNull("${activity.simpleName} opens", opened)
            onMain { opened.finish() }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test fun diagnosticsHasAReportButton() {
        ActivityScenario.launch<ProbeActivity>(Intent(context, ProbeActivity::class.java)).use { scenario ->
            var probe: Activity? = null
            scenario.onActivity { probe = it }
            assertTrue("the button is there, on a TV too", shown(probe!!, "health_report"))
            opens(ReportActivity::class.java) { click(probe!!, "health_report") }
        }
    }

    @Test fun pairFailureOffersAReport() {
        ActivityScenario.launch<PairActivity>(Intent(context, PairActivity::class.java)).use { scenario ->
            var screen: PairActivity? = null
            scenario.onActivity { screen = it }
            val pair = screen!!
            assertFalse("not before a failure", shown(pair, "pair_report"))
            val why = context.getString(R.string.pair_cant_pair, context.getString(R.string.pair_no_peripheral))
            onMain { pair.showFailure(why) }
            assertEquals(why, text(pair, "pair_status"))
            assertTrue(shown(pair, "pair_report"))
            opens(ReportActivity::class.java) { click(pair, "pair_report") }
        }
    }

    /** The ten minutes of the setup window ended, or Muse went away, without a pairing: the way pairing fails most. */
    @Test fun pairFailureOffersAReportWhenTheWindowCloses() {
        ActivityScenario.launch<PairActivity>(Intent(context, PairActivity::class.java)).use { scenario ->
            var screen: PairActivity? = null
            scenario.onActivity { screen = it }
            val pair = screen!!
            onMain { pair.pairingEnded(false) }
            assertEquals(context.getString(R.string.pair_window_closed), text(pair, "pair_status"))
            assertTrue(shown(pair, "pair_report"))
            opens(ReportActivity::class.java) { click(pair, "pair_report") }
        }
    }

    @Test fun skippingTheSelfTestShowsAnEnglishPreview() {
        gate = CountDownLatch(1)
        report { scenario ->
            val screen = scenario.screen()
            click(screen, "report_skip_test")
            eventually("the health check is under way") { shown(screen, "report_checking") }
            assertFalse("Continue waits for it", onMain { find(screen, "report_continue")!!.isEnabled })
            assertFalse(shown(screen, "report_preview"))
            gate.countDown()
            val text = preview(screen)
            assertTrue(text, text.all { it == '\n' || it in ' '..'~' })
            assertTrue(text, "Android" in text && "Self-test" in text)
            for (step in Step.values()) assertTrue(text, "- ${step.title}: skipped\n" in text || text.endsWith("- ${step.title}: skipped"))
            assertTrue("the Pairing check says whether it is paired: $text", "Paired: yes" in text)
            assertTrue(text, "- WARN Network" in text)
            assertFalse("no details: $text", "192.168" in text)
            assertEquals(DeviceReport.plainText(facts(), skipped, health), text)
            assertTrue(onMain { find(screen, "report_continue")!!.isEnabled })
        }
    }

    @Test fun thePairingCheckIsFoundByItsKey() {
        val named = { key: String, name: String, status: String -> JSONObject().put("key", key).put("name", name).put("status", status) }
        ProbeActivity.diagnoser = {
            JSONObject().put("report", "r").put("checks", JSONArray().put(named("", "Pairing", "fail")).put(named("pairing", "Saved pairing", "ok")))
        }
        report { scenario ->
            val screen = scenario.screen()
            click(screen, "report_skip_test")
            val text = preview(screen)
            assertTrue(text, "Paired: yes" in text)
        }
    }

    // On the devices that need a report most, the health check can hang (DNS that never answers takes about 20 s a
    // lookup), fail with an Error, or Android can refuse to say what Bluetooth does.

    private fun ascii(text: String) = text.all { it == '\n' || it in ' '..'~' }

    /** A health check that answers only after two minutes, or when the test is over. */
    private fun hanging(body: () -> Unit) {
        val over = CountDownLatch(1)
        ProbeActivity.diagnoser = { over.await(120, TimeUnit.SECONDS); JSONObject().put("checks", JSONArray()).put("report", "r") }
        try { body() } finally { over.countDown() }
    }

    private fun continues(screen: Activity) = onMain { find(screen, "report_continue")!!.isEnabled }

    @Test fun aHealthCheckThatHangsDoesNotHoldUpTheReport() = hanging {
        report { scenario ->
            val screen = scenario.screen()
            click(screen, "report_skip_test")
            assertTrue("it waits a while", shown(screen, "report_checking"))
            eventually("Continue", 20_000) { continues(screen) }
            val text = preview(screen)
            assertTrue(text, ascii(text))
            assertTrue(text, text.endsWith("\nHealth check: did not finish"))
            assertTrue(text, "Paired: unknown" in text)
        }
    }

    @Test fun theWaitForTheHealthCheckOutlivesARotation() = hanging {
        report { scenario ->
            Thread.sleep(9_000)
            scenario.recreate()   // as a rotation or a language change does
            val screen = scenario.screen()
            click(screen, "report_skip_test")
            eventually("Continue, counted from the first screen", 10_000) { continues(screen) }
            assertTrue(preview(screen).endsWith("\nHealth check: did not finish"))
        }
    }

    @Test fun aHangingHealthCheckLetsGoOfTheScreen() = hanging {
        val left = report { scenario -> java.lang.ref.WeakReference<Activity>(scenario.screen()) }
        eventually("the closed screen is let go of", 10_000) { Runtime.getRuntime().gc(); System.runFinalization(); left.get() == null }
    }

    @Test fun anErrorInTheHealthCheckDoesNotEndTheApp() {
        ProbeActivity.diagnoser = { throw UnsatisfiedLinkError("as Python's start can") }
        report { scenario ->
            val screen = scenario.screen()
            click(screen, "report_skip_test")
            val text = preview(screen)
            assertTrue(text, ascii(text) && "Self-test" in text)
            assertTrue(continues(screen))
        }
    }

    @Test fun theHealthCheckNamesAnErrorInsteadOfThrowingIt() {
        Startup.ensurePython(context)
        val broken = object : android.content.ContextWrapper(context.applicationContext) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.CONNECTIVITY_SERVICE) throw LinkageError("as a library that does not load") else super.getSystemService(name)
        }
        assertEquals("LinkageError", realDiagnoser(broken))
    }

    @Test fun advertisingIsUnknownWhereAndroidRefusesToSay() {
        assumeTrue("Android checks the Bluetooth permissions at run time from 12 on", Build.VERSION.SDK_INT >= 31)
        val refusing = object : android.content.ContextWrapper(context) {
            override fun checkSelfPermission(permission: String): Int = throw SecurityException("as some devices do")
        }
        val facts = DeviceFactsReader.read(refusing, null)
        assertNull(facts.advertising)
        assertTrue("advertising unknown" in DeviceReport.plainText(facts, skipped, emptyList()))
    }

    /** The camera's own screen asks for the permission; refused there, the step says so and the report says skipped. */
    @Test fun aRefusedCameraIsRecordedAsSkipped() {
        assumeTrue("a camera", Hardware.cameraAvailable(context))
        val allowed = ReportActivity.cameraAllowed
        ReportActivity.cameraAllowed = { false }
        try {
            report { scenario ->
                val screen = scenario.screen()
                click(screen, "report_start")
                walkTo(screen, Step.CAMERA)
                opens(CameraActivity::class.java) { click(screen, "report_step_action") }
                eventually("the step says why") { text(screen, "report_step_status") == context.getString(R.string.report_skipped_camera_permission) }
                assertFalse("nothing to answer", shown(screen, "report_yes"))
                click(screen, "report_next")
                walkTo(screen, null)
                val text = preview(screen)
                assertTrue(text, "- Camera: skipped\n" in text)
            }
        } finally { ReportActivity.cameraAllowed = allowed }
    }

    /** Captures what this screen starts in other apps, and starts nothing. Android 8 and later. */
    private fun capturing(body: (List<Intent>) -> Unit) {
        assumeTrue(Build.VERSION.SDK_INT >= 26)
        val sent = CopyOnWriteArrayList<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? =
                if (intent.action == Intent.ACTION_VIEW || intent.action == Intent.ACTION_CHOOSER) {
                    sent.add(intent)
                    Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                } else null
        }
        instrumentation.addMonitor(monitor)
        try { body(sent) } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test fun phoneOpensThePrefilledForm() {
        assumeFalse("a TV shows QR codes", tv)
        ReportActivity.canBrowse = { true }
        capturing { sent ->
            report { scenario ->
                val screen = scenario.screen()
                toSend(screen)
                assertFalse("the QR code waits to be asked for", shown(screen, "report_qr"))
                click(screen, "report_open_github")
                eventually("the browser is asked") { sent.isNotEmpty() }
                val url = sent.single().also { assertEquals(Intent.ACTION_VIEW, it.action) }.dataString!!
                assertTrue(url, url.startsWith(DeviceReport.FORM))
                assertTrue("${url.length} characters", url.length <= DeviceReport.LIMIT)
                assertEquals(DeviceReport.issueUrl(facts(), skipped, health), url)

                click(screen, "report_share")
                eventually("the share sheet is asked") { sent.size == 2 }
                @Suppress("DEPRECATION") val share = sent[1].getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
                assertEquals(Intent.ACTION_SEND, share.action)
                assertEquals(DeviceReport.plainText(facts(), skipped, health), share.getStringExtra(Intent.EXTRA_TEXT))

                click(screen, "report_show_qr")
                assertTrue(shown(screen, "report_qr"))
                assertEquals(DeviceReport.issueUrl(facts(), skipped, health), decode(drawn(screen)))
            }
        }
    }

    @Test fun aPhoneWithoutABrowserShowsTheQrCode() {
        assumeFalse("a TV shows QR codes", tv)
        ReportActivity.canBrowse = { false }
        report { scenario ->
            val screen = scenario.screen()
            toSend(screen)
            assertTrue(shown(screen, "report_qr"))
            assertFalse("nothing to open it in", shown(screen, "report_open_github"))
            assertEquals(DeviceReport.issueUrl(facts(), skipped, health), decode(drawn(screen)))
            click(screen, "report_qr_text")
            assertEquals(DeviceReport.plainText(facts(), skipped, health), decode(drawn(screen)))
        }
    }

    @Test fun whatIsSentIsWhatWasPreviewed() {
        ReportActivity.canBrowse = { false }   // the QR codes say what would be sent, on any device
        report { scenario ->
            val screen = scenario.screen()
            click(screen, "report_skip_test")
            val previewed = preview(screen)
            val link = DeviceReport.issueUrl(facts(), skipped, health)
            Hardware.micOverride = !Hardware.micAvailable(context)   // the device changes meanwhile
            click(screen, "report_continue")
            eventually("the QR code") { shown(screen, "report_qr") }
            assertEquals(link, decode(drawn(screen)))
            click(screen, "report_qr_text")
            assertEquals(previewed, decode(drawn(screen)))
        }
    }

    @Test fun tvShowsBothQrCodes() {
        assumeTrue("a TV", tv)
        ReportActivity.canBrowse = { true }   // a TV takes the QR codes even where a browser answers
        report { scenario ->
            val screen = scenario.screen()
            toSend(screen)
            assertFalse(shown(screen, "report_open_github"))
            val link = DeviceReport.issueUrl(facts(), skipped, health)
            assertEquals(link, qrOnScreen(screen, link))
            click(screen, "report_qr_text")
            val text = DeviceReport.plainText(facts(), skipped, health)
            assertEquals(text, qrOnScreen(screen, text))
        }
    }

    private fun drawn(screen: Activity): Bitmap = onMain { ((find(screen, "report_qr") as ImageView).drawable as BitmapDrawable).bitmap }

    private fun decode(bitmap: Bitmap): String? {
        val scanner = BarcodeScanning.getClient()
        try {
            return Tasks.await(scanner.process(InputImage.fromBitmap(bitmap, 0)), 30, TimeUnit.SECONDS).singleOrNull()?.rawValue
        } finally { scanner.close() }
    }

    /** The QR code for [text] as the screen shows it: whole modules, one pixel for one, about 70% of the TV's height. */
    private fun qrOnScreen(screen: Activity, text: String): String? {
        instrumentation.waitForIdleSync()
        Thread.sleep(500)
        val box = onMain {
            val view = find(screen, "report_qr") as ImageView
            val drawable = view.drawable as BitmapDrawable
            val side = drawable.bitmap.width
            assertEquals("whole modules", 0, side % Qr.matrix(text).width)
            assertEquals("one pixel for one", side, drawable.intrinsicWidth)
            assertEquals("one pixel for one", side, view.width)
            assertFalse("not smoothed", drawable.paint.isFilterBitmap)
            val shorter = minOf(screen.resources.displayMetrics.widthPixels, screen.resources.displayMetrics.heightPixels)
            assertTrue("$side px of $shorter", side >= shorter * 0.6 && side <= shorter * 0.7)
            val at = IntArray(2)
            view.getLocationOnScreen(at)
            Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
        }
        val shot = instrumentation.uiAutomation.takeScreenshot()
        assertTrue("all of it on the screen: $box", box.top >= 0 && box.bottom <= shot.height && box.right <= shot.width)
        return decode(Bitmap.createBitmap(shot, box.left, box.top, box.width(), box.height()))
    }

    private fun focused(screen: Activity): View? = onMain { screen.window.decorView.findFocus() }

    private fun views(view: View): List<View> =
        if (view is ViewGroup) listOf(view) + (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else listOf(view)

    /** Every button on the page is reached with the D-pad's four arrows alone, from the button that has the focus. */
    private fun reachable(screen: Activity, page: String) {
        instrumentation.waitForIdleSync()
        eventually("$page: a button has the focus, not ${focused(screen)}", 2_000) { focused(screen) is Button }
        val start = focused(screen)
        val seen = linkedSetOf(start!!)
        val queue = ArrayDeque(listOf(start))
        val arrows = listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)
        while (queue.isNotEmpty()) {
            val from = queue.removeFirst()
            for (arrow in arrows) {
                onMain { from.requestFocus() }
                for (press in 1..4) {   // a long page scrolls before the focus moves on
                    instrumentation.sendKeyDownUpSync(arrow)
                    val now = focused(screen)
                    if (now != null && now !== from) { if (seen.add(now)) queue.add(now); break }
                }
            }
        }
        val missed = onMain { views(screen.window.decorView).filter { it is Button && it.isShown && it.isEnabled && it !in seen }.map { it.tag } }
        assertTrue("$page: the D-pad never reaches $missed", missed.isEmpty())
    }

    /** With the D-pad: the focus goes to [tag], and the centre key presses it. */
    private fun press(screen: Activity, tag: String) {
        onMain { assertTrue("$tag takes the focus", find(screen, tag)!!.requestFocus()) }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        instrumentation.waitForIdleSync()
    }

    @Test fun dpadReachesEveryButton() {
        ReportActivity.canBrowse = { true }
        report { scenario ->
            val screen = scenario.screen()
            // A TV starts with the focus on a button. Elsewhere the first arrow puts it there, as for a person with a keyboard.
            if (!tv) instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            reachable(screen, "intro")
            press(screen, "report_start")
            for (step in Step.values()) {
                eventually("the step $step") { text(screen, "report_step_title") == title(step) }
                if (step == Step.CAST) eventually("the search ends", 20_000) { shown(screen, "report_next") }
                reachable(screen, step.name)
                press(screen, if (shown(screen, "report_skip")) "report_skip" else "report_next")
            }
            eventually("the preview") { shown(screen, "report_preview") && onMain { find(screen, "report_continue")!!.isEnabled } }
            reachable(screen, "preview")
            press(screen, "report_continue")
            eventually("the send page") { shown(screen, if (tv) "report_qr" else "report_share") }
            reachable(screen, "send")
            if (!tv) {
                press(screen, "report_show_qr")
                eventually("the QR code") { shown(screen, "report_qr") }
                reachable(screen, "send with the QR code")
            }
        }
    }

    @Test fun answersOutliveTheScreen() {
        report { scenario ->
            var screen = scenario.screen()
            click(screen, "report_start")
            walkTo(screen, Step.SPEAKER)
            click(screen, "report_no")
            assertEquals(title(Step.MICROPHONE), text(screen, "report_step_title"))
            scenario.recreate()   // as a rotation or a language change does
            screen = scenario.screen()
            assertEquals(title(Step.MICROPHONE), text(screen, "report_step_title"))
            walkTo(screen, null)
            val text = preview(screen)
            assertTrue(text, "- Speaker: problem\n" in text)
            assertTrue(text, "- Card on screen: skipped\n" in text)
        }
    }

    @Test fun leavingStopsTheStepAndComingBackWorks() {
        report { scenario ->
            val screen = scenario.screen()
            click(screen, "report_start")
            walkTo(screen, Step.ALARM)
            click(screen, "report_step_action")
            val first = onMain { screen.selfTest }!!
            assertTrue("it rings", onMain { first.busy })
            scenario.moveToState(Lifecycle.State.STARTED)
            assertFalse("leaving stops it", onMain { first.busy })
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertEquals(title(Step.ALARM), text(screen, "report_step_title"))
            click(screen, "report_step_action")
            val second = onMain { screen.selfTest }!!
            assertNotSame(first, second)
            assertTrue("it rings again", onMain { second.busy })
            click(screen, "report_yes")
            assertFalse("answering stops it", onMain { second.busy })
            assertTrue("- Alarm sound: ok" in preview(screen))
        }
    }

    @Test fun theScreenSaysWhileItRecords() {
        assumeTrue("a microphone", Hardware.micAvailable(context))
        report { scenario ->
            val screen = scenario.screen()
            click(screen, "report_start")
            walkTo(screen, Step.MICROPHONE)
            val during = onMain {
                find(screen, "report_step_action")!!.performClick()
                (find(screen, "report_step_status") as TextView).takeIf { it.isShown }?.text?.toString()
            }
            assertEquals(context.getString(R.string.report_recording), during)
            assertTrue(onMain { screen.selfTest!!.busy })
            eventually("it has recorded and played") { !onMain { screen.selfTest!!.busy } }
            Thread.sleep(200)
            assertFalse(text(screen, "report_step_status") == context.getString(R.string.report_recording))
        }
    }

    @Test fun missingHardwareIsRecordedAsAbsent() {
        Hardware.micOverride = false
        report { scenario ->
            val screen = scenario.screen()
            click(screen, "report_start")
            walkTo(screen, Step.MICROPHONE)
            assertEquals(context.getString(R.string.report_absent), text(screen, "report_step_status"))
            assertFalse(shown(screen, "report_yes"))
            click(screen, "report_next")
            walkTo(screen, null)
            val text = preview(screen)
            assertTrue(text, "- Microphone: not on this device\n" in text)
        }
    }

    @Test fun duringACallTheSoundStepsAreSkipped() {
        assumeFalse("a TV shows the call over this screen", tv)
        assertTrue(onMain { CallSession.beginWakeCall(context) })
        try {
            report { scenario ->
                val screen = scenario.screen()
                click(screen, "report_start")
                for (step in listOf(Step.SPEAKER, Step.MICROPHONE, Step.ALARM)) {
                    walkTo(screen, step)
                    if (step == Step.MICROPHONE && !Hardware.micAvailable(context)) continue
                    assertEquals(context.getString(R.string.report_skipped_call), text(screen, "report_step_status"))
                    assertFalse(shown(screen, "report_step_action"))
                    click(screen, "report_next")
                }
                val text = preview(screen)
                assertTrue(text, "- Speaker: skipped\n" in text)
                assertTrue(text, "- Alarm sound: skipped" in text)
            }
        } finally {
            onMain { if (CallSession.isActive()) CallSession.endWakeCall("hung_up", null) }
            eventually("the call ends") { !CallSession.isActive() }
        }
    }

    // The invite on the home screen, shown once after the first connection.

    private fun home(body: (ActivityScenario<ControlActivity>, ControlActivity) -> Unit) =
        ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java)).use { scenario ->
            var screen: ControlActivity? = null
            scenario.onActivity { screen = it }
            instrumentation.waitForIdleSync()
            body(scenario, screen!!)
        }

    @Test fun homeShowsTheInviteOnceAfterConnecting() {
        serviceSays("stopped")
        home { _, screen ->
            Thread.sleep(1_500)
            assertFalse("not before the first connection", shown(screen, "home_report_invite"))
            assertEquals(ReportInvite.State.WAITING, ReportInvite.state(context))
            val before = onMain { find(screen, "open_alarms") }
            val focus = focused(screen)
            if (tv) assertEquals("nav_0", focus?.tag)
            serviceSays("connected")
            eventually("the invite", 5_000) { shown(screen, "home_report_invite") }
            assertEquals(ReportInvite.State.SHOWING, ReportInvite.state(context))
            Thread.sleep(2_500)   // two more ticks: nothing is built again
            assertTrue("the home screen is not rebuilt", before === onMain { find(screen, "open_alarms") })
            assertTrue("the focus stays", focus === focused(screen))
            assertEquals(1, onMain { views(screen.window.decorView).count { it.tag == "home_report_invite" } })
            if (tv) reachable(screen, "home")
        }
        serviceSays("stopped")
        home { _, screen ->
            assertTrue("it stays until answered, connected or not", shown(screen, "home_report_invite"))
            if (tv) assertEquals("nav_0", focused(screen)?.tag)
            if (tv) press(screen, "home_report_dismiss") else click(screen, "home_report_dismiss")
            assertFalse(shown(screen, "home_report_invite"))
            if (tv) assertEquals("the focus goes to the main control", context.getString(R.string.probe_start_service), (focused(screen) as? Button)?.text?.toString())
        }
        serviceSays("connected")
        home { _, screen ->
            Thread.sleep(1_500)
            assertFalse("never again", shown(screen, "home_report_invite"))
            assertEquals(ReportInvite.State.DONE, ReportInvite.state(context))
        }
    }

    @Test fun reportingFromTheInviteEndsIt() {
        ReportInvite.connectedSeen(context)
        home { _, screen ->
            opens(ReportActivity::class.java) { click(screen, "home_report_open") }
            assertFalse(shown(screen, "home_report_invite"))
            assertEquals(ReportInvite.State.DONE, ReportInvite.state(context))
        }
    }
}
