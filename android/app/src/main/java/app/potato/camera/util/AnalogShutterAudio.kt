package app.potato.camera.util

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * Synthesizes an authentic mechanical leaf-shutter click + subtle film-advance winding sound in PCM16.
 * Zero external audio assets required, low latency (`MODE_STATIC`), and respects the Shutter Sound setting.
 */
class AnalogShutterAudio {
    private val sampleRate = 44100
    private val pcmSamples: ShortArray = buildShutterAndWindPcm()
    private var track: AudioTrack? = runCatching { createStaticTrack(pcmSamples) }.getOrNull()

    fun play() {
        val t = track ?: return
        runCatching {
            if (t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                t.stop()
            }
            t.reloadStaticData()
            t.play()
        }
    }

    fun release() {
        runCatching { track?.release() }
        track = null
    }

    private fun createStaticTrack(samples: ShortArray): AudioTrack {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        return AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * 2)
            .build()
            .apply { write(samples, 0, samples.size) }
    }

    private fun buildShutterAndWindPcm(): ShortArray {
        // Total 520 ms: [0..18ms] blade open click, [26..55ms] blade close thud, [140..500ms] soft ratchet film wind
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
                // ~26 ratchet teeth/sec accelerating slightly then settling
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
