package me.rerere.myagent.data.db

import android.content.Context
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import io.requery.android.database.sqlite.SQLiteCustomExtension
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import java.io.File

private const val TAG = "SQLiteConfiguration"

/** Use the same SQLite extensions for the live database and backup validation. */
internal object SQLiteConfiguration {
    const val DATABASE_NAME = "my_agent"

    /**
     * Builds before the rebrand stored chat history in `rikka_hub`. Rename that file once so
     * the rebrand does not strand existing conversations. Idempotent: it does nothing when the
     * new database already exists or when there is no legacy file to move.
     */
    private fun migrateLegacyDatabase(context: Context) {
        val dbFile = context.getDatabasePath(DATABASE_NAME)
        val dir = dbFile.parentFile ?: return
        if (dbFile.exists()) return
        val legacy = File(dir, LEGACY_DATABASE_NAME)
        if (!legacy.exists()) return
        if (!legacy.renameTo(dbFile)) return
        for (suffix in listOf("-wal", "-shm")) {
            val from = File(dir, LEGACY_DATABASE_NAME + suffix)
            if (from.exists()) {
                from.renameTo(File(dir, DATABASE_NAME + suffix))
            }
        }
    }

    fun configure(context: Context, configuration: SQLiteDatabaseConfiguration): SQLiteDatabaseConfiguration {
        configuration.customExtensions.add(
            SQLiteCustomExtension(context.applicationInfo.nativeLibraryDir + "/libsimple", null)
        )
        return configuration
    }

    fun openHelperFactory(context: Context): SupportSQLiteOpenHelper.Factory {
        migrateLegacyDatabase(context)
        return KeepFilesOnCorruptionFactory(
            RequerySQLiteOpenHelperFactory(
                listOf(RequerySQLiteOpenHelperFactory.ConfigurationOptions { configure(context, it) })
            )
        )
    }
}

/**
 * 默认的 [SupportSQLiteOpenHelper.Callback.onCorruption] 遇到任何 SQLITE_CORRUPT（包括只是 FTS 索引对不上）
 * 都会把库文件连同 -wal、-shm 一起删掉，下次打开就是一个空库，用户的全部对话随之消失（rikkahub #2479）。
 * 这里改成只记日志、保留文件：异常照常抛给调用方，打不开库时进程崩溃后会进入安全模式，用户还能导出数据。
 * 移植自 rikkahub upstream a09e4dc54；本仓额外保留 migrateLegacyDatabase(context) 的一次性改名。
 */
private class KeepFilesOnCorruptionFactory(
    private val delegate: SupportSQLiteOpenHelper.Factory,
) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        delegate.create(
            SupportSQLiteOpenHelper.Configuration(
                context = configuration.context,
                name = configuration.name,
                callback = KeepFilesOnCorruptionCallback(configuration.callback),
                useNoBackupDirectory = configuration.useNoBackupDirectory,
                allowDataLossOnRecovery = configuration.allowDataLossOnRecovery,
            )
        )
}

private class KeepFilesOnCorruptionCallback(
    private val delegate: SupportSQLiteOpenHelper.Callback,
) : SupportSQLiteOpenHelper.Callback(delegate.version) {
    override fun onConfigure(db: SupportSQLiteDatabase) = delegate.onConfigure(db)

    override fun onCreate(db: SupportSQLiteDatabase) = delegate.onCreate(db)

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onUpgrade(db, oldVersion, newVersion)

    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onDowngrade(db, oldVersion, newVersion)

    override fun onOpen(db: SupportSQLiteDatabase) = delegate.onOpen(db)

    override fun onCorruption(db: SupportSQLiteDatabase) {
        Log.e(TAG, "onCorruption: database reported corrupt, keeping files: ${db.path}")
    }
}

private const val LEGACY_DATABASE_NAME = "rikka_hub"
