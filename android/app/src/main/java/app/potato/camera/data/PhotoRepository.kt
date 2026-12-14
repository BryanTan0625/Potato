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
    private val thumbsDir = File(appContext.filesDir, "thumbs").apply { mkdirs() }
    private val tempDir = File(appContext.cacheDir, "renders").apply { mkdirs() }

    val photos: Flow<List<PhotoEntity>> = dao.observeAll()

    /**
     * Saves the camera's raw negative, runs the initial full-res film render (`editEv = 0`),
     * exports to `DCIM/Potato`, and records the non-destructive recipe in Room.
     */
    fun captureAndDevelop(
        negativeBytes: ByteArray,
        film: FilmInfo,
        captureEv: Float,
        quality: Quality,
        location: Location? = null,
    ): PhotoEntity {
        val id = UUID.randomUUID().toString()
        val createdAt = System.currentTimeMillis()
        val negFile = File(negativesDir, "$id.jpg")
        val thumbFile = File(thumbsDir, "$id.jpg")
        val tempOut = File(tempDir, "out_$id.jpg")

        val maxLongEdge: Int? = when (quality) {
            Quality.MAX -> null
            Quality.HIGH -> 4096
            Quality.STANDARD -> 2640
        }

        try {
            negFile.writeBytes(negativeBytes)

            val renderOut = uniffi.potato_core.render(
                RenderRequest(
                    negativePath = negFile.absolutePath,
                    filmId = film.id,
                    editEv = 0f,
                    outputPath = tempOut.absolutePath,
                    thumbPath = thumbFile.absolutePath,
                    jpegQuality = 95u.toUByte(),
                    maxLongEdge = maxLongEdge?.toUInt(),
                )
            )

            writeExif(negFile, tempOut, film.name, film.iso.toInt(), editEv = 0f, location = location, prevExportUri = null)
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
            )
            return entity
        } catch (e: Exception) {
            negFile.delete()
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
     * Re-renders full-resolution from the original negative at [newEditEv]
     * and replaces the exported `DCIM/Potato` file in place.
     */
    suspend fun reEditExposure(photoId: String, newEditEv: Float, filmIso: Int): PhotoEntity {
        val existing = dao.getById(photoId) ?: error("Photo not found")
        val negFile = File(existing.negativePath)
        require(negFile.exists()) { "Original negative file is missing" }

        val thumbFile = File(existing.thumbPath)
        val tempOut = File(tempDir, "reedit_${existing.id}.jpg")

        val clampedEv = newEditEv.coerceIn(-2f, 2f)
        val snappedEv = if (abs(clampedEv) < 0.01f) 0f else uniffi.potato_core.snapEv(clampedEv, 0.01f)

        try {
            val renderOut = uniffi.potato_core.render(
                RenderRequest(
                    negativePath = negFile.absolutePath,
                    filmId = existing.filmId,
                    editEv = snappedEv,
                    outputPath = tempOut.absolutePath,
                    thumbPath = thumbFile.absolutePath,
                    jpegQuality = 95u.toUByte(),
                    maxLongEdge = existing.maxLongEdge?.toUInt(),
                )
            )

            val currentUri = Uri.parse(existing.exportUri)
            writeExif(negFile, tempOut, existing.filmName, filmIso, editEv = snappedEv, location = null, prevExportUri = currentUri)

            // Overwrite the existing DCIM/Potato MediaStore entry in place; if externally removed, recreate it.
            val finalUri = overwriteOrInsertMediaStore(currentUri, tempOut, existing.createdAt)

            val updated = existing.copy(
                editEv = snappedEv,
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

    /** Deletes negative, thumbnail, Room entry, and exported `DCIM/Potato` MediaStore entry. */
    suspend fun delete(photo: PhotoEntity) {
        dao.deleteById(photo.id)
        runCatching { File(photo.negativePath).delete() }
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
            dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Potato ($filmName$evTag)")
            dst.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "Potato Film: $filmName (ISO $iso)$evTag")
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
