package app.potato.camera.camera

import app.potato.camera.ui.components.clampedRatioIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoRatioTest {

    @Test
    fun `photo ratios expose five authentic film formats with 4_3 as default`() {
        assertEquals(5, PhotoRatio.entries.size)
        assertEquals(
            listOf("1:1", "7:6", "5:4", "4:3", "3:2"),
            PhotoRatio.entries.map { it.label },
        )
        assertEquals(
            listOf("6×6", "6×7", "4×5", "645", "35mm"),
            PhotoRatio.entries.map { it.formatTag },
        )
        assertEquals(PhotoRatio.RATIO_4_3, PhotoRatio.DEFAULT)
        assertTrue(PhotoRatio.RATIO_4_3.isDefault)
        assertFalse(PhotoRatio.RATIO_3_2.isDefault)

        assertEquals(PhotoRatio.RATIO_4_3, PhotoRatio.fromRaw(null))
        assertEquals(PhotoRatio.RATIO_4_3, PhotoRatio.fromRaw("UNKNOWN"))
        assertEquals(PhotoRatio.RATIO_1_1, PhotoRatio.fromRaw("RATIO_1_1"))
        assertEquals(PhotoRatio.RATIO_7_6, PhotoRatio.fromRaw("RATIO_7_6"))
        assertEquals(PhotoRatio.RATIO_5_4, PhotoRatio.fromRaw("RATIO_5_4"))
        assertEquals(PhotoRatio.RATIO_3_2, PhotoRatio.fromRaw("RATIO_3_2"))
    }

    @Test
    fun `fitAspectRect fits both width-constrained and height-constrained boxes accurately`() {
        // Standard tall middle viewfinder box (1080 x 1600, aspect = 0.675)
        val (w43, h43) = fitAspectRect(1080f, 1600f, PhotoRatio.RATIO_4_3.portraitAspect)
        assertEquals(1080f, w43, 0.5f)
        assertEquals(1440f, h43, 0.5f)

        val (w11, h11) = fitAspectRect(1080f, 1600f, PhotoRatio.RATIO_1_1.portraitAspect)
        assertEquals(1080f, w11, 0.5f)
        assertEquals(1080f, h11, 0.5f)

        // 3:2 in portrait (2:3 = 0.6667 < 0.675) is height-constrained so it never overflows vertically
        val (w32, h32) = fitAspectRect(1080f, 1600f, PhotoRatio.RATIO_3_2.portraitAspect)
        assertEquals(1600f, h32, 0.5f)
        assertEquals(1600f * (2f / 3f), w32, 0.5f)
        assertTrue(w32 < 1080f)
    }

    @Test
    fun `computeCenterCropScale matches native 4_3 sensor without stretching`() {
        val native = 3f / 4f // 0.75 portrait

        // Default 4:3 -> identity
        val (sx43, sy43) = computeCenterCropScale(PhotoRatio.RATIO_4_3.portraitAspect, native)
        assertEquals(1f, sx43, 1e-4f)
        assertEquals(1f, sy43, 1e-4f)

        // 1:1 (wider than 3:4) -> full width, 75% height
        val (sx11, sy11) = computeCenterCropScale(PhotoRatio.RATIO_1_1.portraitAspect, native)
        assertEquals(1f, sx11, 1e-4f)
        assertEquals(0.75f, sy11, 1e-4f)

        // 7:6 (0.8571 > 0.75) -> full width, 87.5% height
        val (sx76, sy76) = computeCenterCropScale(PhotoRatio.RATIO_7_6.portraitAspect, native)
        assertEquals(1f, sx76, 1e-4f)
        assertEquals(0.875f, sy76, 1e-4f)

        // 5:4 (0.80 > 0.75) -> full width, 93.75% height
        val (sx54, sy54) = computeCenterCropScale(PhotoRatio.RATIO_5_4.portraitAspect, native)
        assertEquals(1f, sx54, 1e-4f)
        assertEquals(0.9375f, sy54, 1e-4f)

        // 3:2 (0.6667 < 0.75) -> 88.89% width, full height
        val (sx32, sy32) = computeCenterCropScale(PhotoRatio.RATIO_3_2.portraitAspect, native)
        assertEquals(8f / 9f, sx32, 1e-4f)
        assertEquals(1f, sy32, 1e-4f)
    }

    @Test
    fun `mapViewfinderTapToSource maps center and edges accurately back to native sensor`() {
        val native = 3f / 4f

        // Center always maps to center
        val (cx, cy) = mapViewfinderTapToSource(0.5f, 0.5f, PhotoRatio.RATIO_1_1.portraitAspect, native)
        assertEquals(0.5f, cx, 1e-4f)
        assertEquals(0.5f, cy, 1e-4f)

        // Top edge of 1:1 viewfinder maps to y = 0.125 on 3:4 sensor
        val (tx, ty) = mapViewfinderTapToSource(0.5f, 0f, PhotoRatio.RATIO_1_1.portraitAspect, native)
        assertEquals(0.5f, tx, 1e-4f)
        assertEquals(0.125f, ty, 1e-4f)

        // Left edge of 3:2 viewfinder maps to x = (1 - 8/9)/2 = 1/18 on 3:4 sensor
        val (lx, ly) = mapViewfinderTapToSource(0f, 0.5f, PhotoRatio.RATIO_3_2.portraitAspect, native)
        assertEquals(1f / 18f, lx, 1e-4f)
        assertEquals(0.5f, ly, 1e-4f)
    }

    @Test
    fun `computeUprightCropRect centers crop for both portrait and landscape bitmaps`() {
        // Portrait 300x400 -> 1:1 square is 300x300 centered at y=50
        val sqP = computeUprightCropRect(300, 400, PhotoRatio.RATIO_1_1.longOverShort)
        assertEquals(listOf(0, 50, 300, 300), sqP.toList())

        // Landscape 400x300 -> 1:1 square is 300x300 centered at x=50
        val sqL = computeUprightCropRect(400, 300, PhotoRatio.RATIO_1_1.longOverShort)
        assertEquals(listOf(50, 0, 300, 300), sqL.toList())

        // Portrait 300x400 -> 4:3 default is uncropped
        val defP = computeUprightCropRect(300, 400, PhotoRatio.RATIO_4_3.longOverShort)
        assertEquals(listOf(0, 0, 300, 400), defP.toList())

        // Portrait 300x400 -> 3:2 crops width to 267 centered at x=16
        val r32P = computeUprightCropRect(300, 400, PhotoRatio.RATIO_3_2.longOverShort)
        assertEquals(0, r32P[1])
        assertEquals(400, r32P[3])
        assertEquals(267, r32P[2])
        assertEquals(16, r32P[0])
    }

    @Test
    fun `clampedRatioIndex clamps cleanly at bounds`() {
        assertEquals(0, clampedRatioIndex(-2.4f, 5))
        assertEquals(0, clampedRatioIndex(0.2f, 5))
        assertEquals(3, clampedRatioIndex(2.7f, 5))
        assertEquals(4, clampedRatioIndex(4.0f, 5))
        assertEquals(4, clampedRatioIndex(9.5f, 5))
        assertEquals(0, clampedRatioIndex(1f, 0))
    }

    @Test
    fun `ratio helpers handle zero negative and non-finite inputs safely`() {
        val (fw, fh) = fitAspectRect(0f, 100f, Float.NaN)
        assertTrue(fw.isFinite() && fh.isFinite())

        val (sx, sy) = computeCenterCropScale(0f, -1f)
        assertTrue(sx.isFinite() && sy.isFinite())

        assertEquals(listOf(0, 0, 0, 0), computeUprightCropRect(0, 0, Float.NaN).toList())
        assertEquals(listOf(0, 0, 300, 400), computeUprightCropRect(300, 400, Float.NaN).toList())
        assertEquals(listOf(0, 0, 300, 400), computeUprightCropRect(300, 400, Float.POSITIVE_INFINITY).toList())
        assertEquals(listOf(0, 0, 300, 400), computeUprightCropRect(300, 400, -1f).toList())
    }
}
