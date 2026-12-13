package app.potato.camera.camera

import android.graphics.ImageFormat
import android.util.Size
import kotlin.math.abs

enum class Quality(val label: String) { MAX("Max"), HIGH("High"), STANDARD("Standard") }

enum class FlashMode(val label: String) {
    OFF("Off"),
    AUTO("Auto"),
    ON("On");

    fun next(): FlashMode = when (this) {
        OFF -> AUTO
        AUTO -> ON
        ON -> OFF
    }
}

/** What the still-capture stream looks like for the current quality + zoom. */
data class CaptureConfig(
    val size: Size,
    /** [ImageFormat.JPEG] or ImageFormat.JPEG_R (Ultra HDR). */
    val format: Int,
    /** True when shooting in full-sensor SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION. */
    val maxResMode: Boolean,
) {
    val isUltraHdr: Boolean get() = format == JPEG_R
    val description: String
        get() = buildString {
            append(size.label())
            append(if (isUltraHdr) " · Ultra HDR" else " · JPEG")
            if (maxResMode) append(" · full sensor")
        }

    companion object {
        /** ImageFormat.JPEG_R constant (API 34). Hardcoded so this file stays testable on the JVM. */
        const val JPEG_R = 0x1005
    }
}

/** Pure selection logic: picks capture size/format from a profile. */
object CaptureSelector {
    private const val HIGH_TARGET_MP = 12f
    private const val STANDARD_TARGET_MP = 5f
    /** Full-sensor mode only makes sense on the main lens at 1×; HAL forbids zoom in that mode. */
    private const val MAX_RES_ZOOM_TOLERANCE = 0.02f

    fun choose(p: CameraProfile, quality: Quality, zoom: Float, jpegRBroken: Boolean = false): CaptureConfig {
        val hdrSizes = if (jpegRBroken) emptyList() else p.jpegRSizes
        val atOneX = abs(zoom - 1f) <= MAX_RES_ZOOM_TOLERANCE

        if (quality == Quality.MAX && atOneX && p.maxResJpegSize != null) {
            val format = if (p.maxResJpegRSupported && !jpegRBroken) CaptureConfig.JPEG_R else ImageFormat.JPEG
            return CaptureConfig(p.maxResJpegSize, format, maxResMode = true)
        }

        val jpeg = p.jpegSizes.ifEmpty { listOf(Size(1920, 1440)) }
        val target: Size = when (quality) {
            Quality.MAX -> jpeg.first()
            Quality.HIGH -> closestTo(jpeg, HIGH_TARGET_MP, jpeg.first().aspect())
            Quality.STANDARD -> closestTo(jpeg, STANDARD_TARGET_MP, jpeg.first().aspect())
        }
        // Use Ultra HDR when it is available at (almost) the same resolution.
        val hdr = hdrSizes.filter { abs(it.aspect() - target.aspect()) < 0.02f }
            .minByOrNull { abs(it.area() - target.area()) }
        return if (hdr != null && hdr.area() >= target.area() * 0.95) {
            CaptureConfig(hdr, CaptureConfig.JPEG_R, maxResMode = false)
        } else {
            CaptureConfig(target, ImageFormat.JPEG, maxResMode = false)
        }
    }

    /** Largest preview size with the same aspect ratio as the capture, capped near 1440p. */
    fun previewSize(p: CameraProfile, capture: Size): Size {
        val aspect = capture.aspect()
        val sameAspect = p.previewSizes.filter { abs(it.aspect() - aspect) < 0.02f }
        val capped = sameAspect.filter { maxOf(it.width, it.height) <= 1920 && minOf(it.width, it.height) <= 1440 }
        return capped.maxByOrNull { it.area() }
            ?: sameAspect.minByOrNull { it.area() }
            ?: p.previewSizes.firstOrNull { maxOf(it.width, it.height) <= 1920 }
            ?: Size(1440, 1080)
    }

    private fun closestTo(sizes: List<Size>, targetMp: Float, aspect: Float): Size {
        val sameAspect = sizes.filter { abs(it.aspect() - aspect) < 0.02f }.ifEmpty { sizes }
        return sameAspect.minBy { abs(it.megapixels() - targetMp) }
    }
}
