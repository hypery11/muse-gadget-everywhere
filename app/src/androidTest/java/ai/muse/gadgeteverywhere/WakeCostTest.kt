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
import org.junit.Assert.assertFalse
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
 * On a TV: wait a few minutes after the installation, because the system is still busy with it, and then run this alone, with
 * the app's service stopped.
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
 * On an idle device a pass means that the engine keeps up when the device is idle, not while a film plays.
 *
 * It fails only when frames were dropped, when the engine did not hear all of the audio, or when the numbers are not to be
 * trusted: the app's service was running, the kernel shows no CPU time for the engine, or the engine did not stop at the end.
 * The CPU time is for reading, not a limit.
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
        assertFalse(SERVICE, GadgetService.running)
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
        var service = false
        try {
            assertTrue("the call audio did not start", audio.startListening())
            val going = PythonRun(LIMIT_S) { engine.set(Process.myTid()); PythonWakeEngine.run(audio, events, "{}").toString() }
            run = going
            if (going.until(120) { "listening" in events.steps }) {
                val began = source.samples
                /** Waits until the engine has been given that much audio; false when it stopped listening before. */
                fun heard(seconds: Double): Boolean {
                    going.until(STRETCH_S + WARM_UP_S + 20) { "wake" in events.steps || source.samples - began >= seconds * RATE }
                    return going.outcome == null && "wake" !in events.steps && source.samples - began >= seconds * RATE
                }
                val warm = heard(WARM_UP_S.toDouble())
                val clock = if (warm) CpuClock.of(engine.get()) else null
                val warmUp = audio.captureDropped
                Log.i(TAG, "warm-up of $WARM_UP_S s: $warmUp capture frames dropped, which do not count")
                for ((what, from) in listOf("speech" to WARM_UP_S.toDouble(), "silence" to loudness.seconds + 1)) {
                    if (clock == null || !heard(from)) break
                    fun mark() = Mark(source.samples, clock.read(), Process.getElapsedCpuTime(), audio.captureDropped)
                    val before = mark()
                    if (!heard(from + STRETCH_S)) break
                    stretches += Stretch(what, before, mark()).also { Log.i(TAG, it.toString()) }
                }
                dropped = audio.captureDropped - warmUp
            }
            outcome = going.outcome
            service = GadgetService.running
        } finally {
            run?.end { PythonWakeEngine.stop() }
            audio.close()
        }
        return WakeCost(events.steps.toList(), stretches.map { it.what }, stretches.map { it.engineMs }, dropped, outcome, run?.outcome, service)
    }

    /** Counts what the microphone's stand-in has given. */
    private class Counted(private val source: CaptureSource) : CaptureSource by source {
        @Volatile var samples = 0L; private set
        override fun read(into: ShortArray): Int = source.read(into).also { if (it > 0) samples += it }
    }

    private class Mark(val samples: Long, val engine: CpuTime, val appMs: Long, val dropped: Int)

    private class Stretch(val what: String, private val from: Mark, private val to: Mark) {
        val engineMs = to.engine.ranMs - from.engine.ranMs

        override fun toString(): String {
            val seconds = (to.samples - from.samples) / RATE.toDouble()
            val share = to.engine.shareSince(from.engine)?.let { "%.2f".format(Locale.US, it) } ?: "unknown"
            return "%s, %.1f s: engine %.1f, whole app %.1f ms of CPU per second of audio (CPU share %s), %d capture frames dropped".format(
                Locale.US, what, seconds, engineMs / seconds, (to.appMs - from.appMs) / seconds, share, to.dropped - from.dropped)
        }
    }

    private companion object {
        const val TAG = "WakeCost"
        const val RATE = 24000
        const val WAV_HEADER = 44
        const val WARM_UP_S = 10
        const val STRETCH_S = 60
        const val LIMIT_S = 400
        const val SERVICE = "the app's service is running, and its work would be counted: stop it in the app and run this again"
    }
}

/** The CPU time a thread has had, and how long it was ready to run without a core; null where the kernel does not tell. */
internal class CpuTime(val ranMs: Double, val waitedMs: Double?) {
    /** How much of the time since [before] in which the thread had something to do it also had a core, or null. */
    fun shareSince(before: CpuTime): Double? {
        if (waitedMs == null || before.waitedMs == null) return null
        val ran = ranMs - before.ranMs
        return if (ran > 0) ran / (ran + waitedMs - before.waitedMs) else null
    }
}

/**
 * Reads the CPU time of one thread that has already worked, always from the same file: schedstat, which is exact, or the ticks
 * in stat. A kernel can be without schedstat, and it can have it and keep no statistics: then it says 0 for every thread.
 */
internal class CpuClock(private val schedstat: () -> String, private val stat: () -> String, private val ticksPerSecond: Long) {
    private val exact = try { fromSchedstat().ranMs > 0 } catch (e: Exception) { false }

    fun read(): CpuTime = if (exact) fromSchedstat() else fromTicks()

    private fun fromSchedstat(): CpuTime {
        val (ran, waited) = schedstat().trim().split(" ")
        return CpuTime(ran.toLong() / 1e6, waited.toLong() / 1e6)
    }

    /** User and system time, fields 14 and 15, counted after the thread's name, which can have spaces. */
    private fun fromTicks(): CpuTime {
        val fields = stat().substringAfterLast(')').trim().split(" ")
        return CpuTime((fields[11].toLong() + fields[12].toLong()) * 1000.0 / ticksPerSecond, null)
    }

    companion object {
        fun of(thread: Int): CpuClock = File("/proc/self/task/$thread").let { task ->
            CpuClock({ File(task, "schedstat").readText() }, { File(task, "stat").readText() }, Os.sysconf(OsConstants._SC_CLK_TCK))
        }
    }
}

/** What listening to the WAV came to. [dropped] counts from the end of the warm-up. */
internal data class WakeCost(
    val steps: List<String>,
    /** What was measured to its end, speech and silence, and the engine's CPU time in each. */
    val stretches: List<String>, val engineMs: List<Double>,
    val dropped: Int,
    /** What the engine returned before it was asked to stop, or null, and what it had returned in the end. */
    val outcome: String?, val ended: String?,
    /** The app's service was running at the end. */
    val service: Boolean,
) {
    /** The first thing that went wrong, or null. */
    fun problem(): String? = when {
        service -> "the app's service was started meanwhile, and its work was counted"
        "listening" !in steps -> "Hey Muse never listened"
        "wake" in steps -> "speech without the wake word woke it, so it stopped listening"
        outcome != null -> "the engine stopped before the audio was over"
        dropped > 0 -> "the engine did not keep up and capture frames were dropped"
        stretches.size < 2 -> "the engine did not hear all of the audio"
        engineMs.any { it <= 0 } -> "the kernel shows no CPU time for the engine, so its cost was not measured"
        ended != "stopped" -> "the engine did not stop at the end"
        else -> null
    }
}
