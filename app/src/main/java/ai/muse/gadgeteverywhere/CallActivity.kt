package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * The call screen. The call itself lives in [CallSession]; this only shows it and sends taps.
 *
 * On a TV a wake opens it by itself ([showForWake]), maybe by mistake and with nobody near. Such a screen closes itself a
 * moment after its call, so that it does not cover what was on, unless the user presses a key on it after the end. A press
 * during the call does not count: who hangs up wants back what was on.
 *
 * A video call takes the whole screen ([VideoPanel]). The picture belongs to the call; the screen lends it a surface while it
 * is the one that shows the call, and takes it back before the surface goes.
 *
 * On a TV, Muse's card comes up inside this screen while it shows a call ([CallCard]), so that the call goes on.
 */
class CallActivity : Activity(), MuseScreen {
    private lateinit var status: TextView
    private lateinit var message: TextView
    private lateinit var transcriptView: TextView
    private lateinit var transcriptScroll: ScrollView
    private lateinit var level: ProgressBar
    private lateinit var dial: Button
    /** Beside Call once it is known that the device can do it. */
    private lateinit var videoDial: Button
    private lateinit var hangUp: Button
    private lateinit var buttons: LinearLayout
    /** All of the screen except during a video call, and the column in it. */
    private lateinit var main: ScrollView
    private lateinit var column: LinearLayout
    private val video by lazy { VideoPanel(this) }
    /** Holds [main] or the video panel; only [card] comes over it. */
    private lateinit var callLayer: FrameLayout
    private lateinit var card: CallCard
    private var videoShown = false
    /** The transcript goes to its end, but is not there yet: new words came, or its height changes. */
    private var toEnd = false
    /** The video panel's surface while there is one, and the call picture that got it last. */
    private var surface: Surface? = null
    private var attached: CallVideo? = null
    /** In Call's place when there is no microphone. */
    private lateinit var needsMic: TextView
    /** Another way to talk to Muse, after it refused the call. */
    private lateinit var fallback: Button
    /** [Hardware.micAvailable], read when the screen starts and whenever an audio device comes or goes. */
    private var mic = true
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var asking = false
    private var permissionNote = false
    /** What the permission was asked for; its answer may reach a screen that was recreated meanwhile. */
    private var wantsVideo = false
    private val byWake get() = intent.getBooleanExtra(BY_WAKE, false)
    /** The user pressed something here after a call, so the screen is theirs to close. */
    private var kept = false
    /** The Back that is being pressed went down on a card. */
    private var backOnCard = false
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
    private fun micMaybeChanged() { readMic(); refresh() }
    /** Without a microphone there is no call of either kind, so nothing is loaded to find out about video. */
    private fun readMic() {
        mic = Hardware.micAvailable(this)
        if (mic) CallSession.videoStatus.load()
    }
    private val ticker = object : Runnable {
        override fun run() {
            if (!started) return
            (if (videoShown) video.level else level).progress = (CallSession.level() * 100).toInt().coerceIn(0, 100)
            handler.postDelayed(this, 100)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        kept = state?.getBoolean(KEPT) ?: false
        shownAt = state?.getLong(SHOWN_AT) ?: SystemClock.elapsedRealtime()
        wantsVideo = state?.getBoolean(WANTS_VIDEO) ?: false
        if (intent.getBooleanExtra(ANSWERED, false)) {
            if (android.os.Build.VERSION.SDK_INT >= 27) setShowWhenLocked(true)
            else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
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
        level = micLevel(this).apply { layoutParams = LinearLayout.LayoutParams(-1, dp(12)).apply { topMargin = dp(8); bottomMargin = dp(12) } }
        content.addView(level)
        transcriptView = Ui.bodyText(this, 16f).apply { tag = "call_transcript"; setPadding(dp(12), dp(10), dp(12), dp(10)) }
        transcriptScroll = ScrollView(this).apply {
            isFocusable = true
            contentDescription = getString(R.string.call_transcript_label)
            setBackgroundResource(R.drawable.card)
            addView(transcriptView)
            layoutParams = LinearLayout.LayoutParams(-1, dp(TRANSCRIPT_DP))
        }
        content.addView(transcriptScroll)
        dial = Ui.primaryButton(this, getString(R.string.call_dial)).apply { tag = "call_dial"; setOnClickListener { onDial(false) } }
        videoDial = Ui.primaryButton(this, getString(R.string.call_dial_video)).apply {
            tag = "call_video"
            visibility = View.GONE
            setOnClickListener { onDial(true) }
        }
        hangUp = hangUpButton(this)
        buttons = Ui.actions(this, dial, videoDial, hangUp)
        Ui.arrange(buttons, listOf(dial, hangUp))
        content.addView(buttons)
        needsMic = Ui.bodyText(this, 15f).apply {
            tag = "call_needs_mic"
            text = getString(R.string.chat_call_needs_mic)
            setTextColor(getColor(R.color.ink_dim))
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        content.addView(needsMic)
        val speech = Hardware.recognizerAvailable(this)
        fallback = Ui.secondaryButton(this, getString(if (speech) R.string.call_fallback_talk else R.string.call_fallback_note)).apply {
            tag = "call_fallback"
            visibility = View.GONE
            setOnClickListener {
                startActivity(if (speech) Intent(context, VoiceActivity::class.java)
                              else Intent(context, ControlActivity::class.java).putExtra("page", 5))
            }
        }
        content.addView(fallback)
        dial.id = View.generateViewId(); hangUp.id = View.generateViewId(); transcriptScroll.id = View.generateViewId()
        // Natural D-pad directions: the buttons sit side by side under the transcript.
        dial.nextFocusUpId = transcriptScroll.id; hangUp.nextFocusUpId = transcriptScroll.id
        main = scroll; column = content
        // Centred at every layout, because the buttons can change after the first one.
        main.isFillViewport = true
        (column.parent as LinearLayout).gravity = Gravity.CENTER
        window.decorView.viewTreeObserver.addOnPreDrawListener { fitTranscript() && card.isPlaced }
        callLayer = FrameLayout(this).apply { addView(main) }
        val root = FrameLayout(this).apply { addView(callLayer) }
        card = CallCard(this, root, callLayer)
        setContentView(root)
        mic = Hardware.micAvailable(this)
        refresh()
        val first = firstButton()
        if (android.os.Build.VERSION.SDK_INT >= 26) first.isFocusedByDefault = true
        first.requestFocus()
        state?.getString(CARD)?.let { showCard(JSONObject(it)) }
    }

    private fun firstButton() = if (videoShown) video.hangUp else if (inCall()) hangUp else dial

    override fun onStart() {
        super.onStart()
        started = true
        showing = WeakReference(this)
        CallSession.observe(observer)
        // A headset unplugged while the screen was away is seen here.
        (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.registerAudioDeviceCallback(deviceCallback, handler)
        readMic()
        refresh()
        handler.post(ticker)
    }

    /** A screen that was only covered gets no start, and a wake that asked for another one meanwhile has cleared [showing]. */
    override fun onResume() {
        super.onResume()
        showing = WeakReference(this)
        lendSurface()   // the screen that covered it may have had the picture
    }

    override fun onStop() {
        // A TV shows no notification, and a phone whose notification is hidden or whose microphone service type was
        // refused has nothing to show either, so the call must not outlive its screen. A rotation is not leaving, and neither
        // is a screen that stops late, when a newer one shows the call.
        val current = showing.get() === this
        if (current) showing.clear()
        if (!isChangingConfigurations) {
            if (current && (Hardware.isTv(this) || !GadgetService.notificationsVisible(this) || GadgetService.micRefused)) CallSession.hangUp("left_screen")
            closeMuseScreen()   // who comes back does not want the old card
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
        card.close()   // still there when the screen is rebuilt; the new one shows it again
        super.onDestroy()
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putBoolean(KEPT, kept); out.putLong(SHOWN_AT, shownAt); out.putBoolean(WANTS_VIDEO, wantsVideo)
        // Only for a rebuild: up to Android 8 this comes before onStop closes the card of a screen that is left.
        if (isChangingConfigurations) card.request?.let { out.putString(CARD, it.toString()) }
        super.onSaveInstanceState(out)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) pressed()
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            // The card may be gone by the time the key is let go; the release still belongs to the press that closed it.
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) backOnCard = card.isUp
            if (event.action == KeyEvent.ACTION_UP) {
                try { return super.dispatchKeyEvent(event) } finally { backOnCard = false }
            }
        }
        return super.dispatchKeyEvent(event)
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) pressed()
        return super.dispatchTouchEvent(event)
    }
    /** A key on the card is meant for the card. */
    private fun pressed() {
        if (CallSession.state != "ended" || card.isUp) return
        kept = true
        handler.removeCallbacks(close)
    }

    private fun showCard(request: JSONObject) { card.show(request); refresh() }

    /** Muse's card goes, and nothing else. */
    override fun closeMuseScreen() {
        if (!card.isUp) return
        card.close()
        firstButton().requestFocus()
        refresh()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (card.isUp || backOnCard) closeMuseScreen() else super.onBackPressed()
    }

    /**
     * The time counts from the call's end, or from when the screen came up if the call had ended before; a recreated screen goes on
     * with it. A card holds it up, and once that is closed the time that has passed counts.
     */
    private fun closeAfterTheCall() {
        handler.removeCallbacks(close)
        if (!byWake || kept || card.isUp || CallSession.state != "ended") return
        val end = maxOf(CallSession.endedAt, shownAt) + when (CallSession.endReason) { "refused" -> refusedCloseMs; "error" -> errorCloseMs; else -> closeMs }
        handler.postDelayed(close, maxOf(0, end - SystemClock.elapsedRealtime()))
    }

    private fun inCall() = CallSession.state.let { it == "connecting" || it == "listening" || it == "thinking" || it == "speaking" }

    internal fun refresh() {
        val state = CallSession.state
        val active = state == "connecting" || state == "listening" || state == "thinking" || state == "speaking"
        // A start refused for want of a microphone never began a call: the line in Call's place says why.
        val refused = state == "ended" && CallSession.endReason == "no_mic"
        val statusText = getString(when (if (refused) "idle" else state) {
            "connecting" -> R.string.call_state_connecting
            "listening" -> if (CallSession.isVideo) R.string.call_state_video else R.string.call_state_listening
            "thinking" -> R.string.call_state_thinking
            "speaking" -> R.string.call_state_speaking
            "ended" -> R.string.call_state_ended
            else -> R.string.call_state_idle
        })
        showVideo(active && CallSession.isVideo, statusText)
        status.text = statusText   // after that: a screen reader hears it only when its view is in the window
        val end = if (state == "ended" && !refused) CallSession.endMessage else null
        val text = when {
            permissionNote && !active -> getString(R.string.call_needs_permission)
            end != null && end != getString(R.string.call_state_ended) -> end
            else -> ""
        }
        message.text = text
        message.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        fallback.visibility = if (state == "ended" && CallSession.endReason == "refused") View.VISIBLE else View.GONE
        val shown = CallSession.transcript
        val label = shown.ifEmpty { getString(R.string.call_transcript_empty) }
        if (transcriptView.text.toString() != label) {
            transcriptView.text = label
            toEnd = true
            // scrollTo, not fullScroll: fullScroll also moves keyboard focus into the transcript.
            transcriptScroll.post { transcriptScroll.scrollTo(0, transcriptView.height) }
        }
        transcriptView.setTextColor(getColor(if (shown.isEmpty()) R.color.ink_dim else R.color.ink))
        card.showSign()
        // A live call keeps the screen on: a TV, or a phone whose notification can't be seen, hangs up when it goes. So does a card.
        val keepOn = active || card.isUp
        if (keepOn != keepingOn) {
            keepingOn = keepOn
            keepOnWrites++
            if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        // Without a microphone the line takes Call's place. Call also waits for the last call's engine to wind down.
        val wasDialable = dial.isEnabled && dial.visibility == View.VISIBLE
        dial.visibility = if (mic) View.VISIBLE else View.GONE
        val videoVisibility = if (mic && CallSession.videoStatus.ok) View.VISIBLE else View.GONE
        if (videoDial.visibility != videoVisibility) {
            videoDial.visibility = videoVisibility
            Ui.arrange(buttons, listOf(dial, videoDial, hangUp).filter { it !== videoDial || videoVisibility == View.VISIBLE })
            // Side by side all have the transcript above them, stacked it is Call.
            videoDial.nextFocusUpId = if (buttons.orientation == LinearLayout.HORIZONTAL) transcriptScroll.id else View.NO_ID
        }
        needsMic.visibility = if (mic) View.GONE else View.VISIBLE
        val canDial = mic && !active && !asking && !CallSession.isActive()
        dial.isEnabled = canDial; videoDial.isEnabled = canDial
        hangUp.isEnabled = active
        // Straight down is the button in the middle, and that can be Video call.
        transcriptScroll.nextFocusDownId = if (active) hangUp.id else dial.id
        if (active) permissionNote = false
        // While a card is up nothing here can take the focus, so it stays on the card.
        val focused = currentFocus
        if (active) {
            if (focused == null || !focused.isEnabled) (if (videoShown) video.hangUp else hangUp).requestFocus()
        } else if (canDial && (focused == null || !focused.isEnabled || (!wasDialable && focused !is Button))) {
            // Back from a wind-down or a missing microphone: on a TV, focus returns to Call rather than staying where it fell.
            dial.requestFocus()
        }
        closeAfterTheCall()
    }

    /**
     * Keeps the buttons in view: where not everything fits, the transcript gives up height, down to about two lines. Asked
     * before each draw, because buttons, messages, text size and system bars all matter. False when it has to be laid out again.
     */
    private fun fitTranscript(): Boolean {
        if (videoShown) return true
        val around = column.parent as View
        val rest = column.height - transcriptScroll.height + around.paddingTop + around.paddingBottom
        val height = (main.height - rest).coerceIn(dp(TRANSCRIPT_MIN_DP), dp(TRANSCRIPT_DP))
        if (height == transcriptScroll.layoutParams.height) { toEnd = false; return true }
        // Decided before it changes: who is at the end stays there, and who has scrolled up to read keeps the place.
        toEnd = toEnd || !transcriptScroll.canScrollVertically(1)
        transcriptScroll.layoutParams.height = height
        transcriptScroll.requestLayout()
        if (toEnd) transcriptScroll.post { transcriptScroll.scrollTo(0, transcriptView.height) }
        return false
    }

    /** Puts the video panel on the screen or takes it off, and brings it up to date. */
    private fun showVideo(show: Boolean, statusText: String) {
        if (show != videoShown) {
            videoShown = show
            callLayer.removeAllViews()
            callLayer.addView(if (show) video.root else main)
            callLayer.requestApplyInsets()   // a view that comes later does not get them by itself
        }
        if (!show) return
        if (video.status.text.toString() != statusText) video.status.text = statusText
        val picture = CallSession.picture
        picture?.videoSize?.let { (width, height) -> video.picture.setPictureSize(width, height) }
        val stopped = picture?.stopped == true
        video.picture.visibility = if (stopped) View.GONE else View.VISIBLE
        video.stopped.visibility = if (stopped) View.VISIBLE else View.GONE
        lendSurface()
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) { surface = holder.surface; lendSurface() }
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            surface = null
            attached?.detach(holder.surface)   // returns once the decoder has let go; nothing happens if another screen's took over
            attached = null
        }
    }

    /** The surface and the call's picture come in any order, so this is called whenever one of them may be new. Doing it twice is harmless. */
    private fun lendSurface() {
        if (showing.get() !== this) return
        val to = CallSession.picture ?: return
        val on = surface ?: return
        attached = to
        to.attach(on)
    }

    private fun onDial(withVideo: Boolean) {
        if (isFinishing) return   // it closed itself just before the press, and a call would end with it at once
        pressed()   // a screen reader's click comes without a key or a touch
        if (CallSession.isActive() || asking || noticeDialog != null) return
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(NOTICE_KEY, false)) {
            noticeDialog = AlertDialog.Builder(this)
                .setMessage(R.string.call_notice)
                .setPositiveButton(R.string.call_notice_ok) { _, _ ->
                    prefs.edit().putBoolean(NOTICE_KEY, true).apply()
                    noticeDialog = null
                    dialNow(withVideo)
                }
                .setNegativeButton(R.string.call_notice_cancel) { _, _ -> noticeDialog = null }
                .setOnCancelListener { noticeDialog = null }
                .show()
            return
        }
        dialNow(withVideo)
    }

    private fun dialNow(withVideo: Boolean) {
        if (!Hardware.micAvailable(this)) { micMaybeChanged(); return }   // no microphone to ask permission for
        if (CallSession.permissionCheck(applicationContext)) {
            permissionNote = false
            CallSession.start(applicationContext, withVideo)
            refresh()
        } else {
            asking = true; wantsVideo = withVideo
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
            if (!CallSession.start(applicationContext, wantsVideo)) mic = Hardware.micAvailable(this)
        } else permissionNote = true
        refresh()
    }

    companion object {
        const val REQUEST_MIC = 61
        const val PREFS = "call"
        const val NOTICE_KEY = "call_notice_shown"
        private const val BY_WAKE = "by_wake"
        private const val ANSWERED = "answered"
        private const val KEPT = "kept"
        private const val SHOWN_AT = "shown_at"
        private const val WANTS_VIDEO = "wants_video"
        private const val CARD = "card"
        private const val TRANSCRIPT_DP = 220
        private const val TRANSCRIPT_MIN_DP = 64

        /** How long a screen that a wake opened stays after its call, and when it shows an error. */
        @Volatile internal var closeMs = 3000L
        @Volatile internal var errorCloseMs = 6000L
        /** There is a reason to read and a button to reach. */
        @Volatile internal var refusedCloseMs = 15_000L

        /** Opens the screen for a wake; a device test replaces it, as if the system did not show it. */
        @Volatile internal var openScreen: (Context, Intent) -> Unit = { app, intent -> app.startActivity(intent) }

        /** The screen that came up, or back to the front, last and has not stopped: the call is its to show. Main thread only. */
        private var showing = WeakReference<CallActivity>(null)
        internal fun isShowing(): Boolean = showing.get() != null

        /**
         * A TV's wake call: a call screen in front already shows it, otherwise one opens over whatever is on, which the overlay
         * permission allows from the background. It gets a task of its own, so that closing it brings back what was there and
         * not this app. An older call screen on its way out does not carry the new call. Main thread.
         *
         * A call from Muse that was [answered] gets the same, also on a phone, where it can be answered while the phone is locked.
         */
        internal fun showForWake(app: Context, answered: Boolean = false) {
            if ((GadgetApplication.visibleActivity.get() as? CallActivity)?.isFinishing == false) return
            showing.clear()
            openScreen(app, Intent(app, CallActivity::class.java).putExtra(BY_WAKE, true).putExtra(ANSWERED, answered)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
        }

        /**
         * A card from Muse: true when the call screen shows it, which is on a TV, in front, with a call going on or a card up
         * already. Everywhere else it gets a screen of its own. Main thread.
         */
        internal fun offerCard(request: JSONObject): Boolean {
            val screen = (GadgetApplication.visibleActivity.get() as? CallActivity)?.takeIf { !it.isFinishing } ?: return false
            if (!Hardware.isTv(screen) || !CallSession.isLive() && !screen.card.isUp) return false
            screen.showCard(request)
            return true
        }

        /** Asks for the microphone; device tests replace it so no system dialog appears. */
        @Volatile var requestMic: (Activity) -> Unit =
            { it.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC) }

        private fun hangUpButton(context: Context) = Ui.secondaryButton(context, context.getString(R.string.call_hang_up)).apply {
            tag = "call_hangup"
            setOnClickListener { CallSession.hangUp() }
        }

        private fun micLevel(context: Context) = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            tag = "call_level"
            max = 100
            contentDescription = context.getString(R.string.call_mic_level)
        }
    }

    /**
     * What a video call shows: Muse's picture as large as it fits, and below it the status, the microphone's level and Hang up,
     * which is the only thing that takes focus. Nothing scrolls. Only one of this and [main] is in the window, so their status,
     * level and Hang up share their tags.
     */
    private class VideoPanel(screen: CallActivity) {
        val picture = PictureView(screen).apply {
            tag = "call_picture"
            contentDescription = screen.getString(R.string.call_picture)
            isFocusable = false
            holder.addCallback(screen.surfaceCallback)
        }
        /** In the picture's place, so that its last frame does not stay. */
        val stopped = Ui.bodyText(screen, 18f).apply {
            tag = "call_video_stopped"
            text = screen.getString(R.string.call_video_stopped)
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        val status = Ui.bodyText(screen, 18f).apply {
            tag = "call_status"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val level = micLevel(screen)
        val hangUp = hangUpButton(screen).apply { if (android.os.Build.VERSION.SDK_INT >= 26) isFocusedByDefault = true }
        val root = LinearLayout(screen).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(screen.getColor(R.color.bg))
            fitsSystemWindows = true
            addView(FrameLayout(screen).apply {
                setBackgroundColor(Color.BLACK)
                addView(picture, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
                addView(stopped, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(LinearLayout(screen).apply {
                gravity = Gravity.CENTER_VERTICAL
                // Old TVs cut off the edges: the picture may lose a little there, the controls may not.
                val tv = Hardware.isTv(screen)
                val side = screen.dp(if (tv) 48 else 20)
                setPadding(side, screen.dp(10), side, screen.dp(if (tv) 27 else 10))
                addView(LinearLayout(screen).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(status)
                    addView(level, LinearLayout.LayoutParams(-1, screen.dp(12)).apply { topMargin = screen.dp(4) })
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(hangUp, LinearLayout.LayoutParams(-2, -2).apply { marginStart = screen.dp(20) })
            }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    /** As large as its room allows in the picture's own shape; 16:9 until that is known. */
    private class PictureView(context: Context) : SurfaceView(context) {
        private var pictureWidth = 16
        private var pictureHeight = 9

        fun setPictureSize(width: Int, height: Int) {
            if (width <= 0 || height <= 0 || width == pictureWidth && height == pictureHeight) return
            pictureWidth = width; pictureHeight = height
            requestLayout()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val height = MeasureSpec.getSize(heightMeasureSpec)
            if (width.toLong() * pictureHeight <= height.toLong() * pictureWidth) setMeasuredDimension(width, width * pictureHeight / pictureWidth)
            else setMeasuredDimension(height * pictureWidth / pictureHeight, height)
        }
    }
}
