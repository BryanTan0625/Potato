package app.potato.camera.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Visual specification for each of Potato's 12 35mm cardboard film box packages,
 * modeled after classic analog film trade dress so photographers recognize each stock instantly.
 */
private data class BoxPalette(
    val body: Color,
    val header: Color,
    val band: Color,
    val accent: Color,
    val titleColor: Color,
    val speedColor: Color,
    val flapTextColor: Color,
    val titleText: String,
    val speedText: String,
    val diagonalStyle: Boolean = false,
    val framedInset: Boolean = false,
)

private fun paletteFor(filmId: String): BoxPalette = when (filmId) {
    // Kodak Portra 400 inspired: yellow pro top, cream face, warm tan/peach band
    "portrait400" -> BoxPalette(
        body = Color(0xFFF6EFE2),
        header = Color(0xFFF3B72B),
        band = Color(0xFFC98852),
        accent = Color(0xFF1E1B18),
        titleColor = Color(0xFF1E1B18),
        speedColor = Color(0xFFFDFBF7),
        flapTextColor = Color(0xFF1E1B18),
        titleText = "PORTRAIT",
        speedText = "400",
    )
    // Kodak Portra 160 inspired: yellow pro top, cream face, soft dusty magenta-rose band
    "portrait160" -> BoxPalette(
        body = Color(0xFFF7F2EA),
        header = Color(0xFFF3B72B),
        band = Color(0xFFB55B78),
        accent = Color(0xFF1E1B18),
        titleColor = Color(0xFF1E1B18),
        speedColor = Color(0xFFFDFBF7),
        flapTextColor = Color(0xFF1E1B18),
        titleText = "PORTRAIT",
        speedText = "160",
    )
    // Kodak Gold 200 inspired: canary yellow box, crimson red diagonal chevron, warm gold stripe
    "gold200" -> BoxPalette(
        body = Color(0xFFF7C520),
        header = Color(0xFFD62828),
        band = Color(0xFFD62828),
        accent = Color(0xFFE09F24),
        titleColor = Color(0xFF191715),
        speedColor = Color(0xFFFFF8E8),
        flapTextColor = Color(0xFFFFF8E8),
        titleText = "GOLD",
        speedText = "200",
        diagonalStyle = true,
    )
    // Kodak UltraMax 400 inspired: bright yellow top, royal blue diagonal block, punchy red badge
    "ultra400" -> BoxPalette(
        body = Color(0xFFF5BF18),
        header = Color(0xFF184A99),
        band = Color(0xFFD92626),
        accent = Color(0xFF184A99),
        titleColor = Color(0xFF141414),
        speedColor = Color(0xFFFFFFFF),
        flapTextColor = Color(0xFFFFFFFF),
        titleText = "ULTRA",
        speedText = "400",
        diagonalStyle = true,
    )
    // Kodak Ektar 100 inspired: dark metallic charcoal-silver box, yellow top tab, crimson red block
    "vivid100" -> BoxPalette(
        body = Color(0xFF2B2E33),
        header = Color(0xFFF3B72B),
        band = Color(0xFFC8232C),
        accent = Color(0xFF8B9098),
        titleColor = Color(0xFFF4F4F6),
        speedColor = Color(0xFFFFF6E5),
        flapTextColor = Color(0xFF181818),
        titleText = "VIVID",
        speedText = "100",
    )
    // Kodak Ektachrome E100 inspired: crisp white slide box, yellow header, cobalt blue stripe
    "chrome100" -> BoxPalette(
        body = Color(0xFFF7F7F5),
        header = Color(0xFFF3B72B),
        band = Color(0xFF1B5CA8),
        accent = Color(0xFF181818),
        titleColor = Color(0xFF16181A),
        speedColor = Color(0xFFFFFFFF),
        flapTextColor = Color(0xFF16181A),
        titleText = "CHROME",
        speedText = "E100",
    )
    // Fujifilm Velvia 50 inspired: deep forest green slide box, black pro header, gold stripe & 50
    "vista50" -> BoxPalette(
        body = Color(0xFF0E5C38),
        header = Color(0xFF161817),
        band = Color(0xFF093E25),
        accent = Color(0xFFE8B93C),
        titleColor = Color(0xFFF7F7F2),
        speedColor = Color(0xFFF4C542),
        flapTextColor = Color(0xFFE8B93C),
        titleText = "VISTA",
        speedText = "50",
    )
    // Fujifilm Classic Chrome inspired: documentary sage-silver & deep slate-teal with Fuji red rule
    "classic_chrome" -> BoxPalette(
        body = Color(0xFFDCE0DA),
        header = Color(0xFF243436),
        band = Color(0xFF243436),
        accent = Color(0xFFD63230),
        titleColor = Color(0xFF1B2426),
        speedColor = Color(0xFFF2F4F0),
        flapTextColor = Color(0xFFF2F4F0),
        titleText = "CLASSIC",
        speedText = "CHROME",
    )
    // Fujifilm Superia X-TRA 400 inspired: bright emerald green, magenta-red diagonal stripe, yellow 400
    "superior400" -> BoxPalette(
        body = Color(0xFF168A4A),
        header = Color(0xFF0E6133),
        band = Color(0xFFD4264A),
        accent = Color(0xFFFFFFFF),
        titleColor = Color(0xFFFFFFFF),
        speedColor = Color(0xFFFFDF4D),
        flapTextColor = Color(0xFFFFFFFF),
        titleText = "SUPERIOR",
        speedText = "400",
        diagonalStyle = true,
    )
    // CineStill 800T inspired: moody dark tungsten teal-cyan box, neon halation red-orange banner
    "cine800t" -> BoxPalette(
        body = Color(0xFF153743),
        header = Color(0xFF0E252E),
        band = Color(0xFFEB3B2E),
        accent = Color(0xFFF2D49B),
        titleColor = Color(0xFFF4EFE4),
        speedColor = Color(0xFFFFFFFF),
        flapTextColor = Color(0xFFEB3B2E),
        titleText = "CINE",
        speedText = "800T",
    )
    // Kodak Tri-X 400 inspired: gritty safety yellow with heavy black bars & vintage red rule
    "mono400" -> BoxPalette(
        body = Color(0xFFF2BD22),
        header = Color(0xFF141413),
        band = Color(0xFF141413),
        accent = Color(0xFFC92A2A),
        titleColor = Color(0xFF141413),
        speedColor = Color(0xFFF5F3EE),
        flapTextColor = Color(0xFFF2BD22),
        titleText = "MONO",
        speedText = "400",
    )
    // Ilford HP5 Plus 400 inspired: clinical white darkroom box, bold black frame, signature green 400 band
    "monopan400" -> BoxPalette(
        body = Color(0xFFF5F5F3),
        header = Color(0xFF141414),
        band = Color(0xFF2E944B),
        accent = Color(0xFF141414),
        titleColor = Color(0xFF121212),
        speedColor = Color(0xFFFFFFFF),
        flapTextColor = Color(0xFFFFFFFF),
        titleText = "PAN",
        speedText = "400",
        framedInset = true,
    )
    else -> BoxPalette(
        body = Color(0xFFF3B72B),
        header = Color(0xFF1A1817),
        band = Color(0xFFC98852),
        accent = Color(0xFF1A1817),
        titleColor = Color(0xFF1A1817),
        speedColor = Color(0xFFFFFFFF),
        flapTextColor = Color(0xFFF3B72B),
        titleText = "FILM",
        speedText = "400",
    )
}

/**
 * Renders a miniature 35mm cardboard film box package for [filmId].
 * When [compact] is true, adapts typography and proportions to fit the 50×50dp bottom-right camera button.
 */
@Composable
fun FilmBoxArt(
    filmId: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    cornerRadius: Dp = if (compact) 8.dp else 7.dp,
) {
    val p = paletteFor(filmId)
    val shape = RoundedCornerShape(cornerRadius)

    Box(
        modifier = modifier.clip(shape),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            // 1. Cardboard main body
            drawRect(color = p.body)

            // 2. Top tuck-flap header band
            val flapH = if (compact) h * 0.21f else h * 0.22f
            drawRect(
                color = p.header,
                topLeft = Offset.Zero,
                size = Size(w, flapH),
            )

            // 3. Lower speed band or consumer diagonal chevron block
            val bandTop = h * 0.64f
            if (p.diagonalStyle) {
                // Dynamic 90s consumer film diagonal slash + lower speed block
                val slash = Path().apply {
                    moveTo(0f, h * 0.68f)
                    lineTo(w, h * 0.54f)
                    lineTo(w, h)
                    lineTo(0f, h)
                    close()
                }
                drawPath(path = slash, color = p.band)
                // Thin accent stripe right above the diagonal
                val stripe = Path().apply {
                    moveTo(0f, h * 0.64f)
                    lineTo(w, h * 0.50f)
                    lineTo(w, h * 0.545f)
                    lineTo(0f, h * 0.685f)
                    close()
                }
                drawPath(path = stripe, color = p.accent)
            } else {
                // Clean professional horizontal color band + thin rule
                drawRect(
                    color = p.band,
                    topLeft = Offset(0f, bandTop),
                    size = Size(w, h - bandTop),
                )
                drawRect(
                    color = p.accent,
                    topLeft = Offset(0f, bandTop - h * 0.035f),
                    size = Size(w, h * 0.035f),
                )
            }

            // Optional Ilford-style crisp black side frame on white B&W box
            if (p.framedInset) {
                drawRect(
                    color = p.accent,
                    topLeft = Offset(w * 0.07f, flapH + h * 0.05f),
                    size = Size(w * 0.86f, bandTop - flapH - h * 0.11f),
                    style = Stroke(width = 1.3.dp.toPx()),
                )
            }

            // 4. Cardboard box crease highlight & subtle package border
            drawLine(
                color = Color.Black.copy(alpha = 0.24f),
                start = Offset(0f, flapH),
                end = Offset(w, flapH),
                strokeWidth = 1.dp.toPx(),
            )
            drawLine(
                color = Color.White.copy(alpha = 0.22f),
                start = Offset(0f, 1.dp.toPx()),
                end = Offset(w, 1.dp.toPx()),
                strokeWidth = 1.dp.toPx(),
            )
            drawRect(
                color = Color.Black.copy(alpha = 0.18f),
                style = Stroke(width = 1.dp.toPx()),
            )
        }

        // Typography printed directly onto the film box packaging
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Top cardboard tuck-flap mark ("35MM" in full card, subtle notch bar in 50x50 compact)
            Box(
                modifier = Modifier
                    .height(if (compact) 10.dp else 17.dp)
                    .padding(horizontal = 3.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (!compact) {
                    Text(
                        text = "35MM · 36",
                        color = p.flapTextColor.copy(alpha = 0.90f),
                        fontSize = 7.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.4.sp,
                        maxLines = 1,
                    )
                }
            }

            // Center film stock brand title
            Text(
                text = p.titleText,
                color = p.titleColor,
                fontSize = if (compact) 8.sp else 10.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = if (compact) 0.2.sp else 0.5.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Clip,
                modifier = Modifier.padding(horizontal = 2.dp),
            )

            // Bottom bold speed / emulsion number on the lower color band
            Box(
                modifier = Modifier
                    .height(if (compact) 18.dp else 27.dp)
                    .padding(horizontal = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                val isWordSpeed = p.speedText.length >= 5
                Text(
                    text = p.speedText,
                    color = p.speedColor,
                    fontSize = when {
                        compact && isWordSpeed -> 7.5.sp
                        compact -> 11.sp
                        isWordSpeed -> 9.5.sp
                        else -> 15.sp
                    },
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.SansSerif,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
            }
        }
    }
}
