package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.vehicle.ssm.SsmErrorKind

/** What went wrong between the app and the adapter when a request could not be sent or read. */
enum class LinkFault {
    /** The command was written but the adapter's reply did not arrive in time. */
    NO_ADAPTER_REPLY,
    /** The adapter answered with an error. */
    ADAPTER_REFUSED,
    /** The USB write itself failed or was cut short. */
    USB_WRITE,
    /** The adapter is gone from USB, or its endpoint keeps failing. */
    DISCONNECTED,
}

/** How the adapter answered one of its own K-line settings. */
enum class AdapterSettingResult { ACCEPTED, REFUSED, NO_REPLY }

/** [name] is a fixed J2534 parameter name; [errorCode] the adapter's J2534 code when refused. */
data class AdapterSetting(val name: Name, val result: AdapterSettingResult, val errorCode: Int? = null) {
    enum class Name { P1_MAX, P3_MIN, P4_MIN, DATA_BITS, PARITY }
}

/** Adapter records that carried no ECU data, by status byte. Lengths only, never the content. */
data class DroppedRecords(val status: Int, val count: Int, val minLength: Int, val maxLength: Int)

/** Counters of one open link for diagnosis: enums and integers only, no ECU bytes, IDs or addresses. */
data class EcuLinkFacts(
    val settings: List<AdapterSetting>,
    /** Requests the adapter acknowledged as sent. */
    val requestsSent: Int,
    /** Longest time from sending a request to that acknowledgement (it seems to follow the last byte on the wire). */
    val maxSendMs: Long,
    /** ECU data bytes received (all requests of this link). */
    val receivedBytes: Long,
    val dropped: List<DroppedRecords>,
) {
    /** e.g. `P1_MAX=ok P3_MIN=err15 P4_MIN=ok DATA_BITS=ok PARITY=ok tx=6 send=36ms rx=57 drop=80x6(4)`. */
    fun summary(): String = buildList {
        settings.forEach { s ->
            add("${s.name}=" + when (s.result) {
                AdapterSettingResult.ACCEPTED -> "ok"
                AdapterSettingResult.REFUSED -> "err${s.errorCode ?: ""}"
                AdapterSettingResult.NO_REPLY -> "noreply"
            })
        }
        add("tx=$requestsSent")
        add("send=${maxSendMs}ms")
        add("rx=$receivedBytes")
        add("drop=" + if (dropped.isEmpty()) "0" else dropped.take(MAX_DROPPED_SHOWN).joinToString(",") { d ->
            "%02X".format(d.status) + "x${d.count}(" + (if (d.minLength == d.maxLength) "${d.minLength}" else "${d.minLength}-${d.maxLength}") + ")"
        })
    }.joinToString(" ")

    private companion object {
        const val MAX_DROPPED_SHOWN = 6
    }
}

/** The last time an open ECU link stopped answering; kept after the run for the diagnosis text. */
data class EcuLinkFailure(
    val phase: Phase, val kind: SsmErrorKind?, val partialBytes: Int?, val link: EcuLinkFacts?, val fault: LinkFault? = null,
) {
    /** INIT: ECU init (0xBF) failed. POLL: init had succeeded, address reads (0xA8) failed. */
    enum class Phase { INIT, POLL }

    fun summary(): String =
        listOfNotNull(phase.name, kind?.name ?: "UNKNOWN", fault?.name, partialBytes?.let { "partial=$it" }, link?.summary()).joinToString(" ")
}
