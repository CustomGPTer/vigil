// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleEventEffect
import uk.jj.vigil.core.Updates
import uk.jj.vigil.ui.components.PrimaryButton
import uk.jj.vigil.widget.VigilWidget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.jj.vigil.camera.Deterrents
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uk.jj.vigil.alerts.AlertService
import uk.jj.vigil.alerts.HomeGeofence
import uk.jj.vigil.camera.CameraService
import uk.jj.vigil.camera.EngineHub
import uk.jj.vigil.camera.Restart
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.PhoneRole
import uk.jj.vigil.core.Role
import uk.jj.vigil.core.ThemeChoice
import uk.jj.vigil.drive.GoogleAuth
import uk.jj.vigil.ui.camera.CameraScreen
import uk.jj.vigil.ui.camera.LocalRecordingsScreen
import uk.jj.vigil.ui.onboarding.CameraPermissionsScreen
import uk.jj.vigil.ui.onboarding.CameraSignInScreen
import uk.jj.vigil.ui.onboarding.RoleScreen
import uk.jj.vigil.ui.onboarding.hasCameraPermission
import uk.jj.vigil.ui.settings.CameraPhoneSettingsScreen
import uk.jj.vigil.ui.settings.CameraSettingsScreen
import uk.jj.vigil.ui.settings.PinPrompt
import uk.jj.vigil.ui.settings.ViewerSettingsScreen
import uk.jj.vigil.ui.theme.VigilTheme
import uk.jj.vigil.ui.viewer.LiveScreen
import uk.jj.vigil.ui.viewer.TimelineScreen
import uk.jj.vigil.ui.viewer.ViewerHome

class MainActivity : ComponentActivity() {

    /** Set when a notification or a restart asks the app to go somewhere; read by the screens. */
    private val launch = MutableStateFlow(LaunchRequest())

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        handle(intent)
        // Animated opening on an ordinary cold start from the launcher; never when a notification or a
        // restart brings the app forward to switch a camera on.
        val firstStart = savedInstanceState == null && !openingOff && intent?.action == Intent.ACTION_MAIN &&
            intent?.getStringExtra(EXTRA_OPEN_CAMERA) == null && intent?.getBooleanExtra(Restart.EXTRA_RESUME_CAMERA, false) != true
        setContent {
            var opening by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(firstStart) }
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                VigilRoot(launch)
                if (opening) OpeningScreen("Vigil", "A spare phone as a security camera", androidx.compose.ui.graphics.Color(0xFF0B0D10),
                    androidx.compose.ui.graphics.Color(0xFFECEFF3), androidx.compose.ui.graphics.Color(0xFF4FD1A5), androidx.compose.ui.graphics.Color(0xFF0F1317),
                    onFinished = { opening = false })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        intent ?: return
        val camera = intent.getStringExtra(EXTRA_OPEN_CAMERA)
        if (camera != null) launch.update { it.copy(openCamera = camera, serial = it.serial + 1) }
        if (intent.getBooleanExtra(Restart.EXTRA_RESUME_CAMERA, false)) {
            // Brought forward after a restart so the camera can be switched back on. Allow that over
            // the lock screen, since a camera phone is usually left locked.
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            launch.update { it.copy(resumeCamera = true, serial = it.serial + 1) }
        }
    }

    companion object {
        @JvmStatic var openingOff = false
        const val EXTRA_OPEN_CAMERA = "uk.jj.vigil.extra.OPEN_CAMERA"
    }
}

data class LaunchRequest(val openCamera: String? = null, val resumeCamera: Boolean = false, val serial: Int = 0)

@Composable
private fun VigilRoot(launch: MutableStateFlow<LaunchRequest>) {
    val app = LocalContext.current.applicationContext as VigilApp
    val settings = app.settings
    val scope = rememberCoroutineScope()

    val theme by settings.theme.collectAsStateWithLifecycle(initialValue = ThemeChoice.DARK)
    // null while the saved role is still being read, so the wrong screen never flashes up.
    val role by settings.role.collectAsStateWithLifecycle(initialValue = null)

    // One Google sign-in flow for the whole app.
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        app.account.onConsentResult(result.data)
        app.uploader.kick()
        scope.launch { app.viewerRepo.refresh() }
    }
    val signIn: () -> Unit = {
        scope.launch {
            when (val result = app.account.signIn()) {
                is GoogleAuth.Result.NeedsConsent -> consent.launch(IntentSenderRequest.Builder(result.intent.intentSender).build())
                is GoogleAuth.Result.Token -> {
                    app.uploader.kick()
                    app.viewerRepo.refresh()
                }
                is GoogleAuth.Result.Failed -> Unit
            }
        }
    }
    // Find out quietly whether Drive access was already given on this phone.
    LaunchedEffect(Unit) {
        app.account.ensureToken()
        app.account.loadEmail()
    }
    // Once a day, see whether a newer version has been released.
    LaunchedEffect(Unit) { runCatching { Updates.check(settings, BuildConfig.VERSION_NAME) } }

    VigilTheme(theme) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            when (role) {
                null -> Unit
                Role.NONE -> RoleScreen(onPick = { picked -> scope.launch { settings.setRole(picked) } })
                Role.CAMERA -> CameraRole(
                    app, launch, signIn,
                    onLeave = { scope.launch { settings.setRole(Role.NONE) } },
                    onUseAsViewer = { scope.launch { settings.setRole(Role.VIEWER) } },
                )
                Role.VIEWER -> LockGate(app) {
                    ViewerRole(app, launch, signIn, onUseAsCamera = { scope.launch { settings.setRole(Role.CAMERA) } })
                }
            }
        }
    }
}

private enum class CameraPage { MAIN, PHONE, CAMERA, RECORDINGS }

@Composable
private fun CameraRole(
    app: VigilApp,
    launch: MutableStateFlow<LaunchRequest>,
    signIn: () -> Unit,
    onLeave: () -> Unit,
    onUseAsViewer: () -> Unit,
) {
    val context = LocalContext.current
    val settings = app.settings
    val scope = rememberCoroutineScope()
    var permitted by remember { mutableStateOf(hasCameraPermission(context)) }

    if (!permitted) {
        CameraPermissionsScreen(onDone = { permitted = hasCameraPermission(context) }, onBack = onLeave)
        return
    }

    // Make sure this phone has its camera identity before anything reads it.
    LaunchedEffect(Unit) { settings.currentCamera() }
    val config by settings.camera.collectAsStateWithLifecycle(initialValue = CameraConfig(id = "unset"))
    val account by app.account.state.collectAsStateWithLifecycle()
    val upload by app.uploader.status.collectAsStateWithLifecycle()

    // Set-up, last step: sign in to Google, asked once. null while the saved answer is still being read.
    val signInStepSeen by remember { settings.signInStepSeen.map<Boolean, Boolean?> { it } }.collectAsStateWithLifecycle(initialValue = null)
    LaunchedEffect(account.signedIn) { if (account.signedIn == true) settings.setSignInStepSeen(true) }
    // Give the quiet check for an earlier sign-in a moment to answer, so the step never flashes up for
    // someone who is already signed in.
    val waited by produceState(false) {
        delay(4_000)
        value = true
    }
    if (signInStepSeen == null) return
    if (signInStepSeen == false && account.signedIn != true) {
        if (account.signedIn == false || waited) {
            CameraSignInScreen(
                problem = account.message,
                onSignIn = signIn,
                onSkip = { scope.launch { settings.setSignInStepSeen(true) } },
            )
        }
        return
    }

    // Carry on watching if this camera was watching when the app last closed, or when the phone
    // has just restarted and brought the app forward to do exactly that.
    val request by launch.collectAsStateWithLifecycle()
    LaunchedEffect(request.serial) {
        val wasWatching = settings.watching.first()
        if ((request.resumeCamera || wasWatching) && !EngineHub.state.value.running) CameraService.start(context)
        if (request.resumeCamera) launch.update { it.copy(resumeCamera = false) }
    }

    // null while the saved PIN is still being read: nothing protected can be done until it is known.
    val pinSet by remember { settings.pinHash.map<String?, Boolean?> { it != null } }.collectAsStateWithLifecycle(initialValue = null)
    var page by rememberSaveable { mutableStateOf(CameraPage.MAIN) }
    var locked by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    val guard: (String, () -> Unit) -> Unit = { reason, action ->
        when (pinSet) {
            null -> Unit
            false -> action()
            true -> locked = reason to action
        }
    }

    when (page) {
        CameraPage.MAIN -> CameraScreen(
            config = config,
            store = app.eventStore,
            onStart = { CameraService.start(context) },
            onStop = { guard("Enter the PIN to stop this camera.") { CameraService.stop(context) } },
            onArmedChange = { armed ->
                val change = {
                    EngineHub.engine?.armManually(armed)
                    scope.launch { settings.updateCamera { it.copy(armed = armed) } }
                    Unit
                }
                if (armed) change() else guard("Enter the PIN to disarm this camera.", change)
            },
            onSwitchLens = { guard("Enter the PIN to switch lens.") { scope.launch { settings.updateCamera { it.copy(useFrontLens = !it.useFrontLens) } } } },
            onSettings = { guard("Enter the PIN to open settings.") { page = CameraPage.PHONE } },
            account = account,
            upload = upload,
            onSignIn = signIn,
            onRecordings = { guard("Enter the PIN to see this phone's recordings.") { page = CameraPage.RECORDINGS } },
        )

        CameraPage.RECORDINGS -> LocalRecordingsScreen(app = app, rollingOn = config.rollingStorageGb > 0, onBack = { page = CameraPage.MAIN })

        CameraPage.PHONE -> CameraPhoneSettingsScreen(
            app = app,
            account = account,
            config = config,
            onConfigChange = { changed -> scope.launch { settings.updateCamera { changed } } },
            onBack = { page = CameraPage.MAIN },
            onCameraSettings = { page = CameraPage.CAMERA },
            onSignIn = signIn,
            onUseAsViewer = {
                CameraService.stop(context)
                onUseAsViewer()
            },
        )

        CameraPage.CAMERA -> {
            // The picture to draw zones on: a fresh still from the running camera.
            val still by produceState<Bitmap?>(null) {
                while (true) {
                    EngineHub.engine?.freshStill(maxAgeMs = 10_000)?.let { value = it }
                    delay(1_500)
                }
            }
            CameraSettingsScreen(
                config = config,
                onChange = { changed -> scope.launch { settings.updateCamera { changed } } },
                still = still,
                onBack = { page = CameraPage.PHONE },
                notice = if (EngineHub.state.collectAsStateWithLifecycle().value.running) null else "Start watching to draw zones on the live picture.",
                onVoiceRecorded = { file ->
                    withContext(Dispatchers.IO) { runCatching { file.copyTo(Deterrents.warningFile(context), overwrite = true) }.isSuccess }
                },
            )
        }
    }

    locked?.let { (reason, action) ->
        PinPrompt(
            reason = reason,
            check = { settings.checkPin(it) },
            onCorrect = { locked = null; action() },
            onDismiss = { locked = null },
        )
    }
}

/**
 * The optional app lock for a viewer phone: nothing is shown until the user proves who they are with
 * a fingerprint, face or the phone's own PIN. It locks again after a minute in the background.
 */
@Composable
private fun LockGate(app: VigilApp, content: @Composable () -> Unit) {
    val activity = LocalActivity.current
    val context = LocalContext.current
    // null while the saved choice is still being read, so nothing flashes up unlocked.
    val lockOn by remember { app.settings.appLock.map<Boolean, Boolean?> { it } }.collectAsStateWithLifecycle(initialValue = null)
    var unlocked by remember { mutableStateOf(false) }
    var leftAt by remember { mutableLongStateOf(0L) }
    var asking by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { leftAt = SystemClock.elapsedRealtime() }
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        if (leftAt != 0L && SystemClock.elapsedRealtime() - leftAt > RELOCK_AFTER_MS) unlocked = false
    }
    // While the lock is in use, keep the cameras out of the recent-apps picture too.
    DisposableEffect(lockOn, activity) {
        val window = activity?.window
        if (lockOn == true) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE) else window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    // A phone whose screen lock has since been removed has nothing to check against.
    val secure = remember(lockOn, unlocked) { (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isDeviceSecure }
    when {
        lockOn == null -> Unit
        lockOn == false || unlocked || !secure -> content()
        else -> {
            LaunchedEffect(attempt) {
                val host = activity ?: return@LaunchedEffect
                if (asking) return@LaunchedEffect
                asking = true
                AppLock.ask(host) { passed ->
                    asking = false
                    if (passed) unlocked = true
                }
            }
            Column(
                Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.Rounded.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(48.dp))
                Spacer(Modifier.height(20.dp))
                Text("Vigil is locked", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(8.dp))
                Text("Alerts still arrive while it is locked.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(28.dp))
                PrimaryButton("Unlock", onClick = { attempt++ })
            }
        }
    }
}

private const val RELOCK_AFTER_MS = 60_000L

private enum class ViewerPage { HOME, SETTINGS }

@Composable
private fun ViewerRole(app: VigilApp, launch: MutableStateFlow<LaunchRequest>, signIn: () -> Unit, onUseAsCamera: () -> Unit) {
    val context = LocalContext.current
    val account by app.account.state.collectAsStateWithLifecycle()
    val cameras by app.viewerRepo.list.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var page by rememberSaveable { mutableStateOf(ViewerPage.HOME) }
    var recordings by rememberSaveable { mutableStateOf(false) }

    // Keep the home-screen widget and quick-settings tile in step with what is shown here.
    LaunchedEffect(cameras.cameras.map { it.armed to it.paused }) { VigilWidget.refresh(context) }

    // Tapping an alert opens that camera.
    val request by launch.collectAsStateWithLifecycle()
    LaunchedEffect(request.serial) {
        request.openCamera?.let { id ->
            open = id
            recordings = false
            page = ViewerPage.HOME
            launch.update { it.copy(openCamera = null) }
        }
    }

    // Keep the list fresh while the app is showing and the user is signed in.
    val signedIn = account.signedIn == true
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(signedIn, lifecycleOwner) {
        if (signedIn) lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { app.viewerRepo.run() }
    }

    // This phone's place on the household's list, and its role. Re-read each minute so a change made
    // on another phone takes effect here without restarting the app.
    LaunchedEffect(signedIn, lifecycleOwner) {
        if (signedIn) lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                runCatching { app.phones.refresh(join = true) }
                delay(60_000)
            }
        }
    }
    val phoneList by app.phones.list.collectAsStateWithLifecycle()
    // Until Drive has answered, go by what this phone's role was last time.
    val rememberedRole by produceState<PhoneRole?>(null) { value = app.settings.lastRole() }
    val currentRole = phoneList.mine?.role
    LaunchedEffect(currentRole) { if (currentRole != null) app.settings.setLastRole(currentRole) }
    val fullControl = (if (phoneList.loaded) currentRole else rememberedRole) == PhoneRole.FULL

    // The always-on alert checker, and the place Android watches for arm-when-away.
    val alertsOn by app.settings.viewerAlerts.collectAsStateWithLifecycle(initialValue = false)
    LaunchedEffect(signedIn, alertsOn) { if (signedIn && alertsOn) AlertService.start(context) }
    LaunchedEffect(Unit) { app.settings.homeLocation.first()?.let { HomeGeofence.register(context, it) } }

    // Alerts are no use if Android may not show them: ask once.
    var askedNotifications by rememberSaveable { mutableStateOf(false) }
    val notificationAsk = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(signedIn, alertsOn) {
        val needed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (signedIn && alertsOn && needed && !askedNotifications) {
            askedNotifications = true
            notificationAsk.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // A newer version, if one has been released and the user has not already waved it away.
    val scope = rememberCoroutineScope()
    val latest by app.settings.latestVersion.collectAsStateWithLifecycle(initialValue = null)
    val dismissed by app.settings.updateDismissed.collectAsStateWithLifecycle(initialValue = null)
    val newVersion = latest?.takeIf { Updates.isNewer(it, BuildConfig.VERSION_NAME) && it != dismissed }

    val watching = open
    if (watching != null) {
        // Recordings replace live view rather than sit on top of it, so the camera's sound stops.
        if (recordings) {
            TimelineScreen(app, watching, fullControl, onBack = { recordings = false })
        } else {
            LiveScreen(app, watching, fullControl, onBack = { open = null }, onRecordings = { recordings = true })
        }
        return
    }

    when (page) {
        ViewerPage.HOME -> ViewerHome(
            account = account,
            cameras = cameras,
            onSignIn = signIn,
            onOpen = { open = it; recordings = false },
            onSettings = { page = ViewerPage.SETTINGS },
            update = newVersion,
            onUpdate = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Updates.DOWNLOAD_PAGE.toUri())) } },
            onDismissUpdate = { newVersion?.let { version -> scope.launch { app.settings.dismissUpdate(version) } } },
        )

        ViewerPage.SETTINGS -> ViewerSettingsScreen(
            app = app,
            account = account,
            onBack = { page = ViewerPage.HOME },
            onSignIn = signIn,
            onUseAsCamera = {
                AlertService.stop(context)
                HomeGeofence.unregister(context)
                onUseAsCamera()
            },
        )
    }
}
