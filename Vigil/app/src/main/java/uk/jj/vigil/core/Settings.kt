// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.core

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "vigil")

enum class ThemeChoice { DARK, LIGHT, SYSTEM }

/** How the viewer reaches cameras for live view. */
enum class ConnectionMode(val label: String) {
    /** Same Wi-Fi when possible, otherwise through Google Drive. */
    AUTOMATIC("Automatic"),
    /** Live view only when on the same Wi-Fi as the camera. Clips still go to Drive. */
    WIFI_ONLY("Same Wi-Fi only"),
}

/** What the printable CCTV sign says. */
data class SignDetails(val operator: String = "", val contact: String = "", val purpose: String = DEFAULT_PURPOSE) {
    companion object {
        const val DEFAULT_PURPOSE = "crime prevention and the safety of people and property"
    }
}

@kotlinx.serialization.Serializable
data class HomeLocation(val latitude: Double, val longitude: Double, val radiusMetres: Float = 150f)

/** App-wide settings. Small, typed, and safe to read from any thread. */
class Settings(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private object Keys {
        val role = stringPreferencesKey("role")
        val camera = stringPreferencesKey("camera_config")
        val theme = stringPreferencesKey("theme")
        val watching = booleanPreferencesKey("watching")
        val account = stringPreferencesKey("account_email")
        val lanKey = stringPreferencesKey("lan_key")
        val knownCameras = stringPreferencesKey("known_cameras")
        val pin = stringPreferencesKey("pin_hash")
        val ownerHome = stringPreferencesKey("owner_home")
        val connection = stringPreferencesKey("connection_mode")
        val alertsOn = booleanPreferencesKey("viewer_alerts")
        val home = stringPreferencesKey("home_location")
        val alertCursor = stringPreferencesKey("alert_cursor")
        val device = stringPreferencesKey("device_id")
        val deviceName = stringPreferencesKey("device_name")
        val lastRole = stringPreferencesKey("last_role")
        val aiOn = booleanPreferencesKey("ai_on")
        val aiProvider = stringPreferencesKey("ai_provider")
        val aiBase = stringPreferencesKey("ai_base")
        val aiKey = stringPreferencesKey("ai_key")
        val aiModel = stringPreferencesKey("ai_model")
        val hookUrl = stringPreferencesKey("hook_url")
        val hookSecret = stringPreferencesKey("hook_secret")
        val streamOn = booleanPreferencesKey("stream_on")
        val streamPassword = stringPreferencesKey("stream_password")
        val appLock = booleanPreferencesKey("app_lock")
        val signedOut = booleanPreferencesKey("signed_out")
        val signInStepSeen = booleanPreferencesKey("sign_in_step_seen")
        val updateSeen = stringPreferencesKey("update_seen")
        val updateCheckedMs = stringPreferencesKey("update_checked")
        val updateLatest = stringPreferencesKey("update_latest")
        val signOperator = stringPreferencesKey("sign_operator")
        val signContact = stringPreferencesKey("sign_contact")
        val signPurpose = stringPreferencesKey("sign_purpose")
    }

    val role: Flow<Role> = context.dataStore.data
        .map { p -> p[Keys.role]?.let { runCatching { Role.valueOf(it) }.getOrNull() } ?: Role.NONE }
        .distinctUntilChanged()

    val theme: Flow<ThemeChoice> = context.dataStore.data
        .map { p -> p[Keys.theme]?.let { runCatching { ThemeChoice.valueOf(it) }.getOrNull() } ?: ThemeChoice.DARK }
        .distinctUntilChanged()

    /** This phone's camera settings. A stable id is created the first time it is read. */
    val camera: Flow<CameraConfig> = context.dataStore.data
        .map { p -> decodeCamera(p[Keys.camera]) }
        .distinctUntilChanged()

    /** True when the user has asked this phone to keep watching; used to restart after a reboot. */
    val watching: Flow<Boolean> = context.dataStore.data.map { it[Keys.watching] ?: false }.distinctUntilChanged()

    val accountEmail: Flow<String?> = context.dataStore.data.map { it[Keys.account] }.distinctUntilChanged()

    suspend fun setRole(role: Role) = context.dataStore.edit { it[Keys.role] = role.name }

    suspend fun setTheme(theme: ThemeChoice) = context.dataStore.edit { it[Keys.theme] = theme.name }

    suspend fun setWatching(on: Boolean) = context.dataStore.edit { it[Keys.watching] = on }

    suspend fun setAccountEmail(email: String?) = context.dataStore.edit {
        if (email == null) it.remove(Keys.account) else it[Keys.account] = email
    }

    suspend fun currentCamera(): CameraConfig {
        val stored = context.dataStore.data.first()[Keys.camera]
        if (stored != null) return decodeCamera(stored)
        val fresh = CameraConfig(id = UUID.randomUUID().toString(), name = defaultName())
        context.dataStore.edit { if (it[Keys.camera] == null) it[Keys.camera] = json.encodeToString(fresh) }
        return decodeCamera(context.dataStore.data.first()[Keys.camera])
    }

    suspend fun updateCamera(change: (CameraConfig) -> CameraConfig) {
        val current = currentCamera()
        context.dataStore.edit { it[Keys.camera] = json.encodeToString(change(current)) }
    }

    /** Salted hash of the camera phone's PIN, or null when no PIN is set. */
    val pinHash: Flow<String?> = context.dataStore.data.map { it[Keys.pin] }.distinctUntilChanged()

    suspend fun setPin(pin: String?) = context.dataStore.edit {
        if (pin == null) it.remove(Keys.pin) else it[Keys.pin] = Pin.hash(pin)
    }

    suspend fun checkPin(pin: String): Boolean = Pin.matches(pin, context.dataStore.data.first()[Keys.pin])

    /** Camera phone: whether the owner was last reported at home. null until a viewer has said. */
    suspend fun ownerHome(): Boolean? = context.dataStore.data.first()[Keys.ownerHome]?.toBooleanStrictOrNull()

    suspend fun setOwnerHome(home: Boolean?) = context.dataStore.edit {
        if (home == null) it.remove(Keys.ownerHome) else it[Keys.ownerHome] = home.toString()
    }

    val connectionMode: Flow<ConnectionMode> = context.dataStore.data
        .map { p -> p[Keys.connection]?.let { runCatching { ConnectionMode.valueOf(it) }.getOrNull() } ?: ConnectionMode.AUTOMATIC }
        .distinctUntilChanged()

    suspend fun setConnectionMode(mode: ConnectionMode) = context.dataStore.edit { it[Keys.connection] = mode.name }

    /** Viewer phone: whether the always-on alert checker should run. On by default. */
    val viewerAlerts: Flow<Boolean> = context.dataStore.data.map { it[Keys.alertsOn] ?: true }.distinctUntilChanged()

    suspend fun setViewerAlerts(on: Boolean) = context.dataStore.edit { it[Keys.alertsOn] = on }

    /** Viewer phone: the place counted as "home" for arm-when-away, or null if not set. */
    val homeLocation: Flow<HomeLocation?> = context.dataStore.data
        .map { p -> p[Keys.home]?.let { runCatching { json.decodeFromString<HomeLocation>(it) }.getOrNull() } }
        .distinctUntilChanged()

    suspend fun setHomeLocation(home: HomeLocation?) = context.dataStore.edit {
        if (home == null) it.remove(Keys.home) else it[Keys.home] = json.encodeToString(home)
    }

    /** Viewer phone: the newest alert already shown, so alerts are not repeated after a restart. */
    suspend fun alertCursor(): Long = context.dataStore.data.first()[Keys.alertCursor]?.toLongOrNull() ?: 0

    suspend fun setAlertCursor(value: Long) = context.dataStore.edit { it[Keys.alertCursor] = value.toString() }

    val sign: Flow<SignDetails> = context.dataStore.data.map { p ->
        SignDetails(p[Keys.signOperator].orEmpty(), p[Keys.signContact].orEmpty(), p[Keys.signPurpose] ?: SignDetails.DEFAULT_PURPOSE)
    }.distinctUntilChanged()

    suspend fun setSign(details: SignDetails) = context.dataStore.edit {
        it[Keys.signOperator] = details.operator
        it[Keys.signContact] = details.contact
        it[Keys.signPurpose] = details.purpose
    }

    // ---- kept on this phone only; never mirrored to Drive

    val ai: Flow<AiOptions> = context.dataStore.data.map { p ->
        AiOptions(
            on = p[Keys.aiOn] ?: false,
            provider = p[Keys.aiProvider]?.let { runCatching { AiProvider.valueOf(it) }.getOrNull() } ?: AiProvider.OPENAI,
            baseUrl = p[Keys.aiBase].orEmpty(), key = p[Keys.aiKey].orEmpty(), model = p[Keys.aiModel].orEmpty(),
        )
    }.distinctUntilChanged()

    suspend fun setAi(options: AiOptions) = context.dataStore.edit {
        it[Keys.aiOn] = options.on
        it[Keys.aiProvider] = options.provider.name
        it[Keys.aiBase] = options.baseUrl
        it[Keys.aiKey] = options.key
        it[Keys.aiModel] = options.model
    }

    val linksOut: Flow<LinksOut> = context.dataStore.data.map { p ->
        LinksOut(p[Keys.hookUrl].orEmpty(), p[Keys.hookSecret].orEmpty(), p[Keys.streamOn] ?: false, p[Keys.streamPassword].orEmpty())
    }.distinctUntilChanged()

    suspend fun setLinksOut(links: LinksOut) = context.dataStore.edit {
        it[Keys.hookUrl] = links.webhookUrl
        it[Keys.hookSecret] = links.webhookSecret
        it[Keys.streamOn] = links.streamOn
        it[Keys.streamPassword] = links.streamPassword
    }

    /** The passphrase for a camera's encrypted recordings, as typed on this phone. Never sent anywhere. */
    suspend fun clipPassphrase(cameraId: String): String? = context.dataStore.data.first()[stringPreferencesKey("clip_key_$cameraId")]

    suspend fun setClipPassphrase(cameraId: String, passphrase: String?) = context.dataStore.edit {
        val key = stringPreferencesKey("clip_key_$cameraId")
        if (passphrase.isNullOrEmpty()) it.remove(key) else it[key] = passphrase
    }

    /** Viewer phone: ask for a fingerprint or the phone's own PIN before showing anything. */
    val appLock: Flow<Boolean> = context.dataStore.data.map { it[Keys.appLock] ?: false }.distinctUntilChanged()

    suspend fun setAppLock(on: Boolean) = context.dataStore.edit { it[Keys.appLock] = on }

    /** True once the user has chosen "Sign out": Vigil then stays out of Google until they sign in again. */
    suspend fun signedOut(): Boolean = context.dataStore.data.first()[Keys.signedOut] ?: false

    suspend fun setSignedOut(out: Boolean) = context.dataStore.edit { it[Keys.signedOut] = out }

    /** Whether the "Sign in to Google" step of camera set-up has been dealt with (signed in, or put off). */
    val signInStepSeen: Flow<Boolean> = context.dataStore.data.map { it[Keys.signInStepSeen] ?: false }.distinctUntilChanged()

    suspend fun setSignInStepSeen(seen: Boolean) = context.dataStore.edit { it[Keys.signInStepSeen] = seen }

    /** The newest version found by the update check, and when it last looked. */
    val latestVersion: Flow<String?> = context.dataStore.data.map { it[Keys.updateLatest] }.distinctUntilChanged()

    suspend fun updateCheckedMs(): Long = context.dataStore.data.first()[Keys.updateCheckedMs]?.toLongOrNull() ?: 0

    suspend fun setUpdateResult(latest: String?, checkedMs: Long) = context.dataStore.edit {
        it[Keys.updateCheckedMs] = checkedMs.toString()
        if (latest != null) it[Keys.updateLatest] = latest
    }

    /** The version the user has already been told about and dismissed. */
    val updateDismissed: Flow<String?> = context.dataStore.data.map { it[Keys.updateSeen] }.distinctUntilChanged()

    suspend fun dismissUpdate(version: String) = context.dataStore.edit { it[Keys.updateSeen] = version }

    /** A random name for this phone, so its notes in Drive can be told apart from another phone's. */
    suspend fun deviceId(): String {
        context.dataStore.data.first()[Keys.device]?.let { return it }
        val fresh = UUID.randomUUID().toString().take(12)
        context.dataStore.edit { if (it[Keys.device] == null) it[Keys.device] = fresh }
        return context.dataStore.data.first()[Keys.device] ?: fresh
    }

    /** This phone's role when it was last read from Drive, so screens open in the right state straight away. */
    suspend fun lastRole(): PhoneRole? = context.dataStore.data.first()[Keys.lastRole]?.let { runCatching { PhoneRole.valueOf(it) }.getOrNull() }

    suspend fun setLastRole(role: PhoneRole) = context.dataStore.edit { it[Keys.lastRole] = role.name }

    /** The name the user gave this phone, if any. */
    suspend fun deviceName(): String? = context.dataStore.data.first()[Keys.deviceName]

    suspend fun setDeviceName(name: String) = context.dataStore.edit { it[Keys.deviceName] = name }

    /** This camera's key for the same-Wi-Fi shortcut. Made once and kept. */
    suspend fun lanKey(): String {
        context.dataStore.data.first()[Keys.lanKey]?.let { return it }
        val fresh = LanCodec.newKey()
        context.dataStore.edit { if (it[Keys.lanKey] == null) it[Keys.lanKey] = fresh }
        return context.dataStore.data.first()[Keys.lanKey] ?: fresh
    }

    /** The viewer's remembered cameras, so they can be shown (and reached on Wi-Fi) with no internet. */
    suspend fun knownCameras(): List<CameraBeacon> {
        val raw = context.dataStore.data.first()[Keys.knownCameras] ?: return emptyList()
        return runCatching { json.decodeFromString<List<CameraBeacon>>(raw) }.getOrDefault(emptyList())
    }

    suspend fun setKnownCameras(cameras: List<CameraBeacon>) {
        context.dataStore.edit { it[Keys.knownCameras] = json.encodeToString(cameras) }
    }

    private fun decodeCamera(raw: String?): CameraConfig {
        val parsed = raw?.let { runCatching { json.decodeFromString<CameraConfig>(it) }.getOrNull() }
        return parsed ?: CameraConfig(id = "unset", name = defaultName())
    }

    private fun defaultName(): String {
        val model = android.os.Build.MODEL?.trim().orEmpty()
        return if (model.isEmpty()) "Camera" else model
    }
}
