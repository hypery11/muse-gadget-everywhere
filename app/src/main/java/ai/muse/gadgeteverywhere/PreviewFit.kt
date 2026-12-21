package ai.muse.gadgeteverywhere

/**
 * What gives the camera's picture its own shape back. A TextureView stretches the picture over its whole area, and stands
 * it upright only for the way the device is held by nature. So it is scaled by [scaleX] and [scaleY] first and then turned
 * by [degrees], clockwise; both about the middle of the view.
 */
class PreviewFit private constructor(val scaleX: Float, val scaleY: Float, val degrees: Int) {
    companion object {
        /** [sensor] is the camera's SENSOR_ORIENTATION and [display] how far the screen is turned, both in degrees. */
        fun of(viewWidth: Int, viewHeight: Int, bufferWidth: Int, bufferHeight: Int, sensor: Int, display: Int): PreviewFit {
            if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return PreviewFit(1f, 1f, 0)
            val onItsSide = sensor % 180 != 0
            val width = (if (onItsSide) bufferHeight else bufferWidth).toFloat()
            val height = (if (onItsSide) bufferWidth else bufferHeight).toFloat()
            val turned = display % 180 != 0
            val scale = minOf(viewWidth / (if (turned) height else width), viewHeight / (if (turned) width else height))
            return PreviewFit(width * scale / viewWidth, height * scale / viewHeight, -display)
        }
    }
}
