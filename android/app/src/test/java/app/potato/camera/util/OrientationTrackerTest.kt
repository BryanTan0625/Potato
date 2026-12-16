package app.potato.camera.util

import org.junit.Assert.assertEquals
import org.junit.Test

class OrientationTrackerTest {

    @Test
    fun `angular distance wraps cleanly across 0 and 360`() {
        assertEquals(0, OrientationTracker.angularDistance(0, 0))
        assertEquals(20, OrientationTracker.angularDistance(350, 10))
        assertEquals(20, OrientationTracker.angularDistance(10, 350))
        assertEquals(180, OrientationTracker.angularDistance(0, 180))
        assertEquals(90, OrientationTracker.angularDistance(270, 0))
    }

    @Test
    fun `hysteresis prevents flicker near 45 degree diagonal boundaries`() {
        // Starting in portrait (0°), tilting to 45° or 60° stays 0°
        assertEquals(0, OrientationTracker.snapWithHysteresis(rawDegrees = 45, currentSnapped = 0))
        assertEquals(0, OrientationTracker.snapWithHysteresis(rawDegrees = 60, currentSnapped = 0))
        assertEquals(0, OrientationTracker.snapWithHysteresis(rawDegrees = 315, currentSnapped = 0))
        assertEquals(0, OrientationTracker.snapWithHysteresis(rawDegrees = 300, currentSnapped = 0))

        // Crossing past 60° switches cleanly to landscape
        assertEquals(90, OrientationTracker.snapWithHysteresis(rawDegrees = 61, currentSnapped = 0))
        assertEquals(270, OrientationTracker.snapWithHysteresis(rawDegrees = 299, currentSnapped = 0))

        // Once in landscape (270°), tilting back to 315° or 330° stays 270°
        assertEquals(270, OrientationTracker.snapWithHysteresis(rawDegrees = 315, currentSnapped = 270))
        assertEquals(270, OrientationTracker.snapWithHysteresis(rawDegrees = 330, currentSnapped = 270))
        assertEquals(0, OrientationTracker.snapWithHysteresis(rawDegrees = 331, currentSnapped = 270))
    }

    @Test
    fun `snapping preserves 180 degrees for Camera2 JPEG orientation`() {
        assertEquals(180, OrientationTracker.snapWithHysteresis(rawDegrees = 180, currentSnapped = 0))
        assertEquals(180, OrientationTracker.snapWithHysteresis(rawDegrees = 175, currentSnapped = 90))
        assertEquals(180, OrientationTracker.snapWithHysteresis(rawDegrees = 185, currentSnapped = 270))
    }

    @Test
    fun `UI rotation maps portrait and both landscapes and ignores upside-down`() {
        assertEquals(0f, OrientationTracker.nextUiRotation(0f, 0, autoRotateEnabled = true), 1e-4f)
        // Standard landscape (right edge up, sensor=270°) -> rotate UI +90° CW
        assertEquals(90f, OrientationTracker.nextUiRotation(0f, 270, autoRotateEnabled = true), 1e-4f)
        // Reverse landscape (left edge up, sensor=90°) -> rotate UI -90° CCW
        assertEquals(-90f, OrientationTracker.nextUiRotation(0f, 90, autoRotateEnabled = true), 1e-4f)

        // Upside-down (180°) preserves previous UI rotation (0°, +90°, or -90°)
        assertEquals(0f, OrientationTracker.nextUiRotation(0f, 180, autoRotateEnabled = true), 1e-4f)
        assertEquals(90f, OrientationTracker.nextUiRotation(90f, 180, autoRotateEnabled = true), 1e-4f)
        assertEquals(-90f, OrientationTracker.nextUiRotation(-90f, 180, autoRotateEnabled = true), 1e-4f)
    }

    @Test
    fun `system auto-rotate off always resets UI rotation to portrait`() {
        assertEquals(0f, OrientationTracker.nextUiRotation(90f, 270, autoRotateEnabled = false), 1e-4f)
        assertEquals(0f, OrientationTracker.nextUiRotation(-90f, 90, autoRotateEnabled = false), 1e-4f)
        assertEquals(0f, OrientationTracker.nextUiRotation(0f, 180, autoRotateEnabled = false), 1e-4f)

        // Turning auto-rotate back on immediately resolves current landscape sensor angle
        assertEquals(90f, OrientationTracker.nextUiRotation(0f, 270, autoRotateEnabled = true), 1e-4f)
        assertEquals(-90f, OrientationTracker.nextUiRotation(0f, 90, autoRotateEnabled = true), 1e-4f)
    }
}
