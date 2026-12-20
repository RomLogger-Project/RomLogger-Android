package io.github.zawa356.romlogger.j2534.can

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Records everything an [IsoTpLink] emits; all timing via [FakeClock]. */
private class Harness(config: IsoTpConfig = IsoTpConfig(), val clock: FakeClock = FakeClock()) : IsoTpListener {
    val out = mutableListOf<ByteArray>()
    val txDone = mutableListOf<ByteArray>()
    val txErr = mutableListOf<IsoTpError>()
    val rxFirst = mutableListOf<Int>()
    val rxDone = mutableListOf<Pair<ByteArray, Boolean>>()
    val rxErr = mutableListOf<IsoTpError>()
    val link = IsoTpLink(config, clock, { out += it }, this)

    override fun onTxComplete(payload: ByteArray) { txDone += payload }
    override fun onTxError(error: IsoTpError, detail: String) { txErr += error }
    override fun onRxFirstFrame(totalLength: Int) { rxFirst += totalLength }
    override fun onRxComplete(payload: ByteArray, paddingError: Boolean) { rxDone += payload to paddingError }
    override fun onRxError(error: IsoTpError, detail: String) { rxErr += error }

    fun frame(vararg b: Int) = link.onFrame(bytesOf(*b))
    fun takeOut(): List<ByteArray> = out.toList().also { out.clear() }
}

private fun payload(n: Int) = ByteArray(n) { (it * 7 + 3).toByte() }

/** Builds the frames a correct sender would put on the wire for [p] (no padding). */
private fun segment(p: ByteArray): List<ByteArray> {
    if (p.size <= 7) return listOf(byteArrayOf(p.size.toByte()) + p)
    val frames = mutableListOf(byteArrayOf((0x10 or (p.size shr 8)).toByte(), p.size.toByte()) + p.copyOfRange(0, 6))
    var off = 6
    var sn = 1
    while (off < p.size) {
        val n = minOf(7, p.size - off)
        frames += byteArrayOf((0x20 or sn).toByte()) + p.copyOfRange(off, off + n)
        off += n
        sn = (sn + 1) and 0xF
    }
    return frames
}

class IsoTpLinkTest {

    // ----------------------------------------------------------------- STmin table
    @Test
    fun stMinDecoding() {
        assertEquals(0L, IsoTpPci.stMinMicros(0x00))
        assertEquals(127_000L, IsoTpPci.stMinMicros(0x7F))
        assertEquals(100L, IsoTpPci.stMinMicros(0xF1))
        assertEquals(900L, IsoTpPci.stMinMicros(0xF9))
        for (reserved in listOf(0x80, 0xA0, 0xF0, 0xFA, 0xFF)) assertEquals(127_000L, IsoTpPci.stMinMicros(reserved), "0x%X".format(reserved))
    }

    // ----------------------------------------------------------------- transmit
    @Test
    fun singleFrameUnpaddedAndPadded() {
        val h = Harness(IsoTpConfig(padByte = 0xCC))
        h.link.send(bytesOf(0x01, 0x0C), pad = false)
        h.link.send(bytesOf(0x01, 0x0D), pad = true)
        val o = h.takeOut()
        assertContentEquals(bytesOf(0x02, 0x01, 0x0C), o[0])
        assertContentEquals(bytesOf(0x02, 0x01, 0x0D, 0xCC, 0xCC, 0xCC, 0xCC, 0xCC), o[1])
        assertEquals(2, h.txDone.size)
        assertFalse(h.link.isTransmitting)
    }

    @Test
    fun sevenBytesIsStillASingleFrameEightIsMultiFrame() {
        val h = Harness()
        h.link.send(payload(7), false)
        assertEquals(0x07, h.takeOut().single()[0].toInt())
        h.link.send(payload(8), false)
        val ff = h.takeOut().single()
        assertEquals(0x10, ff[0].toInt())
        assertEquals(0x08, ff[1].toInt())
        assertTrue(h.link.isTransmitting)
    }

    @Test
    fun multiFrameBs0Stmin0SendsAllAfterOneFc() {
        val h = Harness()
        val p = payload(20)
        h.link.send(p, false)
        assertEquals(1, h.takeOut().size)
        h.frame(0x30, 0x00, 0x00)
        val cfs = h.takeOut()
        assertEquals(listOf(0x21, 0x22), cfs.map { it[0].toInt() })
        assertEquals(segment(p).drop(1).map { it.toList() }, cfs.map { it.toList() })
        assertContentEquals(p, h.txDone.single())
    }

    @Test
    fun blockSizeRequiresNewFlowControlPerBlock() {
        val h = Harness()
        h.link.send(payload(6 + 7 * 5), false) // FF + 5 CFs
        h.takeOut()
        h.frame(0x30, 0x02, 0x00)
        assertEquals(listOf(0x21, 0x22), h.takeOut().map { it[0].toInt() })
        h.link.tick()
        assertTrue(h.takeOut().isEmpty(), "must wait for the next FC")
        h.frame(0x30, 0x02, 0x00)
        assertEquals(listOf(0x23, 0x24), h.takeOut().map { it[0].toInt() })
        h.frame(0x30, 0x02, 0x00)
        assertEquals(listOf(0x25), h.takeOut().map { it[0].toInt() })
        assertEquals(1, h.txDone.size)
    }

    @Test
    fun stMinMillisecondsSpacesConsecutiveFrames() {
        val h = Harness()
        h.link.send(payload(6 + 7 * 3), false)
        h.takeOut()
        h.frame(0x30, 0x00, 0x0A) // 10 ms
        assertEquals(1, h.takeOut().size, "first CF immediately")
        assertEquals(h.clock.nowMicros() + 10_000, h.link.nextDeadlineMicros())
        h.clock.advanceMicros(9_999); h.link.tick()
        assertTrue(h.takeOut().isEmpty())
        h.clock.advanceMicros(1); h.link.tick()
        assertEquals(1, h.takeOut().size)
        h.clock.advanceMillis(10); h.link.tick()
        assertEquals(1, h.takeOut().size)
        assertEquals(1, h.txDone.size)
        assertNull(h.link.nextDeadlineMicros())
    }

    @Test
    fun stMinMicrosecondRange() {
        val h = Harness()
        h.link.send(payload(6 + 7 * 2), false)
        h.takeOut()
        h.frame(0x30, 0x00, 0xF5) // 500 us
        h.takeOut()
        h.clock.advanceMicros(499); h.link.tick()
        assertTrue(h.takeOut().isEmpty())
        h.clock.advanceMicros(1); h.link.tick()
        assertEquals(1, h.takeOut().size)
    }

    @Test
    fun reservedStMinFallsBackTo127ms() {
        val h = Harness()
        h.link.send(payload(6 + 7 * 2), false)
        h.takeOut()
        h.frame(0x30, 0x00, 0xFA)
        h.takeOut()
        h.clock.advanceMillis(126); h.link.tick()
        assertTrue(h.takeOut().isEmpty())
        h.clock.advanceMillis(1); h.link.tick()
        assertEquals(1, h.takeOut().size)
    }

    @Test
    fun txOverridesBsAndStminFromConfig() {
        val h = Harness(IsoTpConfig(txBlockSizeOverride = 1, txStMinOverrideRaw = 0))
        h.link.send(payload(6 + 7 * 3), false)
        h.takeOut()
        h.frame(0x30, 0x00, 0x7F) // peer: BS 0, STmin 127 ms -> overridden to BS 1, STmin 0
        assertEquals(1, h.takeOut().size)
        h.frame(0x30, 0x00, 0x7F)
        assertEquals(1, h.takeOut().size)
    }

    @Test
    fun sequenceNumberWrapsAfter15() {
        val h = Harness()
        val p = payload(6 + 7 * 20)
        h.link.send(p, false)
        h.takeOut()
        h.frame(0x30, 0x00, 0x00)
        val sns = h.takeOut().map { it[0].toInt() and 0x0F }
        assertEquals((1..20).map { it and 0xF }, sns)
        assertTrue(sns.contains(0))
    }

    @Test
    fun paddedConsecutiveFramesAndUnpaddedFf() {
        val h = Harness(IsoTpConfig(padByte = 0x55))
        h.link.send(payload(10), true)
        assertEquals(8, h.takeOut().single().size)
        h.frame(0x30, 0, 0)
        val last = h.takeOut().single()
        assertEquals(8, last.size)
        assertEquals(0x55, last[7].toInt())
    }

    @Test
    fun maxLength4095AndTooLong() {
        val h = Harness()
        h.link.send(payload(4095), false)
        val ff = h.takeOut().single()
        assertEquals(0x1F, ff[0].toInt() and 0xFF)
        assertEquals(0xFF, ff[1].toInt() and 0xFF)
        h.link.abortTx()
        assertFailsWith<IllegalArgumentException> { h.link.send(payload(4096), false) }
        assertFailsWith<IllegalArgumentException> { h.link.send(ByteArray(0), false) }
    }

    @Test
    fun busyWhileSending() {
        val h = Harness()
        h.link.send(payload(30), false)
        assertFailsWith<IsoTpBusyException> { h.link.send(payload(3), false) }
    }

    @Test
    fun flowControlTimeoutNbs() {
        val h = Harness(IsoTpConfig(nBsMicros = 1_000_000))
        h.link.send(payload(30), false)
        h.clock.advanceMicros(999_999); h.link.tick()
        assertTrue(h.txErr.isEmpty())
        h.clock.advanceMicros(1); h.link.tick()
        assertEquals(listOf(IsoTpError.TIMEOUT_BS), h.txErr)
        assertFalse(h.link.isTransmitting)
    }

    @Test
    fun flowControlTimeoutBetweenBlocks() {
        val h = Harness()
        h.link.send(payload(6 + 7 * 4), false)
        h.frame(0x30, 0x01, 0x00)
        h.clock.advanceMillis(1000); h.link.tick()
        assertEquals(listOf(IsoTpError.TIMEOUT_BS), h.txErr)
    }

    @Test
    fun waitFramesWithinLimitRestartNbs() {
        val h = Harness(IsoTpConfig(wftMax = 2, nBsMicros = 100_000))
        h.link.send(payload(20), false)
        h.clock.advanceMillis(90); h.frame(0x31, 0, 0)
        h.clock.advanceMillis(90); h.frame(0x31, 0, 0)
        h.clock.advanceMillis(90); h.link.tick()
        assertTrue(h.txErr.isEmpty(), "each WAIT restarts N_Bs")
        h.takeOut()
        h.frame(0x30, 0, 0)
        assertEquals(1, h.txDone.size)
    }

    @Test
    fun waitFrameLimitExceeded() {
        val h = Harness(IsoTpConfig(wftMax = 1))
        h.link.send(payload(20), false)
        h.frame(0x31, 0, 0)
        assertTrue(h.txErr.isEmpty())
        h.frame(0x31, 0, 0)
        assertEquals(listOf(IsoTpError.WFT_OVRN), h.txErr)
    }

    @Test
    fun wftMaxZeroRejectsFirstWait() {
        val h = Harness(IsoTpConfig(wftMax = 0))
        h.link.send(payload(20), false)
        h.frame(0x31, 0, 0)
        assertEquals(listOf(IsoTpError.WFT_OVRN), h.txErr)
    }

    @Test
    fun peerOverflowAndInvalidFlowStatus() {
        val a = Harness()
        a.link.send(payload(20), false)
        a.frame(0x32, 0, 0)
        assertEquals(listOf(IsoTpError.PEER_OVERFLOW), a.txErr)
        val b = Harness()
        b.link.send(payload(20), false)
        b.frame(0x37, 0, 0)
        assertEquals(listOf(IsoTpError.INVALID_FS), b.txErr)
    }

    @Test
    fun unexpectedOrShortFlowControlIsIgnored() {
        val h = Harness()
        h.frame(0x30, 0, 0) // idle: ignore
        assertTrue(h.out.isEmpty() && h.txErr.isEmpty())
        h.link.send(payload(20), false)
        h.takeOut()
        h.frame(0x30, 0) // DLC 2: malformed
        assertTrue(h.takeOut().isEmpty())
        assertTrue(h.link.isTransmitting)
    }

    // ----------------------------------------------------------------- receive
    @Test
    fun receiveSingleFrame() {
        val h = Harness()
        h.frame(0x03, 0x41, 0x0D, 0x32)
        assertContentEquals(bytesOf(0x41, 0x0D, 0x32), h.rxDone.single().first)
        assertFalse(h.rxDone.single().second)
    }

    @Test
    fun invalidSingleFramesIgnored() {
        val h = Harness()
        h.frame(0x00, 0x01)              // SF_DL 0 (CAN FD escape) on classic CAN
        h.frame(0x05, 0x01, 0x02)        // SF_DL larger than DLC
        h.frame(0x08, 1, 2, 3, 4, 5, 6, 7) // SF_DL 8 impossible
        assertTrue(h.rxDone.isEmpty())
    }

    @Test
    fun receiveMultiFrameSendsCtsWithConfiguredBsStmin() {
        val h = Harness(IsoTpConfig(blockSize = 0, stMinRaw = 0x05, fcPadding = true, padByte = 0xAA))
        val p = payload(40)
        val frames = segment(p)
        h.link.onFrame(frames[0])
        assertEquals(listOf(40), h.rxFirst)
        assertContentEquals(bytesOf(0x30, 0x00, 0x05, 0xAA, 0xAA, 0xAA, 0xAA, 0xAA), h.takeOut().single())
        frames.drop(1).forEach { h.link.onFrame(it) }
        assertContentEquals(p, h.rxDone.single().first)
        assertTrue(h.out.isEmpty())
    }

    @Test
    fun receiverSendsFcAfterEachBlock() {
        val h = Harness(IsoTpConfig(blockSize = 2))
        val frames = segment(payload(6 + 7 * 5))
        h.link.onFrame(frames[0])
        assertEquals(1, h.takeOut().size)
        h.link.onFrame(frames[1]); assertTrue(h.out.isEmpty())
        h.link.onFrame(frames[2]); assertEquals(0x30, h.takeOut().single()[0].toInt())
        h.link.onFrame(frames[3]); h.link.onFrame(frames[4]); assertEquals(1, h.takeOut().size)
        h.link.onFrame(frames[5])
        assertEquals(1, h.rxDone.size)
    }

    @Test
    fun receive4095BytesWithSnWrap() {
        val h = Harness()
        val p = payload(4095)
        segment(p).forEach { h.link.onFrame(it) }
        assertContentEquals(p, h.rxDone.single().first)
    }

    @Test
    fun lostConsecutiveFrameTimesOutNcr() {
        val h = Harness(IsoTpConfig(nCrMicros = 1_000_000))
        val frames = segment(payload(30))
        h.link.onFrame(frames[0]); h.link.onFrame(frames[1])
        h.clock.advanceMicros(999_999); h.link.tick()
        assertTrue(h.rxErr.isEmpty())
        h.clock.advanceMicros(1); h.link.tick()
        assertEquals(listOf(IsoTpError.TIMEOUT_CR), h.rxErr)
        assertFalse(h.link.isReceiving)
        h.link.onFrame(frames[2]) // late CF ignored
        assertTrue(h.rxDone.isEmpty())
    }

    @Test
    fun wrongSequenceNumberAbortsReception() {
        val h = Harness()
        val frames = segment(payload(30))
        h.link.onFrame(frames[0])
        h.link.onFrame(frames[2]) // skips SN 1
        assertEquals(listOf(IsoTpError.WRONG_SN), h.rxErr)
        assertFalse(h.link.isReceiving)
    }

    @Test
    fun unexpectedConsecutiveFrameIgnoredWhenIdle() {
        val h = Harness()
        h.frame(0x21, 1, 2, 3, 4, 5, 6, 7)
        assertTrue(h.rxErr.isEmpty() && h.rxDone.isEmpty() && h.out.isEmpty())
    }

    @Test
    fun newFirstFrameOrSingleFrameDuringReceptionAbortsOld() {
        val h = Harness()
        val a = segment(payload(30))
        h.link.onFrame(a[0]); h.link.onFrame(a[1])
        h.frame(0x02, 0x7E, 0x00)
        assertEquals(listOf(IsoTpError.UNEXPECTED_PDU), h.rxErr)
        assertContentEquals(bytesOf(0x7E, 0x00), h.rxDone.single().first)
        val b = segment(payload(12))
        h.link.onFrame(a[0])
        h.link.onFrame(b[0])
        assertEquals(2, h.rxErr.size)
        h.link.onFrame(b[1])
        assertEquals(2, h.rxDone.size)
    }

    @Test
    fun invalidFirstFramesIgnored() {
        val h = Harness()
        h.frame(0x10, 0x07, 1, 2, 3, 4, 5, 6) // FF_DL 7 fits a SF
        h.frame(0x10, 0x14, 1, 2, 3)          // DLC < 8
        assertTrue(h.rxFirst.isEmpty() && h.out.isEmpty())
    }

    @Test
    fun overflowingFirstFrameAnsweredWithOvflw() {
        val h = Harness(IsoTpConfig(maxRxLength = 64))
        h.frame(0x10, 0x41, 1, 2, 3, 4, 5, 6) // 65 bytes
        assertEquals(listOf(IsoTpError.RX_OVERFLOW), h.rxErr)
        assertEquals(0x32, h.takeOut().single()[0].toInt())
        assertFalse(h.link.isReceiving)
    }

    @Test
    fun escapeFirstFrameAbove4095IsOverflowForClassicLimit() {
        val h = Harness()
        h.frame(0x10, 0x00, 0x00, 0x00, 0x10, 0x00, 1, 2) // 4096 bytes via 32-bit FF_DL
        assertEquals(listOf(IsoTpError.RX_OVERFLOW), h.rxErr)
        assertEquals(0x32, h.takeOut().single()[0].toInt())
        h.frame(0x10, 0x00, 0x00, 0x00, 0x00, 0x20, 1, 2) // escape used for a small length: ignored
        assertEquals(1, h.rxErr.size)
    }

    @Test
    fun paddingErrorFlaggedWhenRequired() {
        val strict = Harness(IsoTpConfig(rxRequirePadding = true))
        strict.frame(0x02, 0x41, 0x00)
        strict.frame(0x02, 0x41, 0x00, 0, 0, 0, 0, 0)
        assertEquals(listOf(true, false), strict.rxDone.map { it.second })
        val frames = segment(payload(10)) // last CF is short
        frames.forEach { strict.link.onFrame(it) }
        assertTrue(strict.rxDone.last().second)
        val lax = Harness()
        lax.frame(0x02, 0x41, 0x00)
        assertFalse(lax.rxDone.single().second)
    }

    @Test
    fun shortConsecutiveFrameBeforeEndIsRejected() {
        val h = Harness()
        val frames = segment(payload(30))
        h.link.onFrame(frames[0])
        h.frame(0x21, 1, 2, 3)
        assertEquals(listOf(IsoTpError.UNEXPECTED_PDU), h.rxErr)
    }

    @Test
    fun receiverWaitSimulation() {
        val h = Harness(IsoTpConfig(rxWaitFramesBeforeCts = 2, rxWaitIntervalMicros = 5_000))
        val frames = segment(payload(20))
        h.link.onFrame(frames[0])
        assertEquals(0x31, h.takeOut().single()[0].toInt())
        h.link.onFrame(frames[1]) // CF before CTS: ignored
        h.clock.advanceMillis(5); h.link.tick()
        assertEquals(0x31, h.takeOut().single()[0].toInt())
        h.clock.advanceMillis(5); h.link.tick()
        assertEquals(0x30, h.takeOut().single()[0].toInt())
        frames.drop(1).forEach { h.link.onFrame(it) }
        assertEquals(1, h.rxDone.size)
    }

    // ----------------------------------------------------------------- back to back
    @Test
    fun twoLinksRoundTripManySizesAndParameters() {
        val clock = FakeClock()
        for (size in listOf(1, 7, 8, 13, 62, 63, 111, 112, 500, 4095)) {
            for ((bs, st) in listOf(0 to 0, 1 to 0, 3 to 0xF3, 8 to 2)) {
                val toB = ArrayDeque<ByteArray>()
                val toA = ArrayDeque<ByteArray>()
                val a = Harness(IsoTpConfig(), clock)
                val bListener = object : IsoTpListener {
                    var got: ByteArray? = null
                    override fun onRxComplete(payload: ByteArray, paddingError: Boolean) { got = payload }
                }
                val b = IsoTpLink(IsoTpConfig(blockSize = bs, stMinRaw = st), clock, { toA += it }, bListener)
                val p = payload(size)
                a.link.send(p, false)
                toB += a.takeOut()
                var guard = 0
                while (a.txDone.isEmpty() && guard++ < 100_000) {
                    while (toB.isNotEmpty()) b.onFrame(toB.removeFirst())
                    while (toA.isNotEmpty()) a.link.onFrame(toA.removeFirst())
                    clock.advanceMicros(100)
                    a.link.tick(); b.tick()
                    toB += a.takeOut()
                }
                while (toB.isNotEmpty()) b.onFrame(toB.removeFirst())
                assertTrue(a.txErr.isEmpty(), "size $size bs $bs st $st: ${a.txErr}")
                assertContentEquals(p, bListener.got, "size $size bs $bs st $st")
            }
        }
    }
}
