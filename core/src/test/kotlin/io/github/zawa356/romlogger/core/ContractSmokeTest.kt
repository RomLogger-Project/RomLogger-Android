package io.github.zawa356.romlogger.core

import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.sync.WireBatchResponse
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.rfc3339
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ContractSmokeTest {
    @Test fun rfc3339HasMilliseconds() {
        assertEquals("1970-01-01T00:00:00.000Z", rfc3339(0))
        assertEquals("2026-10-12T10:00:01.234Z", rfc3339(1791799201234))
    }

    @Test fun paramValueRejectsNonFinite() {
        assertFailsWith<IllegalArgumentException> { ParamValue("P8", Double.NaN) }
        assertFailsWith<IllegalArgumentException> { ParamValue("P8", Double.POSITIVE_INFINITY) }
    }

    @Test fun wireResponseParses() {
        val r = Json.decodeFromString<WireBatchResponse>(
            """{"status":"committed","batch_id":"b","record_count":1,"inserted_count":1,"duplicate_count":0}""")
        assertEquals(1, r.recordCount)
    }

    @Test fun jdbcDriverRoundTrip() {
        JdbcSqlDriver().use { db ->
            db.execute("CREATE TABLE t(a INTEGER, b TEXT)")
            db.transaction { db.execute("INSERT INTO t VALUES(?,?)", listOf(1L, "x")) }
            assertEquals(listOf("x"), db.query("SELECT b FROM t WHERE a=?", listOf(1L)) { it.string("b") })
        }
    }
}
