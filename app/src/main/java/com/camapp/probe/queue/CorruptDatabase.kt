package com.camapp.probe.queue

import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.io.File
import java.io.IOException

/**
 * Opens a database as Room does by itself, but only takes note if it turns out to be corrupt. Android would
 * delete the file then, and begin an empty one without telling anyone. As nobody closes it here either, the
 * change that ran into the corruption can still end its transaction, and fails with an SQLiteException.
 */
internal class CorruptionWatch : SupportSQLiteOpenHelper.Factory {
    /** Whether SQLite has found the file to be corrupt. From then on, nothing in it can be relied on. */
    @Volatile var corrupt = false
        private set

    /** Also takes note of a [failure] itself, as Android doesn't report what goes wrong when a transaction begins. */
    fun isCorrupt(failure: Throwable): Boolean {
        if (failure is SQLiteDatabaseCorruptException) corrupt = true
        return corrupt
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                .name(configuration.name)
                .callback(Watched(configuration.callback))
                .noBackupDirectory(configuration.useNoBackupDirectory)
                .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
                .build(),
        )

    private inner class Watched(
        private val room: SupportSQLiteOpenHelper.Callback,
    ) : SupportSQLiteOpenHelper.Callback(room.version) {
        override fun onConfigure(db: SupportSQLiteDatabase) = room.onConfigure(db)
        override fun onCreate(db: SupportSQLiteDatabase) = recognizing(db) { room.onCreate(db) }

        /** A version that there has been is no damage. If Room can't upgrade it, a migration is missing. */
        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
            if (oldVersion in 1 until newVersion) room.onUpgrade(db, oldVersion, newVersion)
            else recognizing(db) { room.onUpgrade(db, oldVersion, newVersion) }

        override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
            recognizing(db) { room.onDowngrade(db, oldVersion, newVersion) }

        /**
         * Never throws an SQLiteException. After one from here, [FrameworkSQLiteOpenHelperFactory] deletes the
         * file and begins an empty one, even if it is told not to lose any data.
         */
        override fun onOpen(db: SupportSQLiteDatabase) = try {
            recognizing(db) { room.onOpen(db) }
        } catch (e: SQLiteException) {
            // What Room asks here is always the same. So a plain one, which stands for a mistake in the question,
            // means that its tables aren't what they were.
            if (e.javaClass == SQLiteException::class.java) corrupt = true
            isCorrupt(e)
            throw IOException("Can't open the database.", e)
        }

        /**
         * Room throws an IllegalStateException if the version, the tables or their identity aren't its own any
         * more, as after damage that SQLite itself doesn't notice.
         */
        private inline fun recognizing(db: SupportSQLiteDatabase, call: () -> Unit) = try {
            call()
        } catch (e: IllegalStateException) {
            if (db.isOpen) corrupt = true // Or else it was only closed in the meantime.
            throw e
        }

        /** Can come from any thread that uses the database, and also while it is being opened. */
        override fun onCorruption(db: SupportSQLiteDatabase) {
            corrupt = true
        }
    }
}

/** The files of a database. It comes last: a new one would take a journal that is left behind for its own. */
private val PARTS = listOf("-journal", "-wal", "-shm", "")

/**
 * Renames a corrupt [database] to end in .corrupt, or .corrupt.1 and so on if there are earlier ones, so that
 * another can take its place. None of those is ever overwritten. If this throws, it can be repeated.
 */
internal fun setAside(database: File) {
    val parts = PARTS.filter { File(database.path + it).exists() }
    // Goes by what is left to move, so that a repeated call puts the rest next to what was already moved.
    val aside = generateSequence(0) { it + 1 }
        .map { "${database.path}.corrupt" + if (it == 0) "" else ".$it" }
        .first { name -> (parts + "").none { File(name + it).exists() } }
    for (suffix in parts) {
        val part = File(database.path + suffix)
        if (!part.renameTo(File(aside + suffix))) throw IOException("Can't set ${part.name} aside.")
    }
    database.absoluteFile.parentFile?.syncDirectory()
}
