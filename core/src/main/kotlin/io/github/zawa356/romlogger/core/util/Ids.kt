package io.github.zawa356.romlogger.core.util

import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID

fun interface Clock { fun nowMs(): Long }

object SystemClock : Clock { override fun nowMs(): Long = System.currentTimeMillis() }

fun interface IdGenerator { fun newId(): String }

object UuidGenerator : IdGenerator { override fun newId(): String = UUID.randomUUID().toString() }

private val RFC3339_MS: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT

/** RFC 3339 UTC with millisecond precision, e.g. 2026-10-12T10:00:01.234Z. */
fun rfc3339(epochMs: Long): String {
    val s = RFC3339_MS.format(Instant.ofEpochMilli(epochMs))
    // ISO_INSTANT drops ".000"; wire v1 asks for millisecond precision.
    return if (s.length == 20) s.dropLast(1) + ".000Z" else s
}

private val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
fun isUuid(s: String?): Boolean = s != null && UUID_RE.matches(s)
