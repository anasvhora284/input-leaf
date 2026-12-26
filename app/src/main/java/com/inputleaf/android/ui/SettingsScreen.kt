package com.inputleaf.android.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.inputleaf.android.service.CursorColor
import com.inputleaf.android.ui.components.ColorPickerDialog
import com.inputleaf.android.service.CursorHotspot
import com.inputleaf.android.service.CursorLook
import com.inputleaf.android.service.CursorSize
import com.inputleaf.android.service.PointerAids
import com.inputleaf.android.util.isDwellClickOn
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.inputleaf.android.R
import com.inputleaf.android.inject.PointerDevice
import com.inputleaf.android.inject.MouseSpeed
import com.inputleaf.android.inject.ScrollSpeed
import com.inputleaf.android.network.ClientCertificateSummary
import com.inputleaf.android.network.ConnectionTransportPolicy
import com.inputleaf.android.network.TlsFingerprintManager
import com.inputleaf.android.ui.components.CircularAvatar
import com.inputleaf.android.ui.components.ConnectedChoiceRow
import com.inputleaf.android.ui.components.SectionHeader
import com.inputleaf.android.ui.components.SettingsBadgeRow
import com.inputleaf.android.ui.components.SettingsGroup
import com.inputleaf.android.ui.components.HelpButton
import com.inputleaf.android.ui.components.SettingsRow
import com.inputleaf.android.ui.components.SettingsSpeedRow
import com.inputleaf.android.ui.components.SettingsSwitchRow
import com.inputleaf.android.ui.components.TrustedServersSheet
import com.inputleaf.android.update.InstallSource
import com.inputleaf.android.update.UpdateService

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsScreen(
    screenName: String,
    autoConnect: Boolean,
    keepReconnecting: Boolean = false,
    showCursor: Boolean,
    themeMode: String,
    inputMethod: String,
    connectionTransportPolicy: ConnectionTransportPolicy,
    cursorLook: CursorLook,
    pointerDevice: PointerDevice,
    mouseSpeed: Int = MouseSpeed.default,
    scrollSpeed: Int = ScrollSpeed.default,
    pointerAids: PointerAids = PointerAids(),
    keepDevicesAttached: Boolean = false,
    shizukuAvailable: Boolean,
    rootGranted: Boolean,
    rootUsable: Boolean,
    accessibilityAvailable: Boolean,
    canDrawOverlays: Boolean,
    fingerprints: Map<String, String>,
    serverNames: Map<String, String> = emptyMap(),
    clientCertificateSummary: ClientCertificateSummary?,
    onScreenNameChange: (String) -> Unit,
    onAutoConnectChange: (Boolean) -> Unit,
    onKeepReconnectingChange: (Boolean) -> Unit = {},
    onShowCursorChange: (Boolean) -> Unit,
    onThemeModeChange: (String) -> Unit,
    onInputMethodChange: (String) -> Unit,
    onConnectionTransportPolicyChange: (ConnectionTransportPolicy) -> Unit,
    onCursorLookChange: (CursorLook) -> Unit,
    onPointerDeviceChange: (PointerDevice) -> Unit,
    onMouseSpeedChange: (Int) -> Unit = {},
    onScrollSpeedChange: (Int) -> Unit = {},
    onPointerAidsChange: (PointerAids) -> Unit = {},
    onKeepDevicesAttachedChange: (Boolean) -> Unit = {},
    onRequestOverlayPermission: () -> Unit,
    onDeleteFingerprint: (String) -> Unit,
    onImportClientCertificate: () -> Unit,
    onRegenerateClientCertificate: () -> Unit,
    isCheckingUpdate: Boolean = false,
    onCheckForUpdates: () -> Unit = {},
    onShareLogs: () -> Unit = {},
    receivePrereleases: Boolean = false,
    onReceivePrereleasesChange: (Boolean) -> Unit = {},
    checkUpdatesOnStart: Boolean = false,
    onCheckUpdatesOnStartChange: (Boolean) -> Unit = {},
    autoScan: Boolean = true,
    onAutoScanChange: (Boolean) -> Unit = {},
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val cursorAvailable = canDrawOverlays || accessibilityAvailable
    val versionName = remember(context) { UpdateService.getCurrentVersion(context) }
    val installSource = remember(context) { UpdateService.getInstallSource(context) }
    val installSourceLabel = remember(installSource) {
        when (installSource) {
            InstallSource.FDROID -> "Installed via F-Droid"
            InstallSource.PLAY_STORE -> "Installed via Play Store"
            InstallSource.GITHUB -> "Installed via GitHub / Direct APK"
        }
    }

    var showEditNameDialog by remember { mutableStateOf(false) }
    var showInputMethodDialog by remember { mutableStateOf(false) }
    var showTransportPolicyDialog by remember { mutableStateOf(false) }
    var showCursorStyleDialog by remember { mutableStateOf(false) }
    var showCustomCursorColor by remember { mutableStateOf(false) }
    var showLocalFingerprint by remember { mutableStateOf(false) }
    var showRegenerateConfirm by remember { mutableStateOf(false) }
    var showTrustedServersSheet by remember { mutableStateOf(false) }
    var showAuthorDialog by remember { mutableStateOf(false) }

    // Read again after a trip to Android's settings, where it is changed.
    var dwellClick by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        dwellClick = isDwellClickOn(context)
        onPauseOrDispose { }
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    // Shizuku and root move Android's own pointer: the overlay cursor and its look only
    // apply in Accessibility mode, and Mouse/Stylus only to the privileged HID devices.
    val usesPrivilegedInput = (shizukuAvailable || rootGranted) &&
        (inputMethod == "auto" || inputMethod == "shizuku" || inputMethod == "root")
    // Simple pointer has no HID device, so Input Leaf's own overlay cursor is drawn.
    val usesOverlayCursor = !usesPrivilegedInput || pointerDevice == PointerDevice.SIMPLE
    val cursorBroken = usesOverlayCursor && !cursorAvailable

    var pageName by rememberSaveable { mutableStateOf<String?>(null) }
    val page = pageName?.let(SettingsPage::valueOf)
    val goBack = { pageName = page?.parent?.name }
    BackHandler(enabled = page != null) { goBack() }
    // A fresh page starts with the large app bar expanded.
    LaunchedEffect(page) { scrollBehavior.state.heightOffset = 0f }

    val overlayNotice: @Composable () -> Unit = {
        NoticeCard(
            icon = Icons.Rounded.Warning,
            title = "Overlay or Accessibility required",
            body = "Grant overlay permission or enable Accessibility Service to show the cursor",
            containerColor = MaterialTheme.colorScheme.errorContainer,
            action = {
                TextButton(onClick = onRequestOverlayPermission) { Text("Grant Permission") }
            },
        )
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(page?.title ?: "Settings") },
                navigationIcon = {
                    IconButton(onClick = { if (page != null) goBack() else onBack() }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back")
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        }
    ) { padding ->
        AnimatedContent(
            targetState = page,
            modifier = Modifier.padding(padding),
            transitionSpec = {
                val forward = targetState?.parent == initialState && targetState != null
                val dir = if (forward) 1 else -1
                (slideInHorizontally { it * dir } + fadeIn()) togetherWith
                    (slideOutHorizontally { -it * dir } + fadeOut())
            },
            label = "settingsPage",
        ) { current ->
            // A new scroll state per page puts every page back at the top.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (current) {
                    null -> {
                        SettingsHeaderCard(
                            versionName = versionName,
                            screenName = screenName,
                            onClick = { showEditNameDialog = true },
                        )
                        val tiles = listOf(
                            SettingsTileData(
                                SettingsPage.Connection, Icons.Rounded.Sync,
                                "Auto-connect ${if (autoConnect) "on" else "off"} · Reconnect ${if (keepReconnecting) "on" else "off"}",
                            ),
                            SettingsTileData(
                                SettingsPage.Input, Icons.Rounded.Keyboard,
                                if (usesPrivilegedInput) {
                                    val method = when (inputMethod) {
                                        "shizuku" -> "Shizuku"
                                        "root" -> "Root"
                                        else -> if (rootGranted && !shizukuAvailable) "Root" else "Shizuku"
                                    }
                                    "$method · ${when (pointerDevice) {
                                        PointerDevice.STYLUS -> "Stylus"
                                        PointerDevice.SIMPLE -> "Simple"
                                        else -> "Mouse"
                                    }}"
                                } else {
                                    "Accessibility · Cursor ${if (showCursor) "on" else "off"}"
                                },
                            ),
                            SettingsTileData(
                                SettingsPage.Security, Icons.Rounded.VerifiedUser,
                                if (fingerprints.isEmpty()) "No trusted servers" else
                                    "${fingerprints.size} trusted server${if (fingerprints.size != 1) "s" else ""}",
                            ),
                            SettingsTileData(
                                SettingsPage.Updates, Icons.Rounded.SystemUpdate,
                                if (installSource == InstallSource.FDROID) "v$versionName" else
                                    "v$versionName · Pre-release ${if (receivePrereleases) "on" else "off"}",
                            ),
                            SettingsTileData(SettingsPage.Help, Icons.Rounded.Info, "Logs, issues, GitHub"),
                        )
                        // A non-lazy grid: two tiles per row, a lone last tile spans the full width.
                        tiles.chunked(2).forEach { rowTiles ->
                            Row(
                                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                rowTiles.forEach { tile ->
                                    SettingsTile(
                                        tile = tile,
                                        onClick = { pageName = tile.page.name },
                                        modifier = Modifier.weight(1f).fillMaxHeight(),
                                    )
                                }
                            }
                        }
                        // A broken cursor setup would otherwise hide inside the Input page.
                        if (cursorBroken) overlayNotice()

                        SectionHeader("Appearance")
                        SettingsGroup {
                            row { shapes ->
                                SegmentedListItem(
                                    shapes = shapes,
                                    leadingContent = {
                                        CircularAvatar(
                                            icon = Icons.Rounded.Palette,
                                            size = 40.dp,
                                            iconSize = 22.dp,
                                            backgroundColor = MaterialTheme.colorScheme.secondaryContainer,
                                        )
                                    },
                                    supportingContent = {
                                        ConnectedChoiceRow(
                                            options = listOf("SYSTEM" to "System", "LIGHT" to "Light", "DARK" to "Dark"),
                                            selected = themeMode,
                                            onSelect = onThemeModeChange,
                                            modifier = Modifier.padding(top = 8.dp),
                                        )
                                    },
                                ) {
                                    Text("Theme")
                                }
                            }
                        }

                        SettingsGroup {
                            row { shapes ->
                                SettingsRow(
                                    icon = Icons.Rounded.Person,
                                    title = "Anas Vhora",
                                    subtitle = "Author · Connect & socials",
                                    shapes = shapes,
                                    onClick = { showAuthorDialog = true }
                                )
                            }
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 20.dp, bottom = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "Made with ",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Icon(
                                    imageVector = Icons.Rounded.Favorite,
                                    contentDescription = "Love",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = " by",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { openUrl(context, "https://github.com/anasvhora284") }) {
                                    Text("Anas Vhora")
                                }
                                Text(
                                    text = "&",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                TextButton(onClick = { openUrl(context, "https://github.com/anasvhora284/input-leaf/graphs/contributors") }) {
                                    Text("input-leaf contributors")
                                }
                            }
                        }
                    }
                    SettingsPage.Connection -> {
                        SettingsGroup {
                            row { shapes ->
                                SettingsSwitchRow(
                                    icon = Icons.Rounded.PlayArrow,
                                    title = "Auto-connect on launch",
                                    checked = autoConnect,
                                    onCheckedChange = onAutoConnectChange,
                                    shapes = shapes,
                                )
                            }
                            row { shapes ->
                                SettingsRow(
                                    icon = Icons.Rounded.Lock,
                                    title = "Connection security",
                                    subtitle = when (connectionTransportPolicy) {
                                        ConnectionTransportPolicy.AUTO -> "Auto (recommended)"
                                        ConnectionTransportPolicy.TLS_ONLY -> "TLS only"
                                        ConnectionTransportPolicy.PLAIN_ONLY -> "Plain only"
                                    },
                                    shapes = shapes,
                                    onClick = { showTransportPolicyDialog = true },
                                    help = {
                                        HelpButton(
                                            "Connection security",
                                            listOf(
                                                "Auto" to "tries an encrypted (TLS) connection and falls back to plain if your server doesn't use TLS, then remembers what worked. Once you have trusted a server's certificate, Auto stays on TLS for it.",
                                                "TLS only" to "always encrypted. Connecting fails if the server has TLS turned off.",
                                                "Plain only" to "never encrypted. Only use this on a network you trust, when the server has TLS turned off.",
                                                "" to "TLS has to match your server: in Deskflow/Input Leap it's the \"Use TLS encryption\" option.",
                                            ),
                                        )
                                    },
                                )
                            }
                            row { shapes ->
                                SettingsSwitchRow(
                                    icon = Icons.Rounded.Sync,
                                    title = "Keep reconnecting",
                                    subtitle = "Reconnect after a drop, over Wi-Fi, a tunnel or USB.",
                                    checked = keepReconnecting,
                                    onCheckedChange = onKeepReconnectingChange,
                                    shapes = shapes,
                                )
                            }
                            row { shapes ->
                                SettingsSwitchRow(
                                    icon = Icons.Rounded.Search,
                                    title = "Find PCs automatically",
                                    subtitle = "Search the network when the app opens. When off, use Scan Again in Servers.",
                                    checked = autoScan,
                                    onCheckedChange = onAutoScanChange,
                                    shapes = shapes,
                                )
                            }
                        }
                    }
                    SettingsPage.Input -> {
                        SettingsGroup {
                            row { shapes ->
                                SettingsRow(
                                    icon = Icons.Rounded.Keyboard,
                                    title = "Input method",
                                    subtitle = when (inputMethod) {
                                        "shizuku" -> "Shizuku"
                                        "root" -> "Root"
                                        "accessibility" -> "Accessibility"
                                        else -> "Auto · using ${if (!usesPrivilegedInput) "Accessibility" else if (rootGranted && !shizukuAvailable) "root" else "Shizuku"}"
                                    },
                                    shapes = shapes,
                                    onClick = { showInputMethodDialog = true },
                                    help = {
                                        HelpButton(
                                            "Input method",
                                            listOf(
                                                "Auto" to "picks the best one available: Shizuku, then root, then Accessibility.",
                                                "Shizuku" to "the most complete mode. Input Leaf adds a virtual mouse and keyboard, so hover, right-click, scrolling and every key work like real hardware. Needs the Shizuku app running.",
                                                "Root" to "same as Shizuku, for rooted phones. Grant Input Leaf root when asked.",
                                                "Accessibility" to "works on any phone without setup apps. Input Leaf draws its own cursor and turns clicks into taps, so right-click, hover and some keys are limited.",
                                            ),
                                        )
                                    },
                                )
                            }
                            if (usesPrivilegedInput) row { shapes ->
                                SegmentedListItem(
                                    shapes = shapes,
                                    leadingContent = {
                                        CircularAvatar(
                                            icon = Icons.Rounded.Mouse,
                                            size = 40.dp,
                                            iconSize = 22.dp,
                                            backgroundColor = MaterialTheme.colorScheme.secondaryContainer,
                                        )
                                    },
                                    supportingContent = {
                                        Column {
                                            ConnectedChoiceRow(
                                                options = listOf(
                                                    PointerDevice.MOUSE to "Mouse",
                                                    PointerDevice.STYLUS to "Stylus",
                                                    PointerDevice.SIMPLE to "Simple",
                                                ),
                                                selected = pointerDevice,
                                                onSelect = onPointerDeviceChange,
                                                modifier = Modifier.padding(top = 8.dp),
                                            )
                                            if (pointerDevice == PointerDevice.SIMPLE) {
                                                Text(
                                                    "Input Leaf draws its own cursor.",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    modifier = Modifier.padding(top = 8.dp),
                                                )
                                            }
                                        }
                                    },
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("Pointer device")
                                        HelpButton(
                                            "Pointer device",
                                            listOf(
                                                "Mouse" to "a virtual mouse. Android draws its normal pointer and you get hover and right-click. Best on most phones.",
                                                "Stylus" to "a virtual pen that jumps straight to the exact spot. Try it if Mouse drifts or feels too fast or slow. On Android 15 and older it acts like Simple while the screen is turned sideways.",
                                                "Simple" to "no virtual mouse; Input Leaf draws its own cursor and sends clicks directly. Use it if the pointer jumps or misses the screen edges on your phone. Hover isn't available.",
                                                "" to "The keyboard works the same in all three.",
                                            ),
                                        )
                                    }
                                }
                            }
                            row { shapes ->
                                SettingsRow(
                                    icon = Icons.Rounded.Tune,
                                    title = "Pointer options",
                                    subtitle = if (cursorBroken) "The cursor needs a permission" else "Speed, cursor, ripple and trail",
                                    shapes = shapes,
                                    onClick = { pageName = SettingsPage.Pointer.name },
                                )
                            }
                            if (usesPrivilegedInput) row { shapes ->
                                SettingsSwitchRow(
                                    icon = Icons.Rounded.Link,
                                    title = "Keep mouse and keyboard attached",
                                    subtitle = "Stops apps reloading, but hides the on-screen keyboard while connected.",
                                    checked = keepDevicesAttached,
                                    onCheckedChange = onKeepDevicesAttachedChange,
                                    shapes = shapes,
                                    help = {
                                        HelpButton(
                                            "Keep mouse and keyboard attached",
                                            listOf(
                                                "Off" to "the virtual mouse and keyboard are added when your cursor enters the phone and removed when it leaves, so the on-screen keyboard comes back as soon as you're back on the PC.",
                                                "On" to "they stay for the whole connection. Some apps reload when a keyboard is added or removed; this stops that. While connected, Android hides the on-screen keyboard because it sees a hardware keyboard.",
                                            ),
                                        )
                                    },
                                )
                            }
                        }

                        if (usesPrivilegedInput && pointerDevice != PointerDevice.SIMPLE && dwellClick) {
                            NoticeCard(
                                icon = Icons.Rounded.Warning,
                                title = "Android clicks when the pointer stops",
                                body = "An accessibility setting on this device clicks for you when the mouse rests. Turn off \"Click after pointer stops moving\" (also called \"Dwell timing\" or \"Autoclick\") if you don't want that.",
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                onClick = {
                                    try {
                                        context.startActivity(
                                            Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    } catch (_: Exception) {
                                        Toast.makeText(context, "Unable to open Accessibility Settings", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            )
                        }
                    }
                    SettingsPage.Pointer -> {
                        SectionHeader("Speed")
                        SettingsGroup {
                            row { shapes ->
                                SettingsSpeedRow(
                                    icon = Icons.Rounded.Speed,
                                    title = "Mouse speed",
                                    speed = MouseSpeed,
                                    percent = mouseSpeed,
                                    onPercentChange = onMouseSpeedChange,
                                    shapes = shapes,
                                )
                            }
                            row { shapes ->
                                SettingsSpeedRow(
                                    icon = Icons.Rounded.SwipeVertical,
                                    title = "Scroll speed",
                                    speed = ScrollSpeed,
                                    percent = scrollSpeed,
                                    onPercentChange = onScrollSpeedChange,
                                    shapes = shapes,
                                )
                            }
                            row { shapes ->
                                SettingsSwitchRow(
                                    icon = Icons.Rounded.CenterFocusStrong,
                                    title = "Slow down for small targets",
                                    subtitle = "More precise when you move slowly.",
                                    checked = pointerAids.slowMoves,
                                    onCheckedChange = { onPointerAidsChange(pointerAids.copy(slowMoves = it)) },
                                    shapes = shapes,
                                )
                            }
                        }

                        SectionHeader("Look")
                        if (cursorBroken) overlayNotice()
                        // The ripple and trail are drawn over other apps, so turning one on asks for that.
                        val saveDrawnAid: (PointerAids, Boolean) -> Unit = { aids, on ->
                            onPointerAidsChange(aids)
                            if (on && !cursorAvailable) onRequestOverlayPermission()
                        }
                        fun drawnSubtitle(on: Boolean, text: String) =
                            if (on && !cursorAvailable) "Needs overlay permission or Accessibility" else text
                        SettingsGroup {
                            if (usesOverlayCursor) {
                                row { shapes ->
                                    SettingsSwitchRow(
                                        icon = Icons.Rounded.Visibility,
                                        title = "Show cursor",
                                        subtitle = if (cursorAvailable) null else "Needs overlay permission or Accessibility",
                                        checked = showCursor,
                                        onCheckedChange = onShowCursorChange,
                                        enabled = cursorAvailable,
                                        shapes = shapes,
                                    )
                                }
                                if (showCursor && cursorAvailable) {
                                    row { shapes ->
                                        SettingsRow(
                                            icon = Icons.Rounded.Brush,
                                            title = "Cursor style",
                                            subtitle = if (cursorLook.style == "leaf") {
                                                "Input Leaf · ${cursorLook.size.label}"
                                            } else {
                                                "Android · ${cursorLook.fill.label} · ${cursorLook.size.label}"
                                            },
                                            shapes = shapes,
                                            onClick = { showCursorStyleDialog = true }
                                        )
                                    }
                                }
                            }
                            row { shapes ->
                                SettingsSwitchRow(
                                    icon = Icons.Rounded.Sensors,
                                    title = "Ripple when the pointer stops",
                                    subtitle = drawnSubtitle(pointerAids.stopRipple, "Marks where the pointer landed. Helps on e-ink."),
                                    checked = pointerAids.stopRipple,
                                    onCheckedChange = { saveDrawnAid(pointerAids.copy(stopRipple = it), it) },
                                    shapes = shapes,
                                )
                            }
                            row { shapes ->
                                SettingsSwitchRow(
                                    icon = Icons.Rounded.Animation,
                                    title = "Pointer trail",
                                    subtitle = drawnSubtitle(pointerAids.trail, "Leaves copies behind while it moves. Helps on e-ink."),
                                    checked = pointerAids.trail,
                                    onCheckedChange = { saveDrawnAid(pointerAids.copy(trail = it), it) },
                                    shapes = shapes,
                                )
                            }
                        }
                        // The plain overlay sits below the notification panel; the Accessibility one does not.
                        if (usesOverlayCursor && showCursor && cursorAvailable && !accessibilityAvailable) {
                            val onAccessibilityShortcut: () -> Unit = {
                                try {
                                    context.startActivity(
                                        Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                } catch (_: Exception) {
                                    Toast.makeText(context, "Unable to open Accessibility Settings", Toast.LENGTH_SHORT).show()
                                }
                            }
                            NoticeCard(
                                icon = Icons.Rounded.Info,
                                title = "Cursor in notification panel",
                                body = "Enable Accessibility Service for cursor visibility over the notification shade.",
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                onClick = onAccessibilityShortcut,
                            )
                        }
                    }
                    SettingsPage.Security -> {
                        SettingsGroup {
                            row { shapes ->
                                SettingsRow(
                                    icon = Icons.Rounded.Fingerprint,
                                    title = "This device's fingerprint",
                                    subtitle = clientCertificateSummary?.let { summary ->
                                        TlsFingerprintManager.formatFingerprint(summary.fingerprint.take(16)) + "…"
                                    } ?: "Creating a certificate for this device…",
                                    shapes = shapes,
                                    onClick = { if (clientCertificateSummary != null) showLocalFingerprint = true },
                                    trailingContent = {
                                        IconButton(
                                            onClick = { showRegenerateConfirm = true },
                                            enabled = clientCertificateSummary != null,
                                        ) {
                                            Icon(Icons.Rounded.Refresh, contentDescription = "Regenerate certificate")
                                        }
                                    }
                                )
                            }
                            row { shapes ->
                                SettingsBadgeRow(
                                    icon = Icons.Rounded.VerifiedUser,
                                    title = "Trusted servers",
                                    subtitle = if (fingerprints.isEmpty()) {
                                        "No trusted servers"
                                    } else {
                                        "${fingerprints.size} trusted server${if (fingerprints.size != 1) "s" else ""}"
                                    },
                                    count = fingerprints.size.takeIf { it > 0 },
                                    shapes = shapes,
                                    onClick = { showTrustedServersSheet = true },
                                )
                            }
                        }
                    }
                    SettingsPage.Updates -> {
                        SettingsGroup {
                            row { shapes ->
                                SettingsRow(
                                    icon = Icons.Rounded.SystemUpdate,
                                    title = "Check for updates",
                                    subtitle = if (isCheckingUpdate) "Checking latest release…" else "v$versionName · $installSourceLabel",
                                    shapes = shapes,
                                    onClick = onCheckForUpdates,
                                    trailingContent = if (isCheckingUpdate) {
                                        { LoadingIndicator(Modifier.size(32.dp)) }
                                    } else null
                                )
                            }
                            // F-Droid builds are stable-only, so the choice would do nothing there.
                            if (installSource != InstallSource.FDROID) {
                                row { shapes ->
                                    SettingsSwitchRow(
                                        icon = Icons.Rounded.Sync,
                                        title = "Check when the app opens",
                                        subtitle = "Asks GitHub for a new version. When off, use Check for updates.",
                                        checked = checkUpdatesOnStart,
                                        onCheckedChange = onCheckUpdatesOnStartChange,
                                        shapes = shapes,
                                    )
                                }
                                row { shapes ->
                                    SettingsSwitchRow(
                                        icon = Icons.Rounded.NewReleases,
                                        title = "Get pre-release updates",
                                        subtitle = "Try new builds early. You'll still get the stable release when it ships.",
                                        checked = receivePrereleases,
                                        onCheckedChange = onReceivePrereleasesChange,
                                        shapes = shapes,
                                    )
                                }
                            }
                        }
                    }
                    SettingsPage.Help -> {
                        SettingsGroup {
                            row { shapes ->
                                SettingsRow(
                                    icon = Icons.Rounded.Share,
                                    title = "Share debug logs",
                                    subtitle = "Recent app logs to attach to an issue. They include server addresses, never what you type or copy.",
                                    shapes = shapes,
                                    onClick = onShareLogs,
                                )
                            }
                            row { shapes ->
                                SettingsRow(
                                    icon = Icons.Rounded.BugReport,
                                    title = "Report an issue",
                                    subtitle = "GitHub issues & feature requests",
                                    shapes = shapes,
                                    onClick = { openUrl(context, "https://github.com/anasvhora284/input-leaf/issues") }
                                )
                            }
                            row { shapes ->
                                SettingsRow(
                                    painter = painterResource(id = R.drawable.ic_brand_github),
                                    title = "GitHub repository",
                                    subtitle = "anasvhora284/input-leaf",
                                    shapes = shapes,
                                    onClick = { openUrl(context, "https://github.com/anasvhora284/input-leaf") }
                                )
                            }
                            row { shapes ->
                                SettingsRow(
                                    icon = Icons.Rounded.Group,
                                    title = "Contributors",
                                    subtitle = "View contributors on GitHub",
                                    shapes = shapes,
                                    onClick = { openUrl(context, "https://github.com/anasvhora284/input-leaf/graphs/contributors") }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showLocalFingerprint) {
        clientCertificateSummary?.let { summary ->
            LocalFingerprintDialog(
                fingerprint = summary.fingerprint,
                onDismiss = { showLocalFingerprint = false },
                onRegenerate = {
                    showLocalFingerprint = false
                    showRegenerateConfirm = true
                },
                onImport = {
                    showLocalFingerprint = false
                    onImportClientCertificate()
                },
            )
        }
    }

    if (showRegenerateConfirm) {
        AlertDialog(
            onDismissRequest = { showRegenerateConfirm = false },
            icon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
            title = { Text("Regenerate certificate?") },
            text = {
                Text(
                    "Your server will ask you to trust this phone again. Only regenerate if you " +
                        "want a new identity."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRegenerateConfirm = false
                        onRegenerateClientCertificate()
                    }
                ) {
                    Text("Regenerate")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRegenerateConfirm = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showTransportPolicyDialog) {
        ChoiceDialog(
            title = "Connection Security",
            icon = Icons.Rounded.Lock,
            options = listOf(
                Choice(ConnectionTransportPolicy.AUTO, "Auto (Recommended)", "Use the last working mode, with fallback"),
                Choice(ConnectionTransportPolicy.TLS_ONLY, "TLS only", "Require an encrypted connection"),
                Choice(ConnectionTransportPolicy.PLAIN_ONLY, "Plain only", "Never attempt TLS"),
            ),
            selected = connectionTransportPolicy,
            onSelect = {
                onConnectionTransportPolicyChange(it)
                showTransportPolicyDialog = false
            },
            onDismiss = { showTransportPolicyDialog = false },
        )
    }

    if (showInputMethodDialog) {
        ChoiceDialog(
            title = "Select Input Method",
            icon = Icons.Rounded.Keyboard,
            options = listOf(
                Choice("auto", "Auto (Recommended)", "Shizuku, then root, then Accessibility"),
                Choice("shizuku", "Shizuku", if (shizukuAvailable) "Available" else "Not running", available = shizukuAvailable),
                Choice(
                    "root",
                    "Root",
                    when {
                        rootGranted -> "Granted"
                        rootUsable -> "su available"
                        else -> "Not available"
                    },
                    available = rootUsable,
                ),
                Choice(
                    "accessibility",
                    "Accessibility Service",
                    if (accessibilityAvailable) "Enabled" else "Disabled",
                    available = accessibilityAvailable,
                ),
            ),
            selected = inputMethod,
            onSelect = {
                onInputMethodChange(it)
                showInputMethodDialog = false
            },
            onDismiss = { showInputMethodDialog = false },
        )
    }

    if (showEditNameDialog) {
        var newName by remember { mutableStateOf(screenName) }
        AlertDialog(
            onDismissRequest = { showEditNameDialog = false },
            icon = { Icon(Icons.Rounded.Phone, contentDescription = null) },
            title = { Text("Screen Name") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (newName.isNotBlank()) {
                            onScreenNameChange(newName)
                            showEditNameDialog = false
                        }
                    },
                    enabled = newName.isNotBlank()
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showEditNameDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showCursorStyleDialog) {
        AlertDialog(
            onDismissRequest = { showCursorStyleDialog = false },
            title = { Text("Cursor") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CursorStyleCard(
                            label = "Android",
                            look = cursorLook.copy(style = "default"),
                            selected = cursorLook.style == "default",
                            onClick = { onCursorLookChange(cursorLook.copy(style = "default")) },
                            modifier = Modifier.weight(1f),
                        )
                        CursorStyleCard(
                            label = "Input Leaf",
                            look = cursorLook.copy(style = "leaf"),
                            selected = cursorLook.style == "leaf",
                            onClick = { onCursorLookChange(cursorLook.copy(style = "leaf")) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text("Size", style = MaterialTheme.typography.labelLarge)
                    ChipRow {
                        CursorSize.entries.forEach { size ->
                            FilterChip(
                                selected = cursorLook.size == size,
                                onClick = { onCursorLookChange(cursorLook.copy(size = size)) },
                                label = { Text(size.label) },
                            )
                        }
                    }
                    if (cursorLook.style == "default") {
                        Text("Colour", style = MaterialTheme.typography.labelLarge)
                        ChipRow {
                            CursorColor.entries.forEach { color ->
                                ColorSwatch(
                                    argb = color.argb,
                                    label = color.label,
                                    selected = cursorLook.customFill == null && cursorLook.fill == color,
                                    onClick = { onCursorLookChange(cursorLook.copy(fill = color, customFill = null)) },
                                )
                            }
                            ColorSwatch(
                                argb = cursorLook.customFill ?: 0xFF808080.toInt(),
                                label = "Custom colour",
                                selected = cursorLook.customFill != null,
                                onClick = { showCustomCursorColor = true },
                                custom = true,
                            )
                        }
                        Text("Outline", style = MaterialTheme.typography.labelLarge)
                        ChipRow {
                            CursorColor.OUTLINES.forEach { color ->
                                FilterChip(
                                    selected = cursorLook.outline == color,
                                    onClick = { onCursorLookChange(cursorLook.copy(outline = color)) },
                                    label = { Text(color.label) },
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCursorStyleDialog = false }) {
                    Text("Close")
                }
            }
        )
    }

    if (showCustomCursorColor) {
        ColorPickerDialog(
            title = "Custom cursor colour",
            initial = cursorLook.customFill ?: cursorLook.fillArgb,
            onApply = {
                onCursorLookChange(cursorLook.copy(customFill = it))
                showCustomCursorColor = false
            },
            onDismiss = { showCustomCursorColor = false },
        )
    }

    if (showAuthorDialog) {
        AlertDialog(
            onDismissRequest = { showAuthorDialog = false },
            icon = {
                CircularAvatar(
                    icon = Icons.Rounded.Person,
                    size = 56.dp,
                    iconSize = 32.dp,
                    backgroundColor = MaterialTheme.colorScheme.primaryContainer,
                    shape = MaterialShapes.Cookie9Sided.toShape(),
                )
            },
            title = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Anas Vhora")
                    Text(
                        text = "Developer & Maintainer",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            text = {
                val links = listOf(
                    AuthorLink("Personal Website", "anasvhora.tech", "https://anasvhora.tech", icon = Icons.Rounded.Language),
                    AuthorLink(
                        "LinkedIn",
                        "Anas Vhora",
                        "https://www.linkedin.com/in/anas-vhora-28455a1a1/",
                        painter = painterResource(id = R.drawable.ic_brand_linkedin),
                    ),
                    AuthorLink(
                        "GitHub",
                        "anasvhora284",
                        "https://github.com/anasvhora284",
                        painter = painterResource(id = R.drawable.ic_brand_github),
                    ),
                )
                Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                    links.forEachIndexed { index, link ->
                        SegmentedListItem(
                            onClick = { openUrl(context, link.url) },
                            shapes = ListItemDefaults.segmentedShapes(index, links.size),
                            leadingContent = {
                                if (link.icon != null) {
                                    Icon(link.icon, contentDescription = link.title)
                                } else if (link.painter != null) {
                                    Icon(link.painter, contentDescription = link.title)
                                }
                            },
                            supportingContent = { Text(link.subtitle) },
                            trailingContent = {
                                Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null)
                            },
                        ) {
                            Text(link.title)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAuthorDialog = false }) {
                    Text("Close")
                }
            }
        )
    }

    if (showTrustedServersSheet) {
        TrustedServersSheet(
            fingerprints = fingerprints,
            serverNames = serverNames,
            onDeleteFingerprint = onDeleteFingerprint,
            onDismiss = { showTrustedServersSheet = false },
        )
    }
}

private class AuthorLink(
    val title: String,
    val subtitle: String,
    val url: String,
    val icon: ImageVector? = null,
    val painter: Painter? = null,
)

private class Choice<T>(val value: T, val label: String, val status: String, val available: Boolean? = null)

@Composable
private fun <T> ChoiceDialog(
    title: String,
    icon: ImageVector,
    options: List<Choice<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(icon, contentDescription = null) },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                options.forEachIndexed { index, option ->
                    SegmentedListItem(
                        selected = option.value == selected,
                        onClick = { onSelect(option.value) },
                        shapes = ListItemDefaults.segmentedShapes(index, options.size),
                        leadingContent = {
                            RadioButton(selected = option.value == selected, onClick = null)
                        },
                        supportingContent = {
                            Text(
                                text = option.status,
                                color = when (option.available) {
                                    true -> MaterialTheme.colorScheme.primary
                                    false -> MaterialTheme.colorScheme.error
                                    null -> Color.Unspecified
                                },
                            )
                        },
                    ) {
                        Text(option.label)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
internal fun NoticeCard(
    icon: ImageVector,
    title: String,
    body: String,
    containerColor: Color,
    onClick: (() -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
) {
    val colors = CardDefaults.cardColors(
        containerColor = containerColor,
        contentColor = contentColorFor(containerColor),
    )
    val content: @Composable ColumnScope.() -> Unit = {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon, contentDescription = null)
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(body, style = MaterialTheme.typography.bodySmall)
            }
            if (onClick != null) {
                Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null)
            }
        }
        if (action != null) {
            Box(Modifier.padding(start = 8.dp, bottom = 8.dp)) { action() }
        }
    }
    if (onClick != null) {
        Card(
            onClick = onClick,
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            colors = colors,
            content = content,
        )
    } else {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            colors = colors,
            content = content,
        )
    }
}

@Composable
private fun CursorStyleCard(
    label: String,
    look: CursorLook,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedCard(
        onClick = onClick,
        modifier = modifier.height(140.dp),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.outlinedCardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        ),
        border = if (selected) {
            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        } else {
            CardDefaults.outlinedCardBorder()
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Surface(
                modifier = Modifier.size(64.dp),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    CursorPreview(look = look, contentDescription = "$label cursor")
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(text = label, style = MaterialTheme.typography.labelLargeEmphasized)
        }
    }
}

/** The overlay cursor as drawn on screen, at its chosen size up to the preview box. */
@Composable
private fun CursorPreview(look: CursorLook, contentDescription: String) {
    val modifier = Modifier
        .size((36 * look.size.scale).coerceAtMost(56f).dp)
        .graphicsLayer(scaleX = if (look.hotspot.mirrored) -1f else 1f)
    if (look.hotspot == CursorHotspot.LEAF) {
        Image(painterResource(R.drawable.cursor), contentDescription, modifier)
    } else {
        Box(modifier) {
            Image(
                painterResource(R.drawable.ic_cursor_aosp_fill),
                contentDescription,
                Modifier.fillMaxSize(),
                colorFilter = ColorFilter.tint(Color(look.fill.argb)),
            )
            Image(
                painterResource(R.drawable.ic_cursor_aosp_outline),
                null,
                Modifier.fillMaxSize(),
                colorFilter = ColorFilter.tint(Color(look.outline.argb)),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipRow(content: @Composable () -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) { content() }
}

@Composable
private fun ColorSwatch(argb: Int, label: String, selected: Boolean, onClick: () -> Unit, custom: Boolean = false) {
    Surface(
        onClick = onClick,
        modifier = Modifier
            .size(40.dp)
            .semantics { contentDescription = label; this.selected = selected },
        shape = CircleShape,
        color = Color(argb),
        border = BorderStroke(
            if (selected) 3.dp else 1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        ),
    ) {
        if (custom) Box(contentAlignment = Alignment.Center) { Text("#", color = Color.White) }
    }
}

private fun openUrl(context: android.content.Context, url: String) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (_: Exception) {
        Toast.makeText(context, "Unable to open link", Toast.LENGTH_SHORT).show()
    }
}


/** The pages reachable from the Settings hub; [title] doubles as the top bar title and back goes to [parent]. */
private enum class SettingsPage(val title: String, val parent: SettingsPage? = null) {
    Connection("Connection"),
    Input("Input"),
    Pointer("Pointer options", parent = Input),
    Security("Security"),
    Updates("Updates"),
    Help("Help & about"),
}

private class SettingsTileData(val page: SettingsPage, val icon: ImageVector, val summary: String)

/** The hub's identity card: logo, name, version and the editable screen name. */
@Composable
private fun SettingsHeaderCard(versionName: String, screenName: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Image(
                painter = painterResource(id = R.drawable.ic_splash_logo),
                contentDescription = "Input Leaf Logo",
                modifier = Modifier.size(64.dp).clip(MaterialTheme.shapes.large),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text("Input Leaf", style = MaterialTheme.typography.titleLargeEmphasized)
                Text(
                    "v$versionName",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        screenName,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Icon(
                        Icons.Rounded.Edit,
                        contentDescription = "Edit screen name",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 6.dp).size(16.dp),
                    )
                }
            }
        }
    }
}

/** One category card on the hub: tonal icon, title and a live one-line summary. */
@Composable
private fun SettingsTile(tile: SettingsTileData, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier,
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            CircularAvatar(
                icon = tile.icon,
                size = 40.dp,
                iconSize = 22.dp,
                backgroundColor = MaterialTheme.colorScheme.secondaryContainer,
            )
            Spacer(Modifier.height(12.dp))
            Text(tile.page.title, style = MaterialTheme.typography.titleMedium)
            Text(
                tile.summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
        }
    }
}