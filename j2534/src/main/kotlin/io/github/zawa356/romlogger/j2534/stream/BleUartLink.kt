package io.github.zawa356.romlogger.j2534.stream

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Limits of one BLE connection. Every wait inside [BleUartLink] is bounded by one of these. */
data class BleUartOptions(
    val connectTimeoutMs: Long = 12_000,
    val discoverTimeoutMs: Long = 10_000,
    /** For the MTU exchange, the CCCD write and each characteristic write. */
    val operationTimeoutMs: Long = 4_000,
    /** Null keeps the default ATT MTU of 23. Android 14+ asks for 517 whatever is given here. */
    val requestMtu: Int? = 247,
    /**
     * Upper bound for one write on top of MTU - 3: a peripheral that accepts any MTU without
     * supporting it must not get oversized writes. 244 fits the documented maximum of 247.
     */
    val maxWriteBytes: Int = 244,
    val receiveCapacity: Int = 64 * 1024,
    val profiles: List<BleUartProfile> = BleUartProfiles.ALL,
) {
    init {
        require(connectTimeoutMs > 0 && discoverTimeoutMs > 0 && operationTimeoutMs > 0) { "timeouts must be positive" }
        require(maxWriteBytes > 0) { "maxWriteBytes must be positive" }
    }
}

/** The peripheral has none of the known UART services; [services] tells what it offers instead. */
class BleUartNotFoundException(val services: List<GattServiceInfo>) :
    IOException("no known UART service among ${services.size} GATT services")

/**
 * ELM327-class adapter behind a GATT "UART" service (Issue #50, sprint 3).
 *
 * [open] connects, asks for a larger MTU (optional; a refusal keeps 23), discovers services,
 * selects a [BleUartProfile] and subscribes. [write] splits into chunks of at most MTU - 3
 * bytes and waits for each completion before the next, because GATT allows one outstanding
 * request. Write-with-response is used whenever the characteristic has it.
 *
 * A failed, refused or timed-out write breaks the link for good: part of a command may have
 * reached the adapter, and a late completion could be taken for the next one.
 */
class BleUartLink private constructor(
    private val port: GattPort,
    private val options: BleUartOptions,
) : ByteStreamLink {
    override val kind: String = "ble-uart"

    private enum class Op { CONNECT, MTU, DISCOVER, SUBSCRIBE, WRITE }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val queue = ByteQueue(options.receiveCapacity)

    // Guarded by lock.
    private var pending: Op? = null
    private var pendingId = NO_ID
    private var status: Int? = null
    private var services: List<GattServiceInfo> = emptyList()
    private var attMtu = DEFAULT_MTU
    private var failure: String? = null
    private var closed = false

    @Volatile
    private var rxId = NO_ID

    /** Profile and characteristics in use. */
    lateinit var selection: BleUartSelection
        private set

    /** ATT MTU currently in effect. */
    val mtu: Int get() = lock.withLock { attMtu }

    private val listener = object : GattListener {
        override fun onConnected() = complete(Op.CONNECT, NO_ID, 0)

        override fun onDisconnected(status: Int) = breakLink("BLE connection lost (status $status)")

        override fun onMtuChanged(mtu: Int, status: Int) {
            // Also valid when unsolicited (the peripheral may start the exchange).
            if (status == 0) lock.withLock { attMtu = maxOf(DEFAULT_MTU, mtu) }
            complete(Op.MTU, NO_ID, status)
        }

        override fun onServicesDiscovered(services: List<GattServiceInfo>, status: Int) {
            lock.withLock { if (pending == Op.DISCOVER) this@BleUartLink.services = services }
            complete(Op.DISCOVER, NO_ID, status)
        }

        override fun onSubscribed(characteristicId: Int, status: Int) = complete(Op.SUBSCRIBE, characteristicId, status)

        override fun onWritten(characteristicId: Int, status: Int) = complete(Op.WRITE, characteristicId, status)

        override fun onNotification(characteristicId: Int, value: ByteArray) {
            if (characteristicId == rxId && !queue.offer(value)) {
                breakLink("BLE receive buffer overflow") // no effect if already broken or closed
            }
        }
    }

    private fun complete(op: Op, id: Int, result: Int) = lock.withLock {
        if (pending == op && pendingId == id && status == null) {
            status = result
            changed.signalAll()
        }
    }

    private fun breakLink(reason: String) {
        lock.withLock {
            if (failure == null) failure = reason
            changed.signalAll()
        }
        queue.fail(reason)
    }

    private fun checkUsable() { // lock held
        if (closed) throw IOException("link is closed")
        failure?.let { throw IOException(it) }
    }

    /** Starts one operation and waits for its completion. Returns the GATT status, or null when refused or timed out. */
    private fun perform(op: Op, id: Int, timeoutMs: Long, start: () -> Boolean): Int? {
        lock.withLock {
            checkUsable()
            check(pending == null) { "one GATT operation at a time" }
            pending = op
            pendingId = id
            status = null
        }
        try {
            // Outside the lock: the port may call back from here or from another thread.
            val started = start()
            lock.withLock {
                var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                while (started && status == null && failure == null && !closed && left > 0) {
                    left = changed.awaitNanos(left)
                }
                if (status == null || closed) checkUsable()
                return status
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            breakLink("BLE operation interrupted")
            throw InterruptedIOException("BLE operation interrupted")
        } finally {
            lock.withLock { pending = null }
        }
    }

    private fun required(op: Op, id: Int, timeoutMs: Long, start: () -> Boolean) {
        val s = perform(op, id, timeoutMs, start)
        if (s == 0) return
        val name = op.name.lowercase()
        val reason = if (s == null) "BLE $name refused or timed out" else "BLE $name failed (status $s)"
        breakLink(reason)
        throw IOException(reason)
    }

    private fun setUp() {
        required(Op.CONNECT, NO_ID, options.connectTimeoutMs) { port.connect(listener) }
        // Optional: any outcome except a lost connection is fine.
        options.requestMtu?.let { wanted -> perform(Op.MTU, NO_ID, options.operationTimeoutMs) { port.requestMtu(wanted) } }
        required(Op.DISCOVER, NO_ID, options.discoverTimeoutMs) { port.discoverServices() }
        val found = lock.withLock { services }
        selection = BleUartProfiles.select(found, options.profiles) ?: throw BleUartNotFoundException(found)
        val rx = selection.rx
        rxId = rx.id // before subscribing: the first bytes may beat the CCCD confirmation
        required(Op.SUBSCRIBE, rx.id, options.operationTimeoutMs) { port.subscribe(rx, indicate = !rx.canNotify) }
    }

    override fun write(bytes: ByteArray) {
        val tx = selection.tx
        var off = 0
        lock.withLock { checkUsable() }
        while (off < bytes.size) {
            val size = minOf(mtu - ATT_WRITE_OVERHEAD, options.maxWriteBytes, bytes.size - off)
            val chunk = bytes.copyOfRange(off, off + size)
            required(Op.WRITE, tx.id, options.operationTimeoutMs) { port.write(tx, chunk, withResponse = tx.canWrite) }
            off += size
        }
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int = queue.read(buffer, timeoutMs)

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            changed.signalAll()
        }
        queue.close()
        try { port.close() } catch (_: Exception) {}
    }

    companion object {
        private const val NO_ID = -1
        private const val DEFAULT_MTU = 23

        /** Opcode and handle of an ATT write. */
        private const val ATT_WRITE_OVERHEAD = 3

        /** Blocks until the UART is usable or throws; on failure [port] is closed. */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun open(port: GattPort, options: BleUartOptions = BleUartOptions()): BleUartLink {
            val link = BleUartLink(port, options)
            try {
                link.setUp()
                return link
            } catch (e: Exception) {
                link.close()
                throw e
            }
        }
    }
}
