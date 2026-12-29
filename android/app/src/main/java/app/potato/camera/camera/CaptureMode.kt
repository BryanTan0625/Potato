package app.potato.camera.camera

import kotlin.math.roundToInt

/**
 * Primary camera capture mode selected via the leftmost mode switcher (`Mode | Timer | EV | Zoom | Ratio`).
 * Always resets to [NORMAL] on fresh app launch so users never accidentally shoot double exposures or live clips.
 */
enum class CaptureMode(
    val label: String,
    val shortLabel: String,
) {
    NORMAL("Normal", "STD"),
    DOUBLE_EXPOSURE("Double", "2×"),
    LIVE_PHOTO("Live", "LIVE");

    val isDefault: Boolean get() = this == NORMAL

    companion object {
        val DEFAULT: CaptureMode = NORMAL

        fun fromRaw(raw: String?): CaptureMode {
            if (raw.isNullOrBlank()) return DEFAULT
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: DEFAULT
        }

        /** Clamps a continuous horizontal drag accumulator to a valid mode index in `0 until count`. */
        fun clampedIndex(continuousIndex: Float, count: Int = entries.size): Int {
            if (count <= 0) return 0
            return continuousIndex.roundToInt().coerceIn(0, count - 1)
        }
    }
}
