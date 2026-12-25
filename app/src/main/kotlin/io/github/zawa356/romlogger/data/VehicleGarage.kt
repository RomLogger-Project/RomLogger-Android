package io.github.zawa356.romlogger.data

import android.content.Context
import android.content.SharedPreferences
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.BoundToken
import io.github.zawa356.romlogger.core.config.SettingsRepository
import io.github.zawa356.romlogger.core.config.StorageWriteException
import io.github.zawa356.romlogger.core.config.TokenStore
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.ConnectionScopes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** [name]: what the owner called it; null for the vehicle the app started with. */
data class GarageVehicle(val id: String, val name: String?)

data class Garage(val vehicles: List<GarageVehicle>, val active: String)

/**
 * The vehicles recorded with this device. Each has its own registration (Server, device, vehicle, token),
 * adapter, definition and items; exactly one is in use. Which one is a single stored value, so a change is
 * complete or did not happen.
 *
 * The first vehicle keeps the file names from before there were several: an update takes the existing
 * registration over without touching it. An ID is never used twice.
 */
class VehicleGarage internal constructor(
    private val context: Context,
    private val defaultDisplayPresetId: String,
    private val cipher: SecretCipher,
) {
    constructor(context: Context, defaultDisplayPresetId: String = AppSettings().activeDisplayPresetId) :
        this(context.applicationContext, defaultDisplayPresetId, AndroidKeystoreCipher())

    private class Slot(val settings: SharedPrefsSettingsRepository, val tokens: KeystoreTokenStore)

    private val lock = Any()
    private val index = context.getSharedPreferences(INDEX, Context.MODE_PRIVATE)
    private val slots = HashMap<String, Slot>()

    private val _garage = MutableStateFlow(read())
    val garage: StateFlow<Garage> = _garage.asStateFlow()

    private val active: String get() = _garage.value.active

    private fun read(): Garage {
        val ids = index.getString(K_IDS, null).orEmpty().split('\n').filter { it.isNotEmpty() }.distinct().ifEmpty { listOf(FIRST) }
        return Garage(ids.map { GarageVehicle(it, index.getString(K_NAME + it, null)) },
            index.getString(K_ACTIVE, null)?.takeIf { it in ids } ?: ids.first())
    }

    private fun commit(edit: SharedPreferences.Editor) {
        if (!edit.commit()) throw StorageWriteException("vehicle list commit failed")
        _garage.value = read()
    }

    private fun fileName(base: String, id: String) = if (id == FIRST) base else "${base}_v$id"

    /** Preferences [base] of a vehicle, by default of the one in use. */
    fun prefs(base: String, id: String = active): SharedPreferences = context.getSharedPreferences(fileName(base, id), Context.MODE_PRIVATE)

    /** Private directory [base] of a vehicle, by default of the one in use. */
    fun directory(base: String, id: String = active): File = File(context.filesDir, fileName(base, id))

    private fun slot(id: String): Slot = synchronized(lock) {
        slots.getOrPut(id) {
            Slot(SharedPrefsSettingsRepository(context, fileName(SharedPrefsSettingsRepository.PREFS_NAME, id), defaultDisplayPresetId),
                KeystoreTokenStore(context, cipher, fileName(KeystoreTokenStore.PREFS_NAME, id)))
        }
    }

    fun settingsOf(id: String): AppSettings = slot(id).settings.settings.value.copy(vehicleSlot = id)

    /** Where the records of a vehicle go; null = not registered (or removed). */
    fun scopeOf(id: String): ConnectionScope? = synchronized(lock) {
        if (_garage.value.vehicles.none { it.id == id }) null else ConnectionScopes.current(settingsOf(id), slot(id).tokens)
    }

    /** Settings of the vehicle in use. */
    val settings: SettingsRepository get() = activeSettings

    private inner class ActiveSettings : SettingsRepository {
        private val flow = MutableStateFlow(settingsOf(active))
        override val settings: StateFlow<AppSettings> = flow.asStateFlow()

        override fun update(transform: (AppSettings) -> AppSettings) = synchronized(lock) {
            val next = transform(flow.value)
            if (next.vehicleSlot != active) throw StorageWriteException("settings of another vehicle")
            slot(active).settings.update { next }
            flow.value = next
        }

        fun reload() { flow.value = settingsOf(active) }
    }
    private val activeSettings = ActiveSettings()

    /** Token of the vehicle in use. */
    val tokens: TokenStore = object : TokenStore {
        private val current get() = slot(active).tokens
        override fun getToken(): String? = current.getToken()
        override fun setToken(token: String?) = current.setToken(token)
        override fun getTokenOrigin(): String? = current.getTokenOrigin()
        override fun setTokenOrigin(origin: String?) = current.setTokenOrigin(origin)
        override fun getBoundToken(): BoundToken? = current.getBoundToken()
        override fun setTokenFor(token: String?, origin: String?) = current.setTokenFor(token, origin)
    }

    /** Adds a vehicle without using it yet; returns its ID. The Server address is a suggestion taken from the one in use. */
    fun add(name: String): String = synchronized(lock) {
        val g = _garage.value
        val id = maxOf(index.getInt(K_LAST, 1), g.vehicles.maxOf { it.id.toIntOrNull() ?: 1 }).plus(1).toString()
        slot(id).settings.update { it.copy(serverBaseUrl = settingsOf(active).serverBaseUrl) }
        commit(index.edit().putString(K_IDS, (g.vehicles.map { it.id } + id).joinToString("\n")).putInt(K_LAST, id.toInt())
            .apply { name.trim().take(MAX_NAME).takeIf { it.isNotEmpty() }?.let { putString(K_NAME + id, it) } })
        id
    }

    /** Only between runs and under the lock of the credentials (AppGraph.selectVehicle). */
    fun activate(id: String) = synchronized(lock) {
        if (id == active || _garage.value.vehicles.none { it.id == id }) return
        val device = settingsOf(active)
        // Not a matter of the vehicle: the same whichever is in use.
        slot(id).settings.update {
            it.copy(ackedRetentionDays = device.ackedRetentionDays, maxAckedBytes = device.maxAckedBytes,
                minFreeBytesWarning = device.minFreeBytesWarning, pressureUnit = device.pressureUnit, acquisitionMode = device.acquisitionMode)
        }
        commit(index.edit().putString(K_ACTIVE, id))
        activeSettings.reload()
    }

    /** Deletes a vehicle that is not in use; the token goes first. */
    fun remove(id: String) = synchronized(lock) {
        val g = _garage.value
        if (id == active || g.vehicles.none { it.id == id }) return
        slot(id).tokens.setToken(null)
        commit(index.edit().putString(K_IDS, g.vehicles.map { it.id }.filter { it != id }.joinToString("\n")).remove(K_NAME + id))
        slots.remove(id)
        prefs(SharedPrefsSettingsRepository.PREFS_NAME, id).edit().clear().apply()
    }

    companion object {
        const val FIRST = "1"
        const val MAX_NAME = 40
        private const val INDEX = "romlogger_vehicles"
        private const val K_IDS = "ids"
        private const val K_ACTIVE = "active"
        private const val K_LAST = "last_id"
        private const val K_NAME = "name_"
    }
}
