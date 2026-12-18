package ai.muse.gadgeteverywhere

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Speech for device tests, made by the system's text-to-speech engine at run time (no speech files
 * live in the repo). The result is a mono 16-bit WAV at the requested rate, in the app's cache.
 */
object TestSpeech {
    /** No engine is installed or it did not start, or it has no US English voice. A caller may skip on this; any other failure is a real one. */
    class NoSpeechException(message: String) : IllegalStateException(message)

    /** The engine that made the latest speech (or that was found, when no speech followed). */
    @Volatile var lastEngine: String? = null
        private set

    private const val INIT_TIMEOUT_S = 20L
    private const val SYNTH_TIMEOUT_S = 30L

    fun wav(context: Context, text: String, rate: Int): File {
        require(rate > 0) { "rate must be positive" }
        val raw = File.createTempFile("tts-", ".wav", context.cacheDir)
        try {
            synthesize(context, text, raw)
            val (nativeRate, mono) = Wav.read(raw.readBytes())   // averages stereo to mono
            check(mono.isNotEmpty()) { "the text-to-speech engine produced no audio" }
            val pcm = Resample.linear(mono, nativeRate, rate)
            val out = File(context.cacheDir, "speech-$rate-${text.hashCode().toUInt()}.wav")
            val bytes = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                bytes[2 * i] = pcm[i].toByte()
                bytes[2 * i + 1] = (pcm[i].toInt() shr 8).toByte()
            }
            out.writeBytes(Wav.encode(bytes, rate))
            return out
        } finally {
            raw.delete()
        }
    }

    private fun synthesize(context: Context, text: String, into: File) {
        val ready = CountDownLatch(1)
        val initStatus = AtomicReference<Int>()
        // TextToSpeech wants a Looper thread for its callbacks; build it on the main thread.
        val holder = AtomicReference<TextToSpeech>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            holder.set(TextToSpeech(context) { status -> initStatus.set(status); ready.countDown() })
        }
        val tts = holder.get()
        try {
            if (!ready.await(INIT_TIMEOUT_S, TimeUnit.SECONDS)) {
                throw NoSpeechException("the text-to-speech engine did not start within ${INIT_TIMEOUT_S}s (is one installed?)")
            }
            if (initStatus.get() != TextToSpeech.SUCCESS) {
                throw NoSpeechException("the text-to-speech engine failed to start (status ${initStatus.get()})")
            }
            lastEngine = tts.defaultEngine
            val language = tts.setLanguage(Locale.US)
            if (language == TextToSpeech.LANG_MISSING_DATA || language == TextToSpeech.LANG_NOT_SUPPORTED) {
                throw NoSpeechException("the text-to-speech engine has no US English voice (code $language)")
            }
            val done = CountDownLatch(1)
            val error = AtomicReference<String>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { done.countDown() }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { error.set("error"); done.countDown() }
                override fun onError(utteranceId: String?, errorCode: Int) { error.set("error code $errorCode"); done.countDown() }
            })
            val queued = tts.synthesizeToFile(text, null, into, "test-speech")
            check(queued == TextToSpeech.SUCCESS) { "the text-to-speech engine refused the request" }
            check(done.await(SYNTH_TIMEOUT_S, TimeUnit.SECONDS)) { "speech synthesis did not finish within ${SYNTH_TIMEOUT_S}s" }
            check(error.get() == null) { "speech synthesis failed (${error.get()})" }
        } finally {
            tts.shutdown()
        }
    }
}
