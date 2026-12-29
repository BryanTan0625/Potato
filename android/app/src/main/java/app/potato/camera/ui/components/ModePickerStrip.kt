package app.potato.camera.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.camera.CaptureMode
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.orientation.rotateInPlaceWithBounds
import app.potato.camera.ui.theme.PotatoTheme

internal const val MODE_SCRUB_STEP_DP = 54f

/**
 * Compact 3-chip floating mode switcher (`Normal | Double | Live`) matching [RatioPickerStrip].
 * Supports direct tap (selects mode & invokes [onSelect]) and horizontal drag scrubbing.
 */
@Composable
fun ModePickerStrip(
    modes: List<CaptureMode>,
    selectedMode: CaptureMode,
    onSelect: (CaptureMode) -> Unit,
    onScrubSelect: (CaptureMode) -> Unit = onSelect,
    modifier: Modifier = Modifier,
    uiRotationDegrees: Float = LocalUiRotation.current,
) {
    val colors = PotatoTheme.colors
    val view = LocalView.current
    val density = LocalDensity.current
    val stepPx = with(density) { MODE_SCRUB_STEP_DP.dp.toPx() }
    val latestModes by rememberUpdatedState(modes)
    val latestSelected by rememberUpdatedState(selectedMode)
    val latestOnScrubSelect by rememberUpdatedState(onScrubSelect)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 2.dp)
            .pointerInput(Unit) {
                var continuousIdx = 0f
                var lastIdx = 0
                detectHorizontalDragGestures(
                    onDragStart = {
                        lastIdx = latestModes.indexOf(latestSelected).coerceAtLeast(0)
                        continuousIdx = lastIdx.toFloat()
                    }
                ) { change, dragAmount ->
                    change.consume()
                    val list = latestModes
                    if (list.size <= 1 || dragAmount == 0f) return@detectHorizontalDragGestures
                    continuousIdx = (continuousIdx + dragAmount / stepPx).coerceIn(0f, (list.size - 1).toFloat())
                    val nextIdx = CaptureMode.clampedIndex(continuousIdx, list.size)
                    if (nextIdx != lastIdx) {
                        lastIdx = nextIdx
                        val nextMode = list[nextIdx]
                        val haptic = if (nextMode.isDefault) {
                            HapticFeedbackConstants.KEYBOARD_TAP
                        } else {
                            HapticFeedbackConstants.CLOCK_TICK
                        }
                        view.performHapticFeedback(haptic)
                        latestOnScrubSelect(nextMode)
                    }
                }
            },
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        modes.forEach { mode ->
            val selected = mode == selectedMode
            val chipShape = RoundedCornerShape(10.dp)
            val borderColor = if (selected) colors.accent else colors.muted.copy(alpha = 0.22f)
            val iconTint = if (selected) colors.accent else colors.onBackground

            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(chipShape)
                    .background(if (selected) colors.surface else Color.Transparent)
                    .border(
                        width = if (selected) 1.5.dp else 1.dp,
                        color = borderColor,
                        shape = chipShape,
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        val haptic = if (mode.isDefault) {
                            HapticFeedbackConstants.KEYBOARD_TAP
                        } else {
                            HapticFeedbackConstants.CLOCK_TICK
                        }
                        view.performHapticFeedback(haptic)
                        onSelect(mode)
                    }
                    .padding(vertical = 8.dp, horizontal = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Column(
                    modifier = Modifier
                        .rotateInPlaceWithBounds(uiRotationDegrees)
                        .widthIn(min = 52.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CaptureModeIcon(mode = mode, tint = iconTint, active = selected)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = mode.label,
                        color = if (selected) colors.accent else colors.onBackground,
                        fontSize = 11.sp,
                        lineHeight = 13.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        fontFamily = FontFamily.Monospace,
                        softWrap = false,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** Dispatches the crisp 20 dp geometric icon for [mode]. */
@Composable
fun CaptureModeIcon(
    mode: CaptureMode,
    tint: Color,
    active: Boolean,
    size: Dp = 20.dp,
    modifier: Modifier = Modifier,
) {
    when (mode) {
        CaptureMode.NORMAL -> NormalModeIcon(tint = tint, size = size, modifier = modifier)
        CaptureMode.DOUBLE_EXPOSURE -> DoubleExposureIcon(tint = tint, active = active, size = size, modifier = modifier)
        CaptureMode.LIVE_PHOTO -> LivePhotoIcon(tint = tint, size = size, modifier = modifier)
    }
}

/** Minimal geometric single-frame viewfinder icon for Normal photo mode (20 dp). */
@Composable
fun NormalModeIcon(
    tint: Color,
    size: Dp = 20.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val inset = 2.4.dp.toPx()
        val frameW = this.size.width - inset * 2f
        val frameH = this.size.height - inset * 2f
        drawRoundRect(
            color = tint,
            topLeft = Offset(inset, inset),
            size = Size(frameW, frameH),
            cornerRadius = CornerRadius(3.5.dp.toPx()),
            style = Stroke(width = 1.6.dp.toPx()),
        )
        drawCircle(
            color = tint,
            radius = this.size.minDimension * 0.16f,
            center = Offset(this.size.width * 0.5f, this.size.height * 0.5f),
            style = Stroke(width = 1.45.dp.toPx()),
        )
    }
}

/** Classic overlapping twin-frame Double Exposure icon (20 dp). */
@Composable
fun DoubleExposureIcon(
    tint: Color,
    active: Boolean,
    size: Dp = 20.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension / 20.dp.toPx()
        val frameSize = Size(11.dp.toPx() * s, 11.dp.toPx() * s)
        val corner = CornerRadius(2.4.dp.toPx() * s)
        val backTopLeft = Offset(2.0.dp.toPx() * s, 2.2.dp.toPx() * s)
        val frontTopLeft = Offset(7.0.dp.toPx() * s, 6.8.dp.toPx() * s)

        drawRoundRect(
            color = tint.copy(alpha = if (active) 0.92f else 0.72f),
            topLeft = backTopLeft,
            size = frameSize,
            cornerRadius = corner,
            style = Stroke(width = 1.5.dp.toPx() * s),
        )

        if (active) {
            val ovLeft = frontTopLeft.x
            val ovTop = frontTopLeft.y
            val ovRight = backTopLeft.x + frameSize.width
            val ovBottom = backTopLeft.y + frameSize.height
            if (ovRight > ovLeft && ovBottom > ovTop) {
                drawRoundRect(
                    color = tint.copy(alpha = 0.22f),
                    topLeft = Offset(ovLeft, ovTop),
                    size = Size(ovRight - ovLeft, ovBottom - ovTop),
                    cornerRadius = CornerRadius(1.2.dp.toPx() * s),
                )
            }
        }

        drawRoundRect(
            color = tint,
            topLeft = frontTopLeft,
            size = frameSize,
            cornerRadius = corner,
            style = Stroke(width = 1.6.dp.toPx() * s),
        )
    }
}

/** Classic concentric dotted-ring Live Photo icon (Apple / Dazz Cam style). */
@Composable
fun LivePhotoIcon(
    tint: Color,
    size: Dp = 20.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val center = Offset(this.size.width * 0.5f, this.size.height * 0.5f)
        val minDim = this.size.minDimension
        val s = minDim / 20.dp.toPx()

        // Outer dashed / dotted motion ring
        drawCircle(
            color = tint,
            radius = minDim * 0.42f,
            center = center,
            style = Stroke(
                width = 1.45.dp.toPx() * s,
                cap = StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(
                    floatArrayOf(2.0.dp.toPx() * s, 3.0.dp.toPx() * s),
                    0f,
                ),
            ),
        )
        // Middle solid ring
        drawCircle(
            color = tint,
            radius = minDim * 0.25f,
            center = center,
            style = Stroke(width = 1.45.dp.toPx() * s),
        )
        // Inner core dot
        drawCircle(
            color = tint,
            radius = minDim * 0.085f,
            center = center,
        )
    }
}
