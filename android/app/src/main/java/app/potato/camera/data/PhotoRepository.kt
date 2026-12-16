package app.potato.camera.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Location
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import app.potato.camera.camera.Quality
import app.potato.camera.ml.DepthEstimator
import kotlinx.coroutines.flow.Flow
import uniffi.potato_core.FilmInfo
import uniffi.potato_core.RenderRequest
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

/**
 * Manages Potato's non-destructive photo library:
 * - Keeps original negative (`files/negatives/{id}.jpg`) + recipe in Room (`PhotoDatabase`).
 * - Exports full-resolution film render to `DCIM/Potato` via `MediaStore`.
 * - Re-edits re-render from the original negative and overwrite the exported `DCIM/Potato` file in place.
 */
class PhotoRepository(context: Context) {
    private val appContext = context.applicationContext
    private val dao = PhotoDatabase.get(appContext).photoDao()
    private val negativesDir = File(appContext.filesDir, "negatives").apply { mkdirs() }
    private val depthDir = File(appContext.filesDir, "depth").apply { mkdirs() }
    private val thumbsDir = File(appContext.filesDir, "thumbs").apply { mkdirs() }
    private val tempDir = File(appContext.cacheDir, "renders").apply { mkdirs() }
    private val depthEstimator = DepthEstimator(appContext)

    val photos: Flow<List<PhotoEntity>> = dao.observeAll()

    fun close() {
        depthEstimator.close()
    }

    /**
     * Saves the camera's raw negative, runs MiDaS depth estimation when hardware flash fired
     * and the Xenon flash effect is enabled, runs the initial full-res film render,
     * exports to `DCIM/Potato`, and records the non-destructive recipe in Room.
     */
    fun captureAndDevelop(
        negativeBytes: ByteArray,
        film: FilmInfo,
        captureEv: Float,
        quality: Quality,
        flashFired: Boolean = false,
        flashEffectEnabled: Boolean = true,
        location: Location? = null,
    ): PhotoEntity {
        val id = UUID.randomUUID().toString()
        val createdAt = System.currentTimeMillis()
        val negFile = File(negativesDir, "$id.jpg")
        val depthFile = File(depthDir, "$id.bin")
        val thumbFile = File(thumbsDir, "$id.jpg")
        val tempOut = File(tempDir, "out_$id.jpg")

        val maxLongEdge: Int? = when (quality) {
            Quality.MAX -> null
            Quality.HIGH -> 4096
            Quality.STANDARD -> 2640
        }
        val initialFlashStrength = if (flashFired && flashEffectEnabled) DEFAULT_FLASH_STRENGTH else 0f

        try {
            negFile.writeBytes(negativeBytes)

            val savedDepthPath: String? = if (initialFlashStrength > 0f && depthEstimator.estimateToFile(negFile, depthFile)) {
                depthFile.absolutePath
            } else {
                null
            }

            val renderOut = uniffi.potato_core.render(
                RenderRequest(
                    negativePath = negFile.absolutePath,
                    filmId = film.id,
                    editEv = 0f,
                    flashStrength = initialFlashStrength,
                    depthMapPath = savedDepthPath,
                    outputPath = tempOut.absolutePath,
                    thumbPath = thumbFile.absolutePath,
                    jpegQuality = 95u.toUByte(),
                    maxLongEdge = maxLongEdge?.toUInt(),
                )
            )

            writeExif(
                negFile = negFile,
                renderedFile = tempOut,
                filmName = film.name,
                iso = film.iso.toInt(),
                editEv = 0f,
                flashStrength = initialFlashStrength,
                location = location,
                prevExportUri = null,
            )
            val exportUri = insertMediaStore(tempOut, createdAt)

            val entity = PhotoEntity(
                id = id,
                createdAt = createdAt,
                negativePath = negFile.absolutePath,
                negativeIsHdr = renderOut.isUltraHdrSource,
                filmId = film.id,
                filmName = film.name,
                captureEv = captureEv,
                editEv = 0f,
                maxLongEdge = maxLongEdge,
                width = renderOut.width.toInt(),
                height = renderOut.height.toInt(),
                exportUri = exportUri.toString(),
                thumbPath = thumbFile.absolutePath,
                editRevision = 0,
                flashFired = flashFired,
                flashStrength = initialFlashStrength,
                depthMapPath = savedDepthPath,
            )
            return entity
        } catch (e: Exception) {
            negFile.delete()
            depthFile.delete()
            thumbFile.delete()
            throw e
        } finally {
            tempOut.delete()
        }
    }

    suspend fun persistNewPhoto(entity: PhotoEntity) {
        dao.upsert(entity)
    }

    /**
     * Ensures a `PDEP` depth map exists for interactive Editor previewing.
     * Reuses the saved `files/depth/{id}.bin` when present, or writes a temporary depth file
     * into `cacheDir/renders/` for non-flash photos (promoted to permanent storage only on save).
     */
    fun ensureTempDepthMap(photo: PhotoEntity): String? {
        val existingPath = photo.depthMapPath
        if (existingPath != null && File(existingPath).exists()) {
            return existingPath
        }
        val negFile = File(photo.negativePath)
        if (!negFile.exists()) return null
        val tempDepth = File(tempDir, "depth_${photo.id}.bin")
        if (tempDepth.exists() && tempDepth.length() > 8L) {
            return tempDepth.absolutePath
        }
        return if (depthEstimator.estimateToFile(negFile, tempDepth)) {
            tempDepth.absolutePath
        } else {
            null
        }
    }

    /**
     * Re-renders full-resolution from the original negative at [newEditEv] and [newFlashStrength]
     * and replaces the exported `DCIM/Potato` file in place.
     */
    suspend fun reEditPhoto(
        photoId: String,
        newEditEv: Float,
        newFlashStrength: Float,
        tempDepthPath: String?,
        filmIso: Int,
    ): PhotoEntity {
        val existing = dao.getById(photoId) ?: error("Photo not found")
        val negFile = File(existing.negativePath)
        require(negFile.exists()) { "Original negative file is missing" }

        val thumbFile = File(existing.thumbPath)
        val tempOut = File(tempDir, "reedit_${existing.id}.jpg")

        val clampedEv = newEditEv.coerceIn(-2f, 2f)
        val snappedEv = if (abs(clampedEv) < 0.01f) 0f else uniffi.potato_core.snapEv(clampedEv, 0.01f)
        val clampedFlash = newFlashStrength.coerceIn(0f, 1f)
        val snappedFlash = if (clampedFlash < 0.01f) 0f else (clampedFlash * 100f).toInt() / 100f

        var persistedDepthPath = existing.depthMapPath?.takeIf { File(it).exists() }
        if (snappedFlash > 0f && persistedDepthPath == null) {
            val permanentDepth = File(depthDir, "${existing.id}.bin")
            val tempFile = tempDepthPath?.let { File(it) }?.takeIf { it.exists() }
            if (tempFile != null) {
                runCatching {
                    tempFile.copyTo(permanentDepth, overwrite = true)
                    if (tempFile.parentFile == tempDir) tempFile.delete()
                    persistedDepthPath = permanentDepth.absolutePath
                }
            }
            if (persistedDepthPath == null && depthEstimator.estimateToFile(negFile, permanentDepth)) {
                persistedDepthPath = permanentDepth.absolutePath
            }
        }

        try {
            val renderOut = uniffi.potato_core.render(
                RenderRequest(
                    negativePath = negFile.absolutePath,
                    filmId = existing.filmId,
                    editEv = snappedEv,
                    flashStrength = snappedFlash,
                    depthMapPath = persistedDepthPath,
                    outputPath = tempOut.absolutePath,
                    thumbPath = thumbFile.absolutePath,
                    jpegQuality = 95u.toUByte(),
                    maxLongEdge = existing.maxLongEdge?.toUInt(),
                )
            )

            val currentUri = Uri.parse(existing.exportUri)
            writeExif(
                negFile = negFile,
                renderedFile = tempOut,
                filmName = existing.filmName,
                iso = filmIso,
                editEv = snappedEv,
                flashStrength = snappedFlash,
                location = null,
                prevExportUri = currentUri,
            )

            // Overwrite the existing DCIM/Potato MediaStore entry in place; if externally removed, recreate it.
            val finalUri = overwriteOrInsertMediaStore(currentUri, tempOut, existing.createdAt)

            val updated = existing.copy(
                editEv = snappedEv,
                flashStrength = snappedFlash,
                depthMapPath = persistedDepthPath,
                width = renderOut.width.toInt(),
                height = renderOut.height.toInt(),
                negativeIsHdr = renderOut.isUltraHdrSource,
                exportUri = finalUri.toString(),
                editRevision = existing.editRevision + 1,
            )
            dao.upsert(updated)
            return updated
        } finally {
            tempOut.delete()
        }
    }

    /** Deletes negative, depth map, thumbnail, Room entry, and exported `DCIM/Potato` MediaStore entry. */
    suspend fun delete(photo: PhotoEntity) {
        dao.deleteById(photo.id)
        runCatching { File(photo.negativePath).delete() }
        runCatching { photo.depthMapPath?.let { File(it).delete() } }
        runCatching { File(tempDir, "depth_${photo.id}.bin").delete() }
        runCatching { File(photo.thumbPath).delete() }
        runCatching {
            appContext.contentResolver.delete(Uri.parse(photo.exportUri), null, null)
        }.onFailure {
            Log.w(TAG, "MediaStore delete skipped/failed for ${photo.exportUri}: ${it.message}")
        }
    }

    /** Decodes a ~2048px display bitmap from the exported full-res URI (with thumbnail fallback). */
    fun loadDisplayBitmap(photo: PhotoEntity, maxDimPx: Int = 2048): Bitmap? {
        val resolver = appContext.contentResolver
        val uri = Uri.parse(photo.exportUri)
        val fromExport = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDimPx) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            } else null
        }.getOrNull()

        return fromExport ?: BitmapFactory.decodeFile(photo.thumbPath)
    }

    private fun writeExif(
        negFile: File,
        renderedFile: File,
        filmName: String,
        iso: Int,
        editEv: Float,
        flashStrength: Float,
        location: Location?,
        prevExportUri: Uri?,
    ) {
        runCatching {
            val src = ExifInterface(negFile)
            val dst = ExifInterface(renderedFile)
            for (tag in COPIED_EXIF_TAGS) {
                src.getAttribute(tag)?.let { dst.setAttribute(tag, it) }
            }
            if (location != null) {
                dst.setGpsInfo(location)
            } else if (prevExportUri != null) {
                // Preserve GPS tags written at capture time when re-editing exposure
                runCatching {
                    appContext.contentResolver.openInputStream(prevExportUri)?.use { prevStream ->
                        val prevExif = ExifInterface(prevStream)
                        for (gpsTag in GPS_EXIF_TAGS) {
                            prevExif.getAttribute(gpsTag)?.let { dst.setAttribute(gpsTag, it) }
                        }
                    }
                }
            }
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            val evTag = if (abs(editEv) < 0.04f) "" else ", EV %+.1f".format(Locale.US, editEv)
            val flashTag = if (flashStrength < 0.01f) "" else ", Flash %.0f%%".format(Locale.US, flashStrength * 100f)
            dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Potato ($filmName$evTag$flashTag)")
            dst.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "Potato Film: $filmName (ISO $iso)$evTag$flashTag")
            dst.saveAttributes()
        }
    }

    private fun insertMediaStore(renderedFile: File, timestampMs: Long): Uri {
        val name = "POTATO_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(timestampMs)) + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + ALBUM)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = appContext.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create MediaStore entry")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                renderedFile.inputStream().use { it.copyTo(out) }
            } ?: error("Could not open MediaStore output stream")
            val ready = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, ready, null, null)
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private fun overwriteOrInsertMediaStore(existingUri: Uri, renderedFile: File, timestampMs: Long): Uri {
        val resolver = appContext.contentResolver
        val overwritten = runCatching {
            resolver.openOutputStream(existingUri, "wt")?.use { out ->
                renderedFile.inputStream().use { it.copyTo(out) }
                true
            } ?: false
        }.getOrDefault(false)

        if (overwritten) {
            runCatching {
                val touch = ContentValues().apply {
                    put(MediaStore.Images.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
                }
                resolver.update(existingUri, touch, null, null)
            }
            return existingUri
        }
        Log.i(TAG, "Existing MediaStore entry missing or unwritable; creating fresh DCIM/Potato export")
        return insertMediaStore(renderedFile, timestampMs)
    }

    companion object {
        private const val TAG = "PotatoRepo"
        private const val ALBUM = "Potato"
        const val DEFAULT_FLASH_STRENGTH = 0.70f

        private val COPIED_EXIF_TAGS = listOf(
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_LENS_MODEL,
        )

        private val GPS_EXIF_TAGS = listOf(
            ExifInterface.TAG_GPS_LATITUDE,
            ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE,
            ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_TIMESTAMP,
            ExifInterface.TAG_GPS_DATESTAMP,
        )
    }
}
