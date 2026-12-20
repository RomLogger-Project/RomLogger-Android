package io.github.zawa356.romlogger.j2534.obd

import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruApi
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.PassThruVersion
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Scripted PassThruApi: records calls, answers reads from a queue. Not a device implementation. */
private class ScriptedApi : PassThruApi {
    val calls = mutableListOf<String>()
    val written = mutableListOf<PassThruMsg>()
    val toRead = ArrayDeque<PassThruMsg>()
    var connectStatus = J2534Status.STATUS_NOERROR
    var filterStatus = J2534Status.STATUS_NOERROR
    var writeStatus = J2534Status.STATUS_NOERROR
    var readStatusWhenEmpty = J2534Status.ERR_TIMEOUT
    var filterArgs: List<PassThruMsg?> = emptyList()
    var filterType = -1

    override fun passThruOpen(name: String?, deviceId: IntArray) = J2534Status.STATUS_NOERROR
    override fun passThruClose(deviceId: Int) = J2534Status.STATUS_NOERROR
    override fun passThruConnect(deviceId: Int, protocolId: Int, flags: Int, baudRate: Int, channelId: IntArray): Int {
        calls += "connect $protocolId $flags $baudRate"
        channelId[0] = 7
        return connectStatus
    }
    override fun passThruDisconnect(channelId: Int): Int { calls += "disconnect $channelId"; return J2534Status.STATUS_NOERROR }
    override fun passThruReadMsgs(channelId: Int, msgs: Array<PassThruMsg?>, numMsgs: IntArray, timeoutMs: Int): Int {
        val m = toRead.removeFirstOrNull()
        if (m == null) { numMsgs[0] = 0; return readStatusWhenEmpty }
        msgs[0] = m; numMsgs[0] = 1
        return J2534Status.STATUS_NOERROR
    }
    override fun passThruWriteMsgs(channelId: Int, msgs: Array<PassThruMsg>, numMsgs: IntArray, timeoutMs: Int): Int {
        if (writeStatus != J2534Status.STATUS_NOERROR) { numMsgs[0] = 0; return writeStatus }
        written += msgs[0]
        return J2534Status.STATUS_NOERROR
    }
    override fun passThruStartPeriodicMsg(channelId: Int, msg: PassThruMsg, msgId: IntArray, timeIntervalMs: Int) = J2534Status.ERR_NOT_SUPPORTED
    override fun passThruStopPeriodicMsg(channelId: Int, msgId: Int) = J2534Status.ERR_NOT_SUPPORTED
    override fun passThruStartMsgFilter(channelId: Int, filterType: Int, mask: PassThruMsg, pattern: PassThruMsg, flowControl: PassThruMsg?, filterId: IntArray): Int {
        this.filterType = filterType
        filterArgs = listOf(mask, pattern, flowControl)
        return filterStatus
    }
    override fun passThruStopMsgFilter(channelId: Int, filterId: Int) = J2534Status.STATUS_NOERROR
    override fun passThruSetProgrammingVoltage(deviceId: Int, pinNumber: Int, voltage: Int) = J2534Status.ERR_NOT_SUPPORTED
    override fun passThruReadVersion(deviceId: Int, version: PassThruVersion) = J2534Status.STATUS_NOERROR
    override fun passThruGetLastError() = "scripted"
    override fun passThruIoctl(id: Int, ioctlId: Int, input: Any?, output: Any?) = J2534Status.ERR_NOT_SUPPORTED
}

private fun rx(id: Int, status: Int, vararg p: Int) =
    PassThruMsg(J2534Protocol.ISO15765, status, 0, 0, J2534CanData.build(id, ByteArray(p.size) { p[it].toByte() }))

class PassThruObd2TransportTest {
    @Test
    fun openConnectsIso15765AndInstallsFlowControlFilter() {
        val api = ScriptedApi()
        val t = PassThruObd2Transport.open(api, deviceId = 1)
        assertEquals(7, t.channelId)
        assertEquals(listOf("connect ${J2534Protocol.ISO15765} 0 500000"), api.calls)
        assertEquals(J2534Filter.FLOW_CONTROL_FILTER, api.filterType)
        val (mask, pattern, fc) = api.filterArgs
        assertContentEquals(J2534CanData.build(0x7FF), mask!!.data)
        assertContentEquals(J2534CanData.build(0x7E8), pattern!!.data)
        assertContentEquals(J2534CanData.build(0x7E0), fc!!.data)
        assertTrue(fc.txFlags and J2534TxFlags.ISO15765_FRAME_PAD != 0)
    }

    @Test
    fun openFailuresAreReportedAndCleanedUp() {
        val a = ScriptedApi().apply { connectStatus = J2534Status.ERR_INVALID_BAUDRATE }
        assertEquals(J2534Status.ERR_INVALID_BAUDRATE, assertFailsWith<Obd2TransportException> { PassThruObd2Transport.open(a, 1) }.status)
        val b = ScriptedApi().apply { filterStatus = J2534Status.ERR_NOT_SUPPORTED }
        assertEquals(J2534Status.ERR_NOT_SUPPORTED, assertFailsWith<Obd2TransportException> { PassThruObd2Transport.open(b, 1) }.status)
        assertTrue("disconnect 7" in b.calls, "channel opened by open() is disconnected again")
    }

    @Test
    fun clientOverPassThruApiSkipsIndications() {
        val api = ScriptedApi()
        api.toRead += rx(0x7E0, J2534RxStatus.TX_INDICATION)
        api.toRead += rx(0x7E8, J2534RxStatus.START_OF_MESSAGE)
        api.toRead += rx(0x7E9, 0, 0x41, 0x0C, 0x00, 0x00) // another ECU: ignored
        api.toRead += rx(0x7E8, 0, 0x41, 0x0C, 0x1A, 0xF8)
        val c = Obd2Client(PassThruObd2Transport.open(api, 1))
        assertEquals(1726.0, assertIs<Obd2Result.Ok<Obd2Value>>(c.readPid(0x0C)).value.value)
        val w = api.written.single()
        assertEquals(J2534Protocol.ISO15765, w.protocolId)
        assertContentEquals(J2534CanData.build(0x7E0, byteArrayOf(0x01, 0x0C)), w.data)
        assertTrue(w.txFlags and J2534TxFlags.ISO15765_FRAME_PAD != 0)
    }

    @Test
    fun apiErrorsBecomeTransportErrors() {
        val w = ScriptedApi().apply { writeStatus = J2534Status.ERR_NO_FLOW_CONTROL }
        assertEquals(J2534Status.ERR_NO_FLOW_CONTROL, assertIs<Obd2Result.TransportError>(Obd2Client(PassThruObd2Transport.open(w, 1)).readPid(0x0C)).status)
        val r = ScriptedApi().apply { readStatusWhenEmpty = J2534Status.ERR_DEVICE_NOT_CONNECTED }
        assertEquals(J2534Status.ERR_DEVICE_NOT_CONNECTED, assertIs<Obd2Result.TransportError>(Obd2Client(PassThruObd2Transport.open(r, 1)).readPid(0x0C)).status)
        val e = ScriptedApi()
        assertIs<Obd2Result.NoResponse>(Obd2Client(PassThruObd2Transport.open(e, 1), responseTimeoutMs = 50).readPid(0x0C))
    }

    @Test
    fun forbiddenRequestNeverReachesTheApi() {
        val api = ScriptedApi()
        val t = PassThruObd2Transport.open(api, 1)
        assertFailsWith<Obd2TransportException> { t.send(byteArrayOf(0x04), functional = true) }
        assertFailsWith<Obd2TransportException> { t.send(byteArrayOf(0x10, 0x02), functional = false) }
        assertTrue(api.written.isEmpty())
    }
}
