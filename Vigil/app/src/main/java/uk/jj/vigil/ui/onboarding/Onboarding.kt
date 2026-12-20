// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.onboarding

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import uk.jj.vigil.core.Role
import uk.jj.vigil.ui.components.IconBadge
import uk.jj.vigil.ui.components.PrimaryButton
import uk.jj.vigil.ui.components.ScreenHeading
import uk.jj.vigil.ui.components.VigilCard

/** First screen: what is this phone for? */
@Composable
fun RoleScreen(onPick: (Role) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(24.dp))
        Text("Vigil", style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.primary)
        ScreenHeading(
            title = "What is this phone for?",
            subtitle = "You can change this later in Settings.",
        )
        RoleCard(
            icon = Icons.Rounded.Videocam,
            title = "Camera",
            body = "Leave this phone plugged in and watching. It records what it sees and saves clips to your Google Drive.",
            onClick = { onPick(Role.CAMERA) },
        )
        RoleCard(
            icon = Icons.Rounded.PhoneAndroid,
            title = "Viewer",
            body = "Watch your cameras live from this phone, get alerts and look back through what happened.",
            onClick = { onPick(Role.VIEWER) },
        )
    }
}

@Composable
private fun RoleCard(icon: ImageVector, title: String, body: String, onClick: () -> Unit) {
    VigilCard(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(icon)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(8.dp))
            Icon(
                Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp),
            )
        }
    }
}

private data class Permit(
    val permission: String,
    val icon: ImageVector,
    val title: String,
    val why: String,
    val required: Boolean,
)

private fun cameraPermits(): List<Permit> = buildList {
    add(Permit(Manifest.permission.CAMERA, Icons.Rounded.Videocam, "Camera", "Needed to see and record.", true))
    add(
        Permit(
            Manifest.permission.RECORD_AUDIO, Icons.Rounded.Mic, "Microphone",
            "For sound alerts (smoke alarm, glass, crying, barking), talk-back and sound in clips. Optional.", false,
        ),
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(
            Permit(
                Manifest.permission.POST_NOTIFICATIONS, Icons.Rounded.Notifications, "Notifications",
                "Shows that the camera is running and warns you about problems. Optional.", false,
            ),
        )
    }
}

fun hasCameraPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

/** Camera phone set-up: explains and requests each permission, one tap each. */
@Composable
fun CameraPermissionsScreen(onDone: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val permits = remember { cameraPermits() }
    // Bumped whenever a permission may have changed so the rows re-read their state.
    var refresh by remember { mutableIntStateOf(0) }
    var deniedOnce by remember { mutableIntStateOf(0) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) deniedOnce++
        refresh++
    }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh++ }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    val states = remember(refresh) {
        permits.associateWith {
            ContextCompat.checkSelfPermission(context, it.permission) == PackageManager.PERMISSION_GRANTED
        }
    }
    val ready = permits.filter { it.required }.all { states[it] == true }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ScreenHeading(
            title = "Set up this camera",
            subtitle = "Vigil needs a few permissions. Everything it detects is worked out on this phone.",
        )
        permits.forEach { permit ->
            val granted = states[permit] == true
            VigilCard(
                modifier = Modifier.fillMaxWidth(),
                onClick = if (granted) null else ({ launcher.launch(permit.permission) }),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(permit.icon)
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(permit.title, style = MaterialTheme.typography.titleMedium)
                        Text(permit.why, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.width(12.dp))
                    if (granted) {
                        Icon(Icons.Rounded.CheckCircle, contentDescription = "Allowed", tint = MaterialTheme.colorScheme.primary)
                    } else {
                        Text("Allow", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        if (!ready && deniedOnce >= 2) {
            // Android stops showing the prompt after two refusals; send the user to the app's settings.
            TextButton(onClick = {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }) { Text("Open this app's permission settings") }
        }
        Spacer(Modifier.height(6.dp))
        PrimaryButton("Continue", onClick = onDone, enabled = ready, modifier = Modifier.fillMaxWidth())
        TextButton(onClick = onBack, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Back") }
    }
}


/**
 * Camera phone set-up, last step: sign in to Google. Without it clips have nowhere to go, so it is
 * asked for up front rather than left to be noticed later. It can be put off.
 */
@Composable
fun CameraSignInScreen(problem: String?, onSignIn: () -> Unit, onSkip: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ScreenHeading(
            title = "Sign in to Google",
            subtitle = "Clips are saved to your own Google Drive, in a folder called Vigil that the app makes for you.",
        )
        SignInPoint(
            Icons.Rounded.Videocam, "Watch from anywhere",
            "Clips and alerts reach your other phones through your Drive. Until you sign in, clips stay on this phone and can\u2019t be watched.",
        )
        SignInPoint(
            Icons.Rounded.CheckCircle, "Only its own files",
            "Vigil can see the files it creates and nothing else in your Drive.",
        )
        SignInPoint(
            Icons.Rounded.PhoneAndroid, "One account for the household",
            "Use the same Google account on every camera and viewer phone.",
        )
        if (problem != null) {
            Text(problem, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(6.dp))
        PrimaryButton("Sign in to Google", onClick = onSignIn, modifier = Modifier.fillMaxWidth())
        TextButton(onClick = onSkip, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Not now") }
    }
}

@Composable
private fun SignInPoint(icon: ImageVector, title: String, body: String) {
    VigilCard(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(icon)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
