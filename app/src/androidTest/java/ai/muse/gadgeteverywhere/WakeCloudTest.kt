package ai.muse.gadgeteverywhere

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sqrt

/**
 * Hey Muse against the real Muse, only with `-e cloud true` on a paired device. The speech comes from a WAV and goes straight
 * to Python's wake flow, so a device without a microphone can run this, and no setting is read or written. Apart from the wake
 * word itself, what is spoken starts with "gadget test". Messages and logs (tag WakeCloudTest) carry event names, class names,
 * counts and seconds only.
 */
@RunWith(AndroidJUnit4::class)
class WakeCloudTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cleanup = mutableListOf<File>()

    @After fun deleteFiles() = cleanup.forEach { it.delete() }

    private fun module(name: String) = Python.getInstance().getModule(name)

    @Test fun wavWakeStartsARealCall() {
        Cloud.optedIn()
        val speech = Cloud.speech("Hey Muse", "gadget test, please answer with the single word blue").also { cleanup += it }
        assumeFalse("the wake word model does not recognise the voice of $PICO", TestSpeech.lastEngine == PICO)
        val call = Cloud.whileConnected { EndWatch("voice_call", "VoiceCall").use { wakeCall(speech, it) } }
        Log.i(TAG, call.toString())
        call.problem()?.let { fail("$it; $call") }
    }

    private fun wakeCall(speech: File, end: EndWatch): WakeCall {
        val wake = module("androidtv.wake")
        val voice = module("androidtv.voice")
        val microphone = SpeechOnCue(speech)
        val events = CallEvents { if (it == "listening") microphone.speak() }
        val audio = CallAudio(context, microphone)
        val measured = MeasuredAudio(audio)
        var run: PythonRun? = null
        try {
            assertTrue("the call audio did not start", audio.startListening())
            run = PythonRun(CALL_LIMIT_S) { wake.callAttr("run", measured, events, "{}").toString() }
            fun over() = events.ended != null || events.failed != null
            run.until(60) { "listening" in events.steps }
            run.until(30) { "wake" in events.steps }
            run.until(60) { "ready" in events.steps || over() }
            if ("ready" in events.steps) {
                // The whole answer: something was said, and nothing more came for a moment.
                run.until(60) { over() || events.words > 0 && measured.played.loudest > WakeCall.SILENCE && measured.quietFor(1500) }
                voice.callAttr("hang_up")
                run.until(30) { over() }
            }
        } finally {
            run?.end { wake.callAttr("stop").toBoolean() }
            audio.close()
        }
        return WakeCall(events.steps.toList(), events.failed, events.ended, events.words, measured.played.loudest, audio.playbackBytes,
            run?.outcome, end.unconfirmed)
    }

    /** On a paired device a false wake would call Muse: this hangs up at the wake, before anything is sent, and fails. */
    @Test fun negativeWavNeverWakes() {
        Cloud.optedIn()
        val speech = Cloud.speech("gadget test, this is a long and ordinary sentence about the weather, the news and what to cook for dinner",
            atLeastS = NEGATIVE_S).also { cleanup += it }
        Startup.ensurePython(context)
        val wake = module("androidtv.wake")
        val voice = module("androidtv.voice")
        val length = Wav.read(speech.readBytes()).let { (rate, samples) -> samples.size.toDouble() / rate }
        val microphone = SpeechOnCue(speech)
        val events = CallEvents {
            when (it) {
                "listening" -> microphone.speak()
                "wake" -> voice.callAttr("hang_up")
            }
        }
        val audio = CallAudio(context, microphone)
        val measured = MeasuredAudio(audio)
        var run: PythonRun? = null
        var stillListening = false
        try {
            assertTrue("the call audio did not start", audio.startListening())
            run = PythonRun(CALL_LIMIT_S) { wake.callAttr("run", measured, events, "{}").toString() }
            run.until(60) { "listening" in events.steps }
            run.until(length.toInt() + 2) { "wake" in events.steps }
            stillListening = wake.callAttr("listening").toBoolean()
        } finally {
            run?.end { wake.callAttr("stop").toBoolean() }
            audio.close()
        }
        val quiet = NoWake(events.steps.toList(), stillListening, length, measured.heard.seconds, measured.heard.loudSeconds, run?.outcome)
        Log.i(TAG, quiet.toString())
        quiet.problem()?.let { fail("$it; $quiet") }
    }

    private companion object {
        const val TAG = "WakeCloudTest"
        const val PICO = "com.svox.pico"
        const val NEGATIVE_S = 30
        /** All waits for one run together. The audio and the run end after that, whatever happened. */
        const val CALL_LIMIT_S = 240
    }
}

/** What a wake call came to. */
internal data class WakeCall(
    val steps: List<String>, val failed: String?, val ended: String?, val words: Int,
    val loudest: Int, val playedBytes: Long, val outcome: String?, val unconfirmed: String?,
) {
    /** The first thing that went wrong, or null. */
    fun problem(): String? = when {
        "listening" !in steps -> "Hey Muse never listened"
        "wake" !in steps -> "the spoken Hey Muse did not wake it"
        unconfirmed != null -> EndWatch.UNCONFIRMED
        failed != null -> "the call failed"
        "ready" !in steps -> "the call was never ready"
        steps.filter { it in ORDER }.take(ORDER.size) != ORDER -> "the events came in another order"
        loudest <= SILENCE -> "the answer is silent"
        playedBytes < ENOUGH_BYTES -> "hardly anything was played"
        words == 0 -> "the transcript is empty"
        // Only the end of the whole run says "stopped" about a call.
        ended == null || ended == "stopped" -> "the call did not end after the hang-up"
        ended !in CallEvents.GOOD_ENDS -> "the call ended by itself"
        outcome != "stopped" -> "the run did not end as stopped"
        else -> null
    }

    companion object {
        val ORDER = listOf("listening", "wake", "ready")
        /** RMS of 16-bit samples. Up to here it is noise: that is where upstream's calls draw the line too. */
        const val SILENCE = 300
        /** A quarter of a second at 24 kHz. */
        const val ENOUGH_BYTES = 12_000L
    }
}

/** What listening to speech without the wake word came to. */
internal data class NoWake(
    val steps: List<String>, val stillListening: Boolean, val speechS: Double, val heardS: Double, val loudS: Double, val outcome: String?,
) {
    fun problem(): String? = when {
        "listening" !in steps -> "Hey Muse never listened"
        "wake" in steps -> "speech without the wake word woke it"
        !stillListening -> "it stopped listening before the speech was over"
        heardS < speechS -> "it heard only a part of the speech"
        loudS < speechS / 2 -> "what it heard was silent"
        outcome != "stopped" -> "the run did not end as stopped"
        else -> null
    }
}

/** What Python tells about a call, without its content: the steps in their order, and counts. [onStep] runs on Python's thread. */
internal class CallEvents(private val onStep: (String) -> Unit = {}) : CallListener {
    /** listening, wake, connecting and ready, as they came. */
    val steps = CopyOnWriteArrayList<String>()
    /** Transcript events with something in them. */
    @Volatile var words = 0; private set
    /** The access units Muse has sent in a video call. */
    @Volatile var frames = 0; private set
    @Volatile var ended: String? = null; private set
    /** A fixed text of the app, at most with a class name in it. */
    @Volatile var failed: String? = null; private set

    override fun onEvent(json: String) {
        val event = JSONObject(json)
        when (val type = event.optString("type")) {
            "listening", "wake" -> step(type)
            "state" -> step(event.optString("state"))
            "transcript", "transcript_done" -> if (event.optString("text").isNotBlank()) words++
            "video" -> frames = event.optInt("frames")
            "call_ended" -> ended = event.optString("reason")
            "call_failed" -> failed = event.optString("error")
        }
    }

    private fun step(name: String) { steps += name; onStep(name) }

    companion object {
        /** The test hung up, or Muse did. */
        val GOOD_ENDS = setOf("hung_up", "remote_stop", "remote_end")
    }
}

/**
 * Tells whether Muse confirmed the end of a call. If it did not, it may still hold the call open; after a hang-up the app says
 * "hung up" all the same, as it should, and upstream only logs it. This listens to that log, from now until [close]. The call is
 * upstream's class [name] in musegadget.[module].
 */
internal class EndWatch(module: String, name: String) : AutoCloseable {
    private val watch = Python.getInstance().builtins.let {
        val scope = it.callAttr("dict")
        it.callAttr("exec", SOURCE, scope)
        scope.callAttr("get", "Watch").call(module, name)
    }

    /** The class name of what went wrong with the end, or null. */
    val unconfirmed: String? get() = watch["unconfirmed"]?.toString()

    override fun close() { watch.callAttr("stop") }

    companion object {
        const val UNCONFIRMED = "Muse did not confirm the end of the call and may still hold it open"
        private const val SOURCE = """
import importlib
import logging

from androidtv import natives  # first, so that upstream's rtc finds the app's libopus

TEXT = "cleanup failed"


class Watch(logging.Handler):
    unconfirmed = None

    def __init__(self, module, name):
        super().__init__()
        self.module = importlib.import_module("musegadget." + module)
        texts = getattr(self.module, name).run.__code__.co_consts
        assert any(TEXT in str(text) for text in texts), "upstream logs a failed end in other words now"
        self.module.log.addHandler(self)

    def emit(self, record):
        if TEXT in str(record.msg):
            self.unconfirmed = str(record.args[0])

    def stop(self):
        self.module.log.removeHandler(self)
"""
    }
}

/** Silence until [speak], then the speech once, then silence: loading Python's side can take longer than the speech lasts. */
internal class SpeechOnCue(speech: File) : CaptureSource {
    private val speech = WavCapture(speech)
    @Volatile private var cued = false
    @Volatile private var running = false
    private var speaking = false
    override val sampleRate = 24000

    fun speak() { cued = true }

    override fun start(): Boolean { running = true; return true }

    override fun read(into: ShortArray): Int {
        if (!running) return -1
        if (cued && !speaking) speaking = speech.start()
        if (speaking) return speech.read(into)
        Thread.sleep(into.size * 1000L / sampleRate)
        into.fill(0)
        return into.size
    }

    override fun stop() { running = false; speech.stop() }
}

/** How loud 24 kHz PCM16 is, without keeping it. Half a second at a time; one that is not full yet counts as filled up with silence. */
internal class Loudness {
    private var squares = 0.0
    private var filled = 0
    private var samples = 0L
    private var loudBlocks = 0
    private var top = 0.0

    @get:Synchronized val seconds get() = samples / 24000.0
    /** The half seconds above [WakeCall.SILENCE]. */
    @get:Synchronized val loudSeconds get() = loudBlocks / 2.0
    /** RMS of the loudest half second. */
    @get:Synchronized val loudest get() = top.toInt()

    @Synchronized fun add(pcm: ByteArray) {
        for (i in 0 until pcm.size / 2) {
            val sample = (pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xff)
            squares += sample.toDouble() * sample
            samples++
            if (++filled == BLOCK) {
                val rms = sqrt(squares / BLOCK)
                if (rms > WakeCall.SILENCE) loudBlocks++
                top = maxOf(top, rms)
                squares = 0.0
                filled = 0
            }
        }
        top = maxOf(top, sqrt(squares / BLOCK))
    }

    private companion object { const val BLOCK = 12000 }
}

/** CallAudio as Python uses it, measuring what Python hears and what the speaker takes. */
internal class MeasuredAudio(private val audio: CallAudio) {
    val heard = Loudness()
    val played = Loudness()
    @Volatile private var lastWrite = 0L

    /** Everything was played, and nothing new came for [millis]. */
    fun quietFor(millis: Long) = audio.pendingPlayback() == 0 && SystemClock.elapsedRealtime() - lastWrite > millis

    fun readFrame(): ByteArray? = audio.readFrame()?.also { heard.add(it) }
    fun queuedCaptureBytes(): Int = audio.queuedCaptureBytes()
    fun clearCapture() = audio.clearCapture()
    fun isActive(): Boolean = audio.isActive()
    fun isSpeaking(): Boolean = audio.isSpeaking()
    fun playbackCapacity(): Int = audio.playbackCapacity()
    fun pendingPlayback(): Int = audio.pendingPlayback()
    fun getStopReason(): String? = audio.stopReason
    fun beginCall(): Boolean = audio.beginCall()
    fun endCall() = audio.endCall()
    fun write(pcm: ByteArray): Int = audio.write(pcm).also {
        if (it >= 0) { played.add(pcm); lastWrite = SystemClock.elapsedRealtime() }
    }
    fun flush(): Int = audio.flush()
    fun close() = audio.close()
}

/**
 * A blocking call into Python on a thread of its own, and the waits for what it does. All waits together last at most
 * [limitS] seconds, so a test cannot hold a call with Muse for longer.
 */
internal class PythonRun(limitS: Int, private val call: () -> String) {
    private val began = SystemClock.elapsedRealtime()
    private val limit = began + limitS * 1000L

    /** The reason or the error Python returned, or the class name of what it threw; null while it runs. */
    @Volatile var outcome: String? = null; private set
    @Volatile var ok = false; private set

    private val thread = Thread({
        outcome = try {
            val result = JSONObject(call())
            ok = result.optBoolean("ok")
            result.optString(if (ok) "reason" else "error")
        } catch (e: Exception) {
            e.javaClass.simpleName
        }
    }, "python-run").apply { isDaemon = true; start() }

    val seconds get() = (SystemClock.elapsedRealtime() - began) / 1000.0

    /** Whether [test] holds within [seconds]; a call that is over makes nothing more come true. */
    fun until(seconds: Int, test: () -> Boolean): Boolean {
        val deadline = minOf(limit, SystemClock.elapsedRealtime() + seconds * 1000L)
        while (!test()) {
            if (outcome != null || SystemClock.elapsedRealtime() >= deadline) return test()
            Thread.sleep(50)
        }
        return true
    }

    /**
     * Asks for the end until the request is taken, because a call that is just starting has nothing to end yet, and then
     * waits: setting up and the goodbye to Muse have limits of their own inside Python. Asking again would cut the goodbye short.
     */
    fun end(ask: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + END_MS
        fun taken() = try { ask() } catch (e: Exception) { Log.w("PythonRun", "could not ask for the end: ${e.javaClass.simpleName}"); false }
        while (outcome == null && SystemClock.elapsedRealtime() < deadline && !taken()) thread.join(200)
        thread.join(maxOf(1, deadline - SystemClock.elapsedRealtime()))
        if (outcome == null) Log.w("PythonRun", "Python did not return within ${END_MS / 1000} s")
    }

    private companion object { const val END_MS = 40_000L }
}
