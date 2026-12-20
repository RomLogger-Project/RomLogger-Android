package io.github.zawa356.romlogger

import android.database.sqlite.SQLiteDatabase
import io.github.zawa356.romlogger.data.AndroidSqlDriver
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AndroidSqlDriverTest {
    @Test fun typedBindAndTransaction() {
        val d = AndroidSqlDriver(SQLiteDatabase.create(null))
        d.execute("CREATE TABLE t(a INTEGER, b TEXT, c REAL)")
        d.transaction { d.execute("INSERT INTO t VALUES(?,?,?)", listOf(5L, "x", 1.5)) }
        assertEquals(1, d.update("UPDATE t SET b=? WHERE a=?", listOf("y", 5L)))
        assertEquals(listOf("y"), d.query("SELECT b FROM t WHERE a > ?", listOf(4L)) { it.string("b") })
        assertEquals(1.5, d.query("SELECT c FROM t") { it.double("c") }.single(), 0.0)
    }
}
