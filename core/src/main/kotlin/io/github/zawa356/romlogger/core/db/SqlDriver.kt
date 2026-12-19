package io.github.zawa356.romlogger.core.db

/**
 * Minimal SQLite access used by core. Implemented by `AndroidSqlDriver` in :app
 * (android.database.sqlite) and by a JDBC driver in tests (xerial sqlite-jdbc).
 * Implementations are NOT required to be thread-safe; callers serialize access.
 *
 * Bind arguments: Long, Int, Double, String, ByteArray or null.
 */
interface SqlDriver : AutoCloseable {
    fun execute(sql: String, args: List<Any?> = emptyList())
    /** Executes and returns the number of changed rows. */
    fun update(sql: String, args: List<Any?> = emptyList()): Int
    fun <T> query(sql: String, args: List<Any?> = emptyList(), mapper: (SqlRow) -> T): List<T>
    fun <T> transaction(block: () -> T): T
}

interface SqlRow {
    fun long(col: String): Long
    fun longOrNull(col: String): Long?
    fun double(col: String): Double
    fun string(col: String): String
    fun stringOrNull(col: String): String?
}
