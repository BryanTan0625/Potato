package app.potato.camera.util

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random

/**
 * Abstraction over shutter PCM16 generation/loading.
 *
 * Defaults to [SynthesizedShutterSoundSource], while keeping a clean seam so real
 * recorded WAV/OGG assets can replace any preset without changing UI or settings code.
 */
interface ShutterSoundSource {
    fun loadPcm16(
        preset: ShutterSoundPreset,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
    ): ShortArray

    companion object {
        const val DEFAULT_SAMPLE_RATE = 44100
    }
}

/**
 * Physical-modelling DSP synthesizer for Potato's 7 film camera shutter presets.
 *
 * Uses RBJ biquad filters, modal body resonators, and phase-accumulated motor/gear trains
 * to capture each camera's authentic mechanical sequence:
 *  - Manual bodies (Leica M6, Nikon FM2, Hasselblad 500C/M, Pentax 67): pure shutter + mirror actuation.
 *  - Motorized bodies (Contax T2, Polaroid SX-70): authentic built-in motor advance / roller eject.
 *  - Potato Classic: bit-for-bit preservation of Potato's original leaf shutter + film-wind sound.
 */
class SynthesizedShutterSoundSource : ShutterSoundSource {

    override fun loadPcm16(preset: ShutterSoundPreset, sampleRate: Int): ShortArray {
        require(sampleRate >= 8000) { "sampleRate must be >= 8000 Hz, got $sampleRate" }
        return when (preset) {
            ShutterSoundPreset.POTATO_CLASSIC -> buildPotatoClassicPcm(sampleRate)
            ShutterSoundPreset.LEICA_M6 -> buildLeicaM6Pcm(sampleRate)
            ShutterSoundPreset.NIKON_FM2 -> buildNikonFm2Pcm(sampleRate)
            ShutterSoundPreset.CONTAX_T2 -> buildContaxT2Pcm(sampleRate)
            ShutterSoundPreset.HASSELBLAD_500CM -> buildHasselblad500cmPcm(sampleRate)
            ShutterSoundPreset.PENTAX_67 -> buildPentax67Pcm(sampleRate)
            ShutterSoundPreset.POLAROID_SX70 -> buildPolaroidSx70Pcm(sampleRate)
        }
    }

    // ------------------------------------------------------------------ 1. Potato Classic (Original)

    /**
     * Exact preservation of Potato's original mechanical leaf-shutter click + soft ratchet wind.
     */
    private fun buildPotatoClassicPcm(sampleRate: Int): ShortArray {
        val totalSamples = (sampleRate * 0.52).toInt()
        val out = ShortArray(totalSamples)
        val rng = Random(1976)

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / sampleRate
            var v = 0.0

            // 1. Leaf-shutter opening snap at t = 0
            if (t < 0.022) {
                val env = exp(-t * 260.0)
                val body = sin(2.0 * PI * 1450.0 * t) * 0.45 + sin(2.0 * PI * 620.0 * t) * 0.35
                val transient = (rng.nextDouble() * 2.0 - 1.0) * 0.65
                v += (body + transient) * env * 0.85
            }

            // 2. Second curtain / blade closing dampened thud at t = 28 ms
            if (t >= 0.028 && t < 0.068) {
                val dt = t - 0.028
                val env = exp(-dt * 190.0)
                val body = sin(2.0 * PI * 420.0 * dt) * 0.55 + sin(2.0 * PI * 980.0 * dt) * 0.25
                val transient = (rng.nextDouble() * 2.0 - 1.0) * 0.45
                v += (body + transient) * env * 0.72
            }

            // 3. Soft mechanical film-advance gear ratchet ticks (140 ms .. 490 ms)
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

    // ------------------------------------------------------------------ 2. Leica M6 (35mm Rangefinder)

    /**
     * Whisper-quiet horizontal rubberized silk/cloth focal-plane shutter with zero mirror slap.
     * Dominant energy lives cleanly in 500 Hz .. 2.5 kHz, intentionally refined & restrained (~0.65 peak).
     */
    private fun buildLeicaM6Pcm(sampleRate: Int): ShortArray {
        val buf = DoubleArray((sampleRate * 0.140).toInt())
        val rng = Random(1954)

        // Stage 1 (0..16 ms): Delicate brass shutter-release pin & escapement micro-tick
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.016,
            attackSec = 0.0006,
            decayRate = 340.0,
            filter = Biquad.bandPass(1650.0, 2.2, sampleRate),
            gain = 0.28,
            rng = rng,
        )
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.001,
            durationSec = 0.018,
            modes = arrayOf(
                Mode(freqHz = 1280.0, pitchDrop = 1.06, decayRate = 290.0, amp = 0.14),
                Mode(freqHz = 2150.0, pitchDrop = 1.04, decayRate = 360.0, amp = 0.08),
            ),
        )

        // Stage 2 (10..42 ms): First silk/cloth curtain sliding softly across the film gate -> rubber stop
        addClothZip(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.010,
            durationSec = 0.026,
            centerHz = 1250.0,
            q = 1.3,
            gain = 0.34,
            rng = rng,
        )
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.032,
            durationSec = 0.028,
            modes = arrayOf(
                Mode(freqHz = 410.0, pitchDrop = 1.12, decayRate = 185.0, amp = 0.24),
                Mode(freqHz = 890.0, pitchDrop = 1.08, decayRate = 230.0, amp = 0.16),
                Mode(freqHz = 1520.0, pitchDrop = 1.05, decayRate = 280.0, amp = 0.09),
            ),
        )

        // Stage 3 (44..95 ms): Second cloth curtain closing — slightly warmer, muffled "thwip-tuk"
        addClothZip(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.044,
            durationSec = 0.024,
            centerHz = 980.0,
            q = 1.4,
            gain = 0.28,
            rng = rng,
        )
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.064,
            durationSec = 0.036,
            modes = arrayOf(
                Mode(freqHz = 330.0, pitchDrop = 1.14, decayRate = 155.0, amp = 0.30),
                Mode(freqHz = 720.0, pitchDrop = 1.08, decayRate = 210.0, amp = 0.18),
                Mode(freqHz = 1340.0, pitchDrop = 1.04, decayRate = 270.0, amp = 0.08),
            ),
        )
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.063,
            durationSec = 0.024,
            attackSec = 0.001,
            decayRate = 210.0,
            filter = Biquad.lowPass(1900.0, 0.9, sampleRate),
            gain = 0.24,
            rng = rng,
        )

        // Keep Leica authentically gentle compared to loud SLRs
        return finalizeBuffer(buf, sampleRate, targetPeak = 0.64, softDrive = 1.05)
    }

    // ------------------------------------------------------------------ 3. Nikon FM2 (35mm Titanium SLR)

    /**
     * Crisp, dry, authoritative 35mm SLR: sharp mirror-up snap + vertical honeycomb titanium
     * metal shutter blades ("clack-ping" across 2.5 kHz .. 7.5 kHz) + swift mirror return.
     */
    private fun buildNikonFm2Pcm(sampleRate: Int): ShortArray {
        val buf = DoubleArray((sampleRate * 0.180).toInt())
        val rng = Random(1982)

        // Stage 1 (0..28 ms): Crisp SLR mirror-up punch + mechanical latch release
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.032,
            modes = arrayOf(
                Mode(freqHz = 250.0, pitchDrop = 1.22, decayRate = 170.0, amp = 0.42),
                Mode(freqHz = 590.0, pitchDrop = 1.15, decayRate = 210.0, amp = 0.36),
                Mode(freqHz = 1620.0, pitchDrop = 1.08, decayRate = 260.0, amp = 0.24),
            ),
        )
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.022,
            attackSec = 0.0003,
            decayRate = 280.0,
            filter = Biquad.bandPass(3100.0, 1.4, sampleRate),
            gain = 0.62,
            rng = rng,
        )

        // Stage 2 (15..68 ms): Vertical titanium honeycomb shutter blades — signature bright "clack-ping"
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.015,
            durationSec = 0.028,
            attackSec = 0.00025,
            decayRate = 250.0,
            filter = Biquad.highPass(2400.0, 0.85, sampleRate),
            gain = 0.78,
            rng = rng,
        )
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.016,
            durationSec = 0.056,
            modes = arrayOf(
                Mode(freqHz = 2880.0, pitchDrop = 1.05, decayRate = 115.0, amp = 0.34),
                Mode(freqHz = 4560.0, pitchDrop = 1.03, decayRate = 135.0, amp = 0.28),
                Mode(freqHz = 6750.0, pitchDrop = 1.02, decayRate = 175.0, amp = 0.18),
            ),
        )

        // Stage 3 (56..135 ms): Mirror return snap-back against resting foam & steel stop
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.056,
            durationSec = 0.068,
            modes = arrayOf(
                Mode(freqHz = 330.0, pitchDrop = 1.18, decayRate = 145.0, amp = 0.38),
                Mode(freqHz = 1180.0, pitchDrop = 1.09, decayRate = 195.0, amp = 0.26),
                Mode(freqHz = 3950.0, pitchDrop = 1.04, decayRate = 180.0, amp = 0.22),
                Mode(freqHz = 5620.0, pitchDrop = 1.02, decayRate = 210.0, amp = 0.12),
            ),
        )
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.055,
            durationSec = 0.030,
            attackSec = 0.0004,
            decayRate = 230.0,
            filter = Biquad.bandPass(4200.0, 1.3, sampleRate),
            gain = 0.52,
            rng = rng,
        )

        return finalizeBuffer(buf, sampleRate, targetPeak = 0.94, softDrive = 1.25)
    }

    // ------------------------------------------------------------------ 4. Contax T2 (90s Luxury P&S)

    /**
     * Damped electronic program leaf shutter housed inside a dense titanium shell (< 28 ms click),
     * followed immediately by the unmistakable 90s compact DC micro-motor film-advance zip.
     */
    private fun buildContaxT2Pcm(sampleRate: Int): ShortArray {
        val buf = DoubleArray((sampleRate * 0.520).toInt())
        val rng = Random(1990)

        // Stage 1 (0..26 ms): Tightly damped, refined leaf shutter micro-click in titanium shell
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.020,
            modes = arrayOf(
                Mode(freqHz = 1320.0, pitchDrop = 1.06, decayRate = 340.0, amp = 0.36),
                Mode(freqHz = 2680.0, pitchDrop = 1.04, decayRate = 390.0, amp = 0.28),
                Mode(freqHz = 4150.0, pitchDrop = 1.02, decayRate = 450.0, amp = 0.14),
            ),
        )
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.014,
            attackSec = 0.0003,
            decayRate = 420.0,
            filter = Biquad.bandPass(2400.0, 1.8, sampleRate),
            gain = 0.42,
            rng = rng,
        )

        // Tiny second blade closing tick at 15 ms
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.015,
            durationSec = 0.015,
            modes = arrayOf(
                Mode(freqHz = 1080.0, pitchDrop = 1.05, decayRate = 360.0, amp = 0.22),
                Mode(freqHz = 2250.0, pitchDrop = 1.03, decayRate = 420.0, amp = 0.16),
            ),
        )

        // Stage 2 (62..458 ms): High-speed 90s compact DC micro-motor + nylon gear train film advance
        val motorStart = (sampleRate * 0.062).toInt()
        val motorEnd = (sampleRate * 0.458).toInt().coerceAtMost(buf.size)
        val motorLen = (motorEnd - motorStart).coerceAtLeast(1)
        val motorFilter = Biquad.bandPass(1350.0, 1.1, sampleRate)
        val gearHissFilter = Biquad.bandPass(3200.0, 1.8, sampleRate)
        var phase = 0.0
        var sprocketPhase = 0.0

        for (idx in motorStart until motorEnd) {
            val u = (idx - motorStart).toDouble() / motorLen
            val dt = (idx - motorStart).toDouble() / sampleRate

            // Spin-up (0..12%), steady zip (12..86%), brisk motor brake chirp (86..100%)
            val speedNorm = when {
                u < 0.12 -> 0.58 + 0.42 * sin((u / 0.12) * (PI / 2.0))
                u < 0.86 -> 1.0 + 0.025 * sin(2.0 * PI * 9.0 * dt)
                else -> {
                    val b = (u - 0.86) / 0.14
                    1.0 - 0.55 * b * b
                }
            }
            val env = when {
                u < 0.07 -> u / 0.07
                u < 0.88 -> 1.0
                else -> (1.0 - (u - 0.88) / 0.12).coerceIn(0.0, 1.0)
            }

            val freq = 860.0 * speedNorm
            phase += 2.0 * PI * freq / sampleRate
            sprocketPhase += 2.0 * PI * (46.0 * speedNorm) / sampleRate

            // Coreless DC motor + helical nylon gear harmonics
            val harmonicTone =
                sin(phase) * 0.48 +
                    sin(phase * 2.0) * 0.34 +
                    sin(phase * 3.0) * 0.18 +
                    sin(phase * 4.0) * 0.08
            val sprocketMod = 0.84 + 0.16 * sin(sprocketPhase)
            val motorBody = motorFilter.process(harmonicTone * sprocketMod)
            val gearWhir = gearHissFilter.process(rng.nextDouble() * 2.0 - 1.0) * 0.24

            buf[idx] += (motorBody * 0.42 + gearWhir) * env
        }

        // Stage 3 (448..485 ms): Film-frame registration solenoid brake click
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.448,
            durationSec = 0.026,
            modes = arrayOf(
                Mode(freqHz = 920.0, pitchDrop = 1.08, decayRate = 290.0, amp = 0.20),
                Mode(freqHz = 2480.0, pitchDrop = 1.04, decayRate = 360.0, amp = 0.14),
            ),
        )

        return finalizeBuffer(buf, sampleRate, targetPeak = 0.86, softDrive = 1.15)
    }

    // ------------------------------------------------------------------ 5. Hasselblad 500C/M (6×6 MF)

    /**
     * Multi-stage medium-format V-system mechanical symphony:
     * 1) Pre-close latch, 2) Mirror swing + twin rear barn-door baffles opening (hollow metallic
     * box resonance "KAH-CHUNCK"), 3) Synchro-Compur lens leaf shutter firing, 4) Baffle close.
     */
    private fun buildHasselblad500cmPcm(sampleRate: Int): ShortArray {
        val buf = DoubleArray((sampleRate * 0.310).toInt())
        val rng = Random(1970)

        // Stage 1 (0..32 ms): Lens leaf-shutter pre-close & body trigger linkage
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.028,
            modes = arrayOf(
                Mode(freqHz = 1750.0, pitchDrop = 1.08, decayRate = 280.0, amp = 0.28),
                Mode(freqHz = 3320.0, pitchDrop = 1.04, decayRate = 340.0, amp = 0.18),
            ),
        )
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.018,
            attackSec = 0.0004,
            decayRate = 310.0,
            filter = Biquad.bandPass(2600.0, 1.7, sampleRate),
            gain = 0.36,
            rng = rng,
        )

        // Stage 2 (26..135 ms): Big mirror swing + rear barn-door auxiliary baffles — deep hollow KAH-CHUNCK
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.026,
            durationSec = 0.115,
            modes = arrayOf(
                // Hollow aluminum 6x6 cube cavity resonance (upper-bass strong for phone speakers)
                Mode(freqHz = 148.0, pitchDrop = 1.24, decayRate = 58.0, amp = 0.62),
                Mode(freqHz = 268.0, pitchDrop = 1.18, decayRate = 74.0, amp = 0.54),
                Mode(freqHz = 495.0, pitchDrop = 1.12, decayRate = 102.0, amp = 0.36),
                Mode(freqHz = 1140.0, pitchDrop = 1.07, decayRate = 145.0, amp = 0.26),
                Mode(freqHz = 2180.0, pitchDrop = 1.04, decayRate = 190.0, amp = 0.16),
            ),
        )
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.026,
            durationSec = 0.065,
            attackSec = 0.0012,
            decayRate = 115.0,
            filter = Biquad.bandPass(920.0, 0.9, sampleRate),
            gain = 0.72,
            rng = rng,
        )

        // Stage 3 (96..158 ms): Synchro-Compur lens leaf shutter firing — crisp metallic clockwork snap
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.096,
            durationSec = 0.052,
            modes = arrayOf(
                Mode(freqHz = 1980.0, pitchDrop = 1.06, decayRate = 175.0, amp = 0.34),
                Mode(freqHz = 4120.0, pitchDrop = 1.03, decayRate = 215.0, amp = 0.24),
                Mode(freqHz = 640.0, pitchDrop = 1.10, decayRate = 160.0, amp = 0.20),
            ),
        )
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.095,
            durationSec = 0.026,
            attackSec = 0.0004,
            decayRate = 240.0,
            filter = Biquad.bandPass(3100.0, 1.5, sampleRate),
            gain = 0.50,
            rng = rng,
        )

        // Stage 4 (162..285 ms): Twin rear barn-door baffles snapping shut — heavy industrial clunk
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.162,
            durationSec = 0.118,
            modes = arrayOf(
                Mode(freqHz = 175.0, pitchDrop = 1.20, decayRate = 68.0, amp = 0.46),
                Mode(freqHz = 385.0, pitchDrop = 1.14, decayRate = 92.0, amp = 0.38),
                Mode(freqHz = 960.0, pitchDrop = 1.08, decayRate = 135.0, amp = 0.24),
                Mode(freqHz = 1840.0, pitchDrop = 1.05, decayRate = 185.0, amp = 0.14),
            ),
        )
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.161,
            durationSec = 0.052,
            attackSec = 0.001,
            decayRate = 135.0,
            filter = Biquad.bandPass(1150.0, 1.0, sampleRate),
            gain = 0.56,
            rng = rng,
        )

        return finalizeBuffer(buf, sampleRate, targetPeak = 0.96, softDrive = 1.45)
    }

    // ------------------------------------------------------------------ 6. Pentax 67 (6×7 MF Beast)

    /**
     * Infamously thunderous 6×7 medium-format SLR: seismic giant mirror slam, wide horizontal
     * cloth focal-plane curtains whipping across the giant gate, and heavy mirror-return boom.
     */
    private fun buildPentax67Pcm(sampleRate: Int): ShortArray {
        val buf = DoubleArray((sampleRate * 0.340).toInt())
        val rng = Random(1969)

        // Stage 1 (0..115 ms): Giant mirror slamming upward into top chassis — massive KA-THUMP
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.125,
            modes = arrayOf(
                Mode(freqHz = 112.0, pitchDrop = 1.32, decayRate = 48.0, amp = 0.78),
                Mode(freqHz = 198.0, pitchDrop = 1.24, decayRate = 62.0, amp = 0.72),
                Mode(freqHz = 345.0, pitchDrop = 1.16, decayRate = 88.0, amp = 0.52),
                Mode(freqHz = 820.0, pitchDrop = 1.10, decayRate = 125.0, amp = 0.34),
                Mode(freqHz = 1780.0, pitchDrop = 1.06, decayRate = 170.0, amp = 0.24),
            ),
        )
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.075,
            attackSec = 0.0005,
            decayRate = 92.0,
            filter = Biquad.lowPass(3600.0, 0.8, sampleRate),
            gain = 0.95,
            rng = rng,
        )

        // Stage 2 (48..140 ms): Massive 6×7 horizontal cloth focal-plane curtain whipping & stopping
        addClothZip(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.048,
            durationSec = 0.042,
            centerHz = 1480.0,
            q = 0.85,
            gain = 0.70,
            rng = rng,
        )
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.084,
            durationSec = 0.064,
            modes = arrayOf(
                Mode(freqHz = 235.0, pitchDrop = 1.18, decayRate = 95.0, amp = 0.44),
                Mode(freqHz = 690.0, pitchDrop = 1.10, decayRate = 140.0, amp = 0.32),
                Mode(freqHz = 2450.0, pitchDrop = 1.05, decayRate = 185.0, amp = 0.20),
            ),
        )

        // Stage 3 (138..315 ms): Giant mirror crashing back down with resonant spring chassis ring
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.138,
            durationSec = 0.175,
            modes = arrayOf(
                Mode(freqHz = 126.0, pitchDrop = 1.28, decayRate = 46.0, amp = 0.72),
                Mode(freqHz = 245.0, pitchDrop = 1.20, decayRate = 64.0, amp = 0.62),
                Mode(freqHz = 470.0, pitchDrop = 1.12, decayRate = 88.0, amp = 0.42),
                Mode(freqHz = 745.0, pitchDrop = 1.05, decayRate = 65.0, amp = 0.24), // subtle heavy spring twang
                Mode(freqHz = 1620.0, pitchDrop = 1.06, decayRate = 145.0, amp = 0.22),
            ),
        )
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.137,
            durationSec = 0.080,
            attackSec = 0.0006,
            decayRate = 85.0,
            filter = Biquad.bandPass(1300.0, 0.75, sampleRate),
            gain = 0.88,
            rng = rng,
        )

        // Stronger soft-saturation drive gives realistic physical shockwave punch on phone speakers
        return finalizeBuffer(buf, sampleRate, targetPeak = 0.98, softDrive = 1.85)
    }

    // ------------------------------------------------------------------ 7. Polaroid SX-70 (Instant SLR)

    /**
     * Folding integral instant SLR: soft electronic sector shutter click + mirror flip,
     * straight into the unmistakable ~920 ms geared DC motor & stainless-steel roller film eject.
     */
    private fun buildPolaroidSx70Pcm(sampleRate: Int): ShortArray {
        val buf = DoubleArray((sampleRate * 1.080).toInt())
        val rng = Random(1972)

        // Stage 1 (0..36 ms): Electronic solenoid + folding mirror flip + sector leaf click
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.024,
            modes = arrayOf(
                Mode(freqHz = 480.0, pitchDrop = 1.12, decayRate = 220.0, amp = 0.34),
                Mode(freqHz = 1420.0, pitchDrop = 1.06, decayRate = 280.0, amp = 0.26),
                Mode(freqHz = 2850.0, pitchDrop = 1.03, decayRate = 340.0, amp = 0.14),
            ),
        )
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.018,
            attackSec = 0.0005,
            decayRate = 290.0,
            filter = Biquad.bandPass(1600.0, 1.5, sampleRate),
            gain = 0.34,
            rng = rng,
        )

        // Tiny relay engage tick at 56 ms as motor kicks in
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.056,
            durationSec = 0.020,
            modes = arrayOf(
                Mode(freqHz = 760.0, pitchDrop = 1.10, decayRate = 250.0, amp = 0.24),
                Mode(freqHz = 1950.0, pitchDrop = 1.05, decayRate = 310.0, amp = 0.16),
            ),
        )

        // Stage 2 (62..975 ms): Geared DC motor & stainless-steel spread rollers ejecting instant film
        val ejectStart = (sampleRate * 0.062).toInt()
        val ejectEnd = (sampleRate * 0.975).toInt().coerceAtMost(buf.size)
        val ejectLen = (ejectEnd - ejectStart).coerceAtLeast(1)
        val gearFilter = Biquad.bandPass(860.0, 0.95, sampleRate)
        val bodyResFilter = Biquad.bandPass(410.0, 1.6, sampleRate)
        val rollerPaperFilter = Biquad.bandPass(2650.0, 1.3, sampleRate)

        var motorPhase = 0.0
        var toothPhase = 0.0
        var rollerPhase = 0.0

        for (idx in ejectStart until ejectEnd) {
            val u = (idx - ejectStart).toDouble() / ejectLen

            // Realistic load curve: spin up -> dip slightly as pod bursts through spread rollers -> free lift -> stop
            val loadSpeed = when {
                u < 0.07 -> 0.62 + 0.38 * sin((u / 0.07) * (PI / 2.0))
                u < 0.22 -> 1.0 - 0.12 * ((u - 0.07) / 0.15)
                u < 0.76 -> 0.88 + 0.03 * sin(2.0 * PI * 3.5 * u)
                u < 0.93 -> 0.88 + 0.18 * ((u - 0.76) / 0.17)
                else -> {
                    val b = (u - 0.93) / 0.07
                    1.06 - 0.42 * b * b
                }
            }

            val env = when {
                u < 0.04 -> u / 0.04
                u < 0.94 -> 1.0
                else -> (1.0 - (u - 0.94) / 0.06).coerceIn(0.0, 1.0)
            }

            val baseHz = 455.0 * loadSpeed
            motorPhase += 2.0 * PI * baseHz / sampleRate
            toothPhase += 2.0 * PI * (64.0 * loadSpeed) / sampleRate
            rollerPhase += 2.0 * PI * (18.0 * loadSpeed) / sampleRate

            // Spur gear whine: rich harmonics modulated by gear-tooth flutter
            val gearWave =
                sin(motorPhase) * 0.46 +
                    sin(motorPhase * 2.0) * 0.34 +
                    sin(motorPhase * 3.0) * 0.22 +
                    sin(motorPhase * 4.0) * 0.12
            val toothMod = 0.76 + 0.24 * sin(toothPhase)
            val rollerMod = 0.90 + 0.10 * sin(rollerPhase)

            val gearedWhir = gearFilter.process(gearWave * toothMod) * 0.42
            val housingHum = bodyResFilter.process(sin(motorPhase) * rollerMod) * 0.26
            val paperSlide = rollerPaperFilter.process(rng.nextDouble() * 2.0 - 1.0) * (0.18 + 0.07 * sin(toothPhase))

            buf[idx] += (gearedWhir + housingHum + paperSlide) * env
        }

        // Stage 3 (968..1040 ms): End-of-cycle micro-switch latch & mirror reset click
        addModalImpact(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.968,
            durationSec = 0.052,
            modes = arrayOf(
                Mode(freqHz = 380.0, pitchDrop = 1.15, decayRate = 140.0, amp = 0.34),
                Mode(freqHz = 1120.0, pitchDrop = 1.08, decayRate = 190.0, amp = 0.24),
                Mode(freqHz = 2340.0, pitchDrop = 1.04, decayRate = 250.0, amp = 0.14),
            ),
        )
        addFilteredNoiseBurst(
            buf = buf,
            sampleRate = sampleRate,
            startSec = 0.967,
            durationSec = 0.025,
            attackSec = 0.0005,
            decayRate = 210.0,
            filter = Biquad.bandPass(1700.0, 1.4, sampleRate),
            gain = 0.32,
            rng = rng,
        )

        return finalizeBuffer(buf, sampleRate, targetPeak = 0.88, softDrive = 1.25)
    }

    // ------------------------------------------------------------------ DSP Primitives

    private data class Mode(
        val freqHz: Double,
        val pitchDrop: Double,
        val decayRate: Double,
        val amp: Double,
    )

    private fun addModalImpact(
        buf: DoubleArray,
        sampleRate: Int,
        startSec: Double,
        durationSec: Double,
        modes: Array<Mode>,
    ) {
        val startIdx = (startSec * sampleRate).toInt().coerceAtLeast(0)
        val len = (durationSec * sampleRate).toInt()
        val endIdx = (startIdx + len).coerceAtMost(buf.size)
        if (startIdx >= endIdx) return

        val phases = DoubleArray(modes.size)
        for (i in startIdx until endIdx) {
            val dt = (i - startIdx).toDouble() / sampleRate
            val attack = (dt / 0.0005).coerceIn(0.0, 1.0)
            var sum = 0.0
            for (m in modes.indices) {
                val mode = modes[m]
                // Exponential pitch settle models physical impact stiffness
                val instFreq = mode.freqHz * (1.0 + (mode.pitchDrop - 1.0) * exp(-dt * 320.0))
                phases[m] += 2.0 * PI * instFreq / sampleRate
                sum += sin(phases[m]) * exp(-dt * mode.decayRate) * mode.amp
            }
            buf[i] += sum * attack
        }
    }

    private fun addFilteredNoiseBurst(
        buf: DoubleArray,
        sampleRate: Int,
        startSec: Double,
        durationSec: Double,
        attackSec: Double,
        decayRate: Double,
        filter: Biquad,
        gain: Double,
        rng: Random,
    ) {
        val startIdx = (startSec * sampleRate).toInt().coerceAtLeast(0)
        val len = (durationSec * sampleRate).toInt()
        val endIdx = (startIdx + len).coerceAtMost(buf.size)
        if (startIdx >= endIdx) return

        for (i in startIdx until endIdx) {
            val dt = (i - startIdx).toDouble() / sampleRate
            val attack = if (attackSec > 0.0) (dt / attackSec).coerceIn(0.0, 1.0) else 1.0
            val env = attack * exp(-dt * decayRate)
            val noise = rng.nextDouble() * 2.0 - 1.0
            buf[i] += filter.process(noise) * env * gain
        }
    }

    private fun addClothZip(
        buf: DoubleArray,
        sampleRate: Int,
        startSec: Double,
        durationSec: Double,
        centerHz: Double,
        q: Double,
        gain: Double,
        rng: Random,
    ) {
        val startIdx = (startSec * sampleRate).toInt().coerceAtLeast(0)
        val len = (durationSec * sampleRate).toInt().coerceAtLeast(1)
        val endIdx = (startIdx + len).coerceAtMost(buf.size)
        if (startIdx >= endIdx) return

        val filter = Biquad.bandPass(centerHz, q, sampleRate)
        for (i in startIdx until endIdx) {
            val u = (i - startIdx).toDouble() / len
            // Smooth Hann window captures silk/cloth sliding smoothly across the film gate
            val env = 0.5 * (1.0 - cos(2.0 * PI * u))
            val noise = rng.nextDouble() * 2.0 - 1.0
            buf[i] += filter.process(noise) * env * gain
        }
    }

    private fun finalizeBuffer(
        buf: DoubleArray,
        sampleRate: Int,
        targetPeak: Double,
        softDrive: Double,
    ): ShortArray {
        val n = buf.size
        if (n == 0) return ShortArray(0)

        // Remove any residual DC offset before saturation & normalization
        var mean = 0.0
        for (i in 0 until n) mean += buf[i]
        mean /= n

        // Apply gentle soft-saturation & find peak for deterministic normalization
        var maxAbs = 0.0
        for (i in 0 until n) {
            val driven = tanh((buf[i] - mean) * softDrive)
            buf[i] = driven
            val a = if (driven < 0.0) -driven else driven
            if (a > maxAbs) maxAbs = a
        }

        val norm = if (maxAbs > 1e-6) (targetPeak / maxAbs) else 1.0
        val fadeSamples = (sampleRate * 0.002).toInt().coerceIn(1, (n / 4).coerceAtLeast(1))

        val out = ShortArray(n)
        for (i in 0 until n) {
            var s = buf[i] * norm
            // Micro fade-out at buffer end to guarantee zero pop on AudioTrack stop
            if (i >= n - fadeSamples) {
                val rem = (n - 1 - i).toDouble() / fadeSamples
                s *= rem.coerceIn(0.0, 1.0)
            }
            val clamped = s.coerceIn(-0.98, 0.98)
            out[i] = (clamped * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }

    /**
     * Direct Form II Transposed RBJ biquad filter.
     */
    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double,
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        companion object {
            fun lowPass(fc: Double, q: Double, sampleRate: Int): Biquad {
                val clampedFc = fc.coerceIn(20.0, sampleRate * 0.45)
                val w0 = 2.0 * PI * clampedFc / sampleRate
                val cosW = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                return Biquad(
                    b0 = ((1.0 - cosW) * 0.5) / a0,
                    b1 = (1.0 - cosW) / a0,
                    b2 = ((1.0 - cosW) * 0.5) / a0,
                    a1 = (-2.0 * cosW) / a0,
                    a2 = (1.0 - alpha) / a0,
                )
            }

            fun highPass(fc: Double, q: Double, sampleRate: Int): Biquad {
                val clampedFc = fc.coerceIn(20.0, sampleRate * 0.45)
                val w0 = 2.0 * PI * clampedFc / sampleRate
                val cosW = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                return Biquad(
                    b0 = ((1.0 + cosW) * 0.5) / a0,
                    b1 = (-(1.0 + cosW)) / a0,
                    b2 = ((1.0 + cosW) * 0.5) / a0,
                    a1 = (-2.0 * cosW) / a0,
                    a2 = (1.0 - alpha) / a0,
                )
            }

            fun bandPass(fc: Double, q: Double, sampleRate: Int): Biquad {
                val clampedFc = fc.coerceIn(20.0, sampleRate * 0.45)
                val w0 = 2.0 * PI * clampedFc / sampleRate
                val cosW = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                return Biquad(
                    b0 = alpha / a0,
                    b1 = 0.0,
                    b2 = -alpha / a0,
                    a1 = (-2.0 * cosW) / a0,
                    a2 = (1.0 - alpha) / a0,
                )
            }
        }
    }
}
