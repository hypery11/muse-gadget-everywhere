package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.random.Random

/**
 * Muse's call video on the device's own decoder: clips from its encoder, shown on surfaces the test reads back, and in the
 * second half on the call screen.
 */
@RunWith(AndroidJUnit4::class)
class VideoDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val videos = mutableListOf<CallVideo>()
    private val screens = mutableListOf<Screen>()
    private val gates = mutableListOf<CountDownLatch>()

    @After fun closeAll() {
        gates.forEach { it.countDown() }
        endCall()
        videos.forEach { it.close() }
        screens.forEach { it.close() }
    }

    /** A surface whose pictures the test looks at. */
    private class Screen(width: Int, height: Int) {
        private val thread = HandlerThread("test-screen").apply { start() }
        private val handler = Handler(thread.looper)
        private val reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 2)
        val surface: Surface = reader.surface
        val pictures = AtomicInteger()
        @Volatile var left = 0
        @Volatile var right = 0
        @Volatile private var closed = false

        init { reader.setOnImageAvailableListener({ take() }, handler) }

        private fun take() {
            while (!closed) {
                val image = reader.acquireNextImage() ?: return
                image.use { left = luma(it, 0.25); right = luma(it, 0.75) }
                pictures.incrementAndGet()
            }
        }

        /** Mean brightness of a small patch in the upper half, where nothing moves. */
        private fun luma(image: Image, at: Double): Int {
            val y = image.planes[0]
            val x0 = (image.cropRect.width() * at).toInt()
            val y0 = image.cropRect.height() / 4
            var sum = 0
            for (r in 0 until 8) for (c in 0 until 8) sum += y.buffer.get((y0 + r) * y.rowStride + (x0 + c) * y.pixelStride).toInt() and 255
            return sum / 64
        }

        fun close() {
            if (closed) return
            closed = true
            val done = CountDownLatch(1)
            handler.post { reader.close(); done.countDown() }
            done.await(5, TimeUnit.SECONDS)
            thread.quitSafely()
        }
    }

    /** The real decoder, watched: what is open, which units went in, and a way to hold it up or make it fail. */
    private class Watched : VideoDecoder.Opener {
        val opened = AtomicInteger()
        val released = AtomicInteger()
        val live get() = opened.get() - released.get()
        val taken = CopyOnWriteArrayList<ByteArray>()
        @Volatile var beforeOpen: () -> Unit = {}
        @Volatile var beforeRelease: () -> Unit = {}
        @Volatile var beforeFrame: () -> Unit = {}
        /** The decoder works, but nobody hears of its frames. */
        @Volatile var silent = false
        @Volatile private var report: ((DecoderFailed) -> Unit)? = null
        @Volatile private var thread: Handler? = null

        override fun open(sets: ParameterSets, surface: Surface, handler: Handler, events: VideoDecoder.Events): VideoDecoder {
            beforeOpen()
            val real = AvcDecoder.open(sets, surface, handler, object : VideoDecoder.Events by events {
                override fun onFrame() { beforeFrame(); if (!silent) events.onFrame() }
            })
            opened.incrementAndGet()
            report = { error -> handler.post { events.onError(error) } }
            thread = handler
            return object : VideoDecoder {
                override fun offer(unit: ByteArray) = real.offer(unit).also { if (it == VideoDecoder.Offer.TAKEN) taken += unit }
                override fun release() { beforeRelease(); real.release(); released.incrementAndGet() }
            }
        }

        /** The seam for codec errors: reported on the decoder's thread, as MediaCodec does. */
        fun fail(retry: Boolean) = report!!(DecoderFailed("CodecException", retry))

        /** Keeps the decoder's thread busy until [gate] opens, so that what the test does next waits in a known order. */
        fun hold(gate: CountDownLatch) { thread!!.post { gate.await() } }

        /** Returns once the decoder's thread has done everything it was asked for before this. */
        fun settle() = CountDownLatch(1).let { done -> thread!!.post { done.countDown() }; assertTrue(done.await(10, TimeUnit.SECONDS)) }
    }

    /** Takes what [answer] lets it take, and shows nothing unless [answer] says so through the events. */
    private class Fake(private val answer: (ByteArray, VideoDecoder.Events) -> VideoDecoder.Offer) : VideoDecoder.Opener {
        val opened = AtomicInteger()
        val released = AtomicInteger()
        @Volatile var beforeRelease: () -> Unit = {}
        override fun open(sets: ParameterSets, surface: Surface, handler: Handler, events: VideoDecoder.Events): VideoDecoder {
            opened.incrementAndGet()
            return object : VideoDecoder {
                override fun offer(unit: ByteArray) = answer(unit, events)
                override fun release() { beforeRelease(); released.incrementAndGet() }
            }
        }
    }

    private fun screen(width: Int = 640, height: Int = 360) = Screen(width, height).also { screens += it }
    private fun video(opener: VideoDecoder.Opener? = null, clock: () -> Long = SystemClock::elapsedRealtime) =
        (if (opener == null) CallVideo(context) else CallVideo(context, opener, clock)).also { videos += it }
    private fun gate() = CountDownLatch(1).also { gates += it }
    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun waitFor(what: String, millis: Long = 15_000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + millis
        while (!condition()) {
            assertTrue("$what: not within $millis ms", SystemClock.elapsedRealtime() < end)
            Thread.sleep(5)
        }
    }

    /** Writes units as Muse sends them, one every 40 ms, until they run out or [until] holds. */
    private fun play(video: CallVideo, units: List<ByteArray>, until: () -> Boolean = { false }) {
        var next = SystemClock.elapsedRealtime()
        for (unit in units) {
            if (until()) return
            video.writeUnit(unit)
            next += TestVideo.FRAME_MS
            SystemClock.sleep(maxOf(0, next - SystemClock.elapsedRealtime()))
        }
    }

    /** Plays the clip from its start, again and again if need be, until [count] more frames were rendered. */
    private fun playUntilRendered(video: CallVideo, clip: TestVideo.Clip, count: Int) {
        val goal = video.renderedFrames + count
        repeat(4) { play(video, clip.units) { video.renderedFrames >= goal } }
        waitFor("$count more frames") { video.renderedFrames >= goal }
    }

    /** Every unit a decoder took is a keyframe or follows the unit it refers to. */
    private fun assertUnbroken(clip: TestVideo.Clip, taken: List<ByteArray>) {
        var last = -2
        for (unit in taken) {
            val at = clip.units.indexOfFirst { it === unit }
            assertTrue("unit $at after $last", at == last + 1 || at in clip.keys)
            last = at
        }
    }

    private fun assertPicture(screen: Screen) {
        assertTrue("left is bright: ${screen.left}", abs(screen.left - TestVideo.BRIGHT) < 25)
        assertTrue("right is dark: ${screen.right}", abs(screen.right - TestVideo.DARK) < 25)
    }

    private fun noWorkerLeft() = Thread.getAllStackTraces().keys.none { it.name == "call-video" }

    @Test fun decodesAnEncodedClipToTheSurface() {
        val clip = TestVideo.clip()
        assertTrue("a keyframe every second: ${clip.keys}", clip.keys.size >= 3)
        val screen = screen()
        val video = video()
        assertNull(video.videoSize)
        video.attach(screen.surface)
        assertTrue(video.needsKeyframe())
        play(video, clip.units)
        assertFalse(video.needsKeyframe())
        assertEquals("dropped", 0, video.droppedUnits)
        waitFor("most frames rendered, now ${video.renderedFrames} of ${clip.units.size}") { video.renderedFrames >= clip.units.size * 9 / 10 }
        waitFor("pictures on the surface") { screen.pictures.get() > clip.units.size / 2 }
        assertPicture(screen)
        assertEquals(640 to 360, video.videoSize)
        assertFalse(video.stopped)
    }

    /**
     * Handing a frame over takes 200 ms here, so units come five times faster than they are shown. The delay is put in by
     * the test: an ImageReader that nobody empties does not slow a decoder down, it drops frames.
     */
    @Test fun slowSurfaceDropsWholeUnitsAndRecoversOnAKeyframe() {
        val clip = TestVideo.clip()
        val screen = screen()
        val watched = Watched().apply { beforeFrame = { SystemClock.sleep(200) } }
        val video = video(watched)
        var written = 0
        video.attach(screen.surface)
        repeat(4) { play(video, clip.units) { (video.droppedUnits > 0).also { if (!it) written++ } } }
        assertTrue("the queue filled up", video.droppedUnits > 0)
        assertTrue(video.needsKeyframe())
        val dropped = video.droppedUnits
        video.writeUnit(clip.units[clip.keys[0] + 1])
        assertEquals("no delta while a keyframe is missing", dropped + 1, video.droppedUnits)
        assertFalse(video.stopped)

        watched.beforeFrame = {}
        written += 1 + 2 * clip.units.size
        val rendered = video.renderedFrames
        repeat(2) { play(video, clip.units) }
        assertTrue("going again: ${video.renderedFrames - rendered}", video.renderedFrames - rendered > clip.units.size)
        assertFalse(video.needsKeyframe())
        assertPicture(screen)
        assertFalse(video.stopped)
        assertUnbroken(clip, watched.taken)
        assertEquals("the same decoder", 1, watched.opened.get())
        video.close()
        assertEquals("every unit was decoded or counted", written, watched.taken.size + video.droppedUnits)
    }

    /** Through the seam, because a software decoder may swallow damaged data without an error. */
    @Test fun decoderErrorStopsVideoNotTheCall() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val video = video(watched)
        val changes = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
        video.onChange = { changes += (Looper.myLooper() == Looper.getMainLooper()) to video.stopped }
        video.attach(screen().surface)
        playUntilRendered(video, clip, 5)
        watched.fail(retry = false)
        waitFor("stopped") { video.stopped }
        waitFor("told") { changes.any { it.second } }
        assertTrue("always on the main thread", changes.all { it.first })
        waitFor("nothing left open") { watched.live == 0 }
        repeat(2) {
            val error = assertThrows(IllegalStateException::class.java) { video.writeUnit(clip.units[0]) }
            assertEquals("CodecException", error.message)
        }
        assertFalse("nobody asks Muse for keyframes any more", video.needsKeyframe())

        onMain { video.attach(null) }
        video.attach(screen().surface)
        assertTrue("a new surface does not bring it back", video.stopped)
        assertFalse(video.needsKeyframe())
        video.close()
        assertTrue(video.stopped)
        assertEquals(1, watched.opened.get())
    }

    @Test fun anErrorThatMayPassRestartsTheDecoderOnce() {
        val clip = TestVideo.clip()
        var now = 1_000L
        val watched = Watched()
        val video = video(watched) { now }
        video.attach(screen().surface)
        playUntilRendered(video, clip, 5)

        watched.fail(retry = true)
        waitFor("the old decoder is gone") { watched.live == 0 }
        waitFor("a keyframe is needed") { video.needsKeyframe() }
        assertFalse(video.stopped)
        playUntilRendered(video, clip, 5)
        assertEquals(2, watched.opened.get())

        // Ten seconds later it counts as a new problem, so it gets one more try.
        now += 10_000
        watched.fail(retry = true)
        waitFor("the second decoder is gone") { watched.live == 0 }
        playUntilRendered(video, clip, 5)
        assertFalse(video.stopped)

        now += 9_999
        watched.fail(retry = true)
        waitFor("stopped") { video.stopped }
        assertEquals(3, watched.opened.get())
        assertUnbroken(clip, watched.taken)
    }

    /**
     * Real damaged data. What a decoder makes of it differs: an error, or nothing at all, also no pictures from good data
     * afterwards. Whatever it is, good data must bring a picture again, or the video must say that it stopped.
     */
    @Test fun garbageHarmsNeitherTheAppNorTheQueue() {
        val clip = TestVideo.clip()
        val random = Random(7)
        fun junk(header: Int, size: Int) = byteArrayOf(0, 0, 0, 1, header.toByte()) + random.nextBytes(size)
        val kinds = mapOf(
            "damaged deltas" to listOf(clip.units[0]) + List(20) { junk(0x41, 3000) },
            "damaged keyframes" to List(5) { junk(0x67, 20) + junk(0x68, 6) + junk(0x65, 3000) },
            "good sets, damaged pictures" to List(5) { H264.parameterSets(clip.units[0])!!.let { s -> s.sps + s.pps } + junk(0x65, 3000) },
            "no H.264 at all" to List(20) { random.nextBytes(3000) },
        )
        for ((name, units) in kinds) {
            val watched = Watched()
            val video = video(watched)
            video.attach(screen().surface)
            var written = 0
            var rendered = 0
            val end = try {
                play(video, units) { written++; false }
                rendered = video.renderedFrames
                // Long enough for two silent decoders, one after the other.
                repeat(4) { play(video, clip.units) { (video.renderedFrames > rendered + 10).also { if (!it) written++ } } }
                assertTrue("$name: frozen, and nobody says so", video.renderedFrames > rendered + 10)
                "went on"
            } catch (e: IllegalStateException) {
                written--
                assertTrue("$name: $e", video.stopped)
                assertTrue("only a class name: ${e.message}", e.message!!.matches(Regex("\\w+")))
                "stopped (${e.message})"
            }
            Log.i(TAG, "garbage, $name: $end; written $written, taken ${watched.taken.size}, dropped ${video.droppedUnits}, rendered $rendered then ${video.renderedFrames}, decoders ${watched.opened.get()}")
            video.close()
            assertEquals("$name: every unit was decoded or counted", written, watched.taken.size + video.droppedUnits)
            assertEquals("$name: nothing left open", 0, watched.live)
        }
        val screen = screen()
        val video = video()
        video.attach(screen.surface)
        playUntilRendered(video, clip, 10)
        waitFor("a picture") { screen.pictures.get() > 0 }
        assertPicture(screen)
    }

    @Test fun writeUnitNeverBlocks() {
        val clip = TestVideo.clip(seconds = 4)
        assertTrue("${clip.units.size} units", clip.units.size >= 100)
        fun hundred(video: CallVideo): Long {
            val start = System.nanoTime()
            for (i in 0 until 100) { video.writeUnit(clip.units[i]); video.needsKeyframe() }
            return (System.nanoTime() - start) / 1000
        }
        // While the decoder works on what it gets.
        val busy = video()
        busy.attach(screen().surface)
        playUntilRendered(busy, clip, 5)
        val working = hundred(busy)
        // While its thread is stuck: if a write waited for it in any way, this would not end.
        val stuck = gate()
        val watched = Watched().apply { beforeOpen = { stuck.await() } }
        val held = video(watched)
        held.attach(screen().surface)
        val blocked = hundred(held)
        Log.i(TAG, "100 units: $working us while decoding, $blocked us while its thread is stuck")
        assertTrue("$working us", working < 50_000)
        assertTrue("$blocked us", blocked < 50_000)
        assertEquals("all but a full queue dropped", 100 - 8, held.droppedUnits)
    }

    @Test fun attachingAgainNeedsAKeyframeAndThenRenders() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val video = video(watched)
        video.attach(screen().surface)
        playUntilRendered(video, clip, 5)
        assertFalse(video.needsKeyframe())

        onMain { video.attach(null) }
        val second = screen()
        onMain { video.attach(second.surface) }
        assertTrue(video.needsKeyframe())
        val rendered = video.renderedFrames
        play(video, clip.units.subList(clip.keys[0] + 1, clip.keys[0] + 6))
        assertTrue("deltas do not help", video.needsKeyframe())
        assertEquals(1, watched.opened.get())
        video.writeUnit(clip.units[clip.keys[1]])
        assertFalse(video.needsKeyframe())
        play(video, clip.units.subList(clip.keys[1] + 1, clip.units.size))
        waitFor("rendering again") { video.renderedFrames > rendered + 10 }
        waitFor("pictures on the new surface") { second.pictures.get() > 5 }
        assertPicture(second)
        assertEquals(2, watched.opened.get())
        assertEquals(1, watched.live)
        assertUnbroken(clip, watched.taken)
    }

    /** A layout change reports the same surface again; that must not cost the picture. */
    @Test fun attachingTheSameSurfaceAgainChangesNothing() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val video = video(watched)
        val screen = screen()
        video.attach(screen.surface)
        playUntilRendered(video, clip, 5)
        onMain { video.attach(screen.surface) }
        assertFalse(video.needsKeyframe())
        assertEquals(1, watched.opened.get())
        assertEquals(1, watched.live)
    }

    @Test fun anotherSurfaceWithoutDetachingTakesOver() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val video = video(watched)
        video.attach(screen().surface)
        playUntilRendered(video, clip, 5)
        val second = screen()
        onMain { video.attach(second.surface) }
        assertEquals("the first surface is free", 0, watched.live)
        assertTrue(video.needsKeyframe())
        playUntilRendered(video, clip, 10)
        waitFor("pictures on the second surface") { second.pictures.get() > 5 }
    }

    @Test fun detachedVideoAsksForNoKeyframe() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val video = video(watched)
        assertFalse("no surface yet", video.needsKeyframe())
        clip.units.take(10).forEach { video.writeUnit(it) }
        assertEquals(10, video.droppedUnits)

        video.attach(screen().surface)
        assertTrue(video.needsKeyframe())
        playUntilRendered(video, clip, 5)
        onMain { video.attach(null) }
        assertFalse(video.needsKeyframe())
        assertEquals("the decoder is released", 0, watched.live)
        val rendered = video.renderedFrames
        val dropped = video.droppedUnits
        play(video, clip.units.take(10))
        assertEquals("every unit is dropped", dropped + 10, video.droppedUnits)
        assertFalse(video.needsKeyframe())
        assertEquals(rendered, video.renderedFrames)
        assertEquals(1, watched.opened.get())
        assertFalse(video.stopped)
    }

    @Test fun aNewSizeRecreatesTheDecoder() {
        val small = TestVideo.clip()
        // A keyframe written by hand does not fit into every decoder's input buffer at 1280x720.
        val (width, height) = if (TestVideo.encoderWorks) 1280 to 720 else 848 to 480
        val large = TestVideo.clip(width, height, 1)
        val watched = Watched()
        val video = video(watched)
        val sizes = CopyOnWriteArrayList<Pair<Int, Int>?>()
        video.onChange = { sizes += video.videoSize }
        video.attach(screen(width, height).surface)
        playUntilRendered(video, small, 5)
        assertEquals(640 to 360, video.videoSize)
        playUntilRendered(video, large, 5)
        assertEquals(width to height, video.videoSize)
        assertEquals(2, watched.opened.get())
        assertEquals(1, watched.live)
        playUntilRendered(video, small, 5)
        assertEquals(3, watched.opened.get())
        waitFor("told about each size: $sizes") { sizes.size == 3 }
        assertEquals(listOf(640 to 360, width to height, 640 to 360), sizes)
        assertFalse(video.stopped)
    }

    @Test fun closingWhileTheDecoderStartsLeaksNothing() {
        val clip = TestVideo.clip()
        val starting = CountDownLatch(1)
        val go = gate()
        val watched = Watched().apply { beforeOpen = { starting.countDown(); go.await() } }
        val video = video(watched)
        video.attach(screen().surface)
        video.writeUnit(clip.units[0])
        assertTrue("the decoder is being created", starting.await(5, TimeUnit.SECONDS))
        val closers = List(2) { Thread { video.close() }.apply { start() } }
        closers.forEach { it.join(3_000) }
        assertTrue("close returns while the decoder starts", closers.none { it.isAlive })
        assertFalse(video.needsKeyframe())
        video.writeUnit(clip.units[0])
        go.countDown()
        waitFor("the late decoder is released") { watched.opened.get() == 1 && watched.live == 0 }
        waitFor("its thread ends") { noWorkerLeft() }
        video.close()
        video.attach(null)
        video.attach(screen().surface)
        assertTrue("a closed one stays closed", noWorkerLeft())
        assertFalse(video.stopped)

        // Without a gate, at whatever point the real decoder is.
        val quick = Watched()
        repeat(12) { round ->
            val v = video(quick)
            v.attach(screen().surface)
            v.writeUnit(clip.units[0])
            SystemClock.sleep(round * 5L)
            v.close()
        }
        waitFor("all released: ${quick.opened.get()} opened, ${quick.live} live") { quick.live == 0 && noWorkerLeft() }
    }

    @Test fun theSurfaceIsFreeWhenDetachReturns() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val video = video(watched)
        repeat(5) { round ->
            val screen = screen()
            onMain { video.attach(screen.surface) }
            val gone = AtomicBoolean()
            val writer = Thread { play(video, clip.units) { gone.get() } }.apply { start() }
            waitFor("a picture in round $round") { screen.pictures.get() > 2 }
            onMain {
                video.attach(null)
                assertEquals("no decoder is left", 0, watched.live)
                screen.close()
            }
            clip.units.take(3).forEach { video.writeUnit(it) }
            gone.set(true)
            writer.join()
            assertFalse("stopped in round $round", video.stopped)
        }
        assertEquals(5, watched.opened.get())
    }

    /** The keyframe was accepted for a surface that went away before the decoder's thread came to it. */
    @Test fun aKeyframeLostWithItsSurfaceIsAskedForAgain() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val video = video(watched)
        video.attach(screen().surface)
        playUntilRendered(video, clip, 3)
        onMain { video.attach(null) }
        val busy = gate()
        watched.hold(busy)
        video.attach(screen().surface)
        video.writeUnit(clip.units[0])
        assertFalse(video.needsKeyframe())
        val dropped = video.droppedUnits
        onMain { video.attach(null) }
        busy.countDown()
        // Only then: a surface that is there before would simply show this keyframe.
        waitFor("the keyframe is dropped") { video.droppedUnits == dropped + 1 }
        video.attach(screen().surface)
        waitFor("asked for again") { video.needsKeyframe() }
        playUntilRendered(video, clip, 5)
        assertEquals(2, watched.opened.get())
    }

    /**
     * Muse sends a keyframe only when it is asked for one, so a keyframe that gets lost while surfaces come and go, with
     * nobody asking again, would leave the screen black for good. The decoder is a fake, for many rounds in a short time.
     */
    @Test fun surfacesComingAndGoingNeverLoseTheRequestForAKeyframe() {
        val clip = TestVideo.clip()
        val random = Random(11)
        val taken = AtomicInteger()
        val live = AtomicInteger()
        val broken = AtomicInteger()
        val video = video({ _, _, handler, events ->
            live.incrementAndGet()
            object : VideoDecoder {
                private var started = false
                private var offers = 0
                override fun offer(unit: ByteArray): VideoDecoder.Offer {
                    if (offers++ % 5 == 0) { handler.post { events.onRoom() }; return VideoDecoder.Offer.FULL }
                    if (!started && !H264.isKeyframe(unit)) broken.incrementAndGet()
                    started = true
                    taken.incrementAndGet()
                    events.onFrame()
                    return VideoDecoder.Offer.TAKEN
                }
                override fun release() { live.decrementAndGet() }
            }
        })
        val over = AtomicBoolean()
        val muse = Thread {
            var asked = true
            var n = 0
            while (!over.get()) {
                video.writeUnit(clip.units[if (asked) 0 else 1])
                asked = video.needsKeyframe()
                if (n++ % 4 == 0) Thread.sleep(0, 200_000) else Thread.yield()
            }
        }.apply { start() }
        try {
            val surfaces = List(2) { screen().surface }
            repeat(400) { round ->
                if (random.nextBoolean()) video.attach(null)
                video.attach(surfaces[round % 2])
                if (random.nextInt(3) == 0) { video.attach(null); video.attach(surfaces[(round + 1) % 2]) }
                val before = taken.get()
                waitFor("video in round $round", 5_000) { taken.get() > before + 3 }
                assertEquals(1, live.get())
            }
        } finally {
            over.set(true)
            muse.join()
        }
        assertEquals("no decoder started in the middle", 0, broken.get())
        assertFalse(video.stopped)
        video.close()
        assertEquals(0, live.get())
    }

    @Test fun detachDoesNotWaitForeverAndALateErrorDoesNotStopVideo() {
        val clip = TestVideo.clip()
        val starting = CountDownLatch(1)
        val go = gate()
        val watched = Watched().apply { beforeOpen = { starting.countDown(); go.await(); throw DecoderFailed("IllegalArgumentException", false) } }
        val video = video(watched)
        video.attach(screen().surface)
        video.writeUnit(clip.units[0])
        assertTrue(starting.await(5, TimeUnit.SECONDS))
        var took = 0L
        onMain {
            val start = SystemClock.elapsedRealtime()
            video.attach(null)
            took = SystemClock.elapsedRealtime() - start
        }
        assertTrue("waited $took ms", took in 400..900)

        // The surface comes back while the old decoder still hangs, then that one fails because its surface was gone.
        val screen = screen()
        video.attach(screen.surface)
        watched.beforeOpen = {}
        go.countDown()
        playUntilRendered(video, clip, 10)
        assertFalse(video.stopped)
        waitFor("a picture") { screen.pictures.get() > 0 }
    }

    @Test fun aUnitTheDecoderCannotHoldIsDropped() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val video = video(watched)
        video.attach(screen().surface)
        playUntilRendered(video, clip, 5)
        val dropped = video.droppedUnits
        val huge = ByteArray(16 * 1024 * 1024).also { it[3] = 1; it[4] = 0x41 }
        // The units behind it are in the queue already when it turns out not to fit: they refer to it, so they go too.
        val busy = gate()
        watched.hold(busy)
        video.writeUnit(huge)
        clip.units.subList(1, 4).forEach { video.writeUnit(it) }
        busy.countDown()
        waitFor("all four dropped") { video.droppedUnits == dropped + 4 }
        waitFor("a keyframe is needed") { video.needsKeyframe() }
        assertFalse(video.stopped)
        playUntilRendered(video, clip, 5)
        assertFalse(watched.taken.any { it === huge })
        assertEquals("the same decoder", 1, watched.opened.get())
        assertUnbroken(clip, watched.taken)
    }

    @Test fun aKeyframeWithoutParameterSetsCannotStartTheDecoder() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val video = video(watched)
        video.attach(screen().surface)
        val sets = H264.parameterSets(clip.units[0])!!
        val bare = clip.units[0].copyOfRange(sets.sps.size + sets.pps.size, clip.units[0].size)
        assertTrue(H264.isKeyframe(bare))
        assertNull(H264.parameterSets(bare))
        video.writeUnit(bare)
        waitFor("dropped") { video.droppedUnits == 1 }
        waitFor("another keyframe is needed") { video.needsKeyframe() }
        assertEquals(0, watched.opened.get())
        playUntilRendered(video, clip, 5)
    }

    @Test fun aRefusedFormatIsTriedAgainWithoutTheExtras() {
        val clip = TestVideo.clip()
        val sets = H264.parameterSets(clip.units[0])!!
        val (first, second) = AvcDecoder.formats(sets)
        assertEquals(2, AvcDecoder.formats(sets).size)
        assertEquals(0, first.getInteger(MediaFormat.KEY_PRIORITY))
        if (Build.VERSION.SDK_INT >= 30) assertEquals(1, first.getInteger(MediaFormat.KEY_LOW_LATENCY))
        assertFalse(second.containsKey(MediaFormat.KEY_PRIORITY))
        assertFalse(second.containsKey("low-latency"))
        for (format in listOf(first, second)) {
            assertArrayEquals(sets.sps, ByteArray(sets.sps.size).also { format.getByteBuffer("csd-0")!!.duplicate().get(it) })
            assertArrayEquals(sets.pps, ByteArray(sets.pps.size).also { format.getByteBuffer("csd-1")!!.duplicate().get(it) })
        }

        val refused = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2)
        val failure = CopyOnWriteArrayList<DecoderFailed>()
        val only = video({ s, surface, handler, events ->
            try { AvcDecoder.open(s, surface, handler, events, listOf(refused)) } catch (e: DecoderFailed) { failure += e; throw e }
        })
        only.attach(screen().surface)
        only.writeUnit(clip.units[0])
        waitFor("this format is refused") { failure.isNotEmpty() }
        Log.i(TAG, "refused format: ${failure[0].reason}, retry ${failure[0].retry}")

        val video = video({ s, surface, handler, events -> AvcDecoder.open(s, surface, handler, events, listOf(refused, second)) })
        video.attach(screen().surface)
        playUntilRendered(video, clip, 5)
        assertFalse(video.stopped)
    }

    @Test fun aSilentDecoderIsReplacedOnceAndThenVideoStops() {
        val clip = TestVideo.clip()
        val silent = Fake { _, _ -> VideoDecoder.Offer.TAKEN }
        val hang = gate()
        silent.beforeRelease = { if (silent.opened.get() == 2) hang.await() }
        val video = video(silent)
        val told = AtomicBoolean()
        video.onChange = { if (video.stopped) told.set(true) }
        video.attach(screen().surface)
        val start = SystemClock.elapsedRealtime()
        assertThrows(IllegalStateException::class.java) { repeat(8) { play(video, clip.units) } }
        val took = SystemClock.elapsedRealtime() - start
        assertTrue("two times three seconds: $took ms", took in 6_000..9_000)
        assertTrue(video.stopped)
        waitFor("told, although the decoder hangs") { told.get() }
        assertEquals(2, silent.opened.get())
        assertEquals("the second one still hangs", 1, silent.released.get())
        assertFalse(video.needsKeyframe())
        assertEquals("TimeoutException", assertThrows(IllegalStateException::class.java) { video.writeUnit(clip.units[0]) }.message)
    }

    @Test fun aDecoderThatNeverHasRoomIsReplacedOnceAndThenVideoStops() {
        val clip = TestVideo.clip()
        val full = Fake { _, _ -> VideoDecoder.Offer.FULL }
        val video = video(full)
        video.attach(screen().surface)
        val start = SystemClock.elapsedRealtime()
        // One unit is enough, and no other one has to come.
        video.writeUnit(clip.units[0])
        waitFor("a second decoder") { full.opened.get() == 2 }
        assertFalse(video.stopped)
        waitFor("stopped") { video.stopped }
        val took = SystemClock.elapsedRealtime() - start
        assertTrue("two times three seconds: $took ms", took in 6_000..9_000)
        assertEquals(2, full.opened.get())
    }

    @Test fun aReplacedDecoderShowsThePictureAgainAndAPauseIsNoFailure() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val video = video(watched)
        video.attach(screen().surface)
        playUntilRendered(video, clip, 5)
        watched.silent = true
        repeat(3) { play(video, clip.units) { watched.opened.get() == 2 } }
        assertEquals("a new decoder", 2, watched.opened.get())
        watched.silent = false
        playUntilRendered(video, clip, 10)
        assertFalse(video.stopped)

        // The pause itself is what is tested, so this waits for a time: longer than a silent decoder gets.
        SystemClock.sleep(3_500)
        clip.units.take(8).forEach { video.writeUnit(it) }
        val rendered = video.renderedFrames
        waitFor("pictures after the pause") { video.renderedFrames > rendered }
        playUntilRendered(video, clip, 10)
        assertEquals("the same decoder", 2, watched.opened.get())
        assertFalse(video.stopped)
    }

    /** There can be no new decoder while the old one holds the surface, and the thread that would notice is stuck in it. */
    @Test fun aSilentDecoderThatHangsWhenReleasedStopsVideo() {
        val clip = TestVideo.clip()
        val full = Fake { _, _ -> VideoDecoder.Offer.FULL }
        val hang = gate()
        full.beforeRelease = { hang.await() }
        val video = video(full)
        val told = AtomicBoolean()
        video.onChange = { if (video.stopped) told.set(true) }
        video.attach(screen().surface)
        video.writeUnit(clip.units[0])
        waitFor("stopped") { video.stopped }
        waitFor("told") { told.get() }
        assertEquals(1, full.opened.get())
        hang.countDown()
        waitFor("released after all") { full.released.get() == 1 }
        assertTrue(video.stopped)
        assertEquals(1, full.opened.get())
    }

    /** Android's own watchdog for a codec that does not answer takes over three seconds, and the codec is gone after that. */
    @Test fun aDecoderThatTakesFourSecondsToStopIsReplaced() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val video = video(watched)
        video.attach(screen().surface)
        playUntilRendered(video, clip, 5)
        watched.beforeRelease = { watched.beforeRelease = {}; SystemClock.sleep(4_000) }
        watched.fail(retry = true)
        waitFor("the slow one is gone") { watched.released.get() == 1 }
        assertFalse(video.stopped)
        playUntilRendered(video, clip, 10)
        assertEquals(2, watched.opened.get())
    }

    /** Otherwise the next surface would stay black, and nobody would say why. */
    @Test fun aDecoderThatHangsWhenItsSurfaceGoesStopsVideo() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val hang = gate()
        val video = video(watched)
        val told = AtomicBoolean()
        video.onChange = { if (video.stopped) told.set(true) }
        video.attach(screen().surface)
        playUntilRendered(video, clip, 5)
        watched.beforeRelease = { hang.await() }
        val start = SystemClock.elapsedRealtime()
        onMain { video.attach(null) }
        assertFalse("it may still let go", video.stopped)
        video.attach(screen().surface)
        waitFor("told") { told.get() }
        val took = SystemClock.elapsedRealtime() - start
        assertTrue("after five seconds: $took ms", took in 4_900..7_000)
        assertFalse(video.needsKeyframe())
        assertEquals("TimeoutException", assertThrows(IllegalStateException::class.java) { video.writeUnit(clip.units[0]) }.message)
        hang.countDown()
        waitFor("released after all") { watched.released.get() == 1 }
        watched.settle()
        assertEquals("no other one", 1, watched.opened.get())
    }

    /** The decoder for the new size opens when the old one lets go after all; by then the video is declared stopped. */
    @Test fun aDecoderThatHangsWhenTheSizeChangesStopsVideoAndLeavesNoneOpen() {
        val small = TestVideo.clip()
        val (width, height) = if (TestVideo.encoderWorks) 1280 to 720 else 848 to 480
        val large = TestVideo.clip(width, height, 1)
        val watched = Watched()
        val hang = gate()
        val video = video(watched)
        val told = AtomicBoolean()
        video.onChange = { if (video.stopped) told.set(true) }
        video.attach(screen(width, height).surface)
        playUntilRendered(video, small, 5)
        watched.beforeRelease = { hang.await() }
        video.writeUnit(large.units[0])
        waitFor("told") { told.get() }
        assertTrue(video.stopped)
        hang.countDown()
        waitFor("released after all") { watched.released.get() >= 1 }
        repeat(2) { watched.settle() }
        assertEquals("nothing is left open", 0, watched.live)
    }

    /** With so few pictures forty units take longer than the ten seconds in which a second failure counts. */
    @Test fun aSecondDecoderThatShowsNothingStopsVideoHoweverLongThatTakes() {
        val clip = TestVideo.clip()
        var now = 1_000L
        val taken = AtomicInteger()
        val silent = Fake { _, _ -> taken.incrementAndGet(); VideoDecoder.Offer.TAKEN }
        val video = video(silent) { now }
        video.attach(screen().surface)
        fun sixteenSeconds() {
            repeat(40) {
                val before = taken.get()
                now += 400
                video.writeUnit(clip.units[0])
                waitFor("taken") { taken.get() > before }
            }
            now += 1_000
        }
        sixteenSeconds()
        waitFor("the first one is given up") { silent.released.get() == 1 && video.needsKeyframe() }
        assertFalse(video.stopped)
        sixteenSeconds()
        waitFor("stopped") { video.stopped }
        assertEquals(2, silent.opened.get())
    }

    /** Nothing was shown before either failure, so only the new surface tells that the second one is another problem. */
    @Test fun aFailureOnAnEarlierSurfaceDoesNotCountOnTheNext() {
        val clip = TestVideo.clip()
        var now = 1_000L
        val watched = Watched().apply { silent = true }
        val video = video(watched) { now }
        video.attach(screen().surface)
        video.writeUnit(clip.units[0])
        waitFor("a decoder on the first surface") { watched.taken.size == 1 }
        watched.fail(retry = true)
        waitFor("it is gone") { watched.live == 0 }

        val second = screen()
        onMain { video.attach(second.surface) }
        now += 60_000
        video.writeUnit(clip.units[0])
        waitFor("a decoder on the second surface") { watched.taken.size == 2 }
        watched.fail(retry = true)
        waitFor("it is gone, too") { watched.live == 0 }
        watched.settle()
        assertFalse(video.stopped)
        watched.silent = false
        playUntilRendered(video, clip, 5)
        assertEquals("a new one on the same surface", 3, watched.opened.get())
        waitFor("a picture") { second.pictures.get() > 0 }
        assertFalse(video.stopped)
    }

    /** With the real decoder: nothing but asking for the next one would ever happen. */
    @Test fun aKeyframeThatNeverFitsStopsVideo() {
        val clip = TestVideo.clip()
        val sets = H264.parameterSets(clip.units[0])!!
        // Made in one piece: an app on Android 7 may have 48 MB in all.
        val head = sets.sps + sets.pps + byteArrayOf(0, 0, 0, 1, 0x65)
        val huge = head.copyOf(head.size + 16 * 1024 * 1024)
        val watched = Watched()
        val video = video(watched)
        video.attach(screen().surface)
        video.writeUnit(huge)
        waitFor("dropped") { video.droppedUnits == 1 }
        waitFor("asked for again") { video.needsKeyframe() }
        assertFalse("one more try", video.stopped)
        video.writeUnit(huge)
        waitFor("stopped") { video.stopped }
        assertEquals("BufferOverflowException", assertThrows(IllegalStateException::class.java) { video.writeUnit(huge) }.message)
        assertEquals(2, watched.opened.get())
        waitFor("released") { watched.live == 0 }
        assertEquals(0, watched.taken.size)
    }

    /** A new screen attaches before the old one hears that its surface is gone. */
    @Test fun aLateDetachOfAnOldSurfaceChangesNothing() {
        val clip = TestVideo.clip()
        val watched = Watched()
        val video = video(watched)
        val old = screen()
        val new = screen()
        video.attach(old.surface)
        playUntilRendered(video, clip, 5)
        onMain { video.attach(new.surface) }
        playUntilRendered(video, clip, 5)
        onMain { video.detach(old.surface) }
        assertEquals("still decoding", 1, watched.live)
        assertFalse(video.needsKeyframe())
        val pictures = new.pictures.get()
        playUntilRendered(video, clip, 10)
        waitFor("pictures on the new screen") { new.pictures.get() > pictures + 5 }
        assertEquals(2, watched.opened.get())

        onMain { video.detach(new.surface) }
        assertEquals("its own detach counts", 0, watched.live)
        assertFalse(video.needsKeyframe())
        video.detach(new.surface)
        video.attach(old.surface)
        assertTrue(video.needsKeyframe())
        video.close()
        video.detach(old.surface)
    }

    /** The surface goes away while the decoder's thread is busy with the first of two units; the second needs another decoder. */
    @Test fun noDecoderStartsOnASurfaceThatIsGoingAway() {
        val small = TestVideo.clip()
        val (width, height) = if (TestVideo.encoderWorks) 1280 to 720 else 848 to 480
        val other = TestVideo.clip(width, height, 1)
        val busy = CountDownLatch(1)
        val go = gate()
        val fake = Fake { _, events -> busy.countDown(); go.await(); events.onFrame(); VideoDecoder.Offer.TAKEN }
        val video = video(fake)
        video.attach(screen().surface)
        video.writeUnit(small.units[0])
        assertTrue(busy.await(5, TimeUnit.SECONDS))
        video.writeUnit(other.units[0])
        val detaching = Thread { video.attach(null) }.apply { start() }
        waitFor("detach waits for the decoder") { detaching.state == Thread.State.TIMED_WAITING }
        go.countDown()
        detaching.join()
        waitFor("dropped with its surface") { video.droppedUnits == 1 }
        assertEquals(1, fake.opened.get())
        assertEquals(1, fake.released.get())
    }

    /** MediaCodec's own callbacks, straight into the decoder: what it makes of errors, and that it is quiet once released. */
    @Test fun theDecoderReportsErrorsByKindAndNothingAfterItsRelease() {
        val clip = TestVideo.clip()
        val heard = CopyOnWriteArrayList<String>()
        val events = object : VideoDecoder.Events {
            override fun onRoom() { heard += "room" }
            override fun onFrame() { heard += "frame" }
            override fun onSize(width: Int, height: Int) { heard += "size ${width}x$height" }
            override fun onError(error: DecoderFailed) { heard += "error ${error.reason} ${error.retry}" }
        }
        // The constructor is not public; the action codes are MediaCodec's: 0 fatal, 1 transient, 2 recoverable.
        val constructor = MediaCodec.CodecException::class.java.getDeclaredConstructor(Int::class.java, Int::class.java, String::class.java).apply { isAccessible = true }
        fun codecError(action: Int) = constructor.newInstance(-1, action, "details that must not be passed on") as MediaCodec.CodecException
        val thread = HandlerThread("test-decoder").apply { start() }
        val handler = Handler(thread.looper)
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC) // only to have one to pass
        fun onThread(block: () -> Unit) {
            val done = CountDownLatch(1)
            var error: Throwable? = null
            handler.post { try { block() } catch (e: Throwable) { error = e }; done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            error?.let { throw it }
        }
        try {
            lateinit var decoder: AvcDecoder
            onThread { decoder = AvcDecoder.open(H264.parameterSets(clip.units[0])!!, screen().surface, handler, events) as AvcDecoder }
            waitFor("an input buffer") { "room" in heard }
            onThread {
                heard.clear()
                for (action in 0..2) decoder.onError(codec, codecError(action))
                assertEquals(listOf("error CodecException false", "error CodecException true", "error CodecException true"), heard)
                heard.clear()
                decoder.release()
                decoder.onInputBufferAvailable(codec, 0)
                decoder.onOutputBufferAvailable(codec, 0, MediaCodec.BufferInfo().apply { set(0, 1, 0, 0) })
                decoder.onOutputFormatChanged(codec, MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 640, 360))
                for (action in 0..2) decoder.onError(codec, codecError(action))
                assertEquals("no event after release", emptyList<String>(), heard)
                val failed = assertThrows(DecoderFailed::class.java) { decoder.offer(clip.units[0]) }
                assertEquals("IllegalStateException", failed.reason)
                assertTrue("a new one may work", failed.retry)
                decoder.release()
            }
            onThread { assertEquals("nothing was left on its way", emptyList<String>(), heard) }
        } finally {
            codec.release()
            thread.quitSafely()
        }
    }

    // ---- The call screen. A stand-in for Python sends clips as Muse does; nothing connects. ----

    /** A video call without Muse: one unit every 40 ms, and a keyframe next when one is asked for. */
    private class Muse(@Volatile var clip: TestVideo.Clip) : CallEngine {
        val runs = AtomicInteger()
        @Volatile var video: CallVideo? = null
        @Volatile var audio: CallAudio? = null
        /** As upstream: a video that has stopped does not end the call. */
        @Volatile var videoStopped = false
        private val over = CountDownLatch(1)
        @Volatile private var reason = "hung_up"

        /** Ends the call from Muse's side. */
        fun end(why: String) { reason = why; over.countDown() }

        override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject = throw AssertionError("a voice call")

        override fun runVideo(audio: CallAudio, video: CallVideo, listener: CallListener, optionsJson: String): JSONObject {
            this.audio = audio; this.video = video
            runs.incrementAndGet()
            for (state in listOf("connecting", "ready")) listener.onEvent("""{"type":"state","state":"$state"}""")
            var playing = clip
            var at = 0
            var next = SystemClock.elapsedRealtime()
            do {
                if (clip !== playing) { playing = clip; at = 0 }
                if (!videoStopped) try {
                    video.writeUnit(playing.units[at])
                    at = if (video.needsKeyframe()) 0 else (at + 1) % playing.units.size
                } catch (_: IllegalStateException) { videoStopped = true }
                next += TestVideo.FRAME_MS
            } while (!over.await(maxOf(0, next - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS))
            return JSONObject().put("ok", true).put("reason", reason)
        }

        override fun hangUp(): Boolean { over.countDown(); return true }
    }

    /** A microphone that always hears the same loudness. */
    private class Hum : CaptureSource {
        override val sampleRate = 24000
        @Volatile private var running = true
        override fun start() = true
        override fun read(into: ShortArray): Int {
            Thread.sleep(into.size * 1000L / sampleRate)
            into.fill(3000)
            return if (running) into.size else -1
        }
        override fun stop() { running = false }
    }

    private val isTv get() = Hardware.isTv(context)
    private val savedCall = listOf(CallSession.engine, CallSession.audioFactory, CallSession.videoFactory, CallSession.videoCheck, CallSession.permissionCheck)

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    @Before fun wake() { shell("input keyevent KEYCODE_WAKEUP") }

    /** What [muse] sets up, and any call, screen or rotation that a test left behind. */
    private fun endCall() {
        CallSession.hangUp()
        waitFor("the call is over") { !CallSession.isActive() }
        waitFor("no call screen is left") { onScreenNow { front()?.finish(); GadgetApplication.visibleActivity.get() !is CallActivity } }
        @Suppress("UNCHECKED_CAST")
        savedCall.let { (engine, audio, video, check, permission) ->
            CallSession.engine = engine as CallEngine
            CallSession.audioFactory = audio as (Context) -> CallAudio
            CallSession.videoFactory = video as (Context) -> CallVideo
            CallSession.videoCheck = check as () -> JSONObject
            CallSession.permissionCheck = permission as (Context) -> Boolean
        }
        Hardware.micOverride = null
    }

    private fun muse(opener: VideoDecoder.Opener? = null, clip: TestVideo.Clip = TestVideo.clip()): Muse {
        Hardware.micOverride = true
        CallSession.permissionCheck = { true }
        CallSession.audioFactory = { CallAudio(it, Hum()) }
        CallSession.videoCheck = { JSONObject().put("ok", true).put("error", "") }
        if (opener != null) CallSession.videoFactory = { CallVideo(it, opener, SystemClock::elapsedRealtime) }
        context.getSharedPreferences(CallActivity.PREFS, Context.MODE_PRIVATE).edit().putBoolean(CallActivity.NOTICE_KEY, true).commit()
        return Muse(clip).also { CallSession.engine = it }
    }

    private fun <T> onScreenNow(block: () -> T): T {
        var out: T? = null
        instrumentation.runOnMainSync { out = block() }
        @Suppress("UNCHECKED_CAST") return out as T
    }

    /** The call screen in front. */
    private fun front(): CallActivity? = (GadgetApplication.visibleActivity.get() as? CallActivity)?.takeIf { !it.isFinishing && !it.isDestroyed }
    private fun view(screen: Activity, tag: String): View? = onScreenNow { screen.window.decorView.findViewWithTag(tag) }
    private fun shown(screen: Activity, tag: String): Boolean = onScreenNow { screen.window.decorView.findViewWithTag<View>(tag)?.isShown ?: false }
    private fun usable(screen: Activity, tag: String): Boolean = shown(screen, tag) && onScreenNow { screen.window.decorView.findViewWithTag<View>(tag).isEnabled }
    private fun text(screen: Activity, tag: String): String = onScreenNow { (screen.window.decorView.findViewWithTag<View>(tag) as? TextView)?.text?.toString().orEmpty() }
    private fun click(screen: Activity, tag: String) = onMain { screen.window.decorView.findViewWithTag<View>(tag).performClick() }
    private fun focus(screen: Activity): Any? = onScreenNow { screen.currentFocus?.tag }

    private fun withScreen(body: (CallActivity) -> Unit) {
        ActivityScenario.launch<CallActivity>(Intent(context, CallActivity::class.java)).use {
            waitFor("the call screen") { front() != null }
            body(front()!!)
        }
    }

    /** Turns the phone, for as long as the call screen is there, and returns the screen that is in front then. */
    private fun turn(orientation: Int): CallActivity {
        val landscape = orientation != ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onMain { front()!!.requestedOrientation = orientation }
        waitFor("turned to $orientation") { onScreenNow { front()?.window?.decorView?.run { width > 0 && (width > height) == landscape } ?: false } }
        return front()!!
    }

    /** Taps Video call and waits until the call runs and [frames] frames were shown. */
    private fun dialVideo(screen: CallActivity, muse: Muse, frames: Int = 10) {
        waitFor("the Video call button") { usable(screen, "call_video") }
        click(screen, "call_video")
        waitFor("the video call") { muse.runs.get() == 1 }
        if (frames > 0) morePictures(muse, frames)
    }

    private fun morePictures(muse: Muse, count: Int = 10) {
        val goal = muse.video!!.renderedFrames + count
        waitFor("$count more frames") { muse.video!!.renderedFrames >= goal }
    }

    private fun assertLive() { assertEquals("listening", CallSession.state); assertTrue(CallSession.isActive()) }

    private fun screenshot(): Bitmap? = instrumentation.uiAutomation.takeScreenshot()?.let { shot -> shot.copy(Bitmap.Config.ARGB_8888, false).also { shot.recycle() } }

    /**
     * What somebody in front of the device sees: the clip's bright and dark halves where the picture is, in the shape of
     * [width] x [height] and as large as its room allows, and Hang up, whole and without scrolling.
     */
    private fun assertVideoCallIsVisible(screen: CallActivity, width: Int = 640, height: Int = 360) {
        waitFor("a picture of ${width}x$height") {
            onScreenNow {
                val picture = screen.window.decorView.findViewWithTag<View>("call_picture") ?: return@onScreenNow false
                picture.isShown && picture.width > 0 && abs(picture.width * height - picture.height * width) <= maxOf(width, height)
            }
        }
        val at = IntArray(2)
        val picture = view(screen, "call_picture") as SurfaceView
        onMain {
            val room = picture.parent as View
            assertTrue("${picture.width}x${picture.height} in ${room.width}x${room.height}", picture.width <= room.width && picture.height <= room.height)
            assertTrue("as large as it can be: ${picture.width}x${picture.height} in ${room.width}x${room.height}", room.width - picture.width <= 1 || room.height - picture.height <= 1)
            assertFalse("the picture takes no focus", picture.isFocusable)
            val window = Rect().also { screen.window.decorView.getGlobalVisibleRect(it) }
            assertTrue("the picture has most of the screen: ${room.height} of ${window.height()}", room.height > window.height() / 2)
            val hangUp = screen.window.decorView.findViewWithTag<View>("call_hangup")
            val seen = Rect()
            assertTrue("Hang up is in view", hangUp.isShown && hangUp.getGlobalVisibleRect(seen))
            assertEquals("all of it", hangUp.width to hangUp.height, seen.width() to seen.height())
            assertTrue("below the picture", seen.top >= IntArray(2).also { room.getLocationOnScreen(it) }[1] + room.height)
            assertTrue("nothing to scroll", generateSequence(hangUp.parent) { it.parent }.none { it is ScrollView })
            assertFalse("no transcript box", screen.window.decorView.findViewWithTag<View>("call_transcript")?.isShown ?: false)
            picture.getLocationOnScreen(at)
        }
        // The window system puts the two together a moment later than the view knows its place.
        var seen = "no screenshot"
        val end = SystemClock.elapsedRealtime() + 5_000
        while (true) {
            val shot = screenshot()
            if (shot != null) {
                fun light(part: Double): Int = Color.green(shot.getPixel(at[0] + (picture.width * part).toInt(), at[1] + picture.height / 4))
                val left = light(0.25)
                val right = light(0.75)
                shot.recycle()
                if (left > 150 && right < 100) return
                seen = "left $left, right $right"
            }
            assertTrue("the picture is not on the display: $seen", SystemClock.elapsedRealtime() < end)
            SystemClock.sleep(100)
        }
    }

    @Test fun videoCallShowsThePictureAndHangUp() {
        val watched = Watched()
        val muse = muse(watched)
        withScreen { screen ->
            dialVideo(screen, muse)
            assertEquals("On a video call", text(screen, "call_status"))
            assertVideoCallIsVisible(screen)
            waitFor("the microphone's level") { (view(screen, "call_level") as ProgressBar).progress in 5..50 }
            click(screen, "call_hangup")
            waitFor("ended") { text(screen, "call_status") == "Call ended" }
            assertEquals("hung_up", CallSession.endReason)
            waitFor("the picture is gone") { !shown(screen, "call_picture") }
            waitFor("a new call can be made") { usable(screen, "call_dial") && usable(screen, "call_video") }
            assertFalse(muse.audio!!.isActive())
            assertEquals("one decoder, released", 1 to 0, watched.opened.get() to watched.live)
            waitFor("its thread ends") { noWorkerLeft() }
            assertTrue("the transcript box is back", shown(screen, "call_transcript"))
        }
    }

    /** It hears a live region only while that is in the window. Muse ends the call here, so the text is set once and not again by a hang-up's second step. */
    @Test fun aScreenReaderHearsThatTheVideoCallHasEnded() {
        val muse = muse()
        val said = CopyOnWriteArrayList<String>()
        val text = AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT
        instrumentation.uiAutomation.setOnAccessibilityEventListener { event ->
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && event.contentChangeTypes and text != 0 && event.packageName == context.packageName)
                event.source?.let { if (it.liveRegion != View.ACCESSIBILITY_LIVE_REGION_NONE) said += it.text?.toString().orEmpty() }
        }
        try {
            withScreen { screen ->
                dialVideo(screen, muse)
                waitFor("the call is announced", 3_000) { "On a video call" in said }
                muse.end("media_lost")
                waitFor("ended") { text(screen, "call_status") == "Call ended" }
                waitFor("the end is announced; heard $said", 3_000) { "Call ended" in said }
                assertEquals("The connection was lost", text(screen, "call_message"))
            }
        } finally { instrumentation.uiAutomation.setOnAccessibilityEventListener(null) }
    }

    /** The session makes the picture on its worker, the window system the surface: the order is not fixed. */
    @Test fun thePictureShowsWhicheverIsThereFirst() {
        val made = gate()
        var muse = muse()
        CallSession.videoFactory = { made.await(); CallVideo(it) }
        withScreen { screen ->
            waitFor("the Video call button") { usable(screen, "call_video") }
            click(screen, "call_video")
            waitFor("the surface") { onScreenNow { screen.window.decorView.findViewWithTag<SurfaceView>("call_picture")?.holder?.surface?.isValid ?: false } }
            assertEquals("Connecting…", text(screen, "call_status"))
            assertNull(CallSession.picture)
            made.countDown()
            waitFor("the video call") { muse.runs.get() == 1 }
            morePictures(muse)
            assertVideoCallIsVisible(screen)
        }
        endCall()
        muse = muse()
        assertTrue(CallSession.start(context, video = true))
        waitFor("the video call") { muse.runs.get() == 1 }
        waitFor("units are dropped") { muse.video!!.droppedUnits > 10 }
        withScreen { screen ->
            morePictures(muse)
            assertVideoCallIsVisible(screen)
        }
    }

    @Test fun videoStoppedShowsALineAndTheCallGoesOn() {
        for (hangs in listOf(false, true)) {
            val watched = Watched()
            val muse = muse(watched)
            withScreen { first ->
                dialVideo(first, muse, 5)
                assertFalse(shown(first, "call_video_stopped"))
                val release = gate()
                if (hangs) watched.beforeRelease = { release.await() }
                watched.fail(retry = false)
                waitFor("the line, decoder hangs $hangs") { shown(first, "call_video_stopped") && !shown(first, "call_picture") }
                assertEquals("Video stopped", text(first, "call_video_stopped"))
                waitFor("Muse's video goes nowhere") { muse.videoStopped }
                SystemClock.sleep(500)
                assertLive()
                assertTrue("the sound goes on", muse.audio!!.isActive())
                assertEquals("On a video call", text(first, "call_status"))
                onMain { first.recreate() }
                waitFor("rebuilt") { front().let { it != null && it !== first } }
                val screen = front()!!
                waitFor("the line is there again") { shown(screen, "call_video_stopped") && !shown(screen, "call_picture") }
                assertEquals("no decoder for it", 1, watched.opened.get())
                val asked = SystemClock.elapsedRealtime()
                click(screen, "call_hangup")
                waitFor("ended", 2_000) { text(screen, "call_status") == "Call ended" }
                waitFor("and over", 3_000) { !CallSession.isActive() }
                Log.i(TAG, "hung up in ${SystemClock.elapsedRealtime() - asked} ms, decoder hangs $hangs")
                release.countDown()
                waitFor("released") { watched.live == 0 && noWorkerLeft() }
            }
        }
    }

    @Test fun tvLeavingAVideoCallHangsUp() {
        assumeTrue("a phone's call goes on", isTv)
        val watched = Watched()
        val muse = muse(watched)
        withScreen { screen ->
            dialVideo(screen, muse)
            shell("input keyevent KEYCODE_HOME")
            waitFor("leaving hangs up", 3_000) { CallSession.state == "ended" }
            assertEquals("left_screen", CallSession.endReason)
            waitFor("everything is released", 3_000) { !CallSession.isActive() && !muse.audio!!.isActive() && watched.live == 0 && noWorkerLeft() }
        }
    }

    @Test fun dpadReachesVideoCallAndHangUp() {
        assumeTrue("needs a remote", isTv)
        val muse = muse()
        instrumentation.setInTouchMode(false)
        withScreen { screen ->
            waitFor("focus on Call") { onScreenNow { screen.hasWindowFocus() } && focus(screen) == "call_dial" }
            waitFor("the Video call button") { usable(screen, "call_video") }
            // The transcript is above all three, and down leads back to the first, not to the one in the middle.
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP)
            waitFor("focus on the transcript", 2_000) { onScreenNow { screen.currentFocus is ScrollView } }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            waitFor("focus on a button", 2_000) { onScreenNow { screen.currentFocus !is ScrollView } }
            assertEquals("down from the transcript", "call_dial", focus(screen))
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            waitFor("focus on Video call", 2_000) { focus(screen) == "call_video" }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            waitFor("and back on Call", 2_000) { focus(screen) == "call_dial" }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            waitFor("focus on Video call", 2_000) { focus(screen) == "call_video" }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("the video call") { muse.runs.get() == 1 }
            waitFor("focus on Hang up") { focus(screen) == "call_hangup" }
            morePictures(muse)
            for (key in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)) {
                instrumentation.sendKeyDownUpSync(key)
                assertEquals("focus stays on Hang up", "call_hangup", focus(screen))
            }
            assertVideoCallIsVisible(screen)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("ended", 2_000) { CallSession.state == "ended" }
            assertEquals("hung_up", CallSession.endReason)
            waitFor("focus is back on Call") { focus(screen) == "call_dial" }
        }
    }

    @Test fun rotationKeepsTheVideoCall() {
        assumeFalse("a TV does not turn", isTv)
        val watched = Watched()
        val muse = muse(watched)
        withScreen {
            var screen = turn(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            dialVideo(screen, muse)
            assertVideoCallIsVisible(screen)
            for ((n, orientation) in listOf(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE).withIndex()) {
                val before = screen
                screen = turn(orientation)
                assertNotSame("rebuilt", before, screen)
                morePictures(muse)
                assertVideoCallIsVisible(screen)
                assertEquals("On a video call", text(screen, "call_status"))
                assertEquals("a decoder for each screen, one at a time", n + 2 to 1, watched.opened.get() to watched.live)
            }
            assertLive()
            assertEquals("the same call", 1, muse.runs.get())
            assertFalse(muse.video!!.stopped)
            click(screen, "call_hangup")
            waitFor("over") { !CallSession.isActive() && watched.live == 0 }
        }
    }

    /** The real service, unpaired, for its notification. Without the permission it gets no microphone type, and then a call ends with its screen. */
    private fun withService(body: () -> Unit) {
        shell("pm grant ${context.packageName} ${Manifest.permission.RECORD_AUDIO}")
        if (Build.VERSION.SDK_INT >= 33) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        onMain { GadgetService.start(context) }
        try {
            waitFor("the service") { GadgetService.foregroundTypeForTest() >= 0 }
            body()
        } finally {
            onMain { GadgetService.stop(context) }
            waitFor("the service has stopped") { GadgetService.foregroundTypeForTest() < 0 }
        }
    }

    @Test fun aVideoCallInTheBackgroundGoesOnWithoutAPicture() {
        assumeFalse("a TV hangs up", isTv)
        val watched = Watched()
        val muse = muse(watched)
        withService {
            withScreen { screen ->
                dialVideo(screen, muse)
                val video = muse.video!!
                shell("input keyevent KEYCODE_HOME")
                waitFor("the picture has let go") { watched.live == 0 }
                val notes = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                waitFor("the in-call notification") { notes.activeNotifications.any { n -> n.notification.actions?.any { it.title.toString() == "Hang up" } == true } }
                val rendered = video.renderedFrames
                val dropped = video.droppedUnits
                waitFor("units are dropped") { video.droppedUnits > dropped + 25 }
                assertEquals("nothing is drawn", rendered, video.renderedFrames)
                assertFalse("and no keyframe asked for", video.needsKeyframe())
                assertLive()
                assertTrue(muse.audio!!.isActive())
                context.startActivity(Intent(context, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                waitFor("back") { front() != null }
                morePictures(muse)
                assertVideoCallIsVisible(front()!!)
                assertEquals(1, muse.runs.get())
            }
        }
    }

    /**
     * Another call screen over [old]. The system hands a start to the call screen on top, so it goes through a screen that is
     * gone before it shows, and [old] stops only after the new one is up.
     */
    private fun withAnotherScreen(old: CallActivity, seeThrough: Boolean = false, body: (CallActivity) -> Unit) {
        val app = context.applicationContext as Application
        val relay = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                if (activity is SettingsActivity) {
                    activity.startActivity(Intent(activity, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
                    activity.finish()
                } else if (seeThrough && activity is CallActivity) Modern11.seeThrough(activity)
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, out: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(relay)
        try {
            onMain { old.startActivity(Intent(old, SettingsActivity::class.java)) }
            waitFor("another screen") { front().let { it != null && it !== old } }
            body(front()!!)
        } finally { app.unregisterActivityLifecycleCallbacks(relay) }
    }

    /** The old screen stops after the new one is up, so its surface goes last. */
    @Test fun theOldScreenDoesNotDetachTheNewSurface() {
        val watched = Watched()
        val muse = muse(watched)
        withScreen { old ->
            dialVideo(old, muse)
            val gone = AtomicInteger()
            val picture = view(old, "call_picture") as SurfaceView
            onMain { picture.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {}
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                override fun surfaceDestroyed(holder: SurfaceHolder) { gone.incrementAndGet() }
            }) }
            withAnotherScreen(old) { new ->
                waitFor("the old surface is gone") { gone.get() == 1 }
                morePictures(muse, 25)
                assertVideoCallIsVisible(new)
                assertEquals("a decoder for each, one at a time", 2 to 1, watched.opened.get() to watched.live)
                assertLive()
                // Back on the old one, with a new surface; here the new screen's goes last.
                onMain { new.finish() }
                waitFor("the old screen is in front") { front() === old }
                waitFor("the new one is gone") { new.isDestroyed }
                morePictures(muse, 25)
                assertVideoCallIsVisible(old)
                assertEquals(3 to 1, watched.opened.get() to watched.live)
                assertLive()
            }
        }
    }

    /** The screen under a see-through one keeps its surface, so nothing but its return to the front tells that the picture belongs there again. */
    @Test fun aScreenThatWasOnlyCoveredTakesThePictureBack() {
        assumeTrue("needs screens that can be made see-through", Build.VERSION.SDK_INT >= 30)
        val watched = Watched()
        val muse = muse(watched)
        withScreen { old ->
            dialVideo(old, muse)
            val surface = (view(old, "call_picture") as SurfaceView).holder.surface
            withAnotherScreen(old, seeThrough = true) { new ->
                waitFor("the picture is there now") { watched.opened.get() == 2 }
                morePictures(muse)
                assertTrue("the covered one kept its surface", surface.isValid)
                // Whatever the session tells, it tells both screens; the covered one leaves the picture where it is.
                onMain { old.refresh() }
                morePictures(muse)
                assertEquals(2 to 1, watched.opened.get() to watched.live)
                onMain { new.finish() }
                waitFor("the old screen is in front") { front() === old }
                waitFor("the new one is gone") { new.isDestroyed }
                waitFor("the picture is back") { watched.opened.get() == 3 }
                morePictures(muse)
                assertVideoCallIsVisible(old)
                assertEquals(3 to 1, watched.opened.get() to watched.live)
                assertLive()
            }
        }
    }

    /** On a TV the card is in the call screen, over the picture: that goes on under it, on the same surface and decoder. */
    @Test fun aCardOverAVideoCallKeepsThePicture() {
        assumeTrue("a phone opens the card on a screen of its own", isTv)
        fun command(name: String, params: String = "{}") = assertTrue(name, JSONObject(DeviceBridge.current!!.invoke(name, params)).getBoolean("ok"))
        val watched = Watched()
        val muse = muse(watched)
        instrumentation.setInTouchMode(false)
        withService {
            withScreen { screen ->
                dialVideo(screen, muse)
                assertVideoCallIsVisible(screen)
                command("screen.show", """{"title":"Weather","text":"Sunny"}""")
                waitFor("the card and its sign") { shown(screen, "call_card") && shown(screen, "call_card_sign") }
                // The clip's left half is bright, the card is dark there.
                val picture = view(screen, "call_picture")!!
                val at = IntArray(2)
                onMain { picture.getLocationOnScreen(at) }
                waitFor("the card covers the picture") {
                    screenshot()?.let { shot -> (Color.green(shot.getPixel(at[0] + picture.width / 4, at[1] + picture.height / 4)) < 100).also { shot.recycle() } } ?: false
                }
                morePictures(muse, 50)
                assertSame("the same screen", screen, front())
                assertLive()
                assertEquals("the same decoder", 1 to 1, watched.opened.get() to watched.live)
                shell("input keyevent KEYCODE_BACK")
                waitFor("the card is gone") { !shown(screen, "call_card") }
                assertVideoCallIsVisible(screen)
                morePictures(muse)
                assertEquals("still the same decoder", 1 to 1, watched.opened.get() to watched.live)
                assertEquals("call_hangup", focus(screen))
                assertLive()
                // The call ends under a card, and its picture goes with it.
                command("screen.show", """{"title":"Weather","text":"Sunny"}""")
                waitFor("the card") { shown(screen, "call_card") }
                muse.end("remote_end")
                waitFor("only the card is left") { view(screen, "call_picture") == null && shown(screen, "call_card") && !shown(screen, "call_card_sign") }
                waitFor("everything is released") { watched.live == 0 && noWorkerLeft() }
                command("screen.clear")
                waitFor("Call ended") { !shown(screen, "call_card") && text(screen, "call_status") == "Call ended" && focus(screen) == "call_dial" }
            }
        }
    }

    @Test fun pictureKeepsItsShape() {
        val wide = TestVideo.clip()
        val tall = TestVideo.clip(480, 640, 1)
        val muse = muse(clip = wide)
        withScreen { first ->
            val screen = if (isTv) first else turn(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            dialVideo(screen, muse)
            assertVideoCallIsVisible(screen, 640, 360)
            for ((clip, width, height) in listOf(Triple(tall, 480, 640), Triple(wide, 640, 360))) {
                muse.clip = clip
                waitFor("the new size is known") { muse.video!!.videoSize == width to height }
                morePictures(muse)
                assertVideoCallIsVisible(screen, width, height)
            }
            assertSame("the same screen", screen, front())
            assertFalse(muse.video!!.stopped)
            assertLive()
        }
    }

    /** The Python side: it writes to this class and asks it, and its entry point takes what the app passes. Nothing is connected, so the call is refused. */
    @Test fun thePackagedVideoCallReachesTheDecoder() {
        Startup.ensurePython(context)
        val clip = TestVideo.clip()
        val voice = Python.getInstance().getModule("androidtv.voice")
        assertTrue(voice.callAttr("video_available").toBoolean())
        val video = video()
        video.attach(screen().surface)
        val output = voice.callAttr("AndroidVideo", video)
        assertTrue("it asks Muse for a keyframe", output["needs_keyframe"]!!.toBoolean())
        for (unit in clip.units) {
            output.callAttr("write_unit", Python.getInstance().builtins.callAttr("bytes", unit))
            SystemClock.sleep(TestVideo.FRAME_MS)
        }
        waitFor("most frames rendered") { video.renderedFrames >= clip.units.size * 9 / 10 }
        assertFalse(output["needs_keyframe"]!!.toBoolean())
        val events = CopyOnWriteArrayList<String>()
        val result = PythonCallEngine.runVideo(CallAudio(context, Hum()), video, { events += it }, """{"full_duplex":false}""")
        assertFalse(result.optBoolean("ok", true))
        assertEquals("Not connected to Muse", result.optString("error"))
        assertEquals("no call, no events", emptyList<String>(), events)
        assertFalse("the picture is not Python's to close", video.stopped)
        assertTrue(Thread.getAllStackTraces().keys.any { it.name == "call-video" })
    }

    private companion object { const val TAG = "VideoDeviceTest" }
}

/** API 30 calls live here: the test runner reflects over the test class, which must load on API 24. */
@androidx.annotation.RequiresApi(30)
private object Modern11 {
    fun seeThrough(activity: Activity) { activity.setTranslucent(true) }
}
