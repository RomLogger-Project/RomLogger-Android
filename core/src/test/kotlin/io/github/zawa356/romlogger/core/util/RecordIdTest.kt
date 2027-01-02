package io.github.zawa356.romlogger.core.util

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class RecordIdTest {
    @Test fun recordIdsFollowTheTimeAndAreUnique() {
        val at = 1_798_900_000_123L
        val ids = (0L..999L).map { UuidGenerator.newRecordId(at + it) }
        assertEquals(ids.sorted(), ids)
        val same = List(10_000) { UuidGenerator.newRecordId(at) }
        assertEquals(10_000, same.toSet().size)
        for (id in same.take(100).map(UUID::fromString)) {
            assertEquals(7, id.version())
            assertEquals(2, id.variant())
            assertEquals(at, id.mostSignificantBits ushr 16)
        }
    }
}
