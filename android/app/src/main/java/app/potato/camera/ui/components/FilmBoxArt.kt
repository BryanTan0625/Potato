package app.potato.camera.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.potato.camera.R
import app.potato.camera.ui.theme.PotatoTheme

@DrawableRes
fun filmBoxDrawableRes(filmId: String): Int = when (filmId) {
    "portrait400" -> R.drawable.film_box_portrait400
    "portrait160" -> R.drawable.film_box_portrait160
    "gold200" -> R.drawable.film_box_gold200
    "ultra400" -> R.drawable.film_box_ultra400
    "vivid100" -> R.drawable.film_box_vivid100
    "chrome100" -> R.drawable.film_box_chrome100
    "vista50" -> R.drawable.film_box_vista50
    "classic_chrome" -> R.drawable.film_box_classic_chrome
    "superior400" -> R.drawable.film_box_superior400
    "cine800t" -> R.drawable.film_box_cine800t
    "mono400" -> R.drawable.film_box_mono400
    "monopan400" -> R.drawable.film_box_monopan400
    "cinema250d" -> R.drawable.film_box_cinema250d
    "pastel400" -> R.drawable.film_box_pastel400
    "chrome64" -> R.drawable.film_box_chrome64
    "cine400d" -> R.drawable.film_box_cine400d
    "monocine250" -> R.drawable.film_box_monocine250
    "ember200" -> R.drawable.film_box_ember200
    else -> R.drawable.film_box_portrait400
}

/**
 * Displays the full-bleed flat 2D 6:4 front-face graphic of the 35mm film box for [filmId].
 */
@Composable
fun FilmBoxArt(
    filmId: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    cornerRadius: Dp = if (compact) 7.dp else 6.5.dp,
    contentDescription: String? = filmId,
) {
    val shape = RoundedCornerShape(cornerRadius)
    Box(
        modifier = modifier
            .clip(shape)
            .background(PotatoTheme.colors.surface),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = filmBoxDrawableRes(filmId)),
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}
