package app.potato.camera.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import app.potato.camera.camera.DateStampColor
import app.potato.camera.camera.DateStampFormatter
import app.potato.camera.camera.DateStampStyle
import app.potato.camera.camera.LensFilterType
import app.potato.camera.camera.PhotoRatio
import app.potato.camera.camera.Quality
import app.potato.camera.ml.DepthEstimator
import app.potato.camera.util.MotionPhotoMuxer
import app.potato.camera.util.PhotoMetadataFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.potato_core.EditSession
import uniffi.potato_core.FilmInfo
import uniffi.potato_core.RenderRequest
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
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
    private val motionDir = File(appContext.filesDir, "motion").apply { mkdirs() }
    private val thumbsDir = File(appContext.filesDir, "thumbs").apply { mkdirs() }
    private val tempDir = File(appContext.cacheDir, "renders").apply { mkdirs() }
    private val depthEstimator = DepthEstimator(appContext)
    private val noExifGpsIds = ConcurrentHashMap.newKeySet<String>()

    val photos: Flow<List<PhotoEntity>> = dao.observeAll()

    fun close() {
        depthEstimator.close()
    }

    /**
     * Saves the camera's raw negative (plus optional second exposure for physical double exposure),
     * runs MiDaS depth estimation when hardware flash fired and the Xenon flash effect is enabled,
     * runs the initial full-res film render, exports to `DCIM/Potato`, and records the non-destructive
     * recipe in Room.
     */
    fun captureAndDevelop(
        negativeBytes: ByteArray,
        film: FilmInfo,
        captureEv: Float,
        quality: Quality,
        aspectRatio: PhotoRatio = PhotoRatio.DEFAULT,
        flashFired: Boolean = false,
        flashEffectStrength: Float = DEFAULT_FLASH_STRENGTH,
        lensFilterType: LensFilterType = LensFilterType.OFF,
        lensFilterStrength: Int = 0,
        dateStampEnabled: Boolean = false,
        dateStampStyle: DateStampStyle = DateStampStyle.DEFAULT,
        dateStampColor: DateStampColor = DateStampColor.DEFAULT,
        location: Location? = null,
        secondNegativeBytes: ByteArray? = null,
        firstFlashFired: Boolean = flashFired,
        secondFlashFired: Boolean = false,
        motionVideoTempFile: File? = null,
        motionPresentationUs: Long = 0L,
    ): PhotoEntity {
        val id = UUID.randomUUID().toString()
        val createdAt = System.currentTimeMillis()
        val negFile = File(negativesDir, "$id.jpg")
        val neg2File = if (secondNegativeBytes != null) File(negativesDir, "${id}_2.jpg") else null
        val motionFile = if (motionVideoTempFile != null && motionVideoTempFile.exists() && motionVideoTempFile.length() > 1024L) {
            File(motionDir, "$id.mp4")
        } else {
            null
        }
        val depthFile = File(depthDir, "$id.bin")
        val thumbFile = File(thumbsDir, "$id.jpg")
        val tempOut = File(tempDir, "out_$id.jpg")
        val packedOut = File(tempDir, "motion_out_$id.jpg")

        val maxLongEdge: Int? = when (quality) {
            Quality.MAX -> null
            Quality.HIGH -> 4096
            Quality.STANDARD -> 2640
        }
        val initialFlashStrength = if (flashFired) flashEffectStrength.coerceIn(0f, 1f) else 0f
        val effectiveLensStrength = lensFilterType.effectiveStrength(lensFilterStrength)
        val effectiveLensType = if (effectiveLensStrength > 0) lensFilterType else LensFilterType.OFF
        val needsDepthMap = initialFlashStrength > 0f || (effectiveLensType.usesDepth && effectiveLensStrength > 0)
        val stampText: String? = if (dateStampEnabled) DateStampFormatter.format(createdAt) else null

        try {
            negFile.writeBytes(negativeBytes)
            if (neg2File != null && secondNegativeBytes != null) {
                neg2File.writeBytes(secondNegativeBytes)
            }
            if (motionFile != null && motionVideoTempFile != null) {
                motionVideoTempFile.copyTo(motionFile, overwrite = true)
            }

            // For double exposure where only Shot 2 fired flash, estimate depth from Shot 2.
            val depthSourceFile = if (neg2File != null && !firstFlashFired && secondFlashFired) {
                neg2File
            } else {
                negFile
            }
            val savedDepthPath: String? = if (
                needsDepthMap &&
                depthEstimator.estimateToFile(depthSourceFile, depthFile, aspectRatio.longOverShort)
            ) {
                depthFile.absolutePath
            } else {
                null
            }

            val renderOut = uniffi.potato_core.render(
                RenderRequest(
                    negativePath = negFile.absolutePath,
                    secondNegativePath = neg2File?.absolutePath,
                    filmId = film.id,
                    editEv = 0f,
                    editWb = 0f,
                    flashStrength = initialFlashStrength,
                    depthMapPath = savedDepthPath,
                    lensFilterType = effectiveLensType.id,
                    lensFilterStrength = effectiveLensStrength.toUByte(),
                    outputPath = tempOut.absolutePath,
                    thumbPath = thumbFile.absolutePath,
                    jpegQuality = 95u.toUByte(),
                    maxLongEdge = maxLongEdge?.toUInt(),
                    aspectRatio = aspectRatio.longOverShort,
                    dateStampText = stampText,
                    dateStampStyle = dateStampStyle.id,
                    dateStampColor = dateStampColor.id,
                )
            )

            writeExif(
                negFile = negFile,
                renderedFile = tempOut,
                filmName = film.name,
                iso = film.iso.toInt(),
                editEv = 0f,
                editWb = 0f,
                flashStrength = initialFlashStrength,
                lensFilterTag = effectiveLensType.fullTag(effectiveLensStrength),
                isDoubleExposure = neg2File != null,
                isLivePhoto = motionFile != null,
                location = location,
                prevExportUri = null,
            )

            val fileToExport = if (motionFile != null) {
                MotionPhotoMuxer.packMotionPhoto(
                    stillJpeg = tempOut,
                    mp4File = motionFile,
                    outputFile = packedOut,
                    presentationTimestampUs = motionPresentationUs.coerceAtLeast(0L),
                )
                packedOut
            } else {
                tempOut
            }
            val exportUri = insertMediaStore(fileToExport, createdAt)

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
                aspectRatio = aspectRatio.name,
                secondNegativePath = neg2File?.absolutePath,
                motionVideoPath = motionFile?.absolutePath,
                motionPresentationUs = if (motionFile != null) motionPresentationUs.coerceAtLeast(0L) else 0L,
                latitude = location?.latitude,
                longitude = location?.longitude,
                editWb = 0f,
                lensFilterType = effectiveLensType.id,
                lensFilterStrength = effectiveLensStrength,
                dateStampText = stampText,
                dateStampStyle = dateStampStyle.id,
                dateStampColor = dateStampColor.id,
            )
            return entity
        } catch (e: Exception) {
            negFile.delete()
            neg2File?.delete()
            motionFile?.delete()
            depthFile.delete()
            thumbFile.delete()
            throw e
        } finally {
            tempOut.delete()
            packedOut.delete()
        }
    }

    /**
     * Renders a film-graded ghost preview bitmap for Exposure 1 of a double exposure so the user
     * can align Exposure 2 live in the viewfinder.
     */
    fun renderGhostBitmap(
        negativeFile: File,
        filmId: String,
        aspectRatio: PhotoRatio,
        lensFilterType: LensFilterType = LensFilterType.OFF,
        lensFilterStrength: Int = 0,
        maxEdge: UInt = 960u,
    ): Bitmap? {
        var session: EditSession? = null
        return try {
            val effectiveStrength = lensFilterType.effectiveStrength(lensFilterStrength)
            val effectiveType = if (effectiveStrength > 0) lensFilterType else LensFilterType.OFF
            session = EditSession.open(
                negativePath = negativeFile.absolutePath,
                secondNegativePath = null,
                filmId = filmId,
                maxPreviewEdge = maxEdge,
                depthMapPath = null,
                aspectRatio = aspectRatio.longOverShort,
                lensFilterType = effectiveType.id,
                lensFilterStrength = effectiveStrength.toUByte(),
                dateStampText = null,
                dateStampStyle = DateStampStyle.DEFAULT.id,
                dateStampColor = DateStampColor.DEFAULT.id,
            )
            val frame = session.renderPreview(0f, 0f, 0f)
            val w = frame.width.toInt()
            val h = frame.height.toInt()
            if (w <= 0 || h <= 0) return null
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                copyPixelsFromBuffer(ByteBuffer.wrap(frame.rgbaBytes))
            }
        } catch (e: Exception) {
            Log.w(TAG, "renderGhostBitmap failed: ${e.message}")
            null
        } finally {
            runCatching { session?.destroy() }
        }
    }

    /** Allocates a temporary cache file for staging Exposure 1 outside heap RAM. */
    fun createPendingDoubleExposureFile(): File =
        File(tempDir, "pending_double_exp_${System.currentTimeMillis()}.jpg")

    /** Allocates a temporary cache file for exporting a sliced Live Photo MP4 clip. */
    fun createTempMotionVideoFile(): File =
        File(tempDir, "pending_live_${System.currentTimeMillis()}.mp4")

    suspend fun persistNewPhoto(entity: PhotoEntity) {
        withContext(NonCancellable) {
            dao.upsert(entity)
        }
    }

    /**
     * Re-renders full-resolution from the original negative at [newEditEv] and [newEditWb] while
     * preserving the shot's original capture-time `flashStrength` and `depthMapPath`, and replaces
     * the exported `DCIM/Potato` file in place.
     */
    suspend fun reEditAdjustments(
        photoId: String,
        newEditEv: Float,
        newEditWb: Float,
        filmIso: Int,
    ): PhotoEntity? {
        val existing = dao.getById(photoId) ?: return null
        val negFile = File(existing.negativePath)
        if (!negFile.exists()) return null

        val thumbFile = File(existing.thumbPath)
        val tempThumb = File(tempDir, "thumb_reedit_${existing.id}.jpg")
        val tempOut = File(tempDir, "reedit_${existing.id}.jpg")
        val packedOut = File(tempDir, "reedit_motion_${existing.id}.jpg")

        val clampedEv = newEditEv.coerceIn(-2f, 2f)
        val snappedEv = if (abs(clampedEv) < 0.01f) 0f else uniffi.potato_core.snapEv(clampedEv, 0.01f)
        val clampedWb = newEditWb.coerceIn(-100f, 100f)
        val snappedWb = if (abs(clampedWb) < 1f) 0f else uniffi.potato_core.snapWb(clampedWb, 5f)
        val persistedDepthPath = existing.depthMapPath?.takeIf { isValidPdepFile(File(it)) }
        val persistedSecondNegPath = existing.secondNegativePath?.takeIf { File(it).exists() }
        val persistedMotionFile = existing.motionVideoPath?.let(::File)?.takeIf { it.exists() && it.length() > 1024L }
        val photoAspect = PhotoRatio.fromRaw(existing.aspectRatio).longOverShort
        val persistedLensType = LensFilterType.fromRaw(existing.lensFilterType)
        val persistedLensStrength = persistedLensType.effectiveStrength(existing.lensFilterStrength)

        try {
            val renderOut = uniffi.potato_core.render(
                RenderRequest(
                    negativePath = negFile.absolutePath,
                    secondNegativePath = persistedSecondNegPath,
                    filmId = existing.filmId,
                    editEv = snappedEv,
                    editWb = snappedWb,
                    flashStrength = existing.flashStrength,
                    depthMapPath = persistedDepthPath,
                    lensFilterType = if (persistedLensStrength > 0) persistedLensType.id else LensFilterType.OFF.id,
                    lensFilterStrength = persistedLensStrength.toUByte(),
                    outputPath = tempOut.absolutePath,
                    thumbPath = tempThumb.absolutePath,
                    jpegQuality = 95u.toUByte(),
                    maxLongEdge = existing.maxLongEdge?.toUInt(),
                    aspectRatio = photoAspect,
                    dateStampText = existing.dateStampText,
                    dateStampStyle = existing.dateStampStyle,
                    dateStampColor = existing.dateStampColor,
                )
            )
            // Atomically replace thumbnail so concurrent Gallery/ViewModel decodes never see torn JPEGs.
            if (tempThumb.exists()) {
                if (!tempThumb.renameTo(thumbFile)) {
                    tempThumb.copyTo(thumbFile, overwrite = true)
                    tempThumb.delete()
                }
            }

            val currentUri = Uri.parse(existing.exportUri)
            writeExif(
                negFile = negFile,
                renderedFile = tempOut,
                filmName = existing.filmName,
                iso = filmIso,
                editEv = snappedEv,
                editWb = snappedWb,
                flashStrength = existing.flashStrength,
                lensFilterTag = persistedLensType.fullTag(persistedLensStrength),
                isDoubleExposure = persistedSecondNegPath != null,
                isLivePhoto = persistedMotionFile != null,
                location = null,
                prevExportUri = currentUri,
            )

            val fileToExport = if (persistedMotionFile != null) {
                MotionPhotoMuxer.packMotionPhoto(
                    stillJpeg = tempOut,
                    mp4File = persistedMotionFile,
                    outputFile = packedOut,
                    presentationTimestampUs = existing.motionPresentationUs.coerceAtLeast(0L),
                )
                packedOut
            } else {
                tempOut
            }

            // Overwrite the existing DCIM/Potato MediaStore entry in place; if externally removed, recreate it.
            val finalUri = overwriteOrInsertMediaStore(currentUri, fileToExport, existing.createdAt)

            val updated = existing.copy(
                editEv = snappedEv,
                editWb = snappedWb,
                width = renderOut.width.toInt(),
                height = renderOut.height.toInt(),
                negativeIsHdr = renderOut.isUltraHdrSource,
                exportUri = finalUri.toString(),
                editRevision = existing.editRevision + 1,
            )
            withContext(NonCancellable) {
                dao.upsert(updated)
            }
            return updated
        } finally {
            tempThumb.delete()
            tempOut.delete()
            packedOut.delete()
        }
    }

    private fun isValidPdepFile(file: File): Boolean = runCatching {
        if (!file.exists() || file.length() < 12L) return false
        val header = ByteArray(8)
        file.inputStream().use { if (it.read(header) != 8) return false }
        if (header[0] != 'P'.code.toByte() || header[1] != 'D'.code.toByte() ||
            header[2] != 'E'.code.toByte() || header[3] != 'P'.code.toByte()
        ) {
            return false
        }
        val w = (header[4].toInt() and 0xFF) or ((header[5].toInt() and 0xFF) shl 8)
        val h = (header[6].toInt() and 0xFF) or ((header[7].toInt() and 0xFF) shl 8)
        w >= 2 && h >= 2 && file.length() == 8L + w.toLong() * h.toLong()
    }.getOrDefault(false)

    /** Deletes negative, depth map, thumbnail, Room entry, and exported `DCIM/Potato` MediaStore entry. */
    suspend fun delete(photo: PhotoEntity) {
        noExifGpsIds.remove(photo.id)
        dao.deleteById(photo.id)
        deleteLocalAndExportFiles(photo)
    }

    /**
     * Atomically removes all [photos] from Room in batches (so the gallery updates in one pass),
     * then deletes their local negative/depth/thumb files and `DCIM/Potato` MediaStore exports.
     */
    suspend fun deleteAll(photos: List<PhotoEntity>) {
        if (photos.isEmpty()) return
        photos.forEach { noExifGpsIds.remove(it.id) }
        photos.map { it.id }.chunked(500).forEach { chunk ->
            dao.deleteByIds(chunk)
        }
        photos.forEach { deleteLocalAndExportFiles(it) }
    }

    private fun deleteLocalAndExportFiles(photo: PhotoEntity) {
        runCatching { File(photo.negativePath).delete() }
        runCatching { photo.secondNegativePath?.let { File(it).delete() } }
        runCatching { photo.motionVideoPath?.let { File(it).delete() } }
        runCatching { photo.depthMapPath?.let { File(it).delete() } }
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
                val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
                // Avoid decoding 12-50MP frames at ~50MB when just above maxDimPx.
                while (maxSide / sample > (maxDimPx * 1.4f).toInt()) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            } else null
        }.getOrNull()

        return fromExport ?: BitmapFactory.decodeFile(photo.thumbPath)
    }

    /**
     * Backfills GPS coordinates from exported EXIF for pre-migration photos and reverse-geocodes
     * coordinates into a cached human-readable place name when online. Safe to call repeatedly;
     * updates Room so observers refresh automatically.
     */
    suspend fun ensureLocationResolved(photo: PhotoEntity) {
        var lat = photo.latitude
        var lon = photo.longitude

        if (lat == null || lon == null) {
            if (photo.id in noExifGpsIds) return
            val exifLatLon = withContext(Dispatchers.IO) { readExifLatLong(photo) }
            if (exifLatLon == null) {
                noExifGpsIds.add(photo.id)
                return
            }
            lat = exifLatLon[0]
            lon = exifLatLon[1]
            dao.updateLocation(photo.id, lat, lon, photo.locationName)
        }

        if (!photo.locationName.isNullOrBlank()) return

        val resolvedName = reverseGeocode(lat, lon) ?: return
        dao.updateLocation(photo.id, lat, lon, resolvedName)
    }

    private fun readExifLatLong(photo: PhotoEntity): DoubleArray? {
        val fromExport = runCatching {
            appContext.contentResolver.openInputStream(Uri.parse(photo.exportUri))?.use { stream ->
                ExifInterface(stream).latLong
            }
        }.getOrNull()?.takeIf { it.size == 2 && it[0].isFinite() && it[1].isFinite() }
        if (fromExport != null) return fromExport

        return runCatching {
            val negFile = File(photo.negativePath)
            if (negFile.exists()) ExifInterface(negFile).latLong else null
        }.getOrNull()?.takeIf { it.size == 2 && it[0].isFinite() && it[1].isFinite() }
    }

    private suspend fun reverseGeocode(latitude: Double, longitude: Double): String? {
        if (!Geocoder.isPresent()) return null
        val address: Address = withTimeoutOrNull(GEOCODE_TIMEOUT_MS) {
            runCatching {
                val geocoder = Geocoder(appContext, Locale.getDefault())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    suspendCancellableCoroutine<Address?> { cont ->
                        geocoder.getFromLocation(latitude, longitude, 1, object : Geocoder.GeocodeListener {
                            override fun onGeocode(addresses: MutableList<Address>) {
                                if (cont.isActive) cont.resume(addresses.firstOrNull())
                            }

                            override fun onError(errorMessage: String?) {
                                if (cont.isActive) cont.resume(null)
                            }
                        })
                    }
                } else {
                    withContext(Dispatchers.IO) {
                        @Suppress("DEPRECATION")
                        geocoder.getFromLocation(latitude, longitude, 1)?.firstOrNull()
                    }
                }
            }.getOrNull()
        } ?: return null

        return PhotoMetadataFormatter.formatPlaceName(
            subLocality = address.subLocality,
            locality = address.locality,
            subAdminArea = address.subAdminArea,
            adminArea = address.adminArea,
            countryName = address.countryName,
        )
    }

    private fun writeExif(
        negFile: File,
        renderedFile: File,
        filmName: String,
        iso: Int,
        editEv: Float,
        editWb: Float = 0f,
        flashStrength: Float,
        lensFilterTag: String? = null,
        isDoubleExposure: Boolean,
        isLivePhoto: Boolean,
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
                // Preserve GPS tags written at capture time when re-editing adjustments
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
            val wbTag = if (abs(editWb) < 1f) "" else ", WB %+.0f".format(Locale.US, editWb)
            val flashTag = if (flashStrength < 0.01f) "" else ", Flash %.0f%%".format(Locale.US, flashStrength * 100f)
            val lensTag = if (lensFilterTag.isNullOrBlank()) "" else ", $lensFilterTag"
            val dblTag = if (isDoubleExposure) ", Double Exposure" else ""
            val liveTag = if (isLivePhoto) ", Live Photo" else ""
            dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Potato ($filmName$lensTag$dblTag$liveTag$evTag$wbTag$flashTag)")
            dst.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "Potato Film: $filmName (ISO $iso)$lensTag$dblTag$liveTag$evTag$wbTag$flashTag")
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
        private const val GEOCODE_TIMEOUT_MS = 4_000L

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
