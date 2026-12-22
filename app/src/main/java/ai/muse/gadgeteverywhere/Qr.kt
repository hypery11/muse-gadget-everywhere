package ai.muse.gadgeteverywhere

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** QR codes for device reports, to be read off a screen by a phone. */
object Qr {
    private const val QUIET_ZONE = 4

    /**
     * One cell per module, with the quiet zone. The lowest error correction keeps a long report's modules as large
     * as they can be; a screen has no dirt or damage to correct for.
     */
    fun matrix(text: String): BitMatrix = QRCodeWriter().encode(
        text,
        BarcodeFormat.QR_CODE,
        0,
        0,
        mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.MARGIN to QUIET_ZONE,
        ),
    )

    /** Black on white, every module the same whole number of pixels, at most [sizePx] on each side. */
    fun bitmap(text: String, sizePx: Int): Bitmap {
        val matrix = matrix(text)
        val scale = sizePx / matrix.width
        require(scale > 0) { "$sizePx px cannot hold ${matrix.width} modules" }
        val side = matrix.width * scale
        val pixels = IntArray(side * side) { if (matrix[it % side / scale, it / side / scale]) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(pixels, side, side, Bitmap.Config.RGB_565)
    }
}
