package ai.muse.gadgeteverywhere

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** Keeps the device awake while something rings: neither a tone nor a call without a sound does that, and asleep nothing would end them. */
internal class StayAwake(context: Context, forMs: Long) {
    private val lock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "musegadget:ringing")
        .apply { setReferenceCounted(false); acquire(forMs + 10_000) }
    val held get() = lock.isHeld
    fun release() { if (lock.isHeld) lock.release() }
}

/**
 * For a tone that may still be sounding: letting go of it then can take Android three seconds (seen on the TV emulator,
 * "Stop timed out"), so that happens beside the main thread. The caller must not use the tone again.
 */
internal fun ToneGenerator.releaseAside() = Thread({ release(); toneReleased?.invoke() }, "tone-release").start()

/** Tests only: called on the thread that let go of a tone with [releaseAside], once it has. */
@androidx.annotation.VisibleForTesting
@Volatile internal var toneReleased: (() -> Unit)? = null

/** The device's own alarm sound, or with [call] its ringtone, over and over; a plain tone where there is none or it cannot be played. Main thread. */
class RingSound(private val context: Context, private val call: Boolean = false) {
    private val stream = if (call) AudioManager.STREAM_RING else AudioManager.STREAM_ALARM
    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var tone: ToneGenerator? = null
    private var focus: AudioFocusRequest? = null
    private val beep = object : Runnable {
        override fun run() { tone?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 800); handler.postDelayed(this, 1600) }
    }
    // A call ringtone goes to a connected Bluetooth headset (glasses) as media, so it is
    // heard there even when the phone is silent; without one it stays a phone ringtone.
    // A plain Bluetooth speaker does not count: it has no microphone, and a silent phone
    // must not ring out loud in the room.
    private val headset: AudioDeviceInfo? = if (!call || Build.VERSION.SDK_INT < 28 || !ScoRoute.headsetConnected(context)) null else
        (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    private val attributes = AudioAttributes.Builder()
        .setUsage(when { headset != null -> AudioAttributes.USAGE_MEDIA; call -> AudioAttributes.USAGE_NOTIFICATION_RINGTONE; else -> AudioAttributes.USAGE_ALARM })
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    private val audio get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val sounding get() = player != null || tone != null

    fun start() {
        if (sounding) return
        takeFocus()
        val uri = RingtoneManager.getActualDefaultRingtoneUri(context, if (call) RingtoneManager.TYPE_RINGTONE else RingtoneManager.TYPE_ALARM)
        if (uri == null) { startTone(); return }
        val next = MediaPlayer()
        player = next
        try {
            next.setAudioAttributes(attributes)
            if (headset != null && Build.VERSION.SDK_INT >= 28) next.setPreferredDevice(headset)
            next.isLooping = true
            next.setOnErrorListener { _, _, _ -> failed(next); true }
            next.setOnPreparedListener { if (player === next) it.start() }
            next.setDataSource(context, uri)
            next.prepareAsync()
        } catch (e: Exception) {
            Log.w("Ringer", "alarm sound: ${e.javaClass.simpleName}")
            failed(next)
        }
    }

    /** Other sound makes way. Android 15 refuses that to an app in the background until its service runs, so [RingerService] asks once more. */
    fun takeFocus() {
        if (Build.VERSION.SDK_INT >= 26) {
            val request = focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attributes).setOnAudioFocusChangeListener { }.build().also { focus = it }
            audio.requestAudioFocus(request)
        } else @Suppress("DEPRECATION") audio.requestAudioFocus(null, stream, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
    }

    private fun failed(which: MediaPlayer) {
        if (player !== which) return
        player = null
        which.release()
        startTone()
    }

    private fun startTone() {
        tone = try { ToneGenerator(stream, ToneGenerator.MAX_VOLUME) } catch (_: RuntimeException) { null }
        handler.post(beep)
    }

    /** Once and softly, without taking the sound from anybody: a call goes on under it. */
    fun hint() {
        val soft = try { ToneGenerator(stream, 40) } catch (_: RuntimeException) { return }
        soft.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
        handler.postDelayed({ soft.releaseAside() }, 1000)
    }

    fun stop() {
        handler.removeCallbacks(beep)
        player?.release(); player = null
        tone?.releaseAside(); tone = null
        if (Build.VERSION.SDK_INT >= 26) { focus?.let { audio.abandonAudioFocusRequest(it) }; focus = null }
        else @Suppress("DEPRECATION") audio.abandonAudioFocus(null)
    }
}

/**
 * What rings now. [RingerService] only keeps the app alive meanwhile; the sound, the screen and the end are here. An alarm that
 * comes during a call gives a short hint and rings when the call is over, because a call ends when another sound takes its place.
 * Main thread only.
 */
object Ringer {
    /** Nobody is there: it stops by itself. */
    @Volatile internal var limitMs = 10 * 60_000L

    private val handler = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<() -> Unit>()
    private var sound: RingSound? = null
    private var awake: StayAwake? = null
    private val rings = mutableListOf<Alarm>()
    private val waiting = mutableListOf<Alarm>()
    private val unanswered = Runnable { end("unanswered") }
    private val callChanged: () -> Unit = { if (!CallSession.isActive()) afterTheCall() }

    /** Read by the screens; empty when nothing rings. */
    val ringing: List<Alarm> get() = rings.toList()
    internal val held: List<Alarm> get() = waiting.toList()
    internal val sounding get() = sound?.sounding == true
    internal val keepsAwake get() = awake?.held == true
    val label: String get() = rings.map { it.label }.filter { it.isNotEmpty() }.distinct().joinToString(", ")

    fun observe(listener: () -> Unit) { observers.add(listener) }
    fun unobserve(listener: () -> Unit) { observers.remove(listener) }

    fun ring(context: Context, alarm: Alarm) {
        val app = context.applicationContext
        if (CallSession.isActive()) {
            if (waiting.isEmpty()) CallSession.observe(callChanged)
            waiting += alarm
            RingSound(app).hint()
            Toast.makeText(app, app.getString(R.string.alarm_after_call, alarm.label.ifEmpty { app.getString(R.string.alarm_title) }), Toast.LENGTH_LONG).show()
            return
        }
        IncomingCall.makeWay()   // its sound and its screen would be in the way
        val first = rings.isEmpty()
        rings += alarm
        Alarms.report("alarm.ringing", JSONObject().put("id", alarm.id).put("label", alarm.label))
        handler.removeCallbacks(unanswered); handler.postDelayed(unanswered, limitMs)
        awake?.release(); awake = StayAwake(app, limitMs)
        if (first) {
            WakeWord.pause(WakeWord.RINGING)   // before the first sound
            sound = RingSound(app).also { it.start() }
        }
        RingerService.refresh(app)
        show(app)
        changed()
    }

    private fun afterTheCall() {
        CallSession.unobserve(callChanged)
        val now = waiting.toList()
        waiting.clear()
        now.forEach { ring(GadgetApplication.app, it) }
    }

    /** Where Android lets a screen come up by itself; elsewhere the notification opens it. */
    private fun show(app: Context) {
        if (GadgetApplication.visibleActivity.get() == null && !Settings.canDrawOverlays(app)) return
        app.startActivity(AlarmActivity.intent(app))
    }

    /** [RingerService] is in the foreground now. */
    internal fun serviceRuns() { sound?.takeFocus() }

    fun stop(): Boolean = end("stopped")

    fun snooze(): Boolean {
        if (rings.isEmpty()) return false
        try { Alarms.snooze(GadgetApplication.app, rings.toList()) }
        catch (e: RuntimeException) { Log.w("Ringer", "snooze: ${e.javaClass.simpleName}") }
        return end("snoozed")
    }

    /** Also drops what waits for a call to end, when it is the user or Muse who wants quiet. */
    private fun end(how: String): Boolean {
        val held = waiting.isNotEmpty()
        if (held && how == "stopped") { waiting.clear(); CallSession.unobserve(callChanged) }
        if (rings.isEmpty()) return held && how == "stopped"
        val ended = rings.toList()
        rings.clear()
        handler.removeCallbacks(unanswered)
        sound?.stop(); sound = null
        awake?.release(); awake = null
        WakeWord.resume(WakeWord.RINGING)
        ended.forEach { Alarms.report("alarm.$how", JSONObject().put("id", it.id).put("label", it.label)) }
        RingerService.refresh(GadgetApplication.app)
        changed()
        return true
    }

    private fun changed() = observers.forEach { it() }
}

/** Keeps the app running while something rings, and shows the notification that stops it. */
class RingerService : Service() {
    companion object {
        internal const val CHANNEL = "alarms"
        internal const val ID = 3
        /** Android ends the app when a service is stopped that has not shown its notification yet. That one ends by itself instead. Main thread. */
        private var shown = false
        private const val MISSED_ID = 4
        private const val STOP = "ai.muse.gadgeteverywhere.action.STOP_RINGING"
        private const val SNOOZE = "ai.muse.gadgeteverywhere.action.SNOOZE"

        /** Starts, updates or ends the service, whichever fits what rings now. */
        internal fun refresh(app: Context) {
            val intent = Intent(app, RingerService::class.java)
            if (Ringer.ringing.isEmpty()) {
                if (shown) app.stopService(intent)
                manager(app).cancel(ID)   // without the service it would stay
                return
            }
            try {
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
            } catch (e: RuntimeException) {
                // Not exact enough for Android to allow it. It rings all the same, for as long as the app is left running.
                Log.w("Ringer", "service refused: ${e.javaClass.simpleName}")
                manager(app).notify(ID, notification(app))
            }
        }

        /** It was due while the device was off: nobody heard anything, so say so. A TV shows no notifications; there it is in the app's list. */
        internal fun showMissed(context: Context, alarm: Alarm) {
            val open = PendingIntent.getActivity(context, 9, Intent(context, AlarmsActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            manager(context).notify(alarm.id, MISSED_ID, builder(context).setContentTitle(context.getString(R.string.alarm_missed))
                .setContentText(listOf(android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(alarm.at)), alarm.label).filter { it.isNotEmpty() }.joinToString(" · "))
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setContentIntent(open).setAutoCancel(true).build())
        }

        private fun manager(context: Context) = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        private fun builder(context: Context): Notification.Builder {
            // Without a sound of its own: the alarm's is already there.
            if (Build.VERSION.SDK_INT >= 26) manager(context).createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.alarm_channel), NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
            @Suppress("DEPRECATION")
            return if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL) else Notification.Builder(context).setPriority(Notification.PRIORITY_MAX)
        }

        private fun notification(context: Context): Notification {
            val open = PendingIntent.getActivity(context, 6, AlarmActivity.intent(context), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            fun button(label: Int, code: Int, action: String) = Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(context, android.R.drawable.ic_lock_idle_alarm), context.getString(label),
                PendingIntent.getService(context, code, Intent(context, RingerService::class.java).setAction(action), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build()
            return builder(context).setContentTitle(Ringer.label.ifEmpty { context.getString(R.string.alarm_title) }).setContentText(context.getString(R.string.alarm_ringing))
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setCategory(Notification.CATEGORY_ALARM).setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(open).setFullScreenIntent(open, true).setOngoing(true)
                .addAction(button(R.string.alarm_stop, 7, STOP)).addAction(button(R.string.alarm_snooze, 8, SNOOZE)).build()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) { STOP -> Ringer.stop(); SNOOZE -> Ringer.snooze() }
        // Android wants the notification even from a service that has nothing to do any more.
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(ID, notification(this))
        } catch (e: RuntimeException) { Log.w("Ringer", "foreground refused: ${e.javaClass.simpleName}") }
        shown = true
        if (Ringer.ringing.isEmpty()) stopSelf() else Ringer.serviceRuns()
        return START_NOT_STICKY
    }

    override fun onDestroy() { shown = false; super.onDestroy() }
}
