// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.viewer

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import uk.jj.vigil.core.CameraBeacon
import uk.jj.vigil.drive.AccountState
import uk.jj.vigil.live.CameraList
import uk.jj.vigil.ui.components.IconBadge
import uk.jj.vigil.ui.components.PrimaryButton
import uk.jj.vigil.ui.components.ScreenHeading
import uk.jj.vigil.ui.components.StatusPill
import uk.jj.vigil.ui.components.VigilCard
import uk.jj.vigil.ui.theme.LocalVigilExtras

/**
 * The viewer's home screen: every camera on the account, each with its latest still and whether it is
 * online. Up to four cameras, shown as a two-by-two grid once there is more than one.
 */
@Composable
fun ViewerHome(
    account: AccountState,
    cameras: CameraList,
    onSignIn: () -> Unit,
    onOpen: (cameraId: String) -> Unit,
    onSettings: () -> Unit,
    /** A newer version that has been released, if there is one to mention. */
    update: String? = null,
    onUpdate: () -> Unit = {},
    onDismissUpdate: () -> Unit = {},
) {
    // Re-evaluate "online" and "seen x ago" as time passes, without waiting for the next refresh.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            now = System.currentTimeMillis()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        val signedIn = account.signedIn == true
        Row(verticalAlignment = Alignment.Top) {
            ScreenHeading(
                title = "Your cameras",
                modifier = Modifier.weight(1f),
                subtitle = when {
                    !signedIn -> null
                    cameras.cameras.isEmpty() -> null
                    else -> account.email
                },
            )
            IconButton(onClick = onSettings) { Icon(Icons.Rounded.Settings, contentDescription = "Settings") }
        }

        if (update != null) {
            VigilCard(Modifier.fillMaxWidth()) {
                Text("Version ${update.removePrefix("v")} of Vigil is available", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Installing it over the top keeps your cameras and settings. Update your camera phones too.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onUpdate) { Text("Get it") }
                    TextButton(onClick = onDismissUpdate) { Text("Not now") }
                }
            }
        }

        when {
            account.signedIn == null || (signedIn && !cameras.loaded) -> Loading()
            !signedIn -> SignInCard(account, onSignIn)
            cameras.cameras.isEmpty() -> {
                cameras.problem?.let { Problem(it) }
                Text(
                    "No cameras yet. Add one in three steps.",
                    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Step(Icons.Rounded.PhoneAndroid, "1. Install Vigil on a spare phone", "Open it and choose Camera.")
                Step(Icons.Rounded.AccountCircle, "2. Sign in with the same Google account", "On the camera phone, tap Sign in and pick ${account.email ?: "this account"}.")
                Step(Icons.Rounded.Videocam, "3. Press Start watching", "The camera appears here within about a minute.")
            }
            else -> {
                cameras.problem?.let { Problem(it) }
                val list = cameras.cameras
                if (list.size == 1) {
                    CameraTile(list[0], cameras, now, Modifier.fillMaxWidth()) { onOpen(list[0].id) }
                } else {
                    list.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            pair.forEach { beacon ->
                                CameraTile(beacon, cameras, now, Modifier.weight(1f)) { onOpen(beacon.id) }
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

    }
}

@Composable
private fun CameraTile(beacon: CameraBeacon, cameras: CameraList, now: Long, modifier: Modifier, onClick: () -> Unit) {
    val extras = LocalVigilExtras.current
    val online = beacon.isOnline(now)
    val still = cameras.stills[beacon.id]

    Column(modifier.clip(MaterialTheme.shapes.large).clickable(onClick = onClick)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 10f)
                .clip(MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            if (still != null) {
                Image(
                    still.asImageBitmap(), contentDescription = "Latest picture from ${beacon.name}",
                    contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                    alpha = if (online) 1f else 0.45f,
                )
            } else {
                Icon(
                    if (online) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff, contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.Center).size(32.dp),
                )
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .background(Brush.verticalGradient(listOf(Color(0x99000000), Color.Transparent))),
            )
            StatusPill(
                text = when {
                    !online -> "Offline"
                    beacon.recording -> "Recording"
                    beacon.paused -> "Paused"
                    !beacon.armed -> "Disarmed"
                    else -> "Online"
                },
                dot = when {
                    !online -> Color(0xFF9AA4B2)
                    beacon.recording -> extras.recording
                    !beacon.armed -> extras.warning
                    else -> extras.ok
                },
                pulsing = online && beacon.recording,
                modifier = Modifier.padding(10.dp),
            )
        }
        Column(Modifier.padding(horizontal = 6.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(beacon.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                detail(beacon, online, now),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun detail(beacon: CameraBeacon, online: Boolean, now: Long): String {
    if (!online) return "Last seen " + ago(now - beacon.lastSeenMs)
    val parts = ArrayList<String>()
    parts += beacon.placement.label
    beacon.batteryPercent?.let { parts += if (beacon.charging == true) "$it% charging" else "$it% on battery" }
    return parts.joinToString("  ·  ")
}

/** "3 minutes ago", "2 hours ago", "5 days ago". */
internal fun ago(ms: Long): String {
    val minutes = (ms / 60_000).coerceAtLeast(0)
    return when {
        minutes < 1 -> "moments ago"
        minutes == 1L -> "1 minute ago"
        minutes < 60 -> "$minutes minutes ago"
        minutes < 120 -> "1 hour ago"
        minutes < 48 * 60 -> "${minutes / 60} hours ago"
        else -> "${minutes / (24 * 60)} days ago"
    }
}

@Composable
private fun SignInCard(account: AccountState, onSignIn: () -> Unit) {
    VigilCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(Icons.Rounded.AccountCircle)
            Spacer(Modifier.width(16.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Sign in to see your cameras", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Use the same Google account as your camera phone. Vigil can only see the files it creates itself in your Drive.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        account.message?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        if (!account.setupMissing) {
            Spacer(Modifier.height(16.dp))
            PrimaryButton("Sign in with Google", onSignIn, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun Loading() {
    Box(Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(strokeWidth = 3.dp, modifier = Modifier.size(32.dp))
    }
}

@Composable
private fun Problem(message: String) {
    Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun Step(icon: ImageVector, title: String, body: String) {
    VigilCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(icon)
            Spacer(Modifier.width(16.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
