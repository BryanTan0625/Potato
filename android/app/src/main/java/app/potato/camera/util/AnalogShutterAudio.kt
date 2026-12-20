package app.potato.camera.util

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Low-latency mechanical shutter audio player supporting multiple [ShutterSoundPreset] profiles.
 *
 * Caches synthesized PCM16 buffers in memory (~272 KB total across all 7 presets) while keeping
 * only a single active `AudioTrack.MODE_STATIC` instance alive at a time so AudioFlinger mixer
 * tracks are never leaked or exhausted.
 */
class AnalogShutterAudio(
    private val source: ShutterSoundSource = SynthesizedShutterSoundSource(),
    private val sampleRate: Int = ShutterSoundSource.DEFAULT_SAMPLE_RATE,
) {
    private val pcmCache = ConcurrentHashMap<ShutterSoundPreset, ShortArray>()
    private val trackLock = Any()

    private var activePreset: ShutterSoundPreset? = null
    private var track: AudioTrack? = null
    private var released = false

    /**
     * Pre-synthesizes PCM and prepares the static [AudioTrack] for [preset] so capture-time
     * playback has sub-millisecond latency. Safe to call from a background thread.
     */
    fun prepare(preset: ShutterSoundPreset) {
        val samples = getOrLoadPcm(preset)
        synchronized(trackLock) {
            if (released) return
            if (activePreset == preset && track != null) return
            swapTrackLocked(preset, samples)
        }
    }

    /**
     * Plays [preset] immediately. Reuses the prepared static [AudioTrack] when [preset] is
     * already active, or swaps cleanly when auditioning another camera in Settings.
     */
    fun play(preset: ShutterSoundPreset = ShutterSoundPreset.DEFAULT) {
        val samples = getOrLoadPcm(preset)
        synchronized(trackLock) {
            if (released) return
            if (activePreset != preset || track == null) {
                swapTrackLocked(preset, samples)
            }
            val t = track ?: return
            runCatching {
                if (t.playState != AudioTrack.PLAYSTATE_STOPPED) {
                    t.stop()
                }
                val reloadStatus = t.reloadStaticData()
                if (reloadStatus != AudioTrack.SUCCESS) {
                    Log.w(TAG, "reloadStaticData($preset) returned $reloadStatus")
                }
                t.play()
            }.onFailure { err ->
                Log.w(TAG, "AudioTrack.play($preset) failed; resetting track", err)
                releaseTrackLocked()
            }
        }
    }

    /**
     * Stops any currently playing shutter sound (e.g., when muting Shutter Sound or backgrounding)
     * without discarding the prepared static track or cached PCM buffers.
     */
    fun stop() {
        synchronized(trackLock) {
            if (released) return
            runCatching {
                track?.let { t ->
                    if (t.playState != AudioTrack.PLAYSTATE_STOPPED) {
                        t.stop()
                    }
                }
            }
        }
    }

    fun release() {
        synchronized(trackLock) {
            released = true
            releaseTrackLocked()
        }
    }

    private fun getOrLoadPcm(preset: ShutterSoundPreset): ShortArray =
        pcmCache.computeIfAbsent(preset) { source.loadPcm16(it, sampleRate) }

    private fun swapTrackLocked(preset: ShutterSoundPreset, samples: ShortArray) {
        releaseTrackLocked()
        track = runCatching { createStaticTrack(samples) }
            .onFailure { err -> Log.w(TAG, "createStaticTrack($preset) failed", err) }
            .getOrNull()
        activePreset = if (track != null) preset else null
    }

    private fun releaseTrackLocked() {
        runCatching {
            track?.let { prev ->
                if (prev.playState != AudioTrack.PLAYSTATE_STOPPED) {
                    prev.stop()
                }
                prev.release()
            }
        }
        track = null
        activePreset = null
    }

    private fun createStaticTrack(samples: ShortArray): AudioTrack? {
        if (samples.isEmpty()) return null
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val built = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * 2)
            .build()

        // In MODE_STATIC, a freshly built track starts in STATE_NO_STATIC_DATA and only
        // transitions to STATE_INITIALIZED after write() loads the PCM buffer.
        if (built.state == AudioTrack.STATE_UNINITIALIZED) {
            Log.w(TAG, "AudioTrack failed to initialize (STATE_UNINITIALIZED)")
            runCatching { built.release() }
            return null
        }

        val written = built.write(samples, 0, samples.size)
        if (written <= 0 || built.state != AudioTrack.STATE_INITIALIZED) {
            Log.w(TAG, "AudioTrack static write failed (written=$written, state=${built.state})")
            runCatching { built.release() }
            return null
        }
        return built
    }

    companion object {
        private const val TAG = "AnalogShutterAudio"
    }
}
