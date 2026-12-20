package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.SettingsRepository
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

    fun saveSettings(newSettings: AppSettings) = synchronized(lock) {
        val origin = ConnectionScopes.originOf(newSettings.serverBaseUrl)
        val boundOrigin = tokens.getBoundToken()?.origin
        if (boundOrigin != null && boundOrigin != origin) tokens.setToken(null)
        settings.update { newSettings }
    }

    fun current(): ConnectionScope? = synchronized(lock) {
        ConnectionScopes.current(settings.settings.value, tokens)
    }
}
