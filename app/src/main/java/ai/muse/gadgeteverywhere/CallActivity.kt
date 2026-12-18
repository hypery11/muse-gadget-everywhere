package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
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
    /** In Call's place when there is no microphone. */
    private lateinit var needsMic: TextView
    /** [Hardware.micAvailable], read when the screen starts and whenever an audio device comes or goes. */
    private var mic = true
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var asking = false
    private var permissionNote = false
    /** The first-call notice while it is showing; the activity keeps it so a recreate does not leak it. */
    internal var noticeDialog: AlertDialog? = null; private set

    /** The flag as this screen's window has it: a recreated screen has a new window, which starts without it. */
    private var keepingOn = false
    /** How many times this screen has written the keep-screen-on window flag (a test counts the real changes). */
    internal var keepOnWrites = 0; private set

    private val observer: () -> Unit = { refresh() }
    /** While the screen is started: a headset plugged in or out swaps Call and the needs-a-microphone line. */
    internal val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = micMaybeChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = micMaybeChanged()
    }
    private fun micMaybeChanged() { mic = Hardware.micAvailable(this); refresh() }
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
        needsMic = Ui.bodyText(this, 15f).apply {
            tag = "call_needs_mic"
            text = getString(R.string.chat_call_needs_mic)
            setTextColor(getColor(R.color.ink_dim))
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        content.addView(needsMic)
        dial.id = View.generateViewId(); hangUp.id = View.generateViewId(); transcriptScroll.id = View.generateViewId()
        // Natural D-pad directions: the buttons sit side by side under the transcript.
        dial.nextFocusUpId = transcriptScroll.id; hangUp.nextFocusUpId = transcriptScroll.id
        setContentView(scroll)
        mic = Hardware.micAvailable(this)
        refresh()
        val first = if (inCall()) hangUp else dial
        if (android.os.Build.VERSION.SDK_INT >= 26) first.isFocusedByDefault = true
        first.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        started = true
        CallSession.observe(observer)
        // A headset unplugged while the screen was away is seen here.
        (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.registerAudioDeviceCallback(deviceCallback, handler)
        mic = Hardware.micAvailable(this)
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
        (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.unregisterAudioDeviceCallback(deviceCallback)
        super.onStop()
    }

    override fun onDestroy() {
        noticeDialog?.dismiss(); noticeDialog = null
        super.onDestroy()
    }

    private fun inCall() = CallSession.state.let { it == "connecting" || it == "listening" || it == "thinking" || it == "speaking" }

    internal fun refresh() {
        val state = CallSession.state
        val active = state == "connecting" || state == "listening" || state == "thinking" || state == "speaking"
        // A start refused for want of a microphone never began a call: the line in Call's place says why.
        val refused = state == "ended" && CallSession.endReason == "no_mic"
        status.text = getString(when (if (refused) "idle" else state) {
            "connecting" -> R.string.call_state_connecting
            "listening" -> R.string.call_state_listening
            "thinking" -> R.string.call_state_thinking
            "speaking" -> R.string.call_state_speaking
            "ended" -> R.string.call_state_ended
            else -> R.string.call_state_idle
        })
        val end = if (state == "ended" && !refused) CallSession.endMessage else null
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
        // A live call keeps the screen on: a TV, or a phone whose notification can't be seen, hangs up when it goes.
        if (active != keepingOn) {
            keepingOn = active
            keepOnWrites++
            if (active) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        // Without a microphone the line takes Call's place. Call also waits for the last call's engine to wind down.
        val wasDialable = dial.isEnabled && dial.visibility == View.VISIBLE
        dial.visibility = if (mic) View.VISIBLE else View.GONE
        needsMic.visibility = if (mic) View.GONE else View.VISIBLE
        val canDial = mic && !active && !asking && !CallSession.isActive()
        dial.isEnabled = canDial
        hangUp.isEnabled = active
        if (active) permissionNote = false
        val focused = currentFocus
        if (active) {
            if (focused == null || !focused.isEnabled) hangUp.requestFocus()
        } else if (canDial && (focused == null || !focused.isEnabled || (!wasDialable && focused !is Button))) {
            // Back from a wind-down or a missing microphone: on a TV, focus returns to Call rather than staying where it fell.
            dial.requestFocus()
        }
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
        if (!Hardware.micAvailable(this)) { micMaybeChanged(); return }   // no microphone to ask permission for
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
            // Refused when the microphone went away while the dialog was up: the screen shows the line instead of Call.
            if (!CallSession.start(applicationContext)) mic = Hardware.micAvailable(this)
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
