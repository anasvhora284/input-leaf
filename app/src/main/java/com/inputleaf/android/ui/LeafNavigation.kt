package com.inputleaf.android.ui

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inputleaf.android.inject.PointerDevice
import com.inputleaf.android.inject.MouseSpeed
import com.inputleaf.android.inject.ScrollSpeed
import com.inputleaf.android.network.ConnectionTransportPolicy
import com.inputleaf.android.ui.components.UpdateAvailableDialog
import com.inputleaf.android.ui.components.WhatsNewDialog
import com.inputleaf.android.update.UpdateChannel
import com.inputleaf.android.update.UpdateCheckResult
import com.inputleaf.android.util.BatteryOptimizationHelper

private data class NavItem(
    val label: String,
    val icon: ImageVector,
    val route: String,
)

private sealed class LeafRoute(val key: String) {
    data object Home : LeafRoute("main")
    data object Servers : LeafRoute("servers")
    data object Setup : LeafRoute("setup")
    data object Settings : LeafRoute("settings")
}

@Composable
fun LeafNavigation(viewModel: MainViewModel) {
    var screen by remember { mutableStateOf(LeafRoute.Home.key) }
    val context = LocalContext.current
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val pendingConnectIp by viewModel.pendingConnectIp.collectAsStateWithLifecycle()
    val discoveredServers by viewModel.discoveredServers.collectAsStateWithLifecycle()
    val scannedServers by viewModel.scannedServers.collectAsStateWithLifecycle()
    val savedServers by viewModel.savedServers.collectAsState(initial = emptySet())
    val serverNames by viewModel.serverNames.collectAsState(initial = emptyMap())
    val isScanning by viewModel.isScanning.collectAsStateWithLifecycle()
    val screenName by viewModel.screenName.collectAsState(initial = "android-phone")
    val autoConnect by viewModel.autoConnect.collectAsState(initial = true)
    val keepReconnecting by viewModel.keepReconnecting.collectAsState(initial = false)
    val showCursor by viewModel.showCursor.collectAsState(initial = true)
    val canDrawOverlays by viewModel.canDrawOverlays.collectAsStateWithLifecycle()
    val batteryOptimizationExempt by viewModel.batteryOptimizationExempt.collectAsStateWithLifecycle()
    val fingerprints by viewModel.fingerprints.collectAsState(initial = emptyMap())
    val shizukuStatus by viewModel.shizukuStatus.collectAsStateWithLifecycle()
    val rootStatus by viewModel.rootStatus.collectAsStateWithLifecycle()
    val themeMode by viewModel.themeMode.collectAsState(initial = "SYSTEM")
    val onboardingComplete by viewModel.onboardingComplete.collectAsState(initial = true)
    val mouseEnabled by viewModel.mouseEnabled.collectAsState(initial = true)
    val keyboardEnabled by viewModel.keyboardEnabled.collectAsState(initial = true)
    val favoriteServers by viewModel.favoriteServers.collectAsState(initial = emptySet())
    val inputMethod by viewModel.inputMethod.collectAsState(initial = "auto")
    val connectionTransportPolicy by viewModel.connectionTransportPolicy.collectAsState(
        initial = ConnectionTransportPolicy.AUTO
    )
    val clientCertificateSummary by viewModel.clientCertificateSummary.collectAsStateWithLifecycle()
    val cursorLook by viewModel.cursorLook.collectAsState(initial = com.inputleaf.android.service.CursorLook())
    val pointerDevice by viewModel.pointerDevice.collectAsState(initial = PointerDevice.MOUSE)
    val keepDevicesAttached by viewModel.keepDevicesAttached.collectAsState(initial = false)
    val mouseSpeed by viewModel.mouseSpeed.collectAsState(initial = MouseSpeed.default)
    val pointerAids by viewModel.pointerAids.collectAsState(initial = com.inputleaf.android.service.PointerAids())
    val scrollSpeed by viewModel.scrollSpeed.collectAsState(initial = ScrollSpeed.default)
    val shizukuAvailable by viewModel.shizukuAvailable.collectAsState(initial = false)
    val rootGranted by viewModel.rootGranted.collectAsState(initial = false)
    val rootUsable by viewModel.rootUsable.collectAsState(initial = false)
    val accessibilityAvailable by viewModel.accessibilityAvailable.collectAsState(initial = false)
    val activeMethod by viewModel.activeMethod.collectAsState()
    val imeEnabled by viewModel.imeEnabled.collectAsStateWithLifecycle(initialValue = false)
    val updateCheckResult by viewModel.updateCheckResult.collectAsStateWithLifecycle()
    val updateDownload by viewModel.updateDownload.collectAsStateWithLifecycle()
    val updateInstallStatus by viewModel.updateInstallStatus.collectAsStateWithLifecycle()
    val isCheckingUpdate by viewModel.isCheckingUpdate.collectAsStateWithLifecycle()
    val updateChannel by viewModel.updateChannel.collectAsState(initial = UpdateChannel.STABLE)
    // True until loaded, so the question doesn't flash up for someone who already answered.
    val checkUpdatesOnStart by viewModel.checkUpdatesOnStart.collectAsState(initial = true)
    val autoScan by viewModel.autoScan.collectAsState(initial = true)
    val unencrypted by viewModel.unencrypted.collectAsState(initial = false)
    val whatsNewChangelog by viewModel.whatsNewChangelog.collectAsStateWithLifecycle()

    var pendingClientCertificateUri by remember { mutableStateOf<Uri?>(null) }
    val clientCertificatePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        pendingClientCertificateUri = uri
    }

    var pendingFpRequest by remember { mutableStateOf<MainViewModel.FingerprintRequest?>(null) }
    LaunchedEffect(Unit) {
        viewModel.fingerprintRequest.collect { request -> pendingFpRequest = request }
    }
    pendingFpRequest?.let { req ->
        FingerprintDialog(
            fingerprint = req.newFp,
            oldFingerprint = req.oldFp,
            onConfirm = { viewModel.respondToFingerprint(req, true); pendingFpRequest = null },
            onDismiss = { viewModel.respondToFingerprint(req, false); pendingFpRequest = null },
        )
    }

    pendingClientCertificateUri?.let { uri ->
        var password by remember(uri) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = {
                password = ""
                pendingClientCertificateUri = null
            },
            title = { Text("Import Client Certificate") },
            text = {
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("PKCS12 password") },
                    supportingText = {
                        Text("The certificate is encrypted with Android Keystore after validation.")
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.importClientCertificate(uri, password)
                        password = ""
                        pendingClientCertificateUri = null
                    }
                ) {
                    Text("Import")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        password = ""
                        pendingClientCertificateUri = null
                    }
                ) {
                    Text("Cancel")
                }
            },
        )
    }

    whatsNewChangelog?.let { changelog ->
        WhatsNewDialog(
            changelog = changelog,
            onDismiss = { viewModel.dismissWhatsNew() }
        )
    }

    LaunchedEffect(updateCheckResult) {
        when (val result = updateCheckResult) {
            is UpdateCheckResult.UpToDate -> {
                Toast.makeText(
                    context,
                    "Input Leaf is up to date (v${result.currentVersion})",
                    Toast.LENGTH_SHORT
                ).show()
                viewModel.dismissUpdateDialog()
            }
            is UpdateCheckResult.Error -> {
                Toast.makeText(
                    context,
                    "Could not check updates: ${result.message}",
                    Toast.LENGTH_SHORT
                ).show()
                viewModel.dismissUpdateDialog()
            }
            else -> {}
        }
    }

    (updateCheckResult as? UpdateCheckResult.UpdateAvailable)?.let { update ->
        UpdateAvailableDialog(
            latestVersion = update.latestVersion,
            changelog = update.changelog,
            isFdroid = update.isFdroid,
            onUpdate = {
                viewModel.dismissUpdateDialog()
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.updateUrl)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } catch (_: Exception) {
                    if (update.isFdroid) {
                        try {
                            context.startActivity(
                                Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse("https://f-droid.org/packages/com.inputleaf.android/")
                                ).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                            )
                        } catch (_: Exception) {
                            Toast.makeText(context, "Could not open F-Droid store", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(context, "Could not open browser", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onDismiss = { viewModel.dismissUpdateDialog() },
            canInstallInApp = update.apk != null,
            download = updateDownload,
            installStatus = updateInstallStatus,
            onDownload = { update.apk?.let(viewModel::downloadUpdate) },
            onInstall = viewModel::installUpdate,
        )
    }

    if (!onboardingComplete) {
        OnboardingScreen(
            shizukuStatus = shizukuStatus,
            rootStatus = rootStatus,
            accessibilityAvailable = accessibilityAvailable,
            canDrawOverlays = canDrawOverlays,
            batteryOptimizationExempt = batteryOptimizationExempt,
            imeEnabled = imeEnabled,
            onRequestShizukuPermission = { viewModel.requestShizukuPermission() },
            onRequestRootAccess = { viewModel.requestRootAccess() },
            onRequestOverlayPermission = {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}"),
                    ),
                )
            },
            onRequestBatteryOptimization = { BatteryOptimizationHelper.requestExemption(context) },
            onRequestImeSetup = { openImeSetup(context) },
            onRequestAccessibilityService = { openAccessibilitySettings(context) },
            onComplete = { viewModel.completeOnboarding() },
        )
        return
    }

    val navItems = listOf(
        NavItem("Home", Icons.Rounded.Home, LeafRoute.Home.key),
        NavItem("Servers", Icons.Rounded.Dns, LeafRoute.Servers.key),
        NavItem("Permissions", Icons.Rounded.Shield, LeafRoute.Setup.key),
        NavItem("Settings", Icons.Rounded.Settings, LeafRoute.Settings.key),
    )
    val selectedIndex = navItems.indexOfFirst { it.route == screen }.coerceAtLeast(0)

    Scaffold(
        bottomBar = {
            ShortNavigationBar {
                navItems.forEachIndexed { index, item ->
                    ShortNavigationBarItem(
                        icon = { Icon(item.icon, contentDescription = item.label) },
                        label = { Text(item.label) },
                        selected = selectedIndex == index,
                        onClick = { screen = item.route },
                    )
                }
            }
        },
        contentWindowInsets = WindowInsets(0),
    ) { innerPadding ->
        Box(Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding)) {
            when (screen) {
                LeafRoute.Home.key -> MainScreen(
                    connectionState = connectionState,
                    discoveredServers = discoveredServers,
                    isScanning = isScanning,
                    screenName = screenName,
                    shizukuStatus = shizukuStatus,
                    rootStatus = rootStatus,
                    accessibilityAvailable = accessibilityAvailable,
                    mouseEnabled = mouseEnabled,
                    keyboardEnabled = keyboardEnabled,
                    favoriteServers = favoriteServers,
                    onScan = { viewModel.scan() },
                    onConnect = { viewModel.connect(it) },
                    onDisconnect = { viewModel.disconnect() },
                    onAddManual = { viewModel.addManualServer(it) },
                    onRequestShizukuPermission = { viewModel.requestShizukuPermission() },
                    onRequestRootAccess = { viewModel.requestRootAccess() },
                    onRequestAccessibilityService = { openAccessibilitySettings(context) },
                    onScreenNameChange = { viewModel.saveScreenName(it) },
                    onToggleMouse = { viewModel.toggleMouseEnabled(it) },
                    onToggleKeyboard = { viewModel.toggleKeyboardEnabled(it) },
                    pendingConnectIp = pendingConnectIp,
                    unencrypted = unencrypted,
                    askAboutUpdates = checkUpdatesOnStart == null,
                    onAnswerAboutUpdates = { viewModel.saveCheckUpdatesOnStart(it) },
                )
                LeafRoute.Servers.key -> ServerListScreen(
                    connectionState = connectionState,
                    scannedServers = scannedServers,
                    isScanning = isScanning,
                    favoriteServers = favoriteServers,
                    onScan = { viewModel.scan() },
                    onConnect = { viewModel.connect(it) },
                    onAddManual = { viewModel.addManualServer(it) },
                    onToggleFavorite = { viewModel.toggleFavoriteServer(it) },
                    savedServerIps = savedServers,
                    serverNames = serverNames,
                    onRemoveSavedServer = { viewModel.removeSavedServer(it) },
                    pendingConnectIp = pendingConnectIp,
                )
                LeafRoute.Setup.key -> SetupScreen(
                    activeMethod = activeMethod,
                    shizukuStatus = shizukuStatus,
                    rootStatus = rootStatus,
                    accessibilityAvailable = accessibilityAvailable,
                    canDrawOverlays = canDrawOverlays,
                    batteryOptimizationExempt = batteryOptimizationExempt,
                    imeEnabled = imeEnabled,
                    onRequestShizukuPermission = { viewModel.requestShizukuPermission() },
                    onRequestRootAccess = { viewModel.requestRootAccess() },
                    onRequestOverlayPermission = {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}"),
                            ),
                        )
                    },
                    onRequestBatteryOptimization = { BatteryOptimizationHelper.requestExemption(context) },
                    onRequestAccessibilityService = { openAccessibilitySettings(context) },
                    onRequestImeSetup = { openImeSetup(context) },
                )
                LeafRoute.Settings.key -> SettingsScreen(
                    screenName = screenName,
                    autoConnect = autoConnect,
                    keepReconnecting = keepReconnecting,
                    showCursor = showCursor,
                    themeMode = themeMode,
                    inputMethod = inputMethod,
                    connectionTransportPolicy = connectionTransportPolicy,
                    cursorLook = cursorLook,
                    pointerDevice = pointerDevice,
                    mouseSpeed = mouseSpeed,
                    scrollSpeed = scrollSpeed,
                    pointerAids = pointerAids,
                    keepDevicesAttached = keepDevicesAttached,
                    shizukuAvailable = shizukuAvailable,
                    rootGranted = rootGranted,
                    rootUsable = rootUsable,
                    accessibilityAvailable = accessibilityAvailable,
                    canDrawOverlays = canDrawOverlays,
                    fingerprints = fingerprints,
                    serverNames = serverNames,
                    clientCertificateSummary = clientCertificateSummary,
                    onScreenNameChange = { viewModel.saveScreenName(it) },
                    onAutoConnectChange = { viewModel.saveAutoConnect(it) },
                    onKeepReconnectingChange = { viewModel.saveKeepReconnecting(it) },
                    onShowCursorChange = { viewModel.saveShowCursor(it) },
                    onThemeModeChange = { viewModel.saveThemeMode(it) },
                    onInputMethodChange = { viewModel.saveInputMethod(it) },
                    onConnectionTransportPolicyChange = {
                        viewModel.saveConnectionTransportPolicy(it)
                    },
                    onCursorLookChange = { viewModel.saveCursorLook(it) },
                    onPointerDeviceChange = { viewModel.savePointerDevice(it) },
                    onMouseSpeedChange = { viewModel.saveMouseSpeed(it) },
                    onScrollSpeedChange = { viewModel.saveScrollSpeed(it) },
                    onPointerAidsChange = { viewModel.savePointerAids(it) },
                    onKeepDevicesAttachedChange = { viewModel.saveKeepDevicesAttached(it) },
                    onRequestOverlayPermission = {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}"),
                            ),
                        )
                    },
                    onDeleteFingerprint = { viewModel.deleteFingerprint(it) },
                    onImportClientCertificate = {
                        clientCertificatePicker.launch(
                            arrayOf(
                                "application/x-pkcs12",
                                "application/pkcs12",
                                "application/octet-stream",
                            )
                        )
                    },
                    onRegenerateClientCertificate = { viewModel.regenerateClientCertificate() },
                    isCheckingUpdate = isCheckingUpdate,
                    onCheckForUpdates = { viewModel.checkForUpdates(manual = true) },
                    onShareLogs = viewModel::shareDebugLogs,
                    receivePrereleases = updateChannel == UpdateChannel.PRERELEASE,
                    onReceivePrereleasesChange = { on ->
                        viewModel.saveUpdateChannel(if (on) UpdateChannel.PRERELEASE else UpdateChannel.STABLE)
                    },
                    checkUpdatesOnStart = checkUpdatesOnStart == true,
                    onCheckUpdatesOnStartChange = { viewModel.saveCheckUpdatesOnStart(it) },
                    autoScan = autoScan,
                    onAutoScanChange = { viewModel.saveAutoScan(it) },
                    onBack = { screen = LeafRoute.Home.key },
                )
            }
        }
    }
}

private fun openImeSetup(context: android.content.Context) {
    context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
    Toast.makeText(
        context,
        "Turn on Input Leaf Keyboard. It is used only while your mouse is on this screen.",
        Toast.LENGTH_LONG,
    ).show()
}

private fun openAccessibilitySettings(context: android.content.Context) {
    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
        val comp = ComponentName(
            context.packageName,
            com.inputleaf.android.inject.AccessibilityInputService::class.java.name,
        )
        putExtra(
            ":settings:show_fragment_args",
            android.os.Bundle().apply {
                putString(":settings:fragment_args_key", comp.flattenToString())
            },
        )
    }
    context.startActivity(intent)
}
