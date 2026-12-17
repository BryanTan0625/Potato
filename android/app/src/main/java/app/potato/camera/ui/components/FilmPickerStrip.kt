package app.potato.camera.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.orientation.rotateInPlaceWithBounds
import app.potato.camera.ui.theme.DarkPotatoColors
import app.potato.camera.ui.theme.PotatoTheme
import uniffi.potato_core.FilmInfo
import kotlin.math.roundToInt

internal const val FILTER_SCRUB_STEP_DP = 26f

/**
 * Maps a continuous drag accumulator (in item-step units) to a wrapped index in `0 until count`.
 * Supports wrapping seamlessly in both directions across any number of loops.
 */
internal fun wrappedFilmIndex(continuousIndex: Float, count: Int): Int {
    if (count <= 0) return 0
    val rounded = continuousIndex.roundToInt()
    return ((rounded % count) + count) % count
}

/**
 * Horizontal strip of miniature 35mm cardboard film box packages for fast visual selection.
 */
@Composable
fun FilmPickerStrip(
    films: List<FilmInfo>,
    selectedFilmId: String,
    onSelect: (FilmInfo) -> Unit,
    modifier: Modifier = Modifier,
    uiRotationDegrees: Float = LocalUiRotation.current,
) {
    val colors = PotatoTheme.colors
    val view = LocalView.current
    val initialScrollIndex = remember(films) {
        val idx = films.indexOfFirst { it.id == selectedFilmId }
        if (idx >= 0) (idx - 1).coerceAtLeast(0) else 0
    }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialScrollIndex)

    LaunchedEffect(selectedFilmId, films) {
        val idx = films.indexOfFirst { it.id == selectedFilmId }
        if (idx >= 0) {
            listState.animateScrollToItem((idx - 1).coerceAtLeast(0))
        }
    }

    LazyRow(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(films, key = { it.id }) { film ->
            val selected = film.id == selectedFilmId
            val scale by animateFloatAsState(
                targetValue = if (selected) 1.06f else 0.96f,
                animationSpec = tween(durationMillis = 150),
                label = "boxScale",
            )
            val ringShape = RoundedCornerShape(9.dp)

            // 6:4 landscape film box front-face ratio (90×60 dp); rotates upright in landscape
            Box(
                modifier = Modifier
                    .padding(3.dp)
                    .rotateInPlaceWithBounds(uiRotationDegrees)
                    .width(90.dp)
                    .height(60.dp)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        alpha = if (selected) 1f else 0.88f
                    }
                    .then(
                        if (selected) {
                            Modifier
                                .border(2.dp, colors.accent, ringShape)
                                .padding(2.5.dp)
                        } else {
                            Modifier.padding(2.5.dp)
                        }
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        if (!selected) {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onSelect(film)
                        }
                    },
            ) {
                FilmBoxArt(
                    filmId = film.id,
                    compact = false,
                    cornerRadius = 6.5.dp,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

fun parseHexColor(hex: String): Color {
    val clean = hex.removePrefix("#")
    return runCatching {
        val rgb = clean.toLong(16)
        Color(0xFF000000 or rgb)
    }.getOrDefault(DarkPotatoColors.accent)
}
