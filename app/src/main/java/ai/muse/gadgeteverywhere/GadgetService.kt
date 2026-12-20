package ai.muse.gadgeteverywhere

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import com.chaquo.python.Python
import java.lang.ref.WeakReference

/** One in-process runtime with observable connection state and a graceful stop. */
class GadgetService : Service() {
    companion object {
        private const val CHANNEL = "gadget"
        private const val NOTIFICATION_ID = 1
        private const val RESUME_NOTICE_ID = 2
        /** Updates at least this far apart are never too quick for Android's limit, whatever came before them. */
        private const val SETTLE_MS = 700L
        private var instance = WeakReference<GadgetService>(null)
        @Volatile private var runner: Thread? = null
        @Volatile var lastState = "stopped"
            private set

        fun start(context: Context): Boolean = try {
            val intent = Intent(context, GadgetService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            true
        } catch (_: RuntimeException) {
            Toast.makeText(context, R.string.service_start_failed, Toast.LENGTH_LONG).show()
            false
        }
        fun stop(context: Context) { context.stopService(Intent(context, GadgetService::class.java)) }
        val running: Boolean get() = instance.get() != null
        /** How every screen names a connection state. */
        fun stateLabel(state: String): Int = when (state) {
            "connected" -> R.string.notif_connected
            "unpaired" -> R.string.service_unpaired
            "reconnecting" -> R.string.service_reconnecting
            "error" -> R.string.service_error
            "stopped", "stopping" -> R.string.service_stopped
            else -> R.string.service_connecting
        }
        fun connectionChanged(state: String) { instance.get()?.setState(state) }
        const val ACTION_HANG_UP = "ai.muse.gadgeteverywhere.action.HANG_UP"
        const val ACTION_STOP_LISTENING = "ai.muse.gadgeteverywhere.action.STOP_LISTENING"

        /** Adds the microphone type and the in-call notification while a call runs, and removes them after. */
        fun microphoneActive(active: Boolean) {
            Handler(Looper.getMainLooper()).post { apply(active) }
        }

        /** Level-triggered: reads the call's state when it runs, so a stale "off" cannot undo a newer call. */
        internal fun callStateChanged() {
            Handler(Looper.getMainLooper()).post { apply(CallSession.isLive()) }
        }

        private fun apply(active: Boolean) {
            instance.get()?.let {
                if (it.inCall == active) return@let
                it.inCall = active
                if (active) micRefused = false
                it.foreground()
            }
        }

        /** Hey Muse started or stopped needing the microphone type, or its text changed. Main thread. */
        internal fun wakeSignChanged() {
            val service = instance.get() ?: return
            val sign = WakeWord.sign()
            if (service.wakeSign == sign) return
            if (service.wakeSign == WakeWord.Sign.OFF) micRefused = false
            service.wakeSign = sign
            service.foreground()
        }

        /** How to get Hey Muse back after it stopped. One notice, whatever the reason. */
        internal fun showResumeNotice(context: Context, body: Int) {
            val text = context.getString(body)
            (context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(RESUME_NOTICE_ID,
                newNotification(context).setContentTitle(context.getString(R.string.wake_resume)).setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(resume(context)).setAutoCancel(true)
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth).build())
        }

        internal fun cancelResumeNotice(context: Context) =
            (context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(RESUME_NOTICE_ID)

        private fun newNotification(context: Context): Notification.Builder {
            if (Build.VERSION.SDK_INT >= 26) (context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW))
            @Suppress("DEPRECATION")
            return if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL) else Notification.Builder(context)
        }

        private fun openApp(context: Context): PendingIntent =
            PendingIntent.getActivity(context, 0, Intent(context, ControlActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        /**
         * Opens the app and proves that the user tapped the notice. The action makes every notice's intent a different one:
         * for the same one Android may only bring the app's screen forward, without handing it over.
         */
        private fun resume(context: Context): PendingIntent {
            val intent = Intent(context, ControlActivity::class.java).setAction("ai.muse.gadgeteverywhere.action.RESUME_${SystemClock.elapsedRealtimeNanos()}")
                .putExtra(WakeWord.NOTICE_EXTRA, WakeWord.noticeValue()).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(context, 5, intent, PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
        }

        /** The system refused the microphone service type during the current call, or while Hey Muse was on. */
        @Volatile var micRefused = false
            private set

        /** True when a notification of [channel], the in-call one if not said otherwise, can actually be seen: notifications allowed and the channel not blocked. */
        fun notificationsVisible(context: Context, channel: String = CHANNEL): Boolean = notificationCheck(context, channel)

        /** Tests only: revoking the permission restarts the app's process, so a test swaps the answer instead. */
        @Volatile internal var notificationCheck: (Context, String) -> Boolean = ::systemNotificationsVisible

        private fun systemNotificationsVisible(context: Context, name: String): Boolean {
            val manager = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (!manager.areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT >= 26) {
                val channel = manager.getNotificationChannel(name)   // null before its first notification
                if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) return false
            }
            return true
        }

        /** The system's startForeground with a type (API 29+); tests swap it to make the system refuse a type change. */
        @Volatile internal var startForegroundTyped: (GadgetService, Int, Notification, Int) -> Unit =
            { s, id, n, t -> if (Build.VERSION.SDK_INT >= 29) s.startForeground(id, n, t) }
        /** Tests only: the foreground type last given to the system, or -1 when the service is not running. */
        internal fun foregroundTypeForTest(): Int {
            val service = instance.get() ?: return -1
            return if (Build.VERSION.SDK_INT >= 29) service.foregroundServiceType else 0
        }
        fun playbackActive(active: Boolean, source: String = "media") {
            Handler(Looper.getMainLooper()).post {
                instance.get()?.let {
                    if (active) it.playing.add(source) else it.playing.remove(source)
                    it.foreground()
                }
            }
        }
    }
    private var bridge: DeviceBridge? = null
    private var state = "starting"
    private val playing = mutableSetOf<String>()
    private var inCall = false
    private var wakeSign = WakeWord.Sign.OFF
    private var lastType = -1
    private val main = Handler(Looper.getMainLooper())
    private var lastShown = 0L
    private val showAgain = Runnable { foreground() }
    /** The newest start command. Arming Hey Muse sends one more while the runtime already runs. */
    @Volatile private var newestStart = 0
    @Volatile private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        instance = WeakReference(this)
        lastState = "starting"
        wakeSign = WakeWord.sign()
        if (wakeSign != WakeWord.Sign.OFF) micRefused = false
        foreground()
        if (!destroyed && runner?.isAlive != true) bridge = DeviceBridge(this)
        if (!destroyed) WakeWord.serviceStarted()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (destroyed) return START_NOT_STICKY
        newestStart = startId
        when (intent?.action) {
            ACTION_HANG_UP -> { CallSession.hangUp(); return START_STICKY }
            ACTION_STOP_LISTENING -> { WakeWord.setEnabled(this, false); return START_STICKY }
        }
        if (bridge == null) {
            setState("stopping")
            Handler(Looper.getMainLooper()).postDelayed({
                if (!destroyed) {
                    if (runner?.isAlive == true) onStartCommand(intent, flags, startId)
                    else { bridge = DeviceBridge(this); onStartCommand(intent, flags, startId) }
                }
            }, 250)
            return START_STICKY
        }
        if (runner?.isAlive != true) {
            runner = Thread({ runLoop() }, "musegadget").apply { start() }
        } else if (DeviceBridge.current !== bridge) {
            setState("stopping")
            stopSelf(startId)
        }
        return START_STICKY
    }
    private fun runLoop() {
        try {
            Startup.ensurePython(applicationContext)
            if (destroyed) return
            val module = Python.getInstance().getModule("androidtv.service")
            module.callAttr("prepare_start")
            if (destroyed) { module.callAttr("stop"); return }
            val (proxy, noProxy) = ProxyEnv.current(applicationContext)
            module.callAttr("main", filesDir.absolutePath, cacheDir.absolutePath,
                "${Build.MANUFACTURER} ${Build.MODEL}", bridge, proxy, noProxy, appVersion())
        } catch (e: Exception) {
            state = "error"
            lastState = "error"
            // Stack traces can embed command parameters. Report the class only.
            Log.e("GadgetService", "Runtime stopped: ${e.javaClass.simpleName}")
            Handler(Looper.getMainLooper()).post { setState("error") }
        } finally {
            stopSelf(newestStart)
        }
    }
    /** Changes with every install, including a same-version reinstall, which also kills the process. */
    private fun appVersion(): String {
        val info = packageManager.getPackageInfo(packageName, 0)
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        return "$code:${info.versionName}:${info.lastUpdateTime}"
    }
    private fun setState(value: String) {
        if (state == value || destroyed) return
        state = value
        lastState = value
        foreground()
        WakeWord.connectionChanged()
    }
    private fun foreground() {
        if (destroyed) return
        // Android drops updates beyond about five a second and never shows them. The last one says whether the microphone
        // is on, so after quick changes it is shown once more.
        val now = SystemClock.uptimeMillis()
        if (now - lastShown < SETTLE_MS) { main.removeCallbacks(showAgain); main.postDelayed(showAgain, SETTLE_MS) }
        lastShown = now
        try {
            val note = buildNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    if (playing.isEmpty()) 0 else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                val needsMic = inCall || wakeSign != WakeWord.Sign.OFF
                if (Build.VERSION.SDK_INT >= 30 && needsMic && !micRefused) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (type == lastType) {
                    // Same type set: only the text changed. Asking again could be refused while in the background.
                    (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, note)
                } else {
                    try {
                        startForegroundTyped(this, NOTIFICATION_ID, note, type)
                        lastType = type
                    } catch (e: RuntimeException) {
                        val mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        if (type and mic != 0) {
                            // The system refuses the microphone type when the app is not visible or lacks the permission.
                            // That must not take the service down: carry on without it, and let the screen know so a
                            // phone hangs up when it is left, as a TV does.
                            Log.w("GadgetService", "Microphone service type refused: ${e.javaClass.simpleName}")
                            micRefused = true
                            val without = type and mic.inv()
                            startForegroundTyped(this, NOTIFICATION_ID, note, without)
                            lastType = without
                            WakeWord.microphoneRefused()
                        } else if (lastType >= 0 && lastType and mic != 0) {
                            // Dropping the microphone type after a call can be refused too while the app is in the
                            // background. The service is still in the foreground with its old type: keep it running,
                            // show the new text, and let the next refresh try the type again.
                            Log.w("GadgetService", "Service type change refused: ${e.javaClass.simpleName}")
                            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, note)
                        } else throw e
                    }
                }
            } else startForeground(NOTIFICATION_ID, note)
        } catch (_: RuntimeException) {
            destroyed = true
            Toast.makeText(this, R.string.service_start_failed, Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }
    private fun buildNotification(): Notification {
        val title = getString(R.string.notif_channel)
        val builder = newNotification(this)
        if (inCall) {
            val open = PendingIntent.getActivity(this, 1, Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val hang = command(2, ACTION_HANG_UP)
            // Android 14+ lets the user swipe this away while the microphone stays open: that hangs up, as Hang up does.
            return builder.setContentTitle(title).setContentText(getString(R.string.notif_in_call)).setContentIntent(open).setDeleteIntent(hang)
                .addAction(button(R.string.call_hang_up, hang))
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth).setOngoing(true).build()
        }
        builder.setContentTitle(title)
        if (wakeSign != WakeWord.Sign.OFF) {
            builder.setContentTitle(getString(if (wakeSign == WakeWord.Sign.LISTENING) R.string.wake_listening else R.string.wake_paused))
            // Swiped away (Android 14+) nothing would show that it listens, so that is the same as the button.
            val stop = command(3, ACTION_STOP_LISTENING)
            builder.setDeleteIntent(stop).addAction(button(R.string.wake_stop, stop))
        }
        return builder.setContentText(getString(stateLabel(state))).setContentIntent(openApp(this))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth).setOngoing(true).build()
    }
    private fun command(code: Int, action: String): PendingIntent =
        PendingIntent.getService(this, code, Intent(this, GadgetService::class.java).setAction(action), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private fun button(label: Int, intent: PendingIntent): Notification.Action =
        Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), getString(label), intent).build()
    override fun onDestroy() {
        CallSession.hangUp("service_stopped")
        IncomingCall.makeWay()
        WakeWord.serviceStopped(failed = destroyed || state == "error")
        destroyed = true
        if (state != "error") lastState = "stopped"
        try { if (bridge != null && Python.isStarted()) Python.getInstance().getModule("androidtv.service").callAttr("stop") } catch (_: Exception) { }
        bridge?.close()
        bridge = null
        if (instance.get() === this) instance.clear()
        super.onDestroy()
    }
}
