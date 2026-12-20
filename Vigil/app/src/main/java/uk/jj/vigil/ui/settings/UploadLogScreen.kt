// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uk.jj.vigil.BuildConfig
import uk.jj.vigil.drive.AccountState
import uk.jj.vigil.drive.UploadLog
import uk.jj.vigil.drive.UploadStatus

/**
 * What the uploader has been doing since the app was opened, newest first. It is here so that if clips
 * are not reaching Drive, the reason can be read off the phone and passed on.
 */
@Composable
fun UploadLogScreen(account: AccountState, upload: UploadStatus, onBack: () -> Unit) {
    val context = LocalContext.current
    val lines by UploadLog.lines.collectAsStateWithLifecycle()
    var copied by remember { mutableStateOf(false) }

    val now = when {
        account.signedIn != true -> "Not signed in to Google"
        upload.uploading -> "Sending a clip" + (upload.percent?.let { " ($it%)" } ?: "")
        upload.message != null -> upload.message
        upload.waitingForWifi -> "Waiting for Wi-Fi"
        upload.pending > 0 -> "${upload.pending} waiting to upload"
        else -> "Nothing waiting"
    }

    SettingsScaffold("Upload log", onBack) {
        SettingsSection("Right now") {
            InfoRow(now, subtitle = if (upload.pending > 0) "${upload.pending} still on this phone" else null)
        }
        SettingsSection(
            "Since Vigil was opened",
            note = "Kept on this phone only and cleared when Vigil closes. It holds no account names and nothing from your recordings.",
        ) {
            if (lines.isEmpty()) {
                InfoRow("Nothing yet", subtitle = "A line appears each time a clip is sent or held back.")
            } else {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
                    lines.asReversed().forEach { line ->
                        Text(
                            line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 3.dp),
                        )
                    }
                }
                RowDivider()
                ActionRow(
                    if (copied) "Copied" else "Copy the log",
                    onClick = {
                        val text = "Vigil ${BuildConfig.VERSION_NAME} upload log\nNow: $now\n" + lines.joinToString("\n")
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("Vigil upload log", text))
                        copied = true
                    },
                    subtitle = "To paste into a message when reporting a problem.",
                )
            }
        }
    }
}
