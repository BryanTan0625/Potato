package app.potato.camera.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class PhotoMetadataFormatterTest {

    @Test
    fun `shoot timestamp formats as fixed 24-hour ISO-like string`() {
        val tz = TimeZone.getTimeZone("Asia/Singapore")
        val cal = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 17, 23, 5, 44)
            set(Calendar.MILLISECOND, 0)
        }
        assertEquals("2026-12-17 · 23:05", PhotoMetadataFormatter.formatShootDateTime(cal.timeInMillis, tz))
        assertEquals("2026-12-17", PhotoMetadataFormatter.formatShootDate(cal.timeInMillis, tz))
        assertEquals("23:05", PhotoMetadataFormatter.formatShootTime(cal.timeInMillis, tz))
    }

    @Test
    fun `coordinates format with cardinal hemispheres and 4 decimal places`() {
        assertEquals(
            "35.6595° N, 139.7004° E",
            PhotoMetadataFormatter.formatCoordinates(35.6595, 139.7004),
        )
        assertEquals(
            "33.8688° S, 151.2093° E",
            PhotoMetadataFormatter.formatCoordinates(-33.8688, 151.2093),
        )
        assertEquals(
            "37.7749° N, 122.4194° W",
            PhotoMetadataFormatter.formatCoordinates(37.7749, -122.4194),
        )
        assertEquals(
            "Unknown location",
            PhotoMetadataFormatter.formatCoordinates(Double.NaN, 122.0),
        )
        assertEquals(
            "Unknown location",
            PhotoMetadataFormatter.formatCoordinates(35.0, Double.POSITIVE_INFINITY),
        )
    }

    @Test
    fun `place name picks two most specific distinct components`() {
        assertEquals(
            "Shibuya, Tokyo",
            PhotoMetadataFormatter.formatPlaceName(
                subLocality = "Shibuya",
                locality = "Tokyo",
                subAdminArea = null,
                adminArea = "Tokyo",
                countryName = "Japan",
            ),
        )
        assertEquals(
            "San Francisco, California",
            PhotoMetadataFormatter.formatPlaceName(
                subLocality = null,
                locality = "San Francisco",
                subAdminArea = "San Francisco",
                adminArea = "California",
                countryName = "United States",
            ),
        )
        assertEquals(
            "Interlaken, Switzerland",
            PhotoMetadataFormatter.formatPlaceName(
                subLocality = "  ",
                locality = "Interlaken",
                subAdminArea = null,
                adminArea = "",
                countryName = "Switzerland",
            ),
        )
        assertEquals(
            "Iceland",
            PhotoMetadataFormatter.formatPlaceName(null, null, null, null, "Iceland"),
        )
        assertNull(
            PhotoMetadataFormatter.formatPlaceName(null, " ", "", null, null),
        )
    }
}
