package me.rerere.myagent.data.db

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Behavioural proof for the restore path that the JVM suite cannot reach (it needs a real
 * `android.database.sqlite.SQLiteDatabase`).
 *
 * The reported failure was silent: a backup whose `ssh_hosts` predates v32 reconciles and opens
 * fine — Room only compares the identity hash — and then the first `ssh_hosts` read throws
 * `no such column: webTerminalUrl`. This builds that exact shape (v31 table, file stamped at the
 * current version so the "stamp straight to EXPECTED_VERSION" branch runs) and asserts the column
 * exists afterwards.
 */
@RunWith(AndroidJUnit4::class)
class ImportedDatabaseReconcilerTest {

    @Test
    fun `restored pre-v32 backup gains webTerminalUrl on ssh_hosts`() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "reconcile-test-${System.currentTimeMillis()}.db")
        file.delete()

        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            // ConversationEntity carries every column MODERN_COLUMN_SENTINELS and
            // BACKFILL_INDEX_DDL touch, so the reconciler takes the "already current" path.
            db.execSQL(
                "CREATE TABLE `ConversationEntity` (" +
                    "`id` TEXT NOT NULL, `assistant_id` TEXT NOT NULL DEFAULT '', " +
                    "`is_pinned` INTEGER NOT NULL DEFAULT 0, `update_at` INTEGER NOT NULL DEFAULT 0, " +
                    "`custom_system_prompt` TEXT, `workspace_cwd` TEXT, `folder_id` TEXT, " +
                    "PRIMARY KEY(`id`))"
            )
            db.execSQL(
                "CREATE TABLE `MemoryEntity` (" +
                    "`id` TEXT NOT NULL, `assistant_id` TEXT NOT NULL, PRIMARY KEY(`id`))"
            )
            // v31 shape: no webTerminalUrl.
            db.execSQL(
                "CREATE TABLE `ssh_hosts` (" +
                    "`name` TEXT NOT NULL, `host` TEXT NOT NULL, `port` INTEGER NOT NULL, " +
                    "`user` TEXT NOT NULL, `password` TEXT, `privateKey` TEXT, `passphrase` TEXT, " +
                    "`createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`name`))"
            )
            db.execSQL("PRAGMA user_version = ${ImportedDatabaseReconciler.EXPECTED_VERSION}")
        }

        ImportedDatabaseReconciler.reconcileDatabaseFile(file)

        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            val columns = mutableListOf<String>()
            db.rawQuery("PRAGMA table_info(`ssh_hosts`)", null).use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) columns += cursor.getString(nameIndex)
            }
            assertTrue(
                "ssh_hosts should carry webTerminalUrl after reconcile, got $columns",
                columns.contains("webTerminalUrl"),
            )
        }

        file.delete()
    }
}
