package ai.muse.gadgeteverywhere

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavTest {
    private fun pcm(vararg v: Int): ByteArray {
        val b = ByteBuffer.allocate(v.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        v.forEach { b.putShort(it.toShort()) }
        return b.array()
    }

    @Test fun roundTrip() {
        val samples = intArrayOf(0, 1, -1, 32767, -32768, 1234)
        val wav = Wav.encode(pcm(*samples), 24000)
        assertEquals(44 + samples.size * 2, wav.size)
        val h = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(wav.size - 8, h.getInt(4))
        assertEquals(samples.size * 2, h.getInt(40))
        val (rate, out) = Wav.read(wav)
        assertEquals(24000, rate)
        assertArrayEquals(samples.map { it.toShort() }.toShortArray(), out)
    }

    @Test fun stereoIsAveraged() {
        val h = Wav.encode(pcm(100, 300, -100, -300), 16000)
        // Rewrite the header as stereo.
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(22, 2); b.putInt(28, 16000 * 4); b.putShort(32, 4)
        val (rate, out) = Wav.read(h)
        assertEquals(16000, rate)
        assertArrayEquals(shortArrayOf(200, -200), out)
    }

    @Test fun skipsUnknownChunks() {
        val base = Wav.encode(pcm(5, 6), 24000)
        val list = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        list.put("LIST".toByteArray()).putInt(4).put("abcd".toByteArray())
        val wav = base.copyOfRange(0, 36) + list.array() + base.copyOfRange(36, base.size)
        assertArrayEquals(shortArrayOf(5, 6), Wav.read(wav).second)
    }
}
