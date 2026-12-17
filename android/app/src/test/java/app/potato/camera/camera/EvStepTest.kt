package app.potato.camera.camera

import androidx.compose.ui.graphics.Color
import app.potato.camera.data.PhotoEntity
import app.potato.camera.data.UserSettings
import app.potato.camera.ui.theme.DarkPotatoColors
import app.potato.camera.ui.theme.LightPotatoColors
import app.potato.camera.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvStepTest {
    @Test
    fun `user settings defaults are privacy-first, dark theme, and max quality`() {
        val defaults = UserSettings()
        assertEquals(ThemeMode.DARK, defaults.themeMode)
        assertEquals(Quality.MAX, defaults.quality)
        assertTrue(defaults.shutterSound)
        assertFalse(defaults.showGrid)
        assertFalse(defaults.saveLocation)
        assertEquals("portrait400", defaults.selectedFilmId)
        assertEquals(PhotoRatio.RATIO_4_3, defaults.aspectRatio)
    }

    @Test
    fun `theme mode labels and raw parsing fallback to Dark`() {
        assertEquals(listOf("Dark", "Light", "System"), ThemeMode.entries.map { it.label })
        assertEquals(ThemeMode.DARK, ThemeMode.fromRaw(null))
        assertEquals(ThemeMode.DARK, ThemeMode.fromRaw("UNKNOWN_VALUE"))
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromRaw("LIGHT"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromRaw("SYSTEM"))
        assertEquals(ThemeMode.DARK, ThemeMode.fromRaw("DARK"))
    }

    @Test
    fun `dark and light palettes expose expected tokens`() {
        assertTrue(DarkPotatoColors.isDark)
        assertEquals(Color(0xFF0E0D0C), DarkPotatoColors.background)
        assertEquals(Color(0xFFEDE6DA), DarkPotatoColors.shutterDisc)

        assertFalse(LightPotatoColors.isDark)
        assertEquals(Color(0xFFFAFAFA), LightPotatoColors.background)
        assertEquals(Color(0xFFF0F0F2), LightPotatoColors.surface)
        assertEquals(Color(0xFFFFFFFF), LightPotatoColors.elevatedSurface)
        assertEquals(Color(0xFF171717), LightPotatoColors.onBackground)
        assertEquals(Color(0xFFC47D16), LightPotatoColors.accent)
        assertEquals(Color(0xFFFFFFFF), LightPotatoColors.shutterDisc)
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
        assertEquals(PhotoRatio.RATIO_4_3.name, edited.aspectRatio)
        assertEquals(1.33f, edited.editEv, 1e-4f)
        assertEquals(1, edited.editRevision)
    }
}
