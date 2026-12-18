package ai.muse.gadgeteverywhere

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sqrt

/** What the tests against the real Muse share: the opt-in, the service's connection, the app's screen and speech. */
internal object Cloud {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext

    /** First thing in every such test: without the opt-in it touches nothing. */
    fun optedIn() = assumeTrue("cloud verification is opt-in (-e cloud true)",
        InstrumentationRegistry.getArguments().getString("cloud") == "true")

    fun connection(): JSONObject? = DeviceBridge.current?.connection

    /** The real service, registered with the Muse. Started here (P10); fails with a clear message when it never connects. */
    fun connected() {
        Startup.ensurePython(context)
        if (GadgetService.lastState == "stopped" || GadgetService.lastState == "error") {
            screen()
            instrumentation.runOnMainSync { GadgetService.start(context) }
        }
        waitFor(90000, { "the service never registered with the Muse (is this device paired? state=${GadgetService.lastState})" }) {
            connection()?.optString("state") == "connected"
        }
    }

    /** Runs [body] while the service is connected. A service and a screen that were not there before are gone afterwards. */
    fun <T> whileConnected(body: () -> T): T {
        val running = GadgetService.running
        val screen = front()
        try {
            connected()
            return body()
        } finally {
            if (!running) {
                instrumentation.runOnMainSync { GadgetService.stop(context) }
                // Python's side ends on this thread, after the service itself is gone.
                val stopped = holds(30000) { !GadgetService.running && Thread.getAllStackTraces().keys.none { it.name == "musegadget" } }
                if (!stopped) Log.w("Cloud", "the service did not stop within 30 s")
            }
            front()?.let { if (it !== screen) instrumentation.runOnMainSync { it.finish() } }
        }
    }

    /** The app's main screen, in front. */
    fun screen(): ControlActivity {
        if (front() == null) {
            instrumentation.runOnMainSync {
                context.startActivity(Intent(context, ControlActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            waitFor(15000, { "the control screen did not come to the front" }) { front() != null }
        }
        return front()!!
    }

    private fun front() = (GadgetApplication.visibleActivity.get() as? ControlActivity)?.takeIf { !it.isFinishing }

    /** [TestSpeech.sequence] at a call's rate. A device without a speech engine skips the test. */
    fun speech(vararg texts: String, atLeastS: Int = 0): File = try {
        TestSpeech.sequence(context, texts.toList(), 24000, atLeastS)
    } catch (e: TestSpeech.NoSpeechException) {
        assumeNoException("this device has no usable text-to-speech", e)
        throw e
    }

    fun holds(timeoutMs: Long, test: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (test()) return true
            Thread.sleep(150)
        }
        return test()
    }

    private fun waitFor(timeoutMs: Long, message: () -> String, test: () -> Boolean) {
        if (!holds(timeoutMs, test)) fail("${message()} (waited ${timeoutMs / 1000}s)")
    }
}

/**
 * Voice calls, voice notes and streaming chat against the real Muse. The four cloud tests run only
 * with `-e cloud true` on a paired device. What is spoken always starts with "gadget test"; text
 * sent starts with "[gadget test]". Logs (tag VoiceCloudTest) carry lengths, seconds and counts
 * only, never speech, transcripts, replies or tokens.
 */
@RunWith(AndroidJUnit4::class)
class VoiceCloudTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val cleanup = mutableListOf<File>()

    @Before fun grantMic() {
        instrumentation.uiAutomation
            .executeShellCommand("pm grant ${context.packageName} ${Manifest.permission.RECORD_AUDIO}")
            .let { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { s -> s.readBytes() } }
    }

    @After fun deleteFiles() = cleanup.forEach { it.delete() }

    private fun cloud() = Cloud.optedIn()
    private fun connected() = Cloud.connected()
    private fun record(line: String) { Log.i(TAG, line) }
    private fun speech(text: String, rate: Int) = TestSpeech.wav(context, text, rate).also { cleanup += it }

    private fun rms(samples: ShortArray, from: Int, count: Int): Double {
        var sum = 0.0
        for (i in from until from + count) sum += samples[i].toDouble() * samples[i]
        return sqrt(sum / count)
    }

    /** True when some one-second window of [samples] (24 kHz) has an RMS above 500, and the window is at least [seconds] long. */
    private fun loudFor(samples: ShortArray, rate: Int, seconds: Double): Boolean {
        val window = (rate * seconds).toInt()
        if (samples.size < window) return false
        val step = rate / 10
        var at = 0
        while (at + window <= samples.size) {
            if (rms(samples, at, window) > 500) return true
            at += step
        }
        return false
    }

    private fun counted(transcripts: MutableList<String>) = CallListener { json ->
        val e = try { JSONObject(json) } catch (_: Exception) { return@CallListener }
        when (e.optString("type")) {
            "transcript", "transcript_done" -> transcripts += e.optString("text")
        }
    }

    // ---- always runs ----

    @Test fun testSpeechMakesTheRequestedRate() {
        for (rate in listOf(24000, 16000)) {
            val file = TestSpeech.wav(context, "gadget test. Please say the word pong.", rate)
            cleanup += file
            val (wavRate, samples) = Wav.read(file.readBytes())
            val header = file.readBytes()
            assertEquals("channels in the header", 1, header[22].toInt())
            assertEquals("sample rate", rate, wavRate)
            assertTrue("speech is ${samples.size.toDouble() / wavRate}s at $rate Hz", samples.size > wavRate / 2)
            assertTrue("speech is silent", rms(samples, 0, samples.size) > 0)
        }
    }

    // ---- the real Muse ----

    @Test fun cloudVoiceCallWithWavGetsSpeechAndTranscript() {
        cloud(); connected()
        val input = speech("gadget test. Please say the word pong.", 24000)
        val output = File(context.cacheDir, "voice-call-out.wav").also { cleanup += it; it.delete() }
        val transcripts = CopyOnWriteArrayList<String>()
        val options = JSONObject().put("full_duplex", false).put("idle_timeout", 20).put("overall_timeout", 120)
        val started = SystemClock.elapsedRealtime()
        val result = JSONObject(Python.getInstance().getModule("androidtv.voice")
            .callAttr("start_wav", input.absolutePath, output.absolutePath, counted(transcripts), options.toString()).toString())
        val seconds = (SystemClock.elapsedRealtime() - started) / 1000
        assertTrue("call failed: ${result.optString("error").take(160)}", result.optBoolean("ok"))
        val (rate, samples) = Wav.read(output.readBytes())
        val nonEmpty = transcripts.count { it.isNotBlank() }
        record("wav call: ${seconds}s, reason=${result.optString("reason")}, reply ${samples.size.toDouble() / rate}s at $rate Hz, transcript events $nonEmpty of ${transcripts.size}")
        assertTrue("no reply audio with RMS above 500 for 0.5 s", loudFor(samples, rate, 0.5))
        assertTrue("no non-empty transcript event", nonEmpty >= 1)
    }

    /**
     * CallAudio as the call reads it, noting [CallAudio.captureDropped] whenever the call takes a frame. After the call's
     * last read, upstream still ends the call with Muse and closes the link before Python returns, and the capture queue
     * fills up meanwhile: those drops are frames nobody was reading any more, so the check counts drops up to the last read.
     */
    class ReadingBridge(private val audio: CallAudio) {
        @Volatile var droppedWhileReading = 0; private set
        fun readFrame(): ByteArray? = audio.readFrame()?.also { droppedWhileReading = audio.captureDropped }
        fun queuedCaptureBytes(): Int = audio.queuedCaptureBytes()
        fun clearCapture() { audio.clearCapture(); droppedWhileReading = 0 }
        fun isActive(): Boolean = audio.isActive()
        fun write(pcm: ByteArray): Int = audio.write(pcm)
        fun flush(): Int = audio.flush()
        fun close() = audio.close()
    }

    @Test fun cloudVoiceCallThroughTheAndroidAudioPath() {
        cloud(); connected()
        val input = speech("gadget test. Please say the word pong.", 24000)
        val transcripts = CopyOnWriteArrayList<String>()
        // The call drops what was captured before it was ready, so the speech waits for that.
        val microphone = SpeechOnCue(input)
        val audio = CallAudio(context, microphone)
        val bridge = ReadingBridge(audio)
        val atFirstResponse = java.util.concurrent.atomic.AtomicInteger(-1)
        val counting = counted(transcripts)
        val listener = CallListener { json ->
            val event = try { JSONObject(json) } catch (_: Exception) { JSONObject() }
            if (event.optString("state") == "ready") microphone.speak()
            if (event.optString("type") == "response") atFirstResponse.compareAndSet(-1, audio.captureDropped)
            counting.onEvent(json)
        }
        val options = JSONObject().put("full_duplex", false).put("idle_timeout", 20).put("overall_timeout", 120)
        val started = SystemClock.elapsedRealtime()
        val result: JSONObject
        val droppedAtReturn: Int
        try {
            assertTrue("the audio did not start (microphone or speaker refused)", audio.start())
            result = JSONObject(Python.getInstance().getModule("androidtv.voice")
                .callAttr("start", bridge, listener, options.toString()).toString())
            droppedAtReturn = audio.captureDropped
        } finally {
            audio.close()
        }
        val seconds = (SystemClock.elapsedRealtime() - started) / 1000
        val nonEmpty = transcripts.count { it.isNotBlank() }
        record("android call: ${seconds}s, ok=${result.optBoolean("ok")}, reason=${result.optString("reason")}, " +
            "playbackBytes=${audio.playbackBytes}, captureDropped at the first response=${atFirstResponse.get()}, " +
            "up to the last read=${bridge.droppedWhileReading}, when the call returned=$droppedAtReturn, " +
            "transcript events $nonEmpty of ${transcripts.size}")
        assertTrue("call failed: ${result.optString("error").take(160)}", result.optBoolean("ok"))
        assertTrue("no non-empty transcript event", nonEmpty >= 1)
        assertTrue("played ${audio.playbackBytes} bytes, wanted at least 24000", audio.playbackBytes >= 24000)
        assertEquals("capture frames were dropped: the 40 ms frames were not read in time", 0, bridge.droppedWhileReading)
    }

    @Test fun cloudVoiceNoteGetsAReply() {
        cloud(); connected()
        val wav = speech("gadget test. Reply with the single word pong.", 16000).readBytes()
        val started = SystemClock.elapsedRealtime()
        val result = ChatClient.sender.sendVoice(wav, 120)
        val seconds = (SystemClock.elapsedRealtime() - started) / 1000
        val reply = ChatClient.replyText(result)
        record("voice note: ${seconds}s, ok=${result.optBoolean("ok")}, ${wav.size} bytes sent, reply ${reply.length} chars")
        assertTrue("voice note failed: ${result.optString("error").take(160)}", result.optBoolean("ok"))
        assertTrue("the reply is empty (${result.optString("detail").take(160)})", reply.isNotBlank())
        assertTrue("answered after ${seconds}s", seconds <= 120)
    }

    @Test fun cloudChatStreamsTheReply() {
        cloud(); connected()
        val seen = CopyOnWriteArrayList<Pair<String, Int>>()   // message id, text length; ids never logged
        val listener = object : ChatListener {
            override fun onUser(text: String) {}
            override fun onReply(messageId: String, text: String, done: Boolean) { seen += messageId to text.length }
            override fun onEnded(text: String) {}
        }
        val sub = ChatClient.PythonSubscriber.subscribe(listener)
        assertTrue("could not open the live chat subscription (service state ${Cloud.connection()?.optString("state")})", sub != null)
        try {
            sub!!.sending()
            val started = SystemClock.elapsedRealtime()
            val result = ChatClient.sender.send("[gadget test] Count from one to twenty in words.", null, null, null, 120)
            val before = seen.toList()   // what arrived before the send returned
            val seconds = (SystemClock.elapsedRealtime() - started) / 1000
            sub.sent(if (result.optBoolean("ok")) result.toString() else null)
            record("stream: ${seconds}s, ok=${result.optBoolean("ok")}, onReply before the result ${before.size}, lengths ${before.map { it.second }.take(12)}")
            assertTrue("send failed: ${result.optString("error").take(160)}", result.optBoolean("ok"))
            assertTrue("onReply was called ${before.size} times before the result; wanted at least 2", before.size >= 2)
            val grouped = before.groupBy({ it.first }, { it.second }).values
            assertTrue("no reply grew from call to call: $grouped",
                grouped.any { l -> l.size >= 2 && l.zipWithNext().all { (a, b) -> b > a } })
        } finally {
            sub?.close()
        }
    }

    private companion object { const val TAG = "VoiceCloudTest" }
}
