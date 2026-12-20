package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.AcquisitionSource
import io.github.zawa356.romlogger.core.acquisition.ObservationSink
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The ECU source used in Sprint 1: no Android USB transport for OpenPort 2.0 or KKL
 * cables has been accepted yet (see docs/vehicle/s1-ssm-real-hardware-test.md), so this
 * source reports [SourceStatus.UNSUPPORTED] and never emits observations.
 */
class UnsupportedEcuSource(
    private val detail: String = DEFAULT_DETAIL,
) : AcquisitionSource {
    override val channel: ChannelKind = ChannelKind.ECU
    override val provenance: Provenance = Provenance.MEASURED
    private val _state = MutableStateFlow(SourceState(SourceStatus.UNSUPPORTED, detail))
    override val state: StateFlow<SourceState> = _state.asStateFlow()

    override fun start(request: AcquisitionRequest, sink: ObservationSink) {
        _state.value = SourceState(SourceStatus.UNSUPPORTED, detail)
    }

    override fun stop() {
        _state.value = SourceState(SourceStatus.UNSUPPORTED, detail)
    }

    companion object {
        const val DEFAULT_DETAIL =
            "実車ECU未対応: OpenPort 2.0 / KKL の Android USB 通信は未採用のため ECU 値は取得しません " +
                "(ECU vehicle adapter not supported yet; no ECU data is produced)"
    }
}
