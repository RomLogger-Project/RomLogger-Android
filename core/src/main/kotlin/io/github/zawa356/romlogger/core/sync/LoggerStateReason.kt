package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SessionSnapshot
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.ChannelKind

/** `logger_state_reason` of a status report (recording start v1 §4). */
object LoggerStateReason {
    const val STOPPED_BY_USER = "stopped_by_user"
    const val WAITING_FOR_ECU = "waiting_for_ecu"

    /** @param startsByItself a recording begins without the user as soon as the adapter/ECU is there. */
    fun of(snapshot: SessionSnapshot, stoppedByUser: Boolean, startsByItself: Boolean): String? = when (snapshot.loggerState) {
        LoggerState.LOGGING ->
            WAITING_FOR_ECU.takeIf { snapshot.sources[ChannelKind.ECU].let { it != null && it.status != SourceStatus.RUNNING } }
        LoggerState.STOPPED, LoggerState.NOT_STARTED -> when {
            stoppedByUser -> STOPPED_BY_USER
            startsByItself -> WAITING_FOR_ECU
            else -> null
        }
        LoggerState.STARTING, LoggerState.ERROR -> null
    }
}
