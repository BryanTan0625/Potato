package app.potato.camera.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DepthNormalizationTest {

    @Test
    fun `normalizes valid depth gradient to 0_255 range`() {
        val values = FloatArray(100) { it.toFloat() }
        val result = DepthEstimator.normalizeRobustToU8(values, values.size)
        assertNotNull(result)
        assertEquals(100, result!!.size)
        assertEquals(0, result[0].toInt() and 0xFF)
        assertEquals(255, result[99].toInt() and 0xFF)
    }

    @Test
    fun `ignores NaN and Infinity outliers from FP16 inference`() {
        val values = FloatArray(100) { it.toFloat() }
        values[5] = Float.NaN
        values[10] = Float.POSITIVE_INFINITY
        values[15] = Float.NEGATIVE_INFINITY
        val result = DepthEstimator.normalizeRobustToU8(values, values.size)
        assertNotNull(result)
        assertEquals(255, result!![99].toInt() and 0xFF)
    }

    @Test
    fun `returns null for constant or all-NaN outputs so heuristic fallback runs`() {
        assertNull(DepthEstimator.normalizeRobustToU8(FloatArray(64) { 1.0f }, 64))
        assertNull(DepthEstimator.normalizeRobustToU8(FloatArray(64) { Float.NaN }, 64))
        assertNull(DepthEstimator.normalizeRobustToU8(FloatArray(8) { it.toFloat() }, 8))
    }
}
