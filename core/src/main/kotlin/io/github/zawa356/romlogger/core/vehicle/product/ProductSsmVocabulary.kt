package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.definitions.DefinedParameter
import io.github.zawa356.romlogger.core.definitions.DefinedParameterKind
import io.github.zawa356.romlogger.core.definitions.LoggerDefinition
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinder

/**
 * S6-B: product (daily logger) mapping of the 12 standard ECU IDs ([StandardParameters.ECU_ALL])
 * onto a RomRaider-style logger definition. Separate from the field-test
 * [io.github.zawa356.romlogger.core.vehicle.field.FieldSsmVocabulary] (#63), which stays unchanged.
 *
 * One meaning per standard ID (see docs/progress/S6-B-catalog.md for the rationale):
 * the definition parameter's NAME (after removing RomRaider's trailing `*`/`**` markers and a
 * `(1-byte)/(2-byte)/(4-byte)` width suffix) must match the rule's whole-name pattern and it must
 * offer a conversion in the standard UNIT ([SsmDefinitionBinder.unitsMatch]); calculated
 * (`depends`) parameters are never read directly.
 *
 * Preference: a unique STANDARD `<parameter>` wins (fixed address, capability bit from init).
 * When there is none, or the connected ECU reports the standard one as unsupported (capability
 * bit clear), ECU-specific `<ecuparam>` candidates are used and the address is chosen at bind
 * time by the connected ECU's ROM ID (exactly one candidate must have an address for that ROM ID). More than one STANDARD candidate, or more than one ECU-specific candidate for
 * the same ROM ID, is AMBIGUOUS: never guessed.
 *
 * These 12 only give known items a stable name for presets. Every other item of the definition is
 * offered under its own ID ([DefinitionItems]).
 */
object ProductSsmVocabulary {
    data class Rule(val standard: ParameterDef, val namePattern: Regex, val meaning: String)

    val RULES: List<Rule> = listOf(
        rule(StandardParameters.ENGINE_SPEED, "engine speed", "エンジン回転数"),
        rule(StandardParameters.BOOST, "manifold relative pressure", "大気圧基準の吸気管圧（ブースト）"),
        rule(StandardParameters.THROTTLE, "throttle (opening )?angle", "スロットル開度（アクセル側センサー）"),
        rule(StandardParameters.COOLANT_TEMP, "coolant temp(erature)?", "冷却水温"),
        rule(StandardParameters.INTAKE_AIR_TEMP, "intake air temp(erature)?", "吸気温（単一センサー。combined 等の派生は対象外）"),
        rule(StandardParameters.VEHICLE_SPEED, "vehicle speed", "車速"),
        rule(StandardParameters.IAM, "iam", "IAM（点火進角学習倍率）"),
        rule(StandardParameters.KNOCK_CORRECTION, "feedback knock correction", "フィードバックノック補正（FBKC、即時のノック由来遅角）"),
        rule(StandardParameters.IGNITION_TIMING, "ignition (total )?timing", "最終点火時期"),
        rule(StandardParameters.AFR, "a/f sensor #1", "A/F センサー#1（空燃比 AFR 単位のみ）"),
        rule(StandardParameters.MAF, "mass air ?flow", "吸入空気量"),
        rule(StandardParameters.BATTERY_VOLTAGE, "battery voltage", "バッテリー電圧"),
    )

    private fun rule(p: ParameterDef, pattern: String, meaning: String) =
        Rule(p, Regex("^$pattern$", RegexOption.IGNORE_CASE), meaning)

    private val WIDTH_SUFFIX = Regex("""\s*\((1|2|4)-byte\)$""", RegexOption.IGNORE_CASE)

    /** Name compared against the rules: trimmed, trailing `*` markers and width suffix removed. */
    fun baseName(name: String): String = name.trim().trimEnd('*').trim().replace(WIDTH_SUFFIX, "").trim()

    sealed interface Resolution {
        val rule: Rule
        val standard: ParameterDef get() = rule.standard

        /**
         * Unique STANDARD parameter with a usable conversion in the standard unit. [fallback]:
         * ECU-specific candidates, used only when the ECU reports [parameter] as unsupported.
         */
        data class Standard(
            override val rule: Rule,
            val parameter: DefinedParameter,
            val fallback: List<DefinedParameter> = emptyList(),
        ) : Resolution

        /** No STANDARD parameter; ECU-specific candidates resolved by ROM ID at bind time. */
        data class EcuSpecific(override val rule: Rule, val candidates: List<DefinedParameter>) : Resolution

        data class Unavailable(override val rule: Rule, val reason: UnsupportedReason, val detail: String) : Resolution
    }

    /** One resolution per [RULES] entry, in [StandardParameters.ECU_ALL] order of the rules. */
    fun resolve(definition: LoggerDefinition): List<Resolution> {
        val ssm = definition.parametersOf(SsmDefinitionBinder.PROTOCOL_SSM).filter { it.inEngineEcu && it.kind != DefinedParameterKind.SWITCH }
        return RULES.map { r -> resolveOne(definition, ssm, r) }
    }

    private fun resolveOne(def: LoggerDefinition, ssm: List<DefinedParameter>, r: Rule): Resolution {
        val unit = r.standard.unit
        val named = ssm.filter { r.namePattern.matches(baseName(it.name)) }
        if (named.isEmpty()) return Resolution.Unavailable(r, UnsupportedReason.NOT_IN_DEFINITION, tr("定義に該当する項目名がありません"))
        val direct = named.filter { !it.isCalculated }
        if (direct.isEmpty()) {
            return Resolution.Unavailable(r, UnsupportedReason.CONVERSION_UNSUPPORTED, tr("計算項目（depends）のみで直接読めません"))
        }
        val inUnit = direct.filter { p -> p.conversions.any { SsmDefinitionBinder.unitsMatch(it.units, unit) } }
        if (inUnit.isEmpty()) {
            return Resolution.Unavailable(r, UnsupportedReason.CONVERSION_UNSUPPORTED, tr("単位 {0} の変換が定義にありません（別単位へ読み替えません）", unit))
        }
        val ecu = inUnit.filter { it.kind == DefinedParameterKind.ECU_SPECIFIC }
        val standard = inUnit.filter { it.kind == DefinedParameterKind.STANDARD && it.addresses.isNotEmpty() }
        if (standard.size > 1) {
            return Resolution.Unavailable(r, UnsupportedReason.AMBIGUOUS, tr("標準項目に同名・同単位の候補が {0} 件あり、推測しません", standard.size))
        }
        if (standard.size == 1) {
            val p = standard.single()
            // Address width, storage type and expression checked by the existing binder (no ECU needed).
            val st = SsmDefinitionBinder.bind(def, listOf(p.id), preferredUnit = { unit }).statuses.getValue(p.id)
            return if (st.support == EcuParameterSupport.POSSIBLY_SUPPORTED) {
                Resolution.Standard(r, p, fallback = ecu)
            } else {
                Resolution.Unavailable(r, UnsupportedReason.CONVERSION_UNSUPPORTED, tr("変換・格納型を安全に評価できません（{0}）", st.detail))
            }
        }
        if (ecu.isNotEmpty()) return Resolution.EcuSpecific(r, ecu)
        return Resolution.Unavailable(r, UnsupportedReason.NOT_IN_DEFINITION, tr("定義に読める候補がありません"))
    }
}
