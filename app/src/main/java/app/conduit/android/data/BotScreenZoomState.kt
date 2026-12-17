package app.conduit.android.data

/**
 * Pinch-zoom and pan viewport math for Bot Screen (iOS `BotScreenZoomView`).
 * Keeps the desktop covering the container with no black edge gap, and scales
 * the WebView frame rather than its bitmap so noVNC renders sharp and tap
 * coordinates stay accurate.
 */
class BotScreenZoomState {
    var scale: Float = 1f
        private set
    var offsetX: Float = 0f
        private set
    var offsetY: Float = 0f
        private set
    var width: Float = 0f
        private set
    var height: Float = 0f
        private set

    val isZoomed: Boolean get() = scale > ZOOMED_THRESHOLD

    fun zoomTo(newScale: Float, focusX: Float, focusY: Float) {
        val next = newScale.coerceIn(1f, MAX_SCALE)
        val pointX = (focusX - offsetX) / scale
        val pointY = (focusY - offsetY) / scale
        set(next, focusX - pointX * next, focusY - pointY * next)
    }

    fun panBy(dx: Float, dy: Float) = set(scale, offsetX + dx, offsetY + dy)

    fun doubleTap(focusX: Float, focusY: Float) = if (isZoomed) reset() else zoomTo(DOUBLE_TAP_SCALE, focusX, focusY)

    fun reset() = set(1f, 0f, 0f)

    fun onSizeChanged(newWidth: Float, newHeight: Float) {
        val oldW = width
        val oldH = height
        width = newWidth.coerceAtLeast(0f)
        height = newHeight.coerceAtLeast(0f)
        val keepProportion = oldW > 0f && oldH > 0f && isZoomed
        set(scale, if (keepProportion) offsetX * width / oldW else offsetX, if (keepProportion) offsetY * height / oldH else offsetY)
    }

    private fun set(nextScale: Float, proposedX: Float, proposedY: Float) {
        scale = nextScale.coerceIn(1f, MAX_SCALE)
        offsetX = proposedX.coerceIn((width - width * scale).coerceAtMost(0f), 0f)
        offsetY = proposedY.coerceIn((height - height * scale).coerceAtMost(0f), 0f)
    }

    companion object {
        const val MAX_SCALE = 4f
        const val DOUBLE_TAP_SCALE = 2.5f
        const val ZOOMED_THRESHOLD = 1.01f
    }
}
