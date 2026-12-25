package io.github.zawa356.romlogger.core.vehicle.faults

import io.github.zawa356.romlogger.core.vehicle.product.DefinitionFiles
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class FaultEventKind {
    @SerialName("read") READ,
    @SerialName("clear_accepted") CLEAR_ACCEPTED,
    /** Also what remains when the app ended while clearing. */
    @SerialName("clear_unknown") CLEAR_UNKNOWN;

    val isClear: Boolean get() = this != READ
}

/** [ecu]: salted hash of the ECU's identity, never the identity itself; the same text for every OBD-II reading. For a clear, [readout] is what was there before it. */
@Serializable
data class FaultEvent(val atMs: Long, val kind: FaultEventKind, val ecu: String, val synthetic: Boolean, val readout: FaultReadout)

/**
 * Readings and clears on this device, newest last. A file that cannot be read is kept under another name
 * and a new history begins.
 */
class FaultHistory(private val files: DefinitionFiles) {
    private var events: List<FaultEvent>? = null

    @Synchronized
    fun all(): List<FaultEvent> = events ?: load().also { events = it }

    private fun load(): List<FaultEvent> {
        val bytes = try { files.read(FILE) } catch (_: Exception) { null } ?: return emptyList()
        return try { JSON.decodeFromString(bytes.decodeToString()) } catch (_: Exception) {
            runCatching { files.writeAtomically(DAMAGED_FILE, bytes) }
            emptyList()
        }
    }

    /** False when it could not be stored; the history is then unchanged. */
    @Synchronized
    fun add(event: FaultEvent): Boolean = store(all() + event)

    /** The clear stored last turned out as [kind], or was not sent after all (null). */
    @Synchronized
    fun finishClear(kind: FaultEventKind?): Boolean {
        val last = all().lastOrNull()?.takeIf { it.kind.isClear } ?: return false
        return store(all().dropLast(1) + listOfNotNull(kind?.let { last.copy(kind = it) }))
    }

    private fun store(list: List<FaultEvent>): Boolean = try {
        val kept = list.takeLast(MAX_EVENTS)
        files.writeAtomically(FILE, JSON.encodeToString(kept).toByteArray())
        events = kept
        true
    } catch (_: Exception) {
        false
    }

    companion object {
        const val MAX_EVENTS = 100
        const val FILE = "history.json"
        const val DAMAGED_FILE = "history.damaged.json"
        private val JSON = Json { ignoreUnknownKeys = true }

        /** What the latest reading in [events] shows compared with the event before it on the same ECU. */
        fun latest(events: List<FaultEvent>): LatestFaults? {
            val read = events.lastOrNull { it.kind == FaultEventKind.READ } ?: return null
            val same = events.filter { it.ecu == read.ecu && it.synthetic == read.synthetic }
            val before = same.getOrNull(same.lastIndexOf(read) - 1)
            return LatestFaults(read,
                // After a confirmed clear every code is new; without anything to compare none is.
                new = when (before?.kind) { null -> emptySet(); FaultEventKind.CLEAR_ACCEPTED -> read.readout.all; else -> read.readout.all - before.readout.all },
                clearedBefore = before?.takeIf { it.kind.isClear },
                clearedSince = same.last().takeIf { it.kind.isClear })
        }
    }
}

data class LatestFaults(
    val read: FaultEvent,
    val new: Set<String>,
    /** The clear between this reading and the one before. */
    val clearedBefore: FaultEvent?,
    /** The clear after this reading: it has to be read again after ignition off and on. */
    val clearedSince: FaultEvent?,
)
