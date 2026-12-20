// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.drive

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uk.jj.vigil.core.Settings

/** Whether this phone can reach the user's Google Drive, for any screen that needs to say so. */
data class AccountState(
    /** null until the first check has run. */
    val signedIn: Boolean? = null,
    val email: String? = null,
    val message: String? = null,
    val setupMissing: Boolean = false,
)

/** Raised when Drive is needed but the user has not signed in (or has withdrawn permission). */
class NotSignedInException : java.io.IOException("Not signed in to Google")

/**
 * The one place that knows about the Google sign-in on this phone. The uploader, the camera link and
 * the viewer all go through it, so there is a single token and a single sign-in state.
 */
class DriveAccount(context: Context, private val settings: Settings) {

    private val auth = GoogleAuth(context.applicationContext)
    private val mutex = Mutex()
    private val folders = Mutex()
    private val mutable = MutableStateFlow(AccountState())
    val state: StateFlow<AccountState> = mutable.asStateFlow()

    @Volatile private var token: String? = null
    private var tokenAtMs = 0L
    @Volatile private var rootFolderId: String? = null
    @Volatile private var systemFolderId: String? = null

    val api = DriveApi(token = { token ?: throw DriveException(401, "Not signed in") })

    /** For the sign-in button: a token, the consent step to launch, or the reason it failed. */
    suspend fun signIn(): GoogleAuth.Result {
        settings.setSignedOut(false)
        val result = auth.authorize()
        when (result) {
            is GoogleAuth.Result.Token -> accept(result.value)
            is GoogleAuth.Result.Failed -> mutable.update { it.copy(signedIn = false, message = result.message, setupMissing = result.setupMissing) }
            is GoogleAuth.Result.NeedsConsent -> Unit
        }
        return result
    }

    /** Call with the consent screen's result. */
    fun onConsentResult(data: Intent?) {
        val value = auth.tokenFromConsent(data)
        if (value != null) accept(value) else mutable.update { it.copy(signedIn = false, message = "Sign-in was cancelled") }
    }

    /** Quietly obtains a token if permission was already given. Never shows anything to the user. */
    suspend fun ensureToken(): Boolean = mutex.withLock {
        val fresh = token != null && SystemClock.elapsedRealtime() - tokenAtMs < TOKEN_REFRESH_MS
        if (fresh) return@withLock true
        // After "Sign out" Vigil stays out of Google until the user signs in again themselves.
        if (settings.signedOut()) {
            token = null
            mutable.update { it.copy(signedIn = false) }
            return@withLock false
        }
        when (val result = auth.authorize()) {
            is GoogleAuth.Result.Token -> {
                accept(result.value)
                true
            }
            is GoogleAuth.Result.NeedsConsent -> {
                token = null
                mutable.update { it.copy(signedIn = false, message = null) }
                false
            }
            is GoogleAuth.Result.Failed -> {
                token = null
                mutable.update { it.copy(signedIn = false, message = result.message, setupMissing = result.setupMissing) }
                false
            }
        }
    }

    /**
     * Stops using the Google account on this phone. Nothing in Drive is touched; signing in again
     * picks up where it left off.
     */
    suspend fun signOut() = mutex.withLock {
        settings.setSignedOut(true)
        token?.let { auth.forget(it) }
        token = null
        rootFolderId = null
        systemFolderId = null
        settings.setAccountEmail(null)
        mutable.value = AccountState(signedIn = false)
    }

    /**
     * Runs a Drive call. If Google says the token is no longer good, it is refreshed and the call is
     * tried once more.
     */
    suspend fun <T> call(block: suspend (DriveApi) -> T): T {
        if (!ensureToken()) throw NotSignedInException()
        return try {
            block(api)
        } catch (e: DriveException) {
            if (!e.unauthorised) throw e
            token?.let { auth.forget(it) }
            token = null
            if (!ensureToken()) throw NotSignedInException()
            block(api)
        }
    }

    /**
     * The "Vigil" folder at the top of the user's Drive.
     *
     * Several parts of the app ask for this at the same moment straight after sign-in. They take turns
     * here, so the folder is only ever made once.
     */
    suspend fun rootFolder(): String = rootFolderId ?: folders.withLock {
        rootFolderId ?: run {
            val found = call { it.foldersNamed(ROOT_FOLDER, "root") }
            val id = found.firstOrNull()?.id ?: call { it.createFolder(ROOT_FOLDER, "root") }
            // Version 1.0 could make the folder twice. Every phone now uses the older one; clear away a
            // newer one, but only if nothing was ever put in it.
            for (extra in found.drop(1)) {
                runCatching { if (call { it.isEmptyFolder(extra.id) }) call { it.delete(extra.id) } }
            }
            rootFolderId = id
            id
        }
    }

    /** Where Vigil keeps the small files its phones use to find each other. */
    suspend fun systemFolder(): String {
        systemFolderId?.let { return it }
        val root = rootFolder()
        return folders.withLock {
            systemFolderId ?: call { it.ensureFolder(SYSTEM_FOLDER, root) }.also { systemFolderId = it }
        }
    }

    /**
     * Forgets where the folders are, so they are looked up (or made) afresh. Used when Drive says a
     * folder no longer exists, which happens if it was deleted in Drive itself.
     */
    fun forgetFolders() {
        rootFolderId = null
        systemFolderId = null
    }

    /** Looks up the account's email once so screens can show which account is in use. */
    suspend fun loadEmail() {
        if (mutable.value.email != null) return
        val email = runCatching { call { it.accountEmail() } }.getOrNull() ?: return
        mutable.update { it.copy(email = email) }
        settings.setAccountEmail(email)
    }

    private fun accept(value: String) {
        token = value
        tokenAtMs = SystemClock.elapsedRealtime()
        mutable.update { it.copy(signedIn = true, message = null, setupMissing = false) }
    }

    private companion object {
        const val ROOT_FOLDER = "Vigil"
        const val SYSTEM_FOLDER = "Vigil system (do not delete)"
        /** Google's tokens last an hour; ask again well before that. */
        const val TOKEN_REFRESH_MS = 40L * 60 * 1000
    }
}
