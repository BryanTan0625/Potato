package app.potato.camera.ui.orientation

import org.junit.Assert.assertEquals
import org.junit.Test

class UiOrientationTest {

    @Test
    fun computeRotatedBoundsPreservesSizeAtZeroAndSwapsAtNinety() {
        assertEquals(140 to 120, computeRotatedBounds(childWidth = 140, childHeight = 120, degrees = 0f))
        assertEquals(120 to 140, computeRotatedBounds(childWidth = 140, childHeight = 120, degrees = 90f))
        assertEquals(120 to 140, computeRotatedBounds(childWidth = 140, childHeight = 120, degrees = -90f))
        assertEquals(130 to 130, computeRotatedBounds(childWidth = 140, childHeight = 120, degrees = 45f))
    }

    @Test
    fun computeRotatedBoundsClampsInsideParentConstraints() {
        val (outW, outH) = computeRotatedBounds(
            childWidth = 160,
            childHeight = 180,
            degrees = 90f,
            minWidth = 0,
            maxWidth = 150,
            minHeight = 0,
            maxHeight = 200,
        )
        assertEquals(150, outW)
        assertEquals(160, outH)
    }
}
