package app.potato.camera.camera

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class DateStampConfigTest {

    @Test
    fun styleFromRawRoundTripsAndFallsBackToQuartz() {
        assertEquals(DateStampStyle.QUARTZ, DateStampStyle.fromRaw(null))
        assertEquals(DateStampStyle.QUARTZ, DateStampStyle.fromRaw(""))
        assertEquals(DateStampStyle.QUARTZ, DateStampStyle.fromRaw("unknown"))
        assertEquals(DateStampStyle.QUARTZ, DateStampStyle.fromRaw("quartz"))
        assertEquals(DateStampStyle.QUARTZ, DateStampStyle.fromRaw("QUARTZ"))
        assertEquals(DateStampStyle.CCD_PIXEL, DateStampStyle.fromRaw("ccd_pixel"))
        assertEquals(DateStampStyle.CCD_PIXEL, DateStampStyle.fromRaw("CCD_PIXEL"))
    }

    @Test
    fun colorFromRawRoundTripsAndFallsBackToAmber() {
        assertEquals(DateStampColor.AMBER, DateStampColor.fromRaw(null))
        assertEquals(DateStampColor.AMBER, DateStampColor.fromRaw(""))
        assertEquals(DateStampColor.AMBER, DateStampColor.fromRaw("magenta"))
        assertEquals(DateStampColor.AMBER, DateStampColor.fromRaw("amber"))
        assertEquals(DateStampColor.YELLOW, DateStampColor.fromRaw("yellow"))
        assertEquals(DateStampColor.YELLOW, DateStampColor.fromRaw("YELLOW"))
        assertEquals(DateStampColor.WHITE, DateStampColor.fromRaw("white"))
        assertEquals(DateStampColor.WHITE, DateStampColor.fromRaw("WHITE"))
    }

    @Test
    fun formatterProducesFullYear24HourDateAndTime() {
        val utc = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(utc).apply {
            set(2026, Calendar.DECEMBER, 29, 21, 56, 42)
            set(Calendar.MILLISECOND, 0)
        }
        assertEquals("2026/12/29  21:56", DateStampFormatter.format(cal.timeInMillis, utc))
    }

    @Test
    fun formatterZeroPadsSingleDigitMonthDayAndMidnight() {
        val utc = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(utc).apply {
            set(2004, Calendar.JANUARY, 5, 0, 7, 0)
            set(Calendar.MILLISECOND, 0)
        }
        assertEquals("2004/01/05  00:07", DateStampFormatter.format(cal.timeInMillis, utc))
    }
}
