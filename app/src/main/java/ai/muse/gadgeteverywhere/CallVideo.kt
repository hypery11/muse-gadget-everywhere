package ai.muse.gadgeteverywhere

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** What has to be known about an H.264 access unit: NAL units joined with 4-byte start codes, as upstream's depacketizer delivers them. */
object H264 {
    private const val KEY_SLICE = 5
    private const val SPS = 7
    private const val PPS = 8
    private const val START_CODE_SIZE = 4

    /** Upstream's voice_video.is_keyframe: a piece between 4-byte start codes begins with a NAL unit of type 5. */
    fun isKeyframe(unit: ByteArray): Boolean {
        eachNal(unit) { start, _ -> if (type(unit, start) == KEY_SLICE) return true }
        return false
    }

    /** The unit's parameter sets, or null when one of the two kinds is missing. */
    fun parameterSets(unit: ByteArray): ParameterSets? {
        val sps = ByteArrayOutputStream()
        val pps = ByteArrayOutputStream()
        eachNal(unit) { start, end ->
            val to = when (type(unit, start)) { SPS -> sps; PPS -> pps; else -> null }
            if (to != null && start >= START_CODE_SIZE) to.write(unit, start - START_CODE_SIZE, end - start + START_CODE_SIZE)
        }
        return if (sps.size() == 0 || pps.size() == 0) null else ParameterSets(sps.toByteArray(), pps.toByteArray())
    }

    private fun type(unit: ByteArray, at: Int) = unit[at].toInt() and 0x1F

    /** Visits every piece that is not empty, also what comes before the first start code. */
    private inline fun eachNal(unit: ByteArray, visit: (start: Int, end: Int) -> Unit) {
        var start = 0
        while (start < unit.size) {
            val end = startCode(unit, start)
            if (end > start) visit(start, end)
            start = end + START_CODE_SIZE
        }
    }

    /** Where the next start code begins, or the end of the unit. */
    private fun startCode(unit: ByteArray, from: Int): Int {
        for (i in from..unit.size - START_CODE_SIZE) {
            if (unit[i + 3] == 1.toByte() && unit[i + 2] == 0.toByte() && unit[i + 1] == 0.toByte() && unit[i] == 0.toByte()) return i
        }
        return unit.size
    }
}

/** What a decoder is set up with: MediaFormat's csd-0 and csd-1, each NAL unit with its start code. */
class ParameterSets(val sps: ByteArray, val pps: ByteArray)

/**
 * Access units on their way to the decoder, with the drop rules of upstream's VideoStream: a full queue refuses the new
 * unit, and then everything up to the next keyframe, so the decoder never gets a unit whose reference is missing.
 * One thread offers and one thread takes; neither ever waits for the other.
 */
class UnitQueue(val maxPending: Int = 8) {
    private val units = ConcurrentLinkedQueue<ByteArray>()
    private val pending = AtomicInteger()
    private val refused = AtomicInteger()

    /** Only a keyframe is accepted. The taking side sets it too, when the decoder lost its place. */
    @Volatile var needsKeyframe: Boolean = true
    val dropped: Int get() = refused.get()

    init { require(maxPending > 0) { "maxPending must be positive" } }

    /** False when the unit was dropped. */
    fun offer(unit: ByteArray): Boolean {
        if (needsKeyframe) {
            if (!H264.isKeyframe(unit)) return refuse()
            needsKeyframe = false
        }
        if (pending.incrementAndGet() > maxPending) {
            pending.decrementAndGet()
            needsKeyframe = true
            return refuse()
        }
        units.add(unit)
        return true
    }

    private fun refuse(): Boolean { refused.incrementAndGet(); return false }

    fun peek(): ByteArray? = units.peek()

    fun poll(): ByteArray? = units.poll()?.also { pending.decrementAndGet() }
}

/** A decoder that cannot go on. [reason] is a class name, the only thing said about it. [retry]: a new decoder may work. */
internal class DecoderFailed(val reason: String, val retry: Boolean) : Exception(reason)

/** Decodes units onto one surface. Its calls and its events all happen on the thread of the handler it was opened with. */
internal interface VideoDecoder {
    enum class Offer { TAKEN, FULL, TOO_LARGE }

    interface Events {
        /** There is room for a unit again. */
        fun onRoom()
        /** A frame went to the surface. */
        fun onFrame()
        fun onSize(width: Int, height: Int)
        fun onError(error: DecoderFailed)
    }

    fun interface Opener {
        /** Throws [DecoderFailed] when no decoder can be started. */
        fun open(sets: ParameterSets, surface: Surface, handler: Handler, events: Events): VideoDecoder
    }

    /** Never waits for room. Throws [DecoderFailed] when the decoder broke. */
    fun offer(unit: ByteArray): Offer

    /** Lets go of the surface before it returns; there are no events afterwards. */
    fun release()
}

/** MediaCodec in asynchronous mode. */
internal class AvcDecoder private constructor(private val events: VideoDecoder.Events) : MediaCodec.Callback(), VideoDecoder {
    private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    /** Input buffers that are ours to fill. */
    private val free = ArrayDeque<Int>()
    private var timeUs = 0L
    private var released = false

    override fun offer(unit: ByteArray): VideoDecoder.Offer {
        val index = free.firstOrNull() ?: return VideoDecoder.Offer.FULL
        try {
            val buffer = codec.getInputBuffer(index) ?: throw IllegalStateException()
            if (unit.size > buffer.remaining()) return VideoDecoder.Offer.TOO_LARGE
            buffer.put(unit)
            // The times only have to rise: every frame is shown as soon as it is decoded.
            codec.queueInputBuffer(index, 0, unit.size, timeUs, 0)
        } catch (e: RuntimeException) {
            throw failure(e)
        }
        timeUs += FRAME_US
        free.removeFirst()
        return VideoDecoder.Offer.TAKEN
    }

    override fun release() {
        released = true
        // stop() returns when the codec is done with the surface. release() alone may not: on Android 15 it finishes in the background.
        try { codec.stop() } catch (_: IllegalStateException) {} // After an error there is nothing left to stop.
        codec.release()
    }

    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
        if (released) return
        free += index
        events.onRoom()
    }

    override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        if (released) return
        try {
            codec.releaseOutputBuffer(index, true)
        } catch (e: RuntimeException) {
            events.onError(failure(e))
            return
        }
        if (info.size > 0) events.onFrame()
    }

    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
        if (released) return
        events.onSize(
            extent(format, "crop-left", "crop-right", MediaFormat.KEY_WIDTH),
            extent(format, "crop-top", "crop-bottom", MediaFormat.KEY_HEIGHT),
        )
    }

    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
        if (!released) events.onError(failure(e))
    }

    /** The picture is the crop rectangle, whose edges are both inside it, or the whole frame without one. MediaFormat names the keys only from API 33 on. */
    private fun extent(format: MediaFormat, first: String, last: String, whole: String): Int =
        if (format.containsKey(first) && format.containsKey(last)) format.getInteger(last) - format.getInteger(first) + 1
        else format.getInteger(whole)

    companion object {
        private const val TAG = "AvcDecoder"
        private const val FRAME_US = 40_000L

        /** What to try, in this order: low latency first, and without the extras for a decoder that refuses them. */
        fun formats(sets: ParameterSets): List<MediaFormat> {
            // The size is only a first guess: the decoder reads the real one from the parameter sets.
            fun plain() = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(sets.sps))
                setByteBuffer("csd-1", ByteBuffer.wrap(sets.pps))
            }
            val quick = plain().apply {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            return listOf(quick, plain())
        }

        fun open(
            sets: ParameterSets,
            surface: Surface,
            handler: Handler,
            events: VideoDecoder.Events,
            formats: List<MediaFormat> = formats(sets),
        ): VideoDecoder {
            var last: Exception? = null
            for (format in formats) {
                try {
                    return start(format, surface, handler, events)
                } catch (e: Exception) { // IOException, IllegalArgumentException, IllegalStateException and its CodecException
                    Log.w(TAG, "decoder did not start: ${e.javaClass.simpleName}")
                    last = e
                }
            }
            throw failure(last!!)
        }

        private fun start(format: MediaFormat, surface: Surface, handler: Handler, events: VideoDecoder.Events): AvcDecoder {
            val decoder = AvcDecoder(events)
            try {
                decoder.codec.setCallback(decoder, handler)
                decoder.codec.configure(format, surface, null, 0)
                decoder.codec.start()
            } catch (e: Exception) {
                decoder.release()
                throw e
            }
            Log.i(TAG, "decoder started: ${decoder.codec.name}")
            return decoder
        }

        /**
         * A plain IllegalStateException means that the codec is no longer running: its state changes before the callback
         * with the reason arrives. The reason is not known then, so it gets the one retry.
         */
        private fun failure(e: Exception) = DecoderFailed(
            e.javaClass.simpleName,
            if (e is MediaCodec.CodecException) e.isRecoverable || e.isTransient else e is IllegalStateException,
        )
    }
}

/**
 * Shows Muse's call video on a surface; the counterpart of upstream's VideoPlayer.
 *
 * [writeUnit] and [needsKeyframe] are called from Python's event loop, which carries the call's audio too: they touch
 * the queue and nothing else. The decoder lives on a thread of its own, "call-video", and is created at the first keyframe
 * after a surface was attached. Without a surface there is no decoder, and units are dropped.
 *
 * A decoder that fails stops the video, never the call: [stopped] is set and [writeUnit] throws from then on, which
 * upstream takes as "video stopped".
 */
class CallVideo internal constructor(
    context: Context,
    private val opener: VideoDecoder.Opener,
    private val clock: () -> Long,
) {
    constructor(context: Context) : this(context, VideoDecoder.Opener { sets, surface, handler, events -> AvcDecoder.open(sets, surface, handler, events) }, SystemClock::elapsedRealtime)

    /** One attachment. A SurfaceView hands out the same Surface object again after it was destroyed, so the object alone does not tell. */
    private class Target(val surface: Surface)

    private val main = Handler(context.mainLooper)
    private val thread = HandlerThread("call-video").apply { start() }
    private val handler = Handler(thread.looper)
    private val queue = UnitQueue()

    /** Guards [target] and [closed] against an attach and a close at the same time; never held while waiting. */
    private val lock = Any()
    @Volatile private var target: Target? = null
    @Volatile private var closed = false

    /** Why the video stopped, as a class name. */
    @Volatile private var failure: String? = null
    private val skipped = AtomicInteger()
    private val workPosted = AtomicBoolean()

    // Only on the decoder's thread.
    private var showing: Target? = null
    private var decoder: VideoDecoder? = null
    private var sps = ByteArray(0)
    /** A unit was left out, so the running decoder can only go on with a keyframe. */
    private var gap = false
    private var lastRetry: Long? = null

    /** Called on the main thread when [videoSize] or [stopped] changed. */
    @Volatile var onChange: (() -> Unit)? = null

    /** Width and height of the picture; null until the first one is known. */
    @Volatile var videoSize: Pair<Int, Int>? = null
        private set
    @Volatile var renderedFrames: Int = 0
        private set
    val droppedUnits: Int get() = queue.dropped + skipped.get()
    val stopped: Boolean get() = failure != null

    /**
     * Shows the video on [surface] from the next keyframe on; null when the surface is about to go. Returns once the
     * decoder has let go of the surface before this one, after [SURFACE_WAIT_MS] at the latest.
     */
    fun attach(surface: Surface?) {
        val free = CountDownLatch(1)
        val over = synchronized(lock) {
            if (!closed) {
                val before = target
                if (surface != null && surface === before?.surface) return
                target = surface?.let { Target(it) }
                handler.post { work(); free.countDown() }
                if (surface != null && before == null) return
            }
            closed
        }
        when {
            !over -> await { free.await(it, TimeUnit.MILLISECONDS) }
            surface == null -> close()
        }
    }

    /** Takes one access unit and never blocks. Throws IllegalStateException, with a class name only, once the video has stopped. */
    fun writeUnit(unit: ByteArray) {
        failure?.let { throw IllegalStateException(it) }
        if (target == null) { skipped.incrementAndGet(); return }
        if (queue.offer(unit) && workPosted.compareAndSet(false, true)) handler.post(offered)
    }

    /** Whether Muse should be asked for a keyframe. */
    fun needsKeyframe(): Boolean = target != null && failure == null && queue.needsKeyframe

    /** Ends the video for good, from any thread; as [attach] it waits a bounded time until the surface is free. */
    fun close() {
        synchronized(lock) {
            if (!closed) {
                closed = true
                target = null
                handler.post { work(); thread.quitSafely() }
            }
        }
        await { thread.join(it); !thread.isAlive }
    }

    private fun await(done: (Long) -> Boolean) {
        try {
            if (!done(SURFACE_WAIT_MS)) Log.w(TAG, "the decoder is still busy after $SURFACE_WAIT_MS ms")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private val offered = Runnable {
        workPosted.set(false) // Before looking at the queue, so that a unit offered from here on posts again.
        work()
    }

    /** The one step of the decoder's thread: follow [target], then hand over as many units as there is room for. */
    private fun work() {
        val to = target
        if (to !== showing) {
            if (decoder != null) { releaseDecoder(); queue.needsKeyframe = true }
            showing = to
        }
        while (true) {
            val unit = queue.peek() ?: break
            val taken = try {
                when (decoderFor(unit)?.offer(unit)) {
                    VideoDecoder.Offer.TAKEN -> { gap = false; true }
                    VideoDecoder.Offer.FULL -> return
                    VideoDecoder.Offer.TOO_LARGE -> { gap = true; queue.needsKeyframe = true; false }
                    null -> false
                }
            } catch (e: DecoderFailed) {
                failed(e)
                false
            }
            queue.poll()
            if (!taken) skipped.incrementAndGet()
        }
        // A keyframe for the next surface may have been among the units dropped here.
        if (to == null) queue.needsKeyframe = true
    }

    /** The decoder this unit can go to, started if need be; null when the unit has to be dropped. */
    private fun decoderFor(unit: ByteArray): VideoDecoder? {
        val to = showing
        if (to == null || failure != null) return null
        val running = decoder
        if (!H264.isKeyframe(unit)) return if (gap) null else running
        val sets = H264.parameterSets(unit)
        if (running != null && (sets == null || sets.sps.contentEquals(sps))) return running
        if (sets == null) { queue.needsKeyframe = true; return null }
        releaseDecoder()
        return opener.open(sets, to.surface, handler, events).also {
            decoder = it
            sps = sets.sps
        }
    }

    private fun releaseDecoder() {
        val old = decoder ?: return
        decoder = null
        old.release()
        Log.i(TAG, "decoder released: rendered=$renderedFrames dropped=$droppedUnits")
    }

    private fun failed(error: DecoderFailed) {
        releaseDecoder()
        queue.needsKeyframe = true
        if (showing !== target) return // The surface went away under the decoder; that is no fault of the video.
        val now = clock()
        val recent = lastRetry?.let { now - it < RETRY_MS } ?: false
        val again = error.retry && !recent
        Log.w(TAG, "video decoder failed: ${error.reason}, ${if (again) "starting a new one" else "video stopped"}")
        if (again) { lastRetry = now; return }
        failure = error.reason
        changed()
    }

    private fun changed() {
        main.post { if (!closed) onChange?.invoke() }
    }

    private val events = object : VideoDecoder.Events {
        override fun onRoom() = work()
        override fun onFrame() { renderedFrames++ }
        override fun onSize(width: Int, height: Int) {
            val size = width to height
            if (size == videoSize) return
            videoSize = size
            changed()
        }
        override fun onError(error: DecoderFailed) { failed(error); work() }
    }

    private companion object {
        const val TAG = "CallVideo"
        /** SurfaceHolder.Callback.surfaceDestroyed runs on the main thread, so no longer than this. */
        const val SURFACE_WAIT_MS = 500L
        /** A second failure this soon after the first means that a new decoder does not help. */
        const val RETRY_MS = 10_000L
    }
}
