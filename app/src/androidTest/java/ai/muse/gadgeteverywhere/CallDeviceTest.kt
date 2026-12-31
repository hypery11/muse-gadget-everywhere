package ai.muse.gadgeteverywhere

import android.Manifest
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import android.content.Intent
import android.content.pm.PackageManager
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class CallDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val opened = mutableListOf<CallAudio>()

    private companion object {
        const val NEEDS_MIC = "Calls, voice notes and Hey Muse need a microphone. On a TV, plug in a USB or wired headset."
    }

    @Before fun grantMic() {
        // pm grant, because UiAutomation.grantRuntimePermission only exists from API 26.
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("pm grant ${context.packageName} ${Manifest.permission.RECORD_AUDIO}").let { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { s -> s.readBytes() } }
    }

    @After fun closeAll() = opened.forEach { it.close() }

    private fun wav(seconds: Int = 4, freq: Int = 440, amplitude: Int = 12000): File {
        val n = 24000 * seconds
        val pcm = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = (amplitude * sin(2 * PI * freq * i / 24000)).toInt()
            pcm[2 * i] = v.toByte(); pcm[2 * i + 1] = (v shr 8).toByte()
        }
        return File(context.cacheDir, "calltest.wav").also { it.writeBytes(Wav.encode(pcm, 24000)) }
    }

    private fun call(capture: CaptureSource = WavCapture(wav())): CallAudio {
        val c = CallAudio(context, capture)
        opened += c
        assertTrue("start", c.start())
        return c
    }

    private fun frames(a: CallAudio, millis: Long): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        val end = SystemClock.elapsedRealtime() + millis
        while (SystemClock.elapsedRealtime() < end) {
            a.readFrame()?.let { out += it } ?: Thread.sleep(5)
        }
        return out
    }

    private fun frame() = ByteArray(1920)

    /** A source that delivers as fast as it is allowed to, or nothing while paused. */
    private class FastSource : CaptureSource {
        override val sampleRate = 24000
        @Volatile var paused = false
        @Volatile var running = true
        /** Frames it still gives while it is paused, and how often it then had nothing to give. */
        val left = AtomicInteger()
        val empty = AtomicInteger()
        override fun start() = true
        override fun read(into: ShortArray): Int {
            Thread.sleep(5)
            if (!running) return -1
            if (paused) {
                if (left.get() == 0) { empty.incrementAndGet(); return 0 }
                left.decrementAndGet()
            }
            into.fill(100)
            return into.size
        }
        override fun stop() { running = false }
    }

    @Test fun captureDeliversFullFramesAtRealTime() {
        val a = call()
        val got = frames(a, 2000)
        assertTrue("frames ${got.size}", got.size in 40..60)
        assertTrue(got.all { it.size == 1920 })
    }

    @Test fun micCaptureDeliversFrames() {
        val a = call(MicCapture(context))
        val got = frames(a, 1000)
        assertTrue("frames ${got.size}", got.size in 15..30)
        assertTrue(got.all { it.size == 1920 })
        assertTrue(a.isActive())
    }

    @Test fun levelFollowsTheCapturedAudio() {
        val a = call()
        frames(a, 300)
        assertTrue("level ${a.level()}", a.level() in 0.1f..0.5f)
        val silent = call(WavCapture(wav(amplitude = 0)))
        frames(silent, 300)
        assertEquals(0f, silent.level(), 0.001f)
    }

    @Test fun playbackReportsPendingBytesAndDrains() {
        val a = call()
        var last = 0
        repeat(10) {
            last = a.write(frame())
            assertTrue("write $last", last >= 0)
            Thread.sleep(40) // the adapter's real frame rate
        }
        assertTrue("pending $last", last > 0)
        val end = SystemClock.elapsedRealtime() + 1000
        var pending = last
        while (pending > 0 && SystemClock.elapsedRealtime() < end) {
            Thread.sleep(20)
            pending = a.write(ByteArray(2)).also { assertTrue("write $it", it >= 0) } - 2
        }
        assertEquals("pending within 1 s of the last write", 0, pending)
        assertTrue(a.playbackBytes >= 10 * 1920)
    }

    // ---- Short sounds: the speaker starts by itself only once its buffer of four frames is full. ----

    /** The speaker of a running call: a manual one, or one that Hey Muse started. */
    private fun speaker(wake: Boolean): CallAudio {
        val quiet = WavCapture(wav(amplitude = 0))
        if (!wake) return call(quiet)
        return CallAudio(context, quiet).also { opened += it; assertTrue(it.startListening()); assertTrue(it.beginCall()) }
    }

    private fun bothKinds(test: (String, CallAudio) -> Unit) {
        for (wake in listOf(false, true)) speaker(wake).let { test(if (wake) "wake call" else "manual call", it); it.close() }
    }

    private fun heard(a: CallAudio): Long = a.trackForTest!!.playbackHeadPosition * 2L

    /** [sound] bytes were written since the speaker opened, and the speaker itself says that it has played them. */
    private fun assertPlayed(what: String, a: CallAudio, sound: Int) {
        val end = SystemClock.elapsedRealtime() + 1500
        while (a.pendingPlayback() > 0 && SystemClock.elapsedRealtime() < end) Thread.sleep(10)
        assertEquals("$what: still pending", 0, a.pendingPlayback())
        assertTrue("$what: heard ${heard(a)} of $sound bytes", heard(a) >= sound)
        assertEquals("$what: only the sound counts", sound.toLong(), a.playbackBytes)
    }

    private fun startThreshold(a: CallAudio): Int = if (android.os.Build.VERSION.SDK_INT >= 31) a.trackForTest!!.startThresholdInFrames else 0

    private fun playbackThreads() = Thread.getAllStackTraces().keys.count { it.name == "call-playback" && it.isAlive }

    @Test fun aShortSoundAtTheStartOfACallIsPlayed() {
        for (size in listOf(1920, 480, 2)) bothKinds { kind, a ->
            val threshold = startThreshold(a)
            assertEquals(size, a.write(ByteArray(size)))
            assertPlayed("$size bytes, $kind", a, size)
            eventually(1000) { startThreshold(a) == threshold }   // the next answer waits for a full buffer again
        }
    }

    @Test fun aShortSoundAfterTheSpeakerRanDryIsPlayed() = bothKinds { kind, a ->
        repeat(8) { assertTrue(a.write(frame()) > 0) }
        assertPlayed("a longer sound, $kind", a, 8 * 1920)
        assertEquals("what is over does not count", 1920, a.write(frame()))
        assertPlayed("right after it, $kind", a, 9 * 1920)
        Thread.sleep(3000)   // Android stops serving a dry speaker after about a second, and starts it like a new one
        assertEquals(1920, a.write(frame()))
        assertPlayed("after a pause, $kind", a, 10 * 1920)
    }

    @Test fun shortSoundsWithGapsAreAllPlayed() = bothKinds { kind, a ->
        var sound = 0
        for (gap in listOf(50L, 250L, 400L, 100L, 1500L, 200L, 50L)) {
            assertTrue(a.write(frame()) > 0)
            sound += 1920
            assertTrue("$kind: no more is pending than was written", a.pendingPlayback() <= sound)
            Thread.sleep(gap)
        }
        assertPlayed(kind, a, sound)
        repeat(3) {
            assertEquals("$kind: nothing is left of the last one", 1920, a.write(frame()))
            sound += 1920
            assertPlayed(kind, a, sound)
        }
    }

    /** A sound that fills the buffer starts as before, so nothing is put into it. */
    @Test fun aLongerSoundIsPlayedAsItIs() = bothKinds { kind, a ->
        var written = 0
        val end = SystemClock.elapsedRealtime() + 5000
        while (written < 25) {
            if (a.write(frame()) >= 0) written++ else Thread.sleep(10)
            assertTrue(SystemClock.elapsedRealtime() < end)
        }
        assertPlayed(kind, a, 25 * 1920)
        Thread.sleep(500)
        assertEquals("$kind: not a sample more", 25 * 1920L, heard(a))
    }

    @Test fun closingWhileAShortSoundWaitsLeavesNothing() {
        for (wait in listOf(0L, 100L, 230L)) bothKinds { kind, a ->
            assertTrue(a.write(frame()) > 0)
            Thread.sleep(wait)
            val asked = SystemClock.elapsedRealtime()
            a.close()
            assertTrue("$kind closes at once", SystemClock.elapsedRealtime() - asked < 1000)
            assertEquals(0, a.pendingPlayback()); assertEquals(-1, a.write(frame())); assertFalse(a.isSpeaking()); assertEquals("closed", a.stopReason)
            eventually(1000) { playbackThreads() == 0 }
        }
    }

    /** A hang-up gives the speaker back while Hey Muse keeps the microphone; the next call starts with a speaker of its own. */
    @Test fun endingAWakeCallWhileAShortSoundWaitsLeavesNothing() {
        val a = speaker(wake = true)
        for (wait in listOf(0L, 100L, 230L)) {
            assertEquals(1920, a.write(frame()))
            Thread.sleep(wait)
            a.endCall()
            assertEquals(0, a.pendingPlayback()); assertEquals(-1, a.write(frame())); assertFalse(a.isSpeaking()); assertTrue(a.isActive())
            eventually(1000) { playbackThreads() == 0 }
            assertTrue(a.beginCall())
        }
        val before = a.playbackBytes
        assertEquals("the next call", 1920, a.write(frame()))
        eventually(1500) { a.pendingPlayback() == 0 }
        assertTrue(heard(a) >= 1920); assertEquals(before + 1920, a.playbackBytes)
    }

    @Test fun flushingAShortSoundDropsOnlyThat() = bothKinds { kind, a ->
        val threshold = startThreshold(a)
        for (wait in listOf(0L, 100L, 230L, 600L)) {
            a.flush()   // the speaker counts from 0 again, as at the start of a call
            assertTrue(a.write(frame()) > 0)
            Thread.sleep(wait)
            assertTrue("$kind, after $wait ms", a.flush() in 0..1920)
            assertEquals(0, a.pendingPlayback())
            assertEquals("$kind: a new sound after $wait ms", 1920, a.write(frame()))
            Thread.sleep(50)   // a short sound is helped to start only after 200 ms
            assertEquals("$kind: the new sound waits for a full buffer again, after $wait ms", threshold, startThreshold(a))
            eventually(1500) { a.pendingPlayback() == 0 }
        }
    }

    @Test fun writeRefusesWhenTheQueueIsFull() {
        val a = call()
        val capacity = a.playbackCapacity()
        assertTrue("capacity $capacity", capacity >= 8 * 1920)
        assertTrue(a.isSpeaking())
        val bound = capacity + a.trackForTest!!.bufferSizeInFrames * 2
        val results = (1..(bound / 1920 + 4)).map { a.write(frame()) }
        assertTrue("results $results", results.any { it == -1 })
        assertTrue("accepted writes stay within capacity plus the speaker buffer $bound: $results",
            results.filter { it >= 0 }.all { it <= bound })
        assertTrue(results.first() >= 0)
        assertTrue(a.isActive())
    }

    @Test fun writeRejectsMalformedFrames() {
        val a = call()
        for (bad in listOf(ByteArray(0), ByteArray(1921), ByteArray(3))) {
            try { a.write(bad); throw AssertionError("accepted ${bad.size} bytes") } catch (_: IllegalArgumentException) {}
        }
        assertTrue(a.write(ByteArray(2)) >= 0)
    }

    @Test fun flushReturnsWhatItDiscarded() {
        val a = call()
        assertEquals(0, a.flush())
        repeat(6) { a.write(frame()) }
        val discarded = a.flush()
        assertTrue("discarded $discarded", discarded in 1..6 * 1920)
        val after = a.write(ByteArray(2))
        assertTrue("pending after flush $after", after in 2..400)
        assertTrue(a.isActive())
    }

    @Test fun captureFailureStopsWithAReason() {
        val failing = object : CaptureSource {
            override val sampleRate = 24000
            override fun start() = true
            override fun read(into: ShortArray) = -6
            override fun stop() {}
        }
        val a = call(failing)
        val end = SystemClock.elapsedRealtime() + 2000
        while (a.isActive() && SystemClock.elapsedRealtime() < end) Thread.sleep(10)
        assertFalse(a.isActive())
        assertEquals("capture_failed", a.stopReason)
        assertEquals("Microphone stopped", errorOf(a))
    }

    @Test fun captureThatCannotStartFailsStart() {
        val dead = object : CaptureSource {
            override val sampleRate = 24000
            override fun start() = false
            override fun read(into: ShortArray) = -1
            override fun stop() {}
        }
        val a = CallAudio(context, dead).also { opened += it }
        assertFalse(a.start())
        assertFalse(a.isActive())
        assertEquals("capture_failed", a.stopReason)
    }

    @Test fun closeIsIdempotent() {
        val a = call()
        a.write(frame())
        a.close()
        a.close()
        assertFalse(a.isActive())
        assertEquals("closed", a.stopReason)
        assertNull(a.readFrame())
        assertEquals(-1, a.write(frame()))
        assertEquals(0, a.flush())
        assertEquals(0f, a.level(), 0f)
        a.clearCapture()
        for (bad in listOf(ByteArray(0), ByteArray(1921), ByteArray(3))) assertEquals(-1, a.write(bad))
    }

    @Test fun closeDuringStartReleasesWhatStartOpened() {
        val src = object : CaptureSource {
            override val sampleRate = 24000
            val inStart = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            @Volatile var started = false
            @Volatile var stoppedAfterStart = false
            override fun start(): Boolean {
                inStart.countDown()
                release.await()
                started = true
                return true
            }
            override fun read(into: ShortArray) = -1
            override fun stop() { if (started) stoppedAfterStart = true }
        }
        val a = CallAudio(context, src).also { opened += it }
        var result: Boolean? = null
        val starter = Thread { result = a.start() }.also { it.start() }
        assertTrue(src.inStart.await(3, java.util.concurrent.TimeUnit.SECONDS))
        a.close()
        src.release.countDown()
        starter.join(3000)
        assertEquals(false, result)
        assertTrue("capture was stopped after it started", src.stoppedAfterStart)
        assertFalse(a.isActive())
        assertEquals("closed", a.stopReason)
    }

    @Test fun closeKeepsAnEarlierStopReason() {
        val failing = object : CaptureSource {
            override val sampleRate = 24000
            override fun start() = true
            override fun read(into: ShortArray) = -6
            override fun stop() {}
        }
        val a = call(failing)
        Thread.sleep(300)
        a.close()
        assertEquals("capture_failed", a.stopReason)
    }

    @Test fun closeBeforeStartAndMicStaysLazy() {
        val a = CallAudio(context).also { opened += it }
        a.close()
        assertEquals("closed", a.stopReason)
        assertFalse(a.start())
    }

    /**
     * Pauses [source] after [frames] more. They are in the queue on return: the capture thread asks again only when it has put
     * the last one there, and of two empty answers the second was asked for after this began.
     */
    private fun pauseAfter(source: FastSource, frames: Int) {
        source.left.set(frames)
        source.paused = true
        val before = source.empty.get()
        eventually { source.empty.get() >= before + 2 }
    }

    @Test fun captureDroppedCountsEvictionsAndClearResets() {
        val src = FastSource()
        val a = call(src)
        eventually { a.captureDropped > 20 }
        pauseAfter(src, 0)
        a.clearCapture()
        assertEquals(0, a.captureDropped)
        assertNull(a.readFrame())
        pauseAfter(src, 8)
        assertEquals("8 frames fit without eviction", 0, a.captureDropped)
        pauseAfter(src, 12)
        assertEquals(12, a.captureDropped)
        var kept = 0
        while (a.readFrame() != null) kept++
        assertEquals("frames kept", 8, kept)
    }

    /** What upstream's VoiceCall reads as backlog_bytes through the overlay's AndroidAudio. */
    @Test fun queuedCaptureBytesIsTheCaptureWaitingToBeRead() {
        val src = FastSource()
        val a = call(src)
        Thread.sleep(300)
        assertEquals("a full queue", 8 * 1920, a.queuedCaptureBytes())
        src.paused = true
        Thread.sleep(50)
        assertNotNull(a.readFrame())
        assertEquals(7 * 1920, a.queuedCaptureBytes())
        a.clearCapture()
        assertEquals(0, a.queuedCaptureBytes())
        src.paused = false
        Thread.sleep(100)
        assertTrue("queued ${a.queuedCaptureBytes()}", a.queuedCaptureBytes() > 0 && a.queuedCaptureBytes() % 1920 == 0)
        a.close()
        assertEquals(0, a.queuedCaptureBytes())
    }

    @Test fun losingAudioFocusEndsTheCall() {
        // The test steals focus with an AudioFocusRequest, which API 24 and 25 do not have.
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 26)
        // Android 15 only grants audio focus to an app in the foreground.
        androidx.test.core.app.ActivityScenario.launch<ControlActivity>(
            android.content.Intent(context, ControlActivity::class.java),
        ).use { runFocusTest() }
    }

    private fun runFocusTest() {
        val a = call()
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val thief = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener {}
            .build()
        try {
            assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, am.requestAudioFocus(thief))
            val end = SystemClock.elapsedRealtime() + 3000
            while (a.isActive() && SystemClock.elapsedRealtime() < end) Thread.sleep(20)
            assertFalse(a.isActive())
            assertEquals("focus_lost", a.stopReason)
            assertEquals("the microphone is not what stopped", "Call audio stopped", errorOf(a))
        } finally {
            am.abandonAudioFocusRequest(thief)
        }
    }

    /** What a manual call says that ends with [a]: the packaged Python over the real CallAudio. */
    private fun errorOf(a: CallAudio): String {
        Startup.ensurePython(context)
        val builtins = Python.getInstance().builtins
        val names = builtins.callAttr("dict")
        builtins.callAttr("exec", """
            |from androidtv import voice
            |def error(bridge):
            |    try:
            |        voice.AndroidAudio(bridge).write(bytes(1920))
            |    except voice.AudioStopped as e:
            |        return voice.error_text(e)
            |""".trimMargin(), names)
        return names.callAttr("get", "error").call(a).toString()
    }

    // ---- Call screen and session (Task 4). A fake engine stands in for Muse; nothing connects. ----

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private class FakeEngine(val releaseOnHangUp: Boolean = true) : CallEngine {
        val runs = AtomicInteger()
        val hangUps = AtomicInteger()
        @Volatile var listener: CallListener? = null
        @Volatile var audio: CallAudio? = null
        @Volatile var options: String? = null
        @Volatile var result: JSONObject = JSONObject().put("ok", true).put("reason", "hung_up")
        val release = CountDownLatch(1)
        override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
            this.audio = audio; this.listener = listener; options = optionsJson
            runs.incrementAndGet()
            release.await(30, java.util.concurrent.TimeUnit.SECONDS)
            return result
        }
        /** The runs among [runs] that were video calls. */
        val videoRuns = AtomicInteger()
        @Volatile var video: CallVideo? = null
        override fun runVideo(audio: CallAudio, video: CallVideo, listener: CallListener, optionsJson: String): JSONObject {
            this.video = video
            videoRuns.incrementAndGet()
            return run(audio, listener, optionsJson)
        }
        /** Refuses the first [refuse] requests, as Python does before its call has started. */
        @Volatile var refuse = 0
        override fun hangUp(): Boolean {
            val n = hangUps.incrementAndGet()
            if (n <= refuse) return false
            if (releaseOnHangUp) release.countDown()
            return true
        }
        fun emit(json: String) = listener!!.onEvent(json)
    }

    private val savedEngine = CallSession.engine
    private val savedFactory = CallSession.audioFactory
    private val savedCheck = CallSession.permissionCheck
    private val savedRequest = CallActivity.requestMic
    private val savedVideoFactory = CallSession.videoFactory
    private val savedVideoCheck = CallSession.videoCheck

    private fun useFake(engine: FakeEngine, noticeSeen: Boolean = true) {
        // A fake call still needs a microphone to start; the mic rule has tests of its own, and this keeps the
        // suite meaningful on a device without one.
        Hardware.micOverride = true
        CallSession.engine = engine
        CallSession.audioFactory = { CallAudio(it, WavCapture(wav())) }
        CallSession.permissionCheck = { true }
        context.getSharedPreferences(CallActivity.PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(CallActivity.NOTICE_KEY, noticeSeen).commit()
    }

    @After fun restoreCallSession() {
        CallSession.hangUp()
        (CallSession.engine as? FakeEngine)?.release?.countDown()
        eventually(5000) { !CallSession.isActive() }
        CallSession.engine = savedEngine
        CallSession.audioFactory = savedFactory
        CallSession.permissionCheck = savedCheck
        CallActivity.requestMic = savedRequest
        CallSession.videoFactory = savedVideoFactory
        CallSession.videoCheck = savedVideoCheck
        Hardware.micOverride = null
        Hardware.recognizerOverride = null
    }

    private fun eventually(millis: Long = 5000, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + millis
        while (!check()) {
            if (SystemClock.elapsedRealtime() > end) throw AssertionError("condition not met in ${millis} ms")
            Thread.sleep(20)
        }
    }

    /** These tests assert where focus lands, which only happens outside touch mode; an earlier tap can leave the device in it. */
    private fun leaveTouchMode() = instrumentation.setInTouchMode(false)

    private fun <T> onMain(block: () -> T): T {
        var out: Any? = null
        instrumentation.runOnMainSync { out = block() }
        @Suppress("UNCHECKED_CAST") return out as T
    }

    private fun tagged(activity: android.app.Activity, tag: String): View? =
        onMain { activity.window.decorView.findViewWithTag<View>(tag) }
    private fun focused(activity: android.app.Activity, tag: String): Boolean =
        onMain { activity.window.decorView.findViewWithTag<View>(tag)?.isFocused == true }
    private fun visibility(activity: android.app.Activity, tag: String): Int? =
        tagged(activity, tag)?.let { v -> onMain { v.visibility } }
    private fun enabled(activity: android.app.Activity, tag: String): Boolean =
        tagged(activity, tag)!!.let { v -> onMain { v.isEnabled } }
    private fun textOf(activity: android.app.Activity, tag: String): String =
        onMain { (activity.window.decorView.findViewWithTag<View>(tag) as? TextView)?.text?.toString().orEmpty() }
    private fun click(activity: android.app.Activity, tag: String) =
        instrumentation.runOnMainSync { activity.window.decorView.findViewWithTag<View>(tag).performClick() }

    private class QuietSender : ChatSender {
        override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int) = JSONObject().put("ok", true)
        override fun sendVoice(wav: ByteArray, waitS: Int) = JSONObject().put("ok", true)
        override fun upload(name: String, bytes: ByteArray, mime: String) = JSONObject().put("ok", true)
        override fun history(limit: Int) = JSONObject().put("ok", true).put("messages", org.json.JSONArray())
    }

    // ---- Voice notes (Task 6). Fake senders and a WAV-file microphone; nothing connects to Muse. ----

    private class VoiceSender(val reply: String = "voice reply", val gate: CountDownLatch? = null) : ChatSender {
        val wavs = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val texts = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): JSONObject { texts += text; return JSONObject().put("ok", true).put("reply", "text reply") }
        override fun sendVoice(wav: ByteArray, waitS: Int): JSONObject {
            wavs += wav; gate?.await(20, java.util.concurrent.TimeUnit.SECONDS)
            return JSONObject().put("ok", true).put("reply", reply)
        }
        override fun upload(name: String, bytes: ByteArray, mime: String) = JSONObject().put("ok", true)
        override fun history(limit: Int) = JSONObject().put("ok", true).put("messages", org.json.JSONArray())
    }

    private fun tone16k(seconds: Int): File {
        val n = 16000 * seconds
        val pcm = ByteArray(n * 2)
        for (i in 0 until n) { val v = (9000 * sin(2 * PI * 440 * i / 16000)).toInt(); pcm[2 * i] = v.toByte(); pcm[2 * i + 1] = (v shr 8).toByte() }
        return File(context.cacheDir, "tone16k.wav").also { it.writeBytes(Wav.encode(pcm, 16000)) }
    }

    private fun voiceNoteFiles() = context.cacheDir.listFiles { f -> f.name.startsWith("voice-note") }.orEmpty().toList()

    private val savedFactory2 = ChatPage.recorderFactory
    @After fun restoreVoice() { ChatPage.recorderFactory = savedFactory2; ChatModel.reset(); voiceNoteFiles().forEach { it.delete() } }

    private fun useWavMic() { ChatPage.recorderFactory = { VoiceNoteRecorder(it, WavCapture(tone16k(5), 16000)) } }

    private fun chatIntent() = Intent(context, ControlActivity::class.java).putExtra("page", 5)

    @Test fun voiceNoteEntryFollowsTheMicRule() {
        val old = ChatClient.sender
        ChatClient.sender = QuietSender(); ChatModel.reset()
        try {
            Hardware.micOverride = false
            withActivity(ControlActivity::class.java, chatIntent()) { _, current ->
                eventually { tagged(current(), "chat_send") != null }
                assertNull(tagged(current(), "chat_voice"))
                assertEquals(NEEDS_MIC, textOf(current(), "chat_call_note"))
            }
            Hardware.micOverride = true
            withActivity(ControlActivity::class.java, chatIntent()) { _, current ->
                eventually { tagged(current(), "chat_send") != null }
                assertEquals("Record voice note", textOf(current(), "chat_voice"))
                assertNull(tagged(current(), "chat_call_note"))
                assertNull(tagged(current(), "chat_voice_stop"))
            }
        } finally { ChatClient.sender = old }
    }

    @Test fun voiceNoteAndDictateWaitWhileACallGoesOn() {
        val old = ChatClient.sender
        ChatClient.sender = QuietSender(); ChatModel.reset()
        try {
            val engine = FakeEngine(); useFake(engine)
            withActivity(ControlActivity::class.java, chatIntent()) { _, current ->
                eventually { tagged(current(), "chat_voice") != null && tagged(current(), "chat_dictate") != null }
                assertTrue(enabled(current(), "chat_voice")); assertTrue(enabled(current(), "chat_dictate"))
                assertTrue(CallSession.start(context))
                eventually { engine.runs.get() == 1 }
                eventually { !enabled(current(), "chat_voice") && !enabled(current(), "chat_dictate") }
                assertTrue("the call itself can still be opened", enabled(current(), "chat_call"))
                CallSession.hangUp()
                eventually { !CallSession.isActive() }
                eventually { enabled(current(), "chat_voice") && enabled(current(), "chat_dictate") }
            }
            // A chat page opened while a call goes on in the background starts with both off.
            val next = FakeEngine(); useFake(next)
            assertTrue(CallSession.start(context))
            eventually { next.runs.get() == 1 }
            withActivity(ControlActivity::class.java, chatIntent()) { _, current ->
                eventually { tagged(current(), "chat_voice") != null }
                assertFalse(enabled(current(), "chat_voice")); assertFalse(enabled(current(), "chat_dictate"))
                click(current(), "chat_voice")
                Thread.sleep(300)
                assertNull("no recording while the call has the microphone", tagged(current(), "chat_voice_stop"))
            }
        } finally { ChatClient.sender = old; ChatModel.reset() }
    }

    @Test fun voiceNoteRecordsAWavUnderTheCap() {
        Hardware.micOverride = null
        val recorder = VoiceNoteRecorder(context)
        assertTrue("start", recorder.start())
        val temp = recorder.tempFile
        assertNotNull(temp); assertTrue(temp!!.exists())
        Thread.sleep(1000)
        assertTrue(recorder.elapsedMs in 500..1500)
        val wav = recorder.stop()
        assertNotNull(wav)
        val (rate, samples) = Wav.read(wav!!)
        assertEquals(16000, rate)
        assertEquals(1, java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN).getShort(22).toInt())
        assertTrue("size ${wav.size}", wav.size in (32044 * 0.9).toInt()..(32044 * 1.1).toInt())
        assertEquals(wav.size - 44, samples.size * 2)
        assertFalse("temp file removed", temp.exists())
        assertTrue(voiceNoteFiles().isEmpty())
        assertNull("a second stop has nothing", recorder.stop())
    }

    @Test fun staleVoiceNoteFilesAreSweptAtStartAndAtAppStart() {
        voiceNoteFiles().forEach { it.delete() }
        val stale = File(context.cacheDir, "voice-note123.pcm").also { it.writeBytes(ByteArray(64)) }
        val staleWav = File(context.cacheDir, "voice-note9.wav").also { it.writeBytes(ByteArray(64)) }
        val keep = File(context.cacheDir, "other.pcm").also { it.writeBytes(ByteArray(8)) }
        try {
            VoiceNoteRecorder.sweep(context)   // what GadgetApplication.onCreate runs
            assertFalse(stale.exists()); assertFalse(staleWav.exists()); assertTrue(keep.exists())
            stale.writeBytes(ByteArray(64))
            val recorder = VoiceNoteRecorder(context, WavCapture(tone16k(2), 16000))
            assertTrue(recorder.start())
            assertFalse("a start sweeps the stale file", stale.exists())
            assertEquals(1, voiceNoteFiles().size)
            recorder.cancel()
            assertTrue(voiceNoteFiles().isEmpty())
        } finally { keep.delete(); stale.delete(); staleWav.delete() }
    }

    @Test fun aDeadMicrophoneEndsTheRecordingAndReleasesIt() {
        val ended = CountDownLatch(1)
        val stopped = AtomicInteger()
        val dead = object : CaptureSource {
            override val sampleRate = 16000
            override fun start() = true
            override fun read(into: ShortArray): Int { Thread.sleep(20); return -6 }
            override fun stop() { stopped.incrementAndGet() }
        }
        val recorder = VoiceNoteRecorder(context, dead)
        recorder.onEnded = { ended.countDown() }
        assertTrue(recorder.start())
        assertTrue(ended.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse(recorder.recording); assertEquals(0f, recorder.level(), 0f)
        assertTrue("the microphone was released", stopped.get() >= 1)
        assertNull(recorder.stop())
        assertTrue(voiceNoteFiles().isEmpty())
    }

    @Test fun aDeadMicrophoneEndsTheRecordingOnThePage() {
        Hardware.micOverride = true
        ChatPage.recorderFactory = { VoiceNoteRecorder(it, object : CaptureSource {
            override val sampleRate = 16000
            override fun start() = true
            override fun read(into: ShortArray): Int { Thread.sleep(20); return -6 }
            override fun stop() {}
        }) }
        val sender = VoiceSender(); val old = ChatClient.sender
        ChatClient.sender = sender; ChatModel.reset()
        try {
            withActivity(ControlActivity::class.java, chatIntent()) { _, current ->
                eventually { tagged(current(), "chat_voice") != null }
                click(current(), "chat_voice")
                eventually { tagged(current(), "chat_voice_stop") == null && tagged(current(), "chat_voice") != null }
                assertTrue(onMain { current().window.decorView.findViewWithTag<View>("chat_send")!!.isEnabled })
                assertTrue(sender.wavs.isEmpty())   // nothing was captured, so nothing is sent
                assertTrue(voiceNoteFiles().isEmpty())
            }
        } finally { ChatClient.sender = old }
    }

    @Test fun sendAndAttachAreDisabledWhileRecording() {
        Hardware.micOverride = true; useWavMic()
        val sender = VoiceSender(); val old = ChatClient.sender
        ChatClient.sender = sender; ChatModel.reset()
        try {
            withActivity(ControlActivity::class.java, chatIntent()) { _, current ->
                eventually { tagged(current(), "chat_voice") != null }
                click(current(), "chat_voice")
                eventually { tagged(current(), "chat_voice_stop") != null }
                for (tag in listOf("chat_send", "chat_attach", "chat_last_photo")) assertFalse(tag, onMain { current().window.decorView.findViewWithTag<View>(tag)!!.isEnabled })
                click(current(), "chat_voice_cancel")
                eventually { tagged(current(), "chat_voice") != null }
                for (tag in listOf("chat_send", "chat_attach", "chat_last_photo")) assertTrue(tag, onMain { current().window.decorView.findViewWithTag<View>(tag)!!.isEnabled })
            }
        } finally { ChatClient.sender = old }
    }

    @Test fun voiceNoteCapIsUnderTwoMiB() {
        assertEquals(1_920_044, 44 + (VoiceNoteRecorder.MAX_MS * 32).toInt())
        assertTrue(1_920_044 < 2 * 1024 * 1024)
    }

    @Test fun voiceNoteSendShowsTheReply() {
        Hardware.micOverride = true; useWavMic()
        val sender = VoiceSender(); val old = ChatClient.sender
        ChatClient.sender = sender; ChatModel.reset()
        try {
            leaveTouchMode()
            withActivity(ControlActivity::class.java, chatIntent()) { _, current ->
                eventually { tagged(current(), "chat_voice") != null }
                click(current(), "chat_voice")
                eventually { tagged(current(), "chat_voice_stop") != null }
                assertEquals("Stop and send", textOf(current(), "chat_voice_stop"))
                assertEquals("Cancel", textOf(current(), "chat_voice_cancel"))
                assertTrue("focus is on Stop and send", focused(current(), "chat_voice_stop"))
                eventually { textOf(current(), "chat_voice_time").contains("Recording") }
                Thread.sleep(1200)
                assertTrue(textOf(current(), "chat_voice_time").matches(Regex("Recording… [1-9] s")))
                click(current(), "chat_voice_stop")
                eventually { sender.wavs.size == 1 }
                eventually { onMain { ChatModel.lines.any { !it.mine && it.text == "voice reply" } } }
                val wav = sender.wavs[0]
                assertEquals(16000, Wav.read(wav).first)
                assertTrue(wav.size < 2 * 1024 * 1024)
                val lines = onMain { ChatModel.lines.map { it.text } }
                assertTrue("lines $lines", lines.any { Regex("\\(voice note, [1-9] s\\)").matches(it) })
                assertNull(tagged(current(), "chat_voice_stop"))
                eventually { voiceNoteFiles().isEmpty() }
                assertTrue(sender.texts.isEmpty())
            }
        } finally { ChatClient.sender = old }
    }

    @Test fun cancelSendsNothing() {
        Hardware.micOverride = true; useWavMic()
        val sender = VoiceSender(); val old = ChatClient.sender
        ChatClient.sender = sender; ChatModel.reset()
        try {
            leaveTouchMode()
            withActivity(ControlActivity::class.java, chatIntent()) { _, current ->
                eventually { tagged(current(), "chat_voice") != null }
                click(current(), "chat_voice")
                eventually { tagged(current(), "chat_voice_cancel") != null }
                assertEquals(1, voiceNoteFiles().size)
                click(current(), "chat_voice_cancel")
                eventually { tagged(current(), "chat_voice") != null }
                assertTrue("focus back on the record button", focused(current(), "chat_voice"))
                assertTrue(voiceNoteFiles().isEmpty())
                Thread.sleep(300)
                assertTrue(sender.wavs.isEmpty())
                assertTrue(onMain { ChatModel.lines.isEmpty() })
            }
        } finally { ChatClient.sender = old }
    }

    @Test fun leavingThePageOrTheAppCancelsTheRecording() {
        Hardware.micOverride = true; useWavMic()
        val sender = VoiceSender(); val old = ChatClient.sender
        ChatClient.sender = sender; ChatModel.reset()
        try {
            withActivity(ControlActivity::class.java, chatIntent()) { scenario, current ->
                eventually { tagged(current(), "chat_voice") != null }
                click(current(), "chat_voice")
                eventually { tagged(current(), "chat_voice_stop") != null }
                assertEquals(1, voiceNoteFiles().size)
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)   // the app is no longer visible: onStop
                eventually { voiceNoteFiles().isEmpty() }
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                eventually { tagged(current(), "chat_voice") != null }
                assertNull(tagged(current(), "chat_voice_stop"))
                // Switching to another page cancels too.
                click(current(), "chat_voice")
                eventually { tagged(current(), "chat_voice_stop") != null }
                click(current(), "nav_0")
                eventually { voiceNoteFiles().isEmpty() }
            }
            assertTrue(voiceNoteFiles().isEmpty())
            assertTrue(sender.wavs.isEmpty())
        } finally { ChatClient.sender = old }
    }

    private fun <A : android.app.Activity> withActivity(cls: Class<A>, intent: Intent = Intent(context, cls), block: (androidx.test.core.app.ActivityScenario<A>, () -> android.app.Activity) -> Unit) {
        androidx.test.core.app.ActivityScenario.launch<A>(intent).use { scenario ->
            var activity: android.app.Activity? = null
            scenario.onActivity { activity = it }
            block(scenario) { var a: android.app.Activity? = null; scenario.onActivity { a = it }; a!! }
        }
    }

    @Test fun callEntryFollowsTheMicRule() {
        val old = ChatClient.sender
        ChatClient.sender = QuietSender(); ChatModel.reset()
        try {
            val chat = Intent(context, ControlActivity::class.java).putExtra("page", 5)
            // The device as it is: the button exists exactly when a microphone does. On the Chromecast the
            // plan expects no button; that run is part of the release checks, not of this emulator run.
            withActivity(ControlActivity::class.java, chat) { _, current ->
                eventually { tagged(current(), "chat_send") != null }
                assertEquals(Hardware.callMicAvailable(context), tagged(current(), "chat_call") != null)
                if (!Hardware.callMicAvailable(context)) assertEquals(context.getString(R.string.chat_call_needs_mic), textOf(current(), "chat_call_note"))
            }
            Hardware.micOverride = false
            withActivity(ControlActivity::class.java, chat) { _, current ->
                eventually { tagged(current(), "chat_send") != null }
                assertNull(tagged(current(), "chat_call"))
                assertEquals(NEEDS_MIC, textOf(current(), "chat_call_note"))
            }
            Hardware.micOverride = true
            withActivity(ControlActivity::class.java, chat) { _, current ->
                eventually { tagged(current(), "chat_send") != null }
                assertNotNull(tagged(current(), "chat_call"))
                assertNull(tagged(current(), "chat_call_note"))
                assertEquals("Call Muse", textOf(current(), "chat_call"))
            }
        } finally { ChatClient.sender = old; ChatModel.reset() }
    }

    @Test fun callShowsStatesAndTranscriptFromEngineEvents() {
        val engine = FakeEngine(); useFake(engine)
        withActivity(CallActivity::class.java) { _, current ->
            // A TV is never in touch mode: focus must already be on Call. A phone in touch mode shows no
            // focus until the first D-pad press, which then picks the view marked focused-by-default.
            eventually { onMain { current().window.decorView.isAttachedToWindow } }
            Thread.sleep(500)
            if (onMain { current().window.decorView.isInTouchMode }) {
                if (android.os.Build.VERSION.SDK_INT >= 26) assertTrue("Call is the default focus", tagged(current(), "call_dial")!!.isFocusedByDefault)
            } else {
                try { eventually(3000) { onMain { current().currentFocus?.tag } == "call_dial" } } catch (e: AssertionError) {
                    val d = tagged(current(), "call_dial")!!
                    throw AssertionError("focus=${onMain { current().currentFocus }} touch=${onMain { d.isInTouchMode }} winFocus=${onMain { d.hasWindowFocus() }} dialFocused=${d.isFocused} focusable=${d.isFocusable} enabled=${d.isEnabled}")
                }
            }
            click(current(), "call_dial")
            eventually { engine.runs.get() == 1 }
            eventually { textOf(current(), "call_status") == "Connecting…" }
            engine.emit("""{"type":"state","state":"connecting"}""")
            engine.emit("""{"type":"state","state":"ready"}""")
            eventually { textOf(current(), "call_status") == "Listening" }
            assertTrue("Hang up is enabled", tagged(current(), "call_hangup")!!.isEnabled)
            engine.emit("""{"type":"response","response_id":"r1"}""")
            engine.emit("""{"type":"transcript","response_id":"r1","text":"Hello "}""")
            engine.emit("""{"type":"transcript","response_id":"r1","text":"there"}""")
            eventually { textOf(current(), "call_transcript") == "Hello there" }
            engine.emit("""{"type":"working","working":true}""")
            eventually { textOf(current(), "call_status") == "Thinking…" }
            engine.emit("""{"type":"working","working":false}""")
            eventually { textOf(current(), "call_status") == "Listening" }
            engine.emit("""{"type":"transcript_done","response_id":"r1","text":"Hello there."}""")
            eventually { textOf(current(), "call_transcript") == "Hello there." }
            engine.emit("""{"type":"response","response_id":"r2"}""")
            engine.emit("""{"type":"transcript_done","response_id":"r2","text":"Second."}""")
            eventually { textOf(current(), "call_transcript") == "Hello there.\n\nSecond." }
            // Playback the engine queued shows as speaking, then listening again once it has played.
            val audio = engine.audio!!
            repeat(8) { assertTrue(audio.write(ByteArray(1920)) > 0) }
            eventually { CallSession.state == "speaking" }
            // Keep the speaker fed (a full queue just refuses) so the screen has time to show it.
            eventually { audio.write(ByteArray(1920)); textOf(current(), "call_status") == "Muse is speaking" }
            eventually { CallSession.state == "listening" }
            engine.result = JSONObject().put("ok", true).put("reason", "remote_stop")
            engine.release.countDown()
            eventually { textOf(current(), "call_status") == "Call ended" }
            assertEquals("Muse ended the call", textOf(current(), "call_message"))
            assertEquals("remote_stop", CallSession.endReason)
            assertEquals("{\"full_duplex\":false}", engine.options)
            assertFalse(audio.isActive())
        }
    }

    @Test fun doubleDialStartsOneCall() {
        val engine = FakeEngine(); useFake(engine)
        withActivity(CallActivity::class.java) { _, current ->
            instrumentation.runOnMainSync {
                val dial = current().window.decorView.findViewWithTag<View>("call_dial")
                dial.performClick(); dial.performClick()
            }
            Thread.sleep(400)
            assertEquals(1, engine.runs.get())
            assertFalse("a second start is refused while the call runs", CallSession.start(context))
            Thread.sleep(200)
            assertEquals(1, engine.runs.get())
        }
    }

    /** A wake's screen closes by itself, and a press can come just then: a call would begin on a screen that goes at once. */
    @Test fun aPressOnAClosingScreenStartsNothing() {
        for ((what, allowed, noticeSeen) in listOf(Triple("a call", true, true), Triple("the permission", false, true), Triple("the notice", true, false))) for (tag in listOf("call_dial", "call_video")) {
            val engine = FakeEngine(); useFakeVideo(engine, noticeSeen)
            val microphones = AtomicInteger(); val asked = AtomicInteger()
            CallSession.audioFactory = { microphones.incrementAndGet(); CallAudio(it, WavCapture(wav())) }
            CallSession.permissionCheck = { allowed }
            CallActivity.requestMic = { asked.incrementAndGet() }
            withActivity(CallActivity::class.java) { _, current ->
                val screen = current() as CallActivity
                eventually { shown(screen, tag) && enabled(screen, tag) }
                val before = CallSession.state
                onMain {
                    screen.finish()
                    screen.window.decorView.findViewWithTag<View>(tag).performClick()
                    assertFalse("$tag: $what", CallSession.isActive() || screen.noticeDialog != null || asked.get() > 0)
                }
                eventually { screen.isDestroyed }
                stays(500, "$tag: $what, later") { !CallSession.isActive() && CallSession.state == before }
                assertEquals("$tag: $what", listOf(0, 0, 0), listOf(engine.runs.get(), microphones.get(), asked.get()))
            }
        }
    }

    @Test fun callWithoutMicPermissionExplainsAndStartsNothing() {
        val engine = FakeEngine(); useFake(engine)
        CallSession.permissionCheck = { false }
        CallActivity.requestMic = { a ->
            a.onRequestPermissionsResult(CallActivity.REQUEST_MIC, arrayOf(Manifest.permission.RECORD_AUDIO), intArrayOf(PackageManager.PERMISSION_DENIED))
        }
        val before = CallSession.state
        withActivity(CallActivity::class.java) { _, current ->
            click(current(), "call_dial")
            eventually { textOf(current(), "call_message") == "Calls need microphone permission." }
            Thread.sleep(300)
            assertEquals(0, engine.runs.get())
            assertEquals(before, CallSession.state)
            assertTrue("Call can be tried again", tagged(current(), "call_dial")!!.isEnabled)
        }
        assertFalse(CallSession.start(context))
    }

    @Test fun startRefusesWithoutAMicrophone() {
        val engine = FakeEngine(); useFake(engine)
        Hardware.micOverride = false
        assertFalse(CallSession.start(context))
        Thread.sleep(300)
        assertEquals(0, engine.runs.get())
        assertFalse(CallSession.isActive())
        assertEquals("no_mic", CallSession.endReason)
        assertEquals(NEEDS_MIC, CallSession.endMessage)
        assertEquals("the screens may show it", CallSession.endMessage, ErrorText.safe(context, CallSession.endMessage))
    }

    @Test fun refusedStartDoesNotSayCallEnded() {
        val engine = FakeEngine(); useFake(engine)
        Hardware.micOverride = false
        assertFalse(CallSession.start(context))
        assertEquals("no_mic", CallSession.endReason)
        withActivity(CallActivity::class.java) { _, current ->
            eventually { visibility(current(), "call_needs_mic") == View.VISIBLE }
            assertEquals(NEEDS_MIC, textOf(current(), "call_needs_mic"))
            assertEquals("Ready to call", textOf(current(), "call_status"))
            assertEquals("", textOf(current(), "call_message"))
        }
    }

    private fun keepsScreenOn(activity: android.app.Activity) =
        onMain { activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0 }

    @Test fun keepScreenOnFlagChangesOnlyWhenTheCallStateFlips() {
        val engine = FakeEngine(); useFake(engine)
        withActivity(CallActivity::class.java) { scenario, current ->
            fun refreshTenTimes() = instrumentation.runOnMainSync { repeat(10) { (current() as CallActivity).refresh() } }
            assertFalse("a new window starts without the flag", keepsScreenOn(current()))
            refreshTenTimes()
            assertEquals("idle refreshes change nothing", 0, (current() as CallActivity).keepOnWrites)
            click(current(), "call_dial")
            eventually { engine.runs.get() == 1 }
            engine.emit("""{"type":"state","state":"ready"}""")
            eventually { textOf(current(), "call_status") == "Listening" }
            refreshTenTimes()
            assertTrue(keepsScreenOn(current()))
            assertEquals("the flag was set once", 1, (current() as CallActivity).keepOnWrites)
            // Rotation mid-call: the new window starts without the flag and gets it once.
            scenario.recreate()
            eventually { textOf(current(), "call_status") == "Listening" }
            refreshTenTimes()
            assertTrue(keepsScreenOn(current()))
            assertEquals(1, (current() as CallActivity).keepOnWrites)
            click(current(), "call_hangup")
            eventually { textOf(current(), "call_status") == "Call ended" }
            refreshTenTimes()
            assertFalse(keepsScreenOn(current()))
            assertEquals("set once, cleared once", 2, (current() as CallActivity).keepOnWrites)
        }
    }

    @Test fun theCallButtonFollowsTheMicWhileTheScreenIsOpen() {
        val engine = FakeEngine(); useFake(engine)
        withActivity(CallActivity::class.java) { scenario, current ->
            eventually { visibility(current(), "call_dial") == View.VISIBLE && enabled(current(), "call_dial") }
            assertTrue((visibility(current(), "call_needs_mic") ?: View.GONE) == View.GONE)
            // A headset unplugged while the screen is open.
            Hardware.micOverride = false
            val screen = current() as CallActivity
            instrumentation.runOnMainSync { screen.deviceCallback.onAudioDevicesRemoved(emptyArray()) }
            eventually { visibility(current(), "call_dial") == View.GONE }
            assertEquals(View.VISIBLE, visibility(current(), "call_needs_mic"))
            assertEquals(NEEDS_MIC, textOf(current(), "call_needs_mic"))
            click(current(), "call_dial")   // even if it were reached, nothing starts
            Thread.sleep(300)
            assertEquals(0, engine.runs.get())
            // Plugged back in.
            Hardware.micOverride = true
            instrumentation.runOnMainSync { screen.deviceCallback.onAudioDevicesAdded(emptyArray()) }
            eventually { visibility(current(), "call_dial") == View.VISIBLE && enabled(current(), "call_dial") }
            assertEquals(View.GONE, visibility(current(), "call_needs_mic"))
            assertEquals("no refusal text left over", "", textOf(current(), "call_message"))
            // Unplugged while the screen was in the background: it checks again when it comes back.
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            Hardware.micOverride = false
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            eventually { visibility(current(), "call_dial") == View.GONE }
            assertEquals(View.VISIBLE, visibility(current(), "call_needs_mic"))
        }
    }

    @Test fun aHeadsetLostMidCallLeavesNoCallButton() {
        val engine = FakeEngine(); useFake(engine)
        withActivity(CallActivity::class.java) { _, current ->
            dialAndWaitForRun(current, engine)
            Hardware.micOverride = false
            val screen = current() as CallActivity
            instrumentation.runOnMainSync {
                CallSession.deviceCallback.onAudioDevicesRemoved(emptyArray())
                screen.deviceCallback.onAudioDevicesRemoved(emptyArray())
            }
            eventually { textOf(current(), "call_message") == "Microphone disconnected" }
            engine.release.countDown()
            eventually { !CallSession.isActive() }
            Thread.sleep(300)
            assertEquals(View.GONE, visibility(current(), "call_dial"))
            assertEquals(View.VISIBLE, visibility(current(), "call_needs_mic"))
            assertEquals("Microphone disconnected", textOf(current(), "call_message"))
        }
    }

    @Test fun callStaysOffWhileTheLastCallWindsDown() {
        val engine = FakeEngine(releaseOnHangUp = false); useFake(engine)
        withActivity(CallActivity::class.java) { _, current ->
            dialAndWaitForRun(current, engine)
            click(current(), "call_hangup")
            eventually { textOf(current(), "call_status") == "Call ended" }
            Thread.sleep(300)
            assertTrue("the engine is still winding down", CallSession.isActive())
            assertFalse("Call waits for the engine", enabled(current(), "call_dial"))
            engine.release.countDown()
            eventually { enabled(current(), "call_dial") }
            // A TV (no touch mode) lands on Call again.
            if (!onMain { current().window.decorView.isInTouchMode }) {
                eventually(3000) { onMain { current().currentFocus?.tag } == "call_dial" }
            }
        }
    }

    @Test fun theScreenStaysOnOnlyDuringACall() {
        val engine = FakeEngine(); useFake(engine)
        val keepOn = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        fun on(a: android.app.Activity) = onMain { a.window.attributes.flags and keepOn != 0 }
        withActivity(CallActivity::class.java) { _, current ->
            assertFalse(on(current()))
            dialAndWaitForRun(current, engine)
            assertTrue("kept on while the call is live", on(current()))
            click(current(), "call_hangup")
            eventually { CallSession.state == "ended" }
            eventually { !on(current()) }
        }
    }

    @Test fun firstCallShowsTheOneCallNotice() {
        val engine = FakeEngine(); useFake(engine, noticeSeen = false)
        context.getSharedPreferences(CallActivity.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        withActivity(CallActivity::class.java) { _, current ->
            click(current(), "call_dial")
            eventually { (current() as CallActivity).noticeDialog?.isShowing == true }
            Thread.sleep(300)
            assertEquals("nothing is dialed before OK", 0, engine.runs.get())
            val dialog = (current() as CallActivity).noticeDialog!!
            val shown = onMain { dialog.findViewById<TextView>(android.R.id.message).text.toString() }
            assertEquals("Muse can be on one call at a time. Calling from here ends a call that's going on in the Muse app.", shown)
            instrumentation.runOnMainSync { dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick() }
            eventually { engine.runs.get() == 1 }
            assertTrue(context.getSharedPreferences(CallActivity.PREFS, Context.MODE_PRIVATE).getBoolean("call_notice_shown", false))
            click(current(), "call_hangup")
            eventually { CallSession.state == "ended" }
            // Seen once: the next call goes straight out.
            click(current(), "call_dial")
            Thread.sleep(300)
            assertNull((current() as CallActivity).noticeDialog)
        }
    }

    @Test fun cancelingTheNoticeDialsNothing() {
        val engine = FakeEngine(); useFake(engine, noticeSeen = false)
        withActivity(CallActivity::class.java) { _, current ->
            click(current(), "call_dial")
            eventually { (current() as CallActivity).noticeDialog?.isShowing == true }
            val dialog = (current() as CallActivity).noticeDialog!!
            instrumentation.runOnMainSync { dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick() }
            Thread.sleep(300)
            assertEquals(0, engine.runs.get())
            assertFalse(context.getSharedPreferences(CallActivity.PREFS, Context.MODE_PRIVATE).getBoolean("call_notice_shown", false))
        }
    }

    @Test fun recreateKeepsTheCall() {
        val engine = FakeEngine(); useFake(engine)
        withActivity(CallActivity::class.java) { scenario, current ->
            click(current(), "call_dial")
            eventually { engine.runs.get() == 1 }
            engine.emit("""{"type":"state","state":"ready"}""")
            engine.emit("""{"type":"response","response_id":"r1"}""")
            engine.emit("""{"type":"transcript","response_id":"r1","text":"Still here"}""")
            eventually { textOf(current(), "call_transcript") == "Still here" }
            scenario.recreate()
            eventually { textOf(current(), "call_status") == "Listening" }
            assertEquals("Still here", textOf(current(), "call_transcript"))
            assertEquals(1, engine.runs.get())
            assertFalse(tagged(current(), "call_dial")!!.isEnabled)
            // A TV (no touch mode) lands on Hang up after the screen is rebuilt mid-call.
            if (!onMain { current().window.decorView.isInTouchMode }) {
                eventually(3000) { onMain { current().currentFocus?.tag } == "call_hangup" }
            }
            click(current(), "call_hangup")
            eventually { textOf(current(), "call_status") == "Call ended" }
            assertEquals("hung_up", CallSession.endReason)
            eventually(1000) { engine.hangUps.get() >= 1 }
        }
    }

    @Test fun localReasonWinsAndStartWaitsForTheEngineToReturn() {
        val engine = FakeEngine(releaseOnHangUp = false); useFake(engine)
        assertTrue(CallSession.start(context))
        eventually { engine.runs.get() == 1 }
        val audio = engine.audio!!
        CallSession.hangUp("mic_lost")
        // Immediately: the screen says ended and the reason is set, while the engine is still running.
        assertEquals("ended", CallSession.state)
        assertEquals("mic_lost", CallSession.endReason)
        assertEquals("Microphone disconnected", CallSession.endMessage)
        eventually(1000) { !audio.isActive() }
        eventually(1000) { engine.hangUps.get() >= 1 }
        CallSession.hangUp("left_screen") // the first local reason stays
        assertFalse("no second engine run while the first is on its worker", CallSession.start(context))
        assertEquals(1, engine.runs.get())
        engine.result = JSONObject().put("ok", false).put("error", "Microphone stopped")
        engine.release.countDown()
        eventually { !CallSession.isActive() }
        assertEquals("mic_lost", CallSession.endReason)
        assertEquals("Microphone disconnected", CallSession.endMessage)
        val again = FakeEngine(); useFake(again)
        assertTrue(CallSession.start(context))
        eventually { again.runs.get() == 1 }
    }

    @Test fun hangUpIsResentUntilTheEngineAcceptsItThenStops() {
        val engine = FakeEngine(releaseOnHangUp = true); engine.refuse = 2; useFake(engine)
        assertTrue(CallSession.start(context))
        eventually { engine.runs.get() == 1 }
        CallSession.hangUp()
        eventually(3000) { !CallSession.isActive() }
        assertEquals(3, engine.hangUps.get())
        Thread.sleep(400)
        assertEquals("no re-send after it was accepted or the call ended", 3, engine.hangUps.get())
    }

    @Test fun engineResultsMapToReasonsAndMessages() {
        val cases = listOf(
            JSONObject().put("ok", true).put("reason", "remote_end") to ("remote_end" to "Muse ended the call"),
            JSONObject().put("ok", true).put("reason", "idle_timeout") to ("idle_timeout" to "Call ended after a quiet stretch"),
            JSONObject().put("ok", true).put("reason", "overall_timeout") to ("overall_timeout" to "Call reached its time limit"),
            JSONObject().put("ok", true).put("reason", "media_lost") to ("media_lost" to "The connection was lost"),
            JSONObject().put("ok", true).put("reason", "hung_up") to ("hung_up" to "Call ended"),
            JSONObject().put("ok", false).put("error", "Muse didn't pick up in time") to ("error" to "Muse didn't pick up in time"),
            JSONObject().put("ok", false).put("error", "Not connected to Muse") to ("error" to "Not connected to Muse. Start the service first."),
        )
        for ((result, expected) in cases) {
            val engine = FakeEngine(); engine.result = result; useFake(engine)
            engine.release.countDown()
            assertTrue(CallSession.start(context))
            eventually { CallSession.state == "ended" }
            assertEquals(expected.first, CallSession.endReason)
            assertEquals(expected.second, CallSession.endMessage)
        }
    }

    @Test fun anEngineThatThrowsEndsTheCallWithAGenericMessage() {
        val engine = object : CallEngine {
            override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject = throw IllegalStateException("secret")
            override fun runVideo(audio: CallAudio, video: CallVideo, listener: CallListener, optionsJson: String): JSONObject = throw IllegalStateException("secret")
            override fun hangUp() = true
        }
        useFake(FakeEngine()); CallSession.engine = engine
        assertTrue(CallSession.start(context))
        eventually { CallSession.state == "ended" }
        assertEquals("error", CallSession.endReason)
        assertEquals("Something went wrong", CallSession.endMessage)
    }

    @Test fun anEngineErrorWithAClassNameIsNotShown() {
        val engine = FakeEngine().also { it.result = JSONObject().put("ok", false).put("error", "The call failed (CancelledError)"); it.release.countDown() }
        useFake(engine)
        assertTrue(CallSession.start(context))
        // The first start in a fresh process also starts Python, which can take a while on a cold emulator.
        eventually(30000) { CallSession.state == "ended" }
        assertEquals("error", CallSession.endReason)
        assertEquals("Something went wrong", CallSession.endMessage)
    }

    @Test fun anAlarmDuringACallWaitsForItsEnd() {
        val engine = FakeEngine(); useFake(engine)
        val alarm = Alarm("during-a-call", "Tea", null, 0, emptySet(), 0)
        withActivity(CallActivity::class.java) { _, current ->
            assertTrue(CallSession.start(context))
            eventually { engine.runs.get() == 1 }
            onMain { Ringer.ring(context, alarm) }
            Thread.sleep(700)   // a sound that took the call's place would have ended it by now
            assertTrue("the call goes on", CallSession.isLive())
            assertTrue("the call screen stays", current() is CallActivity)
            assertTrue(onMain { Ringer.ringing.isEmpty() && Ringer.held.size == 1 })
            onMain { CallSession.hangUp() }
            eventually { onMain { Ringer.ringing.singleOrNull()?.label == "Tea" } }
            onMain { Ringer.stop() }
            eventually { GadgetApplication.visibleActivity.get() !is AlarmActivity }
        }
    }

    // ---- A call that Muse refuses ----

    private val refusedText = "Muse refused the call (HTTP 404). Calls may not be turned on for your account yet."

    /** Ends every call at once with [error], and with [code] beside it as Python gives it. */
    private fun useRefusing(error: String, code: String?) {
        useFake(FakeEngine())
        CallSession.engine = object : CallEngine {
            override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject =
                JSONObject().put("ok", false).put("error", error).apply { code?.let { put("code", it) } }
            override fun runVideo(audio: CallAudio, video: CallVideo, listener: CallListener, optionsJson: String) = run(audio, listener, optionsJson)
            override fun hangUp() = false
        }
    }

    @Test fun aRefusedCallSaysWhyAndOffersAnotherWay() {
        useRefusing(refusedText, "calls_refused")
        withActivity(CallActivity::class.java) { _, current ->
            click(current(), "call_dial")
            eventually(30000) { CallSession.state == "ended" }
            assertEquals("refused", CallSession.endReason)
            eventually { textOf(current(), "call_message") == refusedText }
            assertTrue("another way to talk to Muse", shown(current(), "call_fallback"))
            assertTrue("a later try is allowed", enabled(current(), "call_dial"))
        }
    }

    @Test fun theOtherWayOpensWhatThisDeviceCanDo() {
        useRefusing(refusedText, "calls_refused")
        withActivity(CallActivity::class.java) { _, current ->
            click(current(), "call_dial")
            eventually(30000) { CallSession.state == "ended" }
            eventually { shown(current(), "call_fallback") }
            click(current(), "call_fallback")
            val expected = if (Hardware.recognizerAvailable(context)) VoiceActivity::class.java else ControlActivity::class.java
            eventually { expected.isInstance(GadgetApplication.visibleActivity.get()) }
            instrumentation.runOnMainSync { GadgetApplication.visibleActivity.get()?.finish() }
        }
    }

    @Test fun anotherFailureOffersNoOtherWay() {
        useRefusing("Muse didn't pick up in time", null)
        withActivity(CallActivity::class.java) { _, current ->
            click(current(), "call_dial")
            eventually(30000) { CallSession.state == "ended" }
            assertEquals("error", CallSession.endReason)
            eventually { textOf(current(), "call_message") == "Muse didn't pick up in time" }
            assertFalse(shown(current(), "call_fallback"))
        }
    }

    // ---- The calls that Hey Muse starts, as the session sees them; WakeDeviceTest has the whole way. ----

    /** A TV opens its call screen for a wake call; these tests are about the session alone. */
    private fun withoutWakeScreen(block: () -> Unit) {
        val open = CallActivity.openScreen; val wait = CallSession.screenWaitMs
        CallActivity.openScreen = { _, _ -> }; CallSession.screenWaitMs = 60_000
        try { block() } finally {
            CallSession.endWakeCall("hung_up", null)
            instrumentation.waitForIdleSync()
            CallActivity.openScreen = open; CallSession.screenWaitMs = wait
        }
    }

    @Test fun wakeCallEndsMapToReasonsAndMessages() = withoutWakeScreen {
        useFake(FakeEngine())
        val generic = "Something went wrong"
        val cases = listOf(
            ("no_speech" to null) to ("no_speech" to "No speech heard"),
            ("capture_backlog" to null) to ("capture_backlog" to "Call ended"),
            ("stopped" to null) to ("stopped" to "Call ended"),
            ("hung_up" to null) to ("hung_up" to "Call ended"),
            (null to null) to ("hung_up" to "Call ended"),
            ("idle_timeout" to null) to ("idle_timeout" to "Call ended after a quiet stretch"),
            (null to "Not connected to Muse") to ("error" to "Not connected to Muse. Start the service first."),
            (null to "Microphone stopped") to ("error" to "Microphone stopped"),
            (null to "The call failed (TimeoutError)") to ("error" to generic),
            (null to "") to ("error" to generic),
        )
        for ((given, expected) in cases) {
            assertTrue(CallSession.beginWakeCall(context))
            assertEquals("connecting", CallSession.state); assertEquals("wake", CallSession.origin); assertTrue(CallSession.isActive())
            assertNull(CallSession.endReason); assertNull(CallSession.endMessage)
            CallSession.endWakeCall(given.first, given.second)
            assertFalse(CallSession.isActive()); assertEquals("ended", CallSession.state)
            assertEquals("$given", expected, CallSession.endReason to CallSession.endMessage)
            CallSession.endWakeCall("remote_end", null)
            assertEquals("a second end changes nothing", expected, CallSession.endReason to CallSession.endMessage)
        }
    }

    @Test fun aWakeCallIsHungUpThroughTheEngineAndKeepsItsMicrophone() = withoutWakeScreen {
        val engine = FakeEngine(); engine.refuse = 2; useFake(engine)
        val audio = CallAudio(context, WavCapture(wav())).also { opened += it }
        assertTrue(audio.startListening())
        assertTrue(CallSession.beginWakeCall(context, audio))
        eventually { CallSession.level() > 0.1f }
        CallSession.onEngineEvent("""{"type":"state","state":"ready"}""")
        assertEquals("listening", CallSession.state)
        CallSession.hangUp()
        assertEquals("ended", CallSession.state); val ended = CallSession.endedAt
        assertEquals("the level is not the call's any more", 0f, CallSession.level())
        eventually { engine.hangUps.get() == 3 }   // asked until it was accepted
        Thread.sleep(300)
        assertEquals(3, engine.hangUps.get()); assertEquals("no engine run for it", 0, engine.runs.get())
        assertTrue("until the engine is done", CallSession.isActive())
        assertTrue("Hey Muse goes on with it", audio.isActive())
        CallSession.endWakeCall("remote_end", null)
        assertFalse(CallSession.isActive())
        assertEquals("the local reason wins", "hung_up", CallSession.endReason)
        assertEquals("it ended with the hang-up", ended, CallSession.endedAt)
        assertTrue(audio.isActive())
    }

    @Test fun oneCallAtATimeWhoeverStartsIt() = withoutWakeScreen {
        val engine = FakeEngine(); useFake(engine)
        assertTrue(CallSession.start(context))
        eventually { engine.runs.get() == 1 }
        assertFalse("a manual call is going on", CallSession.beginWakeCall(context))
        assertEquals("manual", CallSession.origin)
        // What a wake call says is not for a manual one.
        CallSession.onEngineEvent("""{"type":"state","state":"ready"}""")
        CallSession.endWakeCall("remote_end", null)
        assertEquals("connecting", CallSession.state); assertTrue(CallSession.isActive())
        CallSession.hangUp()
        eventually { !CallSession.isActive() }
        assertTrue(CallSession.beginWakeCall(context))
        assertFalse("a wake call is going on", CallSession.start(context))
        assertFalse(CallSession.beginWakeCall(context))
        engine.emit("""{"type":"transcript","response_id":"r","text":"from the last call"}""")
        assertEquals("", CallSession.transcript)
        assertEquals("wake", CallSession.origin); assertEquals(1, engine.runs.get())
    }

    private val isTv get() = Hardware.isTv(context)

    private fun pressHome() {
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME")
            .let { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { s -> s.readBytes() } }
    }

    /** The real service on the unpaired emulator; stopped afterwards. */
    private fun withService(block: () -> Unit) {
        instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
            .let { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { s -> s.readBytes() } }
        instrumentation.runOnMainSync { GadgetService.start(context) }
        try {
            eventually(15000) { GadgetService.foregroundTypeForTest() >= 0 }
            block()
        } finally {
            instrumentation.runOnMainSync { GadgetService.stop(context) }
            eventually(10000) { GadgetService.foregroundTypeForTest() < 0 }
        }
    }

    private fun dialAndWaitForRun(current: () -> android.app.Activity, engine: FakeEngine) {
        click(current(), "call_dial")
        eventually { engine.runs.get() == 1 }
        engine.emit("""{"type":"state","state":"ready"}""")
        eventually { CallSession.state == "listening" }
    }

    @Test fun tvLeavingTheCallScreenHangsUp() {
        org.junit.Assume.assumeTrue(isTv)
        val engine = FakeEngine(); useFake(engine)
        withActivity(CallActivity::class.java) { _, current ->
            dialAndWaitForRun(current, engine)
            val audio = engine.audio!!
            pressHome()
            eventually(1000) { CallSession.state == "ended" }
            assertEquals("left_screen", CallSession.endReason)
            eventually(1000) { !audio.isActive() }
        }
    }

    @Test fun phoneCallKeepsGoingWithAHangUpNotification() {
        org.junit.Assume.assumeFalse(isTv)
        val engine = FakeEngine(); useFake(engine)
        withService {
            withActivity(CallActivity::class.java) { _, current ->
                dialAndWaitForRun(current, engine)
                pressHome()
                Thread.sleep(1500)
                assertEquals("listening", CallSession.state)
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                lateinit var hang: android.app.Notification.Action
                eventually { hang = manager.activeNotifications.flatMap { it.notification.actions?.toList().orEmpty() }
                    .firstOrNull { it.title?.toString() == "Hang up" } ?: return@eventually false; true }
                val note = manager.activeNotifications.first { it.notification.actions?.any { a -> a.title?.toString() == "Hang up" } == true }
                assertEquals("On a call with Muse", note.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
                    ?: note.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString())
                hang.actionIntent.send()
                eventually(3000) { CallSession.state == "ended" }
                assertEquals("hung_up", CallSession.endReason)
                eventually { manager.activeNotifications.none { it.notification.actions?.any { a -> a.title?.toString() == "Hang up" } == true } }
                Thread.sleep(500)
                assertTrue("the service keeps running after a hang-up in the background", GadgetService.foregroundTypeForTest() >= 0)
            }
        }
    }

    /** The in-call notification on Android 14+ can be swiped away: that hangs up, as its Hang up action does. */
    @Test fun dismissingTheCallNotificationHangsUp() {
        val engine = FakeEngine(); useFake(engine)
        withService {
            withActivity(CallActivity::class.java) { _, current ->
                dialAndWaitForRun(current, engine)
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                lateinit var note: android.app.Notification
                eventually { note = manager.activeNotifications.map { it.notification }
                    .firstOrNull { n -> n.actions?.any { it.title?.toString() == "Hang up" } == true } ?: return@eventually false; true }
                assertNotNull("the in-call notification hangs up when dismissed", note.deleteIntent)
                note.deleteIntent.send()
                eventually(3000) { CallSession.state == "ended" }
                assertEquals("hung_up", CallSession.endReason)
            }
        }
    }

    /** Dropping the microphone type after a call can be refused while the app is in the background: the service stays. */
    @Test fun aRefusedServiceTypeChangeAfterACallKeepsTheService() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 30)
        val mic = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val engine = FakeEngine(); useFake(engine)
        val system = GadgetService.startForegroundTyped
        withService {
            try {
                assertTrue(CallSession.start(context))
                eventually { engine.runs.get() == 1 }
                eventually { GadgetService.foregroundTypeForTest() and mic != 0 }
                GadgetService.startForegroundTyped = { service, id, note, type ->
                    if (type and mic == 0) throw IllegalStateException("refused") else system(service, id, note, type)
                }
                CallSession.hangUp()
                eventually(3000) { !CallSession.isActive() }
                Thread.sleep(500)
                assertTrue("the service keeps running", GadgetService.foregroundTypeForTest() >= 0)
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                eventually { manager.activeNotifications.none { it.notification.actions?.any { a -> a.title?.toString() == "Hang up" } == true } }
                // Allowed again (back in the foreground): the next refresh drops the type.
                GadgetService.startForegroundTyped = system
                GadgetService.playbackActive(false)
                eventually { GadgetService.foregroundTypeForTest() and mic == 0 }
            } finally { GadgetService.startForegroundTyped = system }
        }
    }

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command)
            .let { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { s -> s.readBytes() } }
    }

    @Test fun phoneCallEndsOnHomeWhenNotificationsAreOff() {
        org.junit.Assume.assumeFalse(isTv)
        val engine = FakeEngine(); useFake(engine)
        val saved = GadgetService.notificationCheck
        withService {
            try {
                // Denying POST_NOTIFICATIONS restarts the process, so the check is swapped instead.
                GadgetService.notificationCheck = { _, _ -> false }
                withActivity(CallActivity::class.java) { _, current ->
                    dialAndWaitForRun(current, engine)
                    val audio = engine.audio!!
                    pressHome()
                    eventually(3000) { CallSession.state == "ended" }
                    assertEquals("left_screen", CallSession.endReason)
                    eventually(1000) { !audio.isActive() }
                }
            } finally { GadgetService.notificationCheck = saved }
        }
    }

    @Test fun theNotificationCheckFollowsTheSystemSwitch() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        assertEquals(manager.areNotificationsEnabled(), GadgetService.notificationsVisible(context))
    }

    @Test fun aRedialRightAfterTheEndKeepsTheMicrophoneType() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 30)
        val mic = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        withService {
            repeat(5) {
                val engine = FakeEngine(); useFake(engine)
                assertTrue(CallSession.start(context))
                eventually { engine.runs.get() == 1 }
                CallSession.hangUp()
                eventually(3000) { !CallSession.isActive() }
                val next = FakeEngine(); useFake(next)
                assertTrue(CallSession.start(context))
                eventually { next.runs.get() == 1 }
                Thread.sleep(300)
                assertTrue("mic type on the new call", GadgetService.foregroundTypeForTest() and mic != 0)
                CallSession.hangUp()
                next.release.countDown()
                eventually(3000) { !CallSession.isActive() }
            }
        }
    }

    @Test fun microphoneServiceTypeOnlyDuringTheCall() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 30)
        val engine = FakeEngine(); useFake(engine)
        val mic = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        withService {
            assertEquals(0, GadgetService.foregroundTypeForTest() and mic)
            withActivity(CallActivity::class.java) { _, current ->
                dialAndWaitForRun(current, engine)
                eventually { GadgetService.foregroundTypeForTest() and mic != 0 }
                click(current(), "call_hangup")
                eventually { CallSession.state == "ended" }
                eventually { GadgetService.foregroundTypeForTest() and mic == 0 }
            }
        }
    }

    @Test fun stoppingTheServiceHangsUp() {
        val engine = FakeEngine(); useFake(engine)
        withService {
            withActivity(CallActivity::class.java) { _, current ->
                dialAndWaitForRun(current, engine)
                instrumentation.runOnMainSync { GadgetService.stop(context) }
                eventually(3000) { CallSession.state == "ended" }
                assertEquals("service_stopped", CallSession.endReason)
                assertEquals("Call ended because the service stopped", CallSession.endMessage)
            }
        }
    }

    @Test fun unpluggingTheLastMicEndsTheCall() {
        val engine = FakeEngine(); useFake(engine)
        Hardware.micOverride = true
        withActivity(CallActivity::class.java) { _, current ->
            dialAndWaitForRun(current, engine)
            Hardware.micOverride = false
            instrumentation.runOnMainSync { CallSession.deviceCallback.onAudioDevicesRemoved(emptyArray()) }
            eventually(2000) { CallSession.state == "ended" }
            assertEquals("mic_lost", CallSession.endReason)
            eventually { textOf(current(), "call_message") == "Microphone disconnected" }
        }
    }

    @Test fun anotherInputGoingAwayKeepsTheCallWhileAMicRemains() {
        val engine = FakeEngine(); useFake(engine)
        Hardware.micOverride = true
        withActivity(CallActivity::class.java) { _, current ->
            dialAndWaitForRun(current, engine)
            instrumentation.runOnMainSync { CallSession.deviceCallback.onAudioDevicesRemoved(emptyArray()) }
            Thread.sleep(400)
            assertEquals("listening", CallSession.state)
        }
    }

    @Test fun capabilitiesUseTheMicRule() {
        instrumentation.runOnMainSync { GadgetService.stop(context) }
        Thread.sleep(500)
        val bridge = onMain { DeviceBridge(context) }
        try {
            for (forced in listOf<Boolean?>(null, true, false)) {
                Hardware.micOverride = forced
                val caps = JSONObject(bridge.invoke("device.capabilities", "{}"))
                val payload = caps.getJSONObject("payload")
                assertEquals("forced=$forced", Hardware.callMicAvailable(context), payload.getBoolean("microphone"))
            }
            Hardware.micOverride = false
            val result = JSONObject(bridge.invoke("voice.listen", "{}"))
            assertFalse(result.toString(), result.optBoolean("ok", true))
        } finally { onMain { bridge.close() } }
    }

    @Test fun voiceListenSaysWhatIsMissing() {
        instrumentation.runOnMainSync { GadgetService.stop(context) }
        Thread.sleep(500)
        val bridge = onMain { DeviceBridge(context) }
        fun listen() = JSONObject(bridge.invoke("voice.listen", "{}"))
        try {
            Hardware.micOverride = false; Hardware.recognizerOverride = true
            assertEquals("No microphone on this device", listen().getString("error"))
            Hardware.micOverride = false; Hardware.recognizerOverride = false
            assertEquals("No microphone on this device", listen().getString("error"))
            Hardware.micOverride = true; Hardware.recognizerOverride = false
            assertEquals("No speech recognizer on this device. Install or enable one, for example the Google app.", listen().getString("error"))
        } finally {
            Hardware.recognizerOverride = null
            onMain { bridge.close() }
        }
    }

    @Test fun settingsHasTheFullDuplexSwitch() {
        val saved = AppSettings.read(context).toString()
        try {
            AppSettings.write(context, AppSettings.read(context).put("call_full_duplex", true))
            withActivity(SettingsActivity::class.java) { _, current ->
                val toggle = tagged(current(), "call_full_duplex") as android.widget.Switch
                assertEquals("Full duplex (use headphones)", onMain { toggle.text.toString() })
                assertTrue(onMain { toggle.isChecked })
            }
        } finally { AppSettings.write(context, JSONObject(saved)) }
    }

    // ---- Video calls: the button, what a tap starts, and the session. VideoDeviceTest has the picture. ----

    private fun answer(ok: Boolean, error: String = "") = JSONObject().put("ok", ok).put("error", error)

    private fun useFakeVideo(engine: FakeEngine, noticeSeen: Boolean = true) {
        useFake(engine, noticeSeen)
        CallSession.videoCheck = { answer(true) }
    }

    private fun shown(activity: android.app.Activity, tag: String) = visibility(activity, tag) == View.VISIBLE

    private fun stays(millis: Long, what: String, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + millis
        while (SystemClock.elapsedRealtime() < end) { assertTrue(what, check()); Thread.sleep(20) }
    }

    private fun pictureThreads() = Thread.getAllStackTraces().keys.count { it.name == "call-video" && it.isAlive }

    private fun doctorRow(name: String): JSONObject =
        Doctor.androidChecks(context).let { all -> (0 until all.length()).map { all.getJSONObject(it) }.first { it.getString("name") == name } }

    @Test fun videoButtonHiddenWhenOpusIsUnavailable() {
        val asked = AtomicInteger()
        useFake(FakeEngine())
        CallSession.videoCheck = { asked.incrementAndGet(); answer(false, "OpusUnavailable") }
        withActivity(CallActivity::class.java) { scenario, current ->
            eventually(3000) { asked.get() == 1 }
            stays(700, "only Call") { !shown(current(), "call_video") && shown(current(), "call_dial") }
            scenario.recreate()
            stays(500, "still only Call") { !shown(current(), "call_video") && shown(current(), "call_dial") }
            assertEquals("asked once", 1, asked.get())
        }
        assertEquals("not available on this device (OpusUnavailable)", doctorRow("Video calls").getString("detail"))
        assertEquals("warn", doctorRow("Video calls").getString("status"))
    }

    @Test fun theVideoButtonComesWithTheAnswerAndFocusStays() {
        val asked = AtomicInteger(); val onMainThread = AtomicInteger(); val known = CountDownLatch(1)
        useFake(FakeEngine())
        CallSession.videoCheck = {
            asked.incrementAndGet()
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) onMainThread.incrementAndGet()
            known.await(20, java.util.concurrent.TimeUnit.SECONDS)
            answer(true)
        }
        leaveTouchMode()
        try {
            withActivity(CallActivity::class.java) { scenario, current ->
                eventually(3000) { asked.get() == 1 }
                scenario.recreate()   // the new screen asks too, and that must not ask Python a second time
                eventually(3000) { focused(current(), "call_dial") }
                stays(500, "nothing until the answer is there") { !shown(current(), "call_video") && enabled(current(), "call_dial") }
                known.countDown()
                eventually(3000) { shown(current(), "call_video") }
                assertTrue(enabled(current(), "call_video"))
                assertEquals("Video call", textOf(current(), "call_video"))
                stays(500, "focus stays on Call") { focused(current(), "call_dial") }
                assertEquals(1, asked.get()); assertEquals("never on the main thread", 0, onMainThread.get())
            }
        } finally { known.countDown() }
    }

    private fun lines(view: View, text: String): Int = when {
        view.visibility != View.VISIBLE -> 0
        view is ViewGroup -> (0 until view.childCount).sumOf { lines(view.getChildAt(it), text) }
        else -> if ((view as? TextView)?.text?.contains(text) == true) 1 else 0
    }

    @Test fun oneLineStandsForBothButtonsWithoutAMicrophone() {
        val engine = FakeEngine(); useFakeVideo(engine)
        withActivity(CallActivity::class.java) { _, current ->
            eventually { shown(current(), "call_video") && shown(current(), "call_dial") }
            Hardware.micOverride = false
            val screen = current() as CallActivity
            instrumentation.runOnMainSync { screen.deviceCallback.onAudioDevicesRemoved(emptyArray()) }
            eventually { !shown(current(), "call_video") && !shown(current(), "call_dial") }
            assertEquals(1, onMain { lines(screen.window.decorView, "microphone") })
            click(current(), "call_video")   // even if it were reached, nothing starts
            Thread.sleep(300)
            assertEquals(0, engine.runs.get())
            Hardware.micOverride = true
            instrumentation.runOnMainSync { screen.deviceCallback.onAudioDevicesAdded(emptyArray()) }
            eventually { shown(current(), "call_video") && enabled(current(), "call_video") && shown(current(), "call_dial") }
            assertEquals(0, onMain { lines(screen.window.decorView, "microphone") })
        }
        Hardware.micOverride = false
        assertFalse(CallSession.start(context, video = true))
        assertEquals("no_mic", CallSession.endReason)
        assertEquals("not available on this device (no microphone)", doctorRow("Video calls").getString("detail"))
    }

    private fun pressNotice(activity: android.app.Activity, button: Int) {
        eventually { (activity as CallActivity).noticeDialog?.isShowing == true }
        val dialog = (activity as CallActivity).noticeDialog!!
        instrumentation.runOnMainSync { dialog.getButton(button).performClick() }
    }

    @Test fun theNoticeStartsTheKindThatWasTapped() {
        val yes = android.app.AlertDialog.BUTTON_POSITIVE; val no = android.app.AlertDialog.BUTTON_NEGATIVE
        for (video in listOf(true, false)) {
            val (first, other) = if (video) "call_video" to "call_dial" else "call_dial" to "call_video"
            val engine = FakeEngine(); useFakeVideo(engine, noticeSeen = false)
            withActivity(CallActivity::class.java) { _, current ->
                eventually { shown(current(), "call_video") }
                click(current(), other); pressNotice(current(), no)   // what was cancelled is forgotten
                click(current(), first); pressNotice(current(), yes)
                eventually { engine.runs.get() == 1 }
                assertEquals("$first, after the notice", if (video) 1 else 0, engine.videoRuns.get())
                assertEquals(video, CallSession.isVideo)
                click(current(), "call_hangup")
                eventually { !CallSession.isActive() && enabled(current(), other) }
                // Seen once, for both.
                val next = FakeEngine(); CallSession.engine = next
                click(current(), other)
                eventually { next.runs.get() == 1 }
                assertNull((current() as CallActivity).noticeDialog)
                assertEquals("$other, without the notice", if (video) 0 else 1, next.videoRuns.get())
                click(current(), "call_hangup")
                eventually { !CallSession.isActive() }
            }
        }
    }

    /** The system's dialog outlives a screen that is rebuilt under it, and its answer goes to the new one. */
    @Test fun thePermissionStartsTheKindThatWasTapped() {
        for (tag in listOf("call_video", "call_dial")) for (rebuilt in listOf(false, true)) {
            val engine = FakeEngine(); useFakeVideo(engine)
            CallSession.permissionCheck = { false }
            val asked = AtomicInteger()
            CallActivity.requestMic = { asked.incrementAndGet() }
            withActivity(CallActivity::class.java) { scenario, current ->
                eventually { shown(current(), "call_video") }
                click(current(), tag)
                assertEquals(1, asked.get()); assertEquals(0, engine.runs.get())
                if (rebuilt) scenario.recreate()
                CallSession.permissionCheck = { true }
                val screen = current()
                instrumentation.runOnMainSync {
                    screen.onRequestPermissionsResult(CallActivity.REQUEST_MIC, arrayOf(Manifest.permission.RECORD_AUDIO), intArrayOf(PackageManager.PERMISSION_GRANTED))
                }
                eventually { engine.runs.get() == 1 }
                assertEquals("$tag, rebuilt $rebuilt", if (tag == "call_video") 1 else 0, engine.videoRuns.get())
                CallSession.hangUp()
                eventually { !CallSession.isActive() }
            }
        }
    }

    @Test fun aVideoCallOnlySaysThatItIsOn() {
        val engine = FakeEngine(); useFakeVideo(engine)
        withActivity(CallActivity::class.java) { _, current ->
            eventually { shown(current(), "call_video") }
            click(current(), "call_video")
            eventually { engine.runs.get() == 1 }
            assertTrue(CallSession.isVideo); assertEquals(1, engine.videoRuns.get())
            assertEquals("the same options as a voice call", "{\"full_duplex\":false}", engine.options)
            engine.emit("""{"type":"state","state":"connecting"}""")
            eventually { textOf(current(), "call_status") == "Connecting…" }
            engine.emit("""{"type":"state","state":"ready"}""")
            eventually { textOf(current(), "call_status") == "On a video call" }
            assertFalse("no transcript box", tagged(current(), "call_transcript")?.isShown ?: false)
            engine.emit("""{"type":"working","working":true}""")
            val audio = engine.audio!!
            repeat(8) { audio.write(ByteArray(1920)) }
            stays(600, "never speaking or thinking") { audio.write(ByteArray(1920)); textOf(current(), "call_status") == "On a video call" }
            engine.result = JSONObject().put("ok", false).put("error", "Video calls aren't available on this device")
            engine.release.countDown()
            eventually { textOf(current(), "call_status") == "Call ended" }
            assertEquals("Video calls aren't available on this device", textOf(current(), "call_message"))
            eventually { enabled(current(), "call_dial") && enabled(current(), "call_video") }
        }
    }

    /** Python tells the last count after a hang-up, when it ends the call at Muse: only the count is taken then. */
    @Test fun theLastVideoCountCountsAfterAHangUp() {
        val engine = FakeEngine(releaseOnHangUp = false); useFakeVideo(engine)
        assertTrue(CallSession.start(context, video = true))
        eventually { engine.runs.get() == 1 }
        val old = engine.listener!!
        engine.emit("""{"type":"state","state":"ready"}""")
        engine.emit("""{"type":"video","frames":25}""")
        assertEquals(25, CallSession.videoFrames)
        CallSession.hangUp()
        engine.emit("""{"type":"video","frames":31}""")
        engine.emit("""{"type":"transcript","response_id":"r","text":"too late"}""")
        assertEquals(31, CallSession.videoFrames)
        assertEquals("ended", CallSession.state); assertEquals("hung_up", CallSession.endReason); assertEquals("", CallSession.transcript)
        engine.release.countDown()
        eventually { !CallSession.isActive() }
        assertEquals("kept after the call", 31, CallSession.videoFrames)
        val next = FakeEngine(); CallSession.engine = next
        assertTrue(CallSession.start(context, video = true))
        eventually { next.runs.get() == 1 }
        old.onEvent("""{"type":"video","frames":99}""")
        assertEquals("not the last call's", 0, CallSession.videoFrames)
    }

    @Test fun thePictureIsClosedOnEveryWayOutAndNotBefore() {
        val made = java.util.concurrent.CopyOnWriteArrayList<CallVideo>()
        val dead = object : CaptureSource {
            override val sampleRate = 24000
            override fun start() = false
            override fun read(into: ShortArray) = -1
            override fun stop() {}
        }
        fun round(how: String, engine: CallEngine, video: Boolean = true, during: () -> Unit = {}) {
            made.clear()
            CallSession.engine = engine
            assertTrue(how, CallSession.start(context, video))
            during()
            eventually { !CallSession.isActive() }
            assertEquals("$how: one picture for a video call, none for a voice call", if (video) 1 else 0, made.size)
            assertNull(how, CallSession.picture)
            assertEquals("$how: closed", 0, pictureThreads())
        }
        fun ready() { useFakeVideo(FakeEngine()); CallSession.videoFactory = { CallVideo(it).also { v -> made += v } } }
        fun returning() = FakeEngine().also { it.release.countDown() }
        ready(); round("the engine returns", returning())
        ready(); round("a voice call", returning(), video = false)
        ready(); round("the engine throws", object : CallEngine {
            override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject = throw IllegalStateException("x")
            override fun runVideo(audio: CallAudio, video: CallVideo, listener: CallListener, optionsJson: String): JSONObject = throw IllegalStateException("x")
            override fun hangUp() = true
        })
        assertEquals("Something went wrong", CallSession.endMessage)
        ready(); CallSession.audioFactory = { throw IllegalStateException("x") }; round("no audio", returning())
        ready(); CallSession.audioFactory = { CallAudio(it, dead) }; round("a microphone that cannot open", returning())
        assertEquals("Couldn't start the microphone or speaker", CallSession.endMessage)
        ready(); CallSession.videoFactory = { throw IllegalStateException("x") }
        CallSession.engine = returning()
        assertTrue(CallSession.start(context, video = true))
        eventually { !CallSession.isActive() }
        assertEquals("no picture at all", "Something went wrong", CallSession.endMessage); assertNull(CallSession.picture)
        ready()
        val slow = FakeEngine(releaseOnHangUp = false)
        round("a hang-up", slow) {
            eventually { slow.runs.get() == 1 }
            assertTrue("the engine writes to the session's picture", slow.video === CallSession.picture && slow.video === made.single())
            CallSession.hangUp()
            stays(400, "Python may still write to it until it is done") { pictureThreads() == 1 && CallSession.picture === made.single() }
            slow.release.countDown()
        }
        // Afterwards a voice call is a voice call, whoever starts it.
        ready(); round("a voice call after a video call", returning(), video = false)
        assertFalse(CallSession.isVideo)
        ready(); round("a video call again", returning()); assertTrue(CallSession.isVideo)
        withoutWakeScreen {
            assertTrue(CallSession.beginWakeCall(context))
            assertFalse("Hey Muse starts voice calls", CallSession.isVideo); assertNull(CallSession.picture)
        }
    }

    /** All of Hang up, above the system's bars, with nothing scrolled. */
    @Suppress("DEPRECATION")
    private fun hangUpInView(activity: android.app.Activity): Boolean = onMain {
        val window = activity.window.decorView
        val button = window.findViewWithTag<View>("call_hangup")
        val seen = android.graphics.Rect()
        button.isShown && button.height > 0 && button.getGlobalVisibleRect(seen) && seen.height() == button.height && seen.width() == button.width &&
            seen.bottom <= window.height - (window.rootWindowInsets?.systemWindowInsetBottom ?: 0) &&
            generateSequence(button.parent) { it.parent }.filterIsInstance<android.widget.ScrollView>().all { it.scrollY == 0 }
    }

    private val isEmulator get() = android.os.Build.HARDWARE in setOf("ranchu", "goldfish")

    /**
     * The call screen, and a way to change the display: width and height in dp, and the text size. On emulators only, because
     * putting things back would drop a display size the owner of a real device had chosen. The display changes while the screen is
     * open: the launcher of Android 7 restarts itself then, and a screen opened from it meanwhile never gets destroyed.
     */
    private fun withOtherDisplays(emulator: Boolean = isEmulator, block: (current: () -> android.app.Activity, display: (Int, Int, Float) -> Unit) -> Unit) {
        org.junit.Assume.assumeTrue("changes the display settings, so it runs on emulators only", emulator)
        val font = android.provider.Settings.System.getFloat(context.contentResolver, android.provider.Settings.System.FONT_SCALE, 1f)
        val usual = context.resources.configuration.screenWidthDp
        withActivity(CallActivity::class.java) { _, current ->
            fun await(width: Int, scale: Float) = eventually(15000) { current().resources.configuration.let { it.screenWidthDp == width && it.fontScale == scale } }
            try {
                block(current) { width, height, scale ->
                    shell("settings put system font_scale $scale"); shell("wm density 320"); shell("wm size ${width * 2}x${height * 2}")
                    await(width, scale)
                }
            } finally {
                shell("wm size reset"); shell("wm density reset"); shell("settings put system font_scale $font")
                await(usual, font)
            }
        }
    }

    @Test fun aRealDeviceKeepsItsDisplaySettings() {
        var ran = false
        val skipped = try { withOtherDisplays(emulator = false) { _, _ -> ran = true }; null } catch (e: org.junit.AssumptionViolatedException) { e }
        assertFalse(ran)
        assertEquals("changes the display settings, so it runs on emulators only", skipped?.message)
    }

    /** Three buttons do not fit side by side there, and the third comes after the screen was laid out. */
    @Test fun hangUpStaysInViewOnASmallPhone() {
        org.junit.Assume.assumeFalse("needs a phone", isTv)
        withOtherDisplays { current, display ->
            for ((width, height, scale) in listOf(Triple(360, 640, 1f), Triple(320, 568, 1f), Triple(360, 640, 2f))) {
                fun inView(state: String) {
                    val end = SystemClock.elapsedRealtime() + 2000
                    while (!hangUpInView(current())) { assertTrue("$width x $height dp, text x$scale, $state", SystemClock.elapsedRealtime() < end); Thread.sleep(20) }
                }
                val known = CountDownLatch(1)
                val engine = FakeEngine(); useFake(engine)
                CallSession.videoCheck = { known.await(30, java.util.concurrent.TimeUnit.SECONDS); answer(true) }
                try {
                    display(width, height, scale)
                    eventually { shown(current(), "call_dial") && !shown(current(), "call_video") }
                    inView("two buttons")
                    known.countDown()
                    eventually { shown(current(), "call_video") }
                    inView("three buttons")
                    click(current(), "call_dial")
                    eventually { engine.runs.get() == 1 }
                    engine.emit("""{"type":"state","state":"ready"}""")
                    engine.emit("""{"type":"transcript","response_id":"r","text":"${"A long answer. ".repeat(60)}"}""")
                    eventually { textOf(current(), "call_transcript").startsWith("A long answer.") }
                    inView("in a call")
                    engine.release.countDown()
                    eventually { !CallSession.isActive() && enabled(current(), "call_video") }
                    inView("after the call")
                } finally { known.countDown() }
            }
        }
    }

    /**
     * After a change of the display the system moves its bars more than once, seconds later on a slow machine, and the screen gets
     * or loses room each time. Nothing tells which was the last, so [activity] keeps the bars it has now.
     */
    private fun keepSystemBars(activity: android.app.Activity) = onMain {
        val content = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        var kept: android.view.WindowInsets? = null
        content.setOnApplyWindowInsetsListener { _, bars -> kept ?: bars.also { kept = it } }
        content.requestApplyInsets()
    }

    /** Waits for the next frame. The call screen draws one only when the transcript has the height that fits. */
    private fun awaitFrame(activity: android.app.Activity) {
        val drawn = CountDownLatch(1)
        val listener = android.view.ViewTreeObserver.OnDrawListener { drawn.countDown() }
        val root = activity.window.decorView
        onMain { root.viewTreeObserver.addOnDrawListener(listener); root.invalidate() }
        assertTrue("no frame was drawn", drawn.await(5, java.util.concurrent.TimeUnit.SECONDS))
        onMain { root.viewTreeObserver.removeOnDrawListener(listener) }
    }

    /** On so small a screen the line that says why a call has ended takes its room from the transcript. */
    @Test fun theTranscriptKeepsTheReadersPlaceWhenItsHeightChanges() {
        org.junit.Assume.assumeFalse("needs a phone", isTv)
        withOtherDisplays { current, display ->
            useFakeVideo(FakeEngine())
            display(320, 568, 1f)
            eventually { shown(current(), "call_video") }
            keepSystemBars(current())
            fun scroll() = current().window.decorView.findViewWithTag<View>("call_transcript").parent as android.widget.ScrollView
            fun end() = scroll().let { it.getChildAt(0).height - (it.height - it.paddingTop - it.paddingBottom) }
            for (case in listOf("at the end", "new words with it", "scrolled up", "scrolled up, new words with it")) {
                val engine = FakeEngine(); useFake(engine)
                engine.result = JSONObject().put("ok", true).put("reason", "remote_end")
                eventually { enabled(current(), "call_dial") }
                click(current(), "call_dial")
                eventually { engine.runs.get() == 1 }
                engine.emit("""{"type":"state","state":"ready"}""")
                engine.emit("""{"type":"transcript","response_id":"r","text":"${"A long answer. ".repeat(60)}"}""")
                eventually { textOf(current(), "call_transcript").startsWith("A long answer.") && !shown(current(), "call_message") }
                awaitFrame(current())
                eventually { onMain { end() > 100 && scroll().scrollY == end() } }
                val height = onMain { scroll().height }
                if (case.startsWith("scrolled up")) onMain { scroll().scrollTo(0, 60) }
                if (case.endsWith("new words with it")) onMain {
                    // With the main thread held, the screen hears of both at once.
                    engine.emit("""{"type":"transcript","response_id":"r","text":"${"And some more. ".repeat(20)}"}""")
                    engine.release.countDown()
                    val limit = SystemClock.elapsedRealtime() + 3000
                    while (CallSession.state != "ended" && SystemClock.elapsedRealtime() < limit) Thread.sleep(5)
                    assertEquals("ended", CallSession.state)
                } else engine.release.countDown()
                eventually { textOf(current(), "call_message") == "Muse ended the call" && onMain { scroll().height < height && !scroll().isLayoutRequested } }
                instrumentation.waitForIdleSync()
                onMain { assertEquals(case, if (case == "scrolled up") 60 else end(), scroll().scrollY) }
            }
        }
    }

    @Test fun downFromTheTranscriptReachesHangUpInACall() {
        org.junit.Assume.assumeTrue("needs a remote", isTv)
        val engine = FakeEngine(); useFakeVideo(engine)
        leaveTouchMode()
        withActivity(CallActivity::class.java) { _, current ->
            eventually { shown(current(), "call_video") && focused(current(), "call_dial") && onMain { current().hasWindowFocus() } }
            dialAndWaitForRun(current, engine)
            eventually { focused(current(), "call_hangup") }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_UP)
            eventually { current().let { a -> onMain { a.currentFocus is android.widget.ScrollView } } }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_DOWN)
            eventually { focused(current(), "call_hangup") }
        }
    }

    /** The packaged library, asked the way the app asks for it. */
    @Test fun doctorListsVideoCalls() {
        Hardware.micOverride = true
        val row = doctorRow("Video calls")
        assertEquals("available", row.getString("detail")); assertEquals("ok", row.getString("status"))
    }

    // ---- Muse's card during a call. On a TV it is part of the call screen, because leaving that screen ends the call. ----

    private fun muse(command: String, params: String = "{}"): JSONObject {
        val answer = JSONObject(DeviceBridge.current!!.invoke(command, params))
        assertTrue(answer.toString(), answer.getBoolean("ok"))
        return answer.getJSONObject("payload")
    }
    private fun status() = muse("screen.status")

    /** A call on a TV's call screen, and Muse's card over it. */
    private fun withCard(text: String = "Sunny", body: (androidx.test.core.app.ActivityScenario<CallActivity>, () -> android.app.Activity, FakeEngine) -> Unit) {
        org.junit.Assume.assumeTrue("a phone opens the card on a screen of its own", isTv)
        val engine = FakeEngine(); useFake(engine)
        leaveTouchMode()
        withService { withActivity(CallActivity::class.java) { scenario, current ->
            dialAndWaitForRun(current, engine)
            muse("screen.show", JSONObject().put("title", "Weather").put("text", text).toString())
            eventually { shown(current(), "call_card") && shown(current(), "call_card_sign") }
            body(scenario, current, engine)
        } }
    }

    private fun focusOnCard(activity: android.app.Activity): Boolean =
        onMain { generateSequence(activity.currentFocus) { it.parent as? View }.any { it.tag == "call_card" } }

    @Test fun aCardOnATvDoesNotEndTheCall() {
        org.junit.Assume.assumeTrue(isTv)
        val engine = FakeEngine(); useFake(engine)
        leaveTouchMode()
        withService { withActivity(CallActivity::class.java) { _, current ->
            dialAndWaitForRun(current, engine)
            val screen = current()
            muse("screen.show", """{"title":"Weather","text":"Sunny","buttons":[{"id":"more","label":"More"}]}""")
            eventually { shown(screen, "call_card") }
            assertSame("no other screen", screen, GadgetApplication.visibleActivity.get())
            assertTrue(shown(screen, "call_card_sign"))
            assertEquals("On a call with Muse", textOf(screen, "call_card_sign"))
            stays(1500, "the call goes on") { CallSession.state == "listening" && engine.audio!!.isActive() }
            assertEquals("rendered", status().getString("state"))
            shell("input keyevent KEYCODE_BACK")
            eventually { !shown(screen, "call_card") && status().getString("state") == "hidden" }
            assertEquals("listening", CallSession.state)
            eventually { focused(screen, "call_hangup") }
        } }
    }

    /** Back is pressed on a card that is gone before it is let go: the release belongs to the card, and the call goes on. */
    @Test fun aCardThatGoesBeforeBackIsReleasedTakesTheReleaseWithIt() = withCard { _, current, engine ->
        val screen = current()
        fun key(action: Int) = instrumentation.sendKeySync(android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_BACK))
        key(android.view.KeyEvent.ACTION_DOWN)
        muse("screen.clear")
        eventually { !shown(screen, "call_card") }
        key(android.view.KeyEvent.ACTION_UP)
        stays(700, "the call and its screen stay") { GadgetApplication.visibleActivity.get() === screen && CallSession.state == "listening" && engine.audio!!.isActive() }
        // The next Back has no card and no press of its own to answer for: it leaves the screen as it always did.
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        eventually(3000) { CallSession.state == "ended" }
        assertEquals("left_screen", CallSession.endReason)
    }

    @Test fun homeUnderACardStillHangsUp() = withCard { _, current, engine ->
        val screen = current()
        pressHome()
        eventually(1000) { CallSession.state == "ended" }
        assertEquals("left_screen", CallSession.endReason)
        eventually(1000) { !engine.audio!!.isActive() }
        eventually { status().getString("state") == "hidden" }
        context.startActivity(Intent(context, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        eventually { GadgetApplication.visibleActivity.get() === screen }
        stays(500, "the old card does not come back") { !shown(screen, "call_card") && status().getString("state") == "hidden" }
        assertEquals("Call ended", textOf(screen, "call_status"))
    }

    @Test fun aFilmUnderACardStillHangsUp() = withCard { _, current, engine ->
        val screen = current()
        val film = File(context.filesDir, "workspace").apply { mkdirs() }.resolve("film.wav").apply { writeBytes(Wav.encode(ByteArray(48000 * 8), 24000)) }
        try {
            muse("media.play", """{"url":"film.wav"}""")
            eventually(3000) { CallSession.state == "ended" }
            assertEquals("left_screen", CallSession.endReason)
            eventually(1000) { !engine.audio!!.isActive() }
            eventually { !shown(screen, "call_card") }
            stays(500, "the film's own state stays") { status().let { it.getString("state") == "rendered" && it.optString("mode") == "media" } }
            muse("screen.clear")   // and it is the film that a clear closes
            eventually { GadgetApplication.visibleActivity.get() === screen }
        } finally { muse("media.control", """{"action":"stop"}"""); film.delete() }
    }

    @Test fun clearingTheScreenClosesOnlyTheCard() = withCard { _, current, engine ->
        val screen = current()
        muse("screen.clear")
        eventually { !shown(screen, "call_card") }
        repeat(2) {
            stays(700, "the call and its screen stay") { GadgetApplication.visibleActivity.get() === screen && CallSession.state == "listening" && engine.audio!!.isActive() }
            assertEquals("hidden", status().getString("state"))
            eventually { focused(screen, "call_hangup") }
            muse("screen.clear")   // with no card there is nothing left to close
        }
        assertEquals("listening", CallSession.state)
    }

    @Test fun aNewCardTakesTheOldOnesPlace() = withCard { _, current, _ ->
        val screen = current()
        muse("screen.show", """{"text":"Short","ttl_s":2}""")
        val last = muse("screen.show", """{"text":"The last one"}""").getString("job_id")
        stays(2500, "the old one's time limit does not count") { shown(screen, "call_card") && shown(screen, "call_card_sign") && status().optString("job_id") == last }
        muse("screen.show", """{"text":"Short","ttl_s":1}""")
        eventually { !shown(screen, "call_card") && status().getString("state") == "hidden" }
        assertEquals("listening", CallSession.state)
        assertSame(screen, GadgetApplication.visibleActivity.get())
    }

    private fun scrollOf(card: View): android.widget.ScrollView = (card as ViewGroup).let { all -> (0 until all.childCount).firstNotNullOf { all.getChildAt(it) as? android.widget.ScrollView } }

    /** Also a card that fills the screen: a long title could not be scrolled out from under the sign. */
    @Test fun theSignHidesNothingOfTheCard() = withCard("A long card that has to scroll. ".repeat(60)) { _, current, _ ->
        val screen = current()
        eventually { onMain { !screen.window.decorView.isLayoutRequested && scrollOf(screen.window.decorView.findViewWithTag("call_card")).canScrollVertically(-1) } }
        val (sign, text) = onMain {
            fun place(view: View) = IntArray(2).also { view.getLocationInWindow(it) }.let { (x, y) -> android.graphics.Rect(x, y, x + view.width, y + view.height) }
            place(screen.window.decorView.findViewWithTag("call_card_sign")) to place(scrollOf(screen.window.decorView.findViewWithTag("call_card")))
        }
        assertTrue("$sign and $text", sign.height() > 0 && text.height() > 0 && !android.graphics.Rect.intersects(sign, text))
    }

    @Test fun theCardComesUpInItsPlace() {
        org.junit.Assume.assumeTrue("a phone opens the card on a screen of its own", isTv)
        val engine = FakeEngine(); useFake(engine)
        withService { withActivity(CallActivity::class.java) { _, current ->
            dialAndWaitForRun(current, engine)
            val window = current().window.decorView
            val drawnAt = java.util.concurrent.CopyOnWriteArrayList<Int>()
            onMain { window.viewTreeObserver.addOnDrawListener {
                // The first line of the column, which a short card has in the middle of the screen.
                window.findViewWithTag<View>("call_card")?.let { card ->
                    var line: View = scrollOf(card)
                    while (line is ViewGroup) line = line.getChildAt(0)
                    drawnAt += IntArray(2).also { line.getLocationInWindow(it) }[1]
                }
            } }
            muse("screen.show", """{"title":"Weather","text":"Sunny"}""")
            eventually { drawnAt.size >= 3 }
            assertEquals("it does not jump: $drawnAt", 1, drawnAt.distinct().size)
        } }
    }

    /** Neither a remote, a finger nor a screen reader gets to what is under the card. */
    @Test fun theDpadStaysOnTheCard() = withCard("A long card that has to scroll. ".repeat(60)) { _, current, engine ->
        val screen = current()
        try {
            eventually { focusOnCard(screen) }
            assertFalse("a screen reader skips Hang up", tagged(screen, "call_hangup")!!.let { v -> onMain { v.isImportantForAccessibility } })
            assertTrue("but not the sign", tagged(screen, "call_card_sign")!!.let { v -> onMain { v.isImportantForAccessibility } })
            var said = 0
            for (key in listOf(android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT)) repeat(4) {
                instrumentation.sendKeyDownUpSync(key)
                // The call goes on under it, and the call screen brings itself up to date.
                engine.emit("""{"type":"transcript","response_id":"r","text":"word "}""")
                said++
                eventually { textOf(screen, "call_transcript") == "word ".repeat(said).trim() }
                assertTrue("key $key", focusOnCard(screen))
            }
            // A finger where Hang up is, on the card's text.
            val (x, y) = onMain {
                scrollOf(screen.window.decorView.findViewWithTag("call_card")).scrollTo(0, 0)
                val hangUp = screen.window.decorView.findViewWithTag<View>("call_hangup")
                IntArray(2).also { hangUp.getLocationOnScreen(it) }.let { it[0] + hangUp.width / 2f to it[1] + hangUp.height / 2f }
            }
            val down = SystemClock.uptimeMillis()
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                instrumentation.sendPointerSync(event)
                event.recycle()
            }
            stays(300, "nothing hung up") { CallSession.state == "listening" && shown(screen, "call_card") }
            muse("screen.clear")
            eventually { tagged(screen, "call_hangup")!!.let { v -> onMain { v.isImportantForAccessibility } } }
        } finally { leaveTouchMode() }
    }

    @Test fun theCardOutlivesTheCall() = withCard { _, current, engine ->
        val screen = current()
        assertTrue(keepsScreenOn(screen))
        engine.result = JSONObject().put("ok", true).put("reason", "remote_end")
        engine.release.countDown()
        eventually { CallSession.state == "ended" }
        eventually(1000) { !shown(screen, "call_card_sign") }
        stays(1000, "the card stays, and keeps the screen on") { shown(screen, "call_card") && status().getString("state") == "rendered" && keepsScreenOn(screen) }
        assertTrue(focusOnCard(screen))
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER)   // Close has the focus
        eventually { !shown(screen, "call_card") && status().getString("state") == "hidden" }
        assertEquals("Call ended", textOf(screen, "call_status"))
        assertEquals("Muse ended the call", textOf(screen, "call_message"))
        eventually { focused(screen, "call_dial") && !keepsScreenOn(screen) }
        assertSame(screen, GadgetApplication.visibleActivity.get())
    }

    @Test fun aCardSurvivesARebuiltCallScreen() = withCard { scenario, current, engine ->
        val first = current()
        val job = status().getString("job_id")
        scenario.recreate()
        val screen = current()
        assertTrue(screen !== first)
        eventually { shown(screen, "call_card") && shown(screen, "call_card_sign") && focusOnCard(screen) }
        assertEquals("rendered", status().getString("state")); assertEquals(job, status().getString("job_id"))
        assertEquals("listening", CallSession.state); assertEquals(1, engine.runs.get()); assertTrue(engine.audio!!.isActive())
        assertTrue(keepsScreenOn(screen))
        shell("input keyevent KEYCODE_BACK")
        eventually { !shown(screen, "call_card") && status().getString("state") == "hidden" }
        assertEquals("listening", CallSession.state)
        eventually { focused(screen, "call_hangup") }
        scenario.recreate()
        stays(500, "a closed card does not come back") { !shown(current(), "call_card") && CallSession.state == "listening" }
    }

    /** The service ends behind the card's back, and then the screen is rebuilt. */
    @Test fun aCallScreenRebuiltAfterTheServiceHasNoCard() = withCard { scenario, current, _ ->
        onMain { DeviceBridge.current!!.museScreen.clear(); GadgetService.stop(context) }
        eventually(10000) { DeviceBridge.current == null && CallSession.state == "ended" }
        assertTrue("nobody has closed it", shown(current(), "call_card"))
        scenario.recreate()
        eventually { textOf(current(), "call_message") == "Call ended because the service stopped" }
        assertFalse(shown(current(), "call_card"))
    }

    @Test fun aPhoneStillOpensTheCardOnItsOwnScreen() {
        org.junit.Assume.assumeFalse("a TV shows it on the call screen", isTv)
        val engine = FakeEngine(); useFake(engine)
        withService { withActivity(CallActivity::class.java) { _, current ->
            dialAndWaitForRun(current, engine)
            val screen = current()
            muse("screen.show", """{"title":"Weather","text":"Sunny"}""")
            eventually { GadgetApplication.visibleActivity.get() is DisplayActivity && status().getString("state") == "rendered" }
            assertNull(tagged(screen, "call_card"))
            stays(1500, "the call goes on") { CallSession.state == "listening" && engine.audio!!.isActive() }
            muse("screen.clear")
            eventually { GadgetApplication.visibleActivity.get() === screen }
            assertEquals("listening", CallSession.state)
        } }
    }
}
