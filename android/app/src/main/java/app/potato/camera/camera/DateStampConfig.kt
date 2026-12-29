package app.potato.camera.camera

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Vintage CCD / quartz-date stamp typography preset.
 * [id] values match `potato_core::date_stamp::DateStampStyle::from_id` 1:1.
 */
enum class DateStampStyle(
    val id: String,
    val displayName: String,
    val subtitle: String,
) {
    QUARTZ(
        id = "quartz",
        displayName = "Quartz 7-Segment",
        subtitle = "Glowing LED digits with soft film bloom",
    ),
    CCD_PIXEL(
        id = "ccd_pixel",
        displayName = "CCD Pixel",
        subtitle = "Crisp 2000s digicam dot-matrix font",
    );

    companion object {
        val DEFAULT: DateStampStyle = QUARTZ

        fun fromRaw(raw: String?): DateStampStyle {
            if (raw.isNullOrBlank()) return DEFAULT
            return entries.firstOrNull {
                it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true)
            } ?: DEFAULT
        }
    }
}

/**
 * Vintage CCD / quartz-date stamp color preset.
 * [id] values match `potato_core::date_stamp::DateStampColor::from_id` 1:1.
 */
enum class DateStampColor(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val swatchArgb: Long,
    val coreArgb: Long,
    val glowArgb: Long,
) {
    AMBER(
        id = "amber",
        displayName = "Amber-Orange",
        subtitle = "Classic quartz & CCD warm orange",
        swatchArgb = 0xFFFF8214,
        coreArgb = 0xFFFFDA7A,
        glowArgb = 0xFFFF4404,
    ),
    YELLOW(
        id = "yellow",
        displayName = "Vintage Yellow",
        subtitle = "Warm golden digicam yellow",
        swatchArgb = 0xFFFFD22A,
        coreArgb = 0xFFFFF6B6,
        glowArgb = 0xFFFF9208,
    ),
    WHITE(
        id = "white",
        displayName = "Classic White",
        subtitle = "Crisp Canon & Nikon LCD white",
        swatchArgb = 0xFFF5F3EC,
        coreArgb = 0xFFFFFFFF,
        glowArgb = 0xFFDAD6CC,
    );

    companion object {
        val DEFAULT: DateStampColor = AMBER

        fun fromRaw(raw: String?): DateStampColor {
            if (raw.isNullOrBlank()) return DEFAULT
            return entries.firstOrNull {
                it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true)
            } ?: DEFAULT
        }
    }
}

/**
 * Formats capture timestamps in the fixed full-year 24-hour CCD camera format:
 * `YYYY/MM/DD  HH:MM` (e.g. `2026/12/29  21:56`).
 */
object DateStampFormatter {
    const val PATTERN = "yyyy/MM/dd  HH:mm"

    fun format(timestampMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val sdf = SimpleDateFormat(PATTERN, Locale.US)
        sdf.timeZone = timeZone
        return sdf.format(Date(timestampMs))
    }
}
