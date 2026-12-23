package io.github.zawa356.romlogger.core.vehicle.ssm

/**
 * An encoded tester -> ECU request. Can only be created by [SsmRequests], which only
 * knows the read-only commands 0xBF (init), 0xA8 (address read) and 0xA0 (short block read).
 */
class SsmRequest private constructor(private val frame: SsmFrame, val addressCount: Int, val continuous: Boolean) {
    val command: Int get() = frame.command
    val module: SsmModule get() = frame.module

    /** Wire bytes including header and checksum (fresh copy). */
    fun toBytes(): ByteArray = frame.toBytes()

    override fun toString(): String = "SsmRequest(command=0x%02X, addresses=$addressCount)".format(command)

    internal companion object {
        fun of(data: ByteArray, addressCount: Int, continuous: Boolean = false, module: SsmModule = SsmModule.ENGINE) =
            SsmRequest(SsmFrame.request(data, module), addressCount, continuous)
    }
}

/**
 * Allowlist-only request builder. There is deliberately no function that accepts a raw
 * command byte or arbitrary payload: write (0xB0/0xB8), reset and any other command
 * cannot be constructed through this API.
 */
object SsmRequests {
    /** ECU init / identification request (0xBF). */
    fun init(module: SsmModule = SsmModule.ENGINE): SsmRequest = SsmRequest.of(byteArrayOf(SsmProtocol.CMD_INIT.toByte()), 0, module = module)

    /**
     * Memory read (0xA8) of 24-bit [addresses], answered once or, with [continuous], until the next request.
     * At most [SsmProtocol.MAX_ADDRESSES_PER_REQUEST] addresses, each within 0..0xFFFFFF.
     */
    fun readAddresses(addresses: List<Int>, continuous: Boolean = false, module: SsmModule = SsmModule.ENGINE): SsmRequest {
        require(addresses.isNotEmpty()) { "no addresses" }
        require(addresses.size <= SsmProtocol.MAX_ADDRESSES_PER_REQUEST) {
            "too many addresses: ${addresses.size} > ${SsmProtocol.MAX_ADDRESSES_PER_REQUEST}"
        }
        val data = ByteArray(2 + addresses.size * 3)
        data[0] = SsmProtocol.CMD_READ_ADDRESSES.toByte()
        data[1] = (if (continuous) SsmProtocol.READ_MODE_CONTINUOUS else SsmProtocol.READ_MODE_SINGLE).toByte()
        addresses.forEachIndexed { i, a ->
            require(a in 0..SsmProtocol.MAX_ADDRESS) { "address out of 24-bit range" }
            data[2 + i * 3] = (a ushr 16).toByte()
            data[3 + i * 3] = (a ushr 8).toByte()
            data[4 + i * 3] = a.toByte()
        }
        return SsmRequest.of(data, addresses.size, continuous, module)
    }

    /** Memory read (0xA0) of [length] consecutive bytes from [start], at most [SsmProtocol.MAX_BLOCK_LENGTH]. */
    fun readBlock(start: Int, length: Int): SsmRequest {
        require(length in 1..SsmProtocol.MAX_BLOCK_LENGTH) { "block length out of range" }
        require(start >= 0 && start + length - 1 <= SsmProtocol.MAX_ADDRESS) { "address out of 24-bit range" }
        return SsmRequest.of(byteArrayOf(SsmProtocol.CMD_READ_BLOCK.toByte(), 0, (start ushr 16).toByte(), (start ushr 8).toByte(),
            start.toByte(), (length - 1).toByte()), length)
    }
}
