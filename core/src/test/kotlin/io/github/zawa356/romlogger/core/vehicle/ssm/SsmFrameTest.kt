package io.github.zawa356.romlogger.core.vehicle.ssm

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

class SsmFrameTest {
    @Test
    fun checksumIsLowByteOfSum() {
        // 0x80+0x10+0xF0+0x01+0xBF = 0x240
        assertEquals(0x40, SsmProtocol.checksum(bytes(0x80, 0x10, 0xF0, 0x01, 0xBF)))
    }

    @Test
    fun encodesAndParsesRoundTrip() {
        val req = SsmFrame.request(bytes(0xBF))
        assertContentEquals(bytes(0x80, 0x10, 0xF0, 0x01, 0xBF, 0x40), req.toBytes())
        val resp = SsmFrame.response(bytes(0xE8, 0x12, 0x34))
        val wire = resp.toBytes()
        assertContentEquals(bytes(0x80, 0xF0, 0x10, 0x03, 0xE8, 0x12, 0x34), wire.copyOf(7))
        val parsed = assertIs<SsmOutcome.Ok<SsmFrame>>(SsmFrame.parse(wire)).value
        assertEquals(SsmDirection.ECU_TO_TESTER, parsed.direction)
        assertEquals(0xE8, parsed.command)
        assertEquals(resp, parsed)
    }

    @Test
    fun rejectsBadChecksum() {
        val wire = SsmFrame.response(bytes(0xE8, 0x01)).toBytes()
        wire[wire.size - 1] = (wire[wire.size - 1] + 1).toByte()
        val f = assertIs<SsmOutcome.Failed>(SsmFrame.parse(wire))
        assertEquals(SsmErrorKind.CHECKSUM_MISMATCH, f.error.kind)
    }

    @Test
    fun rejectsUnknownDirectionAndHeader() {
        val wrongPair = bytes(0x80, 0x10, 0x10, 0x01, 0xE8, 0x00).also { it[5] = SsmProtocol.checksum(it, 0, 5).toByte() }
        assertEquals(SsmErrorKind.BAD_DIRECTION, assertIs<SsmOutcome.Failed>(SsmFrame.parse(wrongPair)).error.kind)
        val noHeader = bytes(0x81, 0xF0, 0x10, 0x01, 0xE8, 0x00)
        assertEquals(SsmErrorKind.GARBAGE, assertIs<SsmOutcome.Failed>(SsmFrame.parse(noHeader)).error.kind)
    }

    @Test
    fun rejectsLengthMismatch() {
        val wire = SsmFrame.response(bytes(0xE8, 0x01, 0x02)).toBytes()
        assertEquals(SsmErrorKind.LENGTH_MISMATCH, assertIs<SsmOutcome.Failed>(SsmFrame.parse(wire, 0, wire.size - 1)).error.kind)
        assertEquals(SsmErrorKind.LENGTH_MISMATCH, assertIs<SsmOutcome.Failed>(SsmFrame.parse(wire + bytes(0x00))).error.kind)
        val zero = bytes(0x80, 0xF0, 0x10, 0x00, 0x80)
        assertEquals(SsmErrorKind.LENGTH_MISMATCH, assertIs<SsmOutcome.Failed>(SsmFrame.parse(zero)).error.kind)
    }

    @Test
    fun requestFrameRefusesNonAllowlistedCommands() {
        for (cmd in listOf(0xB0, 0xB8, 0xA0, 0x00, 0xFF, 0xE8)) {
            assertFailsWith<IllegalArgumentException> { SsmFrame.request(bytes(cmd, 0x00)) }
        }
    }

    @Test
    fun toStringDoesNotLeakPayload() {
        val s = SsmFrame.response(bytes(0xFF, 0xAB, 0xCD)).toString()
        assertEquals(false, s.contains("AB") || s.contains("CD"))
    }

    @Test
    fun decoderHandlesPartialFeedAndGarbage() {
        val d = SsmFrameDecoder()
        val frame = SsmFrame.response(bytes(0xE8, 0x42)).toBytes()
        d.feed(bytes(0x00, 0x13, 0x80, 0x55)) // garbage including a stray header
        assertNull(d.next())
        for (b in frame) {
            d.feed(byteArrayOf(b))
        }
        val got = d.next()
        assertEquals(0xE8, got?.command)
        assertEquals(4, d.discardedBytes)
        assertNull(d.next())
    }

    @Test
    fun decoderResyncsAfterCorruptedFrame() {
        val bad = SsmFrame.response(bytes(0xE8, 0x01)).toBytes().also { it[it.size - 1] = 0 }
        val good = SsmFrame.response(bytes(0xE8, 0x02)).toBytes()
        val d = SsmFrameDecoder()
        d.feed(bad + good)
        assertContentEquals(bytes(0xE8, 0x02), d.next()?.data())
        assertEquals(1, d.checksumErrors)
    }

    @Test
    fun decoderSkipsHeaderWithBogusLengthWhenLaterFrameIsComplete() {
        // 0x80 F0 10 with length 0xFE would wait ~260 bytes; a later valid frame wins.
        val good = SsmFrame.response(bytes(0xE8, 0x07)).toBytes()
        val d = SsmFrameDecoder()
        d.feed(bytes(0x80, 0xF0, 0x10, 0xFE) + good)
        assertContentEquals(bytes(0xE8, 0x07), d.next()?.data())
    }

    @Test
    fun decoderBufferIsBounded() {
        val d = SsmFrameDecoder(maxBuffer = 64)
        d.feed(ByteArray(1000) { 0x80.toByte() })
        assertEquals(true, d.bufferedBytes <= 64)
    }
}
