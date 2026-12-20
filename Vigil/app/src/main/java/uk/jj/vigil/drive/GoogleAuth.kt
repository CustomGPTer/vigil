// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.drive

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Google sign-in and permission for Drive.
 *
 * Vigil asks for one narrow permission only: files and folders that Vigil itself creates
 * ("drive.file"). It cannot see anything else in the user's Drive.
 */
class GoogleAuth(private val context: Context) {

    sealed interface Result {
        /** Ready to talk to Drive. */
        data class Token(val value: String) : Result

        /** The user has to pick an account or agree; launch this from a screen. */
        data class NeedsConsent(val intent: PendingIntent) : Result

        data class Failed(val message: String, val setupMissing: Boolean = false) : Result
    }

    private val request: AuthorizationRequest = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope(SCOPE_DRIVE_FILE)))
        .build()

    /** Returns a token silently when permission was already given, otherwise the consent step. */
    suspend fun authorize(): Result = try {
        // Google Play services normally answers at once. The limit is there so that, if it ever does not,
        // nothing else in the app is left waiting behind this call.
        val result = withTimeoutOrNull(ANSWER_TIMEOUT_MS) { Identity.getAuthorizationClient(context).authorize(request).await() }
            ?: return Result.Failed("Google did not answer. Check the connection and try again")
        val pending = result.pendingIntent
        val token = result.accessToken
        when {
            result.hasResolution() && pending != null -> Result.NeedsConsent(pending)
            token != null -> Result.Token(token)
            else -> Result.Failed("Google did not return a token")
        }
    } catch (e: ApiException) {
        val setup = e.statusCode == CommonStatusCodes.DEVELOPER_ERROR
        Result.Failed(
            if (setup) "Google sign-in has not been set up for this build of Vigil yet"
            else "Google sign-in failed (code ${e.statusCode})",
            setupMissing = setup,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.Failed(e.message ?: "Google sign-in failed")
    }

    /** Reads the outcome of the consent screen. */
    fun tokenFromConsent(data: Intent?): String? = try {
        Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data).accessToken
    } catch (e: Exception) {
        null
    }

    /** Tells Google Play services to drop a token that Drive has rejected, so the next one is new. */
    suspend fun forget(token: String) {
        try {
            withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
                Identity.getAuthorizationClient(context)
                    .clearToken(ClearTokenRequest.builder().setToken(token).build())
                    .await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Best effort: the next authorize() still returns a usable token in the normal case.
        }
    }

    companion object {
        const val SCOPE_DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
        private const val ANSWER_TIMEOUT_MS = 30_000L
    }
}
