package io.github.zawa356.romlogger.data

import android.database.Cursor
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteProgram
import io.github.zawa356.romlogger.core.db.SqlDriver
import io.github.zawa356.romlogger.core.db.SqlRow

/** [SqlDriver] over the platform SQLite. Callers serialize access (single writer). */
class AndroidSqlDriver(private val db: SQLiteDatabase) : SqlDriver {

    private fun bindAll(p: SQLiteProgram, args: List<Any?>) {
        args.forEachIndexed { i, a ->
            val idx = i + 1
            when (a) {
                null -> p.bindNull(idx)
                is Long -> p.bindLong(idx, a)
                is Int -> p.bindLong(idx, a.toLong())
                is Boolean -> p.bindLong(idx, if (a) 1L else 0L)
                is Double -> p.bindDouble(idx, a)
                is String -> p.bindString(idx, a)
                is ByteArray -> p.bindBlob(idx, a)
                else -> error("unsupported bind type ${a::class}")
            }
        }
    }

    override fun execute(sql: String, args: List<Any?>) {
        if (args.isEmpty()) {
            db.execSQL(sql)
        } else {
            db.compileStatement(sql).use { st -> bindAll(st, args); st.execute() }
        }
    }

    override fun update(sql: String, args: List<Any?>): Int =
        db.compileStatement(sql).use { st -> bindAll(st, args); st.executeUpdateDelete() }

    override fun <T> query(sql: String, args: List<Any?>, mapper: (SqlRow) -> T): List<T> {
        // rawQuery() binds only strings; bind typed values through a cursor factory.
        val cursor = db.rawQueryWithFactory({ _, driver, editTable, query ->
            bindAll(query, args)
            SQLiteCursor(driver, editTable, query)
        }, sql, null, null)
        cursor.use { c ->
            val row = CursorRow(c)
            val out = ArrayList<T>(c.count)
            while (c.moveToNext()) out += mapper(row)
            return out
        }
    }

    override fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try {
            val r = block()
            db.setTransactionSuccessful()
            return r
        } finally {
            db.endTransaction()
        }
    }

    override fun close() = db.close()

    private class CursorRow(val c: Cursor) : SqlRow {
        private fun idx(col: String) = c.getColumnIndexOrThrow(col)
        override fun long(col: String) = c.getLong(idx(col))
        override fun longOrNull(col: String): Long? = idx(col).let { if (c.isNull(it)) null else c.getLong(it) }
        override fun double(col: String) = c.getDouble(idx(col))
        override fun string(col: String): String = c.getString(idx(col))
        override fun stringOrNull(col: String): String? = idx(col).let { if (c.isNull(it)) null else c.getString(it) }
    }
}
