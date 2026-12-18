package ai.muse.gadgeteverywhere

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * H.264 clips made on the device with its own encoder, in the form Muse's video has after upstream's depacketizer: one
 * access unit a frame, 4-byte start codes, and SPS and PPS in front of every keyframe. The left half of the picture is
 * bright and the right half dark, with a grey bar moving across the lower half, so a test can tell the picture from noise.
 *
 * Where the encoder does not work, [PlainClip] writes the clip instead.
 */
object TestVideo {
    const val FPS = 25
    const val FRAME_MS = 1000L / FPS
    const val BRIGHT = 200
    const val DARK = 50

    class Clip(val width: Int, val height: Int, val units: List<ByteArray>) {
        /** Positions of the keyframes. */
        val keys = units.indices.filter { H264.isKeyframe(units[it]) }
    }

    private val made = HashMap<Triple<Int, Int, Int>, Clip>()

    /** False on the Android 7.0 emulator: its encoder crashes, with the whole codec service, at the first frame that refers to another. */
    val encoderWorks: Boolean by lazy {
        try {
            encode(640, 360, 10).size > 1
        } catch (e: Exception) {
            Log.w("TestVideo", "no working encoder (${e.javaClass.simpleName}); clips are written by hand")
            awaitCodecs()
            false
        }
    }

    /** The system starts a crashed codec service again after a few seconds. */
    private fun awaitCodecs() {
        val end = SystemClock.elapsedRealtime() + 30_000
        while (true) {
            try { return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).release() } catch (e: Exception) {
                if (SystemClock.elapsedRealtime() > end) throw e
                Thread.sleep(100)
            }
        }
    }

    /** A clip with a keyframe every second. Made once per size and length. */
    @Synchronized fun clip(width: Int = 640, height: Int = 360, seconds: Int = 3): Clip =
        made.getOrPut(Triple(width, height, seconds)) { Clip(width, height, if (encoderWorks) encode(width, height, seconds * FPS) else PlainClip(width, height).units(seconds * FPS)) }

    private fun encode(width: Int, height: Int, frames: Int): List<ByteArray> {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            val units = mutableListOf<ByteArray>()
            var sets = ByteArray(0)
            val info = MediaCodec.BufferInfo()
            var sent = 0
            val deadline = System.nanoTime() + 60_000_000_000L
            while (true) {
                check(System.nanoTime() < deadline) { "the encoder did not finish" }
                if (sent <= frames) {
                    val index = encoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val time = sent * FRAME_MS * 1000
                        if (sent == frames) {
                            encoder.queueInputBuffer(index, 0, 0, time, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        } else {
                            draw(encoder.getInputImage(index)!!, width, height, sent)
                            encoder.queueInputBuffer(index, 0, width * height * 3 / 2, time, 0)
                        }
                        sent++
                    }
                }
                val index = encoder.dequeueOutputBuffer(info, 10_000)
                if (index < 0) continue
                val unit = ByteArray(info.size)
                encoder.getOutputBuffer(index)!!.apply { position(info.offset) }.get(unit)
                encoder.releaseOutputBuffer(index, false)
                when {
                    info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> sets = withLongStartCodes(unit)
                    unit.isNotEmpty() -> {
                        val nals = withLongStartCodes(unit)
                        units += if (H264.isKeyframe(nals) && H264.parameterSets(nals) == null) sets + nals else nals
                    }
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return units
            }
        } finally {
            encoder.release()
        }
    }

    /** The encoder may use 3-byte start codes; upstream's depacketizer never does. */
    private fun withLongStartCodes(unit: ByteArray): ByteArray {
        val starts = (0..unit.size - 3).filter { unit[it].toInt() == 0 && unit[it + 1].toInt() == 0 && unit[it + 2].toInt() == 1 }
        val out = ByteArrayOutputStream()
        for ((n, at) in starts.withIndex()) {
            var end = starts.getOrElse(n + 1) { unit.size }
            while (end > at + 3 && unit[end - 1].toInt() == 0) end--
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(unit, at + 3, end - at - 3)
        }
        return out.toByteArray()
    }

    private fun draw(image: Image, width: Int, height: Int, frame: Int) {
        val bar = frame * 8 % width
        for ((n, plane) in image.planes.withIndex()) {
            val shift = if (n == 0) 0 else 1
            val row = ByteArray(width shr shift) { x ->
                (if (n > 0) 128 else if (x < width / 2) BRIGHT else DARK).toByte()
            }
            val lower = row.copyOf()
            if (n == 0) for (x in bar until minOf(bar + 16, width)) lower[x] = 128.toByte()
            for (y in 0 until (height shr shift)) {
                fill(plane.buffer, y * plane.rowStride, plane.pixelStride, if (y < (height shr shift) / 2) row else lower)
            }
        }
    }

    private fun fill(buffer: ByteBuffer, at: Int, step: Int, row: ByteArray) {
        if (step == 1) { buffer.position(at); buffer.put(row) } else for (x in row.indices) buffer.put(at + x * step, row[x])
    }
}

/**
 * The same picture as H.264 written by hand, with the two simplest things the standard (ITU-T H.264, 7.3) has: keyframes
 * hold raw samples (I_PCM macroblocks), and every frame between them repeats the one before (skipped macroblocks).
 * Keyframes are large, 384 bytes a macroblock.
 */
private class PlainClip(private val width: Int, private val height: Int) {
    private val columns = (width + 15) / 16
    private val rows = (height + 15) / 16

    fun units(frames: Int): List<ByteArray> = List(frames) { n ->
        val since = n % TestVideo.FPS
        if (since == 0) nal(0x67, sps()) + nal(0x68, pps()) + nal(0x65, keyframe(n)) else nal(0x41, repeated(since))
    }

    private class Bits {
        val out = ByteArrayOutputStream()
        private var current = 0
        private var count = 0
        fun bit(value: Int) { current = current shl 1 or value; if (++count == 8) { out.write(current); current = 0; count = 0 } }
        fun bits(value: Int, size: Int) { for (i in size - 1 downTo 0) bit(value shr i and 1) }
        /** Exp-Golomb, ue(v). A signed zero, se(v), is the same single bit. */
        fun ue(value: Int) { val size = 32 - Integer.numberOfLeadingZeros(value + 1); bits(0, size - 1); bits(value + 1, size) }
        fun align() { while (count != 0) bit(0) }
        fun end(): ByteArray { bit(1); align(); return out.toByteArray() }
    }

    private fun sps() = Bits().run {
        bits(66, 8); bits(0xC0, 8); bits(31, 8) // Constrained baseline, level 3.1
        ue(0)
        ue(0) // frame_num has 4 bits
        ue(2) // frames are shown in the order they are decoded
        ue(1); bit(0) // one reference frame
        ue(columns - 1); ue(rows - 1)
        bit(1); bit(1)
        bit(1); ue(0); ue((columns * 16 - width) / 2); ue(0); ue((rows * 16 - height) / 2) // cropping, in steps of two
        bit(1) // VUI, only to say that no frame has to wait for another
        bits(0, 8)
        bit(1); bit(1); ue(0); ue(0); ue(16); ue(16); ue(0); ue(1)
        end()
    }

    private fun pps() = Bits().run {
        ue(0); ue(0); bit(0); bit(0); ue(0); ue(0); ue(0); bit(0); bits(0, 2); ue(0); ue(0); ue(0)
        bit(1); bit(0); bit(0) // slices say themselves that they want no deblocking
        end()
    }

    private fun keyframe(frame: Int) = Bits().run {
        ue(0); ue(7); ue(0); bits(0, 4)
        ue(frame / TestVideo.FPS % 2) // two keyframes in a row need different numbers
        bit(0); bit(0); ue(0); ue(1)
        val bar = frame * 8 % width / 16
        for (row in 0 until rows) for (column in 0 until columns) {
            ue(25); align() // I_PCM
            val luma = if (row >= rows / 2 && column == bar) 128 else if (column < columns / 2) TestVideo.BRIGHT else TestVideo.DARK
            repeat(256) { out.write(luma) }
            repeat(128) { out.write(128) }
        }
        end()
    }

    private fun repeated(number: Int) = Bits().run {
        ue(0); ue(5); ue(0); bits(number % 16, 4)
        bit(0); bit(0); bit(0); ue(0); ue(1)
        ue(columns * rows) // all skipped
        end()
    }

    /** Start code, header, and the payload with a 3 put in wherever it would look like a start code. */
    private fun nal(header: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 1, header.toByte()))
        var zeros = 0
        for (b in payload) {
            if (zeros == 2 && b in 0..3) { out.write(3); zeros = 0 }
            out.write(b.toInt())
            zeros = if (b.toInt() == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }
}
