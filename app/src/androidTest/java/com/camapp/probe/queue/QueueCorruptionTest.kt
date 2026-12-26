package com.camapp.probe.queue

import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val WARM = "look=Warm\ngrain=false"
private const val COOL = "look=Cool\ngrain=false"
private const val GRAINY = "look=Warm\ngrain=true"

/** What becomes of the frames once their database is damaged or gone. */
class QueueCorruptionTest {
    private lateinit var originals: File
    private lateinit var queue: FrameQueue
    private val opened = mutableListOf<QueueDatabase>()

    @get:Rule val folder = TemporaryFolder()

    @Before fun openAnEmptyQueue() {
        originals = folder.newFolder()
        restart()
    }

    @After fun closeDatabases() = opened.forEach { it.close() }

    @Test fun aCorruptDatabaseIsSetAsideAndItsFramesComeBack() = test {
        fillTheRoll()
        val before = queue.frames.first()
        val damaged = corruptAfterClosing()
        restart()

        assertEquals(before, queue.frames.first())
        assertTrue(queue.paused.first())
        assertArrayEquals(damaged, aside.readBytes())
        // Number 4 was deleted, and still nobody else gets it.
        assertEquals(5L, register("CAM_5_1.dng").number)

        // The new one is as good as any.
        restart()
        assertEquals(listOf(5L, 3L, 2L, 1L), queue.frames.first().map { it.number })
        queue.setPaused(false)
        val order = mutableListOf<Long>()
        while (queue.developNext { order += it.number; photo() } == DevelopmentOutcome.Developed) Unit
        assertEquals("In the order that they were in", listOf(3L, 1L, 5L), order)
    }

    @Test fun aChangeThatFindsTheDatabaseCorruptIsStillMade() = test {
        register("CAM_1_1.dng")
        val second = register("CAM_2_1.dng")
        queue.developNext { photo() }
        corrupt()
        queue.develop(2, COOL)
        assertTrue(aside.isFile)
        assertEquals(COOL, queue.find(second.original)?.recipe)
        assertEquals(listOf(Stage.Waiting, Stage.Ready), queue.frames.first().map { it.stage })

        corrupt()
        assertEquals(DevelopmentOutcome.Developed, queue.developNext { photo() })
        corrupt()
        queue.delete(1)
        corrupt()
        assertEquals(3L, register("CAM_3_1.dng", COOL).number)
        restart()
        assertEquals(listOf(3L to COOL, 2L to COOL), queue.frames.first().map { it.number to it.recipe })
        assertEquals(Stage.Ready, queue.find(second.original)?.stage)
    }

    @Test fun aScanThatIsStoredInACorruptDatabaseIsNotLost() = test {
        val original = register("CAM_1_1.dng").original
        val jpeg = photo(width = 300)
        val scans = scanFiles(originals) { corrupt() }
        restart(scans)
        assertEquals(Kept.Scan, queue.keepScan(original, COOL, jpeg, madeWith = GRAINY))
        val frame = queue.find(original)!!
        assertEquals(Triple(COOL, Stage.Ready, GRAINY), frame.run { Triple(recipe, stage, scan?.recipe) })
        assertArrayEquals(jpeg, frame.scan!!.jpeg.readBytes())
        assertTrue(aside.isFile)
    }

    @Test fun whoeverWatchesTheStripAlsoSeesTheNextDatabase() = test {
        register("CAM_1_1.dng")
        val watching = CompletableDeferred<Unit>()
        val seen = async {
            queue.frames.onEach { watching.complete(Unit) }.first { strip -> strip.any { it.recipe == COOL } }
        }
        watching.await()
        corrupt()
        queue.develop(1, COOL)
        assertEquals(1L, seen.await().single().number)
    }

    /** Nothing but the query itself reads the database here. */
    @Test fun lookingAtTheQueueIsEnoughToFindTheDatabaseCorrupt() = test {
        fillTheRoll()
        val before = queue.frames.first()
        corrupt()
        assertEquals(before, queue.frames.first())
        assertTrue(aside.isFile)
        corrupt()
        assertTrue(queue.paused.first())
        assertTrue(asideAgain(1).isFile)

        // Even if several do at once, it is replaced only once.
        corrupt()
        val seen = List(6) { async(Dispatchers.Default) { queue.frames.first() } }.awaitAll()
        assertEquals(List(6) { before }, seen)
        assertTrue(asideAgain(2).isFile)
        assertFalse(asideAgain(3).exists())
    }

    /** Whether it is the render's own watch that finds it corrupt, or somebody else. */
    @Test fun aRenderStopsWhenItsDatabaseIsReplaced() = test {
        register("CAM_1_1.dng", COOL)
        assertEquals(DevelopmentOutcome.Stopped, queue.developNext {
            corrupt()
            queue.frames.first()
            awaitCancellation()
        })
        assertTrue(aside.isFile)
        assertEquals(COOL to Stage.Waiting, queue.frames.first().single().run { recipe to stage })
        assertEquals(DevelopmentOutcome.Developed, queue.developNext { photo() })
    }

    /** What can still be read of a corrupt database may look fine, but not be all of it. */
    @Test fun aChangeThatFailsOnACorruptDatabaseLeavesTheBackupAlone() = test {
        val original = register("CAM_1_1.dng").original
        register("CAM_2_1.dng")
        queue.develop(1, COOL)
        val before = queue.frames.first()
        val kept = backup.readBytes()
        loseTheRows()
        assertEquals(COOL, queue.ensureRegistered(original)?.recipe)
        assertTrue(aside.isFile)
        assertEquals(before, queue.frames.first())
        assertArrayEquals(kept, backup.readBytes())
    }

    @Test fun aLostDatabaseIsNoDifferent() = test {
        fillTheRoll()
        val before = queue.frames.first()
        closeDatabases()
        for (file in File(originals, "queue").listFiles()!!) {
            if (file.name.startsWith("frames.db")) assertTrue(file.delete())
        }
        restart()
        assertEquals(before, queue.frames.first())
        assertEquals(5L, register("CAM_5_1.dng").number)
    }

    /** As after an update from a version that kept none. */
    @Test fun aDatabaseWithoutABackupGetsOneWhenItIsOpened() = test {
        fillTheRoll()
        val before = queue.frames.first()
        closeDatabases()
        assertTrue(backup.delete())
        restart()
        assertEquals(before, queue.frames.first())
        assertTrue(backup.isFile)

        corruptAfterClosing()
        restart()
        assertEquals(before, queue.frames.first())
    }

    /** The database goes first, as long as there is nothing wrong with it. */
    @Test fun aDamagedOrOutdatedBackupChangesNothing() = test {
        register("CAM_1_1.dng")
        val outdated = backup.readBytes()
        queue.develop(1, COOL)
        register("CAM_2_1.dng")
        val before = queue.frames.first()
        for (bytes in listOf(outdated, backup.readBytes().apply { this[size / 2]++ })) {
            closeDatabases()
            backup.writeBytes(bytes)
            restart()
            assertEquals(before, queue.frames.first())
        }
    }

    @Test fun aPhotoWhoseOriginalIsGoneKeepsItsScanToo() = test {
        val original = register("CAM_1_1.dng").original
        queue.developNext { photo() }
        assertTrue(original.delete())
        corruptAfterClosing()
        restart()
        val frame = queue.frames.first().single()
        assertTrue(frame.originalMissing)
        assertTrue(frame.scan!!.jpeg.isFile)
    }

    @Test fun aDeletionThatWasNotCompleteStaysOne() = test {
        val original = register("CAM_1_1.dng").original
        assertTrue(original.delete())
        val obstacle = File(original, "in the way").apply { assertTrue(mkdirs()) }
        assertTrue(runCatching { queue.delete(1) }.exceptionOrNull() is IOException)
        corruptAfterClosing()
        assertTrue(obstacle.delete())
        restart()
        assertEquals(emptyList<QueueFrame>(), queue.frames.first())
        assertFalse(original.exists())
    }

    /** The only good copy of something may be in any of them. */
    @Test fun anEarlierCorruptDatabaseIsNeverOverwritten() = test {
        register("CAM_1_1.dng")
        val damaged = List(3) { time ->
            val bytes = corruptAfterClosing(fill = 0x5A + time)
            restart()
            assertEquals(1L, queue.frames.first().single().number)
            bytes
        }
        assertArrayEquals(damaged[0], aside.readBytes())
        assertArrayEquals(damaged[1], asideAgain(1).readBytes())
        assertArrayEquals(damaged[2], asideAgain(2).readBytes())
    }

    @Test fun thePartsOfADatabaseStayTogether() {
        val file = File(folder.newFolder(), "frames.db")
        val suffixes = listOf("", "-journal", "-wal", "-shm")
        fun part(name: String, suffix: String) = File(file.path + name + suffix)
        fun assertAside(name: String, contents: String) =
            suffixes.forEach { assertEquals("$contents$it", part(name, it).readText()) }

        for (time in 0..1) {
            suffixes.forEach { part("", it).writeText("$time$it") }
            setAside(file)
            assertEquals(emptyList<String>(), suffixes.filter { part("", it).exists() })
        }
        assertAside(".corrupt", "0")
        assertAside(".corrupt.1", "1")

        // Even if the app died after some of them.
        suffixes.drop(1).forEach { part(".corrupt.2", it).writeText("2$it") }
        file.writeText("2")
        setAside(file)
        assertAside(".corrupt.2", "2")
    }

    /** SQLite finds nothing wrong with these, but Room does, and it doesn't throw an SQLiteException for it. */
    @Test fun aDatabaseThatRoomDoesNotRecognizeIsSetAsideToo() = test {
        fillTheRoll()
        val before = queue.frames.first()
        val damages = listOf(
            listOf("UPDATE room_master_table SET identity_hash = 'damaged'"),
            listOf("DELETE FROM room_master_table"),
            listOf("DROP TABLE room_master_table", "ALTER TABLE control ADD COLUMN damaged TEXT"),
            listOf("DROP TABLE room_master_table", "CREATE TABLE room_master_table (id INTEGER PRIMARY KEY)"),
            listOf("PRAGMA user_version = 77"),
            listOf("PRAGMA user_version = -7"),
        )
        damages.forEachIndexed { time, damage ->
            closeDatabases()
            openDirectly { sql -> damage.forEach(sql::execSQL) }
            val damaged = database.readBytes()
            restart()
            assertEquals("$damage", before, queue.frames.first())
            assertTrue("$damage", queue.paused.first())
            assertArrayEquals("$damage", damaged, (if (time == 0) aside else asideAgain(time)).readBytes())
        }
        assertEquals(5L, register("CAM_5_1.dng").number)
    }

    /** That is a mistake in the app, and nothing is wrong with the photos. */
    @Test fun aMissingMigrationIsNoCorruption() = test {
        register("CAM_1_1.dng")
        closeDatabases()
        val later = object : SupportSQLiteOpenHelper.Callback(2) {
            override fun onCreate(db: SupportSQLiteDatabase): Unit = throw AssertionError("It is there already")
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int): Unit =
                throw IllegalStateException("No migration from $oldVersion to $newVersion") // As Room does.
        }
        val watch = CorruptionWatch()
        val configuration = SupportSQLiteOpenHelper.Configuration
            .builder(InstrumentationRegistry.getInstrumentation().targetContext).name(database.path).callback(later).build()
        watch.create(configuration).use { helper ->
            val failure = assertThrows(IllegalStateException::class.java) { helper.writableDatabase }
            assertEquals("No migration from 1 to 2", failure.message)
        }
        assertFalse(watch.corrupt)
        restart()
        assertEquals(1L, queue.frames.first().single().number)
    }

    /** Left alone, the library that opens the database would delete it for this. */
    @Test fun aDatabaseWithASingleDamagedPageIsSetAsideAndNotDeleted() = test {
        fillTheRoll()
        val before = queue.frames.first()
        closeDatabases()
        val (size, page) = openDirectly { sql ->
            sql.pageSize to
                DatabaseUtils.longForQuery(sql, "SELECT rootpage FROM sqlite_master WHERE name = 'room_master_table'", null)
        }
        RandomAccessFile(database, "rw").use {
            it.seek((page - 1) * size)
            it.write(ByteArray(size.toInt()) { 0x5A })
        }
        val damaged = database.readBytes()
        restart()
        assertEquals(before, queue.frames.first())
        assertArrayEquals(damaged, aside.readBytes())
    }

    @Test fun aPauseComesBackEvenBeforeTheFirstPhoto() = test {
        for (paused in listOf(true, false)) {
            queue.setPaused(paused)
            corruptAfterClosing()
            restart()
            assertEquals(paused, queue.paused.first())
        }
        assertEquals(1L, register("CAM_1_1.dng").number)
    }

    /** As when a copy of the database from before is put back. */
    @Test fun anOutdatedDatabaseDoesNotBringBackAPause() = test {
        register("CAM_1_1.dng")
        queue.setPaused(true)
        closeDatabases()
        val outdated = database.readBytes()
        restart()
        queue.setPaused(false)
        register("CAM_2_1.dng")
        closeDatabases()
        database.writeBytes(outdated)
        restart()
        assertEquals(listOf(2L, 1L), queue.frames.first().map { it.number })
        assertFalse(queue.paused.first())
    }

    /** Nothing may be deleted then, and nothing may begin from zero either. */
    @Test fun aCorruptDatabaseThatCannotBeSetAsideStaysWhereItIs() = test {
        val original = register("CAM_1_1.dng").original
        queue.develop(1, COOL)
        val damaged = corruptAfterClosing()
        restart()
        whileNothingCanBeSetAside {
            repeat(2) {
                val failure = runCatching { queue.find(original) }.exceptionOrNull()
                assertTrue("$failure", failure is IOException || failure is SQLiteException)
            }
            assertArrayEquals(damaged, database.readBytes())
        }

        assertEquals(COOL, queue.find(original)?.recipe)
        assertArrayEquals(damaged, aside.readBytes())
    }

    /** Or the strip would stand still, and nobody would know why. */
    @Test fun whoeverLooksAtTheQueueHearsThatItsDatabaseCannotBeSetAside() = test {
        fillTheRoll()
        val before = queue.frames.first()
        corrupt()
        whileNothingCanBeSetAside {
            repeat(2) { // The first time it is still open, and then it is closed.
                val failures = List(6) { index ->
                    async(Dispatchers.Default) {
                        runCatching { (if (index % 2 == 0) queue.frames else queue.paused).first() }.exceptionOrNull()
                    }
                }.awaitAll()
                assertTrue("$failures", failures.all { it is IOException })
            }
        }
        assertEquals(before, queue.frames.first())
        assertTrue(aside.isFile)
    }

    /**
     * Leaves the first photo waiting with another look, the second with grain, the third as it came, and none of
     * the fourth. The queue is paused.
     */
    private suspend fun fillTheRoll() {
        val second = List(4) { register("CAM_${it + 1}_1.dng") }[1]
        queue.keepScan(second.original, WARM, photo(), madeWith = GRAINY)
        queue.develop(1, COOL)
        queue.delete(4)
        queue.setPaused(true)
    }

    private val database get() = File(originals, "queue/frames.db")
    private val aside get() = File(originals, "queue/frames.db.corrupt")
    private fun asideAgain(time: Int) = File("${aside.path}.$time")
    private val backup get() = File(originals, "queue/backup.txt")

    private suspend fun register(name: String, recipe: String? = null): QueueFrame {
        val original = File(originals, name).apply { writeText("The negative $name") }
        return checkNotNull(queue.ensureRegistered(original, recipe))
    }

    private fun restart(scans: ScanFiles = ScanFiles(File(originals, "queue/scans"))) {
        val database = QueueDatabase.open(InstrumentationRegistry.getInstrumentation().targetContext, originals)
        opened += database
        queue = FrameQueue(database, originals, WARM, scans = scans)
    }

    /** Changes the closed database without Room, and leaves nothing beside it. */
    private fun <T> openDirectly(change: (SQLiteDatabase) -> T): T {
        val parameters = SQLiteDatabase.OpenParams.Builder().setJournalMode("TRUNCATE").build()
        return SQLiteDatabase.openDatabase(database, parameters).use(change)
    }

    private fun corruptAfterClosing(fill: Int = 0x5A): ByteArray {
        closeDatabases()
        corrupt(fill)
        return database.readBytes()
    }

    /** Overwrites every page, as nothing short of that is sure to be noticed at once. */
    private fun corrupt(fill: Int = 0x5A) = RandomAccessFile(database, "rw").use {
        it.write(ByteArray(it.length().toInt()) { fill.toByte() })
        it.fd.sync()
    }

    /**
     * Has the open database read as if there were no frames, as damage in just the wrong place can. Only looking
     * for one by its file tells that it is corrupt.
     */
    private fun loseTheRows() {
        val sql = opened.last().openHelper.writableDatabase
        fun page(name: String) = sql.query("SELECT rootpage FROM sqlite_master WHERE name = '$name'").use {
            assertTrue(it.moveToFirst())
            (it.getLong(0) - 1) * sql.pageSize
        }
        val table = page("frames")
        val index = page("index_frames_file")
        RandomAccessFile(database, "rw").use {
            it.seek(table + 3)
            it.writeShort(0) // How many rows are on the page.
            it.seek(index)
            it.write(0x5A) // No kind of page.
            it.seek(24)
            val changes = it.readInt()
            it.seek(24)
            it.writeInt(changes + 1) // Or SQLite would go by the pages that it has in memory.
            it.fd.sync()
        }
    }

    private suspend fun whileNothingCanBeSetAside(action: suspend () -> Unit) {
        val directory = database.parentFile!!
        assertTrue(directory.setWritable(false)) // Then no file in it can be renamed.
        try {
            action()
        } finally {
            assertTrue(directory.setWritable(true))
        }
    }

    private fun test(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30_000) { body() } }
}
