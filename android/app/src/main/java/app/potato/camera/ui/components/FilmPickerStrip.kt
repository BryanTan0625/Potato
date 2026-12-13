package app.potato.camera.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.potato.camera.ui.theme.PotatoAmber
import app.potato.camera.ui.theme.PotatoBlack
import app.potato.camera.ui.theme.PotatoCream
import app.potato.camera.ui.theme.PotatoMuted
import app.potato.camera.ui.theme.PotatoSurface
import uniffi.potato_core.FilmInfo

/**
 * Horizontal strip of film-canister style chips for selecting one of the 12 classic film stocks.
 */
@Composable
fun FilmPickerStrip(
    films: List<FilmInfo>,
    selectedFilmId: String,
    onSelect: (FilmInfo) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val listState = rememberLazyListState()

    LaunchedEffect(selectedFilmId, films) {
        val idx = films.indexOfFirst { it.id == selectedFilmId }
        if (idx >= 0) {
            listState.animateScrollToItem((idx - 1).coerceAtLeast(0))
        }
    }

    LazyRow(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(films, key = { it.id }) { film ->
            val selected = film.id == selectedFilmId
            val accent = parseHexColor(film.accentHex)
            val shape = RoundedCornerShape(10.dp)

            Column(
                modifier = Modifier
                    .width(108.dp)
                    .clip(shape)
                    .background(if (selected) Color(0xFF231F1C) else PotatoSurface)
                    .border(
                        width = if (selected) 1.5.dp else 1.dp,
                        color = if (selected) PotatoAmber else PotatoMuted.copy(alpha = 0.25f),
                        shape = shape,
                    )
                    .clickable {
                        if (!selected) {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onSelect(film)
                        }
                    },
            ) {
                // Canister top color DX band
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .background(accent),
                )

                Column(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = film.name,
                        color = if (selected) PotatoAmber else PotatoCream,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(3.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "ISO ${film.iso}",
                            color = PotatoMuted,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(PotatoBlack)
                                .padding(horizontal = 4.dp, vertical = 1.dp),
                        ) {
                            Text(
                                text = kindTag(film.kind),
                                color = accent,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun kindTag(kind: String): String = when (kind) {
    "color_negative" -> "C-41"
    "slide" -> "E-6"
    "cine" -> "ECN-2"
    "bw" -> "B&W"
    else -> "FILM"
}

fun parseHexColor(hex: String): Color {
    val clean = hex.removePrefix("#")
    return runCatching {
        val rgb = clean.toLong(16)
        Color(0xFF000000 or rgb)
    }.getOrDefault(PotatoAmber)
}
