package app.potato.camera.ui.components

import app.potato.camera.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class FilmBoxArtTest {

    private val canonicalFilmIds = listOf(
        "portrait400",
        "portrait160",
        "gold200",
        "ultra400",
        "superior400",
        "classic_chrome",
        "chrome100",
        "vista50",
        "cine800t",
        "vivid100",
        "mono400",
        "monopan400",
        "cinema250d",
        "pastel400",
        "chrome64",
        "cine400d",
        "monocine250",
        "ember200",
    )

    @Test
    fun `all 18 canonical film IDs map to distinct box drawables without fallback`() {
        assertEquals(18, canonicalFilmIds.size)

        val resolved = canonicalFilmIds.associateWith { filmBoxDrawableRes(it) }
        assertEquals(
            "Expected 18 distinct film box drawable resource IDs",
            18,
            resolved.values.toSet().size,
        )

        assertEquals(R.drawable.film_box_portrait400, resolved["portrait400"])
        for ((filmId, resId) in resolved) {
            if (filmId != "portrait400") {
                assertNotEquals(
                    "$filmId should not fall back to portrait400 box art",
                    R.drawable.film_box_portrait400,
                    resId,
                )
            }
        }
    }

    @Test
    fun `unknown film ID falls back to portrait400 box art`() {
        assertEquals(R.drawable.film_box_portrait400, filmBoxDrawableRes("unknown_stock_999"))
        assertEquals(R.drawable.film_box_portrait400, filmBoxDrawableRes(""))
    }
}
