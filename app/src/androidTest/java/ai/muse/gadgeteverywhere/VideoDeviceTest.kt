package ai.muse.gadgeteverywhere

import android.content.Context
import android.graphics.ImageFormat
import android.media.Image
import android.media.ImageReader
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.random.Random

/** Muse's call video on the device's own decoder: clips from its encoder, shown on surfaces the test reads back. */
@RunWith(AndroidJUnit4::class)
class VideoDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val videos = mutableListOf<CallVideo>()
    private val screens = mutableListOf<Screen>()
    private val gates = mutableListOf<CountDownLatch>()

    @After fun closeAll() {
        gates.forEach { it.countDown() }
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
        @Volatile private var report: ((DecoderFailed) -> Unit)? = null
        @Volatile private var thread: Handler? = null

        override fun open(sets: ParameterSets, surface: Surface, handler: Handler, events: VideoDecoder.Events): VideoDecoder {
            beforeOpen()
            val real = AvcDecoder.open(sets, surface, handler, object : VideoDecoder.Events by events {
                override fun onFrame() { beforeFrame(); events.onFrame() }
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
        assertEquals("nothing left open", 0, watched.live)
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
     * afterwards. So this asserts that the app and the queue survive and that the next video works; the rest is logged.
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
                play(video, clip.units) { written++; false }
                if (video.renderedFrames > rendered + 10) "went on" else "no pictures any more"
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

    private companion object { const val TAG = "VideoDeviceTest" }
}
