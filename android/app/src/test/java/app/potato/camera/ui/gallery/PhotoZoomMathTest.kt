package app.potato.camera.ui.gallery

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoZoomMathTest {

    @Test
    fun `bounds stay zero at 1x and expand only along axes exceeding viewport`() {
        // 3:4 portrait photo in 1000x1600 portrait viewport -> fitted size is 1000x1333.33
        val at1x = PhotoZoomMath.computeBounds(
            viewportWidth = 1000f,
            viewportHeight = 1600f,
            bitmapWidth = 3000f,
            bitmapHeight = 4000f,
            uiRotationDegrees = 0f,
            scale = 1f,
        )
        assertEquals(0f, at1x.maxOffsetX, 1e-3f)
        assertEquals(0f, at1x.maxOffsetY, 1e-3f)

        // At 1.1x: width = 1100 (> 1000 -> maxX = 50), height = 1466.67 (< 1600 -> maxY = 0)
        val at11x = PhotoZoomMath.computeBounds(
            viewportWidth = 1000f,
            viewportHeight = 1600f,
            bitmapWidth = 3000f,
            bitmapHeight = 4000f,
            uiRotationDegrees = 0f,
            scale = 1.1f,
        )
        assertEquals(50f, at11x.maxOffsetX, 1e-2f)
        assertEquals(0f, at11x.maxOffsetY, 1e-2f)

        // At 2x: width = 2000 (maxX = 500), height = 2666.67 (maxY = 533.33)
        val at2x = PhotoZoomMath.computeBounds(
            viewportWidth = 1000f,
            viewportHeight = 1600f,
            bitmapWidth = 3000f,
            bitmapHeight = 4000f,
            uiRotationDegrees = 0f,
            scale = 2f,
        )
        assertEquals(500f, at2x.maxOffsetX, 1e-2f)
        assertEquals(533.333f, at2x.maxOffsetY, 0.1f)
    }

    @Test
    fun `bounds account for 90-degree in-place landscape rotation`() {
        // 4:3 landscape photo rotated 90 degrees inside 1000x1600 portrait viewport -> screen-space 1000x1333.33
        val rotatedBounds = PhotoZoomMath.computeBounds(
            viewportWidth = 1000f,
            viewportHeight = 1600f,
            bitmapWidth = 4000f,
            bitmapHeight = 3000f,
            uiRotationDegrees = 90f,
            scale = 2f,
        )
        assertEquals(500f, rotatedBounds.maxOffsetX, 1e-2f)
        assertEquals(533.333f, rotatedBounds.maxOffsetY, 0.1f)

        val reverseRotatedBounds = PhotoZoomMath.computeBounds(
            viewportWidth = 1000f,
            viewportHeight = 1600f,
            bitmapWidth = 4000f,
            bitmapHeight = 3000f,
            uiRotationDegrees = -90f,
            scale = 2f,
        )
        assertEquals(rotatedBounds.maxOffsetX, reverseRotatedBounds.maxOffsetX, 1e-3f)
        assertEquals(rotatedBounds.maxOffsetY, reverseRotatedBounds.maxOffsetY, 1e-3f)
    }

    @Test
    fun `pinch zooms around focal centroid and clamps to photo edges`() {
        // 1:1 photo in 1000x1000 viewport; pinch 2x around (700, 500) -> focal = (+200, 0)
        // Expected offset: (0 - 200) * 2 + 200 = -200, within [-500, 500]
        val zoomed = PhotoZoomMath.applyPinchAndPan(
            current = ZoomTransform(scale = 1f, offsetX = 0f, offsetY = 0f),
            zoomFactor = 2f,
            panX = 0f,
            panY = 0f,
            centroidX = 700f,
            centroidY = 500f,
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            bitmapWidth = 2000f,
            bitmapHeight = 2000f,
            uiRotationDegrees = 0f,
        )
        assertEquals(2f, zoomed.scale, 1e-4f)
        assertEquals(-200f, zoomed.offsetX, 1e-2f)
        assertEquals(0f, zoomed.offsetY, 1e-2f)

        // Large pan clamps strictly to photo edge (-500, +500)
        val panned = PhotoZoomMath.applyPinchAndPan(
            current = zoomed,
            zoomFactor = 1f,
            panX = -10_000f,
            panY = 10_000f,
            centroidX = 500f,
            centroidY = 500f,
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            bitmapWidth = 2000f,
            bitmapHeight = 2000f,
            uiRotationDegrees = 0f,
        )
        assertEquals(-500f, panned.offsetX, 1e-2f)
        assertEquals(500f, panned.offsetY, 1e-2f)
    }

    @Test
    fun `double tap zooms to 2_5x at tapped point and toggles back to 1x when zoomed`() {
        val zoomIn = PhotoZoomMath.computeDoubleTapTarget(
            currentScale = 1f,
            tapX = 700f,
            tapY = 500f,
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            bitmapWidth = 2000f,
            bitmapHeight = 2000f,
            uiRotationDegrees = 0f,
        )
        assertEquals(PhotoZoomMath.DOUBLE_TAP_SCALE, zoomIn.scale, 1e-4f)
        // focalX = +200 -> rawX = -200 * (2.5 - 1) = -300, within maxOffset = 750
        assertEquals(-300f, zoomIn.offsetX, 1e-2f)
        assertEquals(0f, zoomIn.offsetY, 1e-2f)

        val zoomOut = PhotoZoomMath.computeDoubleTapTarget(
            currentScale = 2.5f,
            tapX = 700f,
            tapY = 500f,
            viewportWidth = 1000f,
            viewportHeight = 1000f,
            bitmapWidth = 2000f,
            bitmapHeight = 2000f,
            uiRotationDegrees = 0f,
        )
        assertEquals(1f, zoomOut.scale, 1e-4f)
        assertEquals(0f, zoomOut.offsetX, 1e-4f)
        assertEquals(0f, zoomOut.offsetY, 1e-4f)
    }
}
