package app.potato.camera.ui.components

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.ui.gallery.ViewerEditTool
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.orientation.rotateInPlaceWithBounds
import app.potato.camera.ui.theme.PotatoTheme
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private val WbCoolDark = Color(0xFF60B3FF)
private val WbCoolLight = Color(0xFF1E73BE)
private val WbWarmDark = Color(0xFFF5A542)
private val WbWarmLight = Color(0xFFC47D16)

/**
 * Unified frosted-glass bottom-right quarter-disc roulette overlaid while the user presses and
 * drags to adjust either Exposure (`-2.0 .. +2.0` EV in 1/3-stop clicks) or White Balance
 * (`-100 .. +100` in 5-unit clicks).
 *
 * Strictly anchored and clipped to the rendered photo's exact display bounds (never spilling
 * into the surrounding letterbox background). Uses a real GPU-blurred copy of the active photo
 * on Android 12+ (with a smooth smoked-glass shader fallback on API 29–30), fine radial ticks
 * along the specular glass rim, a glowing fixed `225°` index marker, and the readout nested
 * calmly inside the corner hub.
 */
@Composable
fun ExposureRouletteOverlay(
    visible: Boolean,
    ev: Float,
    modifier: Modifier = Modifier,
    tool: ViewerEditTool = ViewerEditTool.EXPOSURE,
    wb: Float = 0f,
    backdropBitmap: Bitmap? = null,
    backdropTick: Int = 0,
    backdropHorizontalPadding: Dp = 8.dp,
    uiRotationDegrees: Float = LocalUiRotation.current,
) {
    val colors = PotatoTheme.colors
    val isDark = colors.isDark
    val density = LocalDensity.current

    val progress by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (visible) 160 else 130,
            easing = FastOutSlowInEasing,
        ),
        label = "rouletteAlpha",
    )
    val animatedEv by animateFloatAsState(
        targetValue = ev,
        animationSpec = tween(durationMillis = 55),
        label = "rouletteEv",
    )
    val animatedWb by animateFloatAsState(
        targetValue = wb,
        animationSpec = tween(durationMillis = 55),
        label = "rouletteWb",
    )
    if (progress <= 0.01f) return

    val accentColor = colors.accent
    val onDiscColor = if (isDark) Color(0xFFEDE6DA) else Color(0xFF171717)
    val rimColor = Color.White
    val wbCoolColor = if (isDark) WbCoolDark else WbCoolLight
    val wbWarmColor = if (isDark) WbWarmDark else WbWarmLight

    val tickLabelPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.MONOSPACE
            textSize = with(density) { 10.5.sp.toPx() }
        }
    }
    val readoutValuePaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = with(density) { 27.sp.toPx() }
        }
    }
    val readoutUnitPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            textSize = with(density) { 11.sp.toPx() }
            letterSpacing = 0.14f
        }
    }

    val supportsRealBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val validBitmap = backdropBitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
    val liveBackdrop = validBitmap?.takeIf { supportsRealBlur }
    val hasLiveBackdrop = liveBackdrop != null

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        val widthPx = constraints.maxWidth.toFloat()
        val heightPx = constraints.maxHeight.toFloat()
        if (widthPx <= 0f || heightPx <= 0f) return@BoxWithConstraints

        // Match PhotoViewerScreen's exact ContentScale.Fit + uiRotation photo footprint
        val padHPx = with(density) { backdropHorizontalPadding.toPx() }
        val vpW = (widthPx - padHPx * 2f).coerceAtLeast(1f)
        val vpH = heightPx.coerceAtLeast(1f)
        val rotT = (abs(uiRotationDegrees) / 90f).coerceIn(0f, 1f)
        val targetWPx = vpW + (vpH - vpW) * rotT
        val targetHPx = vpH + (vpW - vpH) * rotT

        val drawnWPx: Float
        val drawnHPx: Float
        if (validBitmap != null) {
            val bmpW = validBitmap.width.toFloat()
            val bmpH = validBitmap.height.toFloat()
            val fitScale = minOf(targetWPx / bmpW, targetHPx / bmpH)
            drawnWPx = bmpW * fitScale
            drawnHPx = bmpH * fitScale
        } else {
            drawnWPx = targetWPx
            drawnHPx = targetHPx
        }

        val photoWPx = (drawnWPx + (drawnHPx - drawnWPx) * rotT).coerceIn(1f, vpW)
        val photoHPx = (drawnHPx + (drawnWPx - drawnHPx) * rotT).coerceIn(1f, vpH)
        val minPhotoDim = minOf(photoWPx, photoHPx)
        if (minPhotoDim <= 0f) return@BoxWithConstraints

        val scale = 0.90f + 0.10f * progress
        val discR = with(density) {
            val maxAllowed = minOf(232.dp.toPx(), minPhotoDim * 0.82f)
            val minAllowed = minOf(152.dp.toPx(), maxAllowed)
            (minPhotoDim * 0.56f).coerceIn(minAllowed, maxAllowed) * scale
        }

        val photoWDp = with(density) { photoWPx.toDp() }
        val photoHDp = with(density) { photoHPx.toDp() }
        val drawnWDp = with(density) { drawnWPx.toDp() }
        val drawnHDp = with(density) { drawnHPx.toDp() }

        // Bounded strictly to the photo's exact on-screen rectangle so the disc never bleeds into margins
        Box(
            modifier = Modifier
                .size(width = photoWDp, height = photoHDp)
                .clipToBounds(),
            contentAlignment = Alignment.Center,
        ) {
            // Layer 1: GPU-blurred real-time photo backdrop clipped strictly to the bottom-right quarter-disc
            if (liveBackdrop != null) {
                val discShape = remember(discR) {
                    GenericShape { size, _ ->
                        addOval(
                            Rect(
                                left = size.width - discR,
                                top = size.height - discR,
                                right = size.width + discR,
                                bottom = size.height + discR,
                            )
                        )
                    }
                }
                val blurPx = with(density) { 22.dp.toPx() }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            alpha = progress
                            shape = discShape
                            clip = true
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                renderEffect = BlurEffect(blurPx, blurPx, TileMode.Clamp)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (backdropTick >= 0) {
                            Image(
                                bitmap = liveBackdrop.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .requiredSize(width = drawnWDp, height = drawnHDp)
                                    .graphicsLayer { rotationZ = uiRotationDegrees },
                            )
                        }
                    }
                }
            }

            // Layer 2: Ambient shadow, frosted glass tint, specular rim, radial ticks, index & hub readout
            Canvas(modifier = Modifier.fillMaxSize()) {
                val pivot = Offset(size.width, size.height)
                val dialScale = (discR / 215.dp.toPx()).coerceIn(0.68f, 1.06f)

                // 1. Soft exterior ambient shadow just outside the glass rim (clipped strictly within photo bounds)
                val shadowSpread = 20.dp.toPx() * dialScale
                val shadowOuterR = discR + shadowSpread
                val rimStop = (discR / shadowOuterR).coerceIn(0.01f, 0.99f)
                val shadowMaxAlpha = (if (isDark) 0.28f else 0.16f) * progress
                drawCircle(
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0f to Color.Transparent,
                            (rimStop - 0.002f).coerceAtLeast(0f) to Color.Transparent,
                            rimStop to Color.Black.copy(alpha = shadowMaxAlpha),
                            (rimStop + (1f - rimStop) * 0.45f) to Color.Black.copy(alpha = shadowMaxAlpha * 0.36f),
                            1f to Color.Transparent,
                        ),
                        center = pivot,
                        radius = shadowOuterR,
                    ),
                    radius = shadowOuterR,
                    center = pivot,
                )

                // 2. Unified smoked frosted-glass tint inside the quarter-disc
                val glassTintBrush = if (isDark) {
                    if (hasLiveBackdrop) {
                        Brush.radialGradient(
                            colorStops = arrayOf(
                                0.00f to Color(0xFF12100E).copy(alpha = 0.72f * progress),
                                0.58f to Color(0xFF171513).copy(alpha = 0.56f * progress),
                                0.88f to Color(0xFF201D19).copy(alpha = 0.44f * progress),
                                1.00f to Color(0xFF2B2722).copy(alpha = 0.50f * progress),
                            ),
                            center = pivot,
                            radius = discR,
                        )
                    } else {
                        Brush.radialGradient(
                            colorStops = arrayOf(
                                0.00f to Color(0xFF12100E).copy(alpha = 0.88f * progress),
                                0.62f to Color(0xFF181614).copy(alpha = 0.80f * progress),
                                1.00f to Color(0xFF25221E).copy(alpha = 0.72f * progress),
                            ),
                            center = pivot,
                            radius = discR,
                        )
                    }
                } else {
                    if (hasLiveBackdrop) {
                        Brush.radialGradient(
                            colorStops = arrayOf(
                                0.00f to Color(0xFFFAF8F5).copy(alpha = 0.76f * progress),
                                0.60f to Color(0xFFF6F3EE).copy(alpha = 0.62f * progress),
                                0.90f to Color(0xFFF2EEE8).copy(alpha = 0.50f * progress),
                                1.00f to Color(0xFFFFFFFF).copy(alpha = 0.60f * progress),
                            ),
                            center = pivot,
                            radius = discR,
                        )
                    } else {
                        Brush.radialGradient(
                            colorStops = arrayOf(
                                0.00f to Color(0xFFFAF8F5).copy(alpha = 0.90f * progress),
                                0.65f to Color(0xFFF4F1EC).copy(alpha = 0.82f * progress),
                                1.00f to Color(0xFFECE8E1).copy(alpha = 0.76f * progress),
                            ),
                            center = pivot,
                            radius = discR,
                        )
                    }
                }
                drawCircle(
                    brush = glassTintBrush,
                    radius = discR,
                    center = pivot,
                )

                // Subtle inner-rim specular glass sheen fading inward over ~18 dp
                val sheenInnerStop = ((discR - 18.dp.toPx() * dialScale) / discR).coerceIn(0.6f, 0.96f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0f to Color.Transparent,
                            sheenInnerStop to Color.Transparent,
                            1f to rimColor.copy(alpha = (if (isDark) 0.08f else 0.24f) * progress),
                        ),
                        center = pivot,
                        radius = discR,
                    ),
                    radius = discR,
                    center = pivot,
                )

                // 3. Whisper-thin luminous glass rim peaking at 225° (0.625 sweep fraction)
                val rimStroke = if (tool == ViewerEditTool.WHITE_BALANCE) 1.5.dp.toPx() else 1.1.dp.toPx()
                val rimPeakAlpha = if (isDark) 0.42f else 0.72f
                val rimEdgeAlpha = if (isDark) 0.12f else 0.24f
                val rimBrush = when (tool) {
                    ViewerEditTool.EXPOSURE -> Brush.sweepGradient(
                        colorStops = arrayOf(
                            0.48f to rimColor.copy(alpha = rimEdgeAlpha * progress),
                            0.55f to rimColor.copy(alpha = (rimPeakAlpha * 0.62f) * progress),
                            0.625f to rimColor.copy(alpha = rimPeakAlpha * progress),
                            0.70f to rimColor.copy(alpha = (rimPeakAlpha * 0.62f) * progress),
                            0.77f to rimColor.copy(alpha = rimEdgeAlpha * progress),
                        ),
                        center = pivot,
                    )

                    ViewerEditTool.WHITE_BALANCE -> {
                        val wbRimAlpha = if (isDark) 0.72f else 0.84f
                        val wbEdgeAlpha = if (isDark) 0.30f else 0.42f
                        Brush.sweepGradient(
                            colorStops = arrayOf(
                                0.48f to WbCoolDark.copy(alpha = wbEdgeAlpha * progress),
                                0.55f to WbCoolDark.copy(alpha = wbRimAlpha * progress),
                                0.625f to rimColor.copy(alpha = (if (isDark) 0.64f else 0.85f) * progress),
                                0.70f to WbWarmDark.copy(alpha = wbRimAlpha * progress),
                                0.77f to WbWarmDark.copy(alpha = wbEdgeAlpha * progress),
                            ),
                            center = pivot,
                        )
                    }
                }
                drawArc(
                    brush = rimBrush,
                    startAngle = 178f,
                    sweepAngle = 94f,
                    useCenter = false,
                    topLeft = Offset(pivot.x - discR, pivot.y - discR),
                    size = Size(discR * 2f, discR * 2f),
                    style = Stroke(width = rimStroke),
                )

                // 4. Precision radial ticks along the rim
                val needleAngleDeg = 225f
                val outerTickEnd = discR - 7.dp.toPx() * dialScale

                when (tool) {
                    ViewerEditTool.EXPOSURE -> {
                        val degPerEv = 36f // 12° per 1/3-stop detent, 4° per fine vernier hairline
                        val labelRadius = outerTickEnd - 25.dp.toPx() * dialScale
                        tickLabelPaint.textSize = 10.5.sp.toPx() * dialScale.coerceAtLeast(0.82f)

                        for (fineIdx in -18..18) {
                            val tickEv = fineIdx / 9f
                            val angleDeg = needleAngleDeg + (animatedEv - tickEv) * degPerEv
                            if (angleDeg < 181f || angleDeg > 269f) continue

                            val distFromCenter = abs(angleDeg - needleAngleDeg) / 44f
                            val edgeAlpha = (1f - distFromCenter * distFromCenter * 0.86f).coerceIn(0.08f, 1f) * progress

                            val isZero = fineIdx == 0
                            val isWholeStop = fineIdx % 9 == 0
                            val isThirdStop = fineIdx % 3 == 0

                            // Gently yield directly underneath the glowing amber index needle
                            val underNeedleFade = if (abs(angleDeg - needleAngleDeg) < 2.2f) 0.25f else 1f

                            val tickLen = when {
                                isZero -> 18.dp.toPx()
                                isWholeStop -> 15.dp.toPx()
                                isThirdStop -> 10.dp.toPx()
                                else -> 6.dp.toPx()
                            } * dialScale
                            val tickAlpha = when {
                                isZero -> 0.94f
                                isWholeStop -> 0.84f
                                isThirdStop -> 0.56f
                                else -> 0.24f
                            } * edgeAlpha * underNeedleFade
                            val strokeW = when {
                                isZero -> 1.9.dp.toPx()
                                isWholeStop -> 1.5.dp.toPx()
                                isThirdStop -> 1.1.dp.toPx()
                                else -> 0.85.dp.toPx()
                            }

                            val tickStartR = outerTickEnd - tickLen
                            val rad = angleDeg * (PI / 180.0)
                            val cosA = cos(rad).toFloat()
                            val sinA = sin(rad).toFloat()

                            drawLine(
                                color = onDiscColor.copy(alpha = tickAlpha),
                                start = Offset(pivot.x + cosA * tickStartR, pivot.y + sinA * tickStartR),
                                end = Offset(pivot.x + cosA * outerTickEnd, pivot.y + sinA * outerTickEnd),
                                strokeWidth = strokeW,
                                cap = StrokeCap.Round,
                            )

                            if (isWholeStop) {
                                val whole = fineIdx / 9
                                val label = when {
                                    whole == 0 -> "0"
                                    whole > 0 -> "+$whole"
                                    else -> "$whole"
                                }
                                val lx = pivot.x + cosA * labelRadius
                                val ly = pivot.y + sinA * labelRadius
                                tickLabelPaint.color = onDiscColor.copy(
                                    alpha = (if (isZero) 0.92f else 0.72f) * edgeAlpha,
                                ).toArgb()
                                val fm = tickLabelPaint.fontMetrics
                                val baseline = ly - (fm.ascent + fm.descent) * 0.5f
                                val nativeCanvas = drawContext.canvas.nativeCanvas
                                nativeCanvas.save()
                                nativeCanvas.rotate(uiRotationDegrees, lx, ly)
                                nativeCanvas.drawText(label, lx, baseline, tickLabelPaint)
                                nativeCanvas.restore()
                            }
                        }
                    }

                    ViewerEditTool.WHITE_BALANCE -> {
                        val degPerWb = 0.72f // 36° per 50 units, 18° per 25 units, 3.6° per 5-unit tick
                        val labelRadius = outerTickEnd - 26.dp.toPx() * dialScale
                        tickLabelPaint.textSize = 9.8.sp.toPx() * dialScale.coerceAtLeast(0.82f)

                        for (stepIdx in -20..20) {
                            val tickWb = stepIdx * 5f
                            // Cool (-100) sits toward 180° (left, cool rim); warm (+100) sits toward 270° (right, warm rim)
                            val angleDeg = needleAngleDeg + (tickWb - animatedWb) * degPerWb
                            if (angleDeg < 181f || angleDeg > 269f) continue

                            val distFromCenter = abs(angleDeg - needleAngleDeg) / 44f
                            val edgeAlpha = (1f - distFromCenter * distFromCenter * 0.86f).coerceIn(0.08f, 1f) * progress

                            val isZero = stepIdx == 0
                            val isMajor = stepIdx % 10 == 0 // -100, -50, 0, +50, +100
                            val isMedium = !isMajor && stepIdx % 5 == 0 // ±25, ±75

                            val underNeedleFade = if (abs(angleDeg - needleAngleDeg) < 2.2f) 0.25f else 1f

                            val tickLen = when {
                                isZero -> 18.dp.toPx()
                                isMajor -> 15.dp.toPx()
                                isMedium -> 10.5.dp.toPx()
                                else -> 6.5.dp.toPx()
                            } * dialScale
                            val tickAlpha = when {
                                isZero -> 0.94f
                                isMajor -> 0.88f
                                isMedium -> 0.64f
                                else -> 0.34f
                            } * edgeAlpha * underNeedleFade
                            val strokeW = when {
                                isZero -> 1.9.dp.toPx()
                                isMajor -> 1.5.dp.toPx()
                                isMedium -> 1.15.dp.toPx()
                                else -> 0.9.dp.toPx()
                            }
                            val tickBaseColor = when {
                                stepIdx < 0 -> wbCoolColor
                                stepIdx > 0 -> wbWarmColor
                                else -> onDiscColor
                            }

                            val tickStartR = outerTickEnd - tickLen
                            val rad = angleDeg * (PI / 180.0)
                            val cosA = cos(rad).toFloat()
                            val sinA = sin(rad).toFloat()

                            drawLine(
                                color = tickBaseColor.copy(alpha = tickAlpha),
                                start = Offset(pivot.x + cosA * tickStartR, pivot.y + sinA * tickStartR),
                                end = Offset(pivot.x + cosA * outerTickEnd, pivot.y + sinA * outerTickEnd),
                                strokeWidth = strokeW,
                                cap = StrokeCap.Round,
                            )

                            if (isMajor) {
                                val intWb = stepIdx * 5
                                val label = when {
                                    intWb == 0 -> "0"
                                    intWb > 0 -> "+$intWb"
                                    else -> "$intWb"
                                }
                                val lx = pivot.x + cosA * labelRadius
                                val ly = pivot.y + sinA * labelRadius
                                tickLabelPaint.color = tickBaseColor.copy(
                                    alpha = (if (isZero) 0.92f else 0.82f) * edgeAlpha,
                                ).toArgb()
                                val fm = tickLabelPaint.fontMetrics
                                val baseline = ly - (fm.ascent + fm.descent) * 0.5f
                                val nativeCanvas = drawContext.canvas.nativeCanvas
                                nativeCanvas.save()
                                nativeCanvas.rotate(uiRotationDegrees, lx, ly)
                                nativeCanvas.drawText(label, lx, baseline, tickLabelPaint)
                                nativeCanvas.restore()
                            }
                        }
                    }
                }

                // 5. Glowing fixed index marker ticking inward from the outer rim at 225°
                val needleRad = needleAngleDeg * (PI / 180.0)
                val nCos = cos(needleRad).toFloat()
                val nSin = sin(needleRad).toFloat()
                val needleOuter = discR - 2.dp.toPx()
                val needleInner = discR - 23.dp.toPx() * dialScale
                val needleStart = Offset(pivot.x + nCos * needleInner, pivot.y + nSin * needleInner)
                val needleEnd = Offset(pivot.x + nCos * needleOuter, pivot.y + nSin * needleOuter)

                val activeColor = when (tool) {
                    ViewerEditTool.EXPOSURE -> accentColor
                    ViewerEditTool.WHITE_BALANCE -> when {
                        wb < -2f -> wbCoolColor
                        wb > 2f -> wbWarmColor
                        else -> onDiscColor
                    }
                }

                // Soft luminous glow halo
                drawLine(
                    color = activeColor.copy(alpha = (if (isDark) 0.28f else 0.20f) * progress),
                    start = needleStart,
                    end = needleEnd,
                    strokeWidth = 7.5.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                // Crisp indicator bar
                drawLine(
                    color = activeColor.copy(alpha = progress),
                    start = needleStart,
                    end = needleEnd,
                    strokeWidth = 3.0.dp.toPx(),
                    cap = StrokeCap.Round,
                )

                // 6. Calm inner-corner hub readout (proportionally scaled to discR)
                val hubDist = discR * 0.46f
                val hubCenter = Offset(pivot.x + nCos * hubDist, pivot.y + nSin * hubDist)

                val valueText: String
                val unitText: String
                when (tool) {
                    ViewerEditTool.EXPOSURE -> {
                        valueText = if (abs(ev) < 0.04f) "0.0" else "%+.1f".format(Locale.US, ev)
                        unitText = "EV"
                        readoutValuePaint.textSize = 27.sp.toPx() * dialScale
                        readoutUnitPaint.textSize = 11.sp.toPx() * dialScale
                        readoutUnitPaint.letterSpacing = 0.14f
                    }

                    ViewerEditTool.WHITE_BALANCE -> {
                        val wbRounded = wb.roundToInt()
                        valueText = when {
                            abs(wb) < 0.5f || wbRounded == 0 -> "0"
                            wbRounded > 0 -> "+$wbRounded"
                            else -> "$wbRounded"
                        }
                        unitText = when {
                            wb < -2f -> "COOL · WB"
                            wb > 2f -> "WARM · WB"
                            else -> "WB"
                        }
                        readoutValuePaint.textSize = 26.sp.toPx() * dialScale
                        readoutUnitPaint.textSize = (if (unitText.length > 2) 9.8f else 11f).sp.toPx() * dialScale
                        readoutUnitPaint.letterSpacing = if (unitText.length > 2) 0.09f else 0.14f
                    }
                }

                readoutValuePaint.color = activeColor.copy(alpha = progress).toArgb()
                readoutUnitPaint.color = onDiscColor.copy(alpha = 0.68f * progress).toArgb()

                val valFm = readoutValuePaint.fontMetrics
                val unitFm = readoutUnitPaint.fontMetrics
                val valueCenterY = hubCenter.y - 6.dp.toPx() * dialScale
                val unitCenterY = hubCenter.y + 15.dp.toPx() * dialScale
                val valueBaseline = valueCenterY - (valFm.ascent + valFm.descent) * 0.5f
                val unitBaseline = unitCenterY - (unitFm.ascent + unitFm.descent) * 0.5f

                val nativeCanvas = drawContext.canvas.nativeCanvas
                nativeCanvas.save()
                nativeCanvas.rotate(uiRotationDegrees, hubCenter.x, hubCenter.y)
                nativeCanvas.drawText(valueText, hubCenter.x, valueBaseline, readoutValuePaint)
                nativeCanvas.drawText(unitText, hubCenter.x, unitBaseline, readoutUnitPaint)
                nativeCanvas.restore()
            }
        }
    }
}

/**
 * Compact frosted-glass axis-lock cue rendered near the user's hold anchor after the 220ms hold
 * engages and before drag travel crosses the 14dp axis-lock threshold (`↕ EV` / `↔ WB`).
 * Clamped strictly inside the photo's display bounds and rotated upright with [uiRotationDegrees].
 */
@Composable
fun AxisLockCueOverlay(
    visible: Boolean,
    anchorOffset: Offset,
    uiRotationDegrees: Float,
    modifier: Modifier = Modifier,
    backdropBitmap: Bitmap? = null,
    backdropHorizontalPadding: Dp = 8.dp,
) {
    val colors = PotatoTheme.colors
    val isDark = colors.isDark
    val density = LocalDensity.current

    val progress by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (visible) 130 else 100,
            easing = FastOutSlowInEasing,
        ),
        label = "axisLockCueAlpha",
    )
    if (progress <= 0.01f) return

    val wbCoolColor = if (isDark) WbCoolDark else WbCoolLight
    val wbWarmColor = if (isDark) WbWarmDark else WbWarmLight
    val pillBg = if (isDark) Color(0xFF161412).copy(alpha = 0.84f) else Color(0xFFFAF8F5).copy(alpha = 0.90f)
    val pillBorder = if (isDark) Color.White.copy(alpha = 0.22f) else Color(0xFF171717).copy(alpha = 0.14f)
    val dividerColor = if (isDark) Color.White.copy(alpha = 0.22f) else Color(0xFF171717).copy(alpha = 0.18f)
    val validBitmap = backdropBitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        val widthPx = constraints.maxWidth.toFloat()
        val heightPx = constraints.maxHeight.toFloat()
        if (widthPx <= 0f || heightPx <= 0f) return@BoxWithConstraints

        val padHPx = with(density) { backdropHorizontalPadding.toPx() }
        val vpW = (widthPx - padHPx * 2f).coerceAtLeast(1f)
        val vpH = heightPx.coerceAtLeast(1f)
        val rotT = (abs(uiRotationDegrees) / 90f).coerceIn(0f, 1f)
        val targetWPx = vpW + (vpH - vpW) * rotT
        val targetHPx = vpH + (vpW - vpH) * rotT

        val drawnWPx: Float
        val drawnHPx: Float
        if (validBitmap != null) {
            val bmpW = validBitmap.width.toFloat()
            val bmpH = validBitmap.height.toFloat()
            val fitScale = minOf(targetWPx / bmpW, targetHPx / bmpH)
            drawnWPx = bmpW * fitScale
            drawnHPx = bmpH * fitScale
        } else {
            drawnWPx = targetWPx
            drawnHPx = targetHPx
        }

        val photoWPx = (drawnWPx + (drawnHPx - drawnWPx) * rotT).coerceIn(1f, vpW)
        val photoHPx = (drawnHPx + (drawnWPx - drawnHPx) * rotT).coerceIn(1f, vpH)
        val photoLeft = (widthPx - photoWPx) / 2f
        val photoTop = (heightPx - photoHPx) / 2f
        val localAnchor = Offset(anchorOffset.x - photoLeft, anchorOffset.y - photoTop)

        val photoWDp = with(density) { photoWPx.toDp() }
        val photoHDp = with(density) { photoHPx.toDp() }
        val marginPx = with(density) { 12.dp.toPx() }
        val liftPx = with(density) { 56.dp.toPx() }
        val rotRad = uiRotationDegrees.toDouble() * (PI / 180.0)
        val upX = sin(rotRad).toFloat()
        val upY = -cos(rotRad).toFloat()

        Box(
            modifier = Modifier
                .size(width = photoWDp, height = photoHDp)
                .clipToBounds(),
        ) {
            val pillShape = RoundedCornerShape(16.dp)
            val cueScale = 0.92f + 0.08f * progress

            Box(
                modifier = Modifier
                    .layout { measurable, constraints ->
                        val childConstraints = constraints.copy(minWidth = 0, minHeight = 0)
                        val placeable = measurable.measure(childConstraints)
                        val maxW = photoWPx
                        val maxH = photoHPx
                        val childW = placeable.width.toFloat()
                        val childH = placeable.height.toFloat()

                        val minCx = (marginPx + childW / 2f).coerceAtMost(maxW / 2f)
                        val maxCx = (maxW - marginPx - childW / 2f).coerceAtLeast(maxW / 2f)
                        val minCy = (marginPx + childH / 2f).coerceAtMost(maxH / 2f)
                        val maxCy = (maxH - marginPx - childH / 2f).coerceAtLeast(maxH / 2f)

                        var cx = (localAnchor.x + upX * liftPx).coerceIn(minCx, maxCx)
                        var cy = (localAnchor.y + upY * liftPx).coerceIn(minCy, maxCy)
                        val distFromFinger = hypot(
                            (cx - localAnchor.x).toDouble(),
                            (cy - localAnchor.y).toDouble(),
                        ).toFloat()
                        if (distFromFinger < liftPx * 0.55f) {
                            cx = (localAnchor.x - upX * liftPx).coerceIn(minCx, maxCx)
                            cy = (localAnchor.y - upY * liftPx).coerceIn(minCy, maxCy)
                        }

                        layout(constraints.maxWidth, constraints.maxHeight) {
                            placeable.place(
                                x = (cx - childW / 2f).roundToInt(),
                                y = (cy - childH / 2f).roundToInt(),
                            )
                        }
                    }
                    .graphicsLayer {
                        alpha = progress
                        scaleX = cueScale
                        scaleY = cueScale
                    }
                    .rotateInPlaceWithBounds(uiRotationDegrees),
            ) {
                Row(
                    modifier = Modifier
                        .shadow(elevation = 8.dp, shape = pillShape, clip = false)
                        .clip(pillShape)
                        .background(pillBg)
                        .border(1.dp, pillBorder, pillShape)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "↕ EV",
                        color = colors.accent,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.6.sp,
                        maxLines = 1,
                    )
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(12.dp)
                            .background(dividerColor),
                    )
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(color = wbCoolColor)) {
                                append("↔ ")
                            }
                            withStyle(SpanStyle(color = wbWarmColor)) {
                                append("WB")
                            }
                        },
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.6.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
