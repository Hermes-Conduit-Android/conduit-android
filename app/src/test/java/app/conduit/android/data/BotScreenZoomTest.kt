package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BotScreenZoomTest {
    @Test
    fun `scale clamps to 1x through 4x and isZoomed uses 1_01 threshold`() {
        val state = BotScreenZoomState().apply { onSizeChanged(400f, 250f) }
        assertFalse(state.isZoomed)

        state.zoomTo(0.5f, 200f, 125f)
        assertEquals(1f, state.scale, 0.001f)
        assertFalse(state.isZoomed)

        state.zoomTo(1.005f, 200f, 125f)
        assertFalse(state.isZoomed)

        state.zoomTo(1.02f, 200f, 125f)
        assertTrue(state.isZoomed)

        state.zoomTo(10f, 200f, 125f)
        assertEquals(BotScreenZoomState.MAX_SCALE, state.scale, 0.001f)
    }

    @Test
    fun `zoomTo keeps desktop point under focus fixed and clamps to edges`() {
        val state = BotScreenZoomState().apply { onSizeChanged(400f, 200f) }
        // Focus at (100, 50) at 1x -> desktop point (100, 50).
        // At 2x, offset should be (100 - 200, 50 - 100) = (-100, -50).
        state.zoomTo(2f, 100f, 50f)
        assertEquals(2f, state.scale, 0.001f)
        assertEquals(-100f, state.offsetX, 0.001f)
        assertEquals(-50f, state.offsetY, 0.001f)

        // Panning past top-left or bottom-right clamps so no black border shows.
        state.panBy(500f, 500f)
        assertEquals(0f, state.offsetX, 0.001f)
        assertEquals(0f, state.offsetY, 0.001f)

        state.panBy(-999f, -999f)
        assertEquals(-400f, state.offsetX, 0.001f)
        assertEquals(-200f, state.offsetY, 0.001f)
    }

    @Test
    fun `doubleTap toggles between fit and 2_5x and reset restores 1x`() {
        val state = BotScreenZoomState().apply { onSizeChanged(400f, 200f) }
        state.doubleTap(200f, 100f)
        assertEquals(BotScreenZoomState.DOUBLE_TAP_SCALE, state.scale, 0.001f)
        assertTrue(state.isZoomed)
        assertEquals(-300f, state.offsetX, 0.001f)
        assertEquals(-150f, state.offsetY, 0.001f)

        state.doubleTap(200f, 100f)
        assertEquals(1f, state.scale, 0.001f)
        assertEquals(0f, state.offsetX, 0.001f)
        assertEquals(0f, state.offsetY, 0.001f)
        assertFalse(state.isZoomed)

        state.zoomTo(3f, 200f, 100f)
        state.reset()
        assertEquals(1f, state.scale, 0.001f)
        assertEquals(0f, state.offsetX, 0.001f)
        assertEquals(0f, state.offsetY, 0.001f)
    }

    @Test
    fun `onSizeChanged preserves zoomed viewport proportionally`() {
        val state = BotScreenZoomState().apply { onSizeChanged(400f, 200f) }
        state.zoomTo(2f, 200f, 100f)
        assertEquals(-200f, state.offsetX, 0.001f)
        assertEquals(-100f, state.offsetY, 0.001f)

        // Rotate or resize container to 800x400: offset scales 2x to keep the same desktop center.
        state.onSizeChanged(800f, 400f)
        assertEquals(2f, state.scale, 0.001f)
        assertEquals(-400f, state.offsetX, 0.001f)
        assertEquals(-200f, state.offsetY, 0.001f)
    }
}
