package com.camapp.probe.queue

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.SkipQueryVerification
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File
import kotlinx.coroutines.flow.Flow

/**
 * A frame as stored. It is [Stage.Ready] exactly when [scan] is what [recipe] asks for: either made with
 * it, or [made elsewhere][FrameQueue.keepScan] in its place. While it is [missing], the rest says what to go on
 * with once the original is back.
 */
@Entity(tableName = "frames", indices = [Index("file", unique = true)])
internal data class FrameRow(
    /** SQLite hands these out and, because of AUTOINCREMENT, never repeats one from a deleted frame. */
    @PrimaryKey(autoGenerate = true) val number: Long = 0,
    /** The name of the original. Android may move the directory it is in. */
    val file: String,
    val modified: Long,
    val size: Long,
    val recipe: String,
    /** The place in the queue. Lower ones develop first. */
    val position: Long,
    val stage: Stage = Stage.Waiting,
    val failure: String? = null,
    /** The render in progress. Its scan will have the same id. */
    val job: String? = null,
    /** How often in a row the app died while developing this frame. */
    val interruptions: Int = 0,
    /** Whether the original is gone, although nobody deleted it here. */
    val missing: Boolean = false,
    val deleting: Boolean = false,
    /** The [recipe] that the frame began with, which stays. Never null in practice, see [KeepFirstRecipe]. */
    @ColumnInfo(name = "first_recipe") val firstRecipe: String? = recipe,
    @Embedded(prefix = "scan_") val scan: ScanRow? = null,
)

/** The last scan that was finished. [ScanFiles] keeps its pictures under [id]. */
internal data class ScanRow(val id: String, val recipe: String, val width: Int, val height: Int)

/** What applies to the whole queue, in a single row. There is none until the first pause. */
@Entity(tableName = "control")
internal data class Control(@PrimaryKey val id: Int = 0, val paused: Boolean)

@Dao
internal interface QueueDao {
    @Query("SELECT * FROM frames WHERE NOT deleting ORDER BY number DESC")
    fun observe(): Flow<List<FrameRow>>

    @Query("SELECT EXISTS(SELECT 1 FROM control WHERE paused)")
    fun observePaused(): Flow<Boolean>

    @Query("SELECT EXISTS(SELECT 1 FROM control WHERE paused)")
    suspend fun isPaused(): Boolean

    /** Whether the queue was ever paused or resumed. */
    @Query("SELECT EXISTS(SELECT 1 FROM control)")
    suspend fun hasControl(): Boolean

    /** Turns false once the queue is paused, or the frame of [job] is deleted or needs something else. */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM frames WHERE job = :job) " +
            "AND NOT EXISTS(SELECT 1 FROM control WHERE paused)",
    )
    fun observeWanted(job: String): Flow<Boolean>

    /** Includes the frames that are being deleted. */
    @Query("SELECT * FROM frames")
    suspend fun all(): List<FrameRow>

    @Query("SELECT * FROM frames WHERE deleting")
    suspend fun deleting(): List<FrameRow>

    @Query("SELECT * FROM frames WHERE file = :file AND NOT deleting")
    suspend fun findFile(file: String): FrameRow?

    /** Whether [file] has a row, even one that is being deleted. */
    @Query("SELECT EXISTS(SELECT 1 FROM frames WHERE file = :file)")
    suspend fun hasFile(file: String): Boolean

    @Query("SELECT * FROM frames WHERE job = :job")
    suspend fun findJob(job: String): FrameRow?

    /** The frame to develop now, or null if none is waiting or the queue is paused. */
    @Query(
        "SELECT * FROM frames WHERE stage = 'Waiting' AND NOT deleting AND NOT missing " +
            "AND NOT EXISTS(SELECT 1 FROM control WHERE paused) ORDER BY position LIMIT 1",
    )
    suspend fun next(): FrameRow?

    /** The first free position behind every other. */
    @Query("SELECT COALESCE(MAX(position), 0) + 1 FROM frames")
    suspend fun tail(): Long

    @Query(
        "SELECT COUNT(*) FROM frames WHERE stage IN ('Waiting', 'Developing') " +
            "AND NOT deleting AND NOT missing",
    )
    suspend fun countUnfinished(): Int

    /** The highest number that a frame ever had, or 0 before the first one. The table is SQLite's own. */
    @SkipQueryVerification
    @Query("SELECT COALESCE((SELECT seq FROM sqlite_sequence WHERE name = 'frames'), 0)")
    suspend fun lastNumber(): Long

    /**
     * The highest number of a frame that is still there. Room can't watch the table of [lastNumber], but that only
     * changes along with this one.
     */
    @Query("SELECT COALESCE(MAX(number), 0) FROM frames")
    fun observeHighest(): Flow<Long>

    /** Fails if a file already has a row. Ignoring that instead would still use up a number. */
    @Insert
    suspend fun insert(rows: List<FrameRow>)

    @Update
    suspend fun update(row: FrameRow)

    @Update
    suspend fun update(rows: List<FrameRow>)

    /** Sends whatever counts as developing back to its place in the queue. Only for when no job is running. */
    @Query("UPDATE frames SET stage = 'Waiting', job = NULL WHERE stage = 'Developing'")
    suspend fun resetDeveloping()

    @Query("DELETE FROM frames WHERE number = :number")
    suspend fun delete(number: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun set(control: Control)

    /**
     * Adds [rows] that have their numbers already, has new ones begin after [last], and replaces whatever pause
     * there is. All of it or nothing.
     */
    @Transaction
    suspend fun restore(rows: List<FrameRow>, last: Long, paused: Boolean) {
        insert(rows)
        if (lastNumber() < last) {
            // SQLite remembers the number of a row even after that is gone.
            insert(listOf(FrameRow(number = last, file = "", modified = 0, size = 0, recipe = "", position = 0)))
            delete(last)
        }
        set(Control(paused = paused))
    }
}

/**
 * Version 1 didn't keep what a frame began with. The recipe that it has by now is the closest that is left, and an
 * edit no longer changes it from here on. SQLite can't add a column that is never null without a made-up default.
 */
private object KeepFirstRecipe : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE frames ADD COLUMN first_recipe TEXT")
        db.execSQL("UPDATE frames SET first_recipe = recipe")
    }
}

@Database(entities = [FrameRow::class, Control::class], version = 2)
internal abstract class QueueDatabase : RoomDatabase() {
    abstract fun queue(): QueueDao

    private lateinit var file: File
    private lateinit var watch: CorruptionWatch
    private lateinit var openAnother: () -> QueueDatabase

    /** Whether the file has turned out to be corrupt. Then only [replace] helps. */
    val corrupt: Boolean get() = watch.corrupt

    /** Whether the database turns out to be [corrupt] now that it has caused this [failure]. */
    fun isCorrupt(failure: Throwable): Boolean = watch.isCorrupt(failure)

    /**
     * Closes this, sets the corrupt file aside and returns an empty database in its place. If the file can't be
     * moved, this throws an IOException. It stays where it is then, and this can be repeated.
     */
    fun replace(): QueueDatabase {
        close() // First, so that nothing still writes to a file that has another name by then.
        setAside(file)
        return openAnother()
    }

    companion object {
        /** Opens the database next to the originals, which are never backed up and neither should this be. */
        fun open(context: Context, originals: File): QueueDatabase {
            val file = File(originals, "queue/frames.db")
            val watch = CorruptionWatch()
            return Room.databaseBuilder(context, QueueDatabase::class.java, file.path)
                .openHelperFactory(watch)
                .addMigrations(KeepFirstRecipe)
                // Writes are few and short, and one that was acknowledged has to survive a power cut.
                .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
                .addCallback(object : RoomDatabase.Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) = db.execSQL("PRAGMA synchronous = FULL")
                })
                .build()
                .also {
                    it.file = file
                    it.watch = watch
                    it.openAnother = { open(context, originals) }
                }
        }
    }
}
