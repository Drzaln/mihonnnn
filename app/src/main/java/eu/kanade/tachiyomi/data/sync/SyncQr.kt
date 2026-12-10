package eu.kanade.tachiyomi.data.sync

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * The QR carries a prefixed value so an unrelated code is not mistaken for a sync key.
 */
internal object SyncQr {

    private const val PREFIX = "mihon-sync:"

    fun encode(key: String): String = PREFIX + key

    fun decode(contents: String): String? {
        val value = contents.trim()
        if (value.startsWith(PREFIX)) {
            return value.removePrefix(PREFIX).takeIf { it.length >= SyncManager.MIN_SYNC_KEY_LENGTH }
        }
        return null
    }

    fun bitmap(value: String, size: Int = 512): Bitmap? {
        return try {
            val matrix = QRCodeWriter().encode(
                value,
                BarcodeFormat.QR_CODE,
                size,
                size,
                mapOf(
                    EncodeHintType.MARGIN to 1,
                    EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                ),
            )
            val pixels = IntArray(size * size)
            for (y in 0 until size) {
                for (x in 0 until size) {
                    pixels[y * size + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, size, 0, 0, size, size)
            }
        } catch (_: Exception) {
            null
        }
    }
}
