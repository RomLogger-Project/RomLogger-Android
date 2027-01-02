package io.github.zawa356.romlogger.core.vehicle.addon

import io.github.zawa356.romlogger.core.definitions.LoggerDefinition
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinder
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.product.ProductSsmVocabulary
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol

/**
 * Reads the learned values with the ordinary single read request (0xA8), on a link whose ECU was identified.
 * Written from learning_values_v1, not from RomRaider's source.
 */
class LearningReader private constructor(private val definition: LoggerDefinition, private val layout: LearningLayout) {

    /** Null = [active] said no between two requests; nothing of it is used then. */
    fun read(reader: SsmReader, ranges: LearningRanges, active: () -> Boolean = { true }): LearningValues? {
        val init = reader.lastInit ?: return LearningValues(null, emptyList(), null, LearningMissing.NO_ANSWER, null, LearningMissing.NO_ANSWER)
        // Ranges of another ECU say nothing about this one.
        val own = ranges.takeIf { it.romId == init.romIdHex() }
        val (info, airFuel, airFuelMissing) = readItems(reader, init, own)
        if (!active()) return null
        val knock = (if (own == null) Table.Missing(LearningMissing.ROM_MISMATCH) else readTable(reader, init, own, active)) ?: return null
        return LearningValues(own?.revision, info, airFuel, airFuelMissing, (knock as? Table.Read)?.table, (knock as? Table.Missing)?.reason)
    }

    private fun readItems(reader: SsmReader, init: SsmInitResponse, ranges: LearningRanges?): Triple<List<LearningInfo>, AirFuelLearning?, LearningMissing?> {
        val bound = SsmDefinitionBinder.bind(definition, layout.airFuelBanks.flatten() + layout.info, init = init).addresses
        val polled = if (bound.isEmpty()) null else reader.poll(reader.plan(bound.values.toList()))
        val values = polled?.values.orEmpty().associate { it.parameterId to it.value }
        val info = layout.info.mapNotNull { id ->
            definition.find(SSM, id)?.let { LearningInfo(id, ProductSsmVocabulary.baseName(it.name), it.primaryUnit, values[id]) }
        }
        val banks = layout.airFuelBanks.mapIndexedNotNull { i, ids ->
            AirFuelBank(i + 1, ids.map { id -> values[id]?.takeIf { it in AIR_FUEL_LIMITS } }).takeIf { b -> b.values.any { it != null } }
        }
        val ids = layout.airFuelBanks.flatten().filter { it in bound }
        val missing = when {
            banks.isNotEmpty() -> null
            ids.isEmpty() -> LearningMissing.NOT_IN_DEFINITION
            polled!!.missing.filter { it.parameterId in ids }.let { m -> m.size == ids.size && m.none { it.reason == SsmMissingReasons.DECODE_FAILED } } -> LearningMissing.NO_ANSWER
            else -> LearningMissing.IMPLAUSIBLE
        }
        return Triple(info, if (banks.isEmpty()) null else AirFuelLearning(ranges?.airflow, banks), missing)
    }

    private sealed interface Table {
        class Read(val table: KnockTable) : Table
        class Missing(val reason: LearningMissing) : Table
    }

    private fun readTable(reader: SsmReader, init: SsmInitResponse, ranges: LearningRanges, active: () -> Boolean): Table? {
        val t = layout.knockTable
        val start = addressOf(t.startItem, init)
        val first = start ?: addressOf(t.anchorItem, init)?.let { it + t.estimatedOffset }
        val decode = conversionOf(if (start != null) t.startItem else t.valueItem)
        if (first == null || decode == null) return Table.Missing(LearningMissing.NOT_IN_DEFINITION)
        val rows = ranges.rpm.size + 1
        val columns = ranges.load.size + 1
        val cells = List(rows * columns) { first + it * t.cellStride }
        // Below is the ROM, which is never read: checked for the whole table before the first request.
        if (cells.first() < t.ramStart || cells.last() + CELL_BYTES - 1 > SsmProtocol.MAX_ADDRESS) return Table.Missing(LearningMissing.NOT_IN_DEFINITION)
        val values = ArrayList<Double>(cells.size)
        // A cell is never split over two requests: its bytes could then be of different moments.
        for (part in cells.chunked(SsmProtocol.ADDRESSES_PER_REQUEST / CELL_BYTES)) {
            if (!active()) return null
            val bytes = when (val r = reader.readBytes(part.flatMap { a -> List(CELL_BYTES) { a + it } })) {
                is SsmOutcome.Failed -> return Table.Missing(LearningMissing.NO_ANSWER)
                is SsmOutcome.Ok -> r.value
            }
            part.indices.forEach { i ->
                // One impossible value means a wrong address: then none of the others is shown either.
                values += decode(bytes.copyOfRange(i * CELL_BYTES, (i + 1) * CELL_BYTES))?.takeIf { it in KNOCK_LIMITS }
                    ?: return Table.Missing(LearningMissing.IMPLAUSIBLE)
            }
        }
        return Table.Read(KnockTable(if (start != null) AddressSource.DEFINITION else AddressSource.ESTIMATED, ranges.rpm, ranges.load, values.chunked(columns)))
    }

    private fun addressOf(id: String, init: SsmInitResponse): Int? =
        SsmDefinitionBinder.bind(definition, listOf(id), init = init).addresses[id]?.addresses?.first()

    /** The conversion is the same for every ECU, so it is taken with the addresses of any. */
    private fun conversionOf(id: String): ((ByteArray) -> Double?)? {
        val ecu = definition.find(SSM, id)?.ecuAddresses?.keys?.firstOrNull() ?: return null
        val bound: SsmParameterAddress? = SsmDefinitionBinder.bind(definition, listOf(id), ecuId = ecu).addresses[id]
        return bound?.takeIf { it.byteLength == CELL_BYTES }?.decode
    }

    companion object {
        private const val SSM = SsmDefinitionBinder.PROTOCOL_SSM
        private const val CELL_BYTES = 4
        /** Limits of the Server, which refuses anything beyond for good. */
        private val AIR_FUEL_LIMITS = -100.0..100.0
        private val KNOCK_LIMITS = -40.0..40.0

        /** Null when [definition] has none of the learned values of [layout]. */
        fun of(definition: LoggerDefinition, layout: LearningLayout): LearningReader? =
            LearningReader(definition, layout).takeIf {
                (layout.airFuelBanks.flatten() + layout.knockTable.startItem + layout.knockTable.valueItem).any { id -> definition.find(SSM, id) != null }
            }
    }
}
