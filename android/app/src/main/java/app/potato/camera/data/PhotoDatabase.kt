package app.potato.camera.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "photos")
data class PhotoEntity(
    @PrimaryKey val id: String,
    val createdAt: Long,
    /** Original unprocessed negative (JPEG or Ultra HDR JPEG_R) stored in `files/negatives/{id}.jpg`. */
    val negativePath: String,
    val negativeIsHdr: Boolean,
    val filmId: String,
    val filmName: String,
    /** Hardware sensor EV compensation at the moment of shooting (informational). */
    val captureEv: Float,
    /** Post-shot digital exposure wheel adjustment (-2.0 .. +2.0 EV). */
    val editEv: Float,
    /** Max long-edge cap if shot in High/Standard quality (`null` = Max native sensor resolution). */
    val maxLongEdge: Int?,
    val width: Int,
    val height: Int,
    /** Public `content://media/...` URI in `DCIM/Potato`, overwritten on re-edit. */
    val exportUri: String,
    /** Local 512px film-rendered thumbnail in `files/thumbs/{id}.jpg`. */
    val thumbPath: String,
    /** Incremented every time the photo is re-edited so UI caches invalidate immediately. */
    val editRevision: Int = 0,
)

@Dao
interface PhotoDao {
    @Query("SELECT * FROM photos ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<PhotoEntity>>

    @Query("SELECT * FROM photos WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): PhotoEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(photo: PhotoEntity)

    @Query("DELETE FROM photos WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Database(entities = [PhotoEntity::class], version = 1, exportSchema = false)
abstract class PhotoDatabase : RoomDatabase() {
    abstract fun photoDao(): PhotoDao

    companion object {
        @Volatile private var instance: PhotoDatabase? = null

        fun get(context: Context): PhotoDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PhotoDatabase::class.java,
                    "potato_photos.db",
                ).fallbackToDestructiveMigration().build().also { instance = it }
            }
    }
}
