package app.potato.camera.ui.components

import app.potato.camera.CameraViewModel
import app.potato.camera.ui.camera.bottomDeckLiftDp
import app.potato.camera.ui.camera.formatTimer
import app.potato.camera.ui.camera.isDoubleTap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RulerScaleTest {

    @Test
    fun `linear EV scale normalizes, snaps to one-third stops, and clamps bounds`() {
        val evScale = RulerScale(min = -2f, max = 2f, step = 1f / 3f, defaultValue = 0f)
        assertTrue(evScale.isValid)
        assertEquals(0f, evScale.toNorm(-2f), 1e-4f)
        assertEquals(0.5f, evScale.toNorm(0f), 1e-4f)
        assertEquals(1f, evScale.toNorm(2f), 1e-4f)

        assertEquals(-2f, evScale.fromNorm(0f), 1e-4f)
        assertEquals(0f, evScale.fromNorm(0.5f), 1e-4f)
        assertEquals(2f, evScale.fromNorm(1f), 1e-4f)

        assertEquals(1f / 3f, evScale.snap(0.28f), 1e-4f)
        assertEquals(0f, evScale.snap(-0.10f), 1e-4f)
        assertEquals(-2f, evScale.snap(-3.5f), 1e-4f)
        assertEquals(2f, evScale.snap(4.0f), 1e-4f)
    }

    @Test
    fun `logarithmic zoom scale maps perceptually across ultrawide to telephoto`() {
        val zoomScale = RulerScale(min = 0.5f, max = 8f, logarithmic = true, defaultValue = 1f)
        assertTrue(zoomScale.isValid)
        // 0.5 -> 1 -> 2 -> 4 -> 8 is 4 doublings, so 2.0x is exact midpoint (0.5)
        assertEquals(0f, zoomScale.toNorm(0.5f), 1e-4f)
        assertEquals(0.25f, zoomScale.toNorm(1f), 1e-4f)
        assertEquals(0.5f, zoomScale.toNorm(2f), 1e-4f)
        assertEquals(0.75f, zoomScale.toNorm(4f), 1e-4f)
        assertEquals(1f, zoomScale.toNorm(8f), 1e-4f)

        assertEquals(1f, zoomScale.fromNorm(0.25f), 1e-4f)
        assertEquals(2f, zoomScale.fromNorm(0.5f), 1e-4f)
        assertEquals(8f, zoomScale.fromNorm(1f), 1e-4f)
    }

    @Test
    fun `continuous normalized drag matches physical dial direction and handles slow drags`() {
        val evScale = RulerScale(min = -2f, max = 2f, step = 1f / 3f, defaultValue = 0f)
        val fullRangePx = 300f

        // 12 steps across 300 px -> 25 px per 1/3 EV step.
        // Simulate 25 tiny 1 px leftward drags (-1f each): must advance cleanly to +1/3 EV.
        var norm = evScale.toNorm(0f)
        repeat(25) {
            norm = (norm - (-1f) / fullRangePx).coerceIn(0f, 1f)
        }
        assertEquals(1f / 3f, evScale.snap(evScale.fromNorm(norm)), 1e-4f)

        // Dragging right (+50 px) decreases value by 2/3 EV -> -1/3 EV.
        norm = (norm - 50f / fullRangePx).coerceIn(0f, 1f)
        assertEquals(-1f / 3f, evScale.snap(evScale.fromNorm(norm)), 1e-4f)
    }

    @Test
    fun `haptic buckets increment per EV detent and smoothly across zoom`() {
        val evScale = RulerScale(min = -2f, max = 2f, step = 1f / 3f, defaultValue = 0f)
        assertEquals(0, evScale.hapticBucket(0f))
        assertEquals(1, evScale.hapticBucket(1f / 3f))
        assertEquals(-3, evScale.hapticBucket(-1f))

        val zoomScale = RulerScale(min = 1f, max = 10f, logarithmic = true, defaultValue = 1f)
        assertEquals(0, zoomScale.hapticBucket(1f))
        assertEquals(15, zoomScale.hapticBucket(zoomScale.fromNorm(0.5f)))
        assertEquals(30, zoomScale.hapticBucket(10f))
    }

    @Test
    fun `crossedDefault triggers when landing on or crossing default without double firing`() {
        val evScale = RulerScale(min = -2f, max = 2f, step = 1f / 3f, defaultValue = 0f)
        // Landing on 0.0 from either side
        assertTrue(evScale.crossedDefault(-1f / 3f, 0f))
        assertTrue(evScale.crossedDefault(1f / 3f, 0f))
        // Fast flick across 0.0
        assertTrue(evScale.crossedDefault(-1f / 3f, 1f / 3f))
        assertTrue(evScale.crossedDefault(1f / 3f, -1f / 3f))
        // Leaving 0.0 or staying at 0.0 should NOT fire
        assertFalse(evScale.crossedDefault(0f, 1f / 3f))
        assertFalse(evScale.crossedDefault(0f, -1f / 3f))
        assertFalse(evScale.crossedDefault(0f, 0f))
        // Unrelated step transition
        assertFalse(evScale.crossedDefault(1f / 3f, 2f / 3f))

        val zoomScale = RulerScale(min = 0.5f, max = 10f, logarithmic = true, defaultValue = 1f)
        assertTrue(zoomScale.crossedDefault(0.95f, 1.04f))
        assertTrue(zoomScale.crossedDefault(1.04f, 0.95f))
        assertTrue(zoomScale.crossedDefault(1.05f, 1.0f))
        assertFalse(zoomScale.crossedDefault(1.0f, 1.05f))
        assertFalse(zoomScale.crossedDefault(1.0f, 1.0f))
        assertFalse(zoomScale.crossedDefault(2.0f, 2.5f))
    }

    @Test
    fun `collapsed range reports invalid and avoids NaN`() {
        val invalid = RulerScale(min = 0f, max = 0f)
        assertFalse(invalid.isValid)
        assertFalse(invalid.toNorm(0f).isNaN())
        assertFalse(invalid.fromNorm(0.5f).isNaN())
    }

    @Test
    fun `wrappedFilmIndex loops cleanly in both directions and handles slow drags`() {
        val count = 12
        assertEquals(0, wrappedFilmIndex(0f, count))
        assertEquals(1, wrappedFilmIndex(1f, count))
        assertEquals(11, wrappedFilmIndex(11f, count))
        // Forward wrap past last film -> back to 0, and multi-loop wrap
        assertEquals(0, wrappedFilmIndex(12f, count))
        assertEquals(1, wrappedFilmIndex(13f, count))
        assertEquals(2, wrappedFilmIndex(26f, count))
        // Backward wrap past 0 -> last film, and multi-loop negative wrap
        assertEquals(11, wrappedFilmIndex(-1f, count))
        assertEquals(10, wrappedFilmIndex(-2f, count))
        assertEquals(0, wrappedFilmIndex(-12f, count))
        assertEquals(11, wrappedFilmIndex(-13f, count))

        // Simulate leftward drag (-26 px) advancing forward and rightward drag (+52 px) wrapping backward
        val stepPx = FILTER_SCRUB_STEP_DP
        var continuous = 11f
        continuous -= (-stepPx) / stepPx
        assertEquals(0, wrappedFilmIndex(continuous, count))
        continuous -= (stepPx * 2f) / stepPx
        assertEquals(10, wrappedFilmIndex(continuous, count))

        // Edge cases: empty and single-item lists
        assertEquals(0, wrappedFilmIndex(5f, 0))
        assertEquals(0, wrappedFilmIndex(-3f, 1))
    }

    @Test
    fun `initialGridScrollIndex keeps selected film visible in 3x3 viewport`() {
        // Items 0..8 sit in rows 0..2 -> stay at top of grid (index 0)
        for (i in 0..8) {
            assertEquals(0, initialGridScrollIndex(i))
        }
        // Items 9..11 sit in row 3 -> scroll down 1 row (index 3) so rows 1..3 are visible
        for (i in 9..11) {
            assertEquals(3, initialGridScrollIndex(i))
        }
        // Row 4 (items 12..14) -> scroll to row 2 (index 6)
        assertEquals(6, initialGridScrollIndex(12))
        // Missing selection falls back cleanly to 0
        assertEquals(0, initialGridScrollIndex(-1))
    }

    @Test
    fun `isDoubleTap enforces min debounce and max timeout window`() {
        // No prior tap
        assertFalse(isDoubleTap(lastTapUpMs = 0L, currentDownMs = 150L))
        // Too fast (bounce < 40 ms)
        assertFalse(isDoubleTap(lastTapUpMs = 1000L, currentDownMs = 1020L))
        // Inside valid double-tap window [40..300 ms]
        assertTrue(isDoubleTap(lastTapUpMs = 1000L, currentDownMs = 1040L))
        assertTrue(isDoubleTap(lastTapUpMs = 1000L, currentDownMs = 1180L))
        assertTrue(isDoubleTap(lastTapUpMs = 1000L, currentDownMs = 1300L))
        // Past timeout (> 300 ms)
        assertFalse(isDoubleTap(lastTapUpMs = 1000L, currentDownMs = 1301L))
    }

    @Test
    fun `timer ruler scale snaps to whole seconds from OFF to 10s and formats cleanly`() {
        val timerScale = RulerScale(
            min = 0f,
            max = CameraViewModel.MAX_TIMER_SECONDS.toFloat(),
            step = 1f,
            defaultValue = 0f,
        )
        assertTrue(timerScale.isValid)
        assertEquals(0f, timerScale.snap(-1f), 1e-4f)
        assertEquals(3f, timerScale.snap(2.6f), 1e-4f)
        assertEquals(10f, timerScale.snap(12f), 1e-4f)

        // Crossing back to OFF (0s) triggers default accent tick without double-firing
        assertTrue(timerScale.crossedDefault(1f, 0f))
        assertFalse(timerScale.crossedDefault(0f, 1f))
        assertFalse(timerScale.crossedDefault(0f, 0f))

        assertEquals("OFF", formatTimer(0))
        assertEquals("OFF", formatTimer(-2))
        assertEquals("1s", formatTimer(1))
        assertEquals("3s", formatTimer(3))
        assertEquals("10s", formatTimer(10))
    }

    @Test
    fun `bottomDeckLiftDp returns 36dp on standard phones and clamps smoothly on short screens`() {
        assertEquals(36f, bottomDeckLiftDp(915f), 1e-4f)
        assertEquals(36f, bottomDeckLiftDp(740f), 1e-4f)
        assertEquals(18f, bottomDeckLiftDp(660f), 1e-4f)
        assertEquals(0f, bottomDeckLiftDp(580f), 1e-4f)
        assertEquals(0f, bottomDeckLiftDp(420f), 1e-4f)
    }

    @Test
    fun `ghostOverlayRotationDegrees aligns upright Shot 1 ghost back onto portrait viewfinder`() {
        assertEquals(0f, CameraViewModel.ghostOverlayRotationDegrees(0), 1e-4f)
        assertEquals(90f, CameraViewModel.ghostOverlayRotationDegrees(90), 1e-4f)
        assertEquals(180f, CameraViewModel.ghostOverlayRotationDegrees(180), 1e-4f)
        assertEquals(-90f, CameraViewModel.ghostOverlayRotationDegrees(270), 1e-4f)
        assertEquals(-90f, CameraViewModel.ghostOverlayRotationDegrees(-90), 1e-4f)
    }
}
