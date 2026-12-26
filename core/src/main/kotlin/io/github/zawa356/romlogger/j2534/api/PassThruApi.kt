package io.github.zawa356.romlogger.j2534.api

/**
 * One PASSTHRU_MSG. Mutable like the C struct so that existing J2534 client code
 * (Java/JNA style) can be ported with minimal changes; [data] holds exactly DataSize bytes.
 * [timestampUs] is the adapter receive time in microseconds (unsigned 32-bit in the
 * native API, kept in a Long here).
 */
class PassThruMsg @JvmOverloads constructor(
    @JvmField var protocolId: Int = 0,
    @JvmField var rxStatus: Int = 0,
    @JvmField var txFlags: Int = 0,
    @JvmField var timestampUs: Long = 0,
    @JvmField var data: ByteArray = ByteArray(0),
    @JvmField var extraDataIndex: Int = 0,
) {
    val dataSize: Int get() = data.size

    fun copy(): PassThruMsg = PassThruMsg(protocolId, rxStatus, txFlags, timestampUs, data.copyOf(), extraDataIndex)

    override fun toString(): String =
        "PassThruMsg(${J2534Protocol.name(protocolId)}, rx=0x%X, tx=0x%X, ts=%d, len=%d)"
            .format(rxStatus, txFlags, timestampUs, data.size)
}

/** One SCONFIG entry; [value] is written back by GET_CONFIG. */
class SConfig(@JvmField val parameter: Int, @JvmField var value: Int = 0)

/** Version strings filled by [PassThruApi.passThruReadVersion]. */
class PassThruVersion {
    @JvmField var firmwareVersion: String = ""
    @JvmField var dllVersion: String = ""
    @JvmField var apiVersion: String = ""
}

/**
 * The SAE J2534-1 04.04 call surface as a JVM interface.
 *
 * Shape: every call returns a [J2534Status] code; out-parameters are single-element arrays
 * (`IntArray(1)`) or holder objects, mirroring the native pointers, so that Java callers
 * and ports of DLL/JNA clients map one-to-one. A failing call never fakes success: it
 * returns the error code and leaves a text for [passThruGetLastError].
 *
 * Ioctl input/output by ID (anything else returns ERR_INVALID_IOCTL_ID / ERR_NOT_SUPPORTED):
 * - GET_CONFIG / SET_CONFIG: input = `Array<SConfig>`; output unused.
 * - READ_VBATT / READ_PROG_VOLTAGE: input unused; output = `IntArray(1)` (millivolts). id = device ID.
 * - CLEAR_TX_BUFFER / CLEAR_RX_BUFFER / CLEAR_PERIODIC_MSGS / CLEAR_MSG_FILTERS: no input/output.
 * - FIVE_BAUD_INIT / FAST_INIT: input/output = ByteArray / PassThruMsg (backend dependent).
 *
 * Research scope (Issue #50): read-only logging use. Implementations refuse programming
 * voltage and refuse transmit content outside the active channel's safety policy.
 */
interface PassThruApi {
    fun passThruOpen(name: String?, deviceId: IntArray): Int
    fun passThruClose(deviceId: Int): Int
    fun passThruConnect(deviceId: Int, protocolId: Int, flags: Int, baudRate: Int, channelId: IntArray): Int
    fun passThruDisconnect(channelId: Int): Int

    /**
     * Reads up to `numMsgs[0]` messages into [msgs]; `numMsgs[0]` is set to the count read.
     * timeout 0 = return what is buffered now. Returns ERR_BUFFER_EMPTY when nothing was
     * read with timeout 0, ERR_TIMEOUT when fewer than requested arrived before the timeout.
     */
    fun passThruReadMsgs(channelId: Int, msgs: Array<PassThruMsg?>, numMsgs: IntArray, timeoutMs: Int): Int

    /** Writes `numMsgs[0]` messages; `numMsgs[0]` is set to the count actually sent. */
    fun passThruWriteMsgs(channelId: Int, msgs: Array<PassThruMsg>, numMsgs: IntArray, timeoutMs: Int): Int

    fun passThruStartPeriodicMsg(channelId: Int, msg: PassThruMsg, msgId: IntArray, timeIntervalMs: Int): Int
    fun passThruStopPeriodicMsg(channelId: Int, msgId: Int): Int

    fun passThruStartMsgFilter(
        channelId: Int,
        filterType: Int,
        mask: PassThruMsg,
        pattern: PassThruMsg,
        flowControl: PassThruMsg?,
        filterId: IntArray,
    ): Int

    fun passThruStopMsgFilter(channelId: Int, filterId: Int): Int
    fun passThruSetProgrammingVoltage(deviceId: Int, pinNumber: Int, voltage: Int): Int
    fun passThruReadVersion(deviceId: Int, version: PassThruVersion): Int
    fun passThruGetLastError(): String
    fun passThruIoctl(id: Int, ioctlId: Int, input: Any?, output: Any?): Int
}

/** Thrown inside implementations/backends; converted to a status code at the API edge. */
class J2534Exception(val status: Int, message: String) : Exception("${J2534Status.name(status)}: $message")
