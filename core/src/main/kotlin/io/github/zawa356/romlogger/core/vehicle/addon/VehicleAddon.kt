package io.github.zawa356.romlogger.core.vehicle.addon

/**
 * Functions for one vehicle model. A vehicle has them once the owner has registered the data for it on the
 * Server ([LearningRanges]); there is no switch on the device. Everything that depends on the model is data
 * here; the code that reads, checks, stores and shows it is the same for all models.
 *
 * Another model: add an entry to [VehicleAddons.all]. Another kind of function: add a nullable field like
 * [learning] and the code for it; models without it do not show it.
 */
class VehicleAddon(
    /** Named by the Server and stored on the device: never rename it. */
    val id: String,
    /** Japanese, translated when shown. */
    val name: String,
    /** Learned values of the ECU; null = this model has no such function. */
    val learning: LearningLayout? = null,
)

/**
 * Where the learned values are, as IDs of the owner's logger definition: it has the addresses and
 * conversions, chosen by the connected ECU.
 */
class LearningLayout(
    /** Per bank the items of the airflow ranges A to D. A bank the definition does not have for the ECU is left out. */
    val airFuelBanks: List<List<String>>,
    /** Values read along with them, in the order shown. */
    val info: List<String>,
    val knockTable: KnockTableLayout,
)

/** The learned knock correction by engine speed (rows) and load (columns), one number per cell. */
class KnockTableLayout(
    /** Item whose address is the first cell, where the definition has it. */
    val startItem: String,
    /** Otherwise the first cell is ESTIMATED to be [estimatedOffset] after this item. */
    val anchorItem: String,
    val estimatedOffset: Int,
    /** Item with the conversion of a cell when it is not [startItem]. */
    val valueItem: String,
    /** Distance between two cells; the value is their first four bytes. */
    val cellStride: Int,
    /** The ECU's RAM starts here. A table reaching below it is never read. */
    val ramStart: Int,
)

object VehicleAddons {
    val LEGACY_4 = VehicleAddon(
        id = "subaru_legacy_bl_bp",
        name = "4代目レガシィ（BL/BP）",
        learning = LearningLayout(
            airFuelBanks = listOf(listOf("E44", "E45", "E46", "E47"), listOf("E62", "E63", "E64", "E65")),
            info = listOf("E31", "P2", "P11", "P17", "P24", "P66", "P118", "P115", "P153"),
            knockTable = KnockTableLayout(startItem = "E173", anchorItem = "E31", estimatedOffset = 0x14, valueItem = "E41",
                cellStride = 8, ramStart = 0xFF0000),
        ),
    )

    val all: List<VehicleAddon> = listOf(LEGACY_4)

    /** Null = not known to this version of the app. */
    fun find(id: String?): VehicleAddon? = all.firstOrNull { it.id == id }
}
