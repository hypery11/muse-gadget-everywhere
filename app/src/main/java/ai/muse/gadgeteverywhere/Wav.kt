package ai.muse.gadgeteverywhere

import java.nio.ByteBuffer
import java.nio.ByteOrder

object Wav {
    /** PCM16LE mono with a plain 44-byte header. */
    fun encode(pcm: ByteArray, rate: Int): ByteArray {
        val b = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        b.putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(pcm.size).put(pcm)
        return b.array()
    }

    /** Sample rate and mono samples of a PCM16 WAV; stereo is averaged. */
    fun read(bytes: ByteArray): Pair<Int, ShortArray> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= 12 && tag(bytes, 0) == "RIFF" && tag(bytes, 8) == "WAVE") { "not a WAV file" }
        var pos = 12
        var rate = 0
        var channels = 0
        var bits = 0
        while (pos + 8 <= bytes.size) {
            val id = tag(bytes, pos)
            val size = b.getInt(pos + 4)
            val body = pos + 8
            if (id == "fmt ") {
                require(b.getShort(body).toInt() == 1) { "WAV must be uncompressed PCM" }
                channels = b.getShort(body + 2).toInt()
                rate = b.getInt(body + 4)
                bits = b.getShort(body + 14).toInt()
            } else if (id == "data") {
                require(channels in 1..2 && bits == 16 && rate > 0) { "WAV must be 16-bit mono or stereo" }
                val len = if (size < 0 || body + size > bytes.size) bytes.size - body else size
                val frames = len / (2 * channels)
                val out = ShortArray(frames) { i ->
                    val at = body + i * 2 * channels
                    if (channels == 1) b.getShort(at)
                    else ((b.getShort(at) + b.getShort(at + 2)) / 2).toShort()
                }
                return rate to out
            }
            pos = body + size + (size and 1)
        }
        throw IllegalArgumentException("WAV has no data chunk")
    }

    private fun tag(bytes: ByteArray, at: Int) = String(bytes, at, 4, Charsets.US_ASCII)
}
