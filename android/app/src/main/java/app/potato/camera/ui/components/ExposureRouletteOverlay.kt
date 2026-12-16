package app.potato.camera.ui.components

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.theme.PotatoTheme
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Translucent bottom-right concentric quarter-arc exposure roulette overlaid directly on top
 * of the photo while the user presses and drags to adjust EV (`-2.0 .. +2.0` in 1/3-stop clicks).
 *
 * The wheel rotates clockwise with an up/right thumb sweep so `+EV` rolls naturally under the
 * fixed `225°` accent needle.
 */
@Composable
fun ExposureRouletteOverlay(
    visible: Boolean,
    ev: Float,
    modifier: Modifier = Modifier,
    uiRotationDegrees: Float = LocalUiRotation.current,
) {
    val colors = PotatoTheme.colors
    val density = LocalDensity.current

    val progress by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(durationMillis = if (visible) 150 else 130),
        label = "rouletteAlpha",
    )
    val animatedEv by animateFloatAsState(
        targetValue = ev,
        animationSpec = tween(durationMillis = 55),
        label = "rouletteEv",
    )
    if (progress <= 0.01f) return

    val accentColor = colors.accent
    val tickLabelPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.MONOSPACE
            textSize = with(density) { 10.sp.toPx() }
        }
    }
    val readoutPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = with(density) { 13.sp.toPx() }
        }
    }

    Canvas(modifier = modifier.fillMaxSize().clipToBounds()) {
        val minDim = minOf(size.width, size.height)
        if (minDim <= 0f) return@Canvas

        val scale = 0.92f + 0.08f * progress
        val outerR = (minDim * 0.56f).coerceIn(168.dp.toPx(), 256.dp.toPx()) * scale
        val bandW = 58.dp.toPx() * scale
        val innerR = (outerR - bandW).coerceAtLeast(64.dp.toPx())
        val midR = (innerR + outerR) * 0.5f
        val pivot = Offset(size.width, size.height)

        fun arcTopLeft(radius: Float) = Offset(pivot.x - radius, pivot.y - radius)
        fun arcSize(radius: Float) = Size(radius * 2f, radius * 2f)

        // 1. Translucent smoked-glass concentric roulette band
        drawArc(
            color = Color.Black.copy(alpha = 0.42f * progress),
            startAngle = 175f,
            sweepAngle = 100f,
            useCenter = false,
            topLeft = arcTopLeft(midR),
            size = arcSize(midR),
            style = Stroke(width = bandW),
        )

        // Crisp concentric outer & inner rim strokes
        val rimStroke = 1.2.dp.toPx()
        drawArc(
            color = Color.White.copy(alpha = 0.34f * progress),
            startAngle = 175f,
            sweepAngle = 100f,
            useCenter = false,
            topLeft = arcTopLeft(outerR),
            size = arcSize(outerR),
            style = Stroke(width = rimStroke),
        )
        drawArc(
            color = Color.White.copy(alpha = 0.24f * progress),
            startAngle = 175f,
            sweepAngle = 100f,
            useCenter = false,
            topLeft = arcTopLeft(innerR),
            size = arcSize(innerR),
            style = Stroke(width = rimStroke),
        )

        // 2. Rotating radial EV ticks (-2.0 .. +2.0 in 1/3-stop increments -> indices -6..+6)
        val needleAngleDeg = 225f
        val degPerEv = 36f // 12 deg per 1/3-stop tick
        val outerTickEnd = outerR - 6.dp.toPx()
        val labelRadius = innerR + 15.dp.toPx()

        for (stepIdx in -6..6) {
            val tickEv = stepIdx / 3f
            val angleDeg = needleAngleDeg + (animatedEv - tickEv) * degPerEv
            if (angleDeg < 179f || angleDeg > 271f) continue

            // Smooth alpha fade toward the bottom (180°) and right (270°) screen edges
            val distFromCenter = abs(angleDeg - needleAngleDeg) / 45f
            val edgeAlpha = (1f - distFromCenter * distFromCenter * 0.78f).coerceIn(0.12f, 1f) * progress

            val isZero = stepIdx == 0
            val isMajor = stepIdx % 3 == 0
            val tickLen = when {
                isZero -> 22.dp.toPx()
                isMajor -> 17.dp.toPx()
                else -> 10.dp.toPx()
            }
            val tickStartR = outerTickEnd - tickLen
            val rad = angleDeg * (PI / 180.0)
            val cosA = cos(rad).toFloat()
            val sinA = sin(rad).toFloat()

            val tickColor = when {
                isZero -> Color.White.copy(alpha = edgeAlpha)
                isMajor -> Color.White.copy(alpha = 0.88f * edgeAlpha)
                else -> Color.White.copy(alpha = 0.52f * edgeAlpha)
            }
            val strokeW = when {
                isZero -> 2.3.dp.toPx()
                isMajor -> 1.6.dp.toPx()
                else -> 1.1.dp.toPx()
            }

            drawLine(
                color = tickColor,
                start = Offset(pivot.x + cosA * tickStartR, pivot.y + sinA * tickStartR),
                end = Offset(pivot.x + cosA * outerTickEnd, pivot.y + sinA * outerTickEnd),
                strokeWidth = strokeW,
                cap = StrokeCap.Round,
            )

            if (isMajor) {
                val whole = stepIdx / 3
                val label = when {
                    whole == 0 -> "0"
                    whole > 0 -> "+$whole"
                    else -> "$whole"
                }
                val lx = pivot.x + cosA * labelRadius
                val ly = pivot.y + sinA * labelRadius
                tickLabelPaint.color = Color.White.copy(alpha = (if (isZero) 0.95f else 0.78f) * edgeAlpha).toArgb()
                val fm = tickLabelPaint.fontMetrics
                val baseline = ly - (fm.ascent + fm.descent) * 0.5f
                val canvas = drawContext.canvas.nativeCanvas
                canvas.save()
                canvas.rotate(uiRotationDegrees, lx, ly)
                canvas.drawText(label, lx, baseline, tickLabelPaint)
                canvas.restore()
            }
        }

        // 3. Fixed radial indicator needle bisecting the quarter-arc at 225°
        val needleRad = needleAngleDeg * (PI / 180.0)
        val nCos = cos(needleRad).toFloat()
        val nSin = sin(needleRad).toFloat()
        val needleOuter = outerR + 6.dp.toPx()
        val needleInner = outerTickEnd - 24.dp.toPx()
        val needleStart = Offset(pivot.x + nCos * needleInner, pivot.y + nSin * needleInner)
        val needleEnd = Offset(pivot.x + nCos * needleOuter, pivot.y + nSin * needleOuter)

        // Subtle dark halo behind needle for visibility over bright sky/highlights
        drawLine(
            color = Color.Black.copy(alpha = 0.45f * progress),
            start = needleStart,
            end = needleEnd,
            strokeWidth = 4.5.dp.toPx(),
            cap = StrokeCap.Round,
        )
        drawLine(
            color = accentColor.copy(alpha = progress),
            start = needleStart,
            end = needleEnd,
            strokeWidth = 2.4.dp.toPx(),
            cap = StrokeCap.Round,
        )

        // 4. Translucent floating EV readout pill anchored just outside the needle along 225°
        val evText = if (abs(ev) < 0.04f) "0.0 EV" else "%+.1f EV".format(Locale.US, ev)
        val pillDist = outerR + 28.dp.toPx()
        val pillCenter = Offset(pivot.x + nCos * pillDist, pivot.y + nSin * pillDist)
        val textW = readoutPaint.measureText(evText)
        val padH = 12.dp.toPx()
        val pillW = textW + padH * 2f
        val pillH = 26.dp.toPx()
        val rotT = (abs(uiRotationDegrees) / 90f).coerceIn(0f, 1f)
        val halfBoundW = (pillW + (pillH - pillW) * rotT) * 0.5f
        val halfBoundH = (pillH + (pillW - pillH) * rotT) * 0.5f
        val edgeMargin = 12.dp.toPx()
        val clampedCenter = Offset(
            pillCenter.x.coerceIn(
                edgeMargin + halfBoundW,
                (size.width - edgeMargin - halfBoundW).coerceAtLeast(edgeMargin + halfBoundW),
            ),
            pillCenter.y.coerceIn(
                edgeMargin + halfBoundH,
                (size.height - edgeMargin - halfBoundH).coerceAtLeast(edgeMargin + halfBoundH),
            ),
        )
        val pillTopLeft = Offset(clampedCenter.x - pillW * 0.5f, clampedCenter.y - pillH * 0.5f)
        val corner = CornerRadius(13.dp.toPx(), 13.dp.toPx())
        readoutPaint.color = accentColor.copy(alpha = progress).toArgb()
        val rfm = readoutPaint.fontMetrics
        val rBaseline = clampedCenter.y - (rfm.ascent + rfm.descent) * 0.5f
        rotate(degrees = uiRotationDegrees, pivot = clampedCenter) {
            drawRoundRect(
                color = Color.Black.copy(alpha = 0.60f * progress),
                topLeft = pillTopLeft,
                size = Size(pillW, pillH),
                cornerRadius = corner,
            )
            drawRoundRect(
                color = accentColor.copy(alpha = 0.55f * progress),
                topLeft = pillTopLeft,
                size = Size(pillW, pillH),
                cornerRadius = corner,
                style = Stroke(width = 1.dp.toPx()),
            )
            drawContext.canvas.nativeCanvas.drawText(evText, clampedCenter.x, rBaseline, readoutPaint)
        }
    }
}
