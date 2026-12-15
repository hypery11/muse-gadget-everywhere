package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp

/** The call screen. The call itself lives in [CallSession]; this only shows it and sends taps. */
class CallActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var message: TextView
    private lateinit var transcriptView: TextView
    private lateinit var transcriptScroll: ScrollView
    private lateinit var level: ProgressBar
    private lateinit var dial: Button
    private lateinit var hangUp: Button
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var asking = false
    private var permissionNote = false
    /** The first-call notice while it is showing; the activity keeps it so a recreate does not leak it. */
    internal var noticeDialog: AlertDialog? = null; private set

    private val observer: () -> Unit = { refresh() }
    private val ticker = object : Runnable {
        override fun run() {
            if (!started) return
            level.progress = (CallSession.level() * 100).toInt().coerceIn(0, 100)
            handler.postDelayed(this, 100)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val (scroll, content) = Ui.screenFrame(this)
        content.addView(Ui.twoToneTitle(this, getString(R.string.call_title_a), getString(R.string.call_title_b), 28f).apply { Ui.run { accessibilityHeadingCompat() } })
        status = Ui.bodyText(this, 22f).apply {
            tag = "call_status"
            setPadding(0, dp(16), 0, dp(4))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(status)
        message = Ui.bodyText(this, 15f).apply {
            tag = "call_message"
            setTextColor(getColor(R.color.ink_dim))
            setPadding(0, 0, 0, dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(message)
        level = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            tag = "call_level"
            max = 100
            contentDescription = getString(R.string.call_mic_level)
            layoutParams = android.widget.LinearLayout.LayoutParams(-1, dp(12)).apply { topMargin = dp(8); bottomMargin = dp(12) }
        }
        content.addView(level)
        transcriptView = Ui.bodyText(this, 16f).apply { tag = "call_transcript"; setPadding(dp(12), dp(10), dp(12), dp(10)) }
        transcriptScroll = ScrollView(this).apply {
            isFocusable = true
            contentDescription = getString(R.string.call_transcript_label)
            setBackgroundResource(R.drawable.card)
            addView(transcriptView)
            layoutParams = android.widget.LinearLayout.LayoutParams(-1, dp(220))
        }
        content.addView(transcriptScroll)
        dial = Ui.primaryButton(this, getString(R.string.call_dial)).apply { tag = "call_dial"; setOnClickListener { onDial() } }
        hangUp = Ui.secondaryButton(this, getString(R.string.call_hang_up)).apply { tag = "call_hangup"; setOnClickListener { CallSession.hangUp() } }
        content.addView(Ui.actions(this, dial, hangUp))
        dial.id = View.generateViewId(); hangUp.id = View.generateViewId(); transcriptScroll.id = View.generateViewId()
        // Natural D-pad directions: the buttons sit side by side under the transcript.
        dial.nextFocusUpId = transcriptScroll.id; hangUp.nextFocusUpId = transcriptScroll.id
        setContentView(scroll)
        refresh()
        val first = if (inCall()) hangUp else dial
        if (android.os.Build.VERSION.SDK_INT >= 26) first.isFocusedByDefault = true
        first.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        started = true
        CallSession.observe(observer)
        refresh()
        handler.post(ticker)
    }

    override fun onStop() {
        // A TV shows no notification, and a phone whose notification is hidden or whose microphone service type was
        // refused has nothing to show either, so the call must not outlive its screen. A rotation is not leaving.
        if (!isChangingConfigurations && (Hardware.isTv(this) || !GadgetService.notificationsVisible(this) || GadgetService.micRefused)) {
            CallSession.hangUp("left_screen")
        }
        started = false
        handler.removeCallbacks(ticker)
        CallSession.unobserve(observer)
        super.onStop()
    }

    override fun onDestroy() {
        noticeDialog?.dismiss(); noticeDialog = null
        super.onDestroy()
    }

    private fun inCall() = CallSession.state.let { it == "connecting" || it == "listening" || it == "thinking" || it == "speaking" }

    private fun refresh() {
        val state = CallSession.state
        val active = state == "connecting" || state == "listening" || state == "thinking" || state == "speaking"
        status.text = getString(when (state) {
            "connecting" -> R.string.call_state_connecting
            "listening" -> R.string.call_state_listening
            "thinking" -> R.string.call_state_thinking
            "speaking" -> R.string.call_state_speaking
            "ended" -> R.string.call_state_ended
            else -> R.string.call_state_idle
        })
        val end = if (state == "ended") CallSession.endMessage else null
        val text = when {
            permissionNote && !active -> getString(R.string.call_needs_permission)
            end != null && end != getString(R.string.call_state_ended) -> end
            else -> ""
        }
        message.text = text
        message.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        val shown = CallSession.transcript
        val label = shown.ifEmpty { getString(R.string.call_transcript_empty) }
        if (transcriptView.text.toString() != label) {
            transcriptView.text = label
            // scrollTo, not fullScroll: fullScroll also moves keyboard focus into the transcript.
            transcriptScroll.post { transcriptScroll.scrollTo(0, transcriptView.height) }
        }
        transcriptView.setTextColor(getColor(if (shown.isEmpty()) R.color.ink_dim else R.color.ink))
        dial.isEnabled = !active && !asking
        hangUp.isEnabled = active
        if (active) permissionNote = false
        val focused = currentFocus
        if (focused != null && !focused.isEnabled) (if (active) hangUp else dial).requestFocus()
    }

    private fun onDial() {
        if (CallSession.isActive() || asking || noticeDialog != null) return
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(NOTICE_KEY, false)) {
            noticeDialog = AlertDialog.Builder(this)
                .setMessage(R.string.call_notice)
                .setPositiveButton(R.string.call_notice_ok) { _, _ ->
                    prefs.edit().putBoolean(NOTICE_KEY, true).apply()
                    noticeDialog = null
                    dialNow()
                }
                .setNegativeButton(R.string.call_notice_cancel) { _, _ -> noticeDialog = null }
                .setOnCancelListener { noticeDialog = null }
                .show()
            return
        }
        dialNow()
    }

    private fun dialNow() {
        if (CallSession.permissionCheck(applicationContext)) {
            permissionNote = false
            CallSession.start(applicationContext)
            refresh()
        } else {
            asking = true
            refresh()
            requestMic(this)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_MIC) return
        asking = false
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            permissionNote = false
            CallSession.start(applicationContext)
        } else permissionNote = true
        refresh()
    }

    companion object {
        const val REQUEST_MIC = 61
        const val PREFS = "call"
        const val NOTICE_KEY = "call_notice_shown"

        /** Asks for the microphone; device tests replace it so no system dialog appears. */
        @Volatile var requestMic: (Activity) -> Unit =
            { it.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC) }
    }
}
