package io.github.zawa356.romlogger.core.vehicle.addon

import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionFiles
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale

@Serializable
enum class LearningMissing {
    /** The registered ranges belong to another ECU. */
    @SerialName("rom_mismatch") ROM_MISMATCH,
    @SerialName("not_in_definition") NOT_IN_DEFINITION,
    @SerialName("no_answer") NO_ANSWER,
    /** What came cannot be learned values. */
    @SerialName("implausible") IMPLAUSIBLE,
}

@Serializable
enum class LearningTrigger { @SerialName("run_start") RUN_START, @SerialName("manual") MANUAL }

@Serializable
enum class AddressSource {
    @SerialName("definition") DEFINITION,
    /** Calculated from another item: may be wrong, and a wrong address full of zeros looks like "no knock". */
    @SerialName("estimated") ESTIMATED,
}

/** [value] null = not read, never 0. */
@Serializable
data class LearningInfo(val id: String, val name: String, val unit: String, val value: Double?)

/** [values]: ranges A to D; null = not read or impossible. */
@Serializable
data class AirFuelBank(val bank: Int, val values: List<Double?>)

/** [airflow]: the borders between A to D; null = unknown for this ECU. */
@Serializable
data class AirFuelLearning(val airflow: List<Double>?, val banks: List<AirFuelBank>, val unit: String = "%")

/** [values]: one row per range of [rpm], one column per range of [load]. Complete or not there at all. */
@Serializable
data class KnockTable(
    @SerialName("address_source") val addressSource: AddressSource,
    val rpm: List<Double>,
    val load: List<Double>,
    val values: List<List<Double>>,
    val unit: String = "degrees",
) {
    val lowest: Double get() = values.minOf { it.min() }
}

/** What one reading gave; a part that is null has its reason in `...Missing`. */
@Serializable
data class LearningValues(
    @SerialName("ranges_revision") val rangesRevision: String?,
    val info: List<LearningInfo>,
    @SerialName("af_learning") val airFuel: AirFuelLearning?,
    @SerialName("af_missing") val airFuelMissing: LearningMissing?,
    @SerialName("flkc") val knock: KnockTable?,
    @SerialName("flkc_missing") val knockMissing: LearningMissing?,
) {
    val empty: Boolean get() = airFuel == null && knock == null
}

/** How the Server answered; a reading without an answer is sent again. */
@Serializable
enum class LearningSent { @SerialName("sent") SENT, @SerialName("refused") REFUSED }

/** [id] names the reading for the Server. [ecu]: salted hash, never the ECU's identity itself. */
@Serializable
data class LearningReading(
    val id: String,
    @SerialName("captured_at_ms") val atMs: Long,
    @SerialName("addon_id") val addonId: String,
    val synthetic: Boolean,
    val trigger: LearningTrigger,
    @SerialName("run_id") val runId: String?,
    val ecu: String,
    val values: LearningValues,
    /** [ConnectionScope.registrationKey] at the time of the reading; null = the vehicle was not registered: never sent. */
    val registration: String? = null,
    val sent: LearningSent? = null,
) {
    val pending: Boolean get() = registration != null && sent == null

    /** The table may come from a wrong address: say so wherever it is shown. */
    fun addressUnconfirmed(ranges: LearningRanges?): Boolean = values.knock?.addressSource == AddressSource.ESTIMATED &&
        !(ranges != null && ranges.addressConfirmed && ranges.revision != null && ranges.revision == values.rangesRevision)

    /** Row and column of the cells that differ from [before]. */
    fun changedSince(before: LearningReading?): Set<Pair<Int, Int>> {
        val now = values.knock?.values ?: return emptySet()
        val old = before?.values?.knock?.values ?: return emptySet()
        return now.flatMapIndexed { r, row -> row.indices.filter { old[r][it] != row[it] }.map { r to it } }.toSet()
    }
}

/** Readings of one vehicle on this device, newest last. A file that cannot be read is kept under another name. */
class LearningHistory(private val files: DefinitionFiles) {
    private var readings: List<LearningReading>? = null
    private var closed = false

    @Synchronized
    fun all(): List<LearningReading> = readings ?: load().also { readings = it }

    private fun load(): List<LearningReading> {
        val bytes = try { files.read(FILE) } catch (_: Exception) { null } ?: return emptyList()
        return try { JSON.decodeFromString(bytes.decodeToString()) } catch (_: Exception) {
            runCatching { files.writeAtomically(DAMAGED_FILE, bytes) }
            emptyList()
        }
    }

    /** False when it could not be stored; the history is then unchanged. */
    @Synchronized
    fun add(reading: LearningReading): Boolean = store((all() + reading).takeLast(MAX_READINGS))

    /** True also when the reading is no longer there. */
    @Synchronized
    fun mark(id: String, sent: LearningSent): Boolean = store(all().map { if (it.id == id) it.copy(sent = sent) else it })

    /** The vehicle was removed: a late end of something still running writes nothing anymore. */
    @Synchronized
    fun close() { closed = true }

    private fun store(kept: List<LearningReading>): Boolean = try {
        if (closed) false else {
            files.writeAtomically(FILE, JSON.encodeToString(kept).toByteArray())
            readings = kept
            true
        }
    } catch (_: Exception) {
        false
    }

    /** The reading [r] is compared with: the one before it that has a table of the same add-on, ECU and ranges. */
    fun before(r: LearningReading): LearningReading? = all().takeWhile { it.id != r.id }.lastOrNull {
        it.synthetic == r.synthetic && it.addonId == r.addonId && it.ecu == r.ecu && it.values.knock != null && it.values.rangesRevision == r.values.rangesRevision &&
            it.values.knock.rpm == r.values.knock?.rpm && it.values.knock.load == r.values.knock.load
    }

    companion object {
        const val MAX_READINGS = 100
        const val FILE = "readings.json"
        const val DAMAGED_FILE = "readings.damaged.json"
        private val JSON = Json { ignoreUnknownKeys = true }
    }
}

/** How borders are written as ranges, like RomRaider: "0.00 - 0.99", "1.00 - 1.49", "1.50+". */
object RangeText {
    fun decimals(borders: List<Double>): List<String> = of(borders, 0.01) { "%.2f".format(Locale.ROOT, it) }
    fun whole(borders: List<Double>): List<String> = of(borders, 1.0) { "%.0f".format(Locale.ROOT, it) }

    private fun of(borders: List<Double>, step: Double, text: (Double) -> String): List<String> =
        (listOf(0.0) + borders).zipWithNext { a, b -> text(a) + " - " + text(b - step) } + (text(borders.last()) + "+")
}

/**
 * The layout RomRaider's "Learning Table Values" saves. The identity of the ECU is not stored on the device
 * and stays blank. Parts that were not read are left out.
 */
object LearningCsv {
    /** Always all of these in this order; one that was not read has an empty cell. */
    private val INFO = listOf("E31" to "IAM", "P2" to "ECT", "P11" to "IAT", "P17" to "Battery", "P24" to "ATM",
        "P66" to "A/F #3", "P118" to "A/F #4", "P115" to "TPS VDC", "P153" to "Lrn Timing")

    fun of(r: LearningReading): String = buildString {
        fun line(cells: List<String>) { cells.forEach { append(it).append(',') }; append("\r\n") }
        fun fixed(v: Double, digits: Int) = "%.${digits}f".format(Locale.ROOT, v)
        append("Learning Table Values\r\n")
        line(listOf("CAL ID", "ECU ID", "Description") + INFO.map { it.second })
        line(listOf("", "", "") + INFO.map { (id, _) ->
            val i = r.values.info.firstOrNull { it.id == id }
            i?.value?.let { if (id == "E31") fixed(it, 3) else fixed(it, 2) + " " + i.unit }.orEmpty()
        })
        r.values.airFuel?.let { af ->
            append("\r\nA/F Learning (Stored)\r\n")
            line(listOf(" ") + (af.airflow?.let(RangeText::decimals) ?: listOf("A", "B", "C", "D")))
            for (b in af.banks) line(listOf("#${b.bank}") + b.values.map { v -> v?.let { fixed(it, 2) + " %" }.orEmpty() })
        }
        r.values.knock?.let { t ->
            append("\r\nFine Learning Knock Correction (° of correction)\r\n")
            line(listOf(" ") + RangeText.decimals(t.load))
            RangeText.whole(t.rpm).forEachIndexed { i, name -> line(listOf(name) + t.values[i].map { it.toFloat().toString() }) }
        }
    }
}
