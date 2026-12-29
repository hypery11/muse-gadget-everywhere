package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class ResampleTest {
    private fun tone(freq: Int, rate: Int, seconds: Double, amplitude: Int = 10000) =
        ShortArray((rate * seconds).toInt()) { (amplitude * sin(2 * PI * freq * it / rate)).toInt().toShort() }

    private fun rms(s: ShortArray, skip: Int): Double {
        val body = s.drop(skip)
        return sqrt(body.sumOf { it.toDouble() * it } / body.size)
    }

    @Test fun downKeepsA1kHzTone() {
        val out = Resample.down48to24(tone(1000, 48000, 1.0))
        assertEquals(24000, out.size)
        val body = out.drop(100)
        val crossings = body.zipWithNext().count { (a, b) -> a < 0 && b >= 0 }
        val freq = crossings / (body.size / 24000.0)
        assertTrue("freq $freq", abs(freq - 1000) / 1000 <= 0.02)
        val peak = body.maxOf { abs(it.toInt()) }
        assertTrue("peak $peak", abs(peak - 10000) / 10000.0 <= 0.10)
    }

    @Test fun downAttenuates15kHz() {
        val out = Resample.down48to24(tone(15000, 48000, 1.0))
        val inRms = rms(tone(15000, 48000, 1.0), 0)
        val db = 20 * log10(rms(out, 100) / inRms)
        assertTrue("attenuation $db dB", db <= -20)
    }

    @Test fun downKeepsStateAcrossCalls() {
        val input = tone(1000, 48000, 0.5)
        val whole = Resample.down48to24(input)
        val ds = Downsampler48to24()
        val parts = ds.process(input.copyOfRange(0, 1001)) + ds.process(input.copyOfRange(1001, input.size))
        assertEquals(whole.size, parts.size)
        assertTrue(whole.contentEquals(parts))
    }

    @Test fun streamingUpsamplesScoRatesAndKeepsPhaseAcrossChunks() {
        // 16 kHz (mSBC) and 8 kHz (CVSD) SCO capture to the call's 24 kHz, fed in uneven chunks.
        for (from in listOf(16000, 8000)) {
            val input = tone(1000, from, 1.0)
            val rs = LinearResampler(from, 24000)
            var out = ShortArray(0)
            var at = 0
            while (at < input.size) {
                val n = minOf(333, input.size - at)
                out += rs.process(input.copyOfRange(at, at + n))
                at += n
            }
            assertTrue("$from -> ${out.size}", abs(out.size - 24000) <= 2)
            val body = out.drop(100)
            val crossings = body.zipWithNext().count { (a, b) -> a < 0 && b >= 0 }
            val freq = crossings / (body.size / 24000.0)
            assertTrue("$from freq $freq", abs(freq - 1000) / 1000 <= 0.02)
        }
    }

    @Test fun linearScalesLengthByTheRateRatio() {
        assertEquals(2000, Resample.linear(ShortArray(1000), 24000, 48000).size)
        assertEquals(1000, Resample.linear(ShortArray(1000), 24000, 24000).size)
        assertEquals(1088, Resample.linear(ShortArray(1000), 22050, 24000).size)
        val ramp = Resample.linear(shortArrayOf(0, 1000, 2000), 24000, 48000)
        assertEquals(0, ramp[0].toInt())
        assertEquals(500, ramp[1].toInt())
    }
}
