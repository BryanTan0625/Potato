package app.potato.camera.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/** Pure formatting helpers for photo viewer timestamps and location labels. */
object PhotoMetadataFormatter {

    /** Fixed 24-hour ISO-like film timestamp (e.g. `2026-12-17 · 23:00`). */
    fun formatShootDateTime(
        epochMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String = formatPattern(epochMillis, "yyyy-MM-dd · HH:mm", timeZone)

    /** ISO date portion (e.g. `2026-12-17`) for narrow layouts such as the landscape side rail. */
    fun formatShootDate(
        epochMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String = formatPattern(epochMillis, "yyyy-MM-dd", timeZone)

    /** 24-hour time portion (e.g. `23:00`) for narrow layouts such as the landscape side rail. */
    fun formatShootTime(
        epochMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String = formatPattern(epochMillis, "HH:mm", timeZone)

    /** Fallback GPS coordinate formatting when offline or reverse geocoding is unavailable. */
    fun formatCoordinates(latitude: Double, longitude: Double): String {
        if (!latitude.isFinite() || !longitude.isFinite()) return "Unknown location"
        val latDir = if (latitude >= 0.0) "N" else "S"
        val lonDir = if (longitude >= 0.0) "E" else "W"
        return String.format(
            Locale.US,
            "%.4f° %s, %.4f° %s",
            abs(latitude),
            latDir,
            abs(longitude),
            lonDir,
        )
    }

    /**
     * Combines the two most specific distinct address components into a concise label
     * such as `"Shibuya, Tokyo"` or `"San Francisco, California"`.
     */
    fun formatPlaceName(
        subLocality: String?,
        locality: String?,
        subAdminArea: String?,
        adminArea: String?,
        countryName: String?,
    ): String? {
        val parts = mutableListOf<String>()
        val candidates = listOf(subLocality, locality, subAdminArea, adminArea, countryName)
        for (raw in candidates) {
            val cleaned = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (parts.none { it.equals(cleaned, ignoreCase = true) }) {
                parts.add(cleaned)
                if (parts.size == 2) break
            }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    private fun formatPattern(epochMillis: Long, pattern: String, timeZone: TimeZone): String {
        val fmt = SimpleDateFormat(pattern, Locale.US)
        fmt.timeZone = timeZone
        return fmt.format(Date(epochMillis))
    }
}
