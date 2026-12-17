package app.potato.camera.camera

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Classic analog film aspect ratios supported by Potato, ordered smoothly from square (`1:1`)
 * to 35mm (`3:2`). Ratios are orientation-aware (`longSide : shortSide`): holding the phone
 * vertically frames vertically, and turning sideways frames horizontally.
 */
enum class PhotoRatio(
    val label: String,
    val formatTag: String,
    val longSide: Int,
    val shortSide: Int,
) {
    RATIO_1_1("1:1", "6×6", 1, 1),
    RATIO_7_6("7:6", "6×7", 7, 6),
    RATIO_5_4("5:4", "4×5", 5, 4),
    RATIO_4_3("4:3", "645", 4, 3),
    RATIO_3_2("3:2", "35mm", 3, 2);

    /** Long-edge divided by short-edge (`>= 1.0`), passed to Rust `potato-core` and MiDaS depth crop. */
    val longOverShort: Float get() = longSide.toFloat() / shortSide.toFloat()

    /** Portrait viewfinder width-over-height ratio (`<= 1.0`, e.g. `0.75` for 4:3, `0.667` for 3:2). */
    val portraitAspect: Float get() = shortSide.toFloat() / longSide.toFloat()

    val isDefault: Boolean get() = this == DEFAULT

    companion object {
        val DEFAULT: PhotoRatio = RATIO_4_3

        fun fromRaw(raw: String?): PhotoRatio =
            raw?.let { name -> entries.firstOrNull { it.name == name } } ?: DEFAULT
    }
}

/**
 * Computes the largest centered rectangle of aspect ratio `aspect = width / height` that fits
 * cleanly inside `(maxW, maxH)`. Shared between Compose viewfinder layout and OpenGL viewport math
 * so the live preview, 3×3 grid, and tap-to-focus bounds align to the single pixel.
 */
fun fitAspectRect(maxW: Float, maxH: Float, aspect: Float): Pair<Float, Float> {
    if (maxW <= 0f || maxH <= 0f || aspect <= 0f) return 0f to 0f
    return if (maxW / maxH > aspect) {
        (maxH * aspect) to maxH
    } else {
        maxW to (maxW / aspect)
    }
}

/**
 * Computes normalized `(scaleX, scaleY)` in `(0..1]` to center-crop a camera texture of aspect
 * `sourceAspect` (`width / height`) into a viewfinder of aspect `viewAspect` with zero stretching.
 */
fun computeCenterCropScale(viewAspect: Float, sourceAspect: Float): Pair<Float, Float> {
    if (viewAspect <= 0f || sourceAspect <= 0f) return 1f to 1f
    if (abs(viewAspect - sourceAspect) / sourceAspect < 1e-4f) return 1f to 1f
    return if (viewAspect > sourceAspect) {
        // View is wider/shorter than native sensor -> keep full width, crop top & bottom
        1f to (sourceAspect / viewAspect).coerceIn(0.05f, 1f)
    } else {
        // View is narrower/taller than native sensor -> keep full height, crop left & right
        (viewAspect / sourceAspect).coerceIn(0.05f, 1f) to 1f
    }
}

/**
 * Maps a normalized tap point `(normX, normY)` in `[0..1]` inside the cropped live viewfinder
 * back to normalized `[0..1]` coordinates on the full native camera preview stream.
 */
fun mapViewfinderTapToSource(
    normX: Float,
    normY: Float,
    viewAspect: Float,
    sourceAspect: Float,
): Pair<Float, Float> {
    val (sx, sy) = computeCenterCropScale(viewAspect, sourceAspect)
    val mappedX = ((normX - 0.5f) * sx + 0.5f).coerceIn(0f, 1f)
    val mappedY = ((normY - 0.5f) * sy + 0.5f).coerceIn(0f, 1f)
    return mappedX to mappedY
}

/**
 * Computes centered pixel crop bounds `(x0, y0, cropW, cropH)` for an upright image of size
 * `(width, height)` matching `targetLongOverShort` (`>= 1.0`, orientation-aware).
 */
fun computeUprightCropRect(
    width: Int,
    height: Int,
    targetLongOverShort: Float?,
): IntArray {
    if (targetLongOverShort == null || !targetLongOverShort.isFinite() || targetLongOverShort <= 0f || width <= 0 || height <= 0) {
        return intArrayOf(0, 0, width.coerceAtLeast(0), height.coerceAtLeast(0))
    }
    val longOverShort = targetLongOverShort.coerceAtLeast(1f)
    val targetWOverH = if (width >= height) longOverShort else 1f / longOverShort
    val curWOverH = width.toFloat() / height.toFloat()
    if (abs(curWOverH - targetWOverH) / targetWOverH < 0.005f) {
        return intArrayOf(0, 0, width, height)
    }
    val cw: Int
    val ch: Int
    if (curWOverH > targetWOverH) {
        ch = height
        cw = (height * targetWOverH).roundToInt().coerceIn(1, width)
    } else {
        cw = width
        ch = (width / targetWOverH).roundToInt().coerceIn(1, height)
    }
    val x0 = (width - cw) / 2
    val y0 = (height - ch) / 2
    return intArrayOf(x0, y0, cw, ch)
}
