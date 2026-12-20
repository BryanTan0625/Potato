package app.potato.camera.util

/**
 * Curated film camera shutter presets, combining realistic mechanical shutter DSP audio
 * (pure shutter actuation only — no film-winding or motor-loading tails) with matched
 * tactile haptic profiles.
 *
 * Pure Kotlin (zero Android framework imports) so synthesis and metadata can be
 * thoroughly unit-tested on the JVM.
 */
enum class ShutterSoundPreset(
    val displayName: String,
    val formatTag: String,
    val subtitle: String,
    val durationMs: Int,
    private val _hapticTimingsMs: LongArray,
    private val _hapticAmplitudes: IntArray,
    val hapticFallback: HapticFallback,
) {
    POTATO_CLASSIC(
        displayName = "Potato Classic",
        formatTag = "Default",
        subtitle = "Crisp mechanical leaf shutter",
        durationMs = 80,
        _hapticTimingsMs = longArrayOf(0L, 12L),
        _hapticAmplitudes = intArrayOf(0, 140),
        hapticFallback = HapticFallback.CLICK,
    ),
    LEICA_M6(
        displayName = "Leica M6",
        formatTag = "35mm RF",
        subtitle = "Cloth curtain · Quiet whisper",
        durationMs = 70,
        _hapticTimingsMs = longArrayOf(0L, 7L),
        _hapticAmplitudes = intArrayOf(0, 80),
        hapticFallback = HapticFallback.TICK,
    ),
    NIKON_FM2(
        displayName = "Nikon FM2",
        formatTag = "35mm SLR",
        subtitle = "Titanium blades · Sharp snap",
        durationMs = 105,
        _hapticTimingsMs = longArrayOf(0L, 11L, 28L, 9L),
        _hapticAmplitudes = intArrayOf(0, 195, 0, 130),
        hapticFallback = HapticFallback.CLICK,
    ),
    CONTAX_T2(
        displayName = "Contax T2",
        formatTag = "35mm P&S",
        subtitle = "Damped titanium leaf click",
        durationMs = 55,
        _hapticTimingsMs = longArrayOf(0L, 7L),
        _hapticAmplitudes = intArrayOf(0, 90),
        hapticFallback = HapticFallback.TICK,
    ),
    HASSELBLAD_500CM(
        displayName = "Hasselblad 500C/M",
        formatTag = "6×6 MF",
        subtitle = "Barn-door · Compur leaf clunk",
        durationMs = 165,
        _hapticTimingsMs = longArrayOf(0L, 18L, 48L, 16L),
        _hapticAmplitudes = intArrayOf(0, 220, 0, 165),
        hapticFallback = HapticFallback.HEAVY_CLICK,
    ),
    PENTAX_67(
        displayName = "Pentax 67",
        formatTag = "6×7 MF",
        subtitle = "Giant mirror · Heavy slap",
        durationMs = 170,
        _hapticTimingsMs = longArrayOf(0L, 28L, 64L, 24L),
        _hapticAmplitudes = intArrayOf(0, 255, 0, 220),
        hapticFallback = HapticFallback.HEAVY_CLICK,
    ),
    POLAROID_SX70(
        displayName = "Polaroid SX-70",
        formatTag = "Instant",
        subtitle = "Folding mirror · Sector click",
        durationMs = 95,
        _hapticTimingsMs = longArrayOf(0L, 9L, 20L, 11L),
        _hapticAmplitudes = intArrayOf(0, 105, 0, 135),
        hapticFallback = HapticFallback.CLICK,
    );

    enum class HapticFallback {
        TICK,
        CLICK,
        HEAVY_CLICK,
    }

    val isDefault: Boolean
        get() = this == DEFAULT

    /** Defensive copy so callers cannot mutate shared enum waveform state. */
    fun hapticTimingsMs(): LongArray = _hapticTimingsMs.clone()

    /** Defensive copy so callers cannot mutate shared enum amplitude state. */
    fun hapticAmplitudes(): IntArray = _hapticAmplitudes.clone()

    companion object {
        val DEFAULT: ShutterSoundPreset = POTATO_CLASSIC

        /** The 6 iconic film camera models. */
        val CAMERA_BRANDS: List<ShutterSoundPreset> = listOf(
            LEICA_M6,
            NIKON_FM2,
            CONTAX_T2,
            HASSELBLAD_500CM,
            PENTAX_67,
            POLAROID_SX70,
        )

        fun fromRaw(raw: String?): ShutterSoundPreset =
            entries.firstOrNull { it.name == raw } ?: DEFAULT
    }
}
