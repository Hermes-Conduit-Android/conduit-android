package app.conduit.android.launch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class ScreenCaptureStrideTest {

    @Test
    fun copiesTightlyPackedBufferWithoutPadding() {
        val (buffer, expected) = buildPadded(width = 3, height = 2, rowStride = 12)
        assertArrayEquals(expected, ScreenCaptureStride.stripRowPadding(buffer, 3, 2, 4, 12))
        assertEquals(0, buffer.position())
    }

    @Test
    fun stripsRowStridePaddingFromEachRow() {
        val (buffer, expected) = buildPadded(width = 3, height = 3, rowStride = 20)
        assertArrayEquals(expected, ScreenCaptureStride.stripRowPadding(buffer, 3, 3, 4, 20))
        assertEquals(0, buffer.position())
    }

    @Test
    fun acceptsBufferOmittingFinalRowTrailingPadding() {
        val (buffer, expected) = buildPadded(width = 2, height = 2, rowStride = 16, trimFinalPad = true)
        assertArrayEquals(expected, ScreenCaptureStride.stripRowPadding(buffer, 2, 2, 4, 16))
    }

    @Test
    fun respectsNonZeroBufferPosition() {
        val (buffer, expected) = buildPadded(width = 2, height = 2, rowStride = 12, offset = 4)
        assertArrayEquals(expected, ScreenCaptureStride.stripRowPadding(buffer, 2, 2, 4, 12))
        assertEquals(4, buffer.position())
    }

    @Test
    fun handlesSingleRowWithTrailingPadding() {
        val (buffer, expected) = buildPadded(width = 3, height = 1, rowStride = 20)
        assertArrayEquals(expected, ScreenCaptureStride.stripRowPadding(buffer, 3, 1, 4, 20))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsZeroDimensions() {
        ScreenCaptureStride.stripRowPadding(ByteBuffer.allocate(16), width = 0, height = 2, pixelStride = 4, rowStride = 8)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonPositivePixelStride() {
        ScreenCaptureStride.stripRowPadding(ByteBuffer.allocate(16), width = 2, height = 2, pixelStride = 0, rowStride = 8)
    }

    @Test(expected = ArithmeticException::class)
    fun rejectsOverflowingDimensions() {
        ScreenCaptureStride.stripRowPadding(ByteBuffer.allocate(16), width = Int.MAX_VALUE, height = 2, pixelStride = 4, rowStride = Int.MAX_VALUE)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRowStrideSmallerThanRowBytes() {
        ScreenCaptureStride.stripRowPadding(ByteBuffer.allocate(64), width = 4, height = 2, pixelStride = 4, rowStride = 12)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUndersizedBuffer() {
        ScreenCaptureStride.stripRowPadding(ByteBuffer.allocate(10), width = 4, height = 2, pixelStride = 4, rowStride = 16)
    }

    private fun buildPadded(
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int = 4,
        offset: Int = 0,
        trimFinalPad: Boolean = false,
    ): Pair<ByteBuffer, ByteArray> {
        val rowBytes = width * pixelStride
        val srcSize = offset + if (trimFinalPad) (height - 1) * rowStride + rowBytes else height * rowStride
        val source = ByteArray(srcSize) { 0x7F.toByte() }
        val expected = ByteArray(rowBytes * height)
        for (row in 0 until height) {
            for (col in 0 until rowBytes) {
                val value = ((row * 31) + col + 1).toByte()
                source[offset + row * rowStride + col] = value
                expected[row * rowBytes + col] = value
            }
        }
        return ByteBuffer.wrap(source).apply { position(offset) } to expected
    }
}
