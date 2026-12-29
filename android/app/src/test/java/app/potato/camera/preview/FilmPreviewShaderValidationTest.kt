package app.potato.camera.preview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards against OpenGL ES 3.0 sampler texture-unit collisions (Section 11.1.3.5):
 * two active samplers of different types (e.g. `samplerExternalOES` and `sampler2D`) pointing to
 * the same texture unit cause `glDrawArrays` to fail with `GL_INVALID_OPERATION` and render a
 * blank live viewfinder on strict ES 3.0 drivers such as Qualcomm Adreno.
 */
class FilmPreviewShaderValidationTest {

    @Test
    fun mainFragmentShaderSamplersAllHaveDistinctAssignedTextureUnits() {
        val samplerRegex = Regex("""uniform\s+(sampler\w+)\s+(\w+)\s*;""")
        val declaredSamplers = samplerRegex.findAll(FilmPreviewRenderer.FRAGMENT)
            .map { it.groupValues[1] to it.groupValues[2] }
            .toList()

        assertTrue("Expected at least 4 samplers in main film fragment shader", declaredSamplers.size >= 4)

        val unitsBySamplerType = mutableMapOf<Int, MutableSet<String>>()
        for ((samplerType, uniformName) in declaredSamplers) {
            val unit = FilmPreviewRenderer.MAIN_PROGRAM_SAMPLER_UNITS[uniformName]
            assertNotNull("Sampler uniform '$uniformName' ($samplerType) must have a pinned texture unit", unit)
            unitsBySamplerType.getOrPut(unit!!) { mutableSetOf() }.add(samplerType)
        }

        for ((unit, types) in unitsBySamplerType) {
            assertEquals(
                "Texture unit $unit cannot be shared by multiple sampler types: $types",
                1,
                types.size,
            )
        }

        // Also ensure every declared sampler has its own distinct texture unit
        val assignedUnits = declaredSamplers.map { FilmPreviewRenderer.MAIN_PROGRAM_SAMPLER_UNITS.getValue(it.second) }
        assertEquals("All main-shader samplers must use distinct texture units", assignedUnits.size, assignedUnits.toSet().size)
    }
}
