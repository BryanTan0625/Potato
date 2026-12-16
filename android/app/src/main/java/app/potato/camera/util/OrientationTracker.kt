package app.potato.camera.util

import kotlin.math.abs

/**
 * Pure orientation snapping and UI rotation mapping helpers.
 *
 * Android's [android.view.OrientationEventListener] reports degrees in `0..359`:
 * - `0°`: upright portrait
 * - `90°`: left edge at top (phone rotated 90° clockwise -> reverse landscape)
 * - `180°`: upside-down portrait
 * - `270°`: right edge at top (phone rotated 90° counter-clockwise -> standard landscape)
 */
object OrientationTracker {

    const val DEFAULT_HYSTERESIS_DEG: Int = 15

    /**
     * Snaps [rawDegrees] (`0..359`) to `{0, 90, 180, 270}` with a dead-zone of
     * [hysteresisDeg] past the `45°` midpoint around [currentSnapped] so tilting near
     * diagonal angles never flickers back and forth.
     */
    fun snapWithHysteresis(
        rawDegrees: Int,
        currentSnapped: Int,
        hysteresisDeg: Int = DEFAULT_HYSTERESIS_DEG,
    ): Int {
        val normalizedRaw = ((rawDegrees % 360) + 360) % 360
        val normalizedCurrent = ((currentSnapped % 360) + 360) % 360
        val dist = angularDistance(normalizedRaw, normalizedCurrent)
        if (dist <= 45 + hysteresisDeg) {
            return normalizedCurrent
        }
        return ((normalizedRaw + 45) / 90 * 90) % 360
    }

    /**
     * Computes the Compose `rotationZ` angle in degrees (`0f`, `+90f`, `-90f`) for in-place
     * UI rotation while the Activity stays portrait-locked:
     * - When [autoRotateEnabled] is `false`, always returns `0f` (portrait).
     * - `0°` -> `0f`
     * - `270°` (right edge up, standard landscape) -> `+90f` (rotate UI clockwise)
     * - `90°` (left edge up, reverse landscape) -> `-90f` (rotate UI counter-clockwise)
     * - `180°` (upside-down) -> ignored (preserves [currentUiRotation])
     */
    fun nextUiRotation(
        currentUiRotation: Float,
        snappedSensorDeg: Int,
        autoRotateEnabled: Boolean,
    ): Float {
        if (!autoRotateEnabled) return 0f
        return when (((snappedSensorDeg % 360) + 360) % 360) {
            0 -> 0f
            90 -> -90f
            270 -> 90f
            else -> currentUiRotation
        }
    }

    /** Shortest circular angular distance between two angles in `[0, 180]`. */
    fun angularDistance(aDeg: Int, bDeg: Int): Int {
        val diff = abs(aDeg - bDeg) % 360
        return if (diff > 180) 360 - diff else diff
    }
}
