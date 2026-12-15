package ai.muse.gadgeteverywhere

import android.os.SystemClock
import java.io.File

/**
 * A [CaptureSource] that plays a WAV file as if it were a microphone: samples come out paced in
 * real time, and silence follows once the file ends. [rate] is the rate delivered to the reader.
 */
class WavCapture(private val file: File, private val rate: Int = 24000) : CaptureSource {
    override val sampleRate: Int get() = rate

    private var samples = ShortArray(0)
    private var position = 0
    private var startedAt = 0L
    private var delivered = 0L
    @Volatile private var running = false

    override fun start(): Boolean {
        val (wavRate, mono) = Wav.read(file.readBytes())
        samples = Resample.linear(mono, wavRate, rate)
        position = 0
        delivered = 0
        startedAt = SystemClock.elapsedRealtime()
        running = true
        return true
    }

    override fun read(into: ShortArray): Int {
        if (!running) return -1
        val dueAt = startedAt + (delivered + into.size) * 1000L / rate
        while (running) {
            val wait = dueAt - SystemClock.elapsedRealtime()
            if (wait <= 0) break
            Thread.sleep(minOf(wait, 5L))
        }
        if (!running) return -1
        val n = minOf(into.size, maxOf(0, samples.size - position))
        samples.copyInto(into, 0, position, position + n)
        into.fill(0, n, into.size)
        position += n
        delivered += into.size
        return into.size
    }

    override fun stop() {
        running = false
    }
}
