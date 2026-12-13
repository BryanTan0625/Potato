package app.potato.camera.util

import android.content.Context
import android.os.StatFs

object StorageGuard {
    /** Require at least 80 MB free before starting a high-MP negative + export write. */
    private const val MIN_FREE_BYTES = 80L * 1024L * 1024L

    fun hasEnoughSpace(context: Context): Boolean =
        runCatching {
            val stat = StatFs(context.filesDir.absolutePath)
            stat.availableBytes >= MIN_FREE_BYTES
        }.getOrDefault(true)
}
