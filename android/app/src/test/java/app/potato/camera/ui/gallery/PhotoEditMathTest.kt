package app.potato.camera.ui.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhotoEditMathTest {

    @Test
    fun `snapEvWithDetent respects magnetic zero, 1_3-stop clicks, and clamping`() {
        // Magnetic zero detent inside ±0.14
        assertEquals(0f, PhotoEditMath.snapEvWithDetent(0f), 1e-4f)
        assertEquals(0f, PhotoEditMath.snapEvWithDetent(0.14f), 1e-4f)
        assertEquals(0f, PhotoEditMath.snapEvWithDetent(-0.14f), 1e-4f)
        assertEquals(0f, PhotoEditMath.snapEvWithDetent(-0.08f), 1e-4f)

        // 1/3-stop clicks outside magnetic zero
        assertEquals(1f / 3f, PhotoEditMath.snapEvWithDetent(0.20f), 1e-4f)
        assertEquals(-1f / 3f, PhotoEditMath.snapEvWithDetent(-0.20f), 1e-4f)
        assertEquals(2f / 3f, PhotoEditMath.snapEvWithDetent(0.65f), 1e-4f)
        assertEquals(-1.0f, PhotoEditMath.snapEvWithDetent(-0.95f), 1e-4f)
        assertEquals(4f / 3f, PhotoEditMath.snapEvWithDetent(1.30f), 1e-4f)

        // Clamping at bounds and non-finite inputs
        assertEquals(2.0f, PhotoEditMath.snapEvWithDetent(2.0f), 1e-4f)
        assertEquals(2.0f, PhotoEditMath.snapEvWithDetent(5.5f), 1e-4f)
        assertEquals(-2.0f, PhotoEditMath.snapEvWithDetent(-2.0f), 1e-4f)
        assertEquals(-2.0f, PhotoEditMath.snapEvWithDetent(-4.2f), 1e-4f)
        assertEquals(0f, PhotoEditMath.snapEvWithDetent(Float.NaN), 1e-4f)
    }

    @Test
    fun `snapWbWithDetent respects magnetic zero, 5-unit clicks, and clamping`() {
        // Magnetic zero detent inside ±7.0 (even past half-step 2.5)
        assertEquals(0f, PhotoEditMath.snapWbWithDetent(0f), 1e-4f)
        assertEquals(0f, PhotoEditMath.snapWbWithDetent(4.5f), 1e-4f)
        assertEquals(0f, PhotoEditMath.snapWbWithDetent(-6.9f), 1e-4f)
        assertEquals(0f, PhotoEditMath.snapWbWithDetent(7.0f), 1e-4f)
        assertEquals(0f, PhotoEditMath.snapWbWithDetent(-7.0f), 1e-4f)

        // 5-unit clicks immediately outside magnetic zero
        assertEquals(5f, PhotoEditMath.snapWbWithDetent(7.1f), 1e-4f)
        assertEquals(-5f, PhotoEditMath.snapWbWithDetent(-7.1f), 1e-4f)
        assertEquals(10f, PhotoEditMath.snapWbWithDetent(8.0f), 1e-4f)
        assertEquals(-25f, PhotoEditMath.snapWbWithDetent(-23.0f), 1e-4f)
        assertEquals(35f, PhotoEditMath.snapWbWithDetent(37.4f), 1e-4f)
        assertEquals(40f, PhotoEditMath.snapWbWithDetent(37.6f), 1e-4f)

        // Clamping at -100..+100 and NaN safety
        assertEquals(100f, PhotoEditMath.snapWbWithDetent(100f), 1e-4f)
        assertEquals(100f, PhotoEditMath.snapWbWithDetent(180f), 1e-4f)
        assertEquals(-100f, PhotoEditMath.snapWbWithDetent(-100f), 1e-4f)
        assertEquals(-100f, PhotoEditMath.snapWbWithDetent(-250f), 1e-4f)
        assertEquals(0f, PhotoEditMath.snapWbWithDetent(Float.NaN), 1e-4f)
    }

    @Test
    fun `projectDragToUiAxes maps portrait and both landscape orientations accurately`() {
        // Portrait 0°: uiRight = +dx, uiUp = -dy
        val (pRight, pUp) = PhotoEditMath.projectDragToUiAxes(dx = 12f, dy = -30f, uiRotationDegrees = 0f)
        assertEquals(12f, pRight, 1e-4f)
        assertEquals(30f, pUp, 1e-4f)

        // Landscape +90° CW: uiRight = +dy, uiUp = +dx
        val (cwRight, cwUp) = PhotoEditMath.projectDragToUiAxes(dx = 15f, dy = 24f, uiRotationDegrees = 90f)
        assertEquals(24f, cwRight, 1e-4f)
        assertEquals(15f, cwUp, 1e-4f)

        // Landscape -90° CCW: uiRight = -dy, uiUp = -dx
        val (ccwRight, ccwUp) = PhotoEditMath.projectDragToUiAxes(dx = 15f, dy = 24f, uiRotationDegrees = -90f)
        assertEquals(-24f, ccwRight, 1e-4f)
        assertEquals(-15f, ccwUp, 1e-4f)

        // Verify pure cardinal unit drags in +90° and -90°
        assertEquals(10f to 0f, PhotoEditMath.projectDragToUiAxes(0f, 10f, 90f))
        assertEquals(0f to 10f, PhotoEditMath.projectDragToUiAxes(10f, 0f, 90f))
        assertEquals(-10f to 0f, PhotoEditMath.projectDragToUiAxes(0f, 10f, -90f))
        assertEquals(0f to -10f, PhotoEditMath.projectDragToUiAxes(10f, 0f, -90f))
    }

    @Test
    fun `resolveAxisLock stays null below threshold and breaks exact ties to WHITE_BALANCE`() {
        val threshold = 14f

        // Below threshold -> null
        assertNull(PhotoEditMath.resolveAxisLock(0f, 0f, threshold))
        assertNull(PhotoEditMath.resolveAxisLock(13.9f, 0f, threshold))
        assertNull(PhotoEditMath.resolveAxisLock(0f, -13.9f, threshold))
        assertNull(PhotoEditMath.resolveAxisLock(9f, 9f, threshold)) // hypot ≈ 12.73 < 14

        // Dominant horizontal -> WHITE_BALANCE
        assertEquals(ViewerEditTool.WHITE_BALANCE, PhotoEditMath.resolveAxisLock(14f, 0f, threshold))
        assertEquals(ViewerEditTool.WHITE_BALANCE, PhotoEditMath.resolveAxisLock(-15f, 4f, threshold))

        // Dominant vertical -> EXPOSURE
        assertEquals(ViewerEditTool.EXPOSURE, PhotoEditMath.resolveAxisLock(0f, 14f, threshold))
        assertEquals(ViewerEditTool.EXPOSURE, PhotoEditMath.resolveAxisLock(4f, -15f, threshold))

        // Exact diagonal tie (abs(uiRight) == abs(uiUp), distance >= threshold) -> WHITE_BALANCE
        assertEquals(ViewerEditTool.WHITE_BALANCE, PhotoEditMath.resolveAxisLock(10f, 10f, threshold))
        assertEquals(ViewerEditTool.WHITE_BALANCE, PhotoEditMath.resolveAxisLock(-10f, 10f, threshold))

        // Slightly more vertical than horizontal past threshold -> EXPOSURE
        assertEquals(ViewerEditTool.EXPOSURE, PhotoEditMath.resolveAxisLock(9.9f, 10f, threshold))
    }

    @Test
    fun `formatEvLabel and formatWbLabel produce expected signed readouts`() {
        assertEquals("EV 0.0", PhotoEditMath.formatEvLabel(0f))
        assertEquals("EV 0.0", PhotoEditMath.formatEvLabel(-0.04f))
        assertEquals("EV +0.3", PhotoEditMath.formatEvLabel(1f / 3f))
        assertEquals("EV +0.7", PhotoEditMath.formatEvLabel(2f / 3f))
        assertEquals("EV -1.0", PhotoEditMath.formatEvLabel(-1.0f))
        assertEquals("EV +2.0", PhotoEditMath.formatEvLabel(2.0f))

        assertEquals("WB 0", PhotoEditMath.formatWbLabel(0f))
        assertEquals("WB 0", PhotoEditMath.formatWbLabel(-0.4f))
        assertEquals("WB -25", PhotoEditMath.formatWbLabel(-25f))
        assertEquals("WB +35", PhotoEditMath.formatWbLabel(35f))
        assertEquals("WB -100", PhotoEditMath.formatWbLabel(-100f))
        assertEquals("WB +100", PhotoEditMath.formatWbLabel(100f))
    }
}
