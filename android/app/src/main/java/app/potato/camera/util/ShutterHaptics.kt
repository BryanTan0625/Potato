package app.potato.camera.util

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Plays camera-matched tactile haptic envelopes (from Leica's delicate tick to the Pentax 67's
 * heavy double-slam and the Polaroid SX-70's pulsed film-eject rumble).
 */
class ShutterHaptics(context: Context) {
    private val vibrator: Vibrator? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            manager?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }.getOrNull()

    fun play(preset: ShutterSoundPreset) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return

        runCatching {
            val effect = if (v.hasAmplitudeControl()) {
                VibrationEffect.createWaveform(
                    preset.hapticTimingsMs(),
                    preset.hapticAmplitudes(),
                    -1,
                )
            } else {
                val predefined = when (preset.hapticFallback) {
                    ShutterSoundPreset.HapticFallback.TICK -> VibrationEffect.EFFECT_TICK
                    ShutterSoundPreset.HapticFallback.CLICK -> VibrationEffect.EFFECT_CLICK
                    ShutterSoundPreset.HapticFallback.HEAVY_CLICK -> VibrationEffect.EFFECT_HEAVY_CLICK
                }
                VibrationEffect.createPredefined(predefined)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_TOUCH)
                    .build()
                v.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(effect)
            }
        }
    }

    /** Cancels any ongoing multi-stage shutter vibration (e.g., when muting or pausing). */
    fun cancel() {
        runCatching { vibrator?.cancel() }
    }
}
