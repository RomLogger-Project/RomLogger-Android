package io.github.zawa356.romlogger.j2534.can

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Thrown by [CanBusPort.send] / [CanBusPort.poll] once the bus is disconnected or the port closed. */
class CanBusDisconnectedException(message: String) : RuntimeException(message)

/**
 * In-memory classic CAN bus used for synthetic tests only. No electrical behaviour is
 * modelled (no arbitration, error frames, ACK or bus-off); a frame sent by one port is
 * queued, in order, to every other attached port that runs at the same bit rate.
 *
 * Fault injection: [faultInjector] may drop, duplicate or rewrite frames before delivery,
 * and [disconnect] simulates the adapter/vehicle link going away.
 */
class VirtualCanBus(
    /** Nominal bit rate of the wire. Ports opened at another rate see no traffic. */
    val bitRate: Int = 500_000,
    private val portQueueCapacity: Int = 4096,
) {
    private val ports = CopyOnWriteArrayList<CanBusPort>()

    @Volatile
    var connected: Boolean = true
        private set

    /**
     * Returns the frames actually put on the wire for one sent frame (empty = dropped).
     * Called on the sending thread.
     */
    @Volatile
    var faultInjector: ((sender: String, frame: CanFrame) -> List<CanFrame>)? = null

    /** Every frame that reached the wire (after fault injection), for assertions. */
    val trace: MutableList<TracedFrame> = java.util.Collections.synchronizedList(mutableListOf())

    @Volatile
    var traceEnabled: Boolean = true

    class TracedFrame(val sender: String, val frame: CanFrame) {
        override fun toString(): String = "$sender: $frame"
    }

    fun attach(name: String, bitRate: Int = this.bitRate): CanBusPort {
        val port = CanBusPort(this, name, bitRate, portQueueCapacity)
        ports += port
        return port
    }

    internal fun detach(port: CanBusPort) {
        ports -= port
    }

    /** Simulates the link going away; all ports fail from now on. */
    fun disconnect() {
        connected = false
        for (p in ports) p.wake()
    }

    fun reconnect() {
        connected = true
    }

    internal fun deliver(sender: CanBusPort, frame: CanFrame) {
        if (!connected) throw CanBusDisconnectedException("virtual CAN bus disconnected")
        val frames = faultInjector?.invoke(sender.name, frame) ?: listOf(frame)
        for (f in frames) {
            if (traceEnabled) trace += TracedFrame(sender.name, f)
            if (sender.bitRate != bitRate) continue // nobody can decode it
            for (p in ports) {
                if (p !== sender && p.bitRate == bitRate) p.enqueue(f)
            }
        }
    }

    fun traceFrames(): List<CanFrame> = synchronized(trace) { trace.map { it.frame } }
}

/** One node's attachment to a [VirtualCanBus]. */
class CanBusPort internal constructor(
    private val bus: VirtualCanBus,
    val name: String,
    val bitRate: Int,
    capacity: Int,
) : AutoCloseable {
    private val inbox = LinkedBlockingQueue<Any>(capacity)

    @Volatile
    private var closed = false

    /** Frames dropped because this port's inbox was full. */
    val overflowCount = AtomicLong()

    fun send(frame: CanFrame) {
        if (closed) throw CanBusDisconnectedException("port $name closed")
        bus.deliver(this, frame)
    }

    /** Next received frame, waiting up to [timeoutMicros]; null on timeout. */
    fun poll(timeoutMicros: Long): CanFrame? {
        checkUsable()
        val item = if (timeoutMicros <= 0) inbox.poll() else inbox.poll(timeoutMicros, TimeUnit.MICROSECONDS)
        if (item === WAKE) {
            checkUsable()
            return null
        }
        return item as CanFrame?
    }

    fun clear() = inbox.clear()

    internal fun enqueue(frame: CanFrame) {
        if (!inbox.offer(frame)) overflowCount.incrementAndGet()
    }

    internal fun wake() {
        inbox.offer(WAKE)
    }

    private fun checkUsable() {
        if (closed) throw CanBusDisconnectedException("port $name closed")
        if (!bus.connected) throw CanBusDisconnectedException("virtual CAN bus disconnected")
    }

    override fun close() {
        if (closed) return
        closed = true
        bus.detach(this)
        wake()
    }

    private companion object {
        val WAKE = Any()
    }
}
