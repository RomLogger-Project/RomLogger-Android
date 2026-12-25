package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.SettingsRepository
import io.github.zawa356.romlogger.core.config.StorageWriteException
import io.github.zawa356.romlogger.core.config.TokenStore

/**
 * The single place where server settings and the server token are changed and where the live
 * [ConnectionScope] is snapshotted. All three operations share one lock, so a background
 * reader can never combine the new server URL with the previous server's token:
 *
 * - [saveSettings] discards a token bound to another origin *before* publishing the new URL;
 * - [saveToken] binds the token to the currently configured origin in one store write;
 * - [current] reads settings and the (token, origin) pair inside the same critical section,
 *   and the pair itself comes from [TokenStore.getBoundToken] (one consistent read).
 */
class ScopedCredentials(
    private val settings: SettingsRepository,
    private val tokens: TokenStore,
) {
    private val lock = Any()

    fun saveToken(token: String?) = synchronized(lock) {
        tokens.setTokenFor(token, ConnectionScopes.originOf(settings.settings.value.serverBaseUrl))
    }

    /** Changes which vehicle [settings] and [tokens] stand for; nobody sees the settings of one with the token of another. */
    fun <T> exclusively(change: () -> T): T = synchronized(lock) { change() }

    fun saveSettings(newSettings: AppSettings) = synchronized(lock) {
        // Read before the vehicle was changed: checked before the token is touched.
        if (newSettings.vehicleSlot != settings.settings.value.vehicleSlot) throw StorageWriteException("settings of another vehicle")
        val origin = ConnectionScopes.originOf(newSettings.serverBaseUrl)
        val boundOrigin = tokens.getBoundToken()?.origin
        if (boundOrigin != null && boundOrigin != origin) tokens.setToken(null)
        val cur = settings.settings.value
        // A vehicle name only describes the enrolled assignment: drop it when the assignment
        // is changed by hand (developer settings), unless the caller set a new one itself.
        val assignmentChanged = ConnectionScopes.originOf(cur.serverBaseUrl) != origin ||
            cur.deviceId != newSettings.deviceId || cur.vehicleId != newSettings.vehicleId
        val next = if (assignmentChanged && newSettings.vehicleDisplayName == cur.vehicleDisplayName) {
            newSettings.copy(vehicleDisplayName = null)
        } else newSettings
        settings.update { next }
    }

    /**
     * Switches to credentials obtained by pairing enrollment as one step under the same lock
     * as [current]. Order: old token cleared -> new URL/IDs/name published -> new token bound
     * to the new origin. A process kill in between leaves "not configured" (nothing is sent),
     * never the new IDs with the old token or the old IDs with the new token.
     * Existing runs keep their stored assignment (nothing is re-attributed).
     */
    fun applyEnrollment(
        baseUrl: String,
        deviceId: String,
        vehicleId: String,
        vehicleDisplayName: String,
        token: String,
    ) = synchronized(lock) {
        val origin = requireNotNull(ConnectionScopes.originOf(baseUrl)) { "unparseable base URL" }
        require(token.isNotEmpty()) { "empty token" }
        tokens.setTokenFor(null, null)
        settings.update {
            it.copy(serverBaseUrl = baseUrl, deviceId = deviceId, vehicleId = vehicleId, vehicleDisplayName = vehicleDisplayName)
        }
        tokens.setTokenFor(token, origin)
    }

    fun current(): ConnectionScope? = synchronized(lock) {
        ConnectionScopes.current(settings.settings.value, tokens)
    }
}
