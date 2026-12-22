package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** Listens for "Hey Muse" and runs the call it starts. Tests swap in a fake, so nothing is recognised or connects. */
interface WakeEngine {
    /** Blocks until [stop] or a failure: {"ok":true,"reason":"stopped"} or {"ok":false,"error":class name}. Worker thread only. */
    fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject
    /** Ask the running [run] to end, and the call it may be in; true once it took the request. Never call from the main thread. */
    fun stop(): Boolean
    /** {"ok":bool,"error":class name or ""}: whether the engine works here. The first call loads it, so never on the main thread. */
    fun status(): JSONObject
}

object PythonWakeEngine : WakeEngine {
    /**
     * Set once Python has loaded the flow. Until then there is nothing to stop, and asking would wait for Python's import
     * lock while the microphone is still open; a run that starts after its audio was closed ends by itself.
     */
    @Volatile private var loaded: PyObject? = null

    override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
        Startup.ensurePython(GadgetApplication.app)
        loaded = null
        val flow = Python.getInstance().getModule("androidtv.wake")
        loaded = flow
        return JSONObject(flow.callAttr("run", audio, listener, optionsJson).toString())
    }

    override fun stop(): Boolean = loaded?.callAttr("stop")?.toBoolean() ?: false

    override fun status(): JSONObject = EngineStatus.fromPython("wake_status")
}

/**
 * Hey Muse: the switch, and when it listens.
 *
 * Armed means that the user wants it and the system allows it: the switch is on, the user did something on a screen of
 * this app ([userActed]) and everything [canEnable] asks for was there. A screen of the app in front is no sign of a user,
 * because Muse can open and close the app's screens, and a command must never turn the microphone on. While armed it listens
 * whenever the service is connected, a microphone is there, nobody else needs it ([pause]) and, on a TV, the screen is on.
 * [update] is the one place that decides this, from the whole state. There is one listening run at a time: the next starts
 * only after the last has returned and its microphone is closed.
 *
 * A wake starts a call inside the run, and [CallSession] shows it and can hang it up. That call goes on without the service's
 * connection and through a [pause]; whatever else stops listening ends it.
 *
 * [lock] guards the state. The engine, the audio and the listeners are never called while it is held. [CallSession] is, so that
 * a call's start and its end cannot cross a stop; it must not call back here while it holds its own lock.
 * Nothing that was heard is logged, only state changes and class names.
 */
object WakeWord {
    const val SWITCH = "wake_word"
    const val SENSITIVITY = "wake_sensitivity"
    val LEVELS = listOf("low", "default", "high")
    /** A call the user started ([CallSession]). */
    const val CALL = "call"
    const val VOICE_NOTE = "voice_note"
    /** The speech screen the chat page opens, and this app's own ([VoiceActivity]): each ends only its own pause. */
    const val DICTATION = "dictation"
    const val SPEECH_SCREEN = "speech_screen"
    /** What Muse says through this app ([NativeMedia.speak]): its text can have the words in it. */
    const val SPEECH = "speech"
    /** What the app plays ([NativeMedia]): a file or a stream can have the words in it. */
    const val MEDIA = "media"
    /** A ringing alarm or call ([Ringer]): its sound is loud and close to the microphone. */
    const val RINGING = "ringing"
    /** The report screen's self-test ([SelfTest]): it records and makes sounds. */
    const val SELF_TEST = "self_test"
    internal const val NOTICE_EXTRA = "notice"

    private const val TAG = "WakeWord"
    private const val AUDIO_STOPPED = "AudioStopped"
    private const val MAX_RETRIES = 3
    /** How long a recorder waits for a listening run to end before it looks at the microphone alone. */
    private const val RELEASE_MS = 2000L

    @Volatile var engine: WakeEngine = PythonWakeEngine
        set(value) { field = value; status = statusOf(value) }
    @Volatile var audioFactory: (Context) -> CallAudio = { CallAudio(it, MicCapture(it, shared = true)) }

    /** Between a run that lost the microphone and the next try; a run that listened for [steadyMs] starts the count again. */
    @Volatile internal var retryDelayMs = 5000L
    @Volatile internal var steadyMs = 60_000L
    /** How often it checks, while armed, that the user can still see that it listens: nothing announces that. */
    @Volatile internal var watchMs = 2000L

    private val main = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<() -> Unit>()
    private val app: Context get() = GadgetApplication.app

    private class Run(val engine: WakeEngine) {
        var audio: CallAudio? = null
        var opening = false
        var stopping = false
        /** A stopped run is over when both are true: its microphone is closed, and the engine has returned. Either can come first. */
        var closed = false
        var returned = false
        /** The engine has said that it listens; loading it takes a while, with the microphone already open, and so does the way back from a call. */
        var ready = false
        /** The call this run started is [CallSession]'s call, from the wake until exactly one [endCallLocked]. */
        var inCall = false
        /** The settings changed: end this run so the next one takes them. */
        var outdated = false
        var listeningSince = 0L
    }

    private val lock = Object()
    // All below guarded by lock.
    private var armed = false
    private var run: Run? = null
    /** Who needs the microphone now, each with the token of its current pause. */
    private val paused = HashMap<String, Any>()
    private var failures = 0
    /** Set while the next try waits for its delay. */
    private var retry: Any? = null
    private var gaveUp = false

    /** Each engine has its own, so what an engine says after it was replaced does not count for the next one. */
    @Volatile private var status = statusOf(engine)
    private fun statusOf(engine: WakeEngine) = EngineStatus(engine::status) { changed() }
    // Main thread only.
    private var watching = false
    private var restarted = false
    private var serviceFailed = false
    /** The screen on which the user pressed something since it last came to the front, or that the tapped notice opens. */
    private var userOn = WeakReference<Activity>(null)
    /** What the resume notice's own intent carries. It lives only here and there, and works once. */
    private var noticeValue: String? = null

    // ---- The switch ----

    /** The microphone rule, and the engine loads on this device. False until [loadStatus] has the answer. */
    fun available(context: Context): Boolean = Hardware.micAvailable(context) && status.ok

    fun enabled(context: Context): Boolean = try { AppSettings.read(context).optBoolean(SWITCH, false) } catch (_: Exception) { false }

    fun sensitivity(context: Context): String =
        (try { AppSettings.read(context).optString(SENSITIVITY) } catch (_: Exception) { "" }).takeIf { it in LEVELS } ?: "default"

    /** Null when it can be turned on, or the line that says what is missing. */
    fun canEnable(context: Context): String? {
        if (!Hardware.micAvailable(context)) return context.getString(R.string.chat_call_needs_mic)
        if (!available(context)) return context.getString(R.string.doctor_wake_no, status.error)
        if (!signAllowed(context)) return context.getString(if (Hardware.isTv(context)) R.string.wake_needs_overlay else R.string.wake_needs_notifications)
        return null
    }

    /** The user can see that it listens: the sign on a TV, the service's notification elsewhere. */
    private fun signAllowed(context: Context): Boolean =
        if (Hardware.isTv(context)) Settings.canDrawOverlays(context) else GadgetService.notificationsVisible(context)

    /** The user turned the switch: stores it and starts or stops at once. Turning it on also starts the service. Main thread. */
    fun setEnabled(context: Context, on: Boolean) {
        AppSettings.write(context, AppSettings.read(context).put(SWITCH, on))
        synchronized(lock) { gaveUp = false }
        if (on) { userOn = WeakReference(GadgetApplication.visibleActivity.get()); arm(true) }
        else { stop(); GadgetService.cancelResumeNotice(context) }
        changed()
    }

    /** Stores the sensitivity; a run that is listening starts again with it, a call that is going on ends first. */
    fun setSensitivity(context: Context, value: String) {
        require(value in LEVELS)
        AppSettings.write(context, AppSettings.read(context).put(SENSITIVITY, value))
        synchronized(lock) { run?.outdated = true }
        update()
    }

    /** The engine's answer, asked for once; loads it the first time, so worker threads only. */
    fun checkStatus(): JSONObject = status.check()

    /** True once the engine has said whether it works here; until then this asks it, off the main thread, and then calls [then] on the main thread. */
    fun loadStatus(then: () -> Unit = {}): Boolean = status.load(then)

    /** True when it stopped by a failure and nothing has started it since. */
    fun stoppedByItself(): Boolean = synchronized(lock) { gaveUp && !armed }

    // ---- Arming ----

    /**
     * [screen] got a key or a touch. Only a new press on the screen in front is the user's; it counts until the screen leaves
     * the front. A covered screen still gets input until the new one is drawn, and the rest of an old gesture or a held key
     * can arrive after it has come back. Each press tries again, because what was missing may be there now. Main thread.
     */
    fun userActed(screen: Activity, event: InputEvent) {
        val press = when (event) {
            is KeyEvent -> event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
            is MotionEvent -> event.actionMasked == MotionEvent.ACTION_DOWN
            else -> false
        }
        if (!press || GadgetApplication.visibleActivity.get() !== screen) return
        userOn = WeakReference(screen)
        if (!isArmed()) startIfEnabled()
    }

    /** Only the tapped notice has marked the screen by now. It starts a service that failed, as the switch and its button do; a press on the screen does not. */
    internal fun screenResumed(screen: Activity) {
        if (userOn.get() === screen) startIfEnabled(serviceFailed)
        if (screen is CallActivity) changed()
    }
    internal fun screenPaused(screen: Activity) {
        if (userOn.get() === screen) userOn.clear()
        if (screen is CallActivity) changed()
    }

    /** The user is at the device, on the screen that is in front now. */
    private fun userIsHere(): Boolean = GadgetApplication.visibleActivity.get().let { it != null && it === userOn.get() }

    /** The same until it has been used: Android may drop an update of the notice, and then the older one is still the one shown. */
    internal fun noticeValue(): String = noticeValue ?: UUID.randomUUID().toString().also { noticeValue = it }

    /** [screen] was opened with [intent]: a tap on the notice counts as the user's action on it. Any other launch proves nothing. */
    internal fun openedFromNotice(screen: Activity, intent: Intent) {
        val value = noticeValue ?: return
        if (intent.getStringExtra(NOTICE_EXTRA) != value) return
        noticeValue = null
        userOn = WeakReference(screen)   // not in front yet: screenResumed goes on from here
    }

    /** Listen again if the switch is on and the user is here. A service that is stopped stays stopped unless [start]; this is called again when it starts. */
    private fun startIfEnabled(start: Boolean = false) { if (enabled(app)) arm(start) }

    /** Every way to the microphone goes through here, and none without the user. [start]: also start the service if it does not run. */
    private fun arm(start: Boolean) {
        if (!start && !GadgetService.running) return
        if (synchronized(lock) { armed } || !userIsHere() || !loadStatus { startIfEnabled(start) }) return
        if (canEnable(app) != null || !CallSession.permissionCheck(app)) return
        // Android gives a service the microphone only when it was started from a visible screen, which the start at boot was not.
        if (!GadgetService.start(app)) return
        synchronized(lock) { armed = true; failures = 0; retry = null }
        serviceFailed = false; restarted = false
        GadgetService.cancelResumeNotice(app)
        Log.i(TAG, "armed")
        update()
    }

    /** Stops listening, and a call that Hey Muse started. The switch stays as it is. */
    fun stop() = disarm(false)

    /** [failed]: it did not stop because the user wanted it to, so tell them how to get it back. */
    private fun disarm(failed: Boolean) {
        if (!synchronized(lock) { armed.also { if (it) disarmLocked(failed) } }) return
        if (failed) main.post { postResumeNotice() }
        update()
    }

    private fun disarmLocked(failed: Boolean) {
        armed = false; retry = null; failures = 0; gaveUp = failed
        Log.i(TAG, if (failed) "disarmed after a failure" else "disarmed")
    }

    /** The system refused the microphone service type, so it may not listen. */
    internal fun microphoneRefused() = disarm(true)

    /** The service runs again. Without the user here (at boot, or restarted by the system) it does not listen: say how to get that back. */
    internal fun serviceStarted() {
        changed()   // the settings page says when the service is missing
        if (!enabled(app) || synchronized(lock) { armed }) return
        if (userIsHere()) startIfEnabled() else postResumeNotice()
    }

    /** [failed]: it was not the user who stopped it, so the notice's tap may start it again. */
    internal fun serviceStopped(failed: Boolean) {
        serviceFailed = failed && enabled(app)
        disarm(failed)
        changed()
    }

    internal fun connectionChanged() = update()

    /** The device restarted or the app was updated: the notice gives that as the reason. */
    internal fun deviceRestarted() { restarted = true; postResumeNotice() }

    /** Phones and tablets only: a TV shows no notifications. Often called later than the stop it tells of, so it may have started again. */
    private fun postResumeNotice() {
        if (!Hardware.isTv(app) && enabled(app) && !isArmed()) GadgetService.showResumeNotice(app, if (restarted) R.string.wake_resume_restarted else R.string.wake_resume_stopped)
    }

    // ---- The microphone's other users ----

    /** [owner] needs the microphone: stops listening until [resume], but not a call that Hey Muse started. Returns at once; a second pause by the same owner changes nothing. */
    fun pause(owner: String) {
        synchronized(lock) { paused.getOrPut(owner) { Any() } }
        update()
    }

    /**
     * [pause], then [ready] on the main thread: true once the microphone is free. That is at once when nothing listens,
     * otherwise when the run has ended, or after [RELEASE_MS] if by then at least its microphone is closed. False: it is
     * still open, so do not open another. A [resume] before that drops the call. Main thread.
     */
    fun pause(owner: String, ready: (Boolean) -> Unit) {
        pause(owner)
        val (token, idle) = synchronized(lock) { paused[owner] to (run == null) }
        if (idle) { ready(true); return }
        worker("muse-wake-release") {
            val free = awaitReleased(RELEASE_MS) || !microphoneOpen()
            main.post { if (synchronized(lock) { token != null && paused[owner] === token }) ready(free) }
        }
    }

    /** [owner] is done with the microphone. Harmless when it had not paused. */
    fun resume(owner: String) {
        if (synchronized(lock) { paused.remove(owner) } != null) update()
    }

    /**
     * Waits until the listening run has returned and its microphone is closed; false after [timeoutMs], or once [givenUp], which
     * is asked again after each [callChanged]. Worker threads only.
     */
    fun awaitReleased(timeoutMs: Long, givenUp: () -> Boolean = { false }): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        synchronized(lock) {
            while (run != null) {
                val left = end - SystemClock.elapsedRealtime()
                if (left <= 0 || givenUp()) return false
                lock.wait(left)
            }
            return true
        }
    }

    private fun microphoneOpen(): Boolean = synchronized(lock) { run?.let { it.opening || !it.closed } ?: false }

    // ---- Listening ----

    /** True only while it waits for the words, not during a call they started. */
    fun isListening(): Boolean = synchronized(lock) { run?.let { it.ready && !it.inCall && !it.stopping } ?: false }

    fun isArmed(): Boolean = synchronized(lock) { armed }

    enum class Sign { OFF, PAUSED, LISTENING }

    /** What the user must be able to see: LISTENING from before the microphone opens until it is closed, so also while the engine loads and during a call. */
    fun sign(): Sign = synchronized(lock) { if (run?.closed == false) Sign.LISTENING else if (armed) Sign.PAUSED else Sign.OFF }

    /** Called on the main thread after every change. */
    fun observe(listener: () -> Unit) { observers.add(listener) }
    fun unobserve(listener: () -> Unit) { observers.remove(listener) }

    /** Reads the whole state and starts or stops the listening run to match. Call it after every change, from any thread. */
    private fun update() {
        var begin: Run? = null
        var end: Run? = null
        // Before the lock, because it asks the audio service. If it changes just now, the run that starts or ends by the old answer brings another update.
        val microphone = Hardware.micAvailable(app)
        synchronized(lock) {
            val current = run
            val free = current?.inCall == true || paused.isEmpty() && GadgetService.lastState == "connected"
            val wanted = armed && retry == null && free && microphone && screenAllows()
            if (current == null) {
                if (wanted) begin = Run(engine).also { run = it }
            } else if (!current.stopping && (!wanted || current.outdated && !current.inCall)) {
                current.stopping = true
                end = current
                // Over for the user now; the engine's own end comes with the run's return.
                if (current.inCall) CallSession.hangUp(if (microphone) "stopped" else "mic_lost")
            }
        }
        changed()   // before the new run's worker, which waits until this has been handled
        begin?.let { worker("muse-wake") { listen(it) } }
        end?.let { worker("muse-wake-stop") { end(it) } }
    }

    /** A TV that sleeps shows no sign, so it does not listen then. A phone has its notification, also with the screen off. */
    private fun screenAllows(): Boolean = !Hardware.isTv(app) || (app.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive

    private fun listen(run: Run) {
        var result: JSONObject? = null
        var audio: CallAudio? = null
        try {
            audio = audioFactory(app)
            // The sign first. When it can't be shown, the main thread has stopped this run by now and nothing opens.
            CountDownLatch(1).let { shown -> main.post { shown.countDown() }; shown.await() }
            if (synchronized(lock) { run.audio = audio; run.opening = !run.stopping; run.opening }) {
                val opened = try { audio.startListening() } finally { synchronized(lock) { run.opening = false } }
                result = if (opened) run.engine.run(audio, { event(run, it) }, options()) else failure(AUDIO_STOPPED)
            }
        } catch (e: Throwable) {
            result = failure(e.javaClass.simpleName)
        } finally {
            try { audio?.close() } catch (_: Throwable) { }
        }
        ended(run, result?.optString("error").orEmpty())
    }

    /** Stops [run]: asks the engine, then closes the microphone without waiting for it, so it is free even if the run returns late. */
    private fun end(run: Run) {
        try { run.engine.stop() } catch (e: Throwable) { Log.w(TAG, "stop failed: ${e.javaClass.simpleName}") }
        try { synchronized(lock) { run.audio }?.close() } catch (_: Throwable) { }
        synchronized(lock) {
            run.closed = true
            if (run.returned) overLocked()
        }
        update()
    }

    private fun overLocked() { run = null; lock.notifyAll() }

    private fun ended(ended: Run, error: String) {
        var failed = false
        synchronized(lock) {
            ended.returned = true
            endCallLocked(ended, null, error)   // normally its end has come before this; a run that died in its call says nothing more
            if (ended.stopping && !ended.closed) return
            if (!ended.stopping) {
                Log.w(TAG, "listening ended: ${error.ifEmpty { "no reason" }}")
                val since = ended.listeningSince
                if (since != 0L && SystemClock.elapsedRealtime() - since >= steadyMs) failures = 0
                if (error == AUDIO_STOPPED && failures < MAX_RETRIES) { failures++; retryLater() }
                else { disarmLocked(true); failed = true }
            }
            overLocked()
        }
        if (failed) main.post { postResumeNotice() }
        update()
    }

    /** With [lock] held. */
    private fun retryLater() {
        val mine = Any()
        retry = mine
        main.postDelayed({ if (synchronized(lock) { (retry === mine).also { if (it) retry = null } }) update() }, retryDelayMs)
    }

    /** Every event of a run arrives here, on its worker. The ones of the call itself go on to [CallSession]. */
    private fun event(source: Run, json: String) {
        val event = try { JSONObject(json) } catch (_: Exception) { return }
        var ofCall = false
        synchronized(lock) {
            if (run !== source || source.stopping) return
            when (event.optString("type")) {
                "listening" -> {
                    endCallLocked(source, null, null)
                    source.ready = true; gaveUp = false
                    if (source.listeningSince == 0L) source.listeningSince = SystemClock.elapsedRealtime()
                }
                "wake" -> {
                    endCallLocked(source, null, null)
                    source.ready = false
                    source.inCall = CallSession.beginWakeCall(app, source.audio)
                    if (!source.inCall) source.outdated = true   // another call came first, so this one has to end: with its run
                }
                "call_ended" -> endCallLocked(source, event.optString("reason"), null)
                "call_failed" -> endCallLocked(source, null, event.optString("error"), event.optString("code"))
                else -> { if (!source.inCall) return; ofCall = true }
            }
        }
        // Not under the lock, because it asks the speaker. A run's events come one by one, so the call's end cannot overtake it.
        if (ofCall) CallSession.onEngineEvent(json) else update()
    }

    /** With [lock] held. The run's call is over, if it has one. */
    private fun endCallLocked(run: Run, reason: String?, error: String?, code: String? = null) {
        if (!run.inCall) return
        run.inCall = false
        CallSession.endWakeCall(reason, error, code)
    }

    private fun options(): String {
        val fullDuplex = try { AppSettings.read(app).optBoolean("call_full_duplex", false) } catch (_: Exception) { false }
        return JSONObject().put("sensitivity", sensitivity(app)).put("full_duplex", fullDuplex).toString()
    }

    private fun failure(name: String) = JSONObject().put("ok", false).put("error", name)

    private fun worker(name: String, block: () -> Unit) { Thread(block, name).start() }

    // ---- What follows a change, on the main thread ----

    internal val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = update()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = update()
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = update()
    }

    private val watch = object : Runnable {
        override fun run() { if (signAllowed(app)) main.postDelayed(this, watchMs) else stop() }
    }

    /** A call began or ended, so the TV's sign may come or go, and who waits in [awaitReleased] for a call may give up. */
    internal fun callChanged() {
        synchronized(lock) { lock.notifyAll() }
        changed()
    }

    /** A call screen in front that shows a call is the sign itself. Once the call is over it is not, though it may stay a moment. */
    private fun callOnScreen(): Boolean = CallSession.isLive() && GadgetApplication.visibleActivity.get() is CallActivity

    /** Level-triggered: the posted block reads the state when it runs, so a stale change cannot undo a newer one. */
    private fun changed() {
        main.post {
            watchWhileArmed()
            GadgetService.wakeSignChanged()
            if (!WakeBadge.show(app, Hardware.isTv(app) && sign() == Sign.LISTENING && !callOnScreen())) stop()
            observers.forEach { it() }
        }
    }

    private fun watchWhileArmed() {
        val on = isArmed()
        if (on == watching) return
        watching = on
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (on) {
            audio?.registerAudioDeviceCallback(deviceCallback, main)
            app.registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) })
            main.postDelayed(watch, watchMs)
            update()   // what changed before these were registered
        } else {
            audio?.unregisterAudioDeviceCallback(deviceCallback)
            app.unregisterReceiver(screenReceiver)
            main.removeCallbacks(watch)
        }
    }
}
