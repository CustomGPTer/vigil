// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.settings

import android.app.KeyguardManager
import uk.jj.vigil.core.AiOptions
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.LinksOut
import uk.jj.vigil.core.Updates
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings as SystemSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import uk.jj.vigil.BuildConfig
import uk.jj.vigil.VigilApp
import uk.jj.vigil.alerts.AlertService
import uk.jj.vigil.alerts.HomeGeofence
import uk.jj.vigil.alerts.Presence
import uk.jj.vigil.core.ConnectionMode
import uk.jj.vigil.core.PhoneRole
import uk.jj.vigil.core.ThemeChoice
import uk.jj.vigil.drive.AccountState
import uk.jj.vigil.ui.theme.LocalVigilExtras

/** What Android currently allows this app to do, and the system pages that change it. */
private object Phone {
    fun notificationsAllowed(context: Context): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled()

    fun batteryUnrestricted(context: Context): Boolean =
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)

    fun overlayAllowed(context: Context): Boolean = SystemSettings.canDrawOverlays(context)

    fun has(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun open(context: Context, intent: Intent, fallback: Intent? = null) {
        val ok = runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        if (!ok && fallback != null) runCatching { context.startActivity(fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun appDetails(context: Context) =
        Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())

    // A security camera that Android puts to sleep is not a security camera; the user is asked plainly.
    @SuppressLint("BatteryLife")
    fun askBattery(context: Context) = open(
        context,
        Intent(SystemSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri()),
        Intent(SystemSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
    )

    fun askOverlay(context: Context) = open(
        context,
        Intent(SystemSettings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${context.packageName}".toUri()),
        appDetails(context),
    )

    fun openNotificationSettings(context: Context) = open(
        context,
        Intent(SystemSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(SystemSettings.EXTRA_APP_PACKAGE, context.packageName),
        appDetails(context),
    )

    fun openAppSettings(context: Context) = open(context, appDetails(context))
}

/** A value that changes each time the screen comes back to the front, so permission rows re-check. */
@Composable
private fun resumeTick(): Int {
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++ }
    return tick
}

/** One line of the set-up checklist: a tick when done, otherwise a prompt that opens the fix. */
@Composable
private fun CheckItem(done: Boolean, title: String, detail: String, onFix: (() -> Unit)?) {
    val extras = LocalVigilExtras.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = !done && onFix != null) { onFix?.invoke() }
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (done) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
            contentDescription = if (done) "Done" else "Needs attention",
            tint = if (done) extras.ok else extras.warning,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!done && onFix != null) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
    }
}

/** Asks for the notification permission, falling back to the system page when Android will not ask again. */
@Composable
private fun rememberNotificationAsk(onResult: (Boolean) -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) Phone.openNotificationSettings(context)
        onResult(granted)
    }
    return {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !Phone.has(context, Manifest.permission.POST_NOTIFICATIONS)) {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            Phone.openNotificationSettings(context)
        }
    }
}

@Composable
private fun AppearanceSection(app: VigilApp) {
    val scope = rememberCoroutineScope()
    val theme by app.settings.theme.collectAsStateWithLifecycle(initialValue = ThemeChoice.DARK)
    SettingsSection("Appearance") {
        ChoiceRow(
            "Theme",
            listOf(ThemeChoice.DARK to "Dark", ThemeChoice.LIGHT to "Light", ThemeChoice.SYSTEM to "Match the phone"),
            theme,
            onChange = { scope.launch { app.settings.setTheme(it) } },
        )
    }
}

@Composable
private fun AccountSection(account: AccountState, onSignIn: () -> Unit, onSignOut: () -> Unit, purpose: String, signOutEffect: String) {
    var confirm by remember { mutableStateOf(false) }
    SettingsSection("Google account", note = "Vigil can only see the files it creates itself in your Drive. Nothing is sent anywhere else.") {
        if (account.signedIn == true) {
            InfoRow("Signed in", subtitle = account.email ?: purpose)
            RowDivider()
            ActionRow("Sign out", onClick = { confirm = true })
        } else {
            ActionRow("Sign in with Google", onClick = onSignIn, subtitle = account.message ?: purpose)
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Sign out of Google?") },
            text = { Text("$signOutEffect Nothing in your Drive is deleted, and signing in again carries on where you left off.") },
            confirmButton = { TextButton(onClick = { confirm = false; onSignOut() }) { Text("Sign out") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun AboutSection(app: VigilApp, onLicences: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latest by app.settings.latestVersion.collectAsStateWithLifecycle(initialValue = null)
    var checking by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf<String?>(null) }
    val newer = latest?.takeIf { Updates.isNewer(it, BuildConfig.VERSION_NAME) }

    fun web(address: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, address.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    SettingsSection("About", note = "Vigil checks torusapps.com for a new version once a day. Only the list of versions is fetched; updates are never installed by themselves.") {
        InfoRow("Vigil", value = "Version ${BuildConfig.VERSION_NAME}")
        RowDivider()
        InfoRow(uk.jj.vigil.TorusLinks.DEVELOPER, subtitle = uk.jj.vigil.TorusLinks.CREDIT)
        RowDivider()
        if (newer != null) {
            ActionRow("Version ${newer.removePrefix("v")} is available", onClick = { web(Updates.DOWNLOAD_PAGE) }, subtitle = "Opens the download page. Installing over the top keeps your settings.")
        } else {
            ActionRow(
                if (checking) "Checking…" else "Check for an update",
                subtitle = checked,
                onClick = {
                    if (checking) return@ActionRow
                    checking = true
                    scope.launch {
                        val answered = Updates.check(app.settings, BuildConfig.VERSION_NAME, force = true)
                        checked = if (answered) "This is the latest version." else "Could not check. Try again when you are online."
                        checking = false
                    }
                },
            )
        }
        RowDivider()
        ActionRow("Website", onClick = { web(uk.jj.vigil.TorusLinks.PAGE) }, subtitle = uk.jj.vigil.TorusLinks.PAGE.removePrefix("https://"))
        RowDivider()
        ActionRow("More apps", onClick = { web(uk.jj.vigil.TorusLinks.HOME) }, subtitle = "All Jonathan Jackson's apps on torusapps.com")
        RowDivider()
        ActionRow("Privacy policy", onClick = { web(uk.jj.vigil.TorusLinks.PRIVACY) })
        RowDivider()
        ActionRow("Terms of use", onClick = { web("https://torusapps.com/terms/") })
        RowDivider()
        ActionRow("Email", onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_SENDTO, ("mailto:" + uk.jj.vigil.TorusLinks.EMAIL).toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }, subtitle = uk.jj.vigil.TorusLinks.EMAIL)
        RowDivider()
        ActionRow("Open source (GPL-3.0)", onClick = { web(uk.jj.vigil.TorusLinks.SOURCE) }, subtitle = "View source and licence")
        RowDivider()
        ActionRow("Open-source licences", onClick = onLicences)
    }
}

/**
 * The household's viewer phones and what each may do.
 * @param editable true on a phone with full control, and on a camera phone (whose settings sit behind its PIN)
 * @param join true on a viewer phone, which adds itself to the list
 */
@Composable
private fun PhonesSection(app: VigilApp, signedIn: Boolean, editable: Boolean, join: Boolean) {
    val scope = rememberCoroutineScope()
    val list by app.phones.list.collectAsStateWithLifecycle()
    var note by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(signedIn) { if (signedIn) runCatching { app.phones.refresh(join) } }

    SettingsSection(
        "Phones and roles",
        note = "A view-only phone can watch, listen and play recordings. It cannot arm or disarm, talk, use the siren or torch, " +
            "change settings, or star or delete recordings. New phones start as view only. Roles are kept by the app: anyone who " +
            "knows this Google account's password can still open the recordings in Google Drive, and the web viewer always has full control.",
    ) {
        when {
            !signedIn -> InfoRow("Sign in to see the phones on this account")
            !list.loaded -> InfoRow("Loading…")
            list.phones.isEmpty() -> InfoRow("No viewer phones yet", subtitle = "A phone appears here the first time Vigil is opened on it as a viewer.")
            else -> list.phones.forEachIndexed { index, phone ->
                if (index > 0) RowDivider()
                val mine = phone.id == list.mine?.id
                if (editable) {
                    ChoiceRow(
                        phone.name + if (mine) " (this phone)" else "",
                        PhoneRole.entries.map { it to it.label }, phone.role,
                        onChange = { role ->
                            scope.launch {
                                val changed = runCatching { app.phones.setRole(phone.id, role) }
                                note = when {
                                    changed.isFailure -> "The change could not be saved. Check your connection."
                                    changed.getOrDefault(false) -> null
                                    else -> "At least one phone must keep full control."
                                }
                            }
                        },
                        subtitle = "Changes reach the cameras within a minute.",
                    )
                    if (!mine) {
                        ActionRow("Remove ${phone.name}", onClick = {
                            scope.launch {
                                val removed = runCatching { app.phones.remove(phone.id) }.getOrDefault(false)
                                note = if (removed) null else "That phone could not be removed. At least one phone must keep full control."
                            }
                        }, subtitle = "It can join again, as view only, if Vigil is opened on it. To shut someone out for good, change the Google account's password.")
                    }
                } else {
                    InfoRow(phone.name + if (mine) " (this phone)" else "", value = phone.role.label)
                }
                if (mine) {
                    TextRow("This phone's name", phone.name, { name -> scope.launch { runCatching { app.phones.rename(phone.id, name) } } }, maxLength = 30)
                }
            }
        }
        if (!editable && list.loaded && list.phones.isNotEmpty()) {
            RowDivider()
            InfoRow("This phone is view only", subtitle = "Roles are changed from a phone with full control, or from a camera phone's settings.")
        }
        note?.let {
            RowDivider()
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp))
        }
    }
}

// ------------------------------------------------------------------------------- camera phone

/** Settings for a phone being used as a camera. Reached only after the PIN, if one is set. */
@Composable
fun CameraPhoneSettingsScreen(
    app: VigilApp,
    account: AccountState,
    config: CameraConfig,
    onConfigChange: (CameraConfig) -> Unit,
    onBack: () -> Unit,
    onCameraSettings: () -> Unit,
    onSignIn: () -> Unit,
    onUseAsViewer: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tick = resumeTick()
    val pinHash by app.settings.pinHash.collectAsStateWithLifecycle(initialValue = null)
    var choosingPin by remember { mutableStateOf(false) }
    var confirmViewer by remember { mutableStateOf(false) }
    var sub by rememberSaveable { mutableStateOf("") }
    when (sub) {
        "sign" -> { CctvSignScreen(app, onBack = { sub = "" }); return }
        "links" -> { LinksOutScreen(app, config.name, config.id, onBack = { sub = "" }); return }
        "ai" -> { AiHelperScreen(app, onBack = { sub = "" }); return }
        "encryption" -> { EncryptionScreen(app, config, onConfigChange, onBack = { sub = "" }); return }
        "licences" -> { LicencesScreen(onBack = { sub = "" }); return }
        "uploads" -> {
            val upload by app.uploader.status.collectAsStateWithLifecycle()
            UploadLogScreen(account, upload, onBack = { sub = "" })
            return
        }
    }
    val links by app.settings.linksOut.collectAsStateWithLifecycle(initialValue = LinksOut())
    val ai by app.settings.ai.collectAsStateWithLifecycle(initialValue = AiOptions())
    var asked by remember { mutableIntStateOf(0) }
    val askNotifications = rememberNotificationAsk { asked++ }

    SettingsScaffold("Settings", onBack) {
        SettingsSection("This camera") {
            ActionRow(
                config.name, onClick = onCameraSettings,
                subtitle = "Detection, zones and tripwires, arming, alerts, recording, deterrents and tamper.",
            )
            RowDivider()
            ActionRow(
                "Upload log", onClick = { sub = "uploads" },
                subtitle = "What has been sent to Drive, and the reason if anything is waiting.",
            )
        }

        // Read again whenever the screen returns from a system page.
        val notifications = remember(tick, asked) { Phone.notificationsAllowed(context) }
        val battery = remember(tick) { Phone.batteryUnrestricted(context) }
        val overlay = remember(tick) { Phone.overlayAllowed(context) }
        SettingsSection("Set-up checklist", note = "Leave the camera phone on charge. Vigil lowers its own workload if the phone gets hot.") {
            CheckItem(
                account.signedIn == true, "Signed in to Google",
                if (account.signedIn == true) "Clips and alerts go to your Drive." else "Without this, clips can\u2019t be watched and no alerts are sent.",
                onSignIn,
            )
            RowDivider()
            CheckItem(
                battery, "Battery saving switched off for Vigil",
                if (battery) "Android will not put the camera to sleep." else "Android may stop the camera after a while. Tap to allow Vigil to keep running.",
            ) { Phone.askBattery(context) }
            RowDivider()
            CheckItem(
                overlay, "Start again after a restart",
                if (overlay) "Vigil reopens and carries on watching when the phone restarts. A phone with a screen lock waits until it is first unlocked."
                else "Tap and allow \"display over other apps\" so Vigil can reopen itself after the phone restarts.",
            ) { Phone.askOverlay(context) }
            RowDivider()
            CheckItem(
                notifications, "Notifications allowed",
                if (notifications) "Vigil can tell you on this phone if it has stopped." else "Tap to allow, so Vigil can tell you if the camera stops.",
                askNotifications,
            )
            RowDivider()
            CheckItem(
                pinHash != null, "PIN set",
                if (pinHash != null) "Needed to stop the camera, disarm it or open these settings." else "Anyone who picks this phone up can stop the camera. Tap to set a PIN.",
            ) { choosingPin = true }
        }

        SettingsSection("PIN") {
            if (pinHash == null) {
                ActionRow("Set a PIN", onClick = { choosingPin = true }, subtitle = "Protects Stop, Disarm and these settings on this phone.")
            } else {
                ActionRow("Change the PIN", onClick = { choosingPin = true })
                RowDivider()
                ActionRow("Remove the PIN", onClick = { scope.launch { app.settings.setPin(null) } })
            }
        }

        PhonesSection(app, signedIn = account.signedIn == true, editable = true, join = false)

        SettingsSection("Privacy") {
            ActionRow(
                "Encrypt recordings", onClick = { sub = "encryption" },
                subtitle = "Seal clips with a passphrase before they go to Drive.", value = if (config.encryptClips) "On" else "Off",
            )
            RowDivider()
            ActionRow("Printable CCTV sign", onClick = { sub = "sign" }, subtitle = "A \"CCTV in operation\" sign with your details, to print or share.")
        }

        SettingsSection("Extras", note = "All off unless you switch them on. Their keys and passwords are kept on this phone only.") {
            ActionRow(
                "Links to other equipment", onClick = { sub = "links" },
                subtitle = "A video stream for recorders on your Wi-Fi, and webhooks.",
                value = when {
                    links.streamReady && links.webhookReady -> "Stream, webhook"
                    links.streamReady -> "Stream on"
                    links.webhookReady -> "Webhook on"
                    else -> "Off"
                },
            )
            RowDivider()
            ActionRow("AI helper", onClick = { sub = "ai" }, subtitle = "One-line descriptions on alerts, using your own key.", value = if (ai.ready) "On" else "Off")
        }

        AccountSection(
            account, onSignIn, onSignOut = { scope.launch { app.account.signOut() } },
            purpose = "Sign in with the same account as your viewer phone.",
            signOutEffect = "Clips will be held on this phone, where they can\u2019t be watched, and no alerts will be sent until you sign in again.",
        )
        AppearanceSection(app)

        SettingsSection("This phone's job") {
            ActionRow("Use this phone as a viewer instead", onClick = { confirmViewer = true }, subtitle = "Stops this camera.")
        }
        AboutSection(app, onLicences = { sub = "licences" })
    }

    if (choosingPin) {
        PinChooser(
            onChosen = { pin -> scope.launch { app.settings.setPin(pin) }; choosingPin = false },
            onDismiss = { choosingPin = false },
        )
    }
    if (confirmViewer) {
        AlertDialog(
            onDismissRequest = { confirmViewer = false },
            title = { Text("Stop this camera?") },
            text = { Text("This phone will stop watching and recording, and become a viewer. Clips already in Drive are kept.") },
            confirmButton = { TextButton(onClick = { confirmViewer = false; onUseAsViewer() }) { Text("Stop and switch") } },
            dismissButton = { TextButton(onClick = { confirmViewer = false }) { Text("Cancel") } },
        )
    }
}

// ------------------------------------------------------------------------------- viewer phone

/** Settings for a phone being used to watch cameras. */
@Composable
fun ViewerSettingsScreen(
    app: VigilApp,
    account: AccountState,
    onBack: () -> Unit,
    onSignIn: () -> Unit,
    onUseAsCamera: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tick = resumeTick()
    val alertsOn by app.settings.viewerAlerts.collectAsStateWithLifecycle(initialValue = true)
    val mode by app.settings.connectionMode.collectAsStateWithLifecycle(initialValue = ConnectionMode.AUTOMATIC)
    val home by app.settings.homeLocation.collectAsStateWithLifecycle(initialValue = null)
    var asked by remember { mutableIntStateOf(0) }
    var homeNote by remember { mutableStateOf<String?>(null) }
    var findingHome by remember { mutableStateOf(false) }
    var sub by rememberSaveable { mutableStateOf("") }
    val appLock by app.settings.appLock.collectAsStateWithLifecycle(initialValue = false)
    val askNotifications = rememberNotificationAsk { asked++ }

    fun saveHomeHere() {
        findingHome = true
        homeNote = null
        scope.launch {
            val here = HomeGeofence.currentLocation(context)
            findingHome = false
            if (here == null) {
                homeNote = "Could not find where this phone is. Check that Location is switched on and try again, outdoors or near a window."
            } else {
                val place = here.copy(radiusMetres = home?.radiusMetres ?: here.radiusMetres)
                app.settings.setHomeLocation(place)
                HomeGeofence.register(context, place)
                homeNote = null
            }
        }
    }

    val askBackground = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        asked++
        if (granted) home?.let { HomeGeofence.register(context, it) } else Phone.openAppSettings(context)
    }
    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        asked++
        if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) saveHomeHere()
        else homeNote = "Vigil needs precise location once, to mark where home is."
    }

    when (sub) {
        "sign" -> { CctvSignScreen(app, onBack = { sub = "" }); return }
        "licences" -> { LicencesScreen(onBack = { sub = "" }); return }
    }

    SettingsScaffold("Settings", onBack) {
        val notifications = remember(tick, asked) { Phone.notificationsAllowed(context) }
        val battery = remember(tick) { Phone.batteryUnrestricted(context) }
        SettingsSection(
            "Alerts",
            note = "Vigil has no server, so this phone checks your Drive for alerts every 12 seconds or so. That shows as a small permanent notification and uses a little battery and data.",
        ) {
            SwitchRow(
                "Alerts on this phone", alertsOn,
                onChange = { on ->
                    scope.launch { app.settings.setViewerAlerts(on) }
                    if (on) {
                        if (account.signedIn == true) AlertService.start(context)
                        if (!Phone.notificationsAllowed(context)) askNotifications()
                    } else {
                        AlertService.stop(context)
                    }
                },
                subtitle = "Which alerts each camera sends is set in that camera's settings.",
            )
            if (alertsOn) {
                RowDivider()
                CheckItem(
                    notifications, "Notifications allowed",
                    if (notifications) "Alerts can appear and sound." else "Alerts cannot be shown. Tap to allow.",
                    askNotifications,
                )
                RowDivider()
                CheckItem(
                    battery, "Battery saving switched off for Vigil",
                    if (battery) "Android will not hold alerts back while the phone sleeps." else "Android may delay alerts by many minutes while the phone sleeps. Tap to allow Vigil to keep checking.",
                ) { Phone.askBattery(context) }
                RowDivider()
                ActionRow("Alert sounds", onClick = { Phone.openNotificationSettings(context) }, subtitle = "Choose the sound for ordinary and critical alerts, and let critical alerts through Do Not Disturb.")
            }
        }

        val background = remember(tick, asked) { HomeGeofence.hasPermission(context) }
        SettingsSection(
            "Home",
            note = "Used only for cameras with \"Arm when I am away\" switched on. Where you are never leaves this phone; cameras are told only \"home\" or \"away\".",
        ) {
            val place = home
            if (place == null) {
                ActionRow(
                    if (findingHome) "Finding this phone…" else "Set home to where I am now",
                    onClick = {
                        if (Phone.has(context, Manifest.permission.ACCESS_FINE_LOCATION)) saveHomeHere()
                        else askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    },
                    subtitle = "Do this while you are at home.",
                )
            } else {
                InfoRow("Home is set", subtitle = "Cameras arm when this phone leaves and disarm when it comes back.")
                RowDivider()
                CheckItem(
                    background, "Location allowed all the time",
                    if (background) "Android tells Vigil when you leave and arrive, even with the app closed." else "Needed so leaving and arriving are noticed with the app closed. Tap, then choose \"Allow all the time\".",
                ) { askBackground.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
                RowDivider()
                ChoiceRow(
                    "How close counts as home",
                    listOf(100f to "100 m", 150f to "150 m", 250f to "250 m", 500f to "500 m"),
                    place.radiusMetres,
                    onChange = { radius ->
                        val changed = place.copy(radiusMetres = radius)
                        scope.launch { app.settings.setHomeLocation(changed) }
                        HomeGeofence.register(context, changed)
                    },
                    subtitle = "Use a bigger distance if cameras arm while you are still at home.",
                )
                RowDivider()
                ActionRow(
                    if (findingHome) "Finding this phone…" else "Move home to where I am now",
                    onClick = {
                        if (Phone.has(context, Manifest.permission.ACCESS_FINE_LOCATION)) saveHomeHere()
                        else askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    },
                )
                RowDivider()
                ActionRow("Remove home", onClick = {
                    HomeGeofence.unregister(context)
                    scope.launch {
                        app.settings.setHomeLocation(null)
                        runCatching { Presence.forget(app) }
                    }
                })
            }
            homeNote?.let {
                RowDivider()
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp))
            }
        }

        SettingsSection(
            "Live view connection",
            note = if (mode == ConnectionMode.AUTOMATIC) {
                "Uses your Wi-Fi when the camera is on it. Away from home, the two phones are introduced through your Drive and then link directly."
            } else {
                "Live video only while this phone is on the same Wi-Fi as the camera. Away from home you get still pictures, and alerts and clips as normal."
            },
        ) {
            ChoiceRow("How this phone reaches cameras", ConnectionMode.entries.map { it to it.label }, mode, onChange = { scope.launch { app.settings.setConnectionMode(it) } })
        }

        val phoneList by app.phones.list.collectAsStateWithLifecycle()
        PhonesSection(app, signedIn = account.signedIn == true, editable = phoneList.mine?.role == PhoneRole.FULL, join = true)

        val secure = remember(tick) { (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isDeviceSecure }
        SettingsSection("Privacy") {
            SwitchRow(
                "Lock Vigil", appLock && secure, { on -> scope.launch { app.settings.setAppLock(on) } },
                subtitle = if (secure) "Ask for your fingerprint, face or the phone's own PIN before showing your cameras. Alerts still arrive while it is locked."
                else "Set a screen lock on this phone first.",
                enabled = secure,
            )
            RowDivider()
            ActionRow("Printable CCTV sign", onClick = { sub = "sign" }, subtitle = "A \"CCTV in operation\" sign with your details, to print or share.")
        }

        AccountSection(
            account, onSignIn,
            onSignOut = {
                AlertService.stop(context)
                scope.launch { app.account.signOut() }
            },
            purpose = "Use the same account as your camera phones.",
            signOutEffect = "This phone will stop showing your cameras and stop receiving alerts until you sign in again.",
        )
        AppearanceSection(app)
        SettingsSection("This phone's job") {
            ActionRow("Use this phone as a camera instead", onClick = onUseAsCamera, subtitle = "Alerts on this phone stop.")
        }
        AboutSection(app, onLicences = { sub = "licences" })
    }
}
