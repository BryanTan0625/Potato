package app.potato.camera.camera

import android.graphics.Rect
import android.util.Size

/** Info about one physical lens behind the logical back camera. */
data class LensInfo(
    val id: String,
    val focalLengthMm: Float,
    val maxSize: Size?,
    val maxResSize: Size?,
) {
    val megapixels: Float get() = (maxResSize ?: maxSize)?.megapixels() ?: 0f
}

/** Everything Potato needs to know about a phone camera (back or front). Built once by [DeviceCapabilityProbe]. */
data class CameraProfile(
    val cameraId: String,
    val isFrontFacing: Boolean = false,
    val isLogicalMultiCamera: Boolean,
    val sensorOrientation: Int,
    val hardwareLevel: String,
    val physicalLenses: List<LensInfo>,
    /** JPEG sizes in default sensor mode (including high-resolution sizes). Sorted largest first. */
    val jpegSizes: List<Size>,
    /** Largest JPEG size in full-sensor (ULTRA_HIGH_RESOLUTION) mode, if supported on this camera id. */
    val maxResJpegSize: Size?,
    /** Ultra HDR (JPEG_R, 10-bit gain map) sizes, largest first. Empty if unsupported. */
    val jpegRSizes: List<Size>,
    /** Whether JPEG_R is available in full-sensor mode. */
    val maxResJpegRSupported: Boolean,
    val previewSizes: List<Size>,
    val aeCompensationMin: Int,
    val aeCompensationMax: Int,
    val aeCompensationStep: Float,
    val zoomMin: Float,
    val zoomMax: Float,
    /** True when CONTROL_ZOOM_RATIO is available (API 30+): the HAL switches physical lenses itself. */
    val usesZoomRatio: Boolean,
    val activeArray: Rect,
    val continuousAf: Boolean,
    val autoAf: Boolean = true,
    val maxAfRegions: Int = 0,
    val maxAeRegions: Int = 0,
    val flashAvailable: Boolean = false,
) {
    val ultraHdrSupported: Boolean get() = jpegRSizes.isNotEmpty()
    val evMin: Float get() = aeCompensationMin * aeCompensationStep
    val evMax: Float get() = aeCompensationMax * aeCompensationStep
    val maxMegapixels: Float
        get() = maxOf(maxResJpegSize?.megapixels() ?: 0f, jpegSizes.firstOrNull()?.megapixels() ?: 0f)

    /** EV step shown on the wheel: 1/3 stop when the device supports it, else the device step. */
    val evUiStep: Float
        get() {
            val third = 1f / 3f
            val ratio = third / aeCompensationStep
            return if (aeCompensationStep > 0f && kotlin.math.abs(ratio - Math.round(ratio)) < 0.01f) third
            else aeCompensationStep
        }
}

fun Size.megapixels(): Float = width.toLong() * height / 1_000_000f
fun Size.area(): Long = width.toLong() * height
fun Size.aspect(): Float {
    val lo = minOf(width, height)
    return if (lo > 0) maxOf(width, height).toFloat() / lo else 1f
}
fun Size.label(): String = "${width}×${height} (${"%.1f".format(megapixels())} MP)"
