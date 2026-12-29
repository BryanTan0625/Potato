package app.potato.camera.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LensFilterTest {

    @Test
    fun fromRawResolvesIdsNamesAndDefaultsSafely() {
        assertEquals(LensFilterType.OFF, LensFilterType.fromRaw(null))
        assertEquals(LensFilterType.OFF, LensFilterType.fromRaw(""))
        assertEquals(LensFilterType.OFF, LensFilterType.fromRaw("unknown_filter"))
        assertEquals(LensFilterType.OFF, LensFilterType.fromRaw("none"))
        assertEquals(LensFilterType.BLACK_MIST, LensFilterType.fromRaw("black_mist"))
        assertEquals(LensFilterType.BLACK_MIST, LensFilterType.fromRaw("BLACK_MIST"))
        assertEquals(LensFilterType.WHITE_MIST, LensFilterType.fromRaw("white_mist"))
        assertEquals(LensFilterType.GLARE, LensFilterType.fromRaw("glare"))
        assertEquals(LensFilterType.ATMOS, LensFilterType.fromRaw("atmos"))
    }

    @Test
    fun strengthCyclingAndClampingCoverAllThreeGrades() {
        assertEquals(2, LensFilterType.nextStrength(1))
        assertEquals(3, LensFilterType.nextStrength(2))
        assertEquals(1, LensFilterType.nextStrength(3))
        assertEquals(1, LensFilterType.nextStrength(0))
        assertEquals(1, LensFilterType.nextStrength(99))

        assertEquals(0, LensFilterType.OFF.effectiveStrength(3))
        assertEquals(1, LensFilterType.BLACK_MIST.effectiveStrength(0))
        assertEquals(2, LensFilterType.BLACK_MIST.effectiveStrength(2))
        assertEquals(3, LensFilterType.BLACK_MIST.effectiveStrength(10))
    }

    @Test
    fun labelsAndReadoutsMatchAnalogGrades() {
        assertEquals("Off", LensFilterType.OFF.pillReadout(2))
        assertNull(LensFilterType.OFF.fullTag(2))
        assertEquals("", LensFilterType.OFF.gradeLabel(2))

        assertEquals("1/8", LensFilterType.BLACK_MIST.gradeLabel(1))
        assertEquals("1/4", LensFilterType.BLACK_MIST.gradeLabel(2))
        assertEquals("1/2", LensFilterType.BLACK_MIST.gradeLabel(3))
        assertEquals("BM ¼", LensFilterType.BLACK_MIST.pillReadout(2))
        assertEquals("Black Mist 1/2", LensFilterType.BLACK_MIST.fullTag(3))

        assertEquals("WM ⅛", LensFilterType.WHITE_MIST.pillReadout(1))
        assertEquals("GL 1", LensFilterType.GLARE.pillReadout(3))
        assertEquals("Glare 1/2", LensFilterType.GLARE.fullTag(2))
        assertEquals("3D ½", LensFilterType.ATMOS.pillReadout(3))
        assertTrue(LensFilterType.ATMOS.usesDepth)
        assertFalse(LensFilterType.BLACK_MIST.usesDepth)
        assertFalse(LensFilterType.WHITE_MIST.usesDepth)
        assertFalse(LensFilterType.GLARE.usesDepth)
    }

    @Test
    fun clampedIndexAndCaptureModeFromRawAreSafe() {
        assertEquals(0, LensFilterType.clampedIndex(-5f))
        assertEquals(2, LensFilterType.clampedIndex(1.6f))
        assertEquals(LensFilterType.entries.lastIndex, LensFilterType.clampedIndex(99f))

        assertEquals(CaptureMode.NORMAL, CaptureMode.fromRaw(null))
        assertEquals(CaptureMode.NORMAL, CaptureMode.fromRaw("invalid"))
        assertEquals(CaptureMode.DOUBLE_EXPOSURE, CaptureMode.fromRaw("DOUBLE_EXPOSURE"))
        assertEquals(CaptureMode.LIVE_PHOTO, CaptureMode.fromRaw("live_photo"))
    }
}
