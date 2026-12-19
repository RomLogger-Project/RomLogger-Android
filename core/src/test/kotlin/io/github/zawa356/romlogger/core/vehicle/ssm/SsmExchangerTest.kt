package io.github.zawa356.romlogger.core.vehicle.ssm

import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

class SsmExchangerTest {
    private val clock = ManualClock()
    private val fake = FakeVehicleTransport(clock).apply { putMemory(0x10, 0x2A, 0x7F) }
    private val ex = SsmExchanger(fake, clock)
    private val read2 = SsmRequests.readAddresses(listOf(0x10, 0x11))

    private fun okRead(): ByteArray {
        val f = assertIs<SsmOutcome.Ok<SsmFrame>>(ex.exchange(read2, 3)).value
        return assertIs<SsmOutcome.Ok<ByteArray>>(SsmResponses.parseRead(f, 2)).value
    }

    @Test
    fun initResponseParsedAndRomIdRedactedInToString() {
        val f = assertIs<SsmOutcome.Ok<SsmFrame>>(ex.exchange(SsmRequests.init())).value
        val init = assertIs<SsmOutcome.Ok<SsmInitResponse>>(SsmResponses.parseInit(f)).value
        assertContentEquals(bytes(0x01, 0x02, 0x03), init.ssmId)
        assertEquals("7A00000001", init.romIdHex())
        assertContentEquals(bytes(0x5A, 0x00, 0x81), init.capabilities)
        assertEquals(true, init.capabilityBit(0, 1))
        assertEquals(false, init.capabilityBit(0, 0))
        assertEquals(true, init.capabilityBit(2, 7))
        assertEquals(null, init.capabilityBit(3, 0))
        assertFalse(init.toString().contains("7A"))
    }

    @Test
    fun readWithoutEcho() = assertContentEquals(bytes(0x2A, 0x7F), okRead())

    @Test
    fun readWithKklEchoRemoved() {
        fake.echo = true
        assertContentEquals(bytes(0x2A, 0x7F), okRead())
        assertEquals(1, ex.echoFramesSkipped)
    }

    @Test
    fun byteByByteDeliveryWithEchoAndGarbage() {
        fake.echo = true
        fake.readChunk = 1
        fake.garbageBeforeNextResponse = bytes(0x00, 0x80, 0x33, 0xFF)
        assertContentEquals(bytes(0x2A, 0x7F), okRead())
    }

    @Test
    fun timeoutWhenEcuSilent() {
        fake.silentResponses = 1
        val f = assertIs<SsmOutcome.Failed>(ex.exchange(read2, 3))
        assertEquals(SsmErrorKind.TIMEOUT, f.error.kind)
        assertTrue(fake.idleReads > 0)
        // recovers on the next exchange
        assertContentEquals(bytes(0x2A, 0x7F), okRead())
    }

    @Test
    fun timeoutTerminatesEvenIfClockNeverAdvances() {
        val frozen = ManualClock()
        val t = FakeVehicleTransport(null)
        t.silentResponses = 1
        val f = assertIs<SsmOutcome.Failed>(SsmExchanger(t, frozen).exchange(read2, 3))
        assertEquals(SsmErrorKind.TIMEOUT, f.error.kind)
    }

    @Test
    fun checksumErrorReported() {
        fake.corruptChecksumResponses = 1
        val f = assertIs<SsmOutcome.Failed>(ex.exchange(read2, 3))
        assertEquals(SsmErrorKind.CHECKSUM_MISMATCH, f.error.kind)
    }

    @Test
    fun truncatedFrameIsTimeoutAndStaleBytesDrained() {
        fake.truncateNextResponseAt = 5
        assertEquals(SsmErrorKind.TIMEOUT, assertIs<SsmOutcome.Failed>(ex.exchange(read2, 3)).error.kind)
        assertContentEquals(bytes(0x2A, 0x7F), okRead())
    }

    @Test
    fun lateResponseFromPreviousRequestIsDrained() {
        fake.silentResponses = 1
        assertIs<SsmOutcome.Failed>(ex.exchange(read2, 3))
        // A late, stale answer arrives before the next request is sent.
        fake.enqueueRaw(SsmFrame.response(bytes(0xE8, 0x01, 0x01)).toBytes())
        fake.putMemory(0x10, 0x05, 0x06)
        assertContentEquals(bytes(0x05, 0x06), okRead())
    }

    @Test
    fun wrongResponseCodeAndLengthMismatch() {
        fake.wrongResponseCode = 0x7F
        val f = assertIs<SsmOutcome.Ok<SsmFrame>>(ex.exchange(read2, 3)).value
        assertEquals(SsmErrorKind.UNEXPECTED_RESPONSE, assertIs<SsmOutcome.Failed>(SsmResponses.parseRead(f, 2)).error.kind)
        fake.wrongResponseCode = null
        fake.extraReadBytes = 1
        val g = assertIs<SsmOutcome.Ok<SsmFrame>>(ex.exchange(read2, 3)).value
        assertEquals(SsmErrorKind.LENGTH_MISMATCH, assertIs<SsmOutcome.Failed>(SsmResponses.parseRead(g, 2)).error.kind)
    }

    @Test
    fun initResponseValidation() {
        val short = SsmFrame.response(bytes(0xFF, 0x01, 0x02, 0x03, 0x04))
        assertEquals(SsmErrorKind.LENGTH_MISMATCH, assertIs<SsmOutcome.Failed>(SsmResponses.parseInit(short)).error.kind)
        val wrong = SsmFrame.response(bytes(0xE8, 0x00))
        assertEquals(SsmErrorKind.UNEXPECTED_RESPONSE, assertIs<SsmOutcome.Failed>(SsmResponses.parseInit(wrong)).error.kind)
        val echoOnly = assertIs<SsmOutcome.Ok<SsmFrame>>(SsmFrame.parse(SsmRequests.init().toBytes())).value
        assertEquals(SsmErrorKind.BAD_DIRECTION, assertIs<SsmOutcome.Failed>(SsmResponses.parseInit(echoOnly)).error.kind)
    }

    @Test
    fun transportFailures() {
        fake.failWrites = true
        assertEquals(SsmErrorKind.TRANSPORT, assertIs<SsmOutcome.Failed>(ex.exchange(read2, 3)).error.kind)
        fake.failWrites = false
        fake.silentResponses = 1
        fake.close()
        val t = FakeVehicleTransport(clock)
        t.silentResponses = 1
        val ex2 = SsmExchanger(t, clock)
        t.close()
        // write on a closed fake throws -> TRANSPORT
        assertEquals(SsmErrorKind.TRANSPORT, assertIs<SsmOutcome.Failed>(ex2.exchange(read2, 3)).error.kind)
    }

    @Test
    fun onlyAllowlistedBytesEverReachTheTransport() {
        fake.echo = true
        okRead()
        ex.exchange(SsmRequests.init())
        assertTrue(fake.rejected.isEmpty())
        assertEquals(setOf(0xA8, 0xBF), fake.requests.map { it[4].toInt() and 0xFF }.toSet())
    }
}
