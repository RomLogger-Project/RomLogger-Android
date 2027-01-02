package io.github.zawa356.romlogger.vehicle

import android.net.Uri
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.vehicle.addon.LearningMissing
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRangesState
import io.github.zawa356.romlogger.core.vehicle.addon.LearningReading
import io.github.zawa356.romlogger.core.vehicle.faults.FaultEvent
import io.github.zawa356.romlogger.core.vehicle.faults.LatestFaults
import io.github.zawa356.romlogger.core.vehicle.product.GaugeHint
import io.github.zawa356.romlogger.core.vehicle.product.ServerDefinitionStatus
import io.github.zawa356.romlogger.j2534.product.MakerSet
import kotlinx.coroutines.flow.StateFlow

/**
 * S6 shared contract (docs/progress/S6-contract.md): the read-only ECU path of the daily
 * product candidate, supplied by a build variant through [io.github.zawa356.romlogger.variant.VariantModules].
 *
 * Standard debug/release and the #63 fieldTest build return null: their normal UI then hides
 * every vehicle section (never shows a function that does not exist). Only the release build
 * type implements it (app/src/product). Nothing here sends anything by itself: [ecuBindings]
 * only builds sources that the session starts.
 */
interface VehicleFeature {
    /** State for the normal meter/settings UI (S6-A renders it, S6-C produces it). */
    val ui: StateFlow<VehicleUi>

    /**
     * Vocabulary of the active definition catalog for measurement profiles and remote plans:
     * every engine ECU item the loaded definition can convert. Null when no catalog is active.
     */
    fun catalog(): ParameterCatalog?

    /** Gauge scale and decimals the definition suggests for an item of [catalog]. */
    fun gauge(parameterId: String): GaugeHint? = null

    /** Expected cycles per second of [ecuIds] without a fixed rate; null when it cannot be estimated. */
    fun expectedHz(ecuIds: List<String>): Double? = null

    /** Fingerprint (sha256 hex) of the active definition catalog, recorded in profile revisions. Null = none. */
    fun definitionFingerprint(): String?

    /**
     * ECU bindings for a run start ([remoteSwitch] false) or an approved remote plan switch
     * (true). Throws [VehicleStartRefused] with a user-facing Japanese message when the ECU
     * cannot be read as requested (no catalog, safety not acknowledged, adapter missing, item
     * not readable, over the limits...). Never clamps or drops requested items silently.
     */
    fun ecuBindings(ecuIds: List<String>, targetHz: Double, remoteSwitch: Boolean): List<SourceBinding>

    /** Owner picked a RomRaider/RomLogger logger definition XML (SAF). Validated, then stored privately. */
    fun importDefinition(uri: Uri)

    /** Owner asks for the definition registered on the Server now, also in place of one picked on the device. */
    fun fetchServerDefinition() {}

    /** One step of taking what the owner registered on the Server: the definition and the data of an add-on (sync cycle, blocks on the network). True = waiting to try again. */
    fun syncServerDefinition(): Boolean = false

    /** Loads the bundled self-made SYNTHETIC definition (demo/CI); always labelled synthetic. */
    fun loadSyntheticDefinition()

    /** Identify the attached adapter only (`ati`/`ata`/`atr 16`), nothing sent to the vehicle. */
    fun checkAdapter()

    /** One-time owner acknowledgement of the read-only vehicle use conditions (persisted, versioned). */
    fun setSafetyAcknowledged(acknowledged: Boolean)

    /** OPENPORT = real adapter (MEASURED); SYNTHETIC_SSM = in-process synthetic SSM ECU (SYNTHETIC). */
    fun setSourceMode(mode: VehicleSourceMode)

    /** Debug mode (persisted, default OFF). Every change puts the source back to OPENPORT; refused during a run. */
    fun setDebugMode(enabled: Boolean) {}

    /** Owner's switch for continuous answers and block reads . Refused while recording. */
    fun setFastReads(enabled: Boolean) {}

    /** Reads the trouble codes of the ECU once. Refused while recording; a recording reads them itself when it starts. */
    fun readFaults() {}

    /**
     * Clears the trouble codes once, only from the button on this device: needs [setRiskyAllowed] and
     * [confirmed], the codes the owner saw; every other condition is checked on the link right before.
     */
    fun clearFaults(confirmed: Set<String>) {}

    /** Owner's switch for operations that change something in the car (persisted, default OFF). No remote way to set it. */
    fun setRiskyAllowed(allowed: Boolean) {}

    /** Reads the learned values of a vehicle with an add-on for them once. Refused while recording, like [readFaults]. */
    fun readLearning() {}

    /** Writes the reading [id] as CSV to [uri], which the owner picked. */
    fun saveLearningCsv(id: String, uri: Uri) {}

    /** Sends unsent learned values of [vehicleId] under its own registration; blocks on the network. True = more to do later. */
    fun sendLearning(vehicleId: String): Boolean = false

    /** An adapter is attached, or its USB permission changed. */
    fun onUsbAttached() {}

    fun onUsbDetached()

    /** rc.7: the Bluetooth permission, the Bluetooth switch or the paired devices may have changed. */
    fun refreshAdapters() {}

    /** rc.7: looks for unpaired adapters for a few seconds (owner's button; never while recording). */
    fun scanBluetooth() {}

    /** rc.7: [key] of [ObdAdapterUi.devices]. Refused while recording, like the next two. */
    fun selectBluetoothDevice(key: String) {}

    fun setBluetoothLink(link: BluetoothLinkChoice) {}

    /** rc.7: manufacturer definition set for the OBD modes; null = generic OBD-II only. */
    fun setMakerSet(id: String?) {}

    /** rc.7: sources and licences of the manufacturer definitions; reads a file of the app. */
    fun definitionSources(): String? = null

    /** Another vehicle of this device is in use now; called while nothing can start and no other change runs. */
    fun onVehicleChanged() {}

    /** Vehicle [id] was removed: deletes its adapter choice and definition. Never the one in use. */
    fun onVehicleRemoved(id: String) {}

    /** The run ended (stop, error, service end): drop per-run link state. Idempotent. */
    fun onRunEnded()

    /**
     * S6-C additive member (contract addition, default no-op): a run start was refused before it
     * began (no definition, preset not mappable, [VehicleStartRefused] from [ecuBindings]...).
     * The implementation shows [message] in [VehicleUi.message]; the service also notifies.
     */
    fun onStartRefused(message: String) {}

    /**
     * S6 review P1-2 additive member: the run of [runGeneration] ([io.github.zawa356.romlogger.core.acquisition.RunSequencer])
     * ended. A late call for an earlier run never revokes a later run's authorization. Default = [onRunEnded].
     */
    fun onRunEnded(runGeneration: Long) = onRunEnded()

    /**
     * S6 review P1-1 additive member: after an approved remote switch that includes ECU items, waits
     * (at most [timeoutMs], [aborted] wins) until the NEW ECU link delivered a value. Null = ready;
     * otherwise a `result_reason` code, and the new ECU link has been stopped (explicit safe state).
     * Default (no vehicle path) = null.
     */
    fun awaitSwitchReady(timeoutMs: Long, aborted: () -> Boolean): String? = null

    /**
     * S13 additive members: going back once to the previous ECU items after [awaitSwitchReady] failed
     * (the failed link is stopped by then). [restoreRefusal]: null = may be opened now, else why not.
     * [restoreBindings]: the one link allowed for it. [awaitRestored]: as [awaitSwitchReady] for that link.
     */
    fun restoreRefusal(failure: String): String? = "not_supported"
    fun restoreBindings(ecuIds: List<String>, targetHz: Double): List<SourceBinding> = throw VehicleStartRefused(tr("復帰に対応していません"))
    fun awaitRestored(timeoutMs: Long, aborted: () -> Boolean): String? = null
    fun switchEvidence(): kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap())

    /**
     * S8 additive member: facts of the vehicle path for the connection details screen. Passive: looks
     * only at the attached device list, the permission flag and in-memory state; opens nothing, asks
     * for nothing, sends nothing. Callable once a second, off the main thread. Null = no vehicle path.
     */
    fun diagnosticFacts(): io.github.zawa356.romlogger.core.diagnostics.VehicleDiagFacts? = null

    /**
     * S11 additive member: the product items this device can measure, for the Server's capability
     * snapshot of [registrationKey]. Uses the loaded definition and what this registration's runs saw on
     * the ECU; opens and asks nothing. Null = nothing to report (no usable definition).
     */
    fun capabilityView(registrationKey: String): io.github.zawa356.romlogger.core.capability.CapabilityView? = null
}

/** What the ECU values are read with. The names are stored: never rename them. */
enum class VehicleSourceMode {
    /** OpenPort over K-line with the owner's definition XML; the default. */
    OPENPORT,
    /** Debug mode only. */
    SYNTHETIC_SSM,
    /** rc.7: ELM327-type Bluetooth adapter, OBD-II. */
    ELM327_BLUETOOTH,
    /** rc.7: OpenPort over CAN, OBD-II. */
    OPENPORT_CAN;

    /** Reads OBD-II (and an optional manufacturer set) without a definition XML. */
    val obd: Boolean get() = this == ELM327_BLUETOOTH || this == OPENPORT_CAN

    /** The adapter is the USB one: its attach may start a run and its detach ends the link. */
    val usesUsb: Boolean get() = this == OPENPORT || this == OPENPORT_CAN

    companion object {
        /** The mode to use for a [stored] name: anything unknown is OPENPORT, the synthetic one needs [debug]. */
        fun of(stored: String?, debug: Boolean): VehicleSourceMode {
            val m = entries.firstOrNull { it.name == stored } ?: OPENPORT
            return if (m == SYNTHETIC_SSM && !debug) OPENPORT else m
        }
    }
}

/** Start/switch refusal with a message for the user (Japanese, no addresses / ROM IDs). */
class VehicleStartRefused(val userMessage: String) : IllegalStateException(userMessage)

/** Support state of one selectable ECU parameter, as the user should see it. */
enum class ParamSupportUi {
    /** Mapped from the definition and readable by this build; not yet seen on a real ECU. */
    CANDIDATE,
    /** Read and decoded at least once from real hardware in this install. */
    VERIFIED,
    NOT_IN_DEFINITION,
    CONVERSION_UNSUPPORTED,
    /** ECU-specific item: no address for the connected ECU ID, or ECU ID not known yet. */
    ECU_ID_MISMATCH,
    /** ECU init capability bit says not supported. */
    NOT_SUPPORTED_BY_ECU,
    COMMUNICATION_FAILED,
    /** It answers, but with a cell that is not in use or a value that cannot be converted. */
    NO_USABLE_VALUE,
}

data class VehicleParamUi(
    val parameterId: String,
    val name: String,
    val unit: String,
    /** True for an `<ecuparam>` (ECU-specific address) item. */
    val ecuSpecific: Boolean,
    val support: ParamSupportUi,
    val detail: String? = null,
    /** "計算" or "スイッチ"; null = a plain value. */
    val kindLabel: String? = null,
    /** Whether the vehicle's ECU can deliver it; null = no ECU was connected with this definition yet. */
    val onThisEcu: Boolean? = null,
    /** How many addresses are read for it (the more, the slower); null = known only with the ECU. */
    val addresses: Int? = null,
)

data class DefinitionUi(
    val fileLabel: String,
    val version: String?,
    /** Last 12 hex chars of the sha256 fingerprint. */
    val fingerprintShort: String,
    val importedAtMs: Long,
    val totalParameters: Int,
    val mappedParameters: Int,
    val skippedEntries: Int,
    val synthetic: Boolean,
)

/** How to reach the Bluetooth adapter. AUTO: Classic when it is paired as such, otherwise BLE. */
enum class BluetoothLinkChoice { AUTO, CLASSIC, BLE }

/** [key] names the device for this process only; the address never reaches the UI. */
data class BluetoothDeviceUi(val key: String, val name: String, val paired: Boolean) {
    override fun toString(): String = "BluetoothDeviceUi(paired=$paired)" // names are never logged
}

/** rc.7: choices of the OBD modes. */
data class ObdAdapterUi(
    /** Paired devices first, then what the last scan found. */
    val devices: List<BluetoothDeviceUi> = emptyList(),
    val selectedKey: String? = null,
    val link: BluetoothLinkChoice = BluetoothLinkChoice.AUTO,
    val permissionMissing: Boolean = false,
    val bluetoothOff: Boolean = false,
    val scanning: Boolean = false,
    val makerSets: List<MakerSet> = emptyList(),
    val makerSetId: String? = null,
)

/** Trouble codes read the way of the current mode: Subaru's own over K-line, the standard ones over OBD-II. */
data class FaultUi(
    /** The definition has trouble codes for the ECU, or the OBD mode can ask for them. */
    val readable: Boolean = false,
    val latest: LatestFaults? = null,
    /** Newest first. */
    val history: List<FaultEvent> = emptyList(),
    val working: Boolean = false,
    /** Why the last action did not work, or what to do next. */
    val message: String? = null,
    val riskyAllowed: Boolean = false,
)

/** Why a part of a reading is not there. */
fun learningMissingText(reason: LearningMissing): String = when (reason) {
    LearningMissing.ROM_MISMATCH -> tr("登録された ROM ID が、つないだ ECU と違います。Web の登録を確かめてください")
    LearningMissing.NOT_IN_DEFINITION -> tr("この定義XMLには、この ECU の番地がありません")
    LearningMissing.NO_ANSWER -> tr("ECU から応答がありませんでした")
    LearningMissing.IMPLAUSIBLE -> tr("学習値としてありえない値だったため、表示しません")
}

/** Learned values of the ECU, only for a vehicle with an add-on for them. */
data class LearningUi(
    /** Japanese name of the add-on, translated when shown; null = this vehicle has none: nothing of it is shown. */
    val addonName: String? = null,
    /** The definition has the items. */
    val readable: Boolean = false,
    /** Newest first. */
    val readings: List<LearningReading> = emptyList(),
    /** By reading ID: cells (row, column) that differ from the reading before. */
    val changed: Map<String, Set<Pair<Int, Int>>> = emptyMap(),
    /** IDs of the readings whose table may come from a wrong address. */
    val unconfirmed: Set<String> = emptySet(),
    val registration: LearningRangesState = LearningRangesState.UNCHECKED,
    val working: Boolean = false,
    val message: String? = null,
)

data class VehicleUi(
    val mode: VehicleSourceMode = VehicleSourceMode.OPENPORT,
    /** Owner's debug switch (default OFF): only then the synthetic source and definition are offered and used. */
    val debugMode: Boolean = false,
    /** Continuous answers and block reads are used where they work. */
    val fastReads: Boolean = true,
    /** Adapter identification line, e.g. "OpenPort 2.0 / FW 1.17 / 12.6 V", or a reason. */
    val adapterLine: String = tr("未確認"),
    val adapterOk: Boolean = false,
    val definition: DefinitionUi? = null,
    /** Last import failure (old catalog kept). */
    val definitionError: String? = null,
    /** The definition registered on the Server: how far this device is with taking it. */
    val serverDefinition: ServerDefinitionStatus = ServerDefinitionStatus(),
    val safetyAcknowledged: Boolean = false,
    val params: List<VehicleParamUi> = emptyList(),
    /** Expected cycles per second of the measurement presets without a fixed rate (by profile ID), from their addresses. */
    val expectedHz: Map<String, Double> = emptyMap(),
    /** ECU link during a run: "停止中" / "接続中" / "読取中" / "再接続 1/3" / error text. */
    val linkLine: String = tr("停止中"),
    /** Missing readiness items for a vehicle start (empty = ready). */
    val startBlockers: List<String> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    val obd: ObdAdapterUi = ObdAdapterUi(),
    val faults: FaultUi = FaultUi(),
    val learning: LearningUi = LearningUi(),
)
