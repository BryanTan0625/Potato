package app.potato.camera.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class ShutterSoundTest {

    private val synthesizer = SynthesizedShutterSoundSource()
    private val sampleRate = ShutterSoundSource.DEFAULT_SAMPLE_RATE

    @Test
    fun `preset catalog exposes default classic plus six iconic camera brands without film-loading tails`() {
        assertEquals(7, ShutterSoundPreset.entries.size)
        assertEquals(ShutterSoundPreset.POTATO_CLASSIC, ShutterSoundPreset.DEFAULT)
        assertTrue(ShutterSoundPreset.POTATO_CLASSIC.isDefault)
        assertEquals(6, ShutterSoundPreset.CAMERA_BRANDS.size)
        assertFalse(ShutterSoundPreset.CAMERA_BRANDS.contains(ShutterSoundPreset.POTATO_CLASSIC))

        assertEquals(
            listOf(
                "Leica M6",
                "Nikon FM2",
                "Contax T2",
                "Hasselblad 500C/M",
                "Pentax 67",
                "Polaroid SX-70",
            ),
            ShutterSoundPreset.CAMERA_BRANDS.map { it.displayName },
        )

        assertEquals(ShutterSoundPreset.POTATO_CLASSIC, ShutterSoundPreset.fromRaw(null))
        assertEquals(ShutterSoundPreset.POTATO_CLASSIC, ShutterSoundPreset.fromRaw("UNKNOWN_CAMERA"))
        ShutterSoundPreset.entries.forEach { preset ->
            assertEquals(preset, ShutterSoundPreset.fromRaw(preset.name))
            assertTrue(preset.displayName.isNotBlank())
            assertTrue(preset.formatTag.isNotBlank())
            assertTrue(preset.subtitle.isNotBlank())
            // Pure shutter sounds only (no long film-winding / motor-loading / eject tails)
            assertTrue("Preset ${preset.name} should be a crisp pure shutter (<= 220 ms)", preset.durationMs <= 220)
        }
    }

    @Test
    fun `all presets synthesize deterministic, dc-balanced, non-clipping pcm within expected duration`() {
        ShutterSoundPreset.entries.forEach { preset ->
            val first = synthesizer.loadPcm16(preset, sampleRate)
            val second = synthesizer.loadPcm16(preset, sampleRate)
            assertArrayEquals("${preset.name} synthesis must be deterministic", first, second)

            val expectedSamples = (sampleRate * (preset.durationMs / 1000.0)).toInt()
            assertTrue(
                "${preset.name} sample length ${first.size} should match ~$expectedSamples",
                abs(first.size - expectedSamples) <= 2,
            )

            val peak = peakNorm(first)
            assertTrue("${preset.name} should not be silent (peak=$peak)", peak > 0.45)
            assertTrue("${preset.name} should not hard-clip (peak=$peak)", peak <= 0.985)

            // Final sample should settle quietly so AudioTrack stop never pops
            assertTrue(
                "${preset.name} final sample should settle near zero",
                abs(first.last().toInt()) < 400,
            )

            val dcOffset = first.sumOf { it.toLong() }.toDouble() / (first.size * Short.MAX_VALUE)
            assertTrue(
                "${preset.name} DC offset should be negligible (dc=$dcOffset)",
                abs(dcOffset) < 0.01,
            )
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `synthesizer rejects invalid sample rates`() {
        synthesizer.loadPcm16(ShutterSoundPreset.LEICA_M6, sampleRate = 0)
    }

    @Test
    fun `camera presets produce acoustically distinct loudness, brightness, and mechanical cadence`() {
        val leica = synthesizer.loadPcm16(ShutterSoundPreset.LEICA_M6, sampleRate)
        val nikon = synthesizer.loadPcm16(ShutterSoundPreset.NIKON_FM2, sampleRate)
        val contax = synthesizer.loadPcm16(ShutterSoundPreset.CONTAX_T2, sampleRate)
        val hasselblad = synthesizer.loadPcm16(ShutterSoundPreset.HASSELBLAD_500CM, sampleRate)
        val pentax = synthesizer.loadPcm16(ShutterSoundPreset.PENTAX_67, sampleRate)
        val polaroid = synthesizer.loadPcm16(ShutterSoundPreset.POLAROID_SX70, sampleRate)

        // Leica M6 is whisper-quiet compared to the thunderous Pentax 67
        assertTrue(
            "Leica M6 peak (${peakNorm(leica)}) should be quieter than Pentax 67 (${peakNorm(pentax)})",
            peakNorm(leica) < peakNorm(pentax) * 0.72,
        )
        assertTrue(
            "Leica M6 RMS (${rmsNorm(leica)}) should be lower than Pentax 67 (${rmsNorm(pentax)})",
            rmsNorm(leica) < rmsNorm(pentax) * 0.70,
        )

        // Nikon FM2 vertical titanium shutter has brighter high-frequency content than Pentax 67's deep slap
        assertTrue(
            "Nikon FM2 ZCR (${zeroCrossingRate(nikon)}) should exceed Pentax 67 (${zeroCrossingRate(pentax)})",
            zeroCrossingRate(nikon) > zeroCrossingRate(pentax) * 1.25,
        )

        // Contax T2 is the briefest compact leaf click; medium-format SLRs have longer mechanical cascades
        assertTrue(contax.size < leica.size)
        assertTrue(leica.size < nikon.size)
        assertTrue(hasselblad.size > nikon.size)
        assertTrue(pentax.size > nikon.size)
        assertTrue(polaroid.size < hasselblad.size)
    }

    @Test
    fun `haptic profiles are immutable, well-formed, and scale with camera shutter weight`() {
        ShutterSoundPreset.entries.forEach { preset ->
            val timings = preset.hapticTimingsMs()
            val amplitudes = preset.hapticAmplitudes()
            assertTrue("${preset.name} timings must not be empty", timings.isNotEmpty())
            assertEquals(
                "${preset.name} timings & amplitudes length mismatch",
                timings.size,
                amplitudes.size,
            )
            assertTrue(timings.all { it >= 0L })
            assertTrue(amplitudes.all { it in 0..255 })
            assertTrue("${preset.name} must have at least one non-zero haptic pulse", amplitudes.any { it > 0 })

            // Verify defensive copy protects enum state from external mutation
            val originalAmp = amplitudes[1]
            amplitudes[1] = 0
            assertEquals(originalAmp, preset.hapticAmplitudes()[1])
        }

        val leicaMax = ShutterSoundPreset.LEICA_M6.hapticAmplitudes().max()
        val nikonMax = ShutterSoundPreset.NIKON_FM2.hapticAmplitudes().max()
        val hasselbladMax = ShutterSoundPreset.HASSELBLAD_500CM.hapticAmplitudes().max()
        val pentaxMax = ShutterSoundPreset.PENTAX_67.hapticAmplitudes().max()
        assertTrue(leicaMax < nikonMax)
        assertTrue(nikonMax < hasselbladMax)
        assertTrue(hasselbladMax < pentaxMax)
    }

    private fun peakNorm(samples: ShortArray): Double =
        samples.maxOf { abs(it.toInt()) } / Short.MAX_VALUE.toDouble()

    private fun rmsNorm(samples: ShortArray): Double {
        var sumSq = 0.0
        for (s in samples) {
            val v = s.toDouble() / Short.MAX_VALUE
            sumSq += v * v
        }
        return sqrt(sumSq / samples.size)
    }

    private fun zeroCrossingRate(samples: ShortArray): Double {
        var crossings = 0
        for (i in 1 until samples.size) {
            if ((samples[i - 1] >= 0 && samples[i] < 0) || (samples[i - 1] < 0 && samples[i] >= 0)) {
                crossings++
            }
        }
        return crossings.toDouble() / samples.size
    }
}
