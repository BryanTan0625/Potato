package app.potato.camera.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.util.Log
import android.util.Size

/** Best available back and front camera profiles discovered on the device. */
data class DeviceCameras(
    val back: CameraProfile?,
    val front: CameraProfile?,
) {
    val defaultProfile: CameraProfile? get() = back ?: front
    val canSwitch: Boolean get() = back != null && front != null
}

/**
 * Reads Camera2 characteristics and builds [CameraProfile]s for the best back and front cameras.
 * Prefers the logical multi-camera with the widest zoom range, so the phone's HAL
 * can switch between ultrawide / main / tele lenses while zooming.
 */
object DeviceCapabilityProbe {
    private const val TAG = "PotatoProbe"

    fun probe(context: Context): CameraProfile {
        return probeAll(context).back ?: error("No back camera found")
    }

    fun probeAll(context: Context): DeviceCameras {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val back = probeFacing(manager, CameraCharacteristics.LENS_FACING_BACK)
        val front = probeFacing(manager, CameraCharacteristics.LENS_FACING_FRONT)
        return DeviceCameras(back = back, front = front)
    }

    private fun probeFacing(manager: CameraManager, lensFacing: Int): CameraProfile? {
        val ids = manager.cameraIdList.filter { id ->
            runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == lensFacing
            }.getOrDefault(false)
        }
        if (ids.isEmpty()) return null

        val chosen = ids.maxWith(compareBy<String>(
            { isLogical(manager.getCameraCharacteristics(it)) },
            { zoomRange(manager.getCameraCharacteristics(it)).let { r -> r.second / r.first } },
            { maxJpegArea(manager.getCameraCharacteristics(it)) },
            { -ids.indexOf(it) }, // tie-break: lowest id (usually the primary camera for that facing)
        ))
        return runCatching { build(manager, chosen, lensFacing == CameraCharacteristics.LENS_FACING_FRONT) }
            .onSuccess { Log.i(TAG, it.toString()) }
            .onFailure { Log.w(TAG, "Failed probing camera $chosen (facing=$lensFacing)", it) }
            .getOrNull()
    }

    private fun maxJpegArea(c: CameraCharacteristics): Long {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return 0L
        return (map.getOutputSizes(ImageFormat.JPEG).orEmpty().toList() +
            map.getHighResolutionOutputSizes(ImageFormat.JPEG).orEmpty().toList())
            .maxOfOrNull { it.area() } ?: 0L
    }

    private fun build(manager: CameraManager, id: String, isFrontFacing: Boolean): CameraProfile {
        val c = manager.getCameraCharacteristics(id)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()

        val jpegSizes = (map.getOutputSizes(ImageFormat.JPEG).orEmpty().toList() +
            map.getHighResolutionOutputSizes(ImageFormat.JPEG).orEmpty().toList())
            .distinct().sortedByDescending { it.area() }

        val maxResMap = maxResMap(c, caps)
        val maxResJpeg = maxResMap?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.area() }
            ?.takeIf { jpegSizes.isEmpty() || it.area() > jpegSizes.first().area() }

        val jpegR = jpegRSizes(map)
        val maxResJpegRSizes = maxResMap?.let { jpegRSizes(it) }.orEmpty()
        val maxResJpegR = maxResJpeg != null && maxResJpegRSizes.any {
            it.area() >= maxResJpeg.area() * 0.95 &&
                kotlin.math.abs(it.aspect() - maxResJpeg.aspect()) < 0.02f
        }

        val (zMin, zMax) = zoomRange(c)
        val aeRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val aeStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
        val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet() ?: emptySet()
        val flashAvailable = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

        val physical = c.physicalCameraIds
            .mapNotNull { pid -> runCatching { lensInfo(manager, pid) }.getOrNull() }
            .sortedBy { it.focalLengthMm }

        return CameraProfile(
            cameraId = id,
            isFrontFacing = isFrontFacing,
            isLogicalMultiCamera = isLogical(c),
            sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            hardwareLevel = hardwareLevelName(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)),
            physicalLenses = physical.ifEmpty { listOf(lensInfo(manager, id)) },
            jpegSizes = jpegSizes,
            maxResJpegSize = maxResJpeg,
            jpegRSizes = jpegR,
            maxResJpegRSupported = maxResJpegR,
            previewSizes = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
                .sortedByDescending { it.area() },
            aeCompensationMin = aeRange?.lower ?: 0,
            aeCompensationMax = aeRange?.upper ?: 0,
            aeCompensationStep = aeStep,
            zoomMin = zMin,
            zoomMax = zMax,
            usesZoomRatio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null,
            activeArray = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000),
            continuousAf = CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes,
            autoAf = CameraMetadata.CONTROL_AF_MODE_AUTO in afModes,
            maxAfRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0,
            maxAeRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0,
            flashAvailable = flashAvailable,
        )
    }

    private fun lensInfo(manager: CameraManager, id: String): LensInfo {
        val c = manager.getCameraCharacteristics(id)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val max = map?.let {
            (it.getOutputSizes(ImageFormat.JPEG).orEmpty().toList() +
                it.getHighResolutionOutputSizes(ImageFormat.JPEG).orEmpty().toList()).maxByOrNull { s -> s.area() }
        }
        val maxRes = maxResMap(c, caps)?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.area() }
        return LensInfo(
            id = id,
            focalLengthMm = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f,
            maxSize = max,
            maxResSize = maxRes,
        )
    }

    private fun maxResMap(c: CameraCharacteristics, caps: Set<Int>): StreamConfigurationMap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR !in caps) return null
        return c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
    }

    private fun jpegRSizes(map: StreamConfigurationMap): List<Size> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return emptyList()
        if (ImageFormat.JPEG_R !in map.outputFormats) return emptyList()
        return map.getOutputSizes(ImageFormat.JPEG_R).orEmpty().sortedByDescending { it.area() }
    }

    private fun isLogical(c: CameraCharacteristics): Boolean {
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return false
        return CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in caps
    }

    private fun zoomRange(c: CameraCharacteristics): Pair<Float, Float> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { return it.lower to it.upper }
        }
        val maxDigital = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        return 1f to maxDigital
    }

    private fun hardwareLevelName(level: Int?): String = when (level) {
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN($level)"
    }
}
