package app.conduit.android.launch

import java.nio.ByteBuffer

/**
 * Strips `Image.Plane.rowStride` padding from a captured RGBA buffer so
 * `Bitmap.copyPixelsFromBuffer` receives tightly packed `width * pixelStride` rows.
 */
object ScreenCaptureStride {
    fun stripRowPadding(source: ByteBuffer, width: Int, height: Int, pixelStride: Int, rowStride: Int): ByteArray {
        require(width > 0 && height > 0) { "Invalid dimensions: ${width}x$height" }
        require(pixelStride > 0) { "Invalid pixelStride: $pixelStride" }
        val rowBytes = Math.multiplyExact(width, pixelStride)
        require(rowStride >= rowBytes) { "rowStride ($rowStride) < rowBytes ($rowBytes)" }
        val totalBytes = Math.multiplyExact(rowBytes, height)
        val requiredBytes = Math.addExact(Math.multiplyExact(height - 1, rowStride), rowBytes)
        val buffer = source.duplicate()
        require(buffer.remaining() >= requiredBytes) {
            "Buffer too small: remaining=${buffer.remaining()} < required=$requiredBytes"
        }
        val packed = ByteArray(totalBytes)
        if (rowStride == rowBytes) {
            buffer.get(packed)
        } else {
            val start = buffer.position()
            for (row in 0 until height) {
                buffer.position(start + row * rowStride)
                buffer.get(packed, row * rowBytes, rowBytes)
            }
        }
        return packed
    }
}
