package io.github.zawa356.romlogger.core.enrollment

import io.github.zawa356.romlogger.core.util.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

enum class EnrollmentFailure {
    INVALID_URL,
    INVALID_CODE_FORMAT,
    RECORDING_ACTIVE,
    CODE_REJECTED,
    RATE_LIMITED,
    NOT_REACHED,
    TLS,
    OUTCOME_UNKNOWN,
    BAD_REQUEST,
    APPLY_FAILED,
}

sealed class EnrollmentState {
    object Idle : EnrollmentState()
    object InProgress : EnrollmentState()
    data class Succeeded(val vehicleDisplayName: String) : EnrollmentState()
    data class Failed(val failure: EnrollmentFailure, val retryAfterSec: Long? = null) : EnrollmentState()
}

/** Writes enrolled credentials atomically (ScopedCredentials.applyEnrollment in production). */
fun interface EnrollmentApplier {
    fun apply(credentials: EnrolledCredentials)
}

/**
 * Pairing enrollment flow: validate input -> one exchange -> validate -> atomic switch.
 *
 * - Single flight: a second submit while one is running is ignored (double tap).
 * - Never retries automatically; after 429 further submits are refused locally until the
 *   Retry-After (or [defaultCooldownMs]) has elapsed.
 * - Existing settings/token are only touched after a fully valid success response, so a bad
 *   code, network failure or error response leaves a working configuration as it was.
 * - Refuses while recording: switching assignment mid-run is done only after stopping.
 * - The code is a parameter only; it is not stored in state, logs or exceptions.
 *
 * [submit] blocks on network I/O; call it off the main thread.
 */
class EnrollmentController(
    private val api: EnrollmentApi,
    private val applier: EnrollmentApplier,
    private val isRecording: () -> Boolean,
    private val clock: Clock,
    private val defaultCooldownMs: Long = 30_000,
) {
    private val running = AtomicBoolean(false)
    private val _state = MutableStateFlow<EnrollmentState>(EnrollmentState.Idle)
    val state: StateFlow<EnrollmentState> = _state.asStateFlow()

    @Volatile private var blockedUntilMs: Long = 0

    /** Returns false when the submit was ignored because another one is running. */
    fun submit(urlInput: String, codeInput: String): Boolean {
        if (!running.compareAndSet(false, true)) return false
        try {
            _state.value = run(urlInput, codeInput)
        } finally {
            running.set(false)
        }
        return true
    }

    fun reset() {
        if (!running.get()) _state.value = EnrollmentState.Idle
    }

    private fun run(urlInput: String, codeInput: String): EnrollmentState {
        val now = clock.nowMs()
        if (now < blockedUntilMs) {
            return EnrollmentState.Failed(EnrollmentFailure.RATE_LIMITED, ((blockedUntilMs - now + 999) / 1000))
        }
        val url = when (val c = EnrollmentUrlPolicy.check(urlInput)) {
            is EnrollmentUrlPolicy.Check.Ok -> c
            is EnrollmentUrlPolicy.Check.Rejected -> return EnrollmentState.Failed(EnrollmentFailure.INVALID_URL)
        }
        val code = PairingCode.parse(codeInput) ?: return EnrollmentState.Failed(EnrollmentFailure.INVALID_CODE_FORMAT)
        if (isRecording()) return EnrollmentState.Failed(EnrollmentFailure.RECORDING_ACTIVE)

        _state.value = EnrollmentState.InProgress
        return when (val r = api.exchange(url.url, code)) {
            is ExchangeResult.Success -> {
                // Recording may have started while the request was in flight.
                if (isRecording()) return EnrollmentState.Failed(EnrollmentFailure.RECORDING_ACTIVE)
                val creds = r.credentials
                try {
                    applier.apply(EnrolledCredentials(url.normalized, creds.deviceId, creds.vehicleId,
                        creds.vehicleDisplayName, creds.deviceToken))
                } catch (e: Exception) {
                    return EnrollmentState.Failed(EnrollmentFailure.APPLY_FAILED)
                }
                EnrollmentState.Succeeded(creds.vehicleDisplayName)
            }
            ExchangeResult.CodeRejected -> EnrollmentState.Failed(EnrollmentFailure.CODE_REJECTED)
            ExchangeResult.BadRequest -> EnrollmentState.Failed(EnrollmentFailure.BAD_REQUEST)
            is ExchangeResult.RateLimited -> {
                val waitMs = r.retryAfterSec?.let { it.coerceIn(1, 3600) * 1000 } ?: defaultCooldownMs
                blockedUntilMs = clock.nowMs() + waitMs
                EnrollmentState.Failed(EnrollmentFailure.RATE_LIMITED, (waitMs + 999) / 1000)
            }
            ExchangeResult.NotReached -> EnrollmentState.Failed(EnrollmentFailure.NOT_REACHED)
            ExchangeResult.TlsFailure -> EnrollmentState.Failed(EnrollmentFailure.TLS)
            is ExchangeResult.OutcomeUnknown -> EnrollmentState.Failed(EnrollmentFailure.OUTCOME_UNKNOWN)
        }
    }
}

/** Short user-facing texts (Japanese UI). Never include code, token or Server error text. */
object EnrollmentMessages {
    fun text(state: EnrollmentState): String? = when (state) {
        EnrollmentState.Idle -> null
        EnrollmentState.InProgress -> "登録中…"
        is EnrollmentState.Succeeded -> "登録しました: ${state.vehicleDisplayName}"
        is EnrollmentState.Failed -> when (state.failure) {
            EnrollmentFailure.INVALID_URL -> "Server URL は https:// で始まる形式で入力してください"
            EnrollmentFailure.INVALID_CODE_FORMAT -> "ペアリングコードは8桁の数字です"
            EnrollmentFailure.RECORDING_ACTIVE -> "記録中は登録できません。記録を停止してから登録してください"
            EnrollmentFailure.CODE_REJECTED -> "コードが無効か期限切れです。管理者に新しいコードを発行してもらってください"
            EnrollmentFailure.RATE_LIMITED -> "試行回数が多すぎます。" +
                (state.retryAfterSec?.let { "${it}秒ほど待ってから" } ?: "しばらく待ってから") + "再試行してください"
            EnrollmentFailure.NOT_REACHED -> "Serverに接続できません。URLと通信状態を確認して再試行してください"
            EnrollmentFailure.TLS -> "Serverの証明書を検証できません。URLを確認してください"
            EnrollmentFailure.OUTCOME_UNKNOWN -> "登録結果を確認できませんでした。もう一度試し、" +
                "コードが無効と出た場合は管理者に新しいコードを発行してもらってください"
            EnrollmentFailure.BAD_REQUEST -> "Serverが要求を受け付けませんでした。コードを確認してください"
            EnrollmentFailure.APPLY_FAILED -> "設定を保存できませんでした。管理者に新しいコードを発行してもらい、再登録してください"
        }
    }
}
