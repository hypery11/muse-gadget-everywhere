package ai.muse.gadgeteverywhere

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.chaquo.python.Python
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** Python calls [onEvent] with one JSON event at a time (state, response, transcript, transcript_done, working, flushed). */
fun interface CallListener { fun onEvent(json: String) }

/** Runs one call to the end. Tests swap in a fake so nothing connects to Muse. */
interface CallEngine {
    /** Blocks until the call ends; returns {"ok":true,"reason":r} or {"ok":false,"error":e}. Worker thread only. */
    fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject
    /** Ask the running call to end; true once the engine took the request. Never call from the main thread. */
    fun hangUp(): Boolean
}

object PythonCallEngine : CallEngine {
    private fun voice() = Python.getInstance().getModule("androidtv.voice")

    /** Set once Python is up (inside [run]); until then there is nothing to stop and Python must not be touched. */
    @Volatile private var started = false

    override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
        Startup.ensurePython(GadgetApplication.app)
        started = true
        return JSONObject(voice().callAttr("start", audio, listener, optionsJson).toString())
    }

    override fun hangUp(): Boolean {
        if (!started) return false
        return try { voice().callAttr("hang_up").toBoolean() } catch (_: Exception) { false }
    }
}

/**
 * The call, held outside any Activity so a rotation or a recreated screen does not end it.
 * Only one engine run exists at a time: [start] refuses while a previous run is still on its worker.
 */
object CallSession {
    @Volatile var engine: CallEngine = PythonCallEngine
    @Volatile var audioFactory: (Context) -> CallAudio = { CallAudio(it) }
    @Volatile var permissionCheck: (Context) -> Boolean =
        { it.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED }

    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var state: String = "idle"; private set
    @Volatile var endMessage: String? = null; private set
    /** hung_up, remote_end, remote_stop, idle_timeout, overall_timeout, a local reason from [hangUp], no_mic (start refused), or "error". */
    @Volatile var endReason: String? = null; private set
    @Volatile var transcript: String = ""; private set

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
    fun level(): Float = synchronized(lock) { audio }?.level() ?: 0f

    fun isActive(): Boolean = synchronized(lock) { runActive }

    private fun changed() { main.post { observers.forEach { it() } } }

    /**
     * Start a call. False when one is in progress (or its engine run has not finished), the microphone is not allowed, or
     * there is none by the rule every voice entry uses ([Hardware.micAvailable]): then the call ends before it begins, with
     * the needs-a-microphone text as its message.
     */
    fun start(context: Context): Boolean {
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
        val token: Int
        synchronized(lock) {
            if (runActive) return false
            runActive = true
            token = ++generation
            appContext = app
            ready = false; working = false; localReason = null; audio = null
            responses.clear()
            transcript = ""; endMessage = null; endReason = null
            state = "connecting"
        }
        changed()
        watchDevices(app)
        GadgetService.callStateChanged()
        Thread({ runCall(app, options, token) }, "muse-call").start()
        return true
    }

    /**
     * End the call now. Returns at once: the reason and the "ended" state are recorded here, and the
     * microphone is released and the engine asked to stop on other threads. The first local reason wins.
     */
    fun hangUp(reason: String = "hung_up") {
        val a: CallAudio?
        val app: Context
        synchronized(lock) {
            if (!runActive || localReason != null) return
            localReason = reason
            a = audio
            app = appContext ?: return
            endReason = reason
            endMessage = messageFor(app, reason)
            state = "ended"
        }
        changed()
        watchDevices(app)
        GadgetService.callStateChanged()
        // close() releases the microphone first; it can take a moment joining the audio threads.
        if (a != null) Thread({ try { a.close() } catch (_: Throwable) { } }, "muse-call-close").start()
    }

    private fun runCall(app: Context, options: String, token: Int) {
        val poll = Thread({ pollLoop(token) }, "muse-call-poll").apply { isDaemon = true }
        synchronized(lock) { poller = poll }
        poll.start()
        var result: JSONObject? = null
        var a: CallAudio? = null
        try {
            a = audioFactory(app)
            val skip = synchronized(lock) { audio = a; localReason != null }
            if (skip) { a.close() }
            else if (!a.start()) { result = JSONObject().put("ok", false).put("error", app.getString(R.string.call_audio_failed)) }
            else if (synchronized(lock) { localReason != null }) { /* hung up while the audio started */ }
            else result = engine.run(a, CallListener { handle(it, token) }, options)
        } catch (e: Throwable) {
            android.util.Log.w("CallSession", "call failed: ${e.javaClass.simpleName}")   // the class name only, never its message
            result = JSONObject().put("ok", false)
                .put("error", ErrorText.GENERIC)   // never the exception's class name
        } finally {
            try { a?.close() } catch (_: Throwable) { }
        }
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
            state = "ended"
            runActive = false
            audio = null
            poller?.interrupt(); poller = null
        }
        changed()
        watchDevices(app)
        GadgetService.callStateChanged()
    }

    private fun messageFor(app: Context, reason: String): String = app.getString(when (reason) {
        "remote_end", "remote_stop" -> R.string.call_end_remote
        "idle_timeout" -> R.string.call_end_idle
        "overall_timeout" -> R.string.call_end_limit
        "mic_lost" -> R.string.call_end_mic_lost
        "service_stopped" -> R.string.call_end_service_stopped
        else -> R.string.call_state_ended
    })

    private fun handle(json: String, token: Int) {
        val e = try { JSONObject(json) } catch (_: Exception) { return }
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
            state = derive(audio?.pendingPlayback() ?: 0)
        }
        changed()
    }

    private fun derive(pending: Int): String = when {
        !ready -> "connecting"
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
                val update: Boolean
                synchronized(lock) {
                    if (token != generation || !runActive) return
                    val next = if (localReason != null) state else derive(audio?.pendingPlayback() ?: 0)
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
