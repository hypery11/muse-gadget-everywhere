package ai.muse.gadgeteverywhere

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Streaming 2:1 FIR decimator, the same filter as upstream's Pcm48To24: 64 Hann-windowed sinc taps
 * with the cutoff at 0.45 of the input Nyquist-of-24k, so it rolls off below the output's 12 kHz
 * Nyquist. History is kept across calls, so chunk boundaries do not matter. Not thread safe.
 */
class Downsampler48to24 {
    private val taps = lowpassTaps(TAPS, 0.45)
    private val history = ShortArray(TAPS - 1)
    private var phase = 1

    fun process(input: ShortArray): ShortArray {
        val samples = ShortArray(history.size + input.size)
        history.copyInto(samples)
        input.copyInto(samples, history.size)
        val count = samples.size - (TAPS - 1)
        val out = ArrayList<Short>(input.size / 2 + 1)
        var i = phase
        while (i < count) {
            var acc = 0.0
            for (k in 0 until TAPS) acc += taps[k] * samples[i + k]
            out.add(acc.roundToInt().coerceIn(-32768, 32767).toShort())
            i += 2
        }
        phase = Math.floorMod(phase - count, 2)
        samples.copyInto(history, 0, samples.size - history.size, samples.size)
        return out.toShortArray()
    }

    private companion object {
        const val TAPS = 64

        // Reversed so the oldest-first window lines up with taps[0] on its newest sample's mirror.
        fun lowpassTaps(count: Int, cutoff: Double): DoubleArray {
            val mid = (count - 1) / 2.0
            val t = DoubleArray(count) { k ->
                val o = k - mid
                val sinc = if (o == 0.0) 1.0 else sin(PI * cutoff * o) / (PI * cutoff * o)
                sinc * (0.5 - 0.5 * cos(2 * PI * k / (count - 1)))
            }
            val total = t.sum()
            return DoubleArray(count) { t[count - 1 - it] / total }
        }
    }
}

object Resample {
    /** One-shot 48 kHz to 24 kHz. Use [Downsampler48to24] for a stream. */
    fun down48to24(input: ShortArray): ShortArray = Downsampler48to24().process(input)

    /** Stateless linear interpolation between any two rates (test helpers, odd WAV rates). */
    fun linear(input: ShortArray, fromRate: Int, toRate: Int): ShortArray {
        if (input.isEmpty() || fromRate == toRate) return input.copyOf()
        val n = (input.size.toLong() * toRate / fromRate).toInt()
        return ShortArray(n) { i ->
            val pos = i.toDouble() * fromRate / toRate
            val a = pos.toInt().coerceAtMost(input.size - 1)
            val b = (a + 1).coerceAtMost(input.size - 1)
            val f = pos - a
            (input[a] * (1 - f) + input[b] * f).roundToInt().toShort()
        }
    }
}
