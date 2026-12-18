package ai.muse.gadgeteverywhere

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UnitQueueTest {
    private fun bytes(hex: String) = hex.filter { it != ' ' }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun key(n: Int = 0) = bytes("00000001 67 42 00000001 68 ce 00000001 65") + n.toByte()
    private fun delta(n: Int = 0) = bytes("00000001 41") + n.toByte()

    @Test fun startsNeedingAKeyframeAndDropsDeltasUntilOne() {
        val q = UnitQueue()
        assertTrue(q.needsKeyframe)
        repeat(3) { assertFalse(q.offer(delta(it))) }
        assertTrue(q.needsKeyframe)
        assertEquals(3, q.dropped)
        assertNull(q.poll())

        val first = key()
        val second = delta()
        assertTrue(q.offer(first))
        assertFalse(q.needsKeyframe)
        assertTrue(q.offer(second))
        assertSame(first, q.peek())
        assertSame(first, q.poll())
        assertSame(second, q.poll())
        assertNull(q.peek())
        assertNull(q.poll())
        assertEquals(3, q.dropped)
    }

    @Test fun fullQueueDropsAndWaitsForTheNextKeyframe() {
        val q = UnitQueue(maxPending = 3)
        val kept = listOf(key(1), delta(2), delta(3))
        kept.forEach { assertTrue(q.offer(it)) }
        assertFalse(q.offer(delta(4)))
        assertTrue(q.needsKeyframe)
        assertEquals(1, q.dropped)

        // What is queued still decodes; what follows the gap does not, even when there is room again.
        assertSame(kept[0], q.poll())
        assertFalse(q.offer(delta(5)))
        assertTrue(q.needsKeyframe)
        assertEquals(2, q.dropped)

        val next = key(6)
        assertTrue(q.offer(next))
        assertFalse(q.needsKeyframe)
        assertEquals(listOf(kept[1], kept[2], next), generateSequence { q.poll() }.toList())
        assertEquals(2, q.dropped)
    }

    @Test fun aKeyframeThatFindsTheQueueFullIsAskedForAgain() {
        val q = UnitQueue(maxPending = 1)
        assertTrue(q.offer(key(1)))
        assertFalse(q.offer(delta(2)))
        assertFalse(q.offer(key(3)))
        assertTrue(q.needsKeyframe)
        assertEquals(2, q.dropped)
        q.poll()
        assertFalse(q.offer(delta(4)))
        assertTrue(q.offer(key(5)))
        assertFalse(q.needsKeyframe)
    }

    /** One thread writes and one reads, as in a call: nothing may be lost, doubled, reordered or counted wrong. */
    @Test fun unitsCrossThreadsInOrder() {
        val q = UnitQueue(maxPending = 4)
        val total = 20_000
        val unit = { n: Int -> key() + byteArrayOf((n shr 16).toByte(), (n shr 8).toByte(), n.toByte()) }
        val got = mutableListOf<Int>()
        var done = false
        val lock = Any()
        val reader = Thread {
            while (true) {
                val finished = synchronized(lock) { done }
                val u = q.poll()
                if (u == null) { if (finished) break else { Thread.yield(); continue } }
                val n = u.size
                got += (u[n - 3].toInt() and 255 shl 16) or (u[n - 2].toInt() and 255 shl 8) or (u[n - 1].toInt() and 255)
            }
        }
        reader.start()
        val taken = (0 until total).filter { q.offer(unit(it)) }
        synchronized(lock) { done = true }
        reader.join(10_000)
        assertFalse("the reader ended", reader.isAlive)
        assertEquals(taken, got)
        assertEquals(total - taken.size, q.dropped)
    }

    /** The answers are those of upstream's voice_video.is_keyframe for the same bytes. */
    @Test fun isKeyframeMatchesUpstreamRule() {
        val answers = mapOf(
            "" to false,
            "00000001" to false,
            "000000" to false,
            "00000001 65" to true,
            "00000001 65 88" to true,
            "00000001 41" to false,
            "00000001 67 42 00000001 68 ce 00000001 65 b8" to true,
            // Only a 4-byte start code begins a NAL unit; behind a 3-byte one it is not seen.
            "000001 65" to false,
            "000001 65 00000001 41" to false,
            "000001 41 00000001 65" to true,
            "00000001 41 00 000365" to false,
            // Upstream also looks at what comes before the first start code.
            "65" to true,
            "65 88" to true,
            "41" to false,
            "00 00000001 65" to true,
            "00000001 00000001 65" to true,
            // The type is the low five bits.
            "00000001 25" to true,
            "00000001 45" to true,
            "00000001 05" to true,
            "00000001 85" to true,
            "00000001 06 05 65" to false,
            "00000001 41 000000" to false,
        )
        for ((unit, expected) in answers) assertEquals("\"$unit\"", expected, H264.isKeyframe(bytes(unit)))
    }

    @Test fun parameterSetsAreSplitOutWithTheirStartCodes() {
        val sets = H264.parameterSets(bytes("00000001 09 f0 00000001 67 42 00 1f 00000001 68 ce 3c 80 00000001 65 88 84"))
        assertNotNull(sets)
        assertArrayEquals(bytes("00000001 67 42 00 1f"), sets!!.sps)
        assertArrayEquals(bytes("00000001 68 ce 3c 80"), sets.pps)
    }

    @Test fun severalParameterSetsOfAKindStayTogether() {
        val sets = H264.parameterSets(bytes("00000001 67 01 00000001 68 02 00000001 68 03 00000001 65 88"))!!
        assertArrayEquals(bytes("00000001 67 01"), sets.sps)
        assertArrayEquals(bytes("00000001 68 02 00000001 68 03"), sets.pps)
    }

    @Test fun aUnitWithoutBothParameterSetsHasNone() {
        assertNull(H264.parameterSets(bytes("00000001 65 88")))
        assertNull(H264.parameterSets(bytes("00000001 67 42 00000001 65 88")))
        assertNull(H264.parameterSets(bytes("00000001 68 ce 00000001 65 88")))
        assertNull(H264.parameterSets(ByteArray(0)))
    }
}
