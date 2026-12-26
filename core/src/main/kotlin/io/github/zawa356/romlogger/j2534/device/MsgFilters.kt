package io.github.zawa356.romlogger.j2534.device

import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.PassThruMsg

/** One installed filter; mask/pattern are copies taken at start time. */
internal class MsgFilter(val id: Int, val type: Int, mask: ByteArray, pattern: ByteArray) {
    private val m = mask.copyOf()
    private val p = pattern.copyOf()

    /** True when the first mask.size data bytes of [data] match pattern under mask. */
    fun matches(data: ByteArray): Boolean {
        if (data.size < m.size) return false
        for (i in m.indices) if ((data[i].toInt() and m[i].toInt()) != (p[i].toInt() and m[i].toInt())) return false
        return true
    }
}

/**
 * J2534 receive filtering for one channel:
 * - no pass filter (and no flow-control filter) installed → nothing is received;
 * - a message is received when at least one pass (or flow-control) filter matches and
 *   no block filter matches (block wins).
 * Flow-control filters behave as pass filters for the device's own check (an ISO15765
 * channel needs no pass filter); segmentation and flow-control frames belong to the
 * backend. ISO15765 TX_MSG_TYPE messages (echo, TX_INDICATION) bypass this check in
 * [PassThruDevice].
 */
internal class MsgFilters {
    private val filters = LinkedHashMap<Int, MsgFilter>()

    val all: Collection<MsgFilter> get() = filters.values

    fun count(type: Int): Int = filters.values.count { it.type == type }

    fun countPassBlock(): Int = filters.values.count { it.type != J2534Filter.FLOW_CONTROL_FILTER }

    fun add(f: MsgFilter) { filters[f.id] = f }

    fun remove(id: Int): MsgFilter? = filters.remove(id)

    fun clear(): List<MsgFilter> = filters.values.toList().also { filters.clear() }

    fun accepts(msg: PassThruMsg): Boolean {
        var pass = false
        for (f in filters.values) {
            if (!f.matches(msg.data)) continue
            if (f.type == J2534Filter.BLOCK_FILTER) return false
            pass = true
        }
        return pass
    }
}
