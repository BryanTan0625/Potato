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
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.camera.PhotoRatio
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.orientation.rotateInPlaceWithBounds
import app.potato.camera.ui.theme.PotatoTheme
import kotlin.math.roundToInt

internal const val RATIO_SCRUB_STEP_DP = 38f

/**
 * Clamps a continuous drag accumulator (in item-step units) to a valid index in `0 until count`.
 */
internal fun clampedRatioIndex(continuousIndex: Float, count: Int): Int {
    if (count <= 0) return 0
    return continuousIndex.roundToInt().coerceIn(0, count - 1)
}

/**
 * Single-row visual selector for Potato's 5 classic analog film aspect ratios (`1:1`, `7:6`,
 * `5:4`, `4:3`, `3:2`). Each chip displays a proportional frame outline, ratio readout, and
 * classic film format tag (`6×6`, `6×7`, `4×5`, `645`, `35mm`). Supports direct tap and
 * horizontal drag scrubbing across the row.
 */
@Composable
fun RatioPickerStrip(
    ratios: List<PhotoRatio>,
    selectedRatio: PhotoRatio,
    onSelect: (PhotoRatio) -> Unit,
    modifier: Modifier = Modifier,
    uiRotationDegrees: Float = LocalUiRotation.current,
) {
    val colors = PotatoTheme.colors
    val view = LocalView.current
    val density = LocalDensity.current
    val stepPx = with(density) { RATIO_SCRUB_STEP_DP.dp.toPx() }
    val latestRatios by rememberUpdatedState(ratios)
    val latestSelected by rememberUpdatedState(selectedRatio)
    val latestOnSelect by rememberUpdatedState(onSelect)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 2.dp)
            .pointerInput(Unit) {
                var continuousIdx = 0f
                var lastIdx = 0
                detectHorizontalDragGestures(
                    onDragStart = {
                        lastIdx = latestRatios.indexOf(latestSelected).coerceAtLeast(0)
                        continuousIdx = lastIdx.toFloat()
                    }
                ) { change, dragAmount ->
                    change.consume()
                    val list = latestRatios
                    if (list.size <= 1 || dragAmount == 0f) return@detectHorizontalDragGestures
                    // Direct tracking: dragging right moves toward wider ratios (3:2), left toward 1:1
                    continuousIdx = (continuousIdx + dragAmount / stepPx).coerceIn(0f, (list.size - 1).toFloat())
                    val nextIdx = clampedRatioIndex(continuousIdx, list.size)
                    if (nextIdx != lastIdx) {
                        lastIdx = nextIdx
                        val nextRatio = list[nextIdx]
                        val haptic = if (nextRatio.isDefault) {
                            HapticFeedbackConstants.KEYBOARD_TAP
                        } else {
                            HapticFeedbackConstants.CLOCK_TICK
                        }
                        view.performHapticFeedback(haptic)
                        latestOnSelect(nextRatio)
                    }
                }
            },
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ratios.forEach { ratio ->
            val selected = ratio == selectedRatio
            val chipShape = RoundedCornerShape(10.dp)
            val borderColor = if (selected) colors.accent else colors.muted.copy(alpha = 0.22f)
            val frameTint = if (selected) colors.accent else colors.muted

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
                        if (!selected) {
                            val haptic = if (ratio.isDefault) {
                                HapticFeedbackConstants.KEYBOARD_TAP
                            } else {
                                HapticFeedbackConstants.CLOCK_TICK
                            }
                            view.performHapticFeedback(haptic)
                            onSelect(ratio)
                        }
                    }
                    .padding(vertical = 7.dp, horizontal = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Column(
                    modifier = Modifier
                        .rotateInPlaceWithBounds(uiRotationDegrees)
                        .widthIn(min = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Miniature proportional film frame outline (constant 13dp height, width scales 1:1 .. 3:2)
                    Canvas(modifier = Modifier.size(width = 24.dp, height = 16.dp)) {
                        val iconH = 13.dp.toPx()
                        val iconW = (iconH * ratio.longOverShort).coerceAtMost(size.width - 2.dp.toPx())
                        val left = (size.width - iconW) * 0.5f
                        val top = (size.height - iconH) * 0.5f
                        val corner = CornerRadius(2.dp.toPx())
                        if (selected) {
                            drawRoundRect(
                                color = colors.accent.copy(alpha = 0.16f),
                                topLeft = Offset(left, top),
                                size = Size(iconW, iconH),
                                cornerRadius = corner,
                                style = Fill,
                            )
                        }
                        drawRoundRect(
                            color = frameTint,
                            topLeft = Offset(left, top),
                            size = Size(iconW, iconH),
                            cornerRadius = corner,
                            style = Stroke(width = if (selected) 1.6.dp.toPx() else 1.2.dp.toPx()),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = ratio.label,
                        color = if (selected) colors.accent else colors.onBackground,
                        fontSize = 12.sp,
                        lineHeight = 14.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        fontFamily = FontFamily.Monospace,
                        softWrap = false,
                        maxLines = 1,
                    )
                    Text(
                        text = ratio.formatTag,
                        color = if (selected) colors.accent.copy(alpha = 0.85f) else colors.muted,
                        fontSize = 9.sp,
                        lineHeight = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        softWrap = false,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
