package io.github.zawa356.romlogger.daily

import android.content.SharedPreferences
import io.github.zawa356.romlogger.core.vehicle.daily.SafetyAckStore

/** Owner safety acknowledgement version in the app's private preferences (commit = durable). */
class PrefsSafetyAckStore(private val prefs: SharedPreferences) : SafetyAckStore {
    override fun readAcknowledgedVersion(): Int? =
        prefs.getInt(KEY, 0).takeIf { it > 0 }

    override fun writeAcknowledgedVersion(version: Int?): Boolean =
        (if (version == null) prefs.edit().remove(KEY) else prefs.edit().putInt(KEY, version)).commit()

    companion object {
        internal const val KEY = "safety_ack_version"
    }
}
