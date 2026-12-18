package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp
import java.lang.ref.WeakReference

/**
 * The call screen. The call itself lives in [CallSession]; this only shows it and sends taps.
 *
 * On a TV a wake opens it by itself ([showForWake]), maybe by mistake and with nobody near. Such a screen closes itself a
 * moment after its call, so that it does not cover what was on, unless the user presses a key on it after the end. A press
 * during the call does not count: who hangs up wants back what was on.
 */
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
    private val byWake get() = intent.getBooleanExtra(BY_WAKE, false)
    /** The user pressed something here after a call, so the screen is theirs to close. */
    private var kept = false
    /** When this screen first came up (elapsedRealtime), also after it was recreated. */
    private var shownAt = 0L
    private val close = Runnable { if (CallSession.state == "ended") finish() }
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
        kept = state?.getBoolean(KEPT) ?: false
        shownAt = state?.getLong(SHOWN_AT) ?: SystemClock.elapsedRealtime()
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
        showing = WeakReference(this)
        CallSession.observe(observer)
        // A headset unplugged while the screen was away is seen here.
        (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.registerAudioDeviceCallback(deviceCallback, handler)
        mic = Hardware.micAvailable(this)
        refresh()
        handler.post(ticker)
    }

    /** A screen that was only covered gets no start, and a wake that asked for another one meanwhile has cleared [showing]. */
    override fun onResume() {
        super.onResume()
        showing = WeakReference(this)
    }

    override fun onStop() {
        // A TV shows no notification, and a phone whose notification is hidden or whose microphone service type was
        // refused has nothing to show either, so the call must not outlive its screen. A rotation is not leaving, and neither
        // is a screen that stops late, when a newer one shows the call.
        val current = showing.get() === this
        if (current) showing.clear()
        if (!isChangingConfigurations) {
            if (current && (Hardware.isTv(this) || !GadgetService.notificationsVisible(this) || GadgetService.micRefused)) CallSession.hangUp("left_screen")
            if (byWake) finish()   // it was for that call only: nothing of it stays behind
        }
        started = false
        handler.removeCallbacks(ticker); handler.removeCallbacks(close)
        CallSession.unobserve(observer)
        (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.unregisterAudioDeviceCallback(deviceCallback)
        super.onStop()
    }

    override fun onDestroy() {
        noticeDialog?.dismiss(); noticeDialog = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putBoolean(KEPT, kept); out.putLong(SHOWN_AT, shownAt)
        super.onSaveInstanceState(out)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) pressed()
        return super.dispatchKeyEvent(event)
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) pressed()
        return super.dispatchTouchEvent(event)
    }
    private fun pressed() {
        if (CallSession.state != "ended") return
        kept = true
        handler.removeCallbacks(close)
    }

    /** The time counts from the call's end, or from when the screen came up if the call had ended before; a recreated screen goes on with it. */
    private fun closeAfterTheCall() {
        handler.removeCallbacks(close)
        if (!byWake || kept || CallSession.state != "ended") return
        val end = maxOf(CallSession.endedAt, shownAt) + if (CallSession.endReason == "error") errorCloseMs else closeMs
        handler.postDelayed(close, maxOf(0, end - SystemClock.elapsedRealtime()))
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
        closeAfterTheCall()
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
        private const val BY_WAKE = "by_wake"
        private const val KEPT = "kept"
        private const val SHOWN_AT = "shown_at"

        /** How long a screen that a wake opened stays after its call, and when it shows an error. */
        @Volatile internal var closeMs = 3000L
        @Volatile internal var errorCloseMs = 6000L

        /** Opens the screen for a wake; a device test replaces it, as if the system did not show it. */
        @Volatile internal var openScreen: (Context, Intent) -> Unit = { app, intent -> app.startActivity(intent) }

        /** The screen that came up, or back to the front, last and has not stopped: the call is its to show. Main thread only. */
        private var showing = WeakReference<CallActivity>(null)
        internal fun isShowing(): Boolean = showing.get() != null

        /**
         * A TV's wake call: a call screen in front already shows it, otherwise one opens over whatever is on, which the overlay
         * permission allows from the background. It gets a task of its own, so that closing it brings back what was there and
         * not this app. An older call screen on its way out does not carry the new call. Main thread.
         */
        internal fun showForWake(app: Context) {
            if ((GadgetApplication.visibleActivity.get() as? CallActivity)?.isFinishing == false) return
            showing.clear()
            openScreen(app, Intent(app, CallActivity::class.java).putExtra(BY_WAKE, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
        }

        /** Asks for the microphone; device tests replace it so no system dialog appears. */
        @Volatile var requestMic: (Activity) -> Unit =
            { it.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC) }
    }
}
