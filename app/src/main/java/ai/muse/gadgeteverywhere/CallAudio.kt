package ai.muse.gadgeteverywhere

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** Where captured audio comes from. [read] blocks until it has filled [into]; a negative result is a failure. */
interface CaptureSource {
    /** Rate of the samples [read] delivers. 24000 is native; 48000 is decimated; others are interpolated. */
    val sampleRate: Int
    fun start(): Boolean
    fun read(into: ShortArray): Int
    fun stop()
}

/**
 * The microphone. Prefers VOICE_COMMUNICATION and falls back to MIC; prefers [rate] and falls back
 * to 48 kHz (decimated here, so [read] always delivers [rate]). The AudioRecord is created in
 * [start], so building one on a device with no microphone is harmless.
 */
class MicCapture(
    private val context: Context,
    private val rate: Int = 24000,
    private val source: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
) : CaptureSource {
    override val sampleRate: Int get() = rate

    private var record: AudioRecord? = null
    private var nativeRate = rate
    private var decimator: Downsampler48to24? = null
    private var native = ShortArray(0)

    @Suppress("MissingPermission")
    override fun start(): Boolean {
        if (record != null) return true
        val sources = listOf(source, MediaRecorder.AudioSource.MIC).distinct()
        val rates = if (rate == 24000) listOf(24000, 48000) else listOf(rate)
        for (src in sources) for (r in rates) {
            val min = AudioRecord.getMinBufferSize(r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            val buffer = maxOf(min, r / 5 * 2)
            val ar = try {
                AudioRecord(src, r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buffer)
            } catch (e: Exception) { // SecurityException without the permission, IllegalArgumentException
                Log.w(TAG, "AudioRecord source=$src rate=$r refused: ${e.javaClass.simpleName}")
                continue
            }
            if (ar.state != AudioRecord.STATE_INITIALIZED) { ar.release(); continue }
            try {
                ar.startRecording()
            } catch (e: IllegalStateException) { ar.release(); continue }
            if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) { ar.release(); continue }
            record = ar
            nativeRate = r
            decimator = if (r == 48000 && rate == 24000) Downsampler48to24() else null
            Log.i(TAG, "microphone open: source=$src rate=$r")
            return true
        }
        return false
    }

    override fun read(into: ShortArray): Int {
        val ar = record ?: return -1
        val d = decimator
        if (d == null) return ar.read(into, 0, into.size)
        val want = into.size * 2
        if (native.size != want) native = ShortArray(want)
        val n = ar.read(native, 0, want)
        if (n <= 0) return n
        val out = d.process(if (n == want) native else native.copyOf(n))
        out.copyInto(into, 0, 0, minOf(out.size, into.size))
        return minOf(out.size, into.size)
    }

    override fun stop() {
        val ar = record ?: return
        record = null
        try { ar.stop() } catch (_: IllegalStateException) {}
        ar.release()
    }

    private companion object { const val TAG = "MicCapture" }
}

/**
 * Bounded 24 kHz capture and playback for a live call; the counterpart of upstream's LiveAudio.
 * Capture keeps the newest 8 frames (320 ms). Playback queues at most 8 frames (15360 bytes) for the
 * playback thread, on top of the few frames the speaker buffer holds. One thread each; every method is safe to call from any thread and none
 * of them throw after [close].
 */
class CallAudio(
    private val context: Context,
    private val capture: CaptureSource = MicCapture(context),
    private val playbackRate: Int = 24000,
) {
    /**
     * Why the call audio stopped: capture_failed (the microphone could not start or died),
     * playback_failed (the speaker could not start or died), focus_lost (another app took audio
     * focus for good) or closed. The first reason wins.
     */
    @Volatile var stopReason: String? = null
        private set

    /** Frames evicted from the full capture queue since the last [clearCapture]. */
    @Volatile var captureDropped: Int = 0
        private set

    /** Total bytes handed to the speaker. */
    @Volatile var playbackBytes: Long = 0
        private set

    private enum class State { NEW, RUNNING, STOPPED }

    private val lock = Object()
    private var state = State.NEW
    private var closed = false

    // Capture side (guarded by lock).
    private val captured = ArrayDeque<ByteArray>()
    @Volatile private var lastLevel = 0f

    // Playback side (guarded by lock).
    private val queue = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var trackWritten = 0L
    private var headBase = 0
    private var epoch = 0
    private var track: AudioTrack? = null

    @Volatile private var audioManager: AudioManager? = null
    @Volatile private var focusRequest: AudioFocusRequest? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var playbackThread: Thread? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS) stop("focus_lost")
    }

    fun start(): Boolean {
        synchronized(lock) {
            if (state != State.NEW || closed) return false
            state = State.RUNNING
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager = am
        // Best effort: Android 15 refuses focus to an app that is not in the foreground, and a call
        // that cannot get focus is still better than no call. Without it, focus_lost never fires.
        if (!requestFocus(am)) Log.i(TAG, "audio focus not granted; continuing without it")
        // close() or a focus loss can run on another thread at any point in here. After every
        // acquisition, check that the call is still wanted and undo the acquisition if not.
        if (!running()) return abort(null)
        val t = try { buildTrack() } catch (e: Exception) {
            Log.w(TAG, "AudioTrack failed: ${e.javaClass.simpleName}")
            return abort("playback_failed")
        }
        val keep = synchronized(lock) {
            if (state == State.RUNNING) {
                track = t
                headBase = t.playbackHeadPosition
            }
            state == State.RUNNING
        }
        if (!keep) {
            try { t.release() } catch (_: Exception) {}
            return abort(null)
        }
        try { t.play() } catch (e: IllegalStateException) { return abort("playback_failed") }
        val captureOk = try { capture.start() } catch (e: Exception) { false }
        if (!captureOk) return abort("capture_failed")
        if (!running()) return abort(null)
        captureThread = Thread({ captureLoop() }, "call-capture").also { it.start() }
        playbackThread = Thread({ playbackLoop() }, "call-playback").also { it.start() }
        return true
    }

    private fun running(): Boolean = synchronized(lock) { state == State.RUNNING && !closed }

    /** start() did not complete: stop with [reason] (if still running) and release whatever it took. */
    private fun abort(reason: String?): Boolean {
        if (reason != null) stop(reason)
        try { capture.stop() } catch (_: Exception) {}
        abandonFocus()
        if (playbackThread == null) releaseTrack()
        return false
    }

    /** Next 40 ms frame (960 samples, 1920 bytes of PCM16LE at 24 kHz), or null. Never blocks. */
    fun readFrame(): ByteArray? = synchronized(lock) { if (closed) null else captured.removeFirstOrNull() }

    /**
     * Captured bytes waiting for [readFrame]; 0 after close. The call reads this as upstream's `backlog_bytes`, so it
     * paces against the wall clock and catches up instead of falling behind the microphone by every send's cost.
     */
    fun queuedCaptureBytes(): Int = synchronized(lock) { if (closed) 0 else captured.size * FRAME_BYTES }

    /** Drop everything captured so far, and reset [captureDropped]. */
    fun clearCapture() {
        synchronized(lock) {
            captured.clear()
            captureDropped = 0
        }
    }

    /**
     * Queue 1 to 1920 bytes (even) for playback. Returns the bytes still waiting to be heard (queued
     * plus written to the speaker but not yet played), or -1 when the queue would exceed 8 frames or the
     * call is no longer active.
     */
    fun write(pcm: ByteArray): Int {
        synchronized(lock) {
            if (closed || state != State.RUNNING) return -1
            if (pcm.isEmpty() || pcm.size > FRAME_BYTES || pcm.size % 2 != 0) {
                throw IllegalArgumentException("playback needs 1 to 960 PCM16 samples")
            }
            val pending = pendingLocked()
            if (queuedBytes + pcm.size > MAX_QUEUE) return -1
            queue.addLast(pcm.copyOf())
            queuedBytes += pcm.size
            lock.notifyAll()
            return pending + pcm.size
        }
    }

    /** Discard what has not been heard yet; returns how many bytes that was. */
    fun flush(): Int {
        val t: AudioTrack?
        val discarded: Int
        synchronized(lock) {
            if (closed) return 0
            discarded = pendingLocked()
            queue.clear()
            queuedBytes = 0
            trackWritten = 0
            epoch++
            t = track
        }
        if (t != null && state == State.RUNNING) {
            try {
                t.pause(); t.flush(); t.play()
                synchronized(lock) { headBase = t.playbackHeadPosition }
            } catch (_: IllegalStateException) {}
        }
        return discarded
    }

    fun isActive(): Boolean = synchronized(lock) { !closed && state == State.RUNNING }

    /** Bytes queued or written to the speaker but not yet played; 0 after close. Read-only. */
    fun pendingPlayback(): Int = synchronized(lock) { if (closed) 0 else pendingLocked() }

    /** RMS of the most recent captured frame, 0 to 1. */
    fun level(): Float = if (closed) 0f else lastLevel

    /** Stops everything and releases the microphone and speaker. Safe to call more than once. */
    fun close() {
        stop("closed")
        val me = Thread.currentThread()
        for (t in listOf(captureThread, playbackThread)) {
            if (t != null && t !== me) t.join(1500)
        }
        synchronized(lock) {
            closed = true
            captured.clear()
            queue.clear()
            queuedBytes = 0
        }
        lastLevel = 0f
        releaseTrack()
    }

    private fun stop(reason: String) {
        val t: AudioTrack?
        synchronized(lock) {
            if (state == State.STOPPED) {
                if (reason == "closed") closed = true
                return
            }
            state = State.STOPPED
            if (stopReason == null) stopReason = reason
            if (reason == "closed") closed = true
            queue.clear()
            queuedBytes = 0
            epoch++
            t = track
            lock.notifyAll()
        }
        Log.i(TAG, "stopped: ${stopReason}")
        try { capture.stop() } catch (_: Exception) {}
        if (t != null) try { t.pause(); t.flush() } catch (_: IllegalStateException) {}
        abandonFocus()
        if (playbackThread == null) releaseTrack()
    }

    private fun pendingLocked(): Int {
        val t = track ?: return queuedBytes
        val played = try {
            ((t.playbackHeadPosition - headBase).toLong() and 0xFFFFFFFFL) * 2
        } catch (_: IllegalStateException) { 0L }
        val onTrack = (trackWritten - played).coerceAtLeast(0)
        return queuedBytes + onTrack.toInt()
    }

    private fun releaseTrack() {
        val t = synchronized(lock) { track.also { track = null } } ?: return
        try { t.release() } catch (_: Exception) {}
    }

    private fun buildTrack(): AudioTrack {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(playbackRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val min = AudioTrack.getMinBufferSize(playbackRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack(attrs, format, maxOf(min, TRACK_BUFFER), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
        if (t.state != AudioTrack.STATE_INITIALIZED) { t.release(); throw IllegalStateException("AudioTrack not initialized") }
        return t
    }

    @Suppress("DEPRECATION")
    private fun requestFocus(am: AudioManager): Boolean {
        val result = if (Build.VERSION.SDK_INT >= 26) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusRequest = req
            am.requestAudioFocus(req)
        } else {
            am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        }
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @Suppress("DEPRECATION")
    private fun abandonFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
        } else {
            am.abandonAudioFocus(focusListener)
        }
    }

    private fun captureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rate = capture.sampleRate
        val buf = ShortArray(FRAME_SAMPLES * rate / 24000)
        val decimator = if (rate == 48000) Downsampler48to24() else null
        val frame = ShortArray(FRAME_SAMPLES)
        var filled = 0
        while (isActive()) {
            val n = try { capture.read(buf) } catch (e: Exception) { -1 }
            if (n < 0) {
                if (isActive()) stop("capture_failed")
                break
            }
            if (n == 0) { Thread.sleep(2); continue }
            val chunk = buf.copyOf(n)
            val samples = when {
                rate == 24000 -> chunk
                decimator != null -> decimator.process(chunk)
                else -> Resample.linear(chunk, rate, 24000)
            }
            var at = 0
            while (at < samples.size) {
                val take = minOf(samples.size - at, FRAME_SAMPLES - filled)
                samples.copyInto(frame, filled, at, at + take)
                filled += take
                at += take
                if (filled == FRAME_SAMPLES) {
                    deliver(frame)
                    filled = 0
                }
            }
        }
    }

    private fun deliver(frame: ShortArray) {
        var sum = 0.0
        val bytes = ByteBuffer.allocate(FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (s in frame) { sum += s.toDouble() * s; bytes.putShort(s) }
        lastLevel = (sqrt(sum / frame.size) / 32768.0).toFloat().coerceIn(0f, 1f)
        synchronized(lock) {
            if (closed || state != State.RUNNING) return
            if (captured.size >= MAX_CAPTURE_FRAMES) {
                captured.removeFirst()
                captureDropped++
            }
            captured.addLast(bytes.array())
        }
    }

    private fun playbackLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            while (true) {
                var frame: ByteArray
                var myEpoch: Int
                val t: AudioTrack
                synchronized(lock) {
                    while (queue.isEmpty() && state == State.RUNNING) lock.wait(100)
                    if (state != State.RUNNING) return
                    frame = queue.removeFirst()
                    myEpoch = epoch
                    t = track ?: return
                }
                var off = 0
                while (off < frame.size) {
                    val len = minOf(SLICE_BYTES, frame.size - off)
                    val n = try { t.write(frame, off, len) } catch (_: IllegalStateException) { -1 }
                    if (n < 0) {
                        if (isActive()) { Log.w(TAG, "AudioTrack write failed: $n"); stop("playback_failed") }
                        return
                    }
                    off += n
                    synchronized(lock) {
                        if (myEpoch != epoch) return@synchronized
                        queuedBytes -= n
                        trackWritten += n
                        playbackBytes += n
                    }
                    val stale = synchronized(lock) { myEpoch != epoch }
                    if (stale || !isActive()) break
                }
            }
        } finally {
            releaseTrack()
        }
    }

    private companion object {
        const val TAG = "CallAudio"
        const val FRAME_SAMPLES = 960
        const val FRAME_BYTES = FRAME_SAMPLES * 2
        const val MAX_CAPTURE_FRAMES = 8
        const val MAX_QUEUE = 8 * FRAME_BYTES
        const val TRACK_BUFFER = 4 * FRAME_BYTES
        const val SLICE_BYTES = 480
    }
}
