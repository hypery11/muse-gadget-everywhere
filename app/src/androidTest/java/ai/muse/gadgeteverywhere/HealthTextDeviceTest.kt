package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.URLDecoder
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The health check in another language: the screen speaks it, every report stays English. The language is the
 * pseudo-locale en-XA, in which every translated string is accented; `-e language ja` runs the same check in Japanese.
 */
@RunWith(AndroidJUnit4::class)
class HealthTextDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val language = InstrumentationRegistry.getArguments().getString("language") ?: "en-XA"

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun eventually(what: String, millis: Long = 15_000, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + millis
        while (SystemClock.elapsedRealtime() < end) { if (check()) return; Thread.sleep(100) }
        assertTrue("$what within $millis ms", check())
    }

    /** A private field of a screen: what it shows and what it would send. */
    private fun field(screen: Activity, name: String): Any? =
        screen.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(screen)

    private fun <T : Activity> ActivityScenario<T>.screen(): T {
        var screen: T? = null
        onActivity { screen = it }
        return screen!!
    }

    private fun ascii(text: CharSequence) = text.all { it == '\n' || it in ' '..'~' }

    private class Row(val name: String, val words: String)

    /** The Health check card: a row with the name and status of each check, and the words under it. */
    private fun rows(probe: ProbeActivity): List<Row> = onMain {
        val box = field(probe, "healthRows") as ViewGroup
        (0 until box.childCount - 1 step 2).map { i ->
            val row = box.getChildAt(i) as ViewGroup
            val name = (0 until row.childCount).firstNotNullOf { row.getChildAt(it) as? TextView }
            Row("${name.text}", "${(box.getChildAt(i + 1) as TextView).text}")
        }
    }

    /** The app's language is [language] while [body] runs, and what it was before afterwards, whatever happens. */
    private fun inLanguage(body: () -> Unit) {
        assumeTrue("an app language of its own: Android 13 and later", Build.VERSION.SDK_INT >= 33)
        val manager = context.getSystemService(LocaleManager::class.java)
        val before = manager.applicationLocales
        fun now() = context.resources.configuration.locales
        try {
            manager.applicationLocales = LocaleList.forLanguageTags(language)
            eventually("the app speaks $language") { now()[0].toLanguageTag() == language }
            body()
        } finally {
            manager.applicationLocales = before
            eventually("the app's language is back") { now()[0].toLanguageTag() != language || before.toLanguageTags() == language }
        }
    }

    @Test fun reportStaysEnglishUnderAnotherLanguage() = inLanguage {
        ActivityScenario.launch<ProbeActivity>(Intent(context, ProbeActivity::class.java)).use { scenario ->
            val probe = scenario.screen()
            fun report() = onMain { field(probe, "lastReport") as String }
            eventually("the health check", 120_000) { report().isNotEmpty() }
            // The English report keeps its own two marks: the dash before a next step and the ellipsis of a masked id.
            val report = report()
            assertTrue(report, ascii(report.replace(" — ", " - ").replace("…", "...")))
            for (name in listOf("Pairing", "Service", "Clock", "Notifications", "Network proxy"))
                assertTrue("$name: $report", Regex("^(OK|WARN|FAIL) $name: [A-Z]", RegexOption.MULTILINE).containsMatchIn(report))

            val rows = rows(probe)
            assertTrue("${rows.size} rows", rows.size >= 16)
            // Each way a row gets its words: keys from doctor.py for its name and its detail, resources from Doctor.
            val words = listOf("Pairing" to rows[0].name, "Service detail" to rows[2].words.substringBefore('\n'), "Notifications" to rows[6].name)
            for ((what, text) in words) assertFalse("$what in $language: $text", ascii(text))
        }

        ActivityScenario.launch<ReportActivity>(Intent(context, ReportActivity::class.java)).use { scenario ->
            val screen = scenario.screen()
            onMain { (screen.window.decorView.findViewWithTag<android.view.View>("report_skip_test")).performClick() }
            eventually("the preview", 120_000) { onMain { screen.window.decorView.findViewWithTag<TextView>("report_preview")?.isShown == true } }
            val preview = onMain { screen.window.decorView.findViewWithTag<TextView>("report_preview").text.toString() }
            val link = URLDecoder.decode(onMain { field(screen, "link") as String }, "UTF-8")
            assertEquals(preview, onMain { field(screen, "plain") as String })
            assertFalse("the Pairing check says whether it is paired: $preview", "Paired: unknown" in preview)
            for (text in listOf(preview, link)) {
                assertTrue(text, ascii(text))
                // Anything but ASCII would have become a question mark.
                val health = text.substringAfter("Health check:\n", "")
                assertTrue("the health check is there: $text", health.isNotEmpty() && '?' !in health)
                for (name in listOf("Pairing", "Clock", "Notifications", "Network proxy"))
                    assertTrue("$name: $health", Regex("^- (OK|WARN|FAIL) $name$", RegexOption.MULTILINE).containsMatchIn(health))
            }
        }
    }

    // HealthText on its own, in [language] without changing the app's.

    private val other: Context = context.createConfigurationContext(
        Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) })

    @Test fun androidChecksAreEnglishWhateverTheLanguage() {
        val checks = Doctor.androidChecks(other)
        for (i in 0 until checks.length()) {
            val check = checks.getJSONObject(i)
            val english = listOf(check.getString("name"), check.getString("detail"), check.getString("next"))
            assertTrue("$check", english.all(::ascii))
            assertNotEquals("$check", english, HealthText.render(other, check).toList())
        }
        assertEquals("Notifications", checks.getJSONObject(0).getString("name"))
        assertEquals(other.getString(R.string.doctor_notifications), HealthText.render(other, checks.getJSONObject(0)).first)
    }

    @Test fun aKeyTheAppDoesNotKnowShowsTheEnglish() {
        val check = JSONObject().put("name", "Bluetooth").put("status", "warn").put("detail", "Upstream's words.").put("next", "Do this.")
            .put("key", "bluetooth").put("detail_key", "bluetooth_off").put("next_key", "bluetooth_on").put("args", JSONArray())
        assertEquals(Triple("Bluetooth", "Upstream's words.", "Do this."), HealthText.render(other, check))
        assertEquals("MAYBE", HealthText.status(other, "maybe"))
        assertEquals(other.getString(R.string.health_status_warn), HealthText.status(other, "warn"))
    }

    @Test fun keysMakeTheSentencesInTheLanguage() {
        fun row(vararg fields: Pair<String, Any>) = HealthText.render(other, JSONObject().apply { for ((k, v) in fields) put(k, v) })
        val clock = { minutes: Int -> row("key" to "clock", "detail_key" to "clock_off", "args" to JSONArray().put(minutes)) }
        assertEquals(other.getString(R.string.health_name_clock), clock(1).first)
        for (minutes in listOf(1, 7))
            assertEquals(other.resources.getQuantityString(R.plurals.health_detail_clock_off, minutes, minutes), clock(minutes).second)
        assertEquals(other.getString(R.string.health_next_service_wait), row("next_key" to "service_wait").third)

        // doctor.py wrote the last sentence in English after upstream's words; it comes back in the language.
        val paired = row("key" to "pairing", "detail" to "Device tokens are saved. Device id ends abcdef.", "device_tail" to "abcdef")
        assertEquals(other.getString(R.string.health_device_tail, "Device tokens are saved.", "abcdef"), paired.second)

        val at = System.currentTimeMillis() / 1000 - 300
        val service = row("key" to "service", "detail_key" to "service_waiting", "args" to JSONArray().put("starting"), "registered_at" to at)
        val ago = DateUtils.getRelativeTimeSpanString(at * 1000, System.currentTimeMillis(), DateUtils.SECOND_IN_MILLIS)
        val starting = other.getString(R.string.health_detail_service_waiting, other.getString(R.string.health_state_starting))
        assertEquals(other.getString(R.string.health_registered, starting, ago), service.second)
    }

    @Test fun whatTheServiceDoesIsSaidInTheLanguage() {
        fun waiting(context: Context, state: String) = HealthText.render(context, JSONObject().put("key", "service")
            .put("detail_key", "service_waiting").put("args", JSONArray().put(state))).second
        val english = Locales.english(context)
        for ((state, word) in listOf("connecting" to R.string.health_state_connecting,
            "reconnecting" to R.string.health_state_reconnecting, "starting" to R.string.health_state_starting)) {
            assertEquals(other.getString(R.string.health_detail_service_waiting, other.getString(word)), waiting(other, state))
            // English as doctor.py wrote it, which is also what the report says.
            assertEquals("The service is $state.", waiting(english, state))
        }
        // A word the app does not know stays as it came.
        assertEquals(other.getString(R.string.health_detail_service_waiting, "warming up"), waiting(other, "warming up"))
    }

    @Test fun aRegistrationAheadOfThisClockIsNow() {
        // The service's clock and this one can disagree a little: never "In 10 minutes".
        val ahead = System.currentTimeMillis() / 1000 + 600
        val service = HealthText.render(other, JSONObject().put("key", "service").put("detail_key", "service_connected").put("registered_at", ahead))
        val now = DateUtils.getRelativeTimeSpanString(0L, 0L, DateUtils.SECOND_IN_MILLIS)
        assertEquals(other.getString(R.string.health_registered, other.getString(R.string.health_detail_service_connected), now), service.second)
    }
}
