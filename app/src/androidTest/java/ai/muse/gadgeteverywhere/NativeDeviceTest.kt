package ai.muse.gadgeteverywhere

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The wake word engine and Opus, loaded from the app's native library directory by upstream's own
 * classes. Speech comes from the system text-to-speech engine; an image without one skips those
 * tests. Logs (tag NativeDeviceTest) carry yes/no results only, never audio.
 */
@RunWith(AndroidJUnit4::class)
class NativeDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cleanup = mutableListOf<File>()

    @After fun deleteFiles() = cleanup.forEach { it.delete() }

    /** Python modules as the app reaches them: compat first, so the library locations are applied. */
    private fun module(name: String): PyObject {
        Startup.ensurePython(context)
        val python = Python.getInstance()
        python.getModule("androidtv.compat")
        return python.getModule(name)
    }

    private fun pyBytes(samples: ShortArray, from: Int = 0, to: Int = samples.size): PyObject {
        val bytes = ByteArray((to - from) * 2)
        for (i in from until to) {
            bytes[2 * (i - from)] = samples[i].toByte()
            bytes[2 * (i - from) + 1] = (samples[i].toInt() shr 8).toByte()
        }
        return Python.getInstance().getBuiltins().callAttr("bytes", bytes)
    }

    private fun detector(sensitivity: String): PyObject =
        module("musegadget.wakeword").callAttr("WakeWordDetector", null, sensitivity)

    private fun silence(seconds: Double, rate: Int) = ShortArray((seconds * rate).toInt())

    /**
     * The speech at [rate] with half a second of silence on both sides. Skips when this image has no
     * engine or no US English voice; any other failure of the engine fails the test. With
     * [needsRecognisedVoice] it also skips when the engine is Pico, whose voice the wake word model
     * does not recognise (checked against upstream's own Linux build: same scores, so not our library).
     */
    private fun padded(test: String, text: String, rate: Int, needsRecognisedVoice: Boolean = false): ShortArray {
        val file = try {
            TestSpeech.wav(context, text, rate)
        } catch (e: TestSpeech.NoSpeechException) {
            Log.i(TAG, "$test: SKIPPED, no usable text-to-speech: ${e.message}")
            assumeTrue("this image has no usable text-to-speech: ${e.message}", false)
            throw e
        }
        cleanup += file
        val (fileRate, speech) = Wav.read(file.readBytes())
        assertEquals(rate, fileRate)
        val peak = speech.maxOf { abs(it.toInt()) }
        val rms = sqrt(speech.sumOf { it.toDouble() * it } / speech.size).toInt()
        val engine = TestSpeech.lastEngine
        Log.i(TAG, "$test: engine=$engine rate=$rate samples=${speech.size} peak=$peak rms=$rms")
        if (needsRecognisedVoice && engine == PICO) {
            Log.i(TAG, "$test: SKIPPED, the $PICO voice is not recognised by the wake word model")
            assumeTrue("the $PICO voice is not recognised by the wake word model", false)
        }
        Log.i(TAG, "$test: running")
        return silence(0.5, rate) + speech + silence(0.5, rate)
    }

    /** True when the detector fired at any point while the audio was fed in 20 ms chunks, like the live path. */
    private fun fires(sensitivity: String, audio16k: ShortArray): Boolean {
        val detector = detector(sensitivity)
        try {
            var fired = false
            for (start in 0 until audio16k.size step 320) {
                val chunk = pyBytes(audio16k, start, minOf(start + 320, audio16k.size))
                if (detector.callAttr("feed", chunk).toBoolean()) fired = true
            }
            return fired
        } finally {
            detector.callAttr("close")
        }
    }

    /** Same, from 24 kHz audio through the detector's own resampler: the route the app's microphone takes. */
    private fun firesFrom24k(sensitivity: String, audio24k: ShortArray): Boolean {
        val detector = detector(sensitivity)
        val resampler = detector.callAttr("resampler")
        try {
            var fired = false
            for (start in 0 until audio24k.size step 480) {
                val chunk = pyBytes(audio24k, start, minOf(start + 480, audio24k.size))
                val pcm16k = resampler.callAttr("feed", chunk)
                if (detector.callAttr("feed", pcm16k).toBoolean()) fired = true
            }
            return fired
        } finally {
            resampler.callAttr("close")
            detector.callAttr("close")
        }
    }

    @Test fun wakeDetectorStartsAndFeeds() {
        assertFalse(fires("default", silence(1.0, 16000)))
    }

    @Test fun wakeDetectorHearsHeyMuse() {
        val audio = padded("wakeDetectorHearsHeyMuse", "Hey Muse", 16000, needsRecognisedVoice = true)
        val results = listOf("low", "default", "high").associateWith { fires(it, audio) }
        Log.i(TAG, "Hey Muse at 16 kHz fired: $results")
        assertTrue("Hey Muse did not wake the detector at default sensitivity (all results: $results)", results.getValue("default"))
    }

    @Test fun wakeDetectorHearsHeyMuseThroughTheResampler() {
        val audio = padded("wakeDetectorHearsHeyMuseThroughTheResampler", "Hey Muse", 24000, needsRecognisedVoice = true)
        val results = listOf("low", "default", "high").associateWith { firesFrom24k(it, audio) }
        Log.i(TAG, "Hey Muse at 24 kHz fired: $results")
        assertTrue("Hey Muse did not wake the detector at default sensitivity from 24 kHz (all results: $results)", results.getValue("default"))
    }

    @Test fun otherSpeechDoesNotWakeTheDetector() {
        val audio = padded("otherSpeechDoesNotWakeTheDetector", "Good morning, what's the weather like today", 16000)
        assertFalse(fires("default", audio))
    }

    @Test fun opusRoundTripKeepsTheSignal() {
        val opus = module("musegadget.rtc.opus")
        val frame = 960
        val frames = 50   // one second at 48 kHz
        val signal = ShortArray(frame * frames) { (8000 * sin(2 * PI * 440 * it / 48000)).toInt().toShort() }
        val encoder = opus.callAttr("OpusEncoder")
        val decoder = opus.callAttr("OpusDecoder")
        val decoded = ShortArray(signal.size)
        try {
            for (i in 0 until frames) {
                val packet = encoder.callAttr("encode", pyBytes(signal, i * frame, (i + 1) * frame))
                val pcm = decoder.callAttr("decode", packet).toJava(ByteArray::class.java)
                assertEquals("decoded frame $i", frame * 2, pcm.size)
                for (j in 0 until frame) {
                    decoded[i * frame + j] = ((pcm[2 * j + 1].toInt() shl 8) or (pcm[2 * j].toInt() and 0xff)).toShort()
                }
            }
        } finally {
            encoder.callAttr("close")
            decoder.callAttr("close")
        }
        // Opus delays the signal and its start-up is not steady yet: compare after the first 5 frames (100 ms).
        val from = 5 * frame
        fun rms(x: ShortArray) = sqrt((from until x.size).sumOf { x[it].toDouble() * x[it] } / (x.size - from))
        val ratio = rms(decoded) / rms(signal)
        Log.i(TAG, "Opus round trip: rms ratio ${"%.3f".format(ratio)}")
        assertTrue("the decoded RMS is $ratio times the original, not within 30%", ratio in 0.7..1.3)
    }

    @Test fun statusReportsOkOnThisDevice() {
        val natives = module("androidtv.natives")
        for (name in listOf("wake_status", "opus_status")) {
            val status = natives.callAttr(name)
            assertTrue("$name: $status", status.callAttr("get", "ok").toBoolean())
            assertEquals("", status.callAttr("get", "error").toString())
        }
        val os = Python.getInstance().getModule("os")
        val environ = os.get("environ")!!
        val nativeDir = context.applicationInfo.nativeLibraryDir
        assertEquals(nativeDir, environ.callAttr("get", "MUSE_NATIVE_LIB_DIR").toString())
        assertEquals("$nativeDir/libmuse_wakeword.so", environ.callAttr("get", "MUSE_WAKEWORD_LIBRARY").toString())
        val found = Python.getInstance().getModule("ctypes.util").callAttr("find_library", "opus").toString()
        assertEquals("$nativeDir/libopus.so", found)
        assertTrue(File(found).isFile)
    }

    private companion object {
        const val TAG = "NativeDeviceTest"
        const val PICO = "com.svox.pico"
    }
}
