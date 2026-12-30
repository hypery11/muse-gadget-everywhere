package ai.muse.gadgeteverywhere

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Muse asks for a call: the device rings and shows why, and that is all it does. The call, and with it the microphone, starts
 * only when a person presses Answer on [IncomingCallActivity] or on its notification ([answer]). Main thread only.
 */
object IncomingCall {
    /** In the settings: the owner does not want these calls. */
    const val BLOCKED = "muse_calls_off"
    internal const val CHANNEL = "calls"
    private const val NOTIFICATION_ID = 5

    @Volatile internal var ringMs = 45_000L
    /** How long Muse has to leave the device alone after a call that nobody took, and after one that was declined. */
    @Volatile internal var afterMissedMs = 60_000L
    @Volatile internal var afterDeclinedMs = 5 * 60_000L
    @Volatile internal var report: (String, JSONObject) -> Unit = { type, data -> DeviceBridge.current?.emit(type, data) }
    @Volatile internal var doNotDisturb: (Context) -> Boolean = {
        manager(it).currentInterruptionFilter.let { f -> f != NotificationManager.INTERRUPTION_FILTER_ALL && f != NotificationManager.INTERRUPTION_FILTER_UNKNOWN }
    }

    /** [key] is in the notification's Answer and nowhere else: without it an intent cannot answer. */
    class Request internal constructor(val reason: String, val video: Boolean) {
        val id: String = UUID.randomUUID().toString()
        internal val key: String = UUID.randomUUID().toString()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<() -> Unit>()
    private var sound: RingSound? = null
    private var awake: StayAwake? = null
    private var quietUntil = 0L
    private val missed = Runnable { end("missed") }
    /** Somebody called Muse from here while it rang: they are talking, which is what it was about. */
    private val callChanged: () -> Unit = { if (CallSession.isActive()) end("answered") }

    var ringing: Request? = null; private set

    fun observe(listener: () -> Unit) { observers.add(listener) }
    fun unobserve(listener: () -> Unit) { observers.remove(listener) }

    private fun manager(context: Context) = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /** Rings, or says why it doesn't: then Muse can write instead. For a video call [CallSession.videoStatus] has to have its answer. */
    fun request(context: Context, reason: String, video: Boolean): JSONObject {
        val app = context.applicationContext
        require(reason.isNotBlank() && reason.length <= 200) { "reason must be 1..200 characters" }
        check(!AppSettings.read(app).optBoolean(BLOCKED)) { "The owner has turned off calls from Muse on this device" }
        check(Hardware.callMicAvailable(app)) { "No microphone on this device" }
        // The first call from the call screen also says that it ends one in the Muse app.
        check(CallSession.permissionCheck(app) && CallActivity.noticeShown(app)) { "The app may not use the microphone for calls yet. Someone has to make the first call from the device." }
        check(!video || CallSession.videoStatus.ok) { "Video calls aren't available on this device" }
        check(!doNotDisturb(app)) { "Do Not Disturb is on" }
        check(ringing == null && !CallSession.isActive()) { "This device is already ringing or on a call" }
        check(Ringer.ringing.isEmpty()) { "An alarm is ringing" }
        val wait = quietUntil - SystemClock.elapsedRealtime()
        check(wait <= 0) { "Nobody took the last call. Wait ${(wait + 999) / 1000} seconds." }
        val screen = GadgetApplication.visibleActivity.get() != null || Settings.canDrawOverlays(app)
        check(screen || !Hardware.isTv(app) && GadgetService.notificationsVisible(app, CHANNEL)) { "Open the app or grant overlay access to show the call" }

        val request = Request(reason.trim(), video)
        ringing = request
        WakeWord.pause(WakeWord.RINGING)
        // Mirror into Telecom first, so entering the ringing/VoIP state cannot cut off a
        // ringtone that already started; a Bluetooth headset can then answer/reject. Only
        // with a headset connected: without one there is no gesture to mirror for, and
        // answering on a locked phone stays limited to someone who has the headset.
        val headset = ScoRoute.headsetConnected(app)
        if (headset) TelecomBridge.incoming(app, request.reason)
        val mode = (app.getSystemService(Context.AUDIO_SERVICE) as AudioManager).ringerMode
        val loud = mode == AudioManager.RINGER_MODE_NORMAL
        // With a headset (glasses) connected the ringtone goes there as media even when the
        // phone is silent. Without one, a silent phone stays silent -- no ringtone out of a
        // plain Bluetooth speaker, and other audio keeps playing.
        if (loud || headset) sound = RingSound(app, call = true).also { it.start() }
        if (mode == AudioManager.RINGER_MODE_VIBRATE) startVibrating(app)
        waitForSomebody(app)
        CallSession.observe(callChanged)
        manager(app).notify(NOTIFICATION_ID, notification(app, request))
        if (screen) app.startActivity(IncomingCallActivity.intent(app))
        return JSONObject().put("state", "ringing").put("id", request.id).put("sound", loud || headset).put("timeout_s", ringMs / 1000)
    }

    private fun startVibrating(app: Context) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= 31)
                (app.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            else @Suppress("DEPRECATION") app.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (!vibrator.hasVibrator()) return
            val pattern = longArrayOf(0, 600, 400, 600, 1000)
            if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0))
            else @Suppress("DEPRECATION") vibrator.vibrate(pattern, 0)
        } catch (_: Exception) {}
    }

    private fun stopVibrating() {
        try {
            val app = GadgetApplication.app
            val vibrator = if (Build.VERSION.SDK_INT >= 31)
                (app.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            else @Suppress("DEPRECATION") app.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            vibrator.cancel()
        } catch (_: Exception) {}
    }

    private fun waitForSomebody(app: Context) {
        handler.removeCallbacks(missed); handler.postDelayed(missed, ringMs)
        awake?.release(); awake = StayAwake(app, ringMs)
    }

    /** A person pressed Answer, and this app's screen is in front. */
    internal fun answer() {
        val request = silence(true) ?: return
        // Keep the Telecom mirror until the call actually ends, so the headset
        // hang-up gesture works; tear it down when the session goes inactive.
        val watcher = object : () -> Unit {
            override fun invoke() {
                if (!CallSession.isActive()) {
                    CallSession.unobserve(this)
                    TelecomBridge.callEnded()
                }
            }
        }
        CallSession.observe(watcher)
        val app = GadgetApplication.app
        // It pauses Hey Muse for itself, so this must come before the resume. When it cannot start, the screen says why.
        if (!CallSession.start(app, request.video, answered = true)) CallActivity.showForWake(app)
        WakeWord.resume(WakeWord.RINGING)
        finish(request, "answered")
    }

    /** Somebody pressed Answer and has to unlock the device first: that takes a while, and need not be loud. */
    internal fun unlocking() {
        if (ringing == null) return
        sound?.stop(); sound = null
        stopVibrating()
        waitForSomebody(GadgetApplication.app)
    }

    fun decline() = end("declined")

    /** An alarm rings now, or the service stops. */
    internal fun makeWay() = end("missed")

    private fun end(how: String) {
        val request = silence() ?: return
        WakeWord.resume(WakeWord.RINGING)
        finish(request, how)
    }

    private fun silence(answered: Boolean = false): Request? {
        val request = ringing ?: return null
        ringing = null
        TelecomBridge.clear(answered)
        handler.removeCallbacks(missed)
        CallSession.unobserve(callChanged)
        sound?.stop(); sound = null
        stopVibrating()
        awake?.release(); awake = null
        manager(GadgetApplication.app).cancel(NOTIFICATION_ID)
        return request
    }

    private fun finish(request: Request, how: String) {
        quietUntil = when (how) { "missed" -> afterMissedMs; "declined" -> afterDeclinedMs; else -> 0L }.let { if (it == 0L) 0L else SystemClock.elapsedRealtime() + it }
        report("call.$how", JSONObject().put("id", request.id))
        observers.forEach { it() }
    }

    private fun notification(app: Context, request: Request): Notification {
        // Silent: the ringtone is already there, and stops with the call.
        if (Build.VERSION.SDK_INT >= 26) manager(app).createNotificationChannel(
            NotificationChannel(CHANNEL, app.getString(R.string.incoming_channel), NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        @Suppress("DEPRECATION")
        fun builder() = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(app, CHANNEL) else Notification.Builder(app).setPriority(Notification.PRIORITY_MAX))
            .setContentTitle(app.getString(R.string.incoming_title)).setSmallIcon(android.R.drawable.sym_call_incoming).setCategory(Notification.CATEGORY_CALL)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(app, 10, IncomingCallActivity.intent(app), flags)
        val answer = PendingIntent.getActivity(app, 11, IncomingCallActivity.intent(app).setAction(IncomingCallActivity.ANSWER).putExtra(IncomingCallActivity.KEY, request.key), flags)
        // Why Muse calls can be private, so a locked screen does not say.
        return builder().setContentText(request.reason).setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(builder().build())
            .setContentIntent(open).setFullScreenIntent(open, true).setOngoing(true)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(app, android.R.drawable.sym_action_call), app.getString(R.string.incoming_answer), answer).build())
            .build()
    }
}
