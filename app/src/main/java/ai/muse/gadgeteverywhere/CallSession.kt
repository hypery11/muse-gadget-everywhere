package ai.muse.gadgeteverywhere

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.chaquo.python.Python
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** Python calls [onEvent] with one JSON event at a time (state, response, transcript, transcript_done, working, flushed; in a video call state and video). */
fun interface CallListener { fun onEvent(json: String) }

/** Runs one call to the end. Tests swap in a fake so nothing connects to Muse. */
interface CallEngine {
    /** Blocks until the call ends; returns {"ok":true,"reason":r} or {"ok":false,"error":e}. Worker thread only. */
    fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject
    /** As [run], for a video call: Muse's picture goes to [video], which the engine writes to and never closes. */
    fun runVideo(audio: CallAudio, video: CallVideo, listener: CallListener, optionsJson: String): JSONObject
    /** Ask the running call to end; true once the engine took the request. Never call from the main thread. */
    fun hangUp(): Boolean
}

object PythonCallEngine : CallEngine {
    private fun voice() = Python.getInstance().getModule("androidtv.voice")

    override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
        Startup.ensurePython(GadgetApplication.app)
        return JSONObject(voice().callAttr("start", audio, listener, optionsJson).toString())
    }

    override fun runVideo(audio: CallAudio, video: CallVideo, listener: CallListener, optionsJson: String): JSONObject {
        Startup.ensurePython(GadgetApplication.app)
        return JSONObject(voice().callAttr("start_video", audio, video, listener, optionsJson).toString())
    }

    /** Also ends a call that Hey Muse started, which never went through [run]. Until Python is up there is nothing to stop, and it must not be started. */
    override fun hangUp(): Boolean {
        if (!Python.isStarted()) return false
        return try { voice().callAttr("hang_up").toBoolean() } catch (_: Exception) { false }
    }
}

/**
 * The call, held outside any Activity so a rotation or a recreated screen does not end it.
 * There is one call at a time, until its engine is done with it: [start] and [beginWakeCall] claim it, and the second is refused.
 *
 * A manual call runs on a worker of its own with its own CallAudio. Hey Muse is paused from the claim until that CallAudio is
 * closed. A call that Hey Muse started runs inside the listening run, on its worker and its microphone: [WakeWord] hands over its
 * start, its events and its end, and a hang-up only asks the engine to end the call, so listening goes on afterwards.
 *
 * A video call is a manual call with a [picture] as well. The worker makes it first and closes it last, whatever happens in
 * between; the call screen in front only puts its surface on it and takes it off again.
 *
 * [state]: idle, then for each call connecting, listening / thinking / speaking in any order, ended. A video call stays at
 * listening, because Muse does not tell more of it. A hang-up shows as ended at once, while [isActive] stays true until the
 * engine is done.
 *
 * Nothing that can wait, such as the engine, the audio or the picture, is called while [lock] is held.
 */
object CallSession {
    const val MANUAL = "manual"
    const val WAKE = "wake"
    /**
     * How long a manual call waits, as connecting, for Hey Muse to let go of the microphone and of Python. The press that opens the
     * app and reaches Call also starts Hey Muse, and on a slow TV Python then loads its module for seconds, which nothing can interrupt.
     */
    @Volatile internal var releaseMs = 10_000L

    @Volatile var engine: CallEngine = PythonCallEngine
    @Volatile var audioFactory: (Context) -> CallAudio = { CallAudio(it) }
    @Volatile var videoFactory: (Context) -> CallVideo = { CallVideo(it) }
    /** Whether video calls work on this device, which is whether Opus loads: the answer behind [videoStatus]. */
    @Volatile var videoCheck: () -> JSONObject = { EngineStatus.fromPython("opus_status") }
        set(value) { field = value; videoStatus = EngineStatus(value) { changed() } }
    @Volatile var permissionCheck: (Context) -> Boolean =
        { it.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED }

    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<() -> Unit>()

    /** The observers hear of its answer, too. */
    @Volatile internal var videoStatus = EngineStatus(videoCheck) { changed() }; private set

    @Volatile var state: String = "idle"; private set
    @Volatile var endMessage: String? = null; private set
    /** hung_up, remote_end, remote_stop, idle_timeout, overall_timeout, no_speech, capture_backlog, a local reason from [hangUp], no_mic (start refused), or "error". */
    @Volatile var endReason: String? = null; private set
    @Volatile var transcript: String = ""; private set
    /** Who started this call, or the last one: [MANUAL] or [WAKE]. */
    @Volatile var origin: String = MANUAL; private set
    /** Whether this call, or the last one, is a video call. Hey Muse starts only voice calls. */
    @Volatile var isVideo = false; private set
    /** Where this video call shows Muse's picture: there from shortly after the start, also while the call still waits for the microphone, until the engine is done. */
    @Volatile var picture: CallVideo? = null; private set
    /** How many pieces of video Muse has sent in this call, or the last one. Together with the picture's own count it tells who failed when nothing shows. */
    @Volatile var videoFrames = 0; private set
    /** When the call ended for the user (elapsedRealtime): with a hang-up, not when the engine was done after it. */
    @Volatile var endedAt = 0L; private set
    /** How long a TV may take to show the call screen after a wake. Up to Android 9 the system can hold it back for about 5 s after Home was pressed. */
    @Volatile internal var screenWaitMs = 8000L

    // All below guarded by lock.
    private var runActive = false
    private var generation = 0
    private var ready = false
    private var working = false
    private var localReason: String? = null
    private var audio: CallAudio? = null
    private var appContext: Context? = null
    private var poller: Thread? = null
    private val responses = LinkedHashMap<String, StringBuilder>()

    /** Ends the call when an input goes away and no microphone is left. Registered for the length of a call. */
    internal val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val app = synchronized(lock) { if (runActive) appContext else null } ?: return
            if (!Hardware.micAvailable(app)) hangUp("mic_lost")
        }
    }
    private var watching = false

    /** True while a call runs and nobody has hung up; the device watch and the service's microphone state follow it. */
    internal fun isLive(): Boolean = synchronized(lock) { runActive && localReason == null }

    /** Level-triggered: the posted block reads the state when it runs, so a stale "off" cannot undo a newer call. */
    private fun watchDevices(app: Context) {
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        main.post {
            val on = isLive()
            if (on == watching) return@post
            watching = on
            if (on) audio.registerAudioDeviceCallback(deviceCallback, main) else audio.unregisterAudioDeviceCallback(deviceCallback)
        }
    }

    fun observe(listener: () -> Unit) { observers.add(listener) }
    fun unobserve(listener: () -> Unit) { observers.remove(listener) }

    /** Microphone level of the running call, 0 to 1. */
    fun level(): Float = synchronized(lock) { if (localReason == null) audio else null }?.level() ?: 0f

    fun isActive(): Boolean = synchronized(lock) { runActive }

    private fun changed() { main.post { observers.forEach { it() } } }

    /** A call began or ended: the screens, the device watch, the service's notification and the TV's sign follow. */
    private fun liveChanged(app: Context) {
        changed()
        watchDevices(app)
        GadgetService.callStateChanged()
        WakeWord.callChanged()
    }

    /** Takes the one place for a call; null while another call has it. */
    private fun claim(app: Context, from: String, microphone: CallAudio?, video: Boolean): Int? = synchronized(lock) {
        if (runActive) return null
        runActive = true
        origin = from
        isVideo = video; videoFrames = 0
        appContext = app
        ready = false; working = false; localReason = null; audio = microphone
        responses.clear()
        transcript = ""; endMessage = null; endReason = null
        state = "connecting"
        ++generation
    }

    /**
     * Start a voice call, or a video call with [video]. False when one is in progress (or its engine run has not finished),
     * the microphone is not allowed, or there is none by the rule every voice entry uses ([Hardware.micAvailable]): then the
     * call ends before it begins, with the needs-a-microphone text as its message.
     */
    fun start(context: Context, video: Boolean = false): Boolean {
        val app = context.applicationContext
        if (!permissionCheck(app)) return false
        if (!Hardware.micAvailable(app)) {
            synchronized(lock) {
                if (runActive) return false
                endReason = "no_mic"
                endMessage = app.getString(R.string.chat_call_needs_mic)
                state = "ended"
            }
            changed()
            return false
        }
        val fullDuplex = try { AppSettings.read(app).optBoolean("call_full_duplex", false) } catch (_: Exception) { false }
        val options = JSONObject().put("full_duplex", fullDuplex).toString()
        val token = claim(app, MANUAL, null, video) ?: return false
        WakeWord.pause(WakeWord.CALL)   // a wake that is heard from now on loses
        liveChanged(app)
        Thread({ runCall(app, options, token, video) }, "muse-call").start()
        return true
    }

    /**
     * Hey Muse heard its words: the call it starts is this session's call until [endWakeCall]. [audio] is the open microphone,
     * and the call's speaker. False while there is another call, also one that is only starting: then this one must not go on.
     * Like [onEngineEvent] and [endWakeCall] only for [WakeWord], which calls the three one after the other.
     */
    fun beginWakeCall(context: Context, audio: CallAudio? = null): Boolean {
        val app = context.applicationContext
        val token = claim(app, WAKE, audio, false) ?: return false
        startPoller(token)
        liveChanged(app)
        if (Hardware.isTv(app)) main.post { showOnTv(app, token) }
        return true
    }

    /** One event of the call that Hey Muse started. Without such a call it does nothing. */
    fun onEngineEvent(json: String) { handle(json, wakeToken() ?: return) }

    /** The engine is done with the call that Hey Muse started: [error] when it failed, otherwise [reason]. Only the first end counts. */
    fun endWakeCall(reason: String?, error: String?) {
        val token = wakeToken() ?: return
        val app = synchronized(lock) { appContext } ?: return
        finish(app, if (error != null) JSONObject().put("ok", false).put("error", error) else JSONObject().put("ok", true).put("reason", reason), token)
    }

    private fun wakeToken(): Int? = synchronized(lock) { if (runActive && origin == WAKE) generation else null }

    /** A TV shows no notification, so a call there needs its screen: it opens by itself, and without it the call is hung up. A call that has failed by now is shown too, to say why. */
    private fun showOnTv(app: Context, token: Int) {
        if (synchronized(lock) { token != generation || localReason != null }) return
        CallActivity.showForWake(app)
        main.postDelayed({ if (!CallActivity.isShowing()) hangUp("no_screen", token) }, screenWaitMs)
    }

    /**
     * End the call now. Returns at once: the reason and the "ended" state are recorded here, and the
     * microphone is released and the engine asked to stop on other threads. The first local reason wins.
     * Hey Muse's microphone stays open: it listens again after its call.
     */
    fun hangUp(reason: String = "hung_up") = hangUp(reason, null)

    /** [token]: only if this is still that call. */
    private fun hangUp(reason: String, token: Int?) {
        val a: CallAudio?
        val app: Context
        synchronized(lock) {
            if (!runActive || localReason != null || token != null && token != generation) return
            localReason = reason
            a = if (origin == WAKE) null else audio
            app = appContext ?: return
            endReason = reason
            endMessage = messageFor(app, reason)
            endedAt = SystemClock.elapsedRealtime()
            state = "ended"
        }
        liveChanged(app)
        // close() releases the microphone first; it can take a moment joining the audio threads.
        if (a != null) Thread({ try { a.close() } catch (_: Throwable) { } }, "muse-call-close").start()
    }

    private fun startPoller(token: Int) {
        val poll = Thread({ pollLoop(token) }, "muse-call-poll").apply { isDaemon = true }
        synchronized(lock) { poller = poll }
        poll.start()
    }

    private fun runCall(app: Context, options: String, token: Int, video: Boolean) {
        startPoller(token)
        var result: JSONObject? = null
        var a: CallAudio? = null
        var v: CallVideo? = null
        val noAudio = JSONObject().put("ok", false).put("error", app.getString(R.string.call_audio_failed))
        try {
            if (video) {
                v = videoFactory(app)
                v.onChange = { changed() }   // set here and nowhere else, so no screen can take it from another
                picture = v
                changed()
            }
            // Until Hey Muse's run has returned, its microphone may be open and Python refuses another call.
            if (!WakeWord.awaitReleased(releaseMs) { synchronized(lock) { localReason != null } }) result = noAudio
            else {
                a = audioFactory(app)
                val skip = synchronized(lock) { audio = a; localReason != null }
                if (skip) { a.close() }
                else if (!a.start()) { result = noAudio }
                else if (synchronized(lock) { localReason != null }) { /* hung up while the audio started */ }
                else {
                    val listener = CallListener { handle(it, token) }
                    result = if (v == null) engine.run(a, listener, options) else engine.runVideo(a, v, listener, options)
                }
            }
        } catch (e: Throwable) {
            android.util.Log.w("CallSession", "call failed: ${e.javaClass.simpleName}")   // the class name only, never its message
            result = JSONObject().put("ok", false)
                .put("error", ErrorText.GENERIC)   // never the exception's class name
        } finally {
            try { a?.close() } catch (_: Throwable) { }
            try { v?.close() } catch (_: Throwable) { }
        }
        WakeWord.resume(WakeWord.CALL)   // before finish: the pause of a call that is dialled right after this one must come later
        finish(app, result, token)
    }

    private fun finish(app: Context, result: JSONObject?, token: Int) {
        synchronized(lock) {
            if (token != generation) return
            val local = localReason
            val reason: String
            val message: String
            if (local != null) {
                reason = local; message = messageFor(app, local)
            } else if (result != null && result.optBoolean("ok")) {
                reason = result.optString("reason", "hung_up").ifEmpty { "hung_up" }
                message = messageFor(app, reason)
            } else {
                val error = ErrorText.safe(app, result?.optString("error"))
                reason = "error"
                message = if (error == "Not connected to Muse") "$error. ${app.getString(R.string.call_start_service_hint)}" else error
            }
            endReason = reason
            endMessage = message
            if (local == null) endedAt = SystemClock.elapsedRealtime()
            state = "ended"
            runActive = false
            audio = null; picture = null
            poller?.interrupt(); poller = null
        }
        liveChanged(app)
    }

    private fun messageFor(app: Context, reason: String): String = app.getString(when (reason) {
        "remote_end", "remote_stop" -> R.string.call_end_remote
        "idle_timeout" -> R.string.call_end_idle
        "overall_timeout" -> R.string.call_end_limit
        "no_speech" -> R.string.call_end_no_speech
        "mic_lost" -> R.string.call_end_mic_lost
        "service_stopped" -> R.string.call_end_service_stopped
        else -> R.string.call_state_ended
    })

    private fun handle(json: String, token: Int) {
        val e = try { JSONObject(json) } catch (_: Exception) { return }
        if (e.optString("type") == "video") {
            // Also after a hang-up: the last count comes when the engine ends the call.
            synchronized(lock) { if (token == generation && runActive) videoFrames = e.optInt("frames") }
            return
        }
        val pending = pendingPlayback()
        synchronized(lock) {
            if (token != generation || !runActive || localReason != null) return
            when (e.optString("type")) {
                "state" -> if (e.optString("state") == "ready") ready = true
                "response" -> responses.getOrPut(e.optString("response_id")) { StringBuilder() }
                "transcript" -> responses.getOrPut(e.optString("response_id")) { StringBuilder() }.append(e.optString("text"))
                "transcript_done" -> responses[e.optString("response_id")] = StringBuilder(e.optString("text"))
                "working" -> working = e.optBoolean("working")
                else -> return
            }
            transcript = responses.values.map { it.toString().trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
            state = derive(pending)
        }
        changed()
    }

    /** What the speaker still has to play. Never ask with [lock] held: the audio service can hang, and the screens and [WakeWord] take that lock. */
    private fun pendingPlayback(): Int = synchronized(lock) { if (localReason == null) audio else null }?.pendingPlayback() ?: 0

    private fun derive(pending: Int): String = when {
        !ready -> "connecting"
        isVideo -> "listening"   // Muse's sound never pauses in a video call, so what is played says nothing
        pending > 0 -> "speaking"
        working -> "thinking"
        else -> "listening"
    }

    /** Every 100 ms: derive speaking from playback; once a hang-up is recorded, send it to the engine until it is accepted. */
    private fun pollLoop(token: Int) {
        var delivered = false
        try {
            while (true) {
                Thread.sleep(100)
                val pending = pendingPlayback()
                val update: Boolean
                synchronized(lock) {
                    if (token != generation || !runActive) return
                    val next = if (localReason != null) state else derive(pending)
                    update = next != state
                    state = next
                }
                if (update) changed()
                if (!delivered) {
                    val send = synchronized(lock) { token == generation && runActive && localReason != null }
                    if (send) delivered = try { engine.hangUp() } catch (_: Exception) { false }
                }
            }
        } catch (_: InterruptedException) { }
    }
}

/**
 * Whether something native works on this device: {"ok":bool,"error":class name or ""}. [ask] loads it, and may have to start
 * Python first, so it is asked once and never on the main thread. [changed] is called when the answer is there.
 */
internal class EngineStatus(private val ask: () -> JSONObject, private val changed: () -> Unit) {
    @Volatile private var answer: JSONObject? = null

    /** False until the answer is there, too. */
    val ok: Boolean get() = answer?.optBoolean("ok") == true

    /** The answer, asked for if nobody has yet; whoever comes meanwhile waits for the same one. Worker threads only. */
    fun check(): JSONObject {
        answer?.let { return it }
        synchronized(this) {
            answer?.let { return it }
            answer = try { ask() } catch (e: Throwable) { JSONObject().put("ok", false).put("error", e.javaClass.simpleName) }
        }
        changed()
        return answer!!
    }

    /** Asks off the main thread, unless the answer is there. */
    fun load() {
        if (answer == null) Thread({ check() }, "muse-status").start()
    }

    companion object {
        /** [function] of androidtv.natives. */
        fun fromPython(function: String): JSONObject {
            Startup.ensurePython(GadgetApplication.app)
            val status = Python.getInstance().getModule("androidtv.natives").callAttr(function)
            return JSONObject().put("ok", status.callAttr("get", "ok").toBoolean()).put("error", status.callAttr("get", "error").toString())
        }
    }
}
