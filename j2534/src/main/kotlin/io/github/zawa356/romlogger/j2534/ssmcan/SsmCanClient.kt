package io.github.zawa356.romlogger.j2534.ssmcan

import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import io.github.zawa356.romlogger.j2534.obd.Obd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2TransportException

/** Outcome of one SSM read. */
sealed interface SsmCanResult<out T> {
    class Ok<T>(val value: T) : SsmCanResult<T>

    /** Nothing came, or the link failed. */
    data object Silent : SsmCanResult<Nothing>
    class Refused(val nrc: Int) : SsmCanResult<Nothing>

    /** An answer of the wrong shape, or bytes of one value that belong to different moments. */
    data object Bad : SsmCanResult<Nothing>
}

/**
 * Reads one control unit with [SsmCanReads] through [transport], which must be bound to that unit.
 *
 * An answer to a read does not say which address it belongs to. So after an exchange without a
 * usable answer nothing is asked until a late one can no longer come ([lateAnswerMs]), and what
 * arrived meanwhile is dropped by the transport.
 */
class SsmCanClient(
    private val transport: Obd2Transport,
    /** 1 = the adapter cannot send a request of several frames (ELM327). */
    addressesPerRequest: Int = SsmCanReads.MAX_ADDRESSES,
    private val responseTimeoutMs: Int = 300,
    private val lateAnswerMs: Int = 300,
) {
    init {
        require(addressesPerRequest in 1..SsmCanReads.MAX_ADDRESSES) { "addressesPerRequest out of range" }
    }

    /** Halved when the unit refuses a long request; how many it takes is not documented. */
    var addressesPerRequest: Int = addressesPerRequest
        private set
    private var quietAt = 0L
    private var inDoubt = false

    /** Who answers: same content as on K-Line. The ROM id identifies the calibration, see [SsmInitResponse]. */
    fun init(): SsmCanResult<SsmInitResponse> = when (val r = exchange(SsmCanReads.init(), 0xEA)) {
        is SsmCanResult.Ok -> {
            val d = r.value
            val rom = 1 + SsmProtocol.SSM_ID_LENGTH
            val caps = rom + SsmProtocol.ROM_ID_LENGTH
            if (d.size < caps) SsmCanResult.Bad else SsmCanResult.Ok(SsmInitResponse(d.copyOfRange(1, rom), d.copyOfRange(rom, caps), d.copyOfRange(caps, d.size)))
        }
        is SsmCanResult.Refused -> r
        SsmCanResult.Silent -> SsmCanResult.Silent
        SsmCanResult.Bad -> SsmCanResult.Bad
    }

    /**
     * The stored bytes of every item, in as few requests as possible. An item is never split over
     * two requests unless one request takes a single address; then the bytes that carry most of the
     * value are read again at the end, and a value that changed meanwhile is read once more and
     * given up after that: half an old and half a new value would be a wrong one.
     */
    fun read(items: List<SsmParameterAddress>): Map<SsmParameterAddress, SsmCanResult<ByteArray>> {
        val out = LinkedHashMap<SsmParameterAddress, SsmCanResult<ByteArray>>()
        var left = items
        while (left.isNotEmpty()) {
            val room = addressesPerRequest
            if (left.first().byteLength > room) {
                out[left.first()] = byteByByte(left.first())
                left = left.drop(1)
                continue
            }
            var used = 0
            val group = left.takeWhile { used += it.byteLength; used <= room }
            val r = request(group.flatMap { it.addresses })
            if (r is SsmCanResult.Refused && group.size > 1) {
                addressesPerRequest = maxOf(1, room / 2)
                continue
            }
            var at = 0
            for (p in group) {
                out[p] = if (r is SsmCanResult.Ok) SsmCanResult.Ok(r.value.copyOfRange(at, at + p.byteLength)) else r
                at += p.byteLength
            }
            left = left.drop(group.size)
        }
        return out
    }

    private fun byteByByte(p: SsmParameterAddress): SsmCanResult<ByteArray> {
        // The byte with the sign and exponent of a float, or the first one: they are big endian unless marked otherwise.
        val deciding = if (p.byteLength == 2) listOf(0) else if (p.lowByte == 0) listOf(3, 2) else listOf(0, 1)
        repeat(2) {
            val bytes = ByteArray(p.byteLength)
            for (i in p.addresses.indices.sortedBy { i -> deciding.indexOf(i).let { if (it < 0) deciding.size else it } }) {
                when (val r = request(listOf(p.addresses[i]))) {
                    is SsmCanResult.Ok -> bytes[i] = r.value[0]
                    else -> return r
                }
            }
            val same = deciding.all { i ->
                when (val r = request(listOf(p.addresses[i]))) {
                    is SsmCanResult.Ok -> r.value[0] == bytes[i]
                    else -> return r
                }
            }
            if (same) return SsmCanResult.Ok(bytes)
        }
        return SsmCanResult.Bad
    }

    private fun request(addresses: List<Int>): SsmCanResult<ByteArray> = when (val r = exchange(SsmCanReads.read(addresses), SsmProtocol.RESP_READ_ADDRESSES)) {
        is SsmCanResult.Ok -> if (r.value.size == 1 + addresses.size) SsmCanResult.Ok(r.value.copyOfRange(1, r.value.size)) else bad()
        else -> r
    }

    private fun bad(): SsmCanResult<Nothing> = SsmCanResult.Bad.also { doubt() }

    private fun doubt() {
        inDoubt = true
        quietAt = System.nanoTime() + lateAnswerMs * NS
    }

    private fun exchange(request: ByteArray, positive: Int): SsmCanResult<ByteArray> {
        if (inDoubt) {
            ((quietAt - System.nanoTime()) / NS).takeIf { it > 0 }?.let { Thread.sleep(it) }
            inDoubt = false
        }
        try {
            transport.send(request, functional = false)
            var deadline = System.nanoTime() + responseTimeoutMs * NS
            var pending = 0
            while (true) {
                val left = ((deadline - System.nanoTime()) / NS).toInt()
                val a = (if (left > 0) transport.receive(left) else null) ?: return SsmCanResult.Silent.also { doubt() }
                if (a.size == 3 && a[0] == 0x7F.toByte() && a[1] == request[0]) {
                    val nrc = a[2].toInt() and 0xFF
                    if (nrc != 0x78) return SsmCanResult.Refused(nrc)
                    if (++pending > MAX_PENDING) return SsmCanResult.Silent.also { doubt() }
                    deadline = System.nanoTime() + PENDING_MS * NS
                } else {
                    return if (a.isNotEmpty() && a[0].toInt() and 0xFF == positive) SsmCanResult.Ok(a) else bad()
                }
            }
        } catch (_: Obd2TransportException) {
            return SsmCanResult.Silent.also { doubt() }
        }
    }

    private companion object {
        const val NS = 1_000_000L
        const val MAX_PENDING = 3
        const val PENDING_MS = 2_000L
    }
}
