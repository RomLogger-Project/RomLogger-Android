package io.github.zawa356.romlogger

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.github.zawa356.romlogger.data.AndroidSqlDriver

/**
 * Composition point (owned by the integrator). Feature tasks expose constructors;
 * wiring happens here so tasks do not edit each other's files.
 */
class AppGraph(context: Context) {
    val appContext: Context = context.applicationContext

    val sqlDriver: AndroidSqlDriver by lazy {
        val file = appContext.getDatabasePath("romlogger.db")
        file.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.enableWriteAheadLogging()
        AndroidSqlDriver(db)
    }
}
