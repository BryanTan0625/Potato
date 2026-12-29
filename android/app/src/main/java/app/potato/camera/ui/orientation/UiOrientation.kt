package app.potato.camera.ui.orientation

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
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
 * Pure helper computing rotated outer bounds `(outW, outH)` for a child of size `(w, h)`
 * rotated by [degrees] (`-90f..+90f`), clamped to parent `minWidth..maxWidth` × `minHeight..maxHeight`.
 */
internal fun computeRotatedBounds(
    childWidth: Int,
    childHeight: Int,
    degrees: Float,
    minWidth: Int = 0,
    maxWidth: Int = Int.MAX_VALUE,
    minHeight: Int = 0,
    maxHeight: Int = Int.MAX_VALUE,
): Pair<Int, Int> {
    val t = (abs(degrees) / 90f).coerceIn(0f, 1f)
    val rawW = (childWidth + (childHeight - childWidth) * t).roundToInt()
    val rawH = (childHeight + (childWidth - childHeight) * t).roundToInt()
    val clampedW = rawW.coerceIn(minWidth, maxWidth.coerceAtLeast(minWidth))
    val clampedH = rawH.coerceIn(minHeight, maxHeight.coerceAtLeast(minHeight))
    return clampedW to clampedH
}

/**
 * Rotates a composable visually around its center by [degrees] while interpolating its measured
 * layout bounds between `(w, h)` at `0°` and `(h, w)` at `±90°`.
 *
 * At `±90°`, swaps parent `maxWidth`/`maxHeight` constraints when measuring the child so wide
 * rotated text is not artificially crushed by a narrow portrait slot width, and clamps reported
 * layout bounds strictly inside the parent's constraints so sibling rows never overflow or clip.
 */
fun Modifier.rotateInPlaceWithBounds(degrees: Float): Modifier = this.layout { measurable, constraints ->
    val isLandscapeAngle = abs(degrees) > 45f
    val childConstraints = if (isLandscapeAngle) {
        Constraints(
            minWidth = 0,
            maxWidth = constraints.maxHeight,
            minHeight = 0,
            maxHeight = constraints.maxWidth,
        )
    } else {
        constraints.copy(minWidth = 0, minHeight = 0)
    }
    val placeable = measurable.measure(childConstraints)
    val (outW, outH) = computeRotatedBounds(
        childWidth = placeable.width,
        childHeight = placeable.height,
        degrees = degrees,
        minWidth = constraints.minWidth,
        maxWidth = constraints.maxWidth,
        minHeight = constraints.minHeight,
        maxHeight = constraints.maxHeight,
    )
    layout(outW, outH) {
        val x = (outW - placeable.width) / 2
        val y = (outH - placeable.height) / 2
        placeable.placeWithLayer(x, y) {
            rotationZ = degrees
        }
    }
}
