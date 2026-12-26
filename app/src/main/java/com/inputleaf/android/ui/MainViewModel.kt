package com.inputleaf.android.ui

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.inputleaf.android.inject.PointerDevice
import com.inputleaf.android.model.ConnectionState
import com.inputleaf.android.model.ServerInfo
import com.inputleaf.android.network.ConnectionMethod
import com.inputleaf.android.network.ConnectionProbe
import com.inputleaf.android.network.ClientCertificateSummary
import com.inputleaf.android.network.ClientCertificateValidationResult
import com.inputleaf.android.network.ConnectResult
import com.inputleaf.android.network.ConnectionTransportPolicy
import com.inputleaf.android.network.ReconnectWait
import com.inputleaf.android.network.ServerScanner
import com.inputleaf.android.network.ServerTransport
import com.inputleaf.android.privilege.InjectorMethodResolver
import com.inputleaf.android.privilege.PrivilegeKind
import com.inputleaf.android.privilege.LibSuRootAccess
import com.inputleaf.android.privilege.PrivilegeSnapshot
import com.inputleaf.android.privilege.PrivilegedInjectorFactory
import com.inputleaf.android.privilege.ResolvedInjector
import com.inputleaf.android.service.ConnectionService
import com.inputleaf.android.service.ScreenBoundsResolver
import com.inputleaf.android.storage.AppPreferences
import com.inputleaf.android.storage.ClientCertificateStore
import com.inputleaf.android.update.ApkDownloader
import com.inputleaf.android.update.ApkInstaller
import com.inputleaf.android.update.ReleaseApk
import com.inputleaf.android.update.UpdateChannel
import com.inputleaf.android.ui.components.UpdateDownload
import com.inputleaf.android.update.UpdateCheckResult
import com.inputleaf.android.update.UpdateService
import com.inputleaf.android.update.VersionChangelog
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.NetworkInterface

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK
}

private const val MAX_CLIENT_CERTIFICATE_BYTES = 16 * 1024 * 1024

internal fun mergeServerLists(
    savedAddresses: Set<String>,
    discovered: List<ServerInfo>,
    serverNames: Map<String, String> = emptyMap(),
): List<ServerInfo> {
    val servers = savedAddresses.sorted().associateWith { ip ->
        ServerInfo(ip = ip, name = serverNames[ip].orEmpty())
    }.toMutableMap()
    discovered.forEach {
        val resolvedName = it.name.ifBlank { serverNames[it.ip].orEmpty() }
        servers[it.ip] = it.copy(name = resolvedName)
    }
    return servers.values.toList()
}

internal fun connectionFailureMessage(
    reason: ConnectResult.FailureReason,
    detail: String? = null,
): String = when (reason) {
    ConnectResult.FailureReason.NETWORK -> "Could not reach the server"
    ConnectResult.FailureReason.TLS_AGAINST_PLAIN_SERVER ->
        // In Auto this only happens to a trusted server, which is never downgraded to plain.
        "Server isn't using TLS. Turn it on there, or remove it from Trusted servers and use Auto."
    ConnectResult.FailureReason.CERTIFICATE_MISMATCH ->
        "The server's TLS certificate changed. Remove the trusted server only if you expect this."
    ConnectResult.FailureReason.CLIENT_CERT_REQUIRED ->
        "The server requires a trusted client certificate. Compare this device’s fingerprint in Settings with the server’s trusted clients."
    ConnectResult.FailureReason.HANDSHAKE ->
        "Server handshake failed on the selected transport"
    ConnectResult.FailureReason.INCOMPATIBLE ->
        detail ?: "The server rejected this client's protocol version"
    ConnectResult.FailureReason.BUSY ->
        "This screen name is already connected to the server"
    ConnectResult.FailureReason.UNKNOWN_SCREEN ->
        "Screen name is not registered on the server. For Synergy 3, use the core screen name shown by the setup helper."
    ConnectResult.FailureReason.PROTOCOL_ERROR ->
        "The server rejected a protocol message"
}

internal fun clientCertificateImportError(
    result: ClientCertificateValidationResult,
): String? = when (result) {
    is ClientCertificateValidationResult.Success -> null
    ClientCertificateValidationResult.IncorrectPassword -> "Incorrect PKCS12 password"
    ClientCertificateValidationResult.InvalidFormat ->
        "File is not a valid PKCS12 (.p12 or .pfx) bundle"
    ClientCertificateValidationResult.NoPrivateKey ->
        "The certificate bundle does not contain a private key"
    ClientCertificateValidationResult.KeyMismatch ->
        "The private key does not match the client certificate"
    ClientCertificateValidationResult.Expired -> "The client certificate has expired"
    ClientCertificateValidationResult.NotYetValid ->
        "The client certificate is not valid yet"
    ClientCertificateValidationResult.UnsupportedKey ->
        "The client certificate uses an unsupported key type"
    ClientCertificateValidationResult.StorageError ->
        "Could not securely store the client certificate"
}

class MainViewModel @JvmOverloads constructor(
    app: Application,
    dependencies: AppDependencies = AppDependencies.from(app),
) : AndroidViewModel(app) {

    private val prefs = dependencies.preferences
    private val clientCertificateStore = dependencies.certificateStore
    private val scanner = dependencies.serverScanner
    private var service: ConnectionService? = null

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState
    private val _pendingConnectIp = MutableStateFlow<String?>(null)
    val pendingConnectIp: StateFlow<String?> = _pendingConnectIp

    private val _discoveredServers = MutableStateFlow<List<ServerInfo>>(emptyList())
    val scannedServers: StateFlow<List<ServerInfo>> = _discoveredServers.asStateFlow()
    val savedServers: Flow<Set<String>> = prefs.savedServers
    val serverNames: Flow<Map<String, String>> = prefs.serverNames
    val discoveredServers: StateFlow<List<ServerInfo>> =
        combine(prefs.savedServers, _discoveredServers, prefs.serverNames, ::mergeServerLists)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _errorState = MutableStateFlow<String?>(null)
    val errorState: StateFlow<String?> = _errorState

    private val _clientCertificateSummary = MutableStateFlow<ClientCertificateSummary?>(null)
    val clientCertificateSummary: StateFlow<ClientCertificateSummary?> =
        _clientCertificateSummary

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning
    private var scanJob: Job? = null
    private var autoConnectJob: Job? = null
    private val permissionProvider = dependencies.permissionProvider
    
    // Shizuku status
    val shizukuStatus: StateFlow<ShizukuStatus> = permissionProvider.shizukuStatus
    
    // Cursor overlay status
    val canDrawOverlays: StateFlow<Boolean> = permissionProvider.canDrawOverlays
    
    // Battery optimization status
    val batteryOptimizationExempt: StateFlow<Boolean> = permissionProvider.batteryOptimizationExempt
    
    val showCursor: Flow<Boolean> = prefs.showCursor
    val updateChannel: Flow<UpdateChannel> = prefs.updateChannel.map {
        it ?: UpdateService.defaultChannel(UpdateService.getCurrentVersion(getApplication()))
    }

    /** Whether GitHub is asked for updates at launch; null until the user has answered. */
    val checkUpdatesOnStart: Flow<Boolean?> = prefs.checkUpdatesOnStart.map {
        UpdateService.checksOnStart(getApplication(), it)
    }
    val autoScan: Flow<Boolean> = prefs.autoScan

    /**
     * True while connected over plain TCP on a normal network. A tunnel encrypts by itself
     * and a USB cable has no one else on it, so those need no warning.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val unencrypted: Flow<Boolean> = _connectionState
        .map { (it as? ConnectionState.Idle)?.serverIp ?: (it as? ConnectionState.Active)?.serverIp }
        .distinctUntilChanged()
        .flatMapLatest { ip ->
            if (ip == null || ConnectionMethod.of(ip) != ConnectionMethod.WIFI) flowOf(false)
            else prefs.transportFor(ip).map { it == ServerTransport.PLAIN.name.lowercase() }
        }

    val screenName: Flow<String> = prefs.screenName
    val autoConnect: Flow<Boolean> = prefs.autoConnect
    val keepReconnecting: Flow<Boolean> = prefs.keepReconnecting
    val fingerprints: Flow<Map<String, String>> = prefs.allFingerprints()
    val themeMode: Flow<String> = prefs.themeMode
    val cursorLook: Flow<com.inputleaf.android.service.CursorLook> = prefs.cursorLook
    val leafOnboardingComplete: Flow<Boolean> = prefs.leafOnboardingComplete
    val onboardingComplete: Flow<Boolean> = prefs.leafOnboardingComplete

    val mouseEnabled: Flow<Boolean> = prefs.mouseEnabled
    val keyboardEnabled: Flow<Boolean> = prefs.keyboardEnabled
    val favoriteServers: Flow<Set<String>> = prefs.favoriteServers
    val inputMethod: Flow<String> = prefs.inputMethod
    val pointerDevice: Flow<PointerDevice> = prefs.pointerDevice
    val keepDevicesAttached: Flow<Boolean> = prefs.keepDevicesAttached
    val scrollSpeed: Flow<Int> = prefs.scrollSpeed
    val mouseSpeed: Flow<Int> = prefs.mouseSpeed
    val pointerAids: Flow<com.inputleaf.android.service.PointerAids> = prefs.pointerAids
    val connectionTransportPolicy: Flow<ConnectionTransportPolicy> =
        prefs.connectionTransportPolicy

    val shizukuAvailable: Flow<Boolean> = permissionProvider.shizukuAvailable
    /** The method a live session is injecting through; null when nothing is connected. */
    private val _activeMethod = MutableStateFlow<PermissionMethod?>(null)
    val activeMethod: StateFlow<PermissionMethod?> = _activeMethod

    val rootStatus: StateFlow<RootStatus> = permissionProvider.rootStatus
    val rootGranted: Flow<Boolean> = permissionProvider.rootGranted
    val rootUsable: Flow<Boolean> = permissionProvider.rootUsable
    val accessibilityAvailable: Flow<Boolean> = permissionProvider.accessibilityAvailable
    val imeEnabled: Flow<Boolean> = permissionProvider.imeEnabled

    // TOFU: suspending channel — UI collects this and shows FingerprintDialog
    private val _fingerprintRequest = Channel<FingerprintRequest>(1)
    // Prompts the service is still awaiting; onCleared rejects them. The service calls in from an IO
    // thread, so every access goes through pendingFingerprintLock.
    private val pendingFingerprintLock = Any()
    private val pendingFingerprintResponses = mutableSetOf<kotlinx.coroutines.CompletableDeferred<Boolean>>()
    private var fingerprintPromptsClosed = false
    val fingerprintRequest = _fingerprintRequest.receiveAsFlow()

    private val _updateCheckResult = MutableStateFlow<UpdateCheckResult?>(null)
    val updateCheckResult: StateFlow<UpdateCheckResult?> = _updateCheckResult

    private val _isCheckingUpdate = MutableStateFlow(false)
    val isCheckingUpdate: StateFlow<Boolean> = _isCheckingUpdate

    private val _whatsNewChangelog = MutableStateFlow<VersionChangelog?>(null)
    val whatsNewChangelog: StateFlow<VersionChangelog?> = _whatsNewChangelog

    /** Collects the app's and the injector's recent logs and opens the share sheet. */
    fun shareDebugLogs() {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val intent = withContext(Dispatchers.IO) {
                val version = "${UpdateService.getCurrentVersion(app)} (${UpdateService.getCurrentVersionCode(app)})"
                runCatching { com.inputleaf.android.util.DebugLogs.shareIntent(app, version, service?.injectorLogs()) }
                    .onFailure { Log.w("MainViewModel", "Could not collect debug logs", it) }
                    .getOrNull()
            }
            intent?.let(app::startActivity)
        }
    }

    fun checkForUpdates(manual: Boolean = true) {
        viewModelScope.launch {
            _isCheckingUpdate.value = true
            val result = UpdateService.checkUpdate(getApplication(), channel = updateChannel.first())
            _isCheckingUpdate.value = false
            if (manual || result is UpdateCheckResult.UpdateAvailable) {
                _updateCheckResult.value = result
            }
        }
    }

    fun dismissUpdateDialog() {
        _updateCheckResult.value = null
        updateDownloadJob?.cancel()
        _updateDownload.value = UpdateDownload.Idle
        ApkInstaller.reset()
    }

    private val _updateDownload = MutableStateFlow<UpdateDownload>(UpdateDownload.Idle)
    val updateDownload: StateFlow<UpdateDownload> = _updateDownload
    val updateInstallStatus: StateFlow<ApkInstaller.Status> = ApkInstaller.status
    private var updateDownloadJob: Job? = null

    /** Downloads [apk] into the cache and checks it can replace this app before offering Install. */
    fun downloadUpdate(apk: ReleaseApk) {
        if (updateDownloadJob?.isActive == true) return
        val app = getApplication<Application>()
        ApkInstaller.reset()
        updateDownloadJob = viewModelScope.launch {
            _updateDownload.value = UpdateDownload.Downloading(0, apk.sizeBytes)
            try {
                val dir = File(app.cacheDir, "updates")
                withContext(Dispatchers.IO) { dir.deleteRecursively() } // drop older downloads
                val file = ApkDownloader().download(apk, File(dir, apk.name)) { done, total ->
                    _updateDownload.value = UpdateDownload.Downloading(done, total)
                }
                val problem = withContext(Dispatchers.IO) { ApkInstaller.verify(app, file) }
                if (problem != null) file.delete()
                _updateDownload.value = problem?.let(UpdateDownload::Failed) ?: UpdateDownload.Ready(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainViewModel", "Update download failed", e)
                _updateDownload.value = UpdateDownload.Failed(e.message ?: "Download failed")
            }
        }
    }

    fun installUpdate() {
        val ready = _updateDownload.value as? UpdateDownload.Ready ?: return
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) { ApkInstaller.install(app, ready.file) }
    }

    fun dismissWhatsNew() {
        _whatsNewChangelog.value = null
    }

    data class FingerprintRequest(
        val ip: String,
        val newFp: String,
        val oldFp: String?,
        val response: kotlinx.coroutines.CompletableDeferred<Boolean>
    )


    fun saveScreenName(name: String) { 
        viewModelScope.launch { 
            prefs.saveScreenName(name)
            // Reconnect with new screen name if currently connected
            val serverIp = when (val currentState = _connectionState.value) {
                is ConnectionState.Idle -> currentState.serverIp
                is ConnectionState.Active -> currentState.serverIp
                is ConnectionState.Connecting -> currentState.serverIp
                is ConnectionState.Handshaking -> currentState.serverIp
                else -> null
            }
            if (serverIp != null) {
                Log.d("InputLeaf", "Screen name changed, reconnecting with new name: $name")
                service?.reconnect(serverIp, name.trim())
            }
        } 
    }
    fun saveAutoConnect(v: Boolean) { viewModelScope.launch { prefs.saveAutoConnect(v) } }
    fun saveKeepReconnecting(v: Boolean) { viewModelScope.launch { prefs.saveKeepReconnecting(v) } }
    fun deleteFingerprint(ip: String) { viewModelScope.launch { prefs.removeFingerprint(ip) } }
    fun saveThemeMode(mode: String) { viewModelScope.launch { prefs.saveThemeMode(mode) } }
    fun completeOnboarding() { viewModelScope.launch { prefs.saveLeafOnboardingComplete() } }
    fun toggleMouseEnabled(enabled: Boolean) { viewModelScope.launch { prefs.saveMouseEnabled(enabled) } }
    fun toggleKeyboardEnabled(enabled: Boolean) { viewModelScope.launch { prefs.saveKeyboardEnabled(enabled) } }
    fun toggleFavoriteServer(ip: String) { viewModelScope.launch { prefs.toggleFavoriteServer(ip) } }
    fun removeSavedServer(ip: String) { viewModelScope.launch { prefs.removeServer(ip) } }
    fun saveCursorLook(look: com.inputleaf.android.service.CursorLook) {
        viewModelScope.launch { prefs.saveCursorLook(look) }
    }
    fun saveScrollSpeed(percent: Int) {
        viewModelScope.launch { prefs.saveScrollSpeed(percent) }
    }
    fun saveMouseSpeed(percent: Int) {
        viewModelScope.launch { prefs.saveMouseSpeed(percent) }
    }
    fun savePointerAids(aids: com.inputleaf.android.service.PointerAids) {
        viewModelScope.launch { prefs.savePointerAids(aids) }
    }

    fun savePointerDevice(device: PointerDevice) {
        viewModelScope.launch { prefs.savePointerDevice(device) }
    }

    fun saveKeepDevicesAttached(keep: Boolean) {
        viewModelScope.launch { prefs.saveKeepDevicesAttached(keep) }
    }
    fun saveInputMethod(method: String) {
        viewModelScope.launch {
            val oldMethod = prefs.inputMethod.first()
            prefs.saveInputMethod(method)

            if (oldMethod == method) return@launch

            val currentIp = when (val state = _connectionState.value) {
                is ConnectionState.Connecting -> state.serverIp
                is ConnectionState.Handshaking -> state.serverIp
                is ConnectionState.Idle -> state.serverIp
                is ConnectionState.Active -> state.serverIp
                ConnectionState.Disconnected -> null
            } ?: return@launch

            Log.i("InputLeaf", "Input method changed from $oldMethod to $method while connected to $currentIp — auto-reconnecting")

            val injector = resolveInjector(preferredMethod = method)
            if (injector == null) {
                _errorState.value = "Selected input method is not available. Enable Shizuku, grant root, or turn on Accessibility Service."
                disconnect()
                return@launch
            }

            val connected = injector.connect()
            if (!connected) {
                _errorState.value = "Failed to connect to input method: ${injector.name}"
                disconnect()
                return@launch
            }

            val name = prefs.screenName.first()
            _activeMethod.value = permissionMethodOf(injector)
            service?.setInjector(injector)
            service?.reconnect(currentIp, name)
        }
    }
    fun saveConnectionTransportPolicy(policy: ConnectionTransportPolicy) {
        viewModelScope.launch { prefs.saveConnectionTransportPolicy(policy) }
    }
    fun importClientCertificate(uri: Uri, password: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val pkcs12 = try {
                readClientCertificate(uri)
            } catch (_: IllegalArgumentException) {
                _errorState.value = "Client certificate must be smaller than 16 MB"
                return@launch
            } catch (error: Exception) {
                Log.e("InputLeaf", "Failed to read client certificate", error)
                _errorState.value = "Could not read the selected certificate file"
                return@launch
            }
            val passwordChars = password.toCharArray()
            val result = try {
                clientCertificateStore.importCertificate(pkcs12, passwordChars)
            } finally {
                pkcs12.fill(0)
                passwordChars.fill('\u0000')
            }
            Log.i("InputLeaf", "Client certificate import result=$result")
            if (result is ClientCertificateValidationResult.Success) {
                _clientCertificateSummary.value = result.summary
            }
            clientCertificateImportError(result)?.let { _errorState.value = it }
        }
    }

    fun regenerateClientCertificate() {
        viewModelScope.launch(Dispatchers.IO) {
            val result = clientCertificateStore.regenerate()
            Log.i("InputLeaf", "Client certificate regenerate result=$result")
            if (result is ClientCertificateValidationResult.Success) {
                _clientCertificateSummary.value = result.summary
            }
            clientCertificateImportError(result)?.let { _errorState.value = it }
        }
    }

    fun clearClientCertificate() {
        viewModelScope.launch(Dispatchers.IO) {
            clientCertificateStore.clear()
            _clientCertificateSummary.value = null
        }
    }

    private fun readClientCertificate(uri: Uri): ByteArray {
        val input = checkNotNull(getApplication<Application>().contentResolver.openInputStream(uri))
        return input.use {
            ByteArrayOutputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                try {
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= MAX_CLIENT_CERTIFICATE_BYTES)
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                } finally {
                    buffer.fill(0)
                }
            }
        }
    }

    // Called by UI after user taps Trust/Cancel in FingerprintDialog
    fun respondToFingerprint(request: FingerprintRequest, trusted: Boolean) {
        request.response.complete(trusted)
    }

    private var hasAutoConnected = false
    private var userRequestedDisconnect = false

    private var serviceBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val localService = (binder as ConnectionService.LocalBinder).getService()
            service = localService
            
            // Push current service state immediately to avoid race conditions
            _connectionState.value = localService.state.value

            viewModelScope.launch {
                localService.state.collect {
                    _connectionState.value = it
                    if (it !is ConnectionState.Disconnected) {
                        _pendingConnectIp.value = null
                    }
                }
            }
            // Wire TOFU callback: bridge service's suspend callback → UI Channel
            service!!.onFingerprintConfirmationRequired = { ip, newFp, oldFp ->
                val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
                synchronized(pendingFingerprintLock) {
                    if (fingerprintPromptsClosed) deferred.complete(false) else pendingFingerprintResponses += deferred
                }
                try {
                    // Race the send against the answer so onCleared can wake a send blocked on a full buffer.
                    select<Unit> {
                        _fingerprintRequest.onSend(FingerprintRequest(ip, newFp, oldFp, deferred)) {}
                        deferred.onAwait {}
                    }
                    deferred.await()
                } finally {
                    synchronized(pendingFingerprintLock) { pendingFingerprintResponses -= deferred }
                }
            }
            service!!.onConnectionRejected = {
                _errorState.value = "Connection not trusted"
            }
            service!!.onConnectionFailed = { reason, detail ->
                _errorState.value = connectionFailureMessage(reason, detail)
            }
            
            // Auto-connect to last server if enabled
            if (!hasAutoConnected) {
                hasAutoConnected = true
                viewModelScope.launch {
                    val auto = prefs.autoConnect.first()
                    val lastIp = prefs.lastServerIp.first()
                    val currentState = service?.state?.value ?: ConnectionState.Disconnected
                    if (auto && !lastIp.isNullOrBlank() && currentState !is ConnectionState.Idle && currentState !is ConnectionState.Active) {
                        Log.i("InputLeaf", "Auto-connecting to last server: $lastIp")
                        autoConnect(lastIp)
                    }
                }
            }
        }
        override fun onServiceDisconnected(name: ComponentName) { service = null }
    }
    init {
        bindService()
        // An update APK left from an earlier install or download is no longer needed.
        viewModelScope.launch(Dispatchers.IO) { File(app.cacheDir, "updates").deleteRecursively() }

        // Auto-connect when Shizuku or root becomes available
        viewModelScope.launch {
            combine(permissionProvider.shizukuAvailable, permissionProvider.rootGranted) { shizuku, root ->
                shizuku || root
            }.collect { privilegeReady ->
                if (privilegeReady && !userRequestedDisconnect) {
                    val auto = prefs.autoConnect.first()
                    val lastIp = prefs.lastServerIp.first()
                    val currentState = service?.state?.value ?: _connectionState.value
                    if (auto && !lastIp.isNullOrBlank() && currentState is ConnectionState.Disconnected) {
                        Log.i("InputLeaf", "Privileged injection became available — auto-connecting to last server: $lastIp")
                        if (_errorState.value?.contains("input method", ignoreCase = true) == true ||
                            _errorState.value?.contains("Shizuku", ignoreCase = true) == true ||
                            _errorState.value?.contains("root", ignoreCase = true) == true
                        ) {
                            _errorState.value = null
                        }
                        autoConnect(lastIp)
                    }
                }
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            when (val result = clientCertificateStore.ensureGenerated()) {
                is ClientCertificateValidationResult.Success ->
                    _clientCertificateSummary.value = result.summary
                else -> {
                    _clientCertificateSummary.value = null
                    clientCertificateImportError(result)?.let { _errorState.value = it }
                }
            }
        }

        // Observe showCursor preference and update service, also once the overlay permission is granted
        viewModelScope.launch {
            combine(prefs.showCursor, canDrawOverlays) { enabled, _ -> enabled }.collect { enabled ->
                service?.setCursorOverlayEnabled(enabled)
            }
        }

        // Check for version upgrade (What's New changelog)
        viewModelScope.launch {
            val lastSeenCode = prefs.lastSeenVersionCode.first()
            val currentCode = UpdateService.getCurrentVersionCode(app).toInt()
            val currentVersion = UpdateService.getCurrentVersion(app)

            if (lastSeenCode != null && lastSeenCode < currentCode) {
                _whatsNewChangelog.value = UpdateService.getChangelog(currentVersion)
            }
            prefs.saveLastSeenVersionCode(currentCode)

            // Silent update check in background
            if (checkUpdatesOnStart.first() == true) checkForUpdates(manual = false)
        }
    }
    fun checkShizukuStatus() = permissionProvider.checkShizukuStatus()
    fun requestShizukuPermission() = permissionProvider.requestShizukuPermission()
    fun checkRootStatus() = permissionProvider.checkRootStatus()
    fun requestRootAccess() = permissionProvider.requestRootAccess()

    /**
     * AccessibilityInputInjector reports the privilege kind of its latent HID host, so
     * the type has to be checked before the kind or a touch-fallback session would show
     * up as Shizuku.
     */
    private fun permissionMethodOf(
        injector: com.inputleaf.android.inject.InputInjector,
    ): PermissionMethod = when {
        injector is com.inputleaf.android.inject.AccessibilityInputInjector ->
            PermissionMethod.ACCESSIBILITY
        injector.privilegeKind() == PrivilegeKind.ROOT -> PermissionMethod.ROOT
        injector.privilegeKind() == PrivilegeKind.SHIZUKU -> PermissionMethod.SHIZUKU
        else -> PermissionMethod.ACCESSIBILITY
    }
    fun checkOverlayPermission() = permissionProvider.checkOverlayPermission()
    fun checkBatteryOptimization() = permissionProvider.checkBatteryOptimization()
    
    fun saveUpdateChannel(channel: UpdateChannel) {
        viewModelScope.launch { prefs.saveUpdateChannel(channel) }
    }

    fun saveCheckUpdatesOnStart(enabled: Boolean) {
        viewModelScope.launch {
            prefs.saveCheckUpdatesOnStart(enabled)
            if (enabled) checkForUpdates(manual = false)
        }
    }

    fun saveAutoScan(enabled: Boolean) {
        viewModelScope.launch { prefs.saveAutoScan(enabled) }
    }

    fun saveShowCursor(enabled: Boolean) {
        viewModelScope.launch { 
            prefs.saveShowCursor(enabled)
            service?.setCursorOverlayEnabled(enabled)
        }
    }

    private fun bindService() {
        if (serviceBound) return
        val intent = Intent(getApplication(), ConnectionService::class.java)
        getApplication<Application>().bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        serviceBound = true
    }

    fun scanOnStart() {
        viewModelScope.launch { if (prefs.autoScan.first()) scan() }
    }

    fun scan() {
        if (scanJob?.isActive == true) return
        // Set before launching so a watcher (autoConnectAddress) never sees "done" before it starts.
        _isScanning.value = true
        scanJob = viewModelScope.launch(Dispatchers.IO) { scanAllNetworks() }
    }

    private suspend fun scanAllNetworks() {
        _isScanning.value = true
        val ips = com.inputleaf.android.network.NetworkUtils.getLocalIpAddresses(getApplication())
        Log.d("InputLeaf", "Scanning from IPs: $ips")
        try {
            if (ips.isEmpty()) {
                Log.e("InputLeaf", "Could not determine local IP address")
                _discoveredServers.value = emptyList()
                return
            }
            // One sweep per network, in parallel, so a second network doesn't double the wait.
            coroutineScope {
                ips.map { ip ->
                    async {
                        scanner.scan(ip) { server ->
                            if (server.name.isNotBlank() && server.name != server.ip) {
                                viewModelScope.launch { prefs.saveServerName(server.ip, server.name) }
                            }
                            _discoveredServers.update { currentServers ->
                                val existingMap = currentServers.associateBy { it.ip }.toMutableMap()
                                existingMap[server.ip] = server
                                existingMap.values.toList()
                            }
                        }
                    }
                }.awaitAll()
            }
        } finally {
            _isScanning.value = false
        }
    }

    /**
     * Connect to the last server because the user asked (the Quick Settings tile, #81),
     * whatever the auto-connect setting. False when there is no last server to connect to.
     */
    suspend fun connectToLastServer(): Boolean {
        val lastIp = prefs.lastServerIp.first()?.takeIf { it.isNotBlank() } ?: return false
        val state = _connectionState.value
        if (state !is ConnectionState.Disconnected) return true
        userRequestedDisconnect = false
        // The connect itself needs the bound service; the tile can beat the binding.
        withTimeoutOrNull(3000) { while (service == null) delay(50) }
        autoConnect(lastIp)
        return true
    }

    /** Launch auto-connect, following the server to a new IP if it moved. */
    private fun autoConnect(lastIp: String) {
        if (autoConnectJob?.isActive == true) return
        autoConnectJob = viewModelScope.launch {
            val address = autoConnectAddress(lastIp)
            if (!userRequestedDisconnect && _connectionState.value is ConnectionState.Disconnected) {
                connect(ServerInfo(ip = address))
            }
        }
    }

    /**
     * The last server's IP changes after a PC reboot, a hotspot restart or airplane mode.
     * When it no longer answers, search the local networks for the server presenting the
     * same trusted certificate and move the saved server to its new IP. Without a saved
     * fingerprint (plain connection) there's nothing safe to match on, so keep [lastIp].
     */
    private suspend fun autoConnectAddress(lastIp: String): String = withContext(Dispatchers.IO) {
        if (isReachable(lastIp)) return@withContext lastIp
        val trusted = prefs.fingerprintFor(lastIp).first()?.replace(":", "")?.lowercase()
            ?: return@withContext lastIp
        if (!prefs.autoScan.first()) return@withContext lastIp
        // The scan started at launch has usually found the server already: check what it
        // has (and finds next) as it arrives, and stop at the first certificate match.
        scan()
        val checked = mutableSetOf(lastIp)
        val match = combine(_discoveredServers, _isScanning, ::Pair)
            .transformWhile { (servers, scanning) ->
                val hit = servers.filter { checked.add(it.ip) }
                    .firstOrNull { scanner.fingerprintOf(it.ip) == trusted }
                if (hit != null) emit(hit)
                hit == null && scanning
            }
            .firstOrNull()
            ?: return@withContext lastIp
        Log.i("InputLeaf", "Last server moved from $lastIp to ${match.ip} (same certificate)")
        prefs.moveServer(lastIp, match.ip)
        match.ip
    }

    private fun isReachable(host: String): Boolean = ReconnectWait.isReachable(host)

    fun clearError() {
        _errorState.value = null
    }

    private suspend fun resolveInjector(preferredMethod: String? = null): com.inputleaf.android.inject.InputInjector? {
        val method = preferredMethod ?: prefs.inputMethod.first()
        // WindowManager.currentWindowMetrics is API 30+, but minSdk is 26: calling it
        // directly threw NoSuchMethodError on pre-Android-11 devices (issue #54, a
        // HarmonyOS 2.0.0 / API 29 tablet) and killed the app on connect.
        val bounds = ScreenBoundsResolver.resolveFromContext(getApplication())
        val snapshot = PrivilegeSnapshot(
            shizukuReady = permissionProvider.shizukuStatus.value == ShizukuStatus.READY,
            root = permissionProvider.rootAvailability(),
        )
        val accessibilityInjector = com.inputleaf.android.inject.AccessibilityInputInjector(
            getApplication(),
            bounds.width(),
            bounds.height(),
        )

        return when (InjectorMethodResolver.resolve(method, snapshot, accessibilityInjector.isAvailable())) {
            ResolvedInjector.PRIVILEGED_ROOT -> {
                val granted = withContext(Dispatchers.IO) { LibSuRootAccess.requestAccess() }
                permissionProvider.rememberRootGrant(granted)
                // The snapshot above may have been a guess (su binary present, never
                // prompted). Now that the prompt has settled, re-resolve so a denial
                // falls through to Shizuku or Accessibility instead of failing connect.
                val settled = snapshot.copy(root = permissionProvider.rootAvailability())
                when (InjectorMethodResolver.resolve(
                    method,
                    settled,
                    accessibilityInjector.isAvailable(),
                )) {
                    ResolvedInjector.PRIVILEGED_ROOT, ResolvedInjector.PRIVILEGED_SHIZUKU ->
                        PrivilegedInjectorFactory.create(
                            getApplication(),
                            bounds.width(),
                            bounds.height(),
                            settled,
                            method,
                        )
                    ResolvedInjector.ACCESSIBILITY -> accessibilityInjector
                    ResolvedInjector.NONE -> null
                }
            }
            ResolvedInjector.PRIVILEGED_SHIZUKU ->
                PrivilegedInjectorFactory.create(
                    getApplication(),
                    bounds.width(),
                    bounds.height(),
                    snapshot,
                    method,
                )
            ResolvedInjector.ACCESSIBILITY -> accessibilityInjector
            ResolvedInjector.NONE -> null
        }
    }

    fun connect(server: ServerInfo) {
        userRequestedDisconnect = false
        scanJob?.cancel()
        viewModelScope.launch {
            val state = _connectionState.value
            if (state is ConnectionState.Connecting ||
                state is ConnectionState.Handshaking ||
                _pendingConnectIp.value != null
            ) {
                Log.d("InputLeaf", "Ignoring connect — already connecting to ${server.ip}")
                return@launch
            }
            _pendingConnectIp.value = server.ip
            val name = prefs.screenName.first()
            prefs.saveLastServer(server.ip)
            
            val injector = resolveInjector()
            if (injector == null) {
                _pendingConnectIp.value = null
                _errorState.value = "No input method available. Enable Shizuku, grant root, or turn on Accessibility Service."
                return@launch
            }
            
            val connected = injector.connect()
            if (!connected) {
                _pendingConnectIp.value = null
                _errorState.value = "Failed to connect to input method: ${injector.name}"
                return@launch
            }

            _activeMethod.value = permissionMethodOf(injector)
            service?.setInjector(injector)
            if (service == null) {
                _pendingConnectIp.value = null
                _errorState.value = "Connection service is not ready"
                return@launch
            }
            service?.connect(server.ip, name)
        }
    }

    fun disconnect() {
        userRequestedDisconnect = true
        _pendingConnectIp.value = null
        _activeMethod.value = null
        service?.disconnect()
    }

    fun addManualServer(ip: String) {
        val trimmed = ip.trim()
        if (ConnectionProbe.isValidAddress(trimmed)) {
            viewModelScope.launch { prefs.saveServer(trimmed) }
        }
    }


    override fun onCleared() {
        scanJob?.cancel()
        permissionProvider.cleanup()
        // The service outlives this ViewModel; a prompt nobody can answer any more would hang the handshake.
        synchronized(pendingFingerprintLock) {
            fingerprintPromptsClosed = true
            pendingFingerprintResponses.forEach { it.complete(false) }
        }
        service?.run {
            onFingerprintConfirmationRequired = null
            onConnectionRejected = null
            onConnectionFailed = null
        }
        if (serviceBound) {
            getApplication<Application>().unbindService(serviceConnection)
        }
    }
}
