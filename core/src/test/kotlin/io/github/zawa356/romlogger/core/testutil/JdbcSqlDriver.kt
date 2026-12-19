package io.github.zawa356.romlogger.core.testutil

import io.github.zawa356.romlogger.core.db.SqlDriver
import io.github.zawa356.romlogger.core.db.SqlRow
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet

/** Test-only SqlDriver over xerial sqlite-jdbc. `path` may be a temp file to test restarts. */
class JdbcSqlDriver(path: String = ":memory:") : SqlDriver {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:$path")
    private var depth = 0

    private fun prepare(sql: String, args: List<Any?>): PreparedStatement {
        val st = conn.prepareStatement(sql)
        args.forEachIndexed { i, a ->
            when (a) {
                null -> st.setObject(i + 1, null)
                is Long -> st.setLong(i + 1, a)
                is Int -> st.setLong(i + 1, a.toLong())
                is Double -> st.setDouble(i + 1, a)
                is String -> st.setString(i + 1, a)
                is ByteArray -> st.setBytes(i + 1, a)
                is Boolean -> st.setLong(i + 1, if (a) 1 else 0)
                else -> error("unsupported bind type ${a::class}")
            }
        }
        return st
    }

    override fun execute(sql: String, args: List<Any?>) { prepare(sql, args).use { it.execute() } }
    override fun update(sql: String, args: List<Any?>): Int = prepare(sql, args).use { it.executeUpdate() }

    override fun <T> query(sql: String, args: List<Any?>, mapper: (SqlRow) -> T): List<T> =
        prepare(sql, args).use { st ->
            st.executeQuery().use { rs ->
                val row = RsRow(rs)
                val out = ArrayList<T>()
                while (rs.next()) out += mapper(row)
                out
            }
        }

    override fun <T> transaction(block: () -> T): T {
        if (depth > 0) { depth++; try { return block() } finally { depth-- } }
        conn.autoCommit = false
        depth = 1
        try {
            val r = block()
            conn.commit()
            return r
        } catch (t: Throwable) {
            conn.rollback()
            throw t
        } finally {
            depth = 0
            conn.autoCommit = true
        }
    }

    override fun close() = conn.close()

    private class RsRow(val rs: ResultSet) : SqlRow {
        override fun long(col: String) = rs.getLong(col)
        override fun longOrNull(col: String): Long? { val v = rs.getLong(col); return if (rs.wasNull()) null else v }
        override fun double(col: String) = rs.getDouble(col)
        override fun string(col: String): String = rs.getString(col)
        override fun stringOrNull(col: String): String? = rs.getString(col)
    }
}
