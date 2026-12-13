package ai.antigem.data.db

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Opens an app database, and survives the disk errors that come from the phone's storage rather than from the schema.
 *
 * Issue #299 is the reason: on a Xiaomi with Android 16, `getReadableDatabase()` threw
 * `SQLiteDiskIOException: disk I/O error (code 2570 SQLITE_IOERR_DELETE)` inside `PRAGMA user_version`, at the first
 * Teams read after launch (uptime 0 s), and the app crashed. 2570 is SQLite's own error code for "unlink() failed":
 * while opening, SQLite deletes a hot `-journal`, or the `-wal`/`-shm` of a WAL database, and the OS refused the
 * delete. Free storage has nothing to do with it — a delete fails on permissions or ownership, not on space. The usual
 * ways a phone ends up there: a sidecar file written by root (the Ubuntu chroot mounts the app's home and its root can
 * write files the app may read but not delete), a home folder restored from a backup with different modes, or a
 * storage layer that says no. None of that is provable from a crash report, so the app does the one thing it can do
 * from its side:
 *
 *  1. open as usual;
 *  2. if that throws, drop a **hot journal** (an uncommitted transaction: deleting it is what a rollback would do) and
 *     retry once;
 *  3. still failing: **keep** the database and its sidecars under `*.broken-<timestamp>` (never delete user data — the
 *     Teams database holds the user's chats) and open a fresh one, so the app starts;
 *  4. log one line with everything that would name the cause next time: the path, the app uid, whether the file and
 *     its folder are writable, and each sidecar's size and writability.
 *
 * A read-only database cannot be "repaired" from inside the process: if the folder is not writable, step 3 fails too
 * and the original exception is thrown again (the app crashes as before, but the log line now says why).
 */
object SafeSqlite {

    private const val TAG = "SafeSqlite"

    /** The database itself, then the files SQLite creates next to it. */
    private val SIDECARS = listOf("-journal", "-wal", "-shm")

    /**
     * The name of the last database kept aside (what the user can look for), or null while nothing was recovered.
     * Read once by the screen that owns the database, so the user is told instead of quietly seeing an empty list.
     */
    @Volatile
    private var recovered: String? = null

    /** The last quarantine, read-and-clear: the Teams screen shows one line about it and does not repeat it. */
    fun takeRecoveryNotice(): String? = recovered.also { recovered = null }

    fun getReadable(helper: SQLiteOpenHelper): SQLiteDatabase = open(helper, writable = false)

    fun getWritable(helper: SQLiteOpenHelper): SQLiteDatabase = open(helper, writable = true)

    private fun open(helper: SQLiteOpenHelper, writable: Boolean): SQLiteDatabase {
        val file = File(helper.databaseName)
        try {
            return openNow(helper, writable)
        } catch (e: SQLiteException) {
            // SQLITE_IOERR_DELETE (2570), SQLITE_CANTOPEN (14), SQLITE_CORRUPT (11), SQLITE_READONLY (8) …
            // The one line that says what the storage did; it travels with the crash report if nothing works.
            Log.w(TAG, "open failed (${if (writable) "write" else "read"}, ${e.javaClass.simpleName}: ${e.message}) ${describe(file)}", e)
        }

        // A hot journal is an uncommitted transaction: removing it loses nothing that was ever committed.
        runCatching { File(file.path + "-journal").delete() }
        try {
            return openNow(helper, writable)
        } catch (e: SQLiteException) {
            Log.w(TAG, "open failed again after dropping the journal: ${e.message}")
        }

        helper.close()
        if (quarantine(file)) {
            try {
                val db = openNow(helper, writable)
                Log.w(TAG, "opened a fresh ${file.name}; the unreadable one is kept next to it as ${file.name}.broken-…")
                return db
            } catch (e: SQLiteException) {
                Log.w(TAG, "could not open a fresh ${file.name} either: ${e.message}")
            }
        }
        // Nothing worked: the folder cannot be written at all. Same crash as before, but now with a log line naming it.
        throw SQLiteDiskIOException("could not open ${file.path} (uid ${android.os.Process.myUid()}, ${describe(file)})")
    }

    private fun openNow(helper: SQLiteOpenHelper, writable: Boolean): SQLiteDatabase =
        if (writable) helper.writableDatabase else helper.readableDatabase

    /**
     * Moves the database and every sidecar to `*.broken-<timestamp>`, so nothing the user wrote is destroyed and the
     * files are still there for a diagnosis (a `sqlite3 db.broken-… "PRAGMA integrity_check"` answers a lot). Returns
     * whether all of them moved.
     */
    private fun quarantine(file: File): Boolean {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        var all = true
        for (f in listOf(file) + SIDECARS.map { File(file.path + it) }) {
            if (!f.exists()) continue
            val kept = File(f.path + ".broken-" + stamp)
            if (!f.renameTo(kept)) {
                all = false
                Log.w(TAG, "could not keep ${f.name} (rename failed); not deleting it")
            } else if (f == file) {
                recovered = kept.name
            }
        }
        return all
    }

    /**
     * Everything that separates "the file is broken" from "this uid may not touch this folder", on one log line.
     * `dirWritable=false` with `canWrite=true` on the file is the root-owned-sidecar case; both false is a folder the
     * app cannot write at all.
     */
    private fun describe(file: File): String {
        val dir = file.parentFile
        val sides = SIDECARS.mapNotNull { suffix ->
            val f = File(file.path + suffix)
            if (f.exists()) "${f.name}(len=${f.length()},write=${f.canWrite()})" else null
        }
        return "path=${file.path} exists=${file.exists()} length=${file.length()} read=${file.canRead()} " +
            "write=${file.canWrite()} dir=${dir?.path} dirWrite=${dir?.canWrite()} uid=${android.os.Process.myUid()} " +
            "sidecars=[${sides.joinToString(" ")}]"
    }
}
