package app.potato.camera.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.orientation.rotateInPlaceWithBounds
import app.potato.camera.ui.theme.PotatoTheme
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

internal const val RULER_FULL_RANGE_DP = 300f

/**
 * Shared scale math for horizontal ruler scrubbing (used by both [RulerWheel] and pill hold-and-drag).
 * Supports stepped linear scales (EV) and smooth logarithmic scales (Zoom).
 */
internal data class RulerScale(
    val min: Float,
    val max: Float,
    val step: Float? = null,
    val logarithmic: Boolean = false,
    val defaultValue: Float? = null,
) {
    val safeMin: Float = min.coerceAtMost(max)
    val safeMax: Float = max.coerceAtLeast(min + 1e-4f)
    val isValid: Boolean = max > min

    fun toNorm(v: Float): Float {
        val safe = if (v.isFinite()) v else (defaultValue ?: safeMin)
        val clamped = safe.coerceIn(safeMin, safeMax)
        return if (logarithmic && safeMin > 0f) {
            (ln(clamped / safeMin) / ln(safeMax / safeMin)).coerceIn(0f, 1f)
        } else {
            ((clamped - safeMin) / (safeMax - safeMin)).coerceIn(0f, 1f)
        }
    }

    fun fromNorm(n: Float): Float {
        val c = if (n.isFinite()) n.coerceIn(0f, 1f) else 0f
        return if (logarithmic && safeMin > 0f) {
            safeMin * exp(c * ln(safeMax / safeMin))
        } else {
            safeMin + c * (safeMax - safeMin)
        }
    }

    fun snap(raw: Float): Float {
        val safe = if (raw.isFinite()) raw else (defaultValue ?: safeMin)
        return if (step != null && step > 0f) {
            ((safe / step).roundToInt() * step).coerceIn(safeMin, safeMax)
        } else {
            safe.coerceIn(safeMin, safeMax)
        }
    }

    fun hapticBucket(v: Float): Int =
        if (step != null && step > 0f) {
            (v / step).roundToInt()
        } else {
            (toNorm(v) * 30f).roundToInt()
        }

    /**
     * Returns true when a drag step lands on or crosses [defaultValue] (e.g. `0.0 EV` or `1.0×`),
     * without re-firing while already sitting at [defaultValue].
     */
    fun crossedDefault(prev: Float, next: Float): Boolean {
        val def = defaultValue ?: return false
        val eps = if (step != null && step > 0f) step * 0.25f else 1e-4f
        if (abs(prev - def) <= eps) return false
        if (abs(next - def) <= eps) return true
        return (prev < def && next > def) || (prev > def && next < def)
    }
}

/**
 * Tactile horizontal ruler wheel with center needle, tick marks, and haptic ticks.
 * Supports stepped values (like EV in 1/3-stop detents) or smooth logarithmic values (like Zoom).
 */
@Composable
fun RulerWheel(
    value: Float,
    min: Float,
    max: Float,
    onValueChange: (Float) -> Unit,
    formatValue: (Float) -> String,
    modifier: Modifier = Modifier,
    /** If non-null, snaps to multiples of [step] with haptic ticks per detent. */
    step: Float? = null,
    /** Logarithmic scale makes zoom feel uniform across 0.5x..1x..5x..10x. */
    logarithmic: Boolean = false,
    /** Double-tap resets to [defaultValue] when provided. */
    defaultValue: Float? = null,
    /** Optional tick cadence for major ticks (e.g. `5` draws a major tick every 5 steps). */
    majorEvery: Int? = null,
    /** In-place UI rotation in degrees for the numeric readout label. */
    uiRotationDegrees: Float = LocalUiRotation.current,
) {
    val colors = PotatoTheme.colors
    val view = LocalView.current
    val density = LocalDensity.current
    val currentVal by rememberUpdatedState(value)
    val currentCallback by rememberUpdatedState(onValueChange)

    val scale = remember(min, max, step, logarithmic, defaultValue) {
        RulerScale(
            min = min,
            max = max,
            step = step,
            logarithmic = logarithmic,
            defaultValue = defaultValue,
        )
    }
    val safeMin = scale.safeMin
    val safeMax = scale.safeMax

    val fullRangePx = with(density) { RULER_FULL_RANGE_DP.dp.toPx() }

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = formatValue(value),
            color = colors.accent,
            fontSize = 13.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
            softWrap = false,
            maxLines = 1,
            modifier = Modifier
                .padding(bottom = 4.dp)
                .rotateInPlaceWithBounds(uiRotationDegrees),
        )

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .pointerInput(scale) {
                    var continuousNorm = 0f
                    var lastDragVal = 0f
                    var lastHapticBucket = Int.MIN_VALUE
                    detectHorizontalDragGestures(
                        onDragStart = {
                            continuousNorm = scale.toNorm(currentVal)
                            lastDragVal = currentVal
                            lastHapticBucket = scale.hapticBucket(currentVal)
                        }
                    ) { change, dragAmount ->
                        change.consume()
                        if (!scale.isValid) return@detectHorizontalDragGestures
                        // Dragging scale right decreases value (like rotating a physical dial under a fixed needle)
                        continuousNorm = (continuousNorm - dragAmount / fullRangePx).coerceIn(0f, 1f)
                        val next = scale.snap(scale.fromNorm(continuousNorm))
                        val bucket = scale.hapticBucket(next)
                        if (scale.crossedDefault(lastDragVal, next)) {
                            lastHapticBucket = bucket
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        } else if (bucket != lastHapticBucket) {
                            lastHapticBucket = bucket
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        if (abs(next - lastDragVal) > 1e-4f) {
                            lastDragVal = next
                            currentCallback(next)
                        }
                    }
                }
                .pointerInput(scale) {
                    if (defaultValue != null) {
                        detectTapGestures(onDoubleTap = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            currentCallback(defaultValue.coerceIn(safeMin, safeMax))
                        })
                    }
                }
        ) {
            val centerX = size.width / 2f
            val midY = size.height / 2f
            val curNorm = scale.toNorm(value)

            val totalTicks = if (step != null && step > 0f) {
                ((safeMax - safeMin) / step).roundToInt().coerceIn(4, 90)
            } else {
                40
            }

            for (i in 0..totalTicks) {
                val tickVal = if (step != null && step > 0f) {
                    (safeMin + i * step).coerceAtMost(safeMax)
                } else {
                    scale.fromNorm(i.toFloat() / totalTicks)
                }
                val tickNorm = scale.toNorm(tickVal)
                val x = centerX + (tickNorm - curNorm) * fullRangePx
                if (x < 12.dp.toPx() || x > size.width - 12.dp.toPx()) continue

                val distRatio = (abs(x - centerX) / (size.width * 0.46f)).coerceIn(0f, 1f)
                val alpha = (1f - distRatio * 0.8f).coerceIn(0.15f, 1f)

                val isZero = step != null && abs(tickVal) < step * 0.25f
                val isMajor = when {
                    isZero -> true
                    majorEvery != null && majorEvery > 0 -> i % majorEvery == 0
                    step != null -> abs(tickVal - tickVal.roundToInt()) < 0.04f
                    else -> i % 5 == 0
                }

                val tickHalfH = when {
                    isZero -> 13.dp.toPx()
                    isMajor -> 10.dp.toPx()
                    else -> 6.dp.toPx()
                }
                val color = if (isZero) colors.onBackground.copy(alpha = alpha) else colors.muted.copy(alpha = alpha)
                val stroke = if (isMajor) 2.dp.toPx() else 1.2.dp.toPx()

                drawLine(
                    color = color,
                    start = Offset(x, midY - tickHalfH),
                    end = Offset(x, midY + tickHalfH),
                    strokeWidth = stroke,
                )
            }

            // Fixed center indicator needle
            drawLine(
                color = colors.accent,
                start = Offset(centerX, midY - 16.dp.toPx()),
                end = Offset(centerX, midY + 16.dp.toPx()),
                strokeWidth = 2.5.dp.toPx(),
            )
        }
    }
}
