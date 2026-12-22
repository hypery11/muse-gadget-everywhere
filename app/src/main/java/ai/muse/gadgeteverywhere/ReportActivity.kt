package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.util.Linkify
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * "Report this device": what the report holds, the self-test one step at a time, the English report as it will be
 * sent, and sending it. A phone opens the prefilled GitHub form; a TV, or a phone with nothing to open links in, shows
 * the link and the plain text as QR codes. Nothing leaves the device unless the person sends it.
 *
 * Whatever the self-test plays, records or rings stops when the screen is left (a [SelfTest] is done for good after
 * [SelfTest.stopAll]); a new one takes over when the screen is back. The answers stay.
 */
class ReportActivity : Activity() {
    private enum class Page { INTRO, TEST, PREVIEW, SEND }

    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private var page = Page.INTRO
    /** The step on the self-test page, an index into [Step.values]. */
    private var index = 0
    private val results = mutableMapOf<Step, StepResult>()
    /** Why the step on screen answered itself, or what its own button found: a string, or 0. */
    private var said = 0
    /** How the speaker step sounded: "speech", "tone" or "none"; empty before. */
    private var with = ""
    /** The step's own button was pressed: its question is next. */
    private var tried = false
    /** Null until the health check is done, or no longer waited for: then empty, and [unfinished]. */
    private var health: List<HealthLine>? = null
    /** The health check took longer than [HEALTH_WAIT_MS]: the report goes on without it, and says so. */
    private var unfinished = false
    /** When the health check began, on [SystemClock.elapsedRealtime]: a screen built again waits only for what is left. */
    private var checkSince = 0L
    private val main = Handler(Looper.getMainLooper())
    private val stopWaiting = Runnable { gaveUp() }
    private var paired: Boolean? = null
    /** The report as the preview showed it, as text and as the prefilled link: what is sent is what was seen. */
    private var plain: String? = null
    private var link: String? = null
    /** A phone shows the QR codes when asked. */
    private var qrShown = false
    /** The QR code holds the plain text, not the link. */
    private var textQr = false

    /** Only while the screen is in front. */
    private var test: SelfTest? = null
    /** The Cast step's search is under way. */
    private var searching = false
    /** The microphone was allowed while the screen was away: it records once it is back. */
    private var recordOnReturn = false
    private var checking = false
    private var status: TextView? = null

    private val step: Step get() = Step.values()[index]

    /** Tests only: the self-test the screen uses now. */
    @VisibleForTesting internal val selfTest: SelfTest? get() = test

    companion object {
        /** Whether a link can be opened here. Replaceable so tests choose either way. */
        @VisibleForTesting
        internal var canBrowse: (Context) -> Boolean = { context ->
            Intent(Intent.ACTION_VIEW, Uri.parse(DeviceReport.FORM)).resolveActivity(context.packageManager) != null
        }

        /** Whether the camera may be used. Replaceable so tests can refuse it: revoking a permission ends the app. */
        @VisibleForTesting
        internal var cameraAllowed: (Context) -> Boolean = { context ->
            context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        }

        private const val DEVICES = "https://github.com/hypery11/muse-gadget-everywhere/blob/main/docs/DEVICES.md"
        private const val MICROPHONE_REQUEST = 1
        /** Where DNS gets no answer, Android takes about 20 s for each lookup: the report does not wait for all of them. */
        private const val HEALTH_WAIT_MS = 15_000L
        private const val RING_SECONDS = 5

        fun open(context: Context) {
            val intent = Intent(context, ReportActivity::class.java)
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val (frame, column) = Ui.screenFrame(this)
        scroll = frame
        content = column
        setContentView(frame)
        savedInstanceState?.let(::restore)
        if (health == null) checkHealth()
    }

    override fun onResume() {
        super.onResume()
        test = SelfTest(this)
        begin()
        render()
        if (recordOnReturn) { recordOnReturn = false; record() }
    }

    override fun onPause() {
        test?.stopAll()   // nothing answers after this
        test = null
        searching = false
        super.onPause()
    }

    override fun onDestroy() {
        main.removeCallbacks(stopWaiting)
        super.onDestroy()
    }

    /**
     * Runs on a worker, straight into Python like the Health check card; the preview waits for it, but for no longer than
     * [HEALTH_WAIT_MS] in all. The worker holds the screen only weakly: a check that hangs does not keep it.
     */
    private fun checkHealth() {
        if (checking) return
        checking = true
        if (checkSince == 0L) checkSince = SystemClock.elapsedRealtime()
        main.postDelayed(stopWaiting, maxOf(0L, checkSince + HEALTH_WAIT_MS - SystemClock.elapsedRealtime()))
        val app = applicationContext
        val screen = WeakReference(this)
        val answer = main   // the worker refers to neither the screen nor its fields
        Thread({
            // An Error too, such as a native library that does not load: on this thread it would end the app.
            val outcome = try { ProbeActivity.diagnoser(app) } catch (e: Throwable) { e.javaClass.simpleName }
            answer.post { screen.get()?.takeIf { !it.isDestroyed }?.checked(outcome) }
        }, "report-health").start()
    }

    private fun gaveUp() {
        if (health != null) return
        health = emptyList()
        unfinished = true
        if (page == Page.PREVIEW) render()
    }

    /**
     * Status and name of every check, never their details. A check that could not run adds nothing. One that comes after
     * the wait is over still counts, unless the preview has already shown the report: what is sent is what was seen.
     */
    private fun checked(outcome: Any) {
        checking = false
        main.removeCallbacks(stopWaiting)
        if (plain != null) return
        val checks = (outcome as? JSONObject)?.optJSONArray("checks")
        val lines = mutableListOf<HealthLine>()
        var pairing: Boolean? = null
        for (i in 0 until (checks?.length() ?: 0)) {
            val check = checks!!.optJSONObject(i) ?: continue
            val line = HealthLine(check.optString("status"), check.optString("name"))
            lines.add(line)
            if (check.optString("key") == "pairing") pairing = line.status == "ok"
        }
        health = lines
        paired = pairing
        unfinished = false
        if (page == Page.PREVIEW) render()
    }

    private fun steps(): List<StepResult> = Step.values().map { results[it] ?: StepResult(it, Outcome.SKIPPED) }

    private fun facts(): DeviceFacts = DeviceFactsReader.read(this, paired)

    // The self-test.

    /** The step on screen does what it does by itself: an automatic check, or an answer this device gives for it. */
    private fun begin() {
        val test = test ?: return
        if (page != Page.TEST || step in results) return
        when (step) {
            Step.ADVERTISING -> results[step] = test.advertising()
            Step.CAST -> if (!searching) {
                searching = true
                test.cast { result ->
                    if (this.test === test && page == Page.TEST && step == Step.CAST) {
                        searching = false
                        results[Step.CAST] = result
                        render()
                    }
                }
            }
            Step.MICROPHONE ->
                if (!Hardware.micAvailable(this)) itself(Outcome.ABSENT, R.string.report_absent)
                else if (test.callActive) itself(Outcome.SKIPPED, R.string.report_skipped_call)
            Step.SPEAKER, Step.ALARM -> if (test.callActive) itself(Outcome.SKIPPED, R.string.report_skipped_call)
            Step.CAMERA ->
                if (!Hardware.cameraAvailable(this)) itself(Outcome.ABSENT, R.string.report_absent)
                // Back from the camera's own screen, which asked for the permission and was refused.
                else if (tried && !cameraAllowed(this)) itself(Outcome.SKIPPED, R.string.report_skipped_camera_permission)
            Step.CARD -> {}
        }
    }

    private fun itself(outcome: Outcome, why: Int) {
        results[step] = StepResult(step, outcome)
        said = why
    }

    /** The step's own button. */
    private fun act() {
        val test = test ?: return
        if (step in listOf(Step.SPEAKER, Step.MICROPHONE, Step.ALARM) && test.callActive) {
            itself(Outcome.SKIPPED, R.string.report_skipped_call)
            return render()
        }
        tried = true
        said = 0
        when (step) {
            Step.SPEAKER -> test.speak { sounded -> if (this.test === test) { with = sounded; showStatus() } }
            Step.MICROPHONE ->
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) record()
                else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE_REQUEST)
            Step.CAMERA -> test.openCamera()
            Step.CARD -> test.showCard()
            Step.ALARM -> {
                test.ring(RING_SECONDS)
                content.postDelayed({ if (this.test === test) showStatus() }, RING_SECONDS * 1000L + 200)
            }
            else -> {}
        }
        render()
    }

    /** The microphone is open from here until the answer: the screen says so the whole time. */
    private fun record() {
        val test = test ?: run { recordOnReturn = true; return }
        if (test.callActive) { itself(Outcome.SKIPPED, R.string.report_skipped_call); return render() }
        test.recordAndPlay { played ->
            if (this.test === test) { said = if (played) 0 else R.string.report_record_failed; showStatus() }
        }
        showStatus()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != MICROPHONE_REQUEST || page != Page.TEST || step != Step.MICROPHONE || step in results) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) record()
        else { itself(Outcome.SKIPPED, R.string.report_skipped_permission); render() }
    }

    /** Only the speaker keeps a note, and only the word for how it sounded. */
    private fun answer(outcome: Outcome) {
        results[step] = StepResult(step, outcome, if (step == Step.SPEAKER && outcome != Outcome.SKIPPED) with else "")
        next()
    }

    private fun next() {
        // What the step still plays, records or searches for ends with it.
        test?.let { if (it.busy || searching) { it.stopAll(); test = SelfTest(this) } }
        searching = false
        said = 0
        with = ""
        tried = false
        if (index + 1 < Step.values().size) index++ else page = Page.PREVIEW
        begin()
        render()
    }

    // The pages.

    private fun render() {
        content.removeAllViews()
        // The frame centres the first page it lays out; the pages after it start at the top, below the status bar.
        scroll.getChildAt(0).apply { setPadding(0, 0, 0, 0); requestApplyInsets() }
        scroll.scrollTo(0, 0)
        status = null
        val first = when (page) {
            Page.INTRO -> intro()
            Page.TEST -> testPage()
            Page.PREVIEW -> preview()
            Page.SEND -> send()
        }
        // With a remote the page starts on its main button; touch screens show no focus.
        first.post { first.requestFocus() }
    }

    private fun intro(): View {
        heading(getString(R.string.report_title))
        paragraph(getString(R.string.report_intro))
        content.addView(Ui.card(this).apply {
            layoutParams = spaced()
            addView(Ui.sectionTitle(this@ReportActivity, getString(R.string.report_holds_title)).apply { setPadding(0, 0, 0, px(4)) })
            addView(Ui.bodyText(this@ReportActivity, 15f).apply { text = getString(R.string.report_holds) })
            addView(Ui.sectionTitle(this@ReportActivity, getString(R.string.report_never_title)).apply { setPadding(0, px(14), 0, px(4)) })
            addView(Ui.bodyText(this@ReportActivity, 15f).apply { text = getString(R.string.report_never) })
        })
        paragraph(getString(R.string.report_test_about))
        val start = button(R.string.report_start, "report_start", primary = true) {
            results.clear(); plain = null; link = null
            index = 0; said = 0; with = ""; tried = false; page = Page.TEST
            begin()
            render()
        }
        val skip = button(R.string.report_skip_test, "report_skip_test") {
            results.clear(); plain = null; link = null
            for (each in Step.values()) results[each] = StepResult(each, Outcome.SKIPPED)
            page = Page.PREVIEW
            render()
        }
        content.addView(Ui.actions(this, start, skip))
        return start
    }

    private fun testPage(): View {
        heading(getString(R.string.report_test_title))
        content.addView(Ui.bodyText(this, 14f).apply {
            text = getString(R.string.report_step_count, index + 1, Step.values().size)
            setTextColor(Ui.run { brand(R.color.ink_dim) })
        })
        content.addView(Ui.sectionTitle(this, getString(titleOf(step))).apply { tag = "report_step_title" })
        paragraph(getString(aboutOf(step)))
        status = Ui.bodyText(this, 15f).apply {
            tag = "report_step_status"
            layoutParams = spaced()
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(status)
        val first: Button
        when {
            step in results -> {
                first = button(R.string.report_next, "report_next", primary = true) { next() }
                content.addView(first)
            }
            step == Step.ADVERTISING || step == Step.CAST -> {
                first = button(R.string.report_skip, "report_skip") { answer(Outcome.SKIPPED) }
                content.addView(first)
            }
            else -> {
                val action = button(actionOf(step), "report_step_action", primary = true) { act() }
                content.addView(action)
                content.addView(Ui.bodyText(this, 17f).apply { text = getString(askOf(step)); layoutParams = spaced() })
                val yes = button(R.string.report_yes, "report_yes") { answer(Outcome.OK) }
                val no = button(R.string.report_no, "report_no") { answer(Outcome.PROBLEM) }
                val skip = button(R.string.report_skip, "report_skip") { answer(Outcome.SKIPPED) }
                content.addView(Ui.actions(this, yes, no, skip))
                first = if (tried) yes else action
            }
        }
        showStatus()
        return first
    }

    /** What the step is doing or found, or nothing. */
    private fun showStatus() {
        val line = status ?: return
        val sounding = test?.busy == true
        val result = results[step]
        val text = when {
            step == Step.CAST && searching -> getString(R.string.report_cast_looking)
            sounding && step == Step.SPEAKER -> getString(R.string.report_speaking)
            sounding && step == Step.MICROPHONE -> getString(R.string.report_recording)
            sounding && step == Step.ALARM -> getString(R.string.report_ringing)
            said != 0 -> getString(said)
            step == Step.ADVERTISING && result != null -> getString(
                when (result.outcome) {
                    Outcome.OK -> R.string.report_advertising_ok
                    Outcome.PROBLEM -> R.string.report_advertising_problem
                    Outcome.ABSENT -> R.string.report_absent
                    Outcome.SKIPPED -> R.string.report_advertising_skipped
                }
            )
            step == Step.CAST && result != null ->
                result.note.removePrefix("found ").toIntOrNull()?.let { resources.getQuantityString(R.plurals.report_cast_found, it, it) }
                    ?: getString(R.string.report_cast_problem)
            step == Step.SPEAKER && with.isNotEmpty() -> getString(
                when (with) {
                    "speech" -> R.string.report_spoke_speech
                    "tone" -> R.string.report_spoke_tone
                    else -> R.string.report_spoke_none
                }
            )
            else -> null
        }
        line.text = text
        line.visibility = if (text == null) View.GONE else View.VISIBLE
        // An open microphone is never quiet about it.
        line.setTextColor(Ui.run { brand(if (sounding && step == Step.MICROPHONE) R.color.bad else R.color.ink) })
    }

    /** Continue comes before the report: a remote starts at the top of the page and scrolls down through the text. */
    private fun preview(): View {
        heading(getString(R.string.report_preview_title))
        paragraph(getString(R.string.report_preview_about))
        val lines = health
        if (lines != null && plain == null) {
            val facts = facts()
            val steps = steps()
            plain = DeviceReport.plainText(facts, steps, lines, finished = !unfinished)
            link = DeviceReport.issueUrl(facts, steps, lines, finished = !unfinished)
        }
        val go = button(R.string.report_continue, "report_continue", primary = true) { page = Page.SEND; render() }
        go.isEnabled = plain != null
        content.addView(go)
        val shown = plain
        if (shown == null) {
            content.addView(Ui.bodyText(this, 15f).apply { tag = "report_checking"; text = getString(R.string.report_checking); layoutParams = spaced() })
        } else {
            content.addView(Ui.card(this).apply {
                layoutParams = spaced(14)
                addView(Ui.monoBlock(this@ReportActivity).apply { tag = "report_preview"; text = shown })
            })
        }
        return go
    }

    private fun send(): View {
        val plain = plain
        val link = link
        if (plain == null || link == null) { page = Page.PREVIEW; return preview() }
        val tv = Hardware.isTv(this)
        val browser = !tv && canBrowse(this)
        heading(getString(R.string.report_send_title))
        if (browser) paragraph(getString(R.string.report_send_about))

        val share = button(R.string.report_share, "report_share") {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, plain)
            startActivity(Intent.createChooser(send, getString(R.string.report_share_title)))
        }
        val first: View
        if (browser) {
            val open = button(R.string.report_open_github, "report_open_github", primary = true) {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link))) }
                catch (_: ActivityNotFoundException) { qrShown = true; render() }
            }
            val show = button(if (qrShown) R.string.report_hide_qr else R.string.report_show_qr, "report_show_qr") {
                qrShown = !qrShown
                render()
            }
            content.addView(open)
            content.addView(Ui.actions(this, show, share))
            // Drawn only when asked for.
            if (qrShown) content.addView(qrArea(tv, if (textQr) plain else link).first)
            first = if (qrShown) show else open
        } else {
            // A TV, or a phone with nothing to open the link in: the QR codes are the way.
            val (qr, toggle) = qrArea(tv, if (textQr) plain else link)
            content.addView(qr)
            if (!tv) content.addView(share)
            first = toggle
        }

        content.addView(Ui.bodyText(this, 14f).apply {
            text = getString(if (tv) R.string.report_no_account_tv else R.string.report_no_account)
            setTextColor(Ui.run { brand(R.color.ink_dim) })
            layoutParams = spaced(18)
        })
        content.addView(Ui.bodyText(this, 14f).apply {
            setTextColor(Ui.run { brand(R.color.ink_dim) })
            setLinkTextColor(Ui.run { brand(R.color.accent) })
            if (browser) autoLinkMask = Linkify.WEB_URLS   // a link opens nothing where nothing opens links
            text = getString(R.string.report_devices, DEVICES)
            layoutParams = spaced()
        })
        return first
    }

    /**
     * The QR code of [payload], drawn one pixel for one so that every module keeps its sharp edge: no scaling, no
     * smoothing. On a TV it is about 70% of the screen's height, with its text beside it.
     */
    private fun qrArea(tv: Boolean, payload: String): Pair<LinearLayout, Button> {
        val metrics = resources.displayMetrics
        val shorter = minOf(metrics.widthPixels, metrics.heightPixels)
        val column = minOf(px(resources.configuration.screenWidthDp) - px(40), px(680))
        val bitmap = Qr.bitmap(payload, if (tv) shorter * 7 / 10 else minOf(column, shorter * 9 / 10))
        bitmap.density = Bitmap.DENSITY_NONE
        val image = ImageView(this).apply {
            tag = "report_qr"
            contentDescription = getString(if (textQr) R.string.report_qr_text_description else R.string.report_qr_link_description)
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(BitmapDrawable(resources, bitmap).apply { isFilterBitmap = false })
            layoutParams = LinearLayout.LayoutParams(bitmap.width, bitmap.height).apply {
                gravity = if (tv) Gravity.CENTER_VERTICAL else Gravity.CENTER_HORIZONTAL
            }
        }
        val toggle = button(if (textQr) R.string.report_qr_as_link else R.string.report_qr_as_text, "report_qr_text") {
            textQr = !textQr
            render()
        }
        val beside = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(Ui.bodyText(this@ReportActivity, 16f).apply { text = getString(if (textQr) R.string.report_scan_text else R.string.report_scan_link) })
            addView(toggle)
        }
        val area = LinearLayout(this).apply {
            orientation = if (tv) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            layoutParams = spaced(16)
            addView(image)
            addView(beside, if (tv) LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = px(24)
                gravity = Gravity.CENTER_VERTICAL
            } else LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(12)
            })
        }
        return area to toggle
    }

    private fun heading(text: String) = content.addView(Ui.twoToneTitle(this, text, "", 26f))

    private fun paragraph(text: String) = content.addView(Ui.bodyText(this, 16f).apply { this.text = text; layoutParams = spaced() })

    private fun spaced(top: Int = 10) = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = px(top) }

    private fun px(dp: Int) = Ui.run { this@ReportActivity.dp(dp) }

    private fun button(label: Int, tag: String, primary: Boolean = false, press: () -> Unit): Button =
        (if (primary) Ui.primaryButton(this, getString(label)) else Ui.secondaryButton(this, getString(label))).apply {
            this.tag = tag
            setOnClickListener { press() }
        }

    private fun titleOf(step: Step) = when (step) {
        Step.ADVERTISING -> R.string.report_step_advertising
        Step.CAST -> R.string.report_step_cast
        Step.SPEAKER -> R.string.report_step_speaker
        Step.MICROPHONE -> R.string.report_step_microphone
        Step.CAMERA -> R.string.report_step_camera
        Step.CARD -> R.string.report_step_card
        Step.ALARM -> R.string.report_step_alarm
    }

    private fun aboutOf(step: Step) = when (step) {
        Step.ADVERTISING -> R.string.report_about_advertising
        Step.CAST -> R.string.report_about_cast
        Step.SPEAKER -> R.string.report_about_speaker
        Step.MICROPHONE -> R.string.report_about_microphone
        Step.CAMERA -> R.string.report_about_camera
        Step.CARD -> R.string.report_about_card
        Step.ALARM -> R.string.report_about_alarm
    }

    /** Steps the person answers. */
    private fun actionOf(step: Step) = when (step) {
        Step.SPEAKER -> R.string.report_action_speaker
        Step.MICROPHONE -> R.string.report_action_microphone
        Step.CAMERA -> R.string.report_action_camera
        Step.CARD -> R.string.report_action_card
        else -> R.string.report_action_alarm
    }

    private fun askOf(step: Step) = when (step) {
        Step.SPEAKER -> R.string.report_ask_speaker
        Step.MICROPHONE -> R.string.report_ask_microphone
        Step.CAMERA -> R.string.report_ask_camera
        Step.CARD -> R.string.report_ask_card
        else -> R.string.report_ask_alarm
    }

    // Rotation, a language change, or the system taking the screen away for a while: the answers stay.

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("page", page.name)
        outState.putInt("index", index)
        val answered = results.values.toList()
        outState.putStringArray("steps", answered.map { it.step.name }.toTypedArray())
        outState.putStringArray("outcomes", answered.map { it.outcome.name }.toTypedArray())
        outState.putStringArray("notes", answered.map { it.note }.toTypedArray())
        outState.putInt("said", said)
        outState.putString("with", with)
        outState.putBoolean("tried", tried)
        health?.let { lines ->
            outState.putStringArray("health_status", lines.map { it.status }.toTypedArray())
            outState.putStringArray("health_name", lines.map { it.name }.toTypedArray())
        }
        paired?.let { outState.putBoolean("paired", it) }
        outState.putBoolean("unfinished", unfinished)
        outState.putLong("check_since", checkSince)
        outState.putString("plain", plain)
        outState.putString("link", link)
        outState.putBoolean("qr_shown", qrShown)
        outState.putBoolean("text_qr", textQr)
    }

    private fun restore(state: Bundle) {
        page = Page.valueOf(state.getString("page") ?: Page.INTRO.name)
        index = state.getInt("index")
        val steps = state.getStringArray("steps").orEmpty()
        val outcomes = state.getStringArray("outcomes").orEmpty()
        val notes = state.getStringArray("notes").orEmpty()
        for (i in steps.indices) {
            val each = Step.valueOf(steps[i])
            results[each] = StepResult(each, Outcome.valueOf(outcomes[i]), notes[i])
        }
        said = state.getInt("said")
        with = state.getString("with").orEmpty()
        tried = state.getBoolean("tried")
        val statuses = state.getStringArray("health_status")
        val names = state.getStringArray("health_name")
        if (statuses != null && names != null) health = statuses.indices.map { HealthLine(statuses[it], names[it]) }
        if (state.containsKey("paired")) paired = state.getBoolean("paired")
        unfinished = state.getBoolean("unfinished")
        checkSince = state.getLong("check_since")
        plain = state.getString("plain")
        link = state.getString("link")
        qrShown = state.getBoolean("qr_shown")
        textQr = state.getBoolean("text_qr")
    }
}
