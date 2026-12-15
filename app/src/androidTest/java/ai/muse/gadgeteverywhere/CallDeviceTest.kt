package ai.muse.gadgeteverywhere

import android.Manifest
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class CallDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val opened = mutableListOf<CallAudio>()

    @Before fun grantMic() {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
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
        override fun start() = true
        override fun read(into: ShortArray): Int {
            Thread.sleep(5)
            if (!running) return -1
            if (paused) return 0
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

    @Test fun writeRefusesWhenTheQueueIsFull() {
        val a = call()
        val results = (1..20).map { a.write(frame()) }
        assertTrue("results $results", results.any { it == -1 })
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

    @Test fun captureDroppedCountsEvictionsAndClearResets() {
        val src = FastSource()
        val a = call(src)
        Thread.sleep(500)
        assertTrue("dropped ${a.captureDropped}", a.captureDropped > 20)
        src.paused = true
        Thread.sleep(50)
        a.clearCapture()
        assertEquals(0, a.captureDropped)
        assertNull(a.readFrame())
        src.paused = false
        Thread.sleep(20)
        assertEquals("fewer than 8 frames fit without eviction", 0, a.captureDropped)
        Thread.sleep(300)
        assertTrue(a.captureDropped > 10)
        // Only the newest 8 frames are kept.
        var kept = 0
        while (a.readFrame() != null) kept++
        assertTrue("kept $kept", kept <= 8)
    }

    @Test fun losingAudioFocusEndsTheCall() {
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
        } finally {
            am.abandonAudioFocusRequest(thief)
        }
    }
}
