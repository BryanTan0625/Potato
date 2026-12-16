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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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

    val safeMin = min.coerceAtMost(max)
    val safeMax = max.coerceAtLeast(min + 1e-4f)

    fun toNorm(v: Float): Float {
        val clamped = v.coerceIn(safeMin, safeMax)
        return if (logarithmic && safeMin > 0f) {
            (ln(clamped / safeMin) / ln(safeMax / safeMin)).coerceIn(0f, 1f)
        } else {
            ((clamped - safeMin) / (safeMax - safeMin)).coerceIn(0f, 1f)
        }
    }

    fun fromNorm(n: Float): Float {
        val c = n.coerceIn(0f, 1f)
        return if (logarithmic && safeMin > 0f) {
            safeMin * exp(c * ln(safeMax / safeMin))
        } else {
            safeMin + c * (safeMax - safeMin)
        }
    }

    val fullRangePx = with(density) { 300.dp.toPx() }
    var lastHapticBucket by remember { mutableFloatStateOf(Float.NaN) }

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = formatValue(value),
            color = colors.accent,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .padding(bottom = 4.dp)
                .rotateInPlaceWithBounds(uiRotationDegrees),
        )

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .pointerInput(safeMin, safeMax, step, logarithmic) {
                    detectHorizontalDragGestures(
                        onDragStart = {
                            lastHapticBucket = if (step != null && step > 0f) {
                                (currentVal / step).roundToInt().toFloat()
                            } else {
                                (toNorm(currentVal) * 30f).roundToInt().toFloat()
                            }
                        }
                    ) { change, dragAmount ->
                        change.consume()
                        // Dragging scale right decreases value (like rotating a physical dial under a fixed needle)
                        val deltaNorm = -dragAmount / fullRangePx
                        val rawNext = fromNorm(toNorm(currentVal) + deltaNorm)
                        val next = if (step != null && step > 0f) {
                            ((rawNext / step).roundToInt() * step).coerceIn(safeMin, safeMax)
                        } else {
                            rawNext.coerceIn(safeMin, safeMax)
                        }
                        val bucket = if (step != null && step > 0f) {
                            (next / step).roundToInt().toFloat()
                        } else {
                            (toNorm(next) * 30f).roundToInt().toFloat()
                        }
                        if (bucket != lastHapticBucket) {
                            lastHapticBucket = bucket
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        if (abs(next - currentVal) > 1e-4f) {
                            currentCallback(next)
                        }
                    }
                }
                .pointerInput(defaultValue) {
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
            val curNorm = toNorm(value)

            val totalTicks = if (step != null && step > 0f) {
                ((safeMax - safeMin) / step).roundToInt().coerceIn(4, 90)
            } else {
                40
            }

            for (i in 0..totalTicks) {
                val tickVal = if (step != null && step > 0f) {
                    (safeMin + i * step).coerceAtMost(safeMax)
                } else {
                    fromNorm(i.toFloat() / totalTicks)
                }
                val tickNorm = toNorm(tickVal)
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
