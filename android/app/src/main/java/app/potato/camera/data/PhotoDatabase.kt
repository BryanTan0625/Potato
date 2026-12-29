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
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import app.potato.camera.camera.DateStampColor
import app.potato.camera.camera.DateStampStyle
import app.potato.camera.camera.PhotoRatio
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
    /** True if the phone's hardware flash fired during capture. */
    val flashFired: Boolean = false,
    /** Non-destructive 3D Xenon film flash strength (`0.0 .. 1.0`). */
    val flashStrength: Float = 0f,
    /** Optional path to cached 256×256 PDEP monocular depth map in `files/depth/{id}.bin`. */
    val depthMapPath: String? = null,
    /** Capture-time photo aspect ratio (`PhotoRatio.name`, defaults to `RATIO_4_3`). */
    val aspectRatio: String = PhotoRatio.DEFAULT.name,
    /** Optional second exposure negative (`files/negatives/{id}_2.jpg`) for physical double exposure. */
    val secondNegativePath: String? = null,
    /** Optional local film-filtered Live Photo clip (`files/motion/{id}.mp4`) for playback & Motion Photo V2 re-muxing. */
    val motionVideoPath: String? = null,
    /** Exact microsecond offset of the still shutter inside [motionVideoPath] for Motion Photo V2 XMP. */
    val motionPresentationUs: Long = 0L,
    /** Capture-time GPS latitude if location was enabled. */
    val latitude: Double? = null,
    /** Capture-time GPS longitude if location was enabled. */
    val longitude: Double? = null,
    /** Cached reverse-geocoded place name (e.g. "Shibuya, Tokyo"). */
    val locationName: String? = null,
    /** Post-shot white balance temperature adjustment (`-100 .. +100`, `0` = As Shot). */
    val editWb: Float = 0f,
    /** Capture-time optical lens filter ID (`"none"`, `"black_mist"`, `"white_mist"`, `"glare"`, `"atmos"`). */
    val lensFilterType: String = "none",
    /** Capture-time optical lens filter grade (`0` = Off, `1..3` = Light / Medium / Strong). */
    val lensFilterStrength: Int = 0,
    /** Capture-time formatted date & time stamp (`YYYY/MM/DD  HH:MM`), or `null` when shot without a stamp. */
    val dateStampText: String? = null,
    /** Capture-time date stamp style ID (`"quartz"` or `"ccd_pixel"`). */
    val dateStampStyle: String = DateStampStyle.DEFAULT.id,
    /** Capture-time date stamp color ID (`"amber"`, `"yellow"`, or `"white"`). */
    val dateStampColor: String = DateStampColor.DEFAULT.id,
)

@Dao
interface PhotoDao {
    @Query("SELECT * FROM photos ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<PhotoEntity>>

    @Query("SELECT * FROM photos WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): PhotoEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(photo: PhotoEntity)

    @Query("UPDATE photos SET latitude = :latitude, longitude = :longitude, locationName = :locationName WHERE id = :id")
    suspend fun updateLocation(id: String, latitude: Double, longitude: Double, locationName: String?)

    @Query("DELETE FROM photos WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM photos WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)
}

@Database(entities = [PhotoEntity::class], version = 10, exportSchema = false)
abstract class PhotoDatabase : RoomDatabase() {
    abstract fun photoDao(): PhotoDao

    companion object {
        @Volatile private var instance: PhotoDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN flashFired INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE photos ADD COLUMN flashStrength REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE photos ADD COLUMN depthMapPath TEXT")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN aspectRatio TEXT NOT NULL DEFAULT 'RATIO_4_3'")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN latitude REAL")
                db.execSQL("ALTER TABLE photos ADD COLUMN longitude REAL")
                db.execSQL("ALTER TABLE photos ADD COLUMN locationName TEXT")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN secondNegativePath TEXT")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN motionVideoPath TEXT")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN motionPresentationUs INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN editWb REAL NOT NULL DEFAULT 0.0")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN lensFilterType TEXT NOT NULL DEFAULT 'none'")
                db.execSQL("ALTER TABLE photos ADD COLUMN lensFilterStrength INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN dateStampText TEXT")
                db.execSQL("ALTER TABLE photos ADD COLUMN dateStampStyle TEXT NOT NULL DEFAULT 'quartz'")
                db.execSQL("ALTER TABLE photos ADD COLUMN dateStampColor TEXT NOT NULL DEFAULT 'amber'")
            }
        }

        fun get(context: Context): PhotoDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PhotoDatabase::class.java,
                    "potato_photos.db",
                ).addMigrations(
                    MIGRATION_1_2,
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                    MIGRATION_7_8,
                    MIGRATION_8_9,
                    MIGRATION_9_10,
                )
                    .build()
                    .also { instance = it }
            }
    }
}
