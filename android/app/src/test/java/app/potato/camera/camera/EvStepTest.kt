package app.potato.camera.camera

import app.potato.camera.data.PhotoEntity
import app.potato.camera.data.UserSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvStepTest {
    @Test
    fun `user settings defaults are privacy-first and max quality`() {
        val defaults = UserSettings()
        assertEquals(Quality.MAX, defaults.quality)
        assertTrue(defaults.shutterSound)
        assertFalse(defaults.showGrid)
        assertFalse(defaults.saveLocation)
        assertEquals("portrait400", defaults.selectedFilmId)
    }
    @Test
    fun `capture config constants match Android ImageFormat JPEG_R`() {
        assertEquals(0x1005, CaptureConfig.JPEG_R)
    }

    @Test
    fun `quality labels are clean`() {
        assertEquals("Max", Quality.MAX.label)
        assertEquals("High", Quality.HIGH.label)
        assertEquals("Standard", Quality.STANDARD.label)
    }

    @Test
    fun `flash mode cycles Off to Auto to On and back to Off`() {
        assertEquals(FlashMode.AUTO, FlashMode.OFF.next())
        assertEquals(FlashMode.ON, FlashMode.AUTO.next())
        assertEquals(FlashMode.OFF, FlashMode.ON.next())
    }

    @Test
    fun `photo entity preserves fixed film stock and bumps revision on exposure re-edit`() {
        val original = PhotoEntity(
            id = "test-1",
            createdAt = 1000L,
            negativePath = "/data/files/negatives/test-1.jpg",
            negativeIsHdr = true,
            filmId = "cine800t",
            filmName = "Cine 800T",
            captureEv = -0.33f,
            editEv = 0f,
            maxLongEdge = null,
            width = 8192,
            height = 6144,
            exportUri = "content://media/external/images/media/42",
            thumbPath = "/data/files/thumbs/test-1.jpg",
            editRevision = 0,
        )
        val edited = original.copy(editEv = 1.33f, editRevision = original.editRevision + 1)
        assertEquals("cine800t", edited.filmId)
        assertEquals(1.33f, edited.editEv, 1e-4f)
        assertEquals(1, edited.editRevision)
    }
}
