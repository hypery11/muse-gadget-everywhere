package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.LocaleManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.text.StaticLayout
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import java.text.DateFormatSymbols
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Every screen in every language: English, the pseudo-locales en-XA (longer, accented) and ar-XB (right to left), Traditional
 * Chinese and Japanese. Each language gets one tour of the screens, which the tests share: every text the screens showed,
 * whether all of it could be seen, and a screenshot of each page in /sdcard/Download/locale-shots/<language>/.
 *
 * Android 13 and later give the app a language of its own. Before that the test changes the system's language with the
 * emulator's Custom Locale app, and puts it back afterwards; where that app is missing the tests are skipped.
 */
@RunWith(AndroidJUnit4::class)
class LocaleDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val tv get() = Hardware.isTv(context)

    /** What may show in English, or without the pseudo-locale's accents, in every language. The one list of exceptions. */
    private object Exceptions {
        /** Names stay as they are. "Muse Gadget" is the short brand on the home screen; the last is the app's package name. */
        val names = listOf("Muse Gadget Everywhere", "Muse Gadget", "Hey Muse", "SDK token", "Home Assistant", "MQTT", "Muse",
            "Bluetooth", "Android", "GitHub", "QR", "ai.muse.gadgeteverywhere")
        /** Links are addresses, not words. */
        val link = Regex("https?://\\S+")
        /** Views that are English by design, with all they hold: the report as it will be sent, the licences, the Python runtime's own answer. */
        val englishViews = setOf("report_preview", "licenses_list", "probe_python")
        /** May be cut short: the standby screen does that with Muse's card and with the alarm's own name. */
        val mayBeCut = setOf("standby_title", "standby_text", "standby_alarm")

        /**
         * Why [view] may show English, or null. Besides [englishViews]: Android's own words for the time, the date and the days,
         * which follow its own locale data. User data, device facts and the health check's English details are in [Tour.own].
         */
        fun englishByDesign(view: TextView, text: String): String? = when {
            generateSequence<View>(view) { it.parent as? View }.any { it.tag in englishViews } -> "English by design"
            view is TextClock -> "Android's clock"
            text in DateFormatSymbols.getInstance().shortWeekdays -> "Android's day name"
            else -> null
        }

        /** [text] without what stays as it is in every language: names, links and [own], the test's data and the device's. */
        fun rest(text: String, own: Collection<String>): String {
            // A name may be split over two lines, as "Muse Gadget\nEverywhere" is on a TV.
            val space = Regex("\\s+")
            var rest = link.replace(text, " ").replace(space, " ")
            for (part in (own + names).filter { it.isNotBlank() }.sortedByDescending { it.length }) rest = rest.replace(part.replace(space, " "), " ")
            return rest
        }
    }

    /**
     * One text on one screen: what it said, why it may be English, why not all of it can be seen (null when it can), and where
     * its lines end, but the last.
     */
    private class Seen(val screen: String, val text: String, val tag: String?, val english: String?, val cut: String?, val breaks: List<Int>) {
        override fun toString() = "$screen${tag?.let { " [$it]" } ?: ""}: \"${text.replace("\n", "\\n").take(160)}\"" + (cut?.let { " — $it" } ?: "")
        /** The text as its lines show it, a slash between them. */
        val lines get() = (listOf(0) + breaks + text.length).zipWithNext { a, b -> text.substring(a, b).trim() }.joinToString(" / ")
    }

    /**
     * One language's tour: all it saw; the test's data and the device's, which every screen shows as it is; and the health
     * check's own English words, which Diagnostics shows where the app has no translation for them, by design.
     */
    private class Tour(val seen: List<Seen>, val own: Set<String>, val health: Set<String>, val screens: List<String>, val grayed: List<String>) {
        /** [seen] without what stays as it is in every language. */
        fun rest(seen: Seen) = Exceptions.rest(seen.text, if (seen.screen == "diagnostics") own + health else own)
    }

    companion object {
        private const val SHOTS = "/sdcard/Download/locale-shots"
        /** The languages a tour goes through: the folder name and the language tag. */
        private val LANGUAGES = linkedMapOf("en" to "en-US", "en-XA" to "en-XA", "ar-XB" to "ar-XB", "zh-TW" to "zh-TW", "ja" to "ja")
        /** One tour per language, for all the tests of a run. */
        private val tours = mutableMapOf<String, Tour>()
    }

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

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    private fun settle() { instrumentation.waitForIdleSync(); Thread.sleep(500); instrumentation.waitForIdleSync() }

    // The language.

    private fun configured(tag: String): Context = context.createConfigurationContext(
        Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) })

    private val english = Locales.english(context)

    private fun matches(now: Locale, wanted: Locale) = now.language == wanted.language &&
        (wanted.country.isEmpty() || now.country == wanted.country) && (wanted.script.isEmpty() || now.script == wanted.script)

    private fun speaks(wanted: Locale) = matches(context.resources.configuration.locales[0], wanted)

    /** The app speaks [tag] while [body] runs, and what it spoke before afterwards, whatever happens. */
    private fun <T> inLanguage(tag: String, body: () -> T): T {
        val wanted = Locale.forLanguageTag(tag)
        if (Build.VERSION.SDK_INT >= 33) {
            val manager = context.getSystemService(LocaleManager::class.java)
            val before = manager.applicationLocales
            try {
                manager.applicationLocales = LocaleList.forLanguageTags(tag)
                eventually("the app speaks $tag") { speaks(wanted) }
                return body()
            } finally {
                manager.applicationLocales = before
                val back = if (before.isEmpty) Resources.getSystem().configuration.locales[0] else before[0]
                eventually("the app's language is back to $back") { speaks(back) }
            }
        }
        assumeTrue("the emulator's Custom Locale app changes the system's language", "package:" in shell("pm path com.android.customlocale2"))
        assumeTrue("$tag: the Custom Locale app takes a language and a country", wanted.script.isEmpty())
        val before = Resources.getSystem().configuration.locales[0]
        try {
            system(wanted)
            return body()
        } finally {
            system(before)
        }
    }

    /** Android 7 to 12: the system's language, as the emulator's Custom Locale app sets it (language_COUNTRY). */
    private fun system(locale: Locale) {
        val country = locale.country.ifEmpty { mapOf("ja" to "JP", "en" to "US", "zh" to "TW")[locale.language].orEmpty() }
        val name = if (country.isEmpty()) locale.language else "${locale.language}_$country"
        val answer = shell("am broadcast -a com.android.intent.action.SET_LOCALE --es com.android.intent.extra.LOCALE $name com.android.customlocale2")
        eventually("the system speaks $name (${answer.trim()})") { speaks(locale) }
    }

    // Looking at a screen.

    private fun views(view: View): List<View> =
        if (view is ViewGroup) listOf(view) + (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else listOf(view)

    private fun find(screen: Activity, tag: String): View? = screen.window.decorView.findViewWithTag(tag)
    private fun shown(screen: Activity, tag: String) = onMain { find(screen, tag)?.isShown == true }
    private fun text(screen: Activity, tag: String) = onMain { (find(screen, tag) as? TextView)?.takeIf { it.isShown }?.text?.toString() }
    private fun click(screen: Activity, tag: String) {
        onMain {
            val view = find(screen, tag)
            assertTrue("$tag can be pressed", view != null && view.isShown && view.isEnabled)
            view!!.performClick()
        }
        settle()
    }

    /** The texts on [screen] that show, the hint of an empty box included, without the spaces around them. */
    private fun texts(screen: Activity): List<String> = onMain {
        views(screen.window.decorView).filterIsInstance<TextView>().filter { it.isShown }.map { shownText(it).trim() }.filter { it.isNotEmpty() }
    }

    private fun shownText(view: TextView): String {
        val text = view.text?.toString().orEmpty()
        return if (text.isEmpty() && view is EditText) view.hint?.toString().orEmpty() else text
    }

    private val asianScripts = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA)
    private val asianMarks = setOf(Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION, Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS)

    /** A line may break before and after [c]. */
    private fun asian(c: Char) = Character.UnicodeScript.of(c.code) in asianScripts || Character.UnicodeBlock.of(c) in asianMarks

    /** Why [view] does not show all of its text, or null when it does. [page] scrolls the screen's page. */
    private fun cut(view: TextView, text: String, page: ScrollView?): String? {
        val layout = view.layout ?: return "not laid out"
        val lines = layout.lineCount
        (0 until lines).firstOrNull { layout.getEllipsisCount(it) > 0 }?.let { return "cut short with … on line ${it + 1}" }
        if (view.maxLines in 1 until Int.MAX_VALUE && lines > view.maxLines) return "$lines lines, ${view.maxLines} shown"
        // The time on the standby screen reads as one thing; 上午 on a line of its own does not.
        if (view.tag == "standby_clock" && lines > 1) return "the time takes $lines lines"
        val across = view.width - view.compoundPaddingLeft - view.compoundPaddingRight
        if (view is EditText) {
            // A box scrolls its own text; its hint is what can be cut off: at the side of a box that scrolls sideways,
            // or below its last line.
            if (view.text.isEmpty()) {
                if (layout.width > across + 1) {
                    val need = view.paint.measureText(text)
                    if (need > across + 1) return "the hint needs ${need.toInt()} px of $across"
                } else if (view.maxLines in 1 until Int.MAX_VALUE) {
                    val need = StaticLayout.Builder.obtain(text, 0, text.length, view.paint, across).build().lineCount
                    if (need > view.maxLines) return "the hint needs $need lines, ${view.maxLines} shown"
                }
            }
        } else {
            val room = view.height - view.compoundPaddingTop - view.compoundPaddingBottom
            if (layout.height > room + 1) return "${layout.height} px of text in $room px"
            val widest = (0 until lines).maxOf { line ->
                // Android 15 sets a 。 or 、 at the end of a line in half its width; the layout still counts all of it.
                val last = layout.text.getOrNull(layout.getLineVisibleEnd(line) - 1)
                layout.getLineMax(line) - if (last != null && Character.UnicodeBlock.of(last) in asianMarks) view.textSize / 2 else 0f
            }
            if (widest > across + 1) return "a line of ${widest.toInt()} px in $across px"
            // Too narrow for its own words, a view breaks them apart. Chinese and Japanese break between any two characters.
            val word = Exceptions.link.replace(text, " ").map { if (it.isWhitespace() || asian(it)) ' ' else it }.joinToString("").split(' ')
                .filter { w -> w.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN } }
                .maxByOrNull { view.paint.measureText(it) }
            if (word != null && view.paint.measureText(word) > across + 1) return "\"$word\" needs ${view.paint.measureText(word).toInt()} px of $across"
        }
        return outside(view, page)
    }

    /**
     * The ancestor that cuts [view] off, or null. Inside a view that scrolls, only the sides count: the remote scrolls the
     * page on past its last button, Down by Down. On a TV a column that scrolls beside the page, as the home screen's does,
     * is another matter: it is meant to fit, and a text at its end that takes no focus, with nothing after it that does,
     * shows only after one more press of Down at its last button, which nothing on the screen suggests.
     */
    private fun outside(view: View, page: ScrollView?): String? {
        var left = view.left + view.translationX; var top = view.top + view.translationY
        var right = left + view.width; var bottom = top + view.height
        var upright = true
        var parent = view.parent as? ViewGroup
        while (parent != null) {
            if (parent is ScrollView || parent is AbsListView) {
                if (upright && tv && parent is ScrollView && parent !== page && !view.isFocusable && lastToFocus(view, parent)) {
                    val end = parent.scrollY + parent.height - parent.paddingBottom
                    if (bottom > end + 1) return "outside the ScrollView beside the page by ${(bottom - end).toInt()} px at the bottom, nothing after it takes the focus"
                }
                upright = false
            }
            val x = parent.scrollX; val y = parent.scrollY
            val over = listOf("left" to -(left - x), "right" to right - x - parent.width).let {
                if (upright) it + listOf("top" to -(top - y), "bottom" to bottom - y - parent.height) else it
            }.filter { it.second > 1 }
            if (over.isNotEmpty())
                return "outside its ${parent.javaClass.simpleName}${parent.tag?.let { " [$it]" } ?: ""} by " + over.joinToString { "${it.second.toInt()} px at the ${it.first}" }
            val dx = parent.left + parent.translationX - x; val dy = parent.top + parent.translationY - y
            left += dx; right += dx; top += dy; bottom += dy
            parent = parent.parent as? ViewGroup
        }
        return null
    }

    /** Nothing in [scroll] after [view] can take the focus. */
    private fun lastToFocus(view: View, scroll: ScrollView): Boolean =
        views(scroll).let { all -> all.drop(all.indexOf(view) + 1).none { it.isFocusable && it.isEnabled && it.isShown } }

    /** Every text that shows on [screen], with what may be said about it. */
    private fun look(name: String, screen: Activity, seen: MutableList<Seen>) = onMain {
        val page = page(screen)
        for (view in views(screen.window.decorView)) {
            if (view !is TextView || !view.isShown) continue
            val text = shownText(view)
            if (text.isBlank()) continue
            val layout = view.layout
            val breaks = if (layout != null && layout.text.toString() == text) (0 until layout.lineCount - 1).map { layout.getLineEnd(it) } else emptyList()
            seen.add(Seen(name, text, view.tag as? String, Exceptions.englishByDesign(view, text), cut(view, text, page), breaks))
        }
    }

    /** The view that scrolls [screen]'s page: the largest. On a TV the home screen's side column scrolls too. */
    private fun page(screen: Activity): ScrollView? =
        views(screen.window.decorView).filterIsInstance<ScrollView>().filter { it.isShown }.maxByOrNull { it.width * it.height }

    // Screenshots.

    private fun shoot(folder: String, name: String) {
        shell("mkdir -p $SHOTS/$folder")
        shell("screencap -p $SHOTS/$folder/$name.png")
    }

    /** The screen, then the rest of a long page one screenful at a time, back at the top afterwards. */
    private fun shootPage(folder: String, name: String, screen: Activity) {
        val scroller = onMain { page(screen) }
        if (scroller == null) { shoot(folder, name); return }
        onMain { scroller.scrollTo(0, 0) }
        settle()
        for (page in 1..8) {
            shoot(folder, if (page == 1) name else "$name-$page")
            val more = onMain { scroller.getChildAt(0).height > scroller.scrollY + scroller.height }
            if (!more) break
            onMain { scroller.scrollBy(0, scroller.height * 4 / 5) }
            settle()
        }
        onMain { scroller.scrollTo(0, 0) }
        settle()
    }

    private fun <T : Activity, V> open(type: Class<T>, intent: Intent = Intent(context, type), body: (ActivityScenario<T>, T) -> V): V =
        ActivityScenario.launch<T>(intent).use { scenario ->
            var screen: T? = null
            scenario.onActivity { screen = it }
            settle()
            body(scenario, screen!!)
        }

    // The tour.

    /** The test's own data, as a person would have written it: shown as it is, in any language. */
    private class Own(val asked: String, val answer: String, val alarm: String, val cardTitle: String, val cardText: String) {
        val all get() = listOf(asked, answer, alarm, cardTitle, cardText)
    }

    private fun own(folder: String) = when (folder) {
        "zh-TW" -> Own("明天會下雨嗎？", "三點以後會下小雨。", "游泳", "今天", "三點以後下雨")
        "ja" -> Own("明日は雨が降りますか？", "三時から小雨になります。", "水泳", "今日", "三時から雨")
        else -> Own("Will it rain tomorrow?", "Light rain after three.", "Swim", "Today", "Rain from three")
    }

    /** Answers the chat page's history with one question and its answer, and sends nothing. */
    private class History(private val own: Own) : ChatSender {
        override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int) = JSONObject().put("ok", false).put("error", "not in this test")
        override fun sendVoice(wav: ByteArray, waitS: Int) = JSONObject().put("ok", false).put("error", "not in this test")
        override fun upload(name: String, bytes: ByteArray, mime: String) = JSONObject().put("ok", false).put("error", "not in this test")
        override fun history(limit: Int): JSONObject = JSONObject().put("ok", true).put("messages", JSONArray()
            .put(JSONObject().put("id", "q").put("role", "user").put("text", own.asked))
            .put(JSONObject().put("id", "a").put("role", "assistant").put("text", own.answer)))
    }

    private fun tour(folder: String): Tour = tours.getOrPut(folder) { inLanguage(LANGUAGES.getValue(folder)) { visit(folder) } }

    /** Every screen in the language the app speaks now. Everything the tour changes is put back before it returns. */
    private fun visit(folder: String): Tour {
        val seen = mutableListOf<Seen>()
        val screens = mutableListOf<String>()
        val mine = own(folder)
        val health = mutableSetOf<String>()
        val grayed = mutableListOf<String>()
        var count = 0
        fun at(name: String, screen: Activity, whole: Boolean = true) {
            look(name, screen, seen)
            if (Build.VERSION.SDK_INT >= 26 && onMain { page(screen)?.defaultFocusHighlightEnabled == true }) grayed.add(name)
            screens.add(name)
            val file = "%02d-%s".format(Locale.ROOT, ++count, name)
            if (whole) shootPage(folder, file, screen) else shoot(folder, file)
        }
        shell("rm -rf $SHOTS/$folder")

        val invite = context.getSharedPreferences("report_invite", Context.MODE_PRIVATE)
        val inviteBefore = invite.getString("state", null)
        val sender = ChatClient.sender
        val subscriber = ChatModel.subscriber
        val diagnoser = ProbeActivity.diagnoser
        val browse = ReportActivity.canBrowse
        var alarm: Alarm? = null
        try {
            invite.edit().putString("state", ReportInvite.State.SHOWING.name).commit()
            ChatModel.reset()
            ChatClient.sender = History(mine)
            ChatModel.subscriber = ChatSubscriber { null }
            // Far from now, so that it does not ring during the tour.
            val hour = (java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) + 12) % 24
            alarm = onMain { Alarms.setAlarm(context, "%02d:30".format(Locale.ROOT, hour), listOf("mon", "tue", "wed", "thu", "fri"), mine.alarm) }
            onMain { LastCard.keep(JSONObject().put("title", mine.cardTitle).put("text", mine.cardText)) }

            open(ControlActivity::class.java) { _, home ->
                eventually("the report invite") { shown(home, "home_report_invite") }
                at("home", home)
                for ((page, name) in listOf("display", "media", "scenes", "device", "chat").withIndex()) {
                    click(home, "nav_${page + 1}")
                    if (name == "chat") eventually("the conversation") { texts(home).any { mine.answer in it } }
                    at(name, home)
                }
            }

            open(PairActivity::class.java) { _, pair ->
                at("pair", pair)
                onMain { pair.showFailure(context.getString(R.string.pair_cant_pair, context.getString(R.string.pair_no_peripheral))) }
                eventually("the report button") { shown(pair, "pair_report") }
                settle()
                at("pair-failure", pair)
            }

            // The real health check, for its rows in this language; its English details are shown as they are, by design.
            val checked = CountDownLatch(1)
            ProbeActivity.diagnoser = { app -> diagnoser(app).also { result ->
                (result as? JSONObject)?.optJSONArray("checks")?.let { checks ->
                    for (i in 0 until checks.length()) checks.getJSONObject(i).let { for (key in listOf("name", "detail", "next")) health.add(it.optString(key)) }
                }
                checked.countDown()
            } }
            open(ProbeActivity::class.java) { _, probe ->
                assertTrue("the health check", checked.await(150, TimeUnit.SECONDS))
                eventually("the health check's rows") { onMain { find(probe, "health_run_again")!!.isEnabled } }
                val waiting = context.getString(R.string.probe_python_waiting)
                eventually("the Python runtime's answer", 60_000) { text(probe, "probe_python").let { it != null && it != waiting } }
                settle()
                at("diagnostics", probe)
            }

            open(SettingsActivity::class.java) { _, settings ->
                val sections = listOf(R.string.settings_home, R.string.settings_mqtt, R.string.settings_privacy, R.string.settings_calls,
                    R.string.settings_wake, R.string.settings_automation).map { context.getString(it) }
                onMain {
                    views(settings.window.decorView).filterIsInstance<Button>().filter { it.isShown && it.text.toString() in sections }.forEach { it.performClick() }
                }
                settle()
                at("settings", settings)
            }

            open(AlarmsActivity::class.java) { _, alarms ->
                eventually("the alarm") { texts(alarms).contains(mine.alarm) }
                at("alarms", alarms)
            }

            // Android explains full screen the first time an app hides the bars; that notice would cover the clock.
            val notice = "immersive_mode_confirmations"
            val seen = shell("settings get secure $notice").trim()
            try {
                shell("settings put secure $notice confirmed")
                open(StandbyActivity::class.java) { _, standby ->
                    eventually("the card") { text(standby, "standby_text") == mine.cardText }
                    Thread.sleep(500)
                    at("standby", standby, whole = false)
                }
            } finally {
                shell(if (seen == "null") "settings delete secure $notice" else "settings put secure $notice $seen")
            }

            report(::at)

            open(LicensesActivity::class.java) { _, licenses -> at("licenses", licenses, whole = false) }
            open(CallActivity::class.java) { _, call -> at("call", call) }
        } finally {
            ProbeActivity.diagnoser = diagnoser
            ReportActivity.canBrowse = browse
            ChatClient.sender = sender
            ChatModel.subscriber = subscriber
            ChatModel.reset()
            onMain { LastCard.clear() }
            alarm?.let { onMain { Alarms.delete(context, it.id) } }
            invite.edit().apply { if (inviteBefore == null) remove("state") else putString("state", inviteBefore) }.commit()
        }
        return Tour(seen, mine.all.toSet() + "${Build.MANUFACTURER} ${Build.MODEL}", health, screens, grayed)
    }

    /** Every page of the report: the intro, each step of the self-test, the microphone while it records, the preview, sending. */
    private fun report(at: (String, Activity, Boolean) -> Unit) {
        // Its health check is a stand-in that answers at once; the preview is English whatever the language.
        ProbeActivity.diagnoser = {
            JSONObject().put("report", "r").put("checks", JSONArray()
                .put(JSONObject().put("name", "Pairing").put("key", "pairing").put("status", "ok").put("detail", "").put("next", ""))
                .put(JSONObject().put("name", "Network").put("key", "network").put("status", "warn").put("detail", "").put("next", "")))
        }
        ReportActivity.canBrowse = { true }
        open(ReportActivity::class.java) { _, screen ->
            at("report-intro", screen, true)
            click(screen, "report_start")
            var last: String? = null
            for ((i, step) in Step.values().withIndex()) {
                eventually("the step $step") { text(screen, "report_step_title").let { it != null && it != last } }
                last = text(screen, "report_step_title")
                at("report-step-${i + 1}-${step.name.lowercase()}", screen, true)
                if (step == Step.MICROPHONE && shown(screen, "report_step_action")) {
                    // An open microphone is always said on the screen.
                    val recording = context.getString(R.string.report_recording)
                    click(screen, "report_step_action")
                    eventually("the recording line", 5_000) { text(screen, "report_step_status") == recording }
                    at("report-recording", screen, false)
                }
                click(screen, if (shown(screen, "report_skip")) "report_skip" else "report_next")
            }
            eventually("the preview") { shown(screen, "report_preview") && onMain { find(screen, "report_continue")!!.isEnabled } }
            at("report-preview", screen, true)
            click(screen, "report_continue")
            eventually("the send page") { shown(screen, if (tv) "report_qr" else "report_share") }
            at("report-send", screen, true)
            if (tv) {
                click(screen, "report_qr_text")
                at("report-send-text", screen, true)
            } else {
                click(screen, "report_show_qr")
                eventually("the QR code") { shown(screen, "report_qr") }
                at("report-send-qr", screen, true)
            }
        }
    }

    private val expected = listOf("home", "display", "media", "scenes", "device", "chat", "pair", "pair-failure", "diagnostics",
        "settings", "alarms", "standby", "report-intro") + Step.values().mapIndexed { i, step -> "report-step-${i + 1}-${step.name.lowercase()}" } +
        listOf("report-preview", "report-send", "licenses", "call")

    private fun Tour.complete(folder: String): Tour {
        val missing = expected - screens.toSet()
        assertTrue("$folder: the tour missed $missing", missing.isEmpty())
        return this
    }

    private fun failures(what: String, found: List<Any>) = "$what (${found.size}):\n" + found.joinToString("\n")

    // The tests.

    /** Text from a string of the app in en-XA: accented letters, or for one with few letters to accent, the brackets and the words added at the end. */
    private fun accented(text: String) =
        text.any { it.code > 0x7F && it.isLetter() && Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN } ||
            Regex("\\[[\\s\\S]* (one|two|three|four|five|six|seven|eight|nine|ten)]").containsMatchIn(text)

    @Test fun pseudoLocaleShowsNoHardCodedText() {
        val tour = tour("en-XA").complete("en-XA")
        val plain = tour.seen.filter { seen ->
            val rest = tour.rest(seen)
            seen.english == null && rest.any { it.isLetter() } && !accented(rest)
        }
        assertTrue(failures("Texts that are not from the app's strings", plain.distinctBy { it.screen + it.text }), plain.isEmpty())
    }

    /** Every English string, and each formatted one as a pattern its filled-in text would match. */
    private val englishStrings: Pair<Set<String>, List<Regex>> by lazy {
        val res = english.resources
        val strings = R.string::class.java.fields.associate { it.name to res.getString(it.getInt(null)) }
        // A title in two colours is one text: the two strings joined.
        val titles = strings.keys.filter { it.endsWith("_a") }.mapNotNull { a -> strings[a.dropLast(2) + "_b"]?.let { TwoTone.join(strings.getValue(a), it) } }
        val texts = strings.values + titles +
            R.plurals::class.java.fields.flatMap { field -> listOf(1, 2).map { res.getQuantityText(field.getInt(null), it).toString() } }
        val placeholder = Regex("%(\\d+\\$)?[-#+ 0,(]*\\d*(\\.\\d+)?[a-zA-Z%]")
        val patterns = texts.filter { placeholder.containsMatchIn(it) }.mapNotNull { format ->
            val parts = placeholder.split(format)
            // A format of little but placeholders would match anything.
            if (parts.sumOf { part -> part.count { it.isLetter() } } < 3) null
            else Regex(parts.joinToString("[\\s\\S]*") { Regex.escape(it) })
        }
        texts.toSet() to patterns
    }

    @Test fun completeLocalesShowNoEnglish() {
        val (texts, patterns) = englishStrings
        val found = listOf("zh-TW", "ja").flatMap { folder ->
            val tour = tour(folder).complete(folder)
            tour.seen.filter { seen ->
                // A title of one part ends in a space: TwoTone.join(a, "").
                val text = seen.text.trim()
                seen.english == null && tour.rest(seen).any { it.isLetter() } && (text in texts || patterns.any { it.matches(text) })
            }.map { "$folder $it" }
        }
        assertTrue(failures("English on a translated screen", found.distinct()), found.isEmpty())
    }

    @Test fun nothingIsCutOff() {
        val found = LANGUAGES.keys.flatMap { folder ->
            tour(folder).complete(folder).seen.filter { it.cut != null && it.tag !in Exceptions.mayBeCut }.map { "$folder $it" }
        }
        assertTrue(failures("Texts that do not show whole", found.distinct()), found.isEmpty())
    }

    @Test fun alarmDaysAreSeparatedTheWayEachLanguageDoes() {
        // The tour's alarm rings Monday to Friday.
        val found = listOf("en" to ", ", "zh-TW" to "、", "ja" to "、").mapNotNull { (folder, separator) ->
            val names = DateFormatSymbols.getInstance(Locale.forLanguageTag(LANGUAGES.getValue(folder))).shortWeekdays
            val days = (java.util.Calendar.MONDAY..java.util.Calendar.FRIDAY).joinToString(separator) { names[it] }
            val alarms = tour(folder).complete(folder).seen.filter { it.screen == "alarms" }
            if (alarms.any { days in it.text }) null else "$folder: no \"$days\" in ${alarms.map { it.text }}"
        }
        assertTrue(failures("Alarm days", found), found.isEmpty())
    }

    /** The home screen in Japanese while the service runs unpaired: the longest status it shows. */
    private fun unpairedHome(): List<Seen> = inLanguage("ja") {
        val unpaired = configured("ja").getString(R.string.service_unpaired)
        // As ReportDeviceTest does: the state the screens show, without a service.
        val state = GadgetService::class.java.getDeclaredField("lastState").apply { isAccessible = true }
        val before = GadgetService.lastState
        state.set(null, "unpaired")
        try {
            open(ControlActivity::class.java) { _, home ->
                eventually("the unpaired status") { unpaired in texts(home) }
                mutableListOf<Seen>().also { look("home-unpaired", home, it) }
            }
        } finally {
            state.set(null, before)
        }
    }

    @Test fun japaneseTitlesButtonsAndStatusBreakBetweenWords() {
        assumeTrue("breaks between phrases: Android 13 and later", Build.VERSION.SDK_INT >= 33)
        // Seen broken inside a word: 新しい役 / 目を。 in the home title, このデバイスについて報 / 告 in a button.
        val japanese = configured("ja")
        val texts = listOf(R.string.home_title, R.string.home_report_open, R.string.report_open, R.string.service_unpaired)
            .map { japanese.getString(it) }.distinct()
        val seen = tour("ja").complete("ja").seen + unpairedHome()
        val missing = texts.filter { text -> seen.none { text in it.text } }
        assertTrue("not seen: $missing", missing.isEmpty())
        // Where Android's own dictionary says a Japanese word ends.
        val words = android.icu.text.BreakIterator.getWordInstance(android.icu.util.ULocale.JAPANESE)
        val found = seen.filter { one ->
            texts.any { text ->
                val at = one.text.indexOf(text)
                words.setText(text)
                at >= 0 && one.breaks.any { it in at + 1 until at + text.length && !words.isBoundary(it - at) }
            }
        }.map { "$it, shown as ${it.lines}" }
        assertTrue(failures("Japanese words broken over two lines", found), found.isEmpty())
    }

    @Test fun noPageTurnsGrayUnderTheFocus() {
        assumeTrue("a highlight of its own for the focus: Android 8 and later", Build.VERSION.SDK_INT >= 26)
        val grayed = tour("en").complete("en").grayed
        assertTrue("Pages whose scroll view is drawn gray when it has the focus: $grayed", grayed.isEmpty())
    }

    @Test fun aFinishedCallIsDescribedInTheScreensLanguage() {
        // A call ended after a quiet stretch while the app spoke English; now it speaks Japanese, and Call opens from the chat.
        val fields = listOf("state", "endReason", "endMessage").associateWith { CallSession::class.java.getDeclaredField(it).apply { isAccessible = true } }
        val before = fields.mapValues { it.value.get(null) }
        try {
            fields.getValue("state").set(null, "ended")
            fields.getValue("endReason").set(null, "idle_timeout")
            fields.getValue("endMessage").set(null, english.getString(R.string.call_end_idle))
            val shown = inLanguage("ja") { open(CallActivity::class.java) { _, call -> text(call, "call_message") } }
            assertTrue("the end of the call in Japanese: $shown", shown == configured("ja").getString(R.string.call_end_idle))
        } finally {
            for ((name, value) in before) fields.getValue(name).set(null, value)
        }
    }

    /** The home screen in [tag], with a screenshot in its own folder. */
    private fun homeIn(tag: String): List<String> = inLanguage(tag) {
        shell("rm -rf $SHOTS/$tag")
        open(ControlActivity::class.java) { _, home ->
            shoot(tag, "01-home")
            texts(home)
        }
    }

    @Test fun hongKongAndMacauGetTraditionalChinese() {
        val chinese = configured("zh-TW").getString(R.string.home_title)
        val tags = listOf("zh-HK", "zh-MO") + if (Build.VERSION.SDK_INT >= 33) listOf("zh-Hant") else emptyList()
        for (tag in tags) {
            val shown = homeIn(tag)
            assertTrue("$tag: $shown", chinese in shown && english.getString(R.string.home_title) !in shown)
        }
    }

    @Test fun chinaAndSingaporeGetSimplifiedChinese() {
        val simplified = configured("zh-CN").getString(R.string.home_title)
        assertTrue("not English or Traditional Chinese: $simplified",
            simplified != english.getString(R.string.home_title) && simplified != configured("zh-TW").getString(R.string.home_title))
        val tags = listOf("zh-CN", "zh-SG") + if (Build.VERSION.SDK_INT >= 33) listOf("zh-Hans") else emptyList()
        for (tag in tags) {
            val shown = homeIn(tag)
            assertTrue("$tag: $shown", simplified in shown && english.getString(R.string.home_title) !in shown)
        }
    }

    private fun serviceNotification(): Notification? =
        context.getSystemService(NotificationManager::class.java).activeNotifications.firstOrNull { it.id == 1 }?.notification

    private fun says(note: Notification?, words: Context): Boolean {
        val state = GadgetService.lastState
        return note != null && note.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == words.getString(R.string.notif_channel) &&
            note.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == words.getString(GadgetService.stateLabel(state))
    }

    @Test fun switchingLanguageWhileOpenUpdatesTheScreen() {
        assumeTrue("an app language of its own: Android 13 and later", Build.VERSION.SDK_INT >= 33)
        val japanese = configured("ja")
        assertTrue("Japanese is not English", japanese.getString(R.string.home_title) != english.getString(R.string.home_title))
        // The service stays on this device: it never reaches Muse in this test.
        Startup.ensurePython(context)
        Python.getInstance().getModule("builtins").callAttr("exec",
            "from musegadget.service import Service\nasync def _local_test_run(self):\n    await self._stop.wait()\nService.run = _local_test_run",
            Python.getInstance().getModule("builtins").callAttr("dict"))
        inLanguage("en-US") {
            onMain { GadgetService.start(context) }
            try {
                eventually("the service's notification in English", 30_000) { says(serviceNotification(), english) }
                open(ControlActivity::class.java) { _, first ->
                    assertTrue(english.getString(R.string.home_title) in texts(first))
                    context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("ja")
                    eventually("the home screen again, in Japanese") {
                        val now = GadgetApplication.visibleActivity.get()
                        now is ControlActivity && now !== first && japanese.getString(R.string.home_title) in texts(now)
                    }
                    shell("rm -rf $SHOTS/switch")
                    shoot("switch", "01-home-ja")
                    // The notification follows with its next update.
                    onMain { GadgetService.connectionChanged(if (GadgetService.lastState == "reconnecting") "connecting" else "reconnecting") }
                    eventually("the service's notification in Japanese", 10_000) { says(serviceNotification(), japanese) }
                }
            } finally {
                onMain { GadgetService.stop(context) }
                eventually("the service stops", 20_000) { !GadgetService.running }
            }
        }
    }
}
