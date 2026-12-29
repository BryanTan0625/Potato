package app.potato.camera.camera

import kotlin.math.roundToInt

/**
 * Physical screw-on optical lens filters simulated in scene-linear light (1:1 live OpenGL ES 3.0
 * viewfinder parity for 2D optical filters, plus MiDaS 3D depth-aware atmospheric haze for [ATMOS]).
 */
enum class LensFilterType(
    val id: String,
    val label: String,
    val shortLabel: String,
    val badgePrefix: String,
    val gradeLabels: List<String>,
    val compactGradeLabels: List<String>,
) {
    OFF(
        id = "none",
        label = "Off",
        shortLabel = "Off",
        badgePrefix = "Off",
        gradeLabels = emptyList(),
        compactGradeLabels = emptyList(),
    ),
    BLACK_MIST(
        id = "black_mist",
        label = "Black Mist",
        shortLabel = "Black",
        badgePrefix = "BM",
        gradeLabels = listOf("1/8", "1/4", "1/2"),
        compactGradeLabels = listOf("⅛", "¼", "½"),
    ),
    WHITE_MIST(
        id = "white_mist",
        label = "White Mist",
        shortLabel = "White",
        badgePrefix = "WM",
        gradeLabels = listOf("1/8", "1/4", "1/2"),
        compactGradeLabels = listOf("⅛", "¼", "½"),
    ),
    GLARE(
        id = "glare",
        label = "Glare",
        shortLabel = "Glare",
        badgePrefix = "GL",
        gradeLabels = listOf("1/4", "1/2", "1"),
        compactGradeLabels = listOf("¼", "½", "1"),
    ),
    ATMOS(
        id = "atmos",
        label = "Atmos 3D",
        shortLabel = "Atmos",
        badgePrefix = "3D",
        gradeLabels = listOf("1/8", "1/4", "1/2"),
        compactGradeLabels = listOf("⅛", "¼", "½"),
    );

    val isDefault: Boolean get() = this == OFF
    val isActive: Boolean get() = this != OFF
    val usesDepth: Boolean get() = this == ATMOS

    /** Human-readable grade label for strength `1..3` (e.g. `"1/4"`), or `""` when [OFF]. */
    fun gradeLabel(strength: Int): String {
        if (!isActive || gradeLabels.isEmpty()) return ""
        val idx = (strength.coerceIn(MIN_STRENGTH, MAX_STRENGTH) - 1).coerceIn(0, gradeLabels.lastIndex)
        return gradeLabels[idx]
    }

    /** Compact pill readout for the camera bottom bar (e.g. `"Off"`, `"BM ¼"`, `"GL ½"`). */
    fun pillReadout(strength: Int): String {
        if (!isActive || compactGradeLabels.isEmpty()) return shortLabel
        val idx = (strength.coerceIn(MIN_STRENGTH, MAX_STRENGTH) - 1).coerceIn(0, compactGradeLabels.lastIndex)
        return "$badgePrefix ${compactGradeLabels[idx]}"
    }

    /** Full human-readable tag for EXIF / descriptions (e.g. `"Black Mist 1/4"`), or `null` when [OFF]. */
    fun fullTag(strength: Int): String? {
        if (!isActive) return null
        return "$label ${gradeLabel(strength)}"
    }

    /** Effective UniFFI strength (`0` when [OFF], otherwise clamped to `1..3`). */
    fun effectiveStrength(strength: Int): Int =
        if (!isActive) 0 else strength.coerceIn(MIN_STRENGTH, MAX_STRENGTH)

    companion object {
        val DEFAULT: LensFilterType = OFF
        const val MIN_STRENGTH = 1
        const val DEFAULT_STRENGTH = 2
        const val MAX_STRENGTH = 3

        fun fromRaw(raw: String?): LensFilterType {
            if (raw.isNullOrBlank()) return DEFAULT
            return entries.firstOrNull {
                it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true)
            } ?: DEFAULT
        }

        /** Cycles the 3 discrete strengths (`1 -> 2 -> 3 -> 1`). */
        fun nextStrength(current: Int): Int = when {
            current < MIN_STRENGTH -> MIN_STRENGTH
            current >= MAX_STRENGTH -> MIN_STRENGTH
            else -> current + 1
        }

        /** Clamps a continuous scrub index to `0 until count`. */
        fun clampedIndex(continuousIndex: Float, count: Int = entries.size): Int {
            if (count <= 0) return 0
            return continuousIndex.roundToInt().coerceIn(0, count - 1)
        }
    }
}
