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
 *
 * [shared] is for listening all day: VOICE_COMMUNICATION is privacy-sensitive by default, and while such a capture is
 * open Android 10+ gives every other ordinary app silence. Android 11+ can open it without that (the echo cancelling
 * stays, for the call that reuses the capture); below, VOICE_RECOGNITION is used instead.
 */
class MicCapture(
    private val context: Context,
    private val rate: Int = 24000,
    private val source: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
    private val shared: Boolean = false,
    /**
     * Route through a connected Bluetooth headset's microphone (SCO) while open, when there is
     * one. For a call and a voice note; never for all-day listening, which would hold the SCO
     * link open and drain the headset. [scoWaitMs] bounds the wait for the route to connect.
     */
    private val bluetoothSco: Boolean = false,
    private val scoWaitMs: Long = 700,
) : CaptureSource {
    override val sampleRate: Int get() = rate

    private var record: AudioRecord? = null
    /** Tests only: the open AudioRecord, to read how it was opened. */
    internal val recordForTest: AudioRecord? get() = record
    private var nativeRate = rate
    private var decimator: Downsampler48to24? = null
    private var resampler: LinearResampler? = null
    private var native = ShortArray(0)
    /** This capture holds the SCO route and must give it back in [stop]. */
    private var scoHeld = false

    @Suppress("MissingPermission")
    override fun start(): Boolean {
        if (record != null) return true
        if (bluetoothSco && !scoHeld) scoHeld = ScoRoute.acquire(context, scoWaitMs)
        val first = if (shared && Build.VERSION.SDK_INT < 30) MediaRecorder.AudioSource.VOICE_RECOGNITION else source
        // The communication source is the one that follows the SCO route; recognition may not.
        val sources = if (scoHeld) listOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, first, MediaRecorder.AudioSource.MIC).distinct()
            else listOf(first, MediaRecorder.AudioSource.MIC).distinct()
        // A SCO microphone is 16 kHz (mSBC) or 8 kHz (CVSD) at the link; ask for those first and
        // resample here, rather than trusting every device to resample SCO up to 24 kHz cleanly.
        val rates = when {
            scoHeld -> listOf(16000, 8000, 24000, 48000).distinct()
            rate == 24000 -> listOf(24000, 48000)
            else -> listOf(rate)
        }
        for (src in sources) for (r in rates) {
            val min = AudioRecord.getMinBufferSize(r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            val buffer = maxOf(min, r / 5 * 2)
            val ar = try {
                open(src, r, buffer)
            } catch (e: Exception) { // SecurityException without the permission, IllegalArgumentException
                Log.w(TAG, "AudioRecord source=$src rate=$r refused: ${e.javaClass.simpleName}")
                continue
            }
            if (ar.state != AudioRecord.STATE_INITIALIZED) { ar.release(); continue }
            if (scoHeld) ScoRoute.preferredInput()?.let { ar.setPreferredDevice(it) }
            try {
                ar.startRecording()
            } catch (e: IllegalStateException) { ar.release(); continue }
            if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) { ar.release(); continue }
            record = ar
            nativeRate = r
            decimator = if (r == 48000 && rate == 24000) Downsampler48to24() else null
            resampler = if (decimator == null && r != rate) LinearResampler(r, rate) else null
            Log.i(TAG, "microphone open: source=$src rate=$r sco=$scoHeld")
            return true
        }
        if (scoHeld) { scoHeld = false; ScoRoute.release(context) }
        return false
    }

    @Suppress("MissingPermission")
    private fun open(src: Int, r: Int, buffer: Int): AudioRecord =
        if (!shared || Build.VERSION.SDK_INT < 30) AudioRecord(src, r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buffer)
        else AudioRecord.Builder().setAudioSource(src)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(r).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
            .setBufferSizeInBytes(buffer).setPrivacySensitive(false).build()

    override fun read(into: ShortArray): Int {
        val ar = record ?: return -1
        val d = decimator
        val rs = resampler
        if (d == null && rs == null) return ar.read(into, 0, into.size)
        val want = if (d != null) into.size * 2 else (into.size.toLong() * nativeRate / rate).toInt().coerceAtLeast(1)
        if (native.size != want) native = ShortArray(want)
        val n = ar.read(native, 0, want)
        if (n <= 0) return n
        val chunk = if (n == want) native else native.copyOf(n)
        val out = if (d != null) d.process(chunk) else rs!!.process(chunk)
        out.copyInto(into, 0, 0, minOf(out.size, into.size))
        return minOf(out.size, into.size)
    }

    override fun stop() {
        val ar = record
        record = null
        if (ar != null) {
            try { ar.stop() } catch (_: IllegalStateException) {}
            ar.release()
        }
        if (scoHeld) { scoHeld = false; ScoRoute.release(context) }
    }

    private companion object { const val TAG = "MicCapture" }
}

/**
 * Bounded 24 kHz capture and playback for a live call; the counterpart of upstream's LiveAudio.
 * Capture keeps the newest 8 frames (320 ms). Playback queues at most [playbackCapacity] bytes for the
 * playback thread (at least 8 frames / 15360 bytes, or the speaker buffer plus 2 frames); bytes already
 * in the speaker buffer do not count against that limit, so a speaker stuck mid-call cannot by itself
 * make [write] refuse the next frame. One thread each; every method is safe to call from any thread and none
 * of them throw after [close].
 *
 * The speaker starts once its buffer is full, which keeps an answer from stuttering while its sound still arrives. A sound
 * too short for that would never start, so when no more follows the playback thread makes the speaker play what it has.
 *
 * A manual call uses [start]: microphone, speaker and audio focus for its whole life. Hey Muse uses [startListening]: the
 * microphone only, so nothing that plays is disturbed. Each call it starts then borrows the same open microphone:
 * [beginCall] takes the focus and opens the speaker, [endCall] gives both back. There, losing the focus or the speaker
 * ends only that call's phase ([write] returns -1 and [isActive] stays true); losing the microphone ends everything.
 */
class CallAudio(
    private val context: Context,
    private val capture: CaptureSource = MicCapture(context, bluetoothSco = true),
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
    /** Set by [startListening]: the speaker comes and goes with the calls. */
    private var listening = false
    /** The call phase the speaker is open for, or 0. Each phase has its own number, so what is left of an old one cannot touch a newer one. */
    private var phase = 0
    private var phases = 0

    // Capture side (guarded by lock).
    private val captured = ArrayDeque<ByteArray>()
    @Volatile private var lastLevel = 0f

    // Playback side (guarded by lock).
    private val queue = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var trackWritten = 0L
    /** The silence in [trackWritten], as positions (from, until) in it. It only made a short sound start, so nobody waits for it. */
    private val silence = ArrayDeque<Pair<Long, Long>>()
    private var headBase = 0
    private var epoch = 0
    private var track: AudioTrack? = null
    /** Tests only: the open speaker, to read how far it has really played. */
    internal val trackForTest: AudioTrack? get() = synchronized(lock) { track }

    /** Gives back the audio focus the current phase holds (guarded by lock); taken out before it is called, so it runs once. */
    private var releaseFocus: (() -> Unit)? = null
    /** This call holds the Bluetooth SCO route (guarded by [scoLock]); the capture holds its own. */
    private val scoLock = Object()
    private var scoHeld = false

    private fun holdSco() = synchronized(scoLock) { if (!scoHeld) scoHeld = ScoRoute.acquire(context) }
    private fun releaseSco() = synchronized(scoLock) { if (scoHeld) { scoHeld = false; ScoRoute.release(context) } }
    @Volatile private var captureThread: Thread? = null
    @Volatile private var playbackThread: Thread? = null

    /** A manual call: focus, speaker and microphone. */
    fun start(): Boolean {
        val mine = synchronized(lock) {
            if (state != State.NEW || closed) return false
            state = State.RUNNING
            phase = ++phases
            phase
        }
        holdSco()   // before the speaker and microphone open, so both land on the headset
        val t = openSpeaker(mine) ?: return abort(null)
        if (!openCapture()) return false
        startPlayback(t, mine)
        return true
    }

    /** Hey Muse: the microphone only. No audio focus and no speaker until [beginCall]. */
    fun startListening(): Boolean {
        synchronized(lock) {
            if (state != State.NEW || closed) return false
            state = State.RUNNING
            listening = true
        }
        return openCapture()
    }

    /** A call starts on the microphone that is already open: takes audio focus and opens the speaker. False when it can't, or after a manual [start]. */
    fun beginCall(): Boolean {
        val mine = synchronized(lock) {
            if (!listening || closed || state != State.RUNNING || phase != 0) return false
            phase = ++phases
            phase
        }
        holdSco()   // the borrowed microphone reroutes to the headset with the communication device
        val t = openSpeaker(mine)
        if (t == null) { closeSpeaker(mine); return false }
        startPlayback(t, mine)
        return true
    }

    /** The call is over: gives back the speaker and the focus. Safe at any time, also when [beginCall] failed or never ran. */
    fun endCall() {
        val mine = synchronized(lock) { if (listening) phase else 0 }
        if (mine != 0) closeSpeaker(mine)
    }

    /**
     * Takes audio focus and opens the speaker for phase [mine]; null, with nothing kept, when it can't. [close] or a focus
     * loss can run on another thread at any point in here: after every acquisition, check that the phase is still wanted
     * and undo the acquisition if not.
     */
    private fun openSpeaker(mine: Int): AudioTrack? {
        // Best effort: Android 15 refuses focus to an app that is not in the foreground, and a call
        // that cannot get focus is still better than no call. Without it, focus_lost never fires.
        if (!requestFocus(mine)) Log.i(TAG, "audio focus not granted; continuing without it")
        if (!speaking(mine)) return null
        val t = try { buildTrack() } catch (e: Exception) {
            Log.w(TAG, "AudioTrack failed: ${e.javaClass.simpleName}")
            speakerLost(mine, "playback_failed")
            return null
        }
        val keep = synchronized(lock) {
            if (speaking(mine)) {
                track = t
                headBase = t.playbackHeadPosition
            }
            speaking(mine)
        }
        if (keep) {
            try { t.play(); return t } catch (e: IllegalStateException) { speakerLost(mine, "playback_failed") }
        }
        releaseTrack(t)
        return null
    }

    private fun openCapture(): Boolean {
        val ok = try { capture.start() } catch (e: Exception) { false }
        if (!ok) return abort("capture_failed")
        if (!running()) return abort(null)
        captureThread = Thread({ captureLoop() }, "call-capture").also { it.start() }
        return true
    }

    private fun startPlayback(t: AudioTrack, mine: Int) {
        playbackThread = Thread({ playbackLoop(t, mine) }, "call-playback").also { it.start() }
    }

    /** The focus or the speaker is gone: that ends a manual call, but only the call phase of Hey Muse. */
    private fun speakerLost(mine: Int, reason: String) {
        if (!synchronized(lock) { listening }) { stop(reason); return }
        Log.i(TAG, "call phase over: $reason")
        closeSpeaker(mine)
    }

    /** Ends phase [mine] if it is still the current one. Its playback thread, once started, releases the track. */
    private fun closeSpeaker(mine: Int) {
        val t: AudioTrack?
        val release: (() -> Unit)?
        synchronized(lock) {
            if (phase != mine) return
            phase = 0
            queue.clear()
            queuedBytes = 0
            trackWritten = 0
            silence.clear()
            epoch++
            t = track; track = null
            release = releaseFocus; releaseFocus = null
            lock.notifyAll()
        }
        if (t != null) try { t.pause(); t.flush() } catch (_: IllegalStateException) {}
        release?.invoke()
        releaseSco()
    }

    private fun running(): Boolean = synchronized(lock) { state == State.RUNNING && !closed }

    /** Phase [mine] is the one the speaker is open for. */
    private fun speaking(mine: Int): Boolean = synchronized(lock) { state == State.RUNNING && !closed && phase == mine }

    /** A start did not complete: stop with [reason] (if still running) and release whatever it took. */
    private fun abort(reason: String?): Boolean {
        if (reason != null) stop(reason)
        try { capture.stop() } catch (_: Exception) {}
        // abort(null) skips stop(), which is where SCO was released; do it here too.
        releaseSco()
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
     * plus written to the speaker but not yet played), or -1 when the queue alone would exceed
     * [playbackCapacity] (at least 8 frames, or the speaker buffer plus 2 frames), the call is no longer
     * active or, for Hey Muse, no call is going on. Bytes already in the speaker buffer do not count
     * towards the limit: a speaker stuck mid-call has not then used up the room the next write needs.
     */
    fun write(pcm: ByteArray): Int {
        synchronized(lock) {
            if (closed || state != State.RUNNING || phase == 0) return -1
            if (pcm.isEmpty() || pcm.size > FRAME_BYTES || pcm.size % 2 != 0) {
                throw IllegalArgumentException("playback needs 1 to 960 PCM16 samples")
            }
            val pending = pendingLocked()
            if (queuedBytes + pcm.size > maxQueueLocked()) return -1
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
            silence.clear()
            epoch++
            t = track
        }
        if (t != null && state == State.RUNNING) {
            try {
                t.pause(); t.flush(); t.play()
                synchronized(lock) { if (track === t) headBase = t.playbackHeadPosition }
            } catch (_: IllegalStateException) {}
        }
        return discarded
    }

    fun isActive(): Boolean = synchronized(lock) { !closed && state == State.RUNNING }

    /** True while a call phase holds the speaker open; false after [endCall], speaker loss, or [close]. */
    fun isSpeaking(): Boolean = synchronized(lock) { !closed && state == State.RUNNING && phase != 0 }

    /** Playback bytes upstream's VoiceCall may keep in flight (speaker buffer plus queue). */
    fun playbackCapacity(): Int = synchronized(lock) { maxQueueLocked() }

    private fun maxQueueLocked(): Int {
        val trackBytes = (track?.bufferSizeInFrames ?: 0) * 2
        return maxOf(MAX_QUEUE, trackBytes + 2 * FRAME_BYTES)
    }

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
        releaseSco()
        if (playbackThread == null) releaseTrack()
    }

    private fun pendingLocked(): Int {
        val t = track ?: return queuedBytes
        val played = try {
            ((t.playbackHeadPosition - headBase).toLong() and 0xFFFFFFFFL) * 2
        } catch (_: IllegalStateException) { 0L }
        while (silence.isNotEmpty() && silence.first().second <= played) silence.removeFirst()
        val silent = silence.sumOf { (from, until) -> until - maxOf(from, played) }
        val onTrack = (trackWritten - played - silent).coerceAtLeast(0)
        return queuedBytes + onTrack.toInt()
    }

    private fun releaseTrack() { synchronized(lock) { track }?.let { releaseTrack(it) } }

    private fun releaseTrack(t: AudioTrack) {
        synchronized(lock) { if (track === t) track = null }
        try { t.release() } catch (_: Exception) {}
    }

    /** On a Bluetooth headset the answer must travel the SCO link, not A2DP media; without one, media as before. */
    private fun playbackUsage(): Int =
        if (ScoRoute.active) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA

    private fun buildTrack(): AudioTrack {
        val attrs = AudioAttributes.Builder()
            .setUsage(playbackUsage())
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

    /** Tests only: runs while the system is being asked for the audio focus, as if that took its time. */
    @Volatile internal var beforeFocus: () -> Unit = {}

    /**
     * Asks for the focus and keeps it for phase [mine]. The phase can end while the system still answers: what it then
     * grants belongs to nobody, so this very request is given back here.
     */
    @Suppress("DEPRECATION")
    private fun requestFocus(mine: Int): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS && speaking(mine)) speakerLost(mine, "focus_lost")
        }
        val result: Int
        val giveBack: () -> Unit
        if (Build.VERSION.SDK_INT >= 26) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(playbackUsage())
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            giveBack = { am.abandonAudioFocusRequest(req) }
            beforeFocus()
            result = am.requestAudioFocus(req)
        } else {
            giveBack = { am.abandonAudioFocus(focusListener) }
            beforeFocus()
            result = am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        }
        if (!synchronized(lock) { speaking(mine).also { if (it) releaseFocus = giveBack } }) giveBack()
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() { synchronized(lock) { releaseFocus.also { releaseFocus = null } }?.invoke() }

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

    private fun playbackLoop(t: AudioTrack, mine: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        /** Where the speaker stood when its start threshold was lowered; null while it is the usual one. */
        var loweredAt: Int? = null
        var loweredIn = 0
        try {
            val usualThreshold = if (Build.VERSION.SDK_INT >= 31) t.startThresholdInFrames else 1
            while (true) {
                val frame: ByteArray?
                val myEpoch: Int
                val head: Int
                val stuck: Boolean
                synchronized(lock) {
                    val before = t.playbackHeadPosition
                    if (queue.isEmpty() && speaking(mine)) lock.wait(NO_MORE_MS)
                    if (!speaking(mine)) return
                    frame = queue.removeFirstOrNull()
                    myEpoch = epoch
                    head = t.playbackHeadPosition
                    stuck = frame == null && head == before && pendingLocked() > 0
                }
                if (Build.VERSION.SDK_INT >= 31 && loweredAt != null && (head != loweredAt || myEpoch != loweredIn)) {
                    t.setStartThresholdInFrames(usualThreshold)   // it plays, or was flushed: the next answer waits for a full buffer again
                    loweredAt = null
                }
                if (frame != null) {
                    if (!put(t, mine, myEpoch, frame)) return
                } else if (stuck) {
                    if (Build.VERSION.SDK_INT >= 31 && loweredAt == null) {
                        t.setStartThresholdInFrames(1)
                        loweredAt = head
                        loweredIn = myEpoch
                    } else if (!put(t, mine, myEpoch, ByteArray(t.bufferSizeInFrames * 2), silent = true)) return   // Android 11 and older, or when that was not enough
                }
            }
        } catch (_: IllegalStateException) {
            if (speaking(mine)) speakerLost(mine, "playback_failed")   // otherwise a close that did not wait any longer has released the track
        } finally {
            releaseTrack(t)
        }
    }

    /** Hands [bytes] to the speaker, waiting for room; [silent] ones only fill the room there is. False when the speaker is gone. */
    private fun put(t: AudioTrack, mine: Int, myEpoch: Int, bytes: ByteArray, silent: Boolean = false): Boolean {
        var off = 0
        while (off < bytes.size) {
            val len = minOf(SLICE_BYTES, bytes.size - off)
            val n = try {
                t.write(bytes, off, len, if (silent) AudioTrack.WRITE_NON_BLOCKING else AudioTrack.WRITE_BLOCKING)
            } catch (_: IllegalStateException) { -1 }
            if (n < 0) {
                if (speaking(mine)) { Log.w(TAG, "AudioTrack write failed: $n"); speakerLost(mine, "playback_failed") }
                return false
            }
            if (silent && n == 0) return true
            off += n
            synchronized(lock) {
                if (myEpoch != epoch) return true
                trackWritten += n
                if (silent) silence.addLast(trackWritten - n to trackWritten)
                else { queuedBytes -= n; playbackBytes += n }
            }
            if (!speaking(mine)) return true
        }
        return true
    }

    private companion object {
        const val TAG = "CallAudio"
        const val FRAME_SAMPLES = 960
        const val FRAME_BYTES = FRAME_SAMPLES * 2
        const val MAX_CAPTURE_FRAMES = 8
        const val MAX_QUEUE = 8 * FRAME_BYTES
        const val TRACK_BUFFER = 4 * FRAME_BYTES
        const val SLICE_BYTES = 480
        /** No new sound for this long, and a speaker that has not started will not start by itself. */
        const val NO_MORE_MS = 200L
    }
}
