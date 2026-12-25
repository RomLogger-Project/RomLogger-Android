package io.github.zawa356.romlogger.j2534.maker

import io.github.zawa356.romlogger.j2534.measure.DataOrigin
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol
import io.github.zawa356.romlogger.j2534.obd.Obd2CanIds
import io.github.zawa356.romlogger.j2534.vehicle.DecoderRef
import io.github.zawa356.romlogger.j2534.vehicle.ParameterDefinition
import io.github.zawa356.romlogger.j2534.vehicle.ReviewedAllowlist
import io.github.zawa356.romlogger.j2534.vehicle.SupportBasis
import io.github.zawa356.romlogger.j2534.vehicle.VehicleDefinition
import io.github.zawa356.romlogger.j2534.vehicle.VehicleDefinitions

/**
 * Manufacturer specific live-data definitions (UDS 0x22 / KWP2000 0x21) loaded from text
 * files (Issue #50, sprint 3). Data only: loading a definition sends nothing and permits
 * nothing. The file format is described in docs/research/j2534-compat/manufacturer-data.md.
 *
 * Nothing shipped here was tried on a vehicle by this project. [DefinitionConfidence] says
 * what an entry rests on and travels with every sample.
 */

/** The two read services this package knows. No other service has a representation here. */
enum class ReadService(val sid: Int, val identifierBytes: Int) {
    /** KWP2000 readDataByLocalIdentifier: one-byte identifier, answer `61 id data…`. */
    LOCAL_ID(0x21, 1),

    /** UDS ReadDataByIdentifier: two-byte identifier, answer `62 hi lo data…`. */
    DATA_ID(0x22, 2);

    val positiveSid: Int get() = sid + 0x40
}

/** One control unit of a definition: where to ask and where the answer comes from. */
data class ManufacturerEcu(
    val name: String,
    val requestId: Int,
    val responseId: Int,
    /** Most identifiers per 0x22 request; 1 unless a source says that several are safe. */
    val maxIdentifiers: Int,
    val note: String,
    /**
     * Extended addressing (BMW): all requests share one id and carry this unit address as first data
     * byte; the unit answers on its own id with the tester address first. Null = the id says it all.
     */
    val target: Int? = null,
) {
    val extended: Boolean get() = requestId > 0x7FF

    /** Transport addressing. The functional id is set to the physical one: this package never broadcasts. */
    fun canIds(): Obd2CanIds = Obd2CanIds(requestId, responseId, requestId, extended)
}

/** One record (identifier) of one ECU; several parameters may be fields of the same record. */
data class RecordRef(val ecu: ManufacturerEcu, val service: ReadService, val identifier: Int) {
    override fun toString(): String = "%s %02X %0${service.identifierBytes * 2}X".format(ecu.name, service.sid, identifier)
}

/** A public source, cited by the entries of its file. */
data class DefinitionSource(val id: String, val url: String, val licence: String)

/** What a person recorded when an entry was compared with a reference on a vehicle. */
data class VehicleVerification(val parameter: String, val date: String, val vehicle: String, val method: String)

/** One loggable field with the facts the generic [ParameterDefinition] has no place for. */
class ManufacturerParameter(
    val definition: ParameterDefinition,
    val record: RecordRef,
    val decoder: DecoderRef.RecordSlice,
    /** Physically plausible values. Anything outside is reported as missing, never clamped. */
    val plausible: ClosedFloatingPointRange<Double>,
    val sources: List<DefinitionSource>,
    val note: String,
) {
    val id: String get() = definition.id
    val key: ParameterKey = definition.key()
}

/** All parameters for one maker/model/engine scope. */
class ManufacturerDefinition(
    val id: String,
    val make: String,
    /** Model, engine and years the sources speak of. Other vehicles are out of scope. */
    val scope: String,
    val note: String,
    val synthetic: Boolean,
    val ecus: List<ManufacturerEcu>,
    val parameters: List<ManufacturerParameter>,
    val verifications: List<VehicleVerification>,
) {
    /** The same data in the generic definition model, so that its validation and send rule apply. */
    val vehicleDefinition = VehicleDefinition("$make: $scope", synthetic, parameters.map { it.definition })

    /**
     * Opt-in to requesting [parameterIds] (default: all of this definition) on a vehicle.
     * [reviewReference] states who agreed to it and where, see `extending.md` §5.
     */
    @JvmOverloads
    fun optIn(reviewReference: String, parameterIds: Set<String> = parameters.map { it.id }.toSet()): ReviewedAllowlist {
        val unknown = parameterIds - parameters.map { it.id }.toSet()
        require(unknown.isEmpty()) { "not part of definition '$id': $unknown" }
        return ReviewedAllowlist(parameterIds, reviewReference)
    }
}

/** Every problem found in one file, as `file:line: message`. */
class ManufacturerDefinitionException(val errors: List<String>) : Exception(errors.joinToString("\n"))

/** Identifiers that must never be requested, whatever a definition file says. */
object ForbiddenIdentifiers {
    /**
     * Why [identifier] is refused, or null.
     * 0x22 (ISO 14229-1 identifier ranges): 0xF100–0xF1FF identification (VIN 0xF190, serial
     * 0xF18C, software/calibration numbers…), 0xF800–0xF8FF OBD vehicle information (VIN,
     * calibration ids), 0xF200–0xF3FF periodic / dynamically defined (exist only after a write).
     * 0x21: 0x80 (identification record, Renault/Nissan), 0x81 (VIN) and 0x83/0x84 (part and
     * software numbers) as used by Nissan; the service has no standard ranges, so further
     * ones must be kept out by review.
     */
    fun refusal(service: ReadService, identifier: Int): String? = when (service) {
        ReadService.DATA_ID -> when (identifier) {
            in 0xF100..0xF1FF, in 0xF800..0xF8FF -> "identifier 0x%04X reveals the identity of the vehicle or control unit".format(identifier)
            in 0xF200..0xF3FF -> "identifier 0x%04X is a dynamically defined or periodic one".format(identifier)
            !in 0..0xFFFF -> "identifier outside 16 bits"
            else -> null
        }
        ReadService.LOCAL_ID -> when (identifier) {
            0x80, 0x81, 0x83, 0x84 -> "local identifier 0x%02X reveals the identity of the vehicle or control unit".format(identifier)
            !in 0..0xFF -> "local identifier outside 8 bits"
            else -> null
        }
    }

    /** Names that betray an identity item which slipped past the number ranges. */
    val IDENTITY_NAME = Regex("\\b(vin|serial|calibration id|part number|software (number|version)|immobili[sz]er|key id|sensor id)\\b", RegexOption.IGNORE_CASE)
}

object ManufacturerDefinitionParser {
    private val NAME = Regex("[a-z0-9_]+")
    private val HEX = Regex("[0-9A-F]+")
    private val LENGTH = Regex("(\\d+)(\\+?)")
    private val FIELD = Regex("(\\d+):(\\d+)(le)?(?:/(\\d+):(\\d+))?(?:\\?(\\d+)\\.(\\d+))?")
    private val RANGE = Regex("(-?[0-9.]+)\\.\\.(-?[0-9.]+)")

    /**
     * Parses and validates one file. [file] is only used in messages.
     * Throws [ManufacturerDefinitionException] listing every error; there is no partial result.
     */
    @Throws(ManufacturerDefinitionException::class)
    fun parse(file: String, text: String): List<ManufacturerDefinition> = Parser(file, text).run()

    private class Builder(val line: Int, val id: String, val make: String) {
        var scope = ""
        var note = ""
        var synthetic = false
        val ecus = LinkedHashMap<String, ManufacturerEcu>()
        val params = mutableListOf<ManufacturerParameter>()
        val verifications = mutableListOf<Pair<Int, VehicleVerification>>()
    }

    private class Parser(private val file: String, private val text: String) {
        private val errors = mutableListOf<String>()
        private val sources = LinkedHashMap<String, DefinitionSource>()
        private val usedSources = mutableSetOf<String>()
        private val done = mutableListOf<ManufacturerDefinition>()
        private var current: Builder? = null
        private var lineNo = 0

        private fun err(msg: String, line: Int = lineNo) { errors += "$file:$line: $msg" }

        fun run(): List<ManufacturerDefinition> {
            text.removePrefix("\uFEFF").lines().forEachIndexed { i, raw ->
                lineNo = i + 1
                val line = raw.trim()
                if (line.isNotEmpty() && !line.startsWith("#")) statement(line.split('|').map { it.trim() })
            }
            finishSet()
            (sources.keys - usedSources).forEach { err("source '$it' is never cited", 0) }
            if (done.isEmpty() && errors.isEmpty()) err("no definition set", 0)
            if (errors.isNotEmpty()) throw ManufacturerDefinitionException(errors)
            return done
        }

        private fun statement(f: List<String>) {
            val expected = FIELDS[f[0]] ?: return err("unknown statement '${f[0]}'")
            if (f.size != expected + 1) return err("'${f[0]}' takes $expected fields, got ${f.size - 1}")
            when (f[0]) {
                "source" -> {
                    if (f[2].isBlank() || f[3].isBlank()) err("source needs a location and a licence statement")
                    if (sources.put(f[1], DefinitionSource(f[1], f[2], f[3])) != null) err("duplicate source '${f[1]}'")
                }
                "set" -> {
                    finishSet()
                    if (!NAME.matches(f[1])) err("set id '${f[1]}' must match ${NAME.pattern}")
                    if (done.any { it.id == f[1] }) err("duplicate set '${f[1]}'")
                    if (f[2].isBlank()) err("make is blank")
                    current = Builder(lineNo, f[1], f[2])
                }
                else -> {
                    val b = current ?: return err("'${f[0]}' before the first 'set'")
                    when (f[0]) {
                        "scope" -> b.scope = f[1]
                        "note" -> b.note = f[1]
                        "synthetic" -> if (f[1] == "yes") b.synthetic = true else err("synthetic takes 'yes'")
                        "ecu" -> ecu(b, f)
                        "param" -> param(b, f)
                        "verified" -> {
                            if (f.any { it.isBlank() }) err("verified needs parameter, date, vehicle and method")
                            b.verifications += lineNo to VehicleVerification(f[1], f[2], f[3], f[4])
                        }
                    }
                }
            }
        }

        private fun ecu(b: Builder, f: List<String>) {
            // "6F1/07": extended addressing, id / address of the unit.
            val req = hex(f[2].substringBefore('/'), "request id") ?: return
            val target = if ('/' in f[2]) hex(f[2].substringAfter('/'), "unit address") ?: return else null
            val resp = hex(f[3], "response id") ?: return
            val max = f[4].toIntOrNull()
            if (!NAME.matches(f[1])) err("ecu name '${f[1]}' must match ${NAME.pattern}")
            if (max == null || max !in 1..ManufacturerReadOnlyPolicy.MAX_IDENTIFIERS) {
                return err("identifiers per request '${f[4]}' outside 1..${ManufacturerReadOnlyPolicy.MAX_IDENTIFIERS}")
            }
            ManufacturerReadOnlyPolicy.addressRefusal(req, resp, target)?.let { return err(it) }
            if (target != null && max > ManufacturerReadOnlyPolicy.MAX_IDENTIFIERS_EXTENDED) return err("extended addressing leaves room for ${ManufacturerReadOnlyPolicy.MAX_IDENTIFIERS_EXTENDED} identifiers")
            if (b.ecus.values.any { it.requestId == req && it.target == target }) err("two ecus use request id ${f[2]}")
            if (b.ecus.put(f[1], ManufacturerEcu(f[1], req, resp, max, f[5], target)) != null) err("duplicate ecu '${f[1]}'")
        }

        /** param | name | ecu | service | identifier | record length | field | u/s | scale | offset | unit | range | confidence | sources | label | note */
        private fun param(b: Builder, f: List<String>) {
            val before = errors.size
            if (!NAME.matches(f[1])) err("parameter name '${f[1]}' must match ${NAME.pattern}")
            val ecu = b.ecus[f[2]]
            if (ecu == null) err("unknown ecu '${f[2]}' (declare it before use)")
            val service = ReadService.entries.firstOrNull { "%02X".format(it.sid) == f[3] }
            if (service == null) err("service '${f[3]}' is not a read service (21 or 22)")
            val identifier = hex(f[4], "identifier")
            if (service != null && identifier != null) {
                if (f[4].length != service.identifierBytes * 2) err("identifier '${f[4]}' must have ${service.identifierBytes * 2} hex digits")
                ForbiddenIdentifiers.refusal(service, identifier)?.let { err(it) }
            }
            val length = LENGTH.matchEntire(f[5])
            if (length == null) err("record length '${f[5]}' must be N or N+")
            val field = FIELD.matchEntire(f[6])
            if (field == null) err("field '${f[6]}' must be offset:count, optional 'le', optional /shift:width, optional ?byte.bit")
            if (f[7] != "u" && f[7] != "s") err("signedness '${f[7]}' must be u or s")
            val scale = f[8].toDoubleOrNull()
            val offset = f[9].toDoubleOrNull()
            if (scale == null) err("scale '${f[8]}' is not a number")
            if (offset == null) err("offset '${f[9]}' is not a number")
            val range = RANGE.matchEntire(f[11])
            val min = range?.groupValues?.get(1)?.toDoubleOrNull()
            val max = range?.groupValues?.get(2)?.toDoubleOrNull()
            if (min == null || max == null || min >= max) err("plausible range '${f[11]}' must be min..max with min < max")
            val confidence = DefinitionConfidence.entries.firstOrNull { it.name == f[12] }
            when {
                confidence == null -> err("unknown confidence '${f[12]}'")
                confidence == DefinitionConfidence.STANDARD -> err("STANDARD is reserved for published standards")
                (confidence == DefinitionConfidence.SYNTHETIC) != b.synthetic -> err("SYNTHETIC confidence and a synthetic set belong together")
                confidence == DefinitionConfidence.PREDICTED && f[15].isBlank() -> err("a PREDICTED entry must explain the prediction in its note")
            }
            val cited = f[13].split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (cited.isEmpty()) err("no source cited")
            usedSources += cited
            val known = cited.mapNotNull { id -> sources[id].also { if (it == null) err("unknown source '$id'") } }
            if (ForbiddenIdentifiers.IDENTITY_NAME.containsMatchIn(f[14])) err("'${f[14]}' looks like an identity item")
            if (errors.size > before) return

            val g = field!!.groupValues
            val slice = DecoderRef.RecordSlice(
                dataLength = length!!.groupValues[1].toIntOrNull() ?: 0, exactLength = length.groupValues[2].isEmpty(),
                byteOffset = g[1].toIntOrNull() ?: -1, byteCount = g[2].toIntOrNull() ?: 0,
                scale = scale!!, offset = offset!!, signed = f[7] == "s", littleEndian = g[3].isNotEmpty(),
                bitShift = g[4].ifEmpty { "0" }.toIntOrNull() ?: -1, bitWidth = g[5].ifEmpty { "0" }.toIntOrNull() ?: -1,
                // An unreadably large number must fail validation, not mean "no flag".
                validByte = if (g[6].isEmpty()) -1 else g[6].toIntOrNull() ?: Int.MAX_VALUE,
                validBit = g[7].ifEmpty { "0" }.toIntOrNull() ?: -1,
            )
            // Reported here already: the encodable range below needs a sound field.
            slice.errors().forEach { err(it) }
            if (g[5].isNotEmpty() && slice.bitWidth == 0) err("bit width must be at least 1")
            if (errors.size > before) return
            val encodable = slice.encodableRange()
            if (max!! < encodable.start || min!! > encodable.endInclusive) {
                return err("plausible range ${f[11]} cannot be reached: the encoding covers ${encodable.start}..${encodable.endInclusive}")
            }
            val record = RecordRef(ecu!!, service!!, identifier!!)
            val definition = ParameterDefinition(
                id = "mfr.${b.id}.${f[1]}",
                protocol = VehicleProtocol.MANUFACTURER_ISO15765,
                origin = if (b.synthetic) DataOrigin.SYNTHETIC_FIXTURE else DataOrigin.MANUFACTURER_SPECIFIC,
                address = address(record),
                name = f[14], unit = f[10], dataLength = slice.dataLength, decoder = slice,
                supportBasis = SupportBasis.DEFINITION_ONLY,
                source = known.joinToString("; ") { "${it.url} (${it.licence})" },
                confidence = confidence!!,
            )
            b.params += ManufacturerParameter(definition, record, slice, min..max, known, f[15])
        }

        private fun finishSet() {
            val b = current ?: return
            current = null
            if (b.scope.isBlank()) err("set '${b.id}' has no scope (model, engine, years)", b.line)
            (b.ecus.keys - b.params.map { it.record.ecu.name }.toSet()).forEach { err("ecu '$it' of set '${b.id}' is never used", b.line) }
            // Fields of one record must agree about its length, or the strict check would depend on order.
            b.params.groupBy { it.record }.forEach { (record, ps) ->
                if (ps.map { it.decoder.dataLength to it.decoder.exactLength }.distinct().size > 1) err("fields of record $record state different lengths", b.line)
            }
            val names = b.params.associateBy { it.id.substringAfterLast('.') }
            for ((line, v) in b.verifications) {
                if (names[v.parameter]?.definition?.confidence != DefinitionConfidence.VEHICLE_VERIFIED) {
                    err("'verified' names '${v.parameter}', which is not a VEHICLE_VERIFIED parameter", line)
                }
            }
            for ((name, p) in names) {
                if (p.definition.confidence == DefinitionConfidence.VEHICLE_VERIFIED && b.verifications.none { it.second.parameter == name }) {
                    err("$name claims VEHICLE_VERIFIED without a 'verified' statement", b.line)
                }
            }
            val def = ManufacturerDefinition(b.id, b.make, b.scope, b.note, b.synthetic, b.ecus.values.toList(), b.params, b.verifications.map { it.second })
            VehicleDefinitions.validate(def.vehicleDefinition).forEach { err("set '${b.id}': $it", b.line) }
            done += def
        }

        private fun hex(s: String, what: String): Int? {
            val v = if (HEX.matches(s)) s.toLongOrNull(16) else null
            if (v == null || v > 0x1FFFFFFF) {
                err("$what '$s' is not an upper-case hex number")
                return null
            }
            return v.toInt()
        }
    }

    /** Field count per statement (without the keyword). */
    private val FIELDS = mapOf("source" to 3, "set" to 2, "scope" to 1, "note" to 1, "synthetic" to 1, "ecu" to 5, "param" to 15, "verified" to 4)

    /**
     * `ParameterDefinition.address` of a record: request id, service and identifier in one
     * number (`unit << 56 | request << 24 | service << 16 | identifier`), so that equal identifiers of
     * different control units stay different addresses.
     */
    fun address(record: RecordRef): Long =
        ((record.ecu.target ?: 0).toLong() shl 56) or (record.ecu.requestId.toLong() shl 24) or (record.service.sid.toLong() shl 16) or record.identifier.toLong()
}

/** The definition files shipped with this module. */
object ManufacturerCatalog {
    /** One file per maker group. A resource directory cannot be listed from a jar, hence the index. */
    val FILES: List<String> = listOf(
        "aiways", "bmw", "byd", "chrysler", "fiat", "ford", "gm", "honda", "hyundai_kia", "isuzu", "jaguar", "maxus", "mazda", "mercedes", "mg",
        "mitsubishi", "nissan", "renault", "smart", "subaru", "toyota", "vag",
    )

    const val RESOURCE_DIRECTORY = "/manufacturer-definitions"

    /** Loads one file of [FILES]. */
    fun load(file: String): List<ManufacturerDefinition> {
        val stream = ManufacturerCatalog::class.java.getResourceAsStream("$RESOURCE_DIRECTORY/$file.txt")
            ?: throw ManufacturerDefinitionException(listOf("$file.txt: not found"))
        return ManufacturerDefinitionParser.parse("$file.txt", stream.use { it.readBytes().toString(Charsets.UTF_8) })
    }

    /** All shipped sets. Set ids are unique over all files. */
    fun loadAll(): List<ManufacturerDefinition> {
        val all = FILES.flatMap { load(it) }
        val dup = all.groupBy { it.id }.filterValues { it.size > 1 }.keys
        if (dup.isNotEmpty()) throw ManufacturerDefinitionException(listOf("set ids used in more than one file: $dup"))
        return all
    }
}
