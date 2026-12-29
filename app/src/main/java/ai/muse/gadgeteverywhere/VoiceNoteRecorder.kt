package ai.muse.gadgeteverywhere

import android.content.Context
import android.media.MediaRecorder
import java.io.File
import java.io.FileOutputStream
import kotlin.math.sqrt

/**
 * Records a voice note: 16 kHz mono PCM16 from the microphone (VOICE_RECOGNITION, MIC if that
 * fails) into a file in the cache dir while it runs. [stop] returns the WAV and deletes the file;
 * [cancel] only deletes it. Nothing here logs audio. Stops by itself at [MAX_MS] and calls [onLimit].
 */
class VoiceNoteRecorder(
    private val context: Context,
    // SCO without waiting: recording starts on the tap, and the route switches over as it connects.
    private val capture: CaptureSource = MicCapture(context, RATE, MediaRecorder.AudioSource.VOICE_RECOGNITION, bluetoothSco = true, scoWaitMs = 0),
) {
    /** Called on the recording thread when the length limit is reached; the recording is still to be stopped. */
    @Volatile var onLimit: (() -> Unit)? = null

    /** Called on the recording thread when the capture ended by itself (the microphone died or the file failed). */
    @Volatile var onEnded: (() -> Unit)? = null

    private val lock = Any()
    private var file: File? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var bytes = 0
    @Volatile private var lastLevel = 0f

    /** The temp file of the recording in progress, or null; for tests. */
    val tempFile: File? get() = synchronized(lock) { file }

    val elapsedMs: Long get() = bytes / BYTES_PER_MS.toLong()
    val recording: Boolean get() = running

    fun level(): Float = if (running) lastLevel else 0f

    fun start(): Boolean = synchronized(lock) {
        if (thread != null) return false
        if (active.get() == 0) sweep(context)   // raw audio left by a process that died mid-recording
        var target: File? = null
        val out = try {
            val made = File.createTempFile("voice-note", ".pcm", context.cacheDir)
            target = made
            FileOutputStream(made)
        } catch (_: Exception) { target?.delete(); return false }
        if (!capture.start()) { out.close(); target.delete(); return false }
        file = target; bytes = 0; lastLevel = 0f; running = true; active.incrementAndGet()
        thread = Thread({ pump(out) }, "voice-note").also { it.start() }
        true
    }

    private fun pump(out: FileOutputStream) {
        val frame = ShortArray(RATE / 10)
        val buf = ByteArray(frame.size * 2)
        var failed = false
        try {
            while (running) {
                val n = capture.read(frame)
                if (n < 0) { failed = true; break }
                val room = (MAX_BYTES - bytes) / 2
                val take = minOf(n, room)
                var sum = 0.0
                for (i in 0 until take) {
                    val v = frame[i].toInt()
                    buf[2 * i] = v.toByte(); buf[2 * i + 1] = (v shr 8).toByte()
                    sum += v.toDouble() * v
                }
                if (take > 0) {
                    out.write(buf, 0, take * 2)
                    bytes += take * 2
                    lastLevel = (sqrt(sum / take) / 32768.0).toFloat().coerceIn(0f, 1f)
                }
                if (bytes >= MAX_BYTES) { onLimit?.invoke(); break }
            }
        } catch (_: Exception) {
            failed = true
        } finally {
            try { out.close() } catch (_: Exception) {}
            if (failed) {
                // Nothing more will come: release the microphone now rather than when the user next acts.
                running = false
                capture.stop()
                onEnded?.invoke()
            }
        }
    }

    /** Ends the recording; the WAV, or null when nothing was recorded. The temp file is gone either way. */
    fun stop(): ByteArray? {
        val target = end() ?: return null
        return try {
            val pcm = target.readBytes()
            if (pcm.isEmpty()) null else Wav.encode(pcm, RATE)
        } catch (_: Exception) { null } finally { target.delete() }
    }

    fun cancel() { end()?.delete() }

    private fun end(): File? {
        val t: Thread?
        val target: File?
        synchronized(lock) {
            t = thread; target = file
            if (t != null) active.decrementAndGet()
            thread = null; file = null; running = false
        }
        if (t != null && t !== Thread.currentThread()) t.join(2000)
        capture.stop()
        return target
    }

    companion object {
        private val active = java.util.concurrent.atomic.AtomicInteger()

        /** Deletes every voice-note temp file in the cache dir; run at app start and before a recording. */
        fun sweep(context: Context) {
            context.cacheDir.listFiles { f -> f.name.startsWith("voice-note") && (f.name.endsWith(".pcm") || f.name.endsWith(".wav")) }
                ?.forEach { it.delete() }
        }

        const val RATE = 16000
        const val MAX_MS = 60_000L
        private const val BYTES_PER_MS = RATE * 2 / 1000
        private const val MAX_BYTES = (MAX_MS * BYTES_PER_MS).toInt()
    }
}
