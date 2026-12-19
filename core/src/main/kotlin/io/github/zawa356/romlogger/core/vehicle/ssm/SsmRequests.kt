package io.github.zawa356.romlogger.core.vehicle.ssm

/**
 * An encoded tester -> ECU request. Can only be created by [SsmRequests], which only
 * knows the read-only commands 0xBF (init) and 0xA8 (single-response address read).
 */
class SsmRequest private constructor(private val frame: SsmFrame, val addressCount: Int) {
    val command: Int get() = frame.command

    /** Wire bytes including header and checksum (fresh copy). */
    fun toBytes(): ByteArray = frame.toBytes()

    override fun toString(): String = "SsmRequest(command=0x%02X, addresses=$addressCount)".format(command)

    internal companion object {
        fun of(data: ByteArray, addressCount: Int) = SsmRequest(SsmFrame.request(data), addressCount)
    }
}

/**
 * Allowlist-only request builder. There is deliberately no function that accepts a raw
 * command byte or arbitrary payload: write (0xB0/0xB8), reset and any other command
 * cannot be constructed through this API.
 */
object SsmRequests {
    /** ECU init / identification request (0xBF). */
    fun init(): SsmRequest = SsmRequest.of(byteArrayOf(SsmProtocol.CMD_INIT.toByte()), 0)

    /**
     * Single-response memory read (0xA8, mode 0x00) of 24-bit [addresses].
     * At most [SsmProtocol.MAX_ADDRESSES_PER_REQUEST] addresses, each within 0..0xFFFFFF.
     */
    fun readAddresses(addresses: List<Int>): SsmRequest {
        require(addresses.isNotEmpty()) { "no addresses" }
        require(addresses.size <= SsmProtocol.MAX_ADDRESSES_PER_REQUEST) {
            "too many addresses: ${addresses.size} > ${SsmProtocol.MAX_ADDRESSES_PER_REQUEST}"
        }
        val data = ByteArray(2 + addresses.size * 3)
        data[0] = SsmProtocol.CMD_READ_ADDRESSES.toByte()
        data[1] = SsmProtocol.READ_MODE_SINGLE.toByte()
        addresses.forEachIndexed { i, a ->
            require(a in 0..SsmProtocol.MAX_ADDRESS) { "address out of 24-bit range" }
            data[2 + i * 3] = (a ushr 16).toByte()
            data[3 + i * 3] = (a ushr 8).toByte()
            data[4 + i * 3] = a.toByte()
        }
        return SsmRequest.of(data, addresses.size)
    }
}
