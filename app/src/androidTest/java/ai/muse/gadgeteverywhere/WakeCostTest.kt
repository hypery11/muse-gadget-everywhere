package ai.muse.gadgeteverywhere

import android.content.Context
import android.os.Build
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * What listening for "Hey Muse" costs this device, all day long: the app's own engine and CallAudio, with a WAV in place of the
 * microphone, in real time. After a warm-up it measures a minute of speech without the wake word and a minute of silence. No
 * Muse, no microphone, no permission, no service and no screen.
 *
 * On a TV: wait a few minutes after the installation, because the system is still busy with it, and then run this alone.
 *
 * How to read what it prints (tag WakeCost):
 * - Dropped frames come first. CallAudio keeps the newest 8 frames of 40 ms, so a frame is lost when the engine was held up for
 *   longer than that, and a wake word in it is missed. Nothing in the app shows this.
 * - "engine" is the CPU time of the thread with Python and the model, per second of audio. At 1000 ms it would need a whole
 *   core and could not keep up. A core with little to do runs slowly, so the number can be higher than under load.
 * - "whole app" adds the capture thread and whatever else this process does. The WAV's share in it is not a microphone's.
 * - "CPU share" is how much of the time in which the engine had something to do it also had a core. Listening is many short
 *   pieces of work, and each first waits a moment for its core, so this does not reach 1 as in VideoCostTest: quiet emulators
 *   gave 0.7 to 0.85. Well below that something else was running, and the run should be repeated.
 *
 * It fails only when frames were dropped or the engine did not hear all of the audio. The CPU time is for reading, not a limit.
 */
@RunWith(AndroidJUnit4::class)
class WakeCostTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test(timeout = 600_000) fun listeningCost() {
        val speech = Cloud.speech("this is a long and ordinary sentence about the weather, the news and what to cook for dinner",
            "tomorrow it will rain in the morning, and the train to the city leaves at a quarter past nine",
            atLeastS = WARM_UP_S + STRETCH_S + 2)
        val cost = try { listen(speech) } finally { speech.delete() }
        cost.problem()?.let { fail("$it; $cost") }
    }

    private fun listen(speech: File): WakeCost {
        val loudness = Loudness().apply { add(speech.readBytes().let { it.copyOfRange(WAV_HEADER, it.size) }) }
        assertTrue("the speech is silent", loudness.loudSeconds > loudness.seconds / 2)
        Startup.ensurePython(context)
        val python = Python.getInstance()
        Log.i(TAG, "${Build.SUPPORTED_ABIS[0]}, API ${Build.VERSION.SDK_INT}, Python ${python.getModule("platform").callAttr("python_version")}")
        val voice = SpeechOnCue(speech)
        val source = Counted(voice)
        // A false wake would start a call: hung up here, before anything is sent.
        val events = CallEvents {
            when (it) {
                "listening" -> voice.speak()
                "wake" -> python.getModule("androidtv.voice").callAttr("hang_up")
            }
        }
        val audio = CallAudio(context, source)
        val engine = AtomicInteger()
        val stretches = mutableListOf<Stretch>()
        var run: PythonRun? = null
        var dropped = 0
        var outcome: String? = null
        try {
            assertTrue("the call audio did not start", audio.startListening())
            val going = PythonRun(LIMIT_S) { engine.set(Process.myTid()); PythonWakeEngine.run(audio, events, "{}").toString() }
            run = going
            if (going.until(120) { "listening" in events.steps }) {
                val began = source.samples
                /** Waits until the engine has been given that much audio; false when it stopped listening before. */
                fun heard(seconds: Double) =
                    going.until(STRETCH_S + WARM_UP_S + 20) { "wake" in events.steps || source.samples - began >= seconds * RATE } && "wake" !in events.steps
                fun mark() = Mark(source.samples, CpuTime.of(engine.get()), Process.getElapsedCpuTime(), audio.captureDropped)
                heard(WARM_UP_S.toDouble())
                val warmUp = audio.captureDropped
                Log.i(TAG, "warm-up of $WARM_UP_S s: $warmUp capture frames dropped, which do not count")
                for ((what, from) in listOf("speech" to WARM_UP_S.toDouble(), "silence" to loudness.seconds + 1)) {
                    if (!heard(from)) break
                    val before = mark()
                    if (!heard(from + STRETCH_S)) break
                    stretches += Stretch(what, before, mark()).also { Log.i(TAG, it.toString()) }
                }
                dropped = audio.captureDropped - warmUp
            }
            outcome = going.outcome
        } finally {
            run?.end { PythonWakeEngine.stop() }
            audio.close()
        }
        return WakeCost(events.steps.toList(), stretches.map { it.what }, dropped, outcome)
    }

    /** Counts what the microphone's stand-in has given. */
    private class Counted(private val source: CaptureSource) : CaptureSource by source {
        @Volatile var samples = 0L; private set
        override fun read(into: ShortArray): Int = source.read(into).also { if (it > 0) samples += it }
    }

    private class Mark(val samples: Long, val engine: CpuTime, val appMs: Long, val dropped: Int)

    private class Stretch(val what: String, private val from: Mark, private val to: Mark) {
        override fun toString(): String {
            val seconds = (to.samples - from.samples) / RATE.toDouble()
            val ran = to.engine.ranMs - from.engine.ranMs
            val waited = to.engine.waitedMs?.minus(from.engine.waitedMs ?: 0.0)
            val share = waited?.let { "%.2f".format(Locale.US, ran / (ran + it)) } ?: "unknown"
            return "%s, %.1f s: engine %.1f, whole app %.1f ms of CPU per second of audio (CPU share %s), %d capture frames dropped".format(
                Locale.US, what, seconds, ran / seconds, (to.appMs - from.appMs) / seconds, share, to.dropped - from.dropped)
        }
    }

    private companion object {
        const val TAG = "WakeCost"
        const val RATE = 24000
        const val WAV_HEADER = 44
        const val WARM_UP_S = 10
        const val STRETCH_S = 60
        const val LIMIT_S = 400
    }
}

/** The CPU time one thread of this process has had, and how long it was ready to run without a core; null where the kernel does not tell. */
internal class CpuTime(val ranMs: Double, val waitedMs: Double?) {
    companion object {
        fun of(thread: Int): CpuTime = try {
            val (ran, waited) = File("/proc/self/task/$thread/schedstat").readText().trim().split(" ")
            CpuTime(ran.toLong() / 1e6, waited.toLong() / 1e6)
        } catch (e: Exception) {
            fromTicks(File("/proc/self/task/$thread/stat").readText(), Os.sysconf(OsConstants._SC_CLK_TCK))
        }

        /** From a thread's stat line: user and system time, fields 14 and 15, counted after the name, which can have spaces. */
        fun fromTicks(stat: String, perSecond: Long): CpuTime {
            val fields = stat.substringAfterLast(')').trim().split(" ")
            return CpuTime((fields[11].toLong() + fields[12].toLong()) * 1000.0 / perSecond, null)
        }
    }
}

/** What listening to the WAV came to. [dropped] counts from the end of the warm-up. */
internal data class WakeCost(
    val steps: List<String>,
    /** What was measured to its end: speech, silence. */
    val stretches: List<String>,
    val dropped: Int,
    /** What the engine returned before it was stopped, or null. */
    val outcome: String?,
) {
    /** The first thing that went wrong, or null. */
    fun problem(): String? = when {
        "listening" !in steps -> "Hey Muse never listened"
        "wake" in steps -> "speech without the wake word woke it, so it stopped listening"
        outcome != null -> "the engine stopped before the audio was over"
        dropped > 0 -> "the engine did not keep up and capture frames were dropped"
        stretches.size < 2 -> "the engine did not hear all of the audio"
        else -> null
    }
}
