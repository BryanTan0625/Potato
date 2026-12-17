package app.potato.camera.ui.orientation

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Smoothly animated in-place UI rotation angle in degrees (`-90f..+90f`) matching the device's
 * physical orientation while the Activity remains portrait-locked.
 */
val LocalUiRotation = compositionLocalOf { 0f }

/**
 * Discrete target UI rotation angle in degrees (`0f`, `+90f`, or `-90f`).
 * Useful for switching portrait vs landscape chrome without flickering through `0f` during a
 * `+90° <-> -90°` flip.
 */
val LocalUiTargetRotation = compositionLocalOf { 0f }

/**
 * Rotates a composable visually around its center by [degrees] while interpolating its measured
 * layout bounds between `(w, h)` at `0°` and `(h, w)` at `±90°`.
 *
 * At `0°`, measured bounds are identical to the unrotated child. At `±90°`, rectangular controls
 * (such as pills, film boxes, and numeric readouts) expand vertically and narrow horizontally so
 * they never clip or overlap adjacent elements while preserving rotated touch hit-testing.
 */
fun Modifier.rotateInPlaceWithBounds(degrees: Float): Modifier = this.layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val t = (abs(degrees) / 90f).coerceIn(0f, 1f)
    val outW = (placeable.width + (placeable.height - placeable.width) * t).roundToInt()
    val outH = (placeable.height + (placeable.width - placeable.height) * t).roundToInt()
    layout(outW, outH) {
        val x = (outW - placeable.width) / 2
        val y = (outH - placeable.height) / 2
        placeable.placeWithLayer(x, y) {
            rotationZ = degrees
        }
    }
}
