package app.potato.camera.util

/**
 * Curated film camera shutter presets, combining authentic mechanical DSP audio
 * with matched tactile haptic profiles.
 *
 * Pure Kotlin (zero Android framework imports) so synthesis and metadata can be
 * thoroughly unit-tested on the JVM.
 */
enum class ShutterSoundPreset(
    val displayName: String,
    val formatTag: String,
    val subtitle: String,
    val durationMs: Int,
    val hasMotorTail: Boolean,
    private val _hapticTimingsMs: LongArray,
    private val _hapticAmplitudes: IntArray,
    val hapticFallback: HapticFallback,
) {
    POTATO_CLASSIC(
        displayName = "Potato Classic",
        formatTag = "Default",
        subtitle = "Leaf shutter · Film wind",
        durationMs = 520,
        hasMotorTail = true,
        _hapticTimingsMs = longArrayOf(0L, 14L),
        _hapticAmplitudes = intArrayOf(0, 145),
        hapticFallback = HapticFallback.CLICK,
    ),
    LEICA_M6(
        displayName = "Leica M6",
        formatTag = "35mm RF",
        subtitle = "Cloth curtain · Quiet",
        durationMs = 140,
        hasMotorTail = false,
        _hapticTimingsMs = longArrayOf(0L, 8L),
        _hapticAmplitudes = intArrayOf(0, 85),
        hapticFallback = HapticFallback.TICK,
    ),
    NIKON_FM2(
        displayName = "Nikon FM2",
        formatTag = "35mm SLR",
        subtitle = "Titanium blades · Crisp",
        durationMs = 180,
        hasMotorTail = false,
        _hapticTimingsMs = longArrayOf(0L, 12L, 34L, 10L),
        _hapticAmplitudes = intArrayOf(0, 195, 0, 130),
        hapticFallback = HapticFallback.CLICK,
    ),
    CONTAX_T2(
        displayName = "Contax T2",
        formatTag = "35mm P&S",
        subtitle = "Leaf click · Motor zip",
        durationMs = 520,
        hasMotorTail = true,
        _hapticTimingsMs = longArrayOf(0L, 8L, 55L, 22L, 18L, 22L),
        _hapticAmplitudes = intArrayOf(0, 100, 0, 55, 0, 45),
        hapticFallback = HapticFallback.TICK,
    ),
    HASSELBLAD_500CM(
        displayName = "Hasselblad 500C/M",
        formatTag = "6×6 MF",
        subtitle = "Barn-door · Leaf clunk",
        durationMs = 310,
        hasMotorTail = false,
        _hapticTimingsMs = longArrayOf(0L, 22L, 62L, 18L),
        _hapticAmplitudes = intArrayOf(0, 225, 0, 165),
        hapticFallback = HapticFallback.HEAVY_CLICK,
    ),
    PENTAX_67(
        displayName = "Pentax 67",
        formatTag = "6×7 MF",
        subtitle = "Giant mirror · Thunder",
        durationMs = 340,
        hasMotorTail = false,
        _hapticTimingsMs = longArrayOf(0L, 32L, 85L, 26L),
        _hapticAmplitudes = intArrayOf(0, 255, 0, 220),
        hapticFallback = HapticFallback.HEAVY_CLICK,
    ),
    POLAROID_SX70(
        displayName = "Polaroid SX-70",
        formatTag = "Instant",
        subtitle = "Click · Film eject whir",
        durationMs = 1080,
        hasMotorTail = true,
        _hapticTimingsMs = longArrayOf(0L, 10L, 55L, 40L, 35L, 40L, 35L, 40L, 35L, 35L),
        _hapticAmplitudes = intArrayOf(0, 110, 0, 65, 0, 70, 0, 65, 0, 50),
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

        /** The 6 iconic film camera models displayed in the 2×3 brand grid beneath the default option. */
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
