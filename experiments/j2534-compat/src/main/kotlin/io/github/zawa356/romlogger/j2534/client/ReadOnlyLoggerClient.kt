package io.github.zawa356.romlogger.j2534.client

import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.PassThruApi
import io.github.zawa356.romlogger.j2534.api.PassThruMsg

/** A PassThru call of the session set-up failed; carries the status and PassThruGetLastError text. */
class PassThruCallException(
    @JvmField val operation: String,
    @JvmField val status: Int,
    @JvmField val lastError: String,
) : Exception("$operation: ${J2534Status.name(status)} ($lastError)")

/**
 * Result of one read request. Only [Kind.VALUE] carries a payload; every other kind means
 * "no value" with the reason — never zeros and never an earlier answer.
 */
class ReadOutcome internal constructor(
    @JvmField val kind: Kind,
    private val bytes: ByteArray?,
    /** Status of the PassThru call that decided the outcome (STATUS_NOERROR for VALUE). */
    @JvmField val status: Int,
    /** PassThruGetLastError text for failed calls, otherwise a short explanation. */
    @JvmField val detail: String,
) {
    enum class Kind {
        VALUE,

        /** Nothing usable arrived in time. Not evidence that the item is unsupported. */
        NO_RESPONSE,

        /** The ECU answered negatively; [payload] is null, [detail] names the code. */
        NEGATIVE_RESPONSE,

        /** A well-formed answer that does not belong to the request arrived. */
        UNEXPECTED_RESPONSE,

        /** The channel's transmit policy refused the request (ERR_INVALID_MSG); nothing was sent. */
        REFUSED,

        /** ERR_DEVICE_NOT_CONNECTED while writing or reading. */
        LINK_LOST,

        /** An earlier exchange ended unclean; nothing was sent. Close and open a new session. */
        DESYNCHRONISED,

        /** Any other PassThru error. */
        API_ERROR,
    }

    /** Response payload (copy) for VALUE, else null. */
    val payload: ByteArray? get() = bytes?.copyOf()

    val isValue: Boolean get() = kind == Kind.VALUE

    override fun toString(): String = "ReadOutcome($kind, ${J2534Status.name(status)}, $detail)"
}

/**
 * Minimal independent read-only logging client on the public [PassThruApi] only
 * (Issue #50, sprint 2 J2-C). The same sequence serves every protocol; the differences
 * live in a [LoggerProtocol]:
 *
 * PassThruOpen → PassThruConnect → SET_CONFIG (if any) → PassThruStartMsgFilter →
 * per request: CLEAR_RX_BUFFER, PassThruWriteMsgs (1), PassThruReadMsgs (1 at a time) →
 * PassThruDisconnect → PassThruClose.
 *
 * Rules:
 * - Set-up failures release what was opened and throw [PassThruCallException].
 * - The 04.04 API has no request/response correlation. After a timeout, an unexpected
 *   answer, a lost link or any API error the session refuses further requests
 *   ([ReadOutcome.Kind.DESYNCHRONISED]) instead of risking that a late answer is taken for
 *   the next request. Recovery is a new session (disconnect + connect).
 * - ReadMsgs: STATUS_NOERROR, ERR_TIMEOUT and ERR_BUFFER_EMPTY are all "look at numMsgs";
 *   echoes/indications (TX_MSG_TYPE, START_OF_MESSAGE) are skipped.
 * - Not thread-safe; one session at a time per [PassThruApi] instance.
 */
class ReadOnlyLoggerClient(private val api: PassThruApi) {

    private fun orThrow(operation: String, status: Int) {
        if (status != J2534Status.STATUS_NOERROR) throw PassThruCallException(operation, status, api.passThruGetLastError())
    }

    /** Opens device and channel for [protocol]. Throws [PassThruCallException]; nothing stays open then. */
    @JvmOverloads
    fun open(protocol: LoggerProtocol, deviceName: String? = null): Session {
        val deviceId = IntArray(1)
        orThrow("PassThruOpen", api.passThruOpen(deviceName, deviceId))
        var channelId: Int? = null
        try {
            val ch = IntArray(1)
            orThrow("PassThruConnect", api.passThruConnect(deviceId[0], protocol.protocolId, protocol.connectFlags, protocol.baudRate, ch))
            channelId = ch[0]
            val config = protocol.config()
            if (config.isNotEmpty()) orThrow("SET_CONFIG", api.passThruIoctl(ch[0], J2534Ioctl.SET_CONFIG, config, null))
            orThrow(
                "PassThruStartMsgFilter",
                api.passThruStartMsgFilter(
                    ch[0], protocol.filterType, protocol.filterMask(), protocol.filterPattern(),
                    protocol.filterFlowControl(), IntArray(1),
                ),
            )
            return Session(protocol, deviceId[0], ch[0])
        } catch (e: Throwable) {
            channelId?.let { runCatching { api.passThruDisconnect(it) } }
            runCatching { api.passThruClose(deviceId[0]) }
            throw e
        }
    }

    /** One request in its own session: open, read, always close. */
    fun readOnce(protocol: LoggerProtocol, request: ByteArray, timeoutMs: Int): ReadOutcome =
        open(protocol).use { it.read(request, timeoutMs) }

    inner class Session internal constructor(
        private val protocol: LoggerProtocol,
        private val deviceId: Int,
        private val channelId: Int,
    ) : AutoCloseable {
        private var closed = false
        private var desync: String? = null

        /** Why the session refuses requests, or null while it is usable. */
        val desynchronisedBecause: String? get() = desync

        /** Statuses of PassThruDisconnect / PassThruClose from [close]; null before close. */
        var closeStatuses: IntArray? = null
            private set

        private fun failed(kind: ReadOutcome.Kind, status: Int, what: String): ReadOutcome {
            val text = "$what: ${api.passThruGetLastError()}"
            if (kind != ReadOutcome.Kind.REFUSED) desync = "$kind (${J2534Status.name(status)})"
            return ReadOutcome(kind, null, status, text)
        }

        private fun kindOf(status: Int) =
            if (status == J2534Status.ERR_DEVICE_NOT_CONNECTED) ReadOutcome.Kind.LINK_LOST else ReadOutcome.Kind.API_ERROR

        /**
         * Sends one read request ([request] = service bytes for the protocol) and waits up
         * to about [timeoutMs] for its answer. Never throws for bus/ECU conditions.
         */
        fun read(request: ByteArray, timeoutMs: Int): ReadOutcome {
            check(!closed) { "session closed" }
            require(timeoutMs > 0) { "timeoutMs must be positive" }
            desync?.let {
                return ReadOutcome(ReadOutcome.Kind.DESYNCHRONISED, null, J2534Status.STATUS_NOERROR, "not sent; earlier exchange: $it")
            }
            val req = request.copyOf()
            val out = protocol.encodeRequest(req)

            var st = api.passThruIoctl(channelId, J2534Ioctl.CLEAR_RX_BUFFER, null, null)
            if (st != J2534Status.STATUS_NOERROR) return failed(kindOf(st), st, "CLEAR_RX_BUFFER (request not sent)")

            val sent = intArrayOf(1)
            st = api.passThruWriteMsgs(channelId, arrayOf(out), sent, minOf(timeoutMs, WRITE_TIMEOUT_MS))
            if (st == J2534Status.ERR_INVALID_MSG && sent[0] == 0) return failed(ReadOutcome.Kind.REFUSED, st, "PassThruWriteMsgs")
            if (st != J2534Status.STATUS_NOERROR || sent[0] != 1) return failed(kindOf(st), st, "PassThruWriteMsgs (sent ${sent[0]})")

            var remaining = timeoutMs
            var skipped = 0
            while (remaining > 0) {
                val slice = minOf(remaining, READ_SLICE_MS)
                val slot = arrayOfNulls<PassThruMsg>(1)
                val n = intArrayOf(1)
                st = api.passThruReadMsgs(channelId, slot, n, slice)
                if (st != J2534Status.STATUS_NOERROR && st != J2534Status.ERR_TIMEOUT && st != J2534Status.ERR_BUFFER_EMPTY) {
                    // Includes ERR_BUFFER_OVERFLOW: messages were lost, attribution is no longer safe.
                    return failed(kindOf(st), st, "PassThruReadMsgs")
                }
                val msg = if (n[0] >= 1) slot[0] else null
                if (msg == null) {
                    remaining -= slice
                    continue
                }
                val payload =
                    if (msg.rxStatus and (J2534RxStatus.TX_MSG_TYPE or J2534RxStatus.START_OF_MESSAGE) != 0) null
                    else protocol.decodeResponse(msg)
                val verdict = if (payload == null || payload.isEmpty()) null else protocol.match(req, payload)
                when (verdict) {
                    ResponseMatch.MATCH -> return ReadOutcome(ReadOutcome.Kind.VALUE, payload, J2534Status.STATUS_NOERROR, "")
                    ResponseMatch.NEGATIVE -> return ReadOutcome(
                        ReadOutcome.Kind.NEGATIVE_RESPONSE, null, J2534Status.STATUS_NOERROR,
                        "negative response code 0x%02X".format(payload!![payload.size - 1].toInt() and 0xFF),
                    )
                    ResponseMatch.UNEXPECTED -> {
                        desync = "UNEXPECTED_RESPONSE"
                        return ReadOutcome(ReadOutcome.Kind.UNEXPECTED_RESPONSE, null, J2534Status.STATUS_NOERROR, "answer does not belong to the request (${payload!!.size} bytes)")
                    }
                    ResponseMatch.PENDING, null -> if (++skipped > MAX_SKIPPED_MSGS) {
                        desync = "API_ERROR (too many unrelated messages)"
                        return ReadOutcome(ReadOutcome.Kind.API_ERROR, null, J2534Status.STATUS_NOERROR, "more than $MAX_SKIPPED_MSGS unrelated messages while waiting")
                    }
                }
            }
            desync = "NO_RESPONSE"
            return ReadOutcome(ReadOutcome.Kind.NO_RESPONSE, null, J2534Status.ERR_TIMEOUT, "no answer within ${timeoutMs}ms")
        }

        /** Disconnects and closes; idempotent, never throws. */
        override fun close() {
            if (closed) return
            closed = true
            val a = runCatching { api.passThruDisconnect(channelId) }.getOrDefault(J2534Status.ERR_FAILED)
            val b = runCatching { api.passThruClose(deviceId) }.getOrDefault(J2534Status.ERR_FAILED)
            closeStatuses = intArrayOf(a, b)
        }
    }

    companion object {
        const val READ_SLICE_MS = 50
        const val WRITE_TIMEOUT_MS = 1_000
        const val MAX_SKIPPED_MSGS = 32
    }
}
