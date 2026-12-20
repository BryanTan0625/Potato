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
 * Physical-modelling mechanical shutter synthesizer (pure shutter actuation only — zero film-loading
 * or motor-advance tails).
 *
 * Real camera shutters derive 85–95% of their acoustic energy from broadband impulsive mechanical
 * impacts (metal latches, mirror foam dampers, cloth/titanium curtains, leaf blades) colored by
 * the physical camera body's acoustic cavity — NOT sustained sine tones.
 *
 * Each preset therefore uses a three-stage acoustic model:
 *  1. **Broadband Mechanical Excitation:** Sub-millisecond collision impulses, shaped impact noise,
 *     cloth/blade friction glides, and realistic 1.5–4.5 ms contact micro-bounces.
 *  2. **Parallel Cavity Filter Bank + Mirror-Box Comb Coloration:** Biquad chassis/mirror-box/blade
 *     formants excited by the dry mechanical transients to create authentic wooden, brass, hollow
 *     die-cast, or titanium timbre without synthetic ringing.
 *  3. **Hand-Held Micro-Space:** Ultra-short damped early reflections (2–18 ms) placing the camera
 *     naturally in the photographer's hands.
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

    // ------------------------------------------------------------------ 1. Potato Classic (Pure Leaf)

    /**
     * Potato's classic leaf-shutter opening snap + dampened closing thud (film-wind tail removed).
     */
    private fun buildPotatoClassicPcm(sampleRate: Int): ShortArray {
        val totalSamples = (sampleRate * 0.080).toInt()
        val buf = DoubleArray(totalSamples)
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

            buf[i] = v
        }

        return finalizeBuffer(buf, sampleRate, targetPeak = 0.84, softDrive = 1.05)
    }

    // ------------------------------------------------------------------ 2. Leica M6 (35mm Rangefinder)

    /**
     * Whisper-quiet mechanical rangefinder (no mirror box!).
     * Crisp tiny release-pin click (0 ms) -> smooth rubberized silk first-curtain glide & rubber
     * stop (4..18 ms) -> slightly softer, warmer second-curtain close (24..42 ms).
     * Heavily damped vulcanite/brass body coloration; intentionally soft & discreet ("ts-k...tk").
     */
    private fun buildLeicaM6Pcm(sampleRate: Int): ShortArray {
        val dry = DoubleArray((sampleRate * 0.070).toInt())
        val rng = Random(1954)

        // 0 ms: Precision brass shutter-release escapement micro-click
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.006,
            decayRate = 720.0,
            spikeAmp = 0.30,
            noiseAmp = 0.42,
            filter = Biquad.bandPass(2400.0, 1.4, sampleRate),
            rng = rng,
        )

        // 3..15 ms: First rubberized silk/cloth curtain sliding quietly across the film gate
        addFrictionGlide(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.003,
            durationSec = 0.012,
            centerHz = 1650.0,
            q = 0.95,
            gain = 0.46,
            rng = rng,
        )

        // 14 ms: First curtain landing against soft rubber damper (+ subtle micro-rebound at 16.2 ms)
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.014,
            durationSec = 0.012,
            decayRate = 380.0,
            spikeAmp = 0.35,
            noiseAmp = 0.62,
            filter = Biquad.lowPass(2600.0, 0.85, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0165,
            durationSec = 0.007,
            decayRate = 540.0,
            spikeAmp = 0.14,
            noiseAmp = 0.24,
            filter = Biquad.bandPass(1100.0, 1.2, sampleRate),
            rng = rng,
        )

        // 23..34 ms: Second silk curtain closing (slightly duller & quieter)
        addFrictionGlide(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.023,
            durationSec = 0.011,
            centerHz = 1320.0,
            q = 1.0,
            gain = 0.38,
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.033,
            durationSec = 0.015,
            decayRate = 310.0,
            spikeAmp = 0.38,
            noiseAmp = 0.58,
            filter = Biquad.lowPass(2100.0, 0.8, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0355,
            durationSec = 0.009,
            decayRate = 480.0,
            spikeAmp = 0.15,
            noiseAmp = 0.24,
            filter = Biquad.bandPass(780.0, 1.3, sampleRate),
            rng = rng,
        )

        // Dense, heavily damped solid brass & leatherette rangefinder body (no hollow mirror box)
        val colored = applyCavityBank(
            dry = dry,
            sampleRate = sampleRate,
            dryMix = 0.24,
            formants = arrayOf(
                Formant(freqHz = 520.0, q = 1.8, gain = 0.48),
                Formant(freqHz = 1380.0, q = 2.0, gain = 0.52),
                Formant(freqHz = 2650.0, q = 1.7, gain = 0.34),
            ),
        )
        val spaced = applyCameraMicroSpace(colored, sampleRate, wetMix = 0.11, lpHz = 2800.0)
        // Intentionally gentler peak than SLRs to preserve the iconic "Leica whisper"
        return finalizeBuffer(spaced, sampleRate, targetPeak = 0.54, softDrive = 1.05)
    }

    // ------------------------------------------------------------------ 3. Nikon FM2 (35mm Titanium SLR)

    /**
     * Iconic lightning-fast 35mm SLR: dry, crisp, metallic "K'CHIK-tk".
     * Mirror-up slap + aperture stop-down (0 ms) -> ultra-fast vertical honeycomb titanium shutter
     * blades snapping open & shut (13 ms & 22 ms) with razor-sharp dry metallic transients ->
     * swift dry mirror return (52 ms).
     */
    private fun buildNikonFm2Pcm(sampleRate: Int): ShortArray {
        val dry = DoubleArray((sampleRate * 0.105).toInt())
        val rng = Random(1982)

        // 0 ms: Fast mirror-up latch release + mirror hitting upper foam damper
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.014,
            decayRate = 320.0,
            spikeAmp = 0.68,
            noiseAmp = 0.90,
            filter = Biquad.bandPass(1850.0, 0.75, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0022,
            durationSec = 0.010,
            decayRate = 410.0,
            spikeAmp = 0.34,
            noiseAmp = 0.52,
            filter = Biquad.highPass(2600.0, 0.8, sampleRate),
            rng = rng,
        )

        // 13 ms: First vertical titanium honeycomb blade whipping across the gate (sharp metallic crack!)
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.013,
            durationSec = 0.012,
            decayRate = 390.0,
            spikeAmp = 0.88,
            noiseAmp = 1.00,
            filter = Biquad.highPass(2200.0, 0.75, sampleRate),
            rng = rng,
        )
        addDampedSheen(dry, sampleRate, startSec = 0.013, durationSec = 0.014, freqHz = 4150.0, decayRate = 430.0, amp = 0.16)
        addDampedSheen(dry, sampleRate, startSec = 0.013, durationSec = 0.011, freqHz = 6400.0, decayRate = 520.0, amp = 0.11)

        // 22 ms: Second vertical titanium blade closing + tiny 2 ms stop-pin micro-bounce
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.022,
            durationSec = 0.013,
            decayRate = 360.0,
            spikeAmp = 0.76,
            noiseAmp = 0.88,
            filter = Biquad.highPass(1900.0, 0.75, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0244,
            durationSec = 0.008,
            decayRate = 520.0,
            spikeAmp = 0.28,
            noiseAmp = 0.36,
            filter = Biquad.bandPass(3800.0, 1.5, sampleRate),
            rng = rng,
        )

        // 51 ms: Dry, snappy SLR mirror return onto resting stop (slightly duller than mirror-up)
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.051,
            durationSec = 0.018,
            decayRate = 270.0,
            spikeAmp = 0.56,
            noiseAmp = 0.74,
            filter = Biquad.lowPass(3800.0, 0.8, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0545,
            durationSec = 0.010,
            decayRate = 450.0,
            spikeAmp = 0.22,
            noiseAmp = 0.30,
            filter = Biquad.bandPass(2900.0, 1.4, sampleRate),
            rng = rng,
        )

        // Compact 35mm metal SLR mirror box acoustics (crisp, dry, bright metallic edge)
        val boxed = applyShortChamberComb(
            input = dry,
            sampleRate = sampleRate,
            delaysMs = doubleArrayOf(0.19, 0.34, 0.56),
            gains = doubleArrayOf(0.28, -0.20, 0.14),
        )
        val colored = applyCavityBank(
            dry = boxed,
            sampleRate = sampleRate,
            dryMix = 0.32,
            formants = arrayOf(
                Formant(freqHz = 360.0, q = 1.9, gain = 0.50),
                Formant(freqHz = 1420.0, q = 2.2, gain = 0.56),
                Formant(freqHz = 3250.0, q = 2.5, gain = 0.68),
                Formant(freqHz = 5600.0, q = 2.0, gain = 0.42),
            ),
        )
        val spaced = applyCameraMicroSpace(colored, sampleRate, wetMix = 0.14, lpHz = 4800.0)
        return finalizeBuffer(spaced, sampleRate, targetPeak = 0.94, softDrive = 1.25)
    }

    // ------------------------------------------------------------------ 4. Contax T2 (Titanium Leaf P&S)

    /**
     * Luxury 90s compact camera pure shutter (motor film-advance removed):
     * Ultra-crisp, tightly damped miniature 2-blade electronic leaf shutter inside a dense
     * titanium shell. Clean, delicate, jewelry-like "tik-tk" (< 45 ms).
     */
    private fun buildContaxT2Pcm(sampleRate: Int): ShortArray {
        val dry = DoubleArray((sampleRate * 0.055).toInt())
        val rng = Random(1990)

        // 0 ms: Miniature titanium-housed leaf blades snapping open
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.008,
            decayRate = 640.0,
            spikeAmp = 0.68,
            noiseAmp = 0.72,
            filter = Biquad.bandPass(2950.0, 1.3, sampleRate),
            rng = rng,
        )
        addDampedSheen(dry, sampleRate, startSec = 0.0, durationSec = 0.007, freqHz = 3600.0, decayRate = 650.0, amp = 0.14)

        // 10.5 ms: Leaf blades snapping shut (slightly deeper damped "tk") + tiny 1.5 ms bounce
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0105,
            durationSec = 0.010,
            decayRate = 540.0,
            spikeAmp = 0.58,
            noiseAmp = 0.64,
            filter = Biquad.bandPass(2150.0, 1.25, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0122,
            durationSec = 0.006,
            decayRate = 760.0,
            spikeAmp = 0.18,
            noiseAmp = 0.24,
            filter = Biquad.highPass(3100.0, 0.9, sampleRate),
            rng = rng,
        )

        // Tiny dense titanium shell (minimal bass, tight clean upper-mid precision)
        val boxed = applyShortChamberComb(
            input = dry,
            sampleRate = sampleRate,
            delaysMs = doubleArrayOf(0.11, 0.20),
            gains = doubleArrayOf(0.24, -0.16),
        )
        val colored = applyCavityBank(
            dry = boxed,
            sampleRate = sampleRate,
            dryMix = 0.30,
            formants = arrayOf(
                Formant(freqHz = 950.0, q = 2.0, gain = 0.36),
                Formant(freqHz = 2350.0, q = 2.4, gain = 0.64),
                Formant(freqHz = 4400.0, q = 2.1, gain = 0.40),
            ),
        )
        val spaced = applyCameraMicroSpace(colored, sampleRate, wetMix = 0.10, lpHz = 4200.0)
        return finalizeBuffer(spaced, sampleRate, targetPeak = 0.78, softDrive = 1.12)
    }

    // ------------------------------------------------------------------ 5. Hasselblad 500C/M (6×6 MF)

    /**
     * Iconic 6×6 V-system modular SLR mechanical choreography (pure shutter, no crank wind):
     * 0 ms: Lens Compur pre-close latch ("tk") ->
     * 15 ms: Big reflex mirror swing + twin rear auxiliary barn-door baffles flipping open ("KA-CHAK") ->
     * 49 ms: Precision Synchro-Compur lens leaf shutter firing ("tsik") ->
     * 88 ms: Rear auxiliary barn-door baffles snapping shut ("CHUNK").
     * Hollow die-cast 6×6 cube acoustics via comb chamber + broadband cavity filters (zero synth hum!).
     */
    private fun buildHasselblad500cmPcm(sampleRate: Int): ShortArray {
        val dry = DoubleArray((sampleRate * 0.165).toInt())
        val rng = Random(1970)

        // Stage 1 (0 ms): Lens pre-close & body coupling shaft release
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.010,
            decayRate = 480.0,
            spikeAmp = 0.42,
            noiseAmp = 0.54,
            filter = Biquad.bandPass(2300.0, 1.4, sampleRate),
            rng = rng,
        )

        // Stage 2 (15 ms): Heavy 6×6 mirror lift + twin rear auxiliary barn-door baffles opening
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.015,
            durationSec = 0.026,
            decayRate = 175.0,
            spikeAmp = 0.85,
            noiseAmp = 1.00,
            filter = Biquad.lowPass(2600.0, 0.8, sampleRate),
            rng = rng,
        )
        // Secondary baffle door hitting upper stop 5 ms later (creates authentic "KA-CHAK" stutter!)
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0205,
            durationSec = 0.022,
            decayRate = 210.0,
            spikeAmp = 0.72,
            noiseAmp = 0.86,
            filter = Biquad.bandPass(1350.0, 0.9, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0245,
            durationSec = 0.012,
            decayRate = 340.0,
            spikeAmp = 0.30,
            noiseAmp = 0.38,
            filter = Biquad.bandPass(2600.0, 1.3, sampleRate),
            rng = rng,
        )

        // Stage 3 (49 ms): Synchro-Compur in-lens leaf shutter crisp clockwork snap
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.049,
            durationSec = 0.012,
            decayRate = 460.0,
            spikeAmp = 0.56,
            noiseAmp = 0.62,
            filter = Biquad.bandPass(3100.0, 1.5, sampleRate),
            rng = rng,
        )
        addDampedSheen(dry, sampleRate, startSec = 0.049, durationSec = 0.010, freqHz = 3450.0, decayRate = 490.0, amp = 0.14)

        // Stage 4 (88 ms): Twin rear barn-door baffles snapping shut — solid hollow industrial "CHUNK"
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.088,
            durationSec = 0.032,
            decayRate = 155.0,
            spikeAmp = 0.78,
            noiseAmp = 0.92,
            filter = Biquad.lowPass(2100.0, 0.85, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0925,
            durationSec = 0.018,
            decayRate = 260.0,
            spikeAmp = 0.40,
            noiseAmp = 0.50,
            filter = Biquad.bandPass(1150.0, 1.1, sampleRate),
            rng = rng,
        )

        // Hollow die-cast 6×6 aluminum cube reflections (larger chamber -> longer delays than 35mm)
        val boxed = applyShortChamberComb(
            input = dry,
            sampleRate = sampleRate,
            delaysMs = doubleArrayOf(0.42, 0.71, 1.12),
            gains = doubleArrayOf(0.36, -0.26, 0.18),
        )
        val colored = applyCavityBank(
            dry = boxed,
            sampleRate = sampleRate,
            dryMix = 0.25,
            formants = arrayOf(
                Formant(freqHz = 250.0, q = 2.0, gain = 0.74),
                Formant(freqHz = 640.0, q = 2.3, gain = 0.68),
                Formant(freqHz = 1480.0, q = 2.2, gain = 0.58),
                Formant(freqHz = 3100.0, q = 1.9, gain = 0.36),
            ),
        )
        val spaced = applyCameraMicroSpace(colored, sampleRate, wetMix = 0.16, lpHz = 3600.0)
        return finalizeBuffer(spaced, sampleRate, targetPeak = 0.95, softDrive = 1.35)
    }

    // ------------------------------------------------------------------ 6. Pentax 67 (6×7 MF Beast)

    /**
     * Infamously loud 6×7 medium-format SLR ("trapdoor slamming"):
     * 0 ms: Giant reflex mirror slamming violently into upper chassis (massive broadband slap +
     *       heavy damped low-mid body punch + recoil chatter) ->
     * 28..56 ms: Huge 6×7 horizontal cloth focal-plane curtains whipping across the giant gate ->
     * 92 ms: Giant mirror crashing back down with heavy hollow chassis clunk.
     */
    private fun buildPentax67Pcm(sampleRate: Int): ShortArray {
        val dry = DoubleArray((sampleRate * 0.170).toInt())
        val rng = Random(1969)

        // Stage 1 (0 ms): Giant reflex mirror launch & violent slam against upper damper
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.036,
            decayRate = 125.0,
            spikeAmp = 1.00,
            noiseAmp = 1.25,
            filter = Biquad.lowPass(3400.0, 0.75, sampleRate),
            rng = rng,
        )
        // Heavy mirror frame bounce 4 ms after main impact
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0042,
            durationSec = 0.022,
            decayRate = 190.0,
            spikeAmp = 0.54,
            noiseAmp = 0.74,
            filter = Biquad.bandPass(980.0, 0.85, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0085,
            durationSec = 0.012,
            decayRate = 320.0,
            spikeAmp = 0.24,
            noiseAmp = 0.36,
            filter = Biquad.bandPass(2100.0, 1.2, sampleRate),
            rng = rng,
        )

        // Stage 2 (26..56 ms): Massive 6×7 horizontal cloth focal-plane curtains whipping & arresting
        addFrictionGlide(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.026,
            durationSec = 0.024,
            centerHz = 1450.0,
            q = 0.75,
            gain = 0.68,
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.048,
            durationSec = 0.022,
            decayRate = 195.0,
            spikeAmp = 0.66,
            noiseAmp = 0.80,
            filter = Biquad.lowPass(2900.0, 0.8, sampleRate),
            rng = rng,
        )

        // Stage 3 (92 ms): Giant mirror crashing back down onto resting stop — seismic secondary slam
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.092,
            durationSec = 0.042,
            decayRate = 115.0,
            spikeAmp = 0.92,
            noiseAmp = 1.12,
            filter = Biquad.lowPass(2600.0, 0.75, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0975,
            durationSec = 0.024,
            decayRate = 175.0,
            spikeAmp = 0.46,
            noiseAmp = 0.62,
            filter = Biquad.bandPass(760.0, 0.95, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.103,
            durationSec = 0.014,
            decayRate = 290.0,
            spikeAmp = 0.20,
            noiseAmp = 0.30,
            filter = Biquad.bandPass(1800.0, 1.3, sampleRate),
            rng = rng,
        )

        // Large 6×7 mirror box + heavy cast chassis resonance (broadband damped slap, zero tonal boom)
        val boxed = applyShortChamberComb(
            input = dry,
            sampleRate = sampleRate,
            delaysMs = doubleArrayOf(0.54, 0.89, 1.38),
            gains = doubleArrayOf(0.40, -0.30, 0.20),
        )
        val colored = applyCavityBank(
            dry = boxed,
            sampleRate = sampleRate,
            dryMix = 0.28,
            formants = arrayOf(
                Formant(freqHz = 185.0, q = 1.7, gain = 0.86),
                Formant(freqHz = 430.0, q = 2.0, gain = 0.78),
                Formant(freqHz = 1120.0, q = 2.0, gain = 0.62),
                Formant(freqHz = 2450.0, q = 1.8, gain = 0.38),
            ),
        )
        val spaced = applyCameraMicroSpace(colored, sampleRate, wetMix = 0.18, lpHz = 3400.0)
        return finalizeBuffer(spaced, sampleRate, targetPeak = 0.98, softDrive = 1.95)
    }

    // ------------------------------------------------------------------ 7. Polaroid SX-70 (Instant SLR)

    /**
     * Pure Polaroid SX-70 folding instant SLR shutter (film-eject motor removed):
     * 0 ms: Crisp electromagnetic solenoid latch ("tik") ->
     * 15 ms: Lightweight pivoting Fresnel reflex mirror swinging up inside the hollow folding
     *        leatherette/ABS bellows housing ("klak") ->
     * 38 ms: Electronic dual-blade sector shutter closing ("tk").
     */
    private fun buildPolaroidSx70Pcm(sampleRate: Int): ShortArray {
        val dry = DoubleArray((sampleRate * 0.095).toInt())
        val rng = Random(1972)

        // 0 ms: Electromagnetic shutter solenoid release ("tik")
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0,
            durationSec = 0.009,
            decayRate = 540.0,
            spikeAmp = 0.56,
            noiseAmp = 0.62,
            filter = Biquad.bandPass(2150.0, 1.4, sampleRate),
            rng = rng,
        )

        // 15 ms: Lightweight Fresnel folding mirror swinging upward inside hollow folding body ("klak")
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.015,
            durationSec = 0.020,
            decayRate = 245.0,
            spikeAmp = 0.72,
            noiseAmp = 0.86,
            filter = Biquad.bandPass(1180.0, 0.9, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.0185,
            durationSec = 0.011,
            decayRate = 410.0,
            spikeAmp = 0.30,
            noiseAmp = 0.42,
            filter = Biquad.bandPass(1950.0, 1.3, sampleRate),
            rng = rng,
        )

        // 38 ms: Electronic sector shutter blades closing cleanly ("tk")
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.038,
            durationSec = 0.014,
            decayRate = 360.0,
            spikeAmp = 0.58,
            noiseAmp = 0.66,
            filter = Biquad.bandPass(1650.0, 1.15, sampleRate),
            rng = rng,
        )
        addMechanicalClick(
            buf = dry,
            sampleRate = sampleRate,
            startSec = 0.041,
            durationSec = 0.008,
            decayRate = 520.0,
            spikeAmp = 0.22,
            noiseAmp = 0.28,
            filter = Biquad.bandPass(2850.0, 1.5, sampleRate),
            rng = rng,
        )

        // Hollow folding ABS/leatherette bellows housing (slightly woody/hollow mid-range signature)
        val boxed = applyShortChamberComb(
            input = dry,
            sampleRate = sampleRate,
            delaysMs = doubleArrayOf(0.35, 0.68, 1.05),
            gains = doubleArrayOf(0.32, -0.22, 0.14),
        )
        val colored = applyCavityBank(
            dry = boxed,
            sampleRate = sampleRate,
            dryMix = 0.26,
            formants = arrayOf(
                Formant(freqHz = 490.0, q = 2.4, gain = 0.68),
                Formant(freqHz = 1280.0, q = 2.5, gain = 0.62),
                Formant(freqHz = 2680.0, q = 2.0, gain = 0.40),
            ),
        )
        val spaced = applyCameraMicroSpace(colored, sampleRate, wetMix = 0.14, lpHz = 3600.0)
        return finalizeBuffer(spaced, sampleRate, targetPeak = 0.85, softDrive = 1.20)
    }

    // ------------------------------------------------------------------ Mechanical DSP Primitives

    private data class Formant(
        val freqHz: Double,
        val q: Double,
        val gain: Double,
    )

    /**
     * Broadband mechanical collision impulse: sharp asymmetric contact spike + exponentially decaying
     * band-shaped noise burst. Produces dry, realistic clicks/clacks without synthetic pitch ringing.
     */
    private fun addMechanicalClick(
        buf: DoubleArray,
        sampleRate: Int,
        startSec: Double,
        durationSec: Double,
        decayRate: Double,
        spikeAmp: Double,
        noiseAmp: Double,
        filter: Biquad,
        rng: Random,
    ) {
        val startIdx = (startSec * sampleRate).toInt().coerceAtLeast(0)
        val len = (durationSec * sampleRate).toInt().coerceAtLeast(1)
        val endIdx = (startIdx + len).coerceAtMost(buf.size)
        if (startIdx >= endIdx) return

        for (i in startIdx until endIdx) {
            val dt = (i - startIdx).toDouble() / sampleRate
            // Fast 0.2 ms mechanical rise time
            val attack = (dt / 0.0002).coerceIn(0.0, 1.0)
            // Sharp asymmetric physical contact pulse (sub-millisecond impact spike)
            val spike = if (dt < 0.0018) {
                spikeAmp * sin(PI * (dt / 0.0018)) * exp(-dt * 1800.0)
            } else {
                0.0
            }
            val env = attack * exp(-dt * decayRate)
            val noise = (rng.nextDouble() * 2.0 - 1.0) * noiseAmp
            buf[i] += filter.process(spike + noise) * env
        }
    }

    /**
     * Ultra-short, heavily damped metallic sheen (never sustained enough to sound tonal/beepy).
     */
    private fun addDampedSheen(
        buf: DoubleArray,
        sampleRate: Int,
        startSec: Double,
        durationSec: Double,
        freqHz: Double,
        decayRate: Double,
        amp: Double,
    ) {
        val startIdx = (startSec * sampleRate).toInt().coerceAtLeast(0)
        val len = (durationSec * sampleRate).toInt().coerceAtLeast(1)
        val endIdx = (startIdx + len).coerceAtMost(buf.size)
        if (startIdx >= endIdx) return

        for (i in startIdx until endIdx) {
            val dt = (i - startIdx).toDouble() / sampleRate
            buf[i] += sin(2.0 * PI * freqHz * dt) * exp(-dt * decayRate) * amp
        }
    }

    /**
     * Smooth Hann-windowed band-limited noise representing silk/cloth shutter curtain travel.
     */
    private fun addFrictionGlide(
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
            val env = 0.5 * (1.0 - cos(2.0 * PI * u))
            val noise = rng.nextDouble() * 2.0 - 1.0
            buf[i] += filter.process(noise) * env * gain
        }
    }

    /**
     * Simulates internal acoustic reflections bouncing across the camera's mirror box / body shell
     * (typical camera chambers are 3–10 cm wide -> 0.1–1.4 ms acoustic path delays).
     */
    private fun applyShortChamberComb(
        input: DoubleArray,
        sampleRate: Int,
        delaysMs: DoubleArray,
        gains: DoubleArray,
    ): DoubleArray {
        val n = input.size
        val out = input.copyOf()
        val tapOffsets = IntArray(delaysMs.size) { k ->
            (delaysMs[k] * sampleRate / 1000.0).toInt().coerceAtLeast(1)
        }
        for (i in 0 until n) {
            var acc = input[i]
            for (k in tapOffsets.indices) {
                val src = i - tapOffsets[k]
                if (src >= 0) {
                    acc += input[src] * gains[k]
                }
            }
            out[i] = acc
        }
        return out
    }

    /**
     * Parallel acoustic cavity filter bank: excites chassis/box/metal formants with broadband
     * mechanical impulses for authentic material coloration without tonal oscillator artifacts.
     */
    private fun applyCavityBank(
        dry: DoubleArray,
        sampleRate: Int,
        dryMix: Double,
        formants: Array<Formant>,
    ): DoubleArray {
        val n = dry.size
        val out = DoubleArray(n)
        val filters = Array(formants.size) { idx ->
            Biquad.bandPass(formants[idx].freqHz, formants[idx].q, sampleRate)
        }
        for (i in 0 until n) {
            val x = dry[i]
            var y = x * dryMix
            for (f in formants.indices) {
                y += filters[f].process(x) * formants[f].gain
            }
            out[i] = y
        }
        return out
    }

    /**
     * Ultra-tight hand-held / near-field early reflections (2–17 ms) with high-frequency damping
     * so the shutter sounds recorded in natural air rather than sterile dry synthesis.
     */
    private fun applyCameraMicroSpace(
        input: DoubleArray,
        sampleRate: Int,
        wetMix: Double,
        lpHz: Double,
    ): DoubleArray {
        val n = input.size
        val tapMs = doubleArrayOf(2.3, 4.7, 7.9, 12.1, 16.8)
        val tapGain = doubleArrayOf(0.45, -0.32, 0.24, -0.17, 0.11)
        val tapOffsets = IntArray(tapMs.size) { k ->
            (tapMs[k] * sampleRate / 1000.0).toInt().coerceAtLeast(1)
        }
        val damp = Biquad.lowPass(lpHz, 0.707, sampleRate)
        val out = DoubleArray(n)
        for (i in 0 until n) {
            var refl = 0.0
            for (k in tapOffsets.indices) {
                val src = i - tapOffsets[k]
                if (src >= 0) {
                    refl += input[src] * tapGain[k]
                }
            }
            out[i] = input[i] + damp.process(refl) * wetMix
        }
        return out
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
