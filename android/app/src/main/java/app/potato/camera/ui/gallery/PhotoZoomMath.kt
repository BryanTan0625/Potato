package app.potato.camera.ui.gallery

import kotlin.math.abs

internal data class ZoomBounds(
    val maxOffsetX: Float,
    val maxOffsetY: Float,
)

internal data class ZoomTransform(
    val scale: Float,
    val offsetX: Float,
    val offsetY: Float,
)

/**
 * Pure screen-space zoom and pan math for [PhotoViewerScreen].
 * Accounts for in-place 90-degree UI rotation so zoomed images stay clamped to exact photo edges.
 */
internal object PhotoZoomMath {
    const val MIN_SCALE = 1f
    const val MAX_SCALE = 5f
    const val MIN_PINCH_SCALE = 0.85f
    const val MAX_PINCH_SCALE = 5.5f
    const val DOUBLE_TAP_SCALE = 2.5f
    const val ZOOMED_EPSILON = 1.01f
    const val SNAP_TO_FIT_THRESHOLD = 1.05f

    fun computeBounds(
        viewportWidth: Float,
        viewportHeight: Float,
        bitmapWidth: Float,
        bitmapHeight: Float,
        uiRotationDegrees: Float,
        scale: Float,
    ): ZoomBounds {
        if (viewportWidth <= 0f || viewportHeight <= 0f || bitmapWidth <= 0f || bitmapHeight <= 0f) {
            return ZoomBounds(0f, 0f)
        }
        val effectiveScale = scale.coerceAtLeast(MIN_SCALE)
        val rotated90 = abs(uiRotationDegrees) > 45f
        val visualWidth = if (rotated90) bitmapHeight else bitmapWidth
        val visualHeight = if (rotated90) bitmapWidth else bitmapHeight
        val fitScale = minOf(viewportWidth / visualWidth, viewportHeight / visualHeight)
        val fittedWidth = visualWidth * fitScale
        val fittedHeight = visualHeight * fitScale
        val maxX = ((fittedWidth * effectiveScale - viewportWidth) / 2f).coerceAtLeast(0f)
        val maxY = ((fittedHeight * effectiveScale - viewportHeight) / 2f).coerceAtLeast(0f)
        return ZoomBounds(maxOffsetX = maxX, maxOffsetY = maxY)
    }

    fun clampOffset(offsetX: Float, offsetY: Float, bounds: ZoomBounds): Pair<Float, Float> =
        offsetX.coerceIn(-bounds.maxOffsetX, bounds.maxOffsetX) to
            offsetY.coerceIn(-bounds.maxOffsetY, bounds.maxOffsetY)

    /**
     * Applies incremental pinch [zoomFactor] and [panX]/[panY] around screen-space [centroidX]/[centroidY]
     * inside a viewport of size [viewportWidth] × [viewportHeight].
     */
    fun applyPinchAndPan(
        current: ZoomTransform,
        zoomFactor: Float,
        panX: Float,
        panY: Float,
        centroidX: Float,
        centroidY: Float,
        viewportWidth: Float,
        viewportHeight: Float,
        bitmapWidth: Float,
        bitmapHeight: Float,
        uiRotationDegrees: Float,
        minScale: Float = MIN_PINCH_SCALE,
        maxScale: Float = MAX_PINCH_SCALE,
    ): ZoomTransform {
        val nextScale = (current.scale * zoomFactor).coerceIn(minScale, maxScale)
        val ratio = if (current.scale > 0f) nextScale / current.scale else 1f

        val focalX = centroidX - viewportWidth / 2f
        val focalY = centroidY - viewportHeight / 2f

        val rawX = (current.offsetX - focalX) * ratio + focalX + panX
        val rawY = (current.offsetY - focalY) * ratio + focalY + panY

        val bounds = computeBounds(
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            bitmapWidth = bitmapWidth,
            bitmapHeight = bitmapHeight,
            uiRotationDegrees = uiRotationDegrees,
            scale = nextScale,
        )
        val (clampedX, clampedY) = clampOffset(rawX, rawY, bounds)
        return ZoomTransform(scale = nextScale, offsetX = clampedX, offsetY = clampedY)
    }

    /**
     * Computes target transform for a double-tap at [tapX]/[tapY]:
     * zooms in to [DOUBLE_TAP_SCALE] centered on the tapped spot when at 1×, or resets to 1× when zoomed.
     */
    fun computeDoubleTapTarget(
        currentScale: Float,
        tapX: Float,
        tapY: Float,
        viewportWidth: Float,
        viewportHeight: Float,
        bitmapWidth: Float,
        bitmapHeight: Float,
        uiRotationDegrees: Float,
    ): ZoomTransform {
        if (currentScale > ZOOMED_EPSILON) {
            return ZoomTransform(scale = MIN_SCALE, offsetX = 0f, offsetY = 0f)
        }
        val targetScale = DOUBLE_TAP_SCALE
        val focalX = tapX - viewportWidth / 2f
        val focalY = tapY - viewportHeight / 2f
        val rawX = -focalX * (targetScale - 1f)
        val rawY = -focalY * (targetScale - 1f)
        val bounds = computeBounds(
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            bitmapWidth = bitmapWidth,
            bitmapHeight = bitmapHeight,
            uiRotationDegrees = uiRotationDegrees,
            scale = targetScale,
        )
        val (clampedX, clampedY) = clampOffset(rawX, rawY, bounds)
        return ZoomTransform(scale = targetScale, offsetX = clampedX, offsetY = clampedY)
    }
}
