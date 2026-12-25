package io.github.zawa356.romlogger.core.enrollment

import io.github.zawa356.romlogger.core.i18n.tr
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
    /** Outcome unknown; the same code may be resent once (contract §6). */
    OUTCOME_UNKNOWN,
    /** Outcome still unknown after the one allowed resend: a new code is needed. */
    OUTCOME_UNKNOWN_FINAL,
    BAD_REQUEST,
    HTTPS_REQUIRED,
    UNAVAILABLE,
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
 * - Outcome unknown (contract §6): the same URL+code may be resent by the user exactly once;
 *   after that the code is refused locally and the user is told to get a new code. Only a
 *   SHA-256 of URL+code is kept, in memory.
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
    /** Digest of the URL+code whose outcome was unknown, and how many times it was sent. */
    private var unknownKey: String? = null
    private var unknownSends = 0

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

        val key = digest(url.normalized + "\n" + code.digits)
        if (key != unknownKey) { unknownKey = null; unknownSends = 0 }
        if (unknownKey != null && unknownSends >= MAX_SENDS_AFTER_UNKNOWN) {
            return EnrollmentState.Failed(EnrollmentFailure.OUTCOME_UNKNOWN_FINAL)
        }

        _state.value = EnrollmentState.InProgress
        val result = api.exchange(url.url, code)
        if (result is ExchangeResult.OutcomeUnknown) {
            if (unknownKey == null) { unknownKey = key; unknownSends = 1 } else unknownSends++
            return EnrollmentState.Failed(
                if (unknownSends >= MAX_SENDS_AFTER_UNKNOWN) EnrollmentFailure.OUTCOME_UNKNOWN_FINAL else EnrollmentFailure.OUTCOME_UNKNOWN)
        }
        if (unknownKey != null && result !is ExchangeResult.NotReached && result !is ExchangeResult.TlsFailure) {
            // The resend got a definite answer; the code is settled either way.
            unknownKey = null; unknownSends = 0
        }
        return when (val r = result) {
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
            ExchangeResult.HttpsRequired -> EnrollmentState.Failed(EnrollmentFailure.HTTPS_REQUIRED)
            ExchangeResult.Unavailable -> EnrollmentState.Failed(EnrollmentFailure.UNAVAILABLE)
            is ExchangeResult.OutcomeUnknown -> EnrollmentState.Failed(EnrollmentFailure.OUTCOME_UNKNOWN) // handled above
        }
    }

    private fun digest(s: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        /** First send + one manual resend (contract §6). */
        const val MAX_SENDS_AFTER_UNKNOWN = 2
    }
}

/** Short user-facing texts (Japanese UI). Never include code, token or Server error text. */
object EnrollmentMessages {
    fun text(state: EnrollmentState): String? = when (state) {
        EnrollmentState.Idle -> null
        EnrollmentState.InProgress -> tr("登録中…")
        is EnrollmentState.Succeeded -> tr("登録しました: {0}", state.vehicleDisplayName)
        is EnrollmentState.Failed -> when (state.failure) {
            EnrollmentFailure.INVALID_URL -> tr("Server URL は https:// で始まる形式で入力してください")
            EnrollmentFailure.INVALID_CODE_FORMAT -> tr("ペアリングコードは8桁の数字です")
            EnrollmentFailure.RECORDING_ACTIVE -> tr("記録中は登録できません。記録を停止してから登録してください")
            EnrollmentFailure.CODE_REJECTED -> tr("コードが無効・期限切れ・使用済みのいずれかです。コードを確認するか、管理者に新しいコードを発行してもらってください")
            EnrollmentFailure.RATE_LIMITED -> tr("試行回数が多すぎます。") +
                (state.retryAfterSec?.let { tr("{0}秒ほど待ってから", it) } ?: tr("しばらく待ってから")) + tr("再試行してください")
            EnrollmentFailure.NOT_REACHED -> tr("Serverに接続できません。URLと通信状態を確認して再試行してください")
            EnrollmentFailure.TLS -> tr("Serverの証明書を検証できません。URLを確認してください")
            EnrollmentFailure.OUTCOME_UNKNOWN -> tr("登録結果を確認できませんでした。同じコードでもう1回だけ「登録」を押せます")
            EnrollmentFailure.OUTCOME_UNKNOWN_FINAL -> tr("登録結果を確認できませんでした。管理者に新しいコードを発行してもらってください")
            EnrollmentFailure.HTTPS_REQUIRED -> tr("ServerがHTTPS接続を確認できませんでした。URLを確認するか管理者に連絡してください")
            EnrollmentFailure.UNAVAILABLE -> tr("Serverでペアリング登録が利用できません。管理者に連絡してください")
            EnrollmentFailure.BAD_REQUEST -> tr("Serverが要求を受け付けませんでした。コードを確認してください")
            EnrollmentFailure.APPLY_FAILED -> tr("設定を保存できませんでした。管理者に新しいコードを発行してもらい、再登録してください")
        }
    }
}
