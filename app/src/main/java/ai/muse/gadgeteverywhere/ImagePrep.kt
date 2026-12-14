package ai.muse.gadgeteverywhere

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream

/** Turns any photo the device can read into a JPEG the Muse accepts: long edge 1600 px, at most 2 MiB. */
object ImagePrep {
    const val MAX_EDGE = 1600
    const val MAX_BYTES = 2 * 1024 * 1024
    private const val FAIL = "Can't read this image"

    fun forMuse(context: Context, uri: Uri): Pair<ByteArray, String> {
        val bitmap = try { decode(context, uri) } catch (_: OutOfMemoryError) { throw IllegalArgumentException(FAIL) }
        try {
            var quality = 85
            while (true) {
                val out = ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) throw IllegalArgumentException(FAIL)
                val bytes = out.toByteArray()
                if (bytes.size <= MAX_BYTES || quality <= 55) {
                    if (bytes.size > MAX_BYTES) throw IllegalArgumentException("This image is too large")
                    return bytes to "image/jpeg"
                }
                quality -= 10
            }
        } finally { bitmap.recycle() }
    }

    private fun decode(context: Context, uri: Uri): Bitmap {
        val raw = try {
            if (Build.VERSION.SDK_INT >= 28) decodeModern(context, uri) else decodeLegacy(context, uri, 1)
        } catch (e: IllegalArgumentException) { throw e } catch (_: Exception) { throw IllegalArgumentException(FAIL) }
        return flatten(raw)
    }

    @android.annotation.SuppressLint("NewApi")
    private fun decodeModern(context: Context, uri: Uri): Bitmap {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val long = maxOf(info.size.width, info.size.height)
            if (long > MAX_EDGE) {
                val scale = MAX_EDGE.toFloat() / long
                decoder.setTargetSize(maxOf(1, (info.size.width * scale).toInt()), maxOf(1, (info.size.height * scale).toInt()))
            }
        }
    }

    /** Small heaps (API 24) may not fit a half-size photo; each retry decodes at half that. */
    private fun decodeLegacy(context: Context, uri: Uri, extraSample: Int): Bitmap =
        try { decodeLegacyOnce(context, uri, extraSample) }
        catch (e: OutOfMemoryError) { if (extraSample >= 8) throw e else decodeLegacy(context, uri, extraSample * 2) }

    private fun decodeLegacyOnce(context: Context, uri: Uri, extraSample: Int): Bitmap {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        (resolver.openInputStream(uri) ?: throw IllegalArgumentException(FAIL)).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalArgumentException(FAIL)
        var sample = extraSample
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_EDGE) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        var bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: throw IllegalArgumentException(FAIL)
        val long = maxOf(bitmap.width, bitmap.height)
        val matrix = Matrix()
        if (long > MAX_EDGE) matrix.postScale(MAX_EDGE.toFloat() / long, MAX_EDGE.toFloat() / long)
        val orientation = try {
            resolver.openInputStream(uri)?.use {
                android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)
            } ?: 1
        } catch (_: Exception) { 1 }
        when (orientation) {
            3 -> matrix.postRotate(180f)
            6 -> matrix.postRotate(90f)
            8 -> matrix.postRotate(270f)
        }
        if (!matrix.isIdentity) {
            val turned = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (turned !== bitmap) bitmap.recycle()
            bitmap = turned
        }
        return bitmap
    }

    /** JPEG has no alpha and needs a software ARGB bitmap: paint on white. */
    private fun flatten(source: Bitmap): Bitmap {
        val flat = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        Canvas(flat).apply { drawColor(0xFFFFFFFF.toInt()); drawBitmap(source, 0f, 0f, null) }
        if (flat !== source) source.recycle()
        return flat
    }
}
