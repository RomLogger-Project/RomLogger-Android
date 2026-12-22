package io.github.zawa356.romlogger.core.e2e

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Test-only SQL against the DISPOSABLE Server DB (`ROMLOGGER_LIVE_SQL_CMD`, written by
 * live-server-up.sh) for synthetic rows the Server has no CLI for — e.g. a queued
 * suspend_ai_changes, exactly as the Server's own M3 tests insert it. Never a real DB.
 */
class LiveSql(private val cmd: String) {
    fun query(sql: String): String {
        val err = File.createTempFile("live-sql", ".err")
        try {
            val p = ProcessBuilder("bash", "-c", "$cmd \"\$0\"", sql).redirectError(err).start()
            val out = p.inputStream.bufferedReader().readText()
            check(p.waitFor(60, TimeUnit.SECONDS)) { "sql timed out" }
            check(p.exitValue() == 0) { "sql failed: ${err.readText().take(500)}" }
            return out
        } finally { err.delete() }
    }
}
