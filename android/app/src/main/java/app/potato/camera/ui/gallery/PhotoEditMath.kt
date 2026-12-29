package app.potato.camera.ui.gallery

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Active post-shot edit tool locked by the single-hold axis-lock gesture in [PhotoViewerScreen].
 */
enum class ViewerEditTool {
    EXPOSURE,
    WHITE_BALANCE,
}

/**
 * Pure JVM-testable math and formatting helpers for post-shot Exposure (EV) and White Balance (WB)
 * editing, axis-lock disambiguation, and orientation-aware drag projection.
 */
object PhotoEditMath {
    const val MIN_EV = -2.0f
    const val MAX_EV = 2.0f
    const val EV_ZERO_MAGNETIC_HALF = 0.14f

    const val MIN_WB = -100f
    const val MAX_WB = 100f
    const val WB_STEP = 5f
    const val WB_ZERO_MAGNETIC_HALF = 7.0f

    /**
     * Clamps [continuousEv] to `[-2.0, +2.0]`, snaps to `0.0` within the `±0.14` magnetic zero
     * detent, and otherwise rounds to the nearest 1/3-stop increment.
     */
    fun snapEvWithDetent(continuousEv: Float): Float {
        if (continuousEv.isNaN()) return 0f
        val clamped = continuousEv.coerceIn(MIN_EV, MAX_EV)
        if (abs(clamped) <= EV_ZERO_MAGNETIC_HALF) return 0f
        val snapped = ((clamped * 3f).roundToInt() / 3f).coerceIn(MIN_EV, MAX_EV)
        return if (abs(snapped) < 1e-4f) 0f else snapped
    }

    /**
     * Clamps [continuousWb] to `[-100, +100]`, snaps to `0` within the `±7.0` magnetic zero
     * detent, and otherwise rounds to the nearest 5-unit step.
     */
    fun snapWbWithDetent(continuousWb: Float): Float {
        if (continuousWb.isNaN()) return 0f
        val clamped = continuousWb.coerceIn(MIN_WB, MAX_WB)
        if (abs(clamped) <= WB_ZERO_MAGNETIC_HALF) return 0f
        val snapped = ((clamped / WB_STEP).roundToInt() * WB_STEP).coerceIn(MIN_WB, MAX_WB)
        return if (abs(snapped) < 1e-4f) 0f else snapped
    }

    /**
     * Projects screen-space pointer deltas `(dx, dy)` into UI-aligned `(uiRight, uiUp)` deltas
     * taking in-place [uiRotationDegrees] into account:
     * - `0°` (portrait): `uiRight = +dx`, `uiUp = -dy`
     * - `+90°` (CW landscape): `uiRight = +dy`, `uiUp = +dx`
     * - `-90°` (CCW landscape): `uiRight = -dy`, `uiUp = -dx`
     */
    fun projectDragToUiAxes(
        dx: Float,
        dy: Float,
        uiRotationDegrees: Float,
    ): Pair<Float, Float> {
        val rad = uiRotationDegrees.toDouble() * (PI / 180.0)
        val c = cos(rad).let { if (abs(it) < 1e-6) 0.0 else it }
        val s = sin(rad).let { if (abs(it) < 1e-6) 0.0 else it }
        val uiRight = (dx * c + dy * s).toFloat()
        val uiUp = (dx * s - dy * c).toFloat()
        val cleanRight = if (uiRight == 0f) 0f else uiRight
        val cleanUp = if (uiUp == 0f) 0f else uiUp
        return cleanRight to cleanUp
    }

    /**
     * Resolves which edit axis to lock based on accumulated UI-space drag from the hold anchor.
     * Returns `null` while total Euclidean travel is below [thresholdPx]; once at or above
     * [thresholdPx], returns [ViewerEditTool.WHITE_BALANCE] when
     * `abs(totalUiRight) >= abs(totalUiUp)` and [ViewerEditTool.EXPOSURE] otherwise.
     */
    fun resolveAxisLock(
        totalUiRight: Float,
        totalUiUp: Float,
        thresholdPx: Float,
    ): ViewerEditTool? {
        val distance = hypot(totalUiRight.toDouble(), totalUiUp.toDouble()).toFloat()
        if (distance < thresholdPx) return null
        return if (abs(totalUiRight) >= abs(totalUiUp)) {
            ViewerEditTool.WHITE_BALANCE
        } else {
            ViewerEditTool.EXPOSURE
        }
    }

    /** Formats EV for compact metadata readouts (e.g. `"EV 0.0"`, `"EV +0.7"`, `"EV -1.3"`). */
    fun formatEvLabel(ev: Float): String =
        if (abs(ev) < 0.05f) "EV 0.0" else "EV %+.1f".format(Locale.US, ev)

    /** Formats White Balance for compact metadata readouts (e.g. `"WB 0"`, `"WB -25"`, `"WB +35"`). */
    fun formatWbLabel(wb: Float): String {
        val rounded = wb.roundToInt()
        return when {
            abs(wb) < 0.5f || rounded == 0 -> "WB 0"
            rounded > 0 -> "WB +$rounded"
            else -> "WB $rounded"
        }
    }
}
