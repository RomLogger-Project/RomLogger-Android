package io.github.zawa356.romlogger.j2534.legacy

import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException

/*
 * SYNTHETIC control units, written from docs/research/j2534-compat/legacy-japan.md. They show
 * that both sides follow that text, not that a real unit does.
 */

/** A link straight into a unit that handles one byte at a time. A read that finds nothing times out at once. */
abstract class VirtualUnit : ByteStreamLink {
    final override val kind = "virtual"
    val written = mutableListOf<Int>()
    protected val rx = ArrayDeque<Int>()
    var unplugged = false

    /** Request byte as it reaches the unit; null loses it. */
    var onLine: (Int) -> Int? = { it }

    /** What the unit sends for one byte or frame. */
    var reply: (List<Int>) -> List<Int> = { it }

    protected abstract fun receive(byte: Int)
    protected open fun idle() {}
    fun noise(vararg b: Int) { rx += b.toList() }

    override fun write(bytes: ByteArray) {
        if (unplugged) throw IOException("unplugged")
        bytes.unsigned().forEach { b -> written += b; onLine(b)?.let(::receive) }
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        if (unplugged) throw IOException("unplugged")
        if (rx.isEmpty()) idle()
        // Never more than 3 at once: pieces of any size are part of the link contract.
        var n = 0
        while (n < minOf(buffer.size, 3) && rx.isNotEmpty()) buffer[n++] = rx.removeFirst().toByte()
        return n
    }

    override fun close() { unplugged = true }
}

class VirtualConsultEcu(val registers: MutableMap<Int, Int>) : VirtualUnit() {
    private val recent = ArrayDeque<Int>()
    private val selected = mutableListOf<Int>()
    private var initialised = false
    private var argumentNext = false
    var streaming = false
    var frame: (List<Int>) -> List<Int> = { it }

    /** Commands other than the four that the client may use. Must stay empty. */
    val foreign = mutableListOf<Int>()

    override fun receive(byte: Int) {
        recent += byte
        if (recent.size > 3) recent.removeFirst()
        val answer = when {
            argumentNext -> {
                argumentNext = false
                if (byte in registers) { selected += byte; listOf(byte) } else listOf(0xFE)
            }
            recent.toList() == ConsultAllowlist.INIT -> { initialised = true; selected.clear(); listOf(0x10) }
            byte == 0xFF || byte == 0xEF && !initialised -> emptyList()
            !initialised && !streaming -> emptyList()
            byte == 0x30 -> { val was = streaming; streaming = false; selected.clear(); if (was) listOf(0xCF) else listOf(0xFE) }
            byte == 0x5A -> { argumentNext = true; listOf(0xA5) }
            byte == 0xF0 -> { streaming = selected.isNotEmpty(); if (streaming) emptyList() else listOf(0xFE) }
            else -> { foreign += byte; listOf(byte xor 0xFF) }
        }
        rx += reply(answer)
    }

    override fun idle() {
        if (streaming) rx += frame(listOf(0xFF, selected.size) + selected.map { registers.getValue(it) })
    }
}

class VirtualMutEcu(val values: MutableMap<Int, Int>) : VirtualUnit() {
    init { rx += listOf(0xC0, 0x55, 0xEF, 0x85) }

    override fun receive(byte: Int) { rx += reply(listOf(byte) + listOfNotNull(values[byte])) }
}

class VirtualSdlEcu(val memory: MutableMap<Int, Int>) : VirtualUnit() {
    private val frame = mutableListOf<Int>()

    override fun receive(byte: Int) {
        frame += byte
        if (frame.size < 2 || frame.size < frame[1]) return
        val good = frame.sum() and 0xFF == 0 && frame[0] == 0x13
        val answer = if (good) sdlFrame(0x13, frame.subList(2, frame.size - 1).map { memory[it] ?: 0 }) else emptyList()
        rx += reply(frame + answer)
        frame.clear()
    }
}
