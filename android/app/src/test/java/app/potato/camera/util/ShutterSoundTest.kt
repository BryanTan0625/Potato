package app.potato.camera.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class ShutterSoundTest {

    private val synthesizer = SynthesizedShutterSoundSource()
    private val sampleRate = ShutterSoundSource.DEFAULT_SAMPLE_RATE

    @Test
    fun `preset catalog exposes default classic plus six iconic camera brands`() {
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
            assertTrue("Preset ${preset.name} must fit within 1500 ms shot cadence", preset.durationMs < 1500)
        }
    }

    @Test
    fun `potato classic preserves original leaf shutter and ratchet waveform bit for bit`() {
        val actual = synthesizer.loadPcm16(ShutterSoundPreset.POTATO_CLASSIC, sampleRate)
        val expected = originalPotatoShutterPcm(sampleRate)
        assertEquals(expected.size, actual.size)
        assertArrayEquals(expected, actual)
    }

    @Test
    fun `all presets synthesize deterministic non-clipping pcm within expected duration`() {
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

            // Newly synthesized presets should be DC-balanced (mean near zero)
            if (preset != ShutterSoundPreset.POTATO_CLASSIC) {
                val dcOffset = first.sumOf { it.toLong() }.toDouble() / (first.size * Short.MAX_VALUE)
                assertTrue(
                    "${preset.name} DC offset should be negligible (dc=$dcOffset)",
                    abs(dcOffset) < 0.01,
                )
            }
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `synthesizer rejects invalid sample rates`() {
        synthesizer.loadPcm16(ShutterSoundPreset.LEICA_M6, sampleRate = 0)
    }

    @Test
    fun `camera presets produce acoustically distinct loudness, brightness, and motor tails`() {
        val leica = synthesizer.loadPcm16(ShutterSoundPreset.LEICA_M6, sampleRate)
        val nikon = synthesizer.loadPcm16(ShutterSoundPreset.NIKON_FM2, sampleRate)
        val contax = synthesizer.loadPcm16(ShutterSoundPreset.CONTAX_T2, sampleRate)
        val hasselblad = synthesizer.loadPcm16(ShutterSoundPreset.HASSELBLAD_500CM, sampleRate)
        val pentax = synthesizer.loadPcm16(ShutterSoundPreset.PENTAX_67, sampleRate)
        val polaroid = synthesizer.loadPcm16(ShutterSoundPreset.POLAROID_SX70, sampleRate)

        // Leica M6 is whisper-quiet compared to the thunderous Pentax 67
        assertTrue(
            "Leica M6 peak (${peakNorm(leica)}) should be quieter than Pentax 67 (${peakNorm(pentax)})",
            peakNorm(leica) < peakNorm(pentax) * 0.75,
        )
        assertTrue(
            "Leica M6 RMS (${rmsNorm(leica)}) should be lower than Pentax 67 (${rmsNorm(pentax)})",
            rmsNorm(leica) < rmsNorm(pentax) * 0.60,
        )

        // Nikon FM2 vertical titanium shutter has brighter high-frequency content than Pentax 67's deep boom
        assertTrue(
            "Nikon FM2 ZCR (${zeroCrossingRate(nikon)}) should exceed Pentax 67 (${zeroCrossingRate(pentax)})",
            zeroCrossingRate(nikon) > zeroCrossingRate(pentax) * 1.4,
        )

        // Manual medium-format bodies have longer mechanical sequences than 35mm rangefinder Leica M6
        assertTrue(hasselblad.size > leica.size * 2)
        assertTrue(pentax.size > leica.size * 2)

        // Motorized cameras carry active energy during their motor/eject window
        val contaxMotorRms = rmsSlice(contax, startMs = 150, endMs = 400)
        assertTrue("Contax T2 motor advance should be audible (rms=$contaxMotorRms)", contaxMotorRms > 0.04)

        val polaroidEjectRms = rmsSlice(polaroid, startMs = 200, endMs = 850)
        assertTrue("Polaroid SX-70 roller eject should be audible (rms=$polaroidEjectRms)", polaroidEjectRms > 0.05)

        // Manual cameras do not play artificial post-shot motor tails
        assertFalse(ShutterSoundPreset.LEICA_M6.hasMotorTail)
        assertFalse(ShutterSoundPreset.NIKON_FM2.hasMotorTail)
        assertFalse(ShutterSoundPreset.HASSELBLAD_500CM.hasMotorTail)
        assertFalse(ShutterSoundPreset.PENTAX_67.hasMotorTail)
        assertTrue(ShutterSoundPreset.CONTAX_T2.hasMotorTail)
        assertTrue(ShutterSoundPreset.POLAROID_SX70.hasMotorTail)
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

    private fun rmsSlice(samples: ShortArray, startMs: Int, endMs: Int): Double {
        val from = (sampleRate * (startMs / 1000.0)).toInt().coerceIn(0, samples.size)
        val to = (sampleRate * (endMs / 1000.0)).toInt().coerceIn(from + 1, samples.size)
        var sumSq = 0.0
        for (i in from until to) {
            val v = samples[i].toDouble() / Short.MAX_VALUE
            sumSq += v * v
        }
        return sqrt(sumSq / (to - from))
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

    /** Reference copy of Potato's original AnalogShutterAudio PCM generator to guard against regressions. */
    private fun originalPotatoShutterPcm(sr: Int): ShortArray {
        val totalSamples = (sr * 0.52).toInt()
        val out = ShortArray(totalSamples)
        val rng = Random(1976)

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / sr
            var v = 0.0

            if (t < 0.022) {
                val env = exp(-t * 260.0)
                val body = sin(2.0 * PI * 1450.0 * t) * 0.45 + sin(2.0 * PI * 620.0 * t) * 0.35
                val transient = (rng.nextDouble() * 2.0 - 1.0) * 0.65
                v += (body + transient) * env * 0.85
            }

            if (t >= 0.028 && t < 0.068) {
                val dt = t - 0.028
                val env = exp(-dt * 190.0)
                val body = sin(2.0 * PI * 420.0 * dt) * 0.55 + sin(2.0 * PI * 980.0 * dt) * 0.25
                val transient = (rng.nextDouble() * 2.0 - 1.0) * 0.45
                v += (body + transient) * env * 0.72
            }

            if (t >= 0.14 && t < 0.49) {
                val dt = t - 0.14
                val toothPhase = (dt * 28.0) % 1.0
                val toothTime = toothPhase / 28.0
                if (toothTime < 0.008) {
                    val env = exp(-toothTime * 520.0) * (1.0 - (dt / 0.36).coerceIn(0.0, 1.0) * 0.35)
                    val tick = sin(2.0 * PI * 2100.0 * toothTime) * 0.4 + (rng.nextDouble() * 2.0 - 1.0) * 0.5
                    v += tick * env * 0.16
                }
            }

            val clamped = v.coerceIn(-0.98, 0.98)
            out[i] = (clamped * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }
}
