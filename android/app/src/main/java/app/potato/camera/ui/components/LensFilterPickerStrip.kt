package app.potato.camera.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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
import app.potato.camera.camera.LensFilterType
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.orientation.rotateInPlaceWithBounds
import app.potato.camera.ui.theme.PotatoTheme

internal const val LENS_FILTER_SCRUB_STEP_DP = 38f

/**
 * Compact optical lens filter selector matching Potato's [RatioPickerStrip] tactile language:
 * - Row 1: 5 filter-type chips (`Off`, `Black`, `White`, `Glare`, `Atmos`) supporting direct tap
 *   and horizontal drag scrubbing. Tapping an already-selected active filter cycles its 3 grades.
 * - Row 2: Compact 3-pill analog strength bar (`1/8 · 1/4 · 1/2` or `1/4 · 1/2 · 1`) shown when
 *   a filter other than [LensFilterType.OFF] is selected.
 */
@Composable
fun LensFilterPickerStrip(
    types: List<LensFilterType>,
    selectedType: LensFilterType,
    selectedStrength: Int,
    onSelectType: (LensFilterType) -> Unit,
    onSelectStrength: (Int) -> Unit,
    onCycleStrength: () -> Unit,
    modifier: Modifier = Modifier,
    uiRotationDegrees: Float = LocalUiRotation.current,
) {
    val colors = PotatoTheme.colors
    val view = LocalView.current
    val density = LocalDensity.current
    val stepPx = with(density) { LENS_FILTER_SCRUB_STEP_DP.dp.toPx() }
    val latestTypes by rememberUpdatedState(types)
    val latestSelected by rememberUpdatedState(selectedType)
    val latestOnSelectType by rememberUpdatedState(onSelectType)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Row 1: Filter type chips with horizontal drag scrub
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(Unit) {
                    var continuousIdx = 0f
                    var lastIdx = 0
                    detectHorizontalDragGestures(
                        onDragStart = {
                            lastIdx = latestTypes.indexOf(latestSelected).coerceAtLeast(0)
                            continuousIdx = lastIdx.toFloat()
                        },
                    ) { change, dragAmount ->
                        change.consume()
                        val list = latestTypes
                        if (list.size <= 1 || dragAmount == 0f) return@detectHorizontalDragGestures
                        continuousIdx = (continuousIdx + dragAmount / stepPx)
                            .coerceIn(0f, (list.size - 1).toFloat())
                        val nextIdx = LensFilterType.clampedIndex(continuousIdx, list.size)
                        if (nextIdx != lastIdx) {
                            lastIdx = nextIdx
                            val nextType = list[nextIdx]
                            val haptic = if (nextType.isDefault) {
                                HapticFeedbackConstants.KEYBOARD_TAP
                            } else {
                                HapticFeedbackConstants.CLOCK_TICK
                            }
                            view.performHapticFeedback(haptic)
                            latestOnSelectType(nextType)
                        }
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            types.forEach { type ->
                val selected = type == selectedType
                val chipShape = RoundedCornerShape(10.dp)
                val borderColor = if (selected) colors.accent else colors.muted.copy(alpha = 0.22f)
                val iconTint = if (selected) colors.accent else colors.muted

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
                            if (selected) {
                                if (type.isActive) {
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    onCycleStrength()
                                }
                            } else {
                                val haptic = if (type.isDefault) {
                                    HapticFeedbackConstants.KEYBOARD_TAP
                                } else {
                                    HapticFeedbackConstants.CLOCK_TICK
                                }
                                view.performHapticFeedback(haptic)
                                onSelectType(type)
                            }
                        }
                        .padding(vertical = 7.dp, horizontal = 3.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Column(
                        modifier = Modifier
                            .rotateInPlaceWithBounds(uiRotationDegrees)
                            .widthIn(min = 44.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        LensFilterGlyph(type = type, tint = iconTint, active = selected)
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = type.shortLabel,
                            color = if (selected) colors.accent else colors.onBackground,
                            fontSize = 10.sp,
                            lineHeight = 12.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            fontFamily = FontFamily.Monospace,
                            softWrap = false,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        // Row 2: 3-grade analog strength selector when an active lens filter is selected
        AnimatedVisibility(
            visible = selectedType.isActive,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (grade in LensFilterType.MIN_STRENGTH..LensFilterType.MAX_STRENGTH) {
                    val isGradeSelected = selectedStrength == grade
                    val pillShape = RoundedCornerShape(8.dp)
                    val label = selectedType.gradeLabel(grade)
                    val tierName = when (grade) {
                        1 -> "Light"
                        2 -> "Medium"
                        else -> "Strong"
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(pillShape)
                            .background(
                                if (isGradeSelected) {
                                    colors.accent.copy(alpha = if (colors.isDark) 0.22f else 0.14f)
                                } else {
                                    colors.surface.copy(alpha = 0.55f)
                                },
                            )
                            .border(
                                width = if (isGradeSelected) 1.25.dp else 1.dp,
                                color = if (isGradeSelected) colors.accent else colors.muted.copy(alpha = 0.22f),
                                shape = pillShape,
                            )
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {
                                if (!isGradeSelected) {
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    onSelectStrength(grade)
                                }
                            }
                            .padding(vertical = 6.dp, horizontal = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Column(
                            modifier = Modifier
                                .rotateInPlaceWithBounds(uiRotationDegrees)
                                .widthIn(min = 48.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = label,
                                color = if (isGradeSelected) colors.accent else colors.onBackground,
                                fontSize = 11.sp,
                                lineHeight = 13.sp,
                                fontWeight = if (isGradeSelected) FontWeight.Bold else FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                                softWrap = false,
                                maxLines = 1,
                            )
                            Text(
                                text = tierName,
                                color = if (isGradeSelected) colors.accent.copy(alpha = 0.85f) else colors.muted,
                                fontSize = 9.sp,
                                lineHeight = 11.sp,
                                fontWeight = FontWeight.Medium,
                                softWrap = false,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Minimal optical glass icon tailored for each [LensFilterType] (20 dp, matching sibling pill icons). */
@Composable
fun LensFilterGlyph(
    type: LensFilterType,
    tint: Color,
    active: Boolean,
    iconSize: Dp = 20.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(iconSize)) {
        val c = center
        val r = size.minDimension * 0.38f
        val stroke = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round)

        when (type) {
            LensFilterType.OFF -> {
                drawCircle(color = tint, radius = r, center = c, style = stroke)
                val d = r * 0.72f
                drawLine(
                    color = tint,
                    start = Offset(c.x - d, c.y + d),
                    end = Offset(c.x + d, c.y - d),
                    strokeWidth = 1.3.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
            LensFilterType.BLACK_MIST -> {
                if (active) {
                    drawCircle(color = tint.copy(alpha = 0.16f), radius = r, center = c)
                }
                drawCircle(color = tint, radius = r, center = c, style = stroke)
                // Black Pro-Mist optical specks + bright center core
                drawCircle(color = tint, radius = 1.5.dp.toPx(), center = c)
                val offsets = listOf(
                    Offset(-r * 0.48f, -r * 0.25f),
                    Offset(r * 0.44f, -r * 0.32f),
                    Offset(-r * 0.28f, r * 0.44f),
                    Offset(r * 0.36f, r * 0.34f),
                )
                offsets.forEach { off ->
                    drawCircle(color = tint.copy(alpha = 0.85f), radius = 0.9.dp.toPx(), center = c + off)
                }
            }
            LensFilterType.WHITE_MIST -> {
                // Soft concentric luminous glow rings
                drawCircle(color = tint.copy(alpha = if (active) 0.28f else 0.16f), radius = r * 1.1f, center = c)
                drawCircle(color = tint.copy(alpha = 0.55f), radius = r * 0.78f, center = c, style = stroke)
                drawCircle(color = tint, radius = r * 0.36f, center = c)
            }
            LensFilterType.GLARE -> {
                // Anamorphic horizontal streak + specular point
                drawLine(
                    color = tint,
                    start = Offset(1.dp.toPx(), c.y),
                    end = Offset(size.width - 1.dp.toPx(), c.y),
                    strokeWidth = 1.5.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = tint.copy(alpha = 0.7f),
                    start = Offset(c.x, c.y - r * 0.65f),
                    end = Offset(c.x, c.y + r * 0.65f),
                    strokeWidth = 1.2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawCircle(color = tint, radius = 2.0.dp.toPx(), center = c)
            }
            LensFilterType.ATMOS -> {
                // Layered horizon mist waves representing 3D depth haze
                val w = size.width
                val y1 = c.y - 3.6.dp.toPx()
                val y2 = c.y
                val y3 = c.y + 3.6.dp.toPx()
                drawLine(
                    color = tint.copy(alpha = 0.45f),
                    start = Offset(w * 0.22f, y1),
                    end = Offset(w * 0.78f, y1),
                    strokeWidth = 1.3.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = tint.copy(alpha = 0.75f),
                    start = Offset(w * 0.14f, y2),
                    end = Offset(w * 0.86f, y2),
                    strokeWidth = 1.4.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = tint,
                    start = Offset(w * 0.20f, y3),
                    end = Offset(w * 0.80f, y3),
                    strokeWidth = 1.6.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}
