package io.github.zawa356.romlogger.core.vehicle.addon

import io.github.zawa356.romlogger.core.vehicle.product.DefinitionFiles
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What the owner registered on the Server for a vehicle with a [VehicleAddon]: which ECU it has and the borders
 * between the ranges of its learned values (learning_values_v1 §4). N borders make N + 1 ranges. [romId] is compared on the device only and never
 * logged or sent.
 */
@Serializable
data class LearningRanges(
    /** Null only for the synthetic ECU. */
    val revision: String? = null,
    /** [VehicleAddon.id]. */
    @SerialName("addon_id") val addonId: String? = null,
    @SerialName("rom_id") val romId: String,
    @SerialName("af_airflow") val airflow: List<Double>,
    val load: List<Double>,
    val rpm: List<Double>,
    /** The owner compared the table with the car: its estimated address is right. */
    @SerialName("flkc_address_confirmed") val addressConfirmed: Boolean = false,
) {
    val valid: Boolean get() = (revision == null || SHA.matches(revision)) && ROM.matches(romId) &&
        airflow.size == AIRFLOW_BORDERS && airflow.ascendTo(1000.0) &&
        load.size in 1..MAX_BORDERS && load.ascendTo(20.0) && rpm.size in 1..MAX_BORDERS && rpm.ascendTo(20_000.0)

    override fun toString(): String = "LearningRanges(revision=$revision)" // no identity of the ECU in logs

    companion object {
        const val AIRFLOW_BORDERS = 3
        /** 8 x 8 cells: the largest table in use. */
        const val MAX_BORDERS = 7
        private val SHA = Regex("^[0-9a-f]{64}$")
        private val ROM = Regex("^[0-9A-F]{10}$")
        private fun List<Double>.ascendTo(max: Double) = all { it.isFinite() && it > 0 && it <= max } && zipWithNext().all { (a, b) -> a < b }
    }
}

/** The ranges of one vehicle on this device. */
class LearningRangesStore(private val files: DefinitionFiles) {
    fun load(): LearningRanges? = try {
        files.read(FILE)?.let { JSON.decodeFromString<LearningRanges>(it.decodeToString()) }?.takeIf { it.valid }
    } catch (_: Exception) {
        null
    }

    /** Null deletes them. False when it could not be stored. */
    fun save(ranges: LearningRanges?): Boolean = try {
        if (ranges == null) files.delete(FILE) else files.writeAtomically(FILE, JSON.encodeToString(ranges).toByteArray())
        true
    } catch (_: Exception) {
        false
    }

    private companion object {
        const val FILE = "ranges.json"
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
