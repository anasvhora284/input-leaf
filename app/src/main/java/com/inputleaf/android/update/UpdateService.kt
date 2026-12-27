package com.inputleaf.android.update

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.InstallSourceInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

enum class InstallSource {
    FDROID,
    PLAY_STORE,
    GITHUB
}

sealed interface UpdateCheckResult {
    data class UpdateAvailable(
        val latestVersion: String,
        val changelog: String,
        val updateUrl: String,
        val isFdroid: Boolean,
        /** The APK to download and install in the app; null on F-Droid or when none fits. */
        val apk: ReleaseApk? = null,
    ) : UpdateCheckResult

    data class UpToDate(val currentVersion: String) : UpdateCheckResult
    data class Error(val message: String) : UpdateCheckResult
}

/**
 * Which GitHub releases the in-app updater offers. Pre-release also offers stable
 * releases, so a beta user is moved onto the final build once it ships.
 */
enum class UpdateChannel(val storageValue: String) {
    STABLE("stable"),
    PRERELEASE("prerelease");

    companion object {
        fun fromStorage(value: String?): UpdateChannel? = entries.firstOrNull { it.storageValue == value }
    }
}

data class VersionChangelog(
    val versionName: String,
    val versionCode: Int,
    val highlights: List<String>,
)

object UpdateService {

    internal const val FDROID_UPDATES_MESSAGE =
        "Input Leaf was installed from F-Droid, which delivers updates itself. Open the F-Droid app to check for a new version."

    internal const val GITHUB_API_LATEST_RELEASE =
        "https://api.github.com/repos/anasvhora284/input-leaf/releases/latest"
    /** /releases/latest never returns a pre-release, so that channel reads the list. */
    internal const val GITHUB_API_RELEASES =
        "https://api.github.com/repos/anasvhora284/input-leaf/releases?per_page=20"
    internal const val FDROID_MARKET_URI = "market://details?id=com.inputleaf.android"
    internal const val GITHUB_RELEASES_WEB_URL =
        "https://github.com/anasvhora284/input-leaf/releases/latest"

    internal val RELEASES = listOf(
        VersionChangelog(
            versionName = "1.5.1",
            versionCode = 29,
            highlights = listOf(
                "Shizuku and root: the Mouse pointer stays in the right place when the screen resolution changes while you're connected.",
                "Coming from 1.4.9 or older? Some settings moved: Mouse speed, Scroll speed, Show cursor and Cursor style are now in Settings → Input → Pointer options. Your choices are kept.",
                "Also new since 1.4.9: external monitors, a mouse speed slider, pointer options for e-ink and slow screens, and scrolling and right-click in Stylus mode.",
            ),
        ),
        VersionChangelog(
            versionName = "1.5.0",
            versionCode = 28,
            highlights = listOf(
                "Some settings moved: Mouse speed, Scroll speed, Show cursor and Cursor style used to be directly in Settings → Input. They are now in Settings → Input → Pointer options. Your choices are kept.",
                "External monitors, with Shizuku or root: when Android moves the pointer to a monitor you plug in, the Mouse pointer uses the monitor's full size.",
                "Mouse speed: a new slider in Settings → Input → Pointer options sets how fast the pointer moves on this device only.",
                "Scroll speed is a slider now too, and both have a reset button.",
                "E-ink and slow screens: three new switches in Pointer options slow the pointer down for small targets, show a ripple where it stops, and leave a trail while it moves.",
                "Input Leaf now tells you when Android's own accessibility setting is clicking for you whenever the pointer rests.",
                "Shizuku and root: scrolling and right-click work in Stylus mode.",
                "Shizuku and root: the Mouse pointer lands where it should when the screen resolution is set lower in Android's settings.",
                "Home shows when a connection isn't encrypted.",
                "You choose whether Input Leaf checks GitHub for updates and searches your network when it opens, in Settings → Updates and Settings → Connection.",
                "Turning the phone while disconnected no longer leaves the pointer using the old orientation after it reconnects.",
            ),
        ),
        VersionChangelog(
            versionName = "1.4.9",
            versionCode = 25,
            highlights = listOf(
                "Connect from anywhere over Tailscale, ZeroTier or WireGuard, or over a USB cable with no network at all. Servers → Other ways to connect shows the setup steps for each.",
                "Add Server has a Test button that checks the address and tells you what's wrong, before you save it.",
                "Keep reconnecting works over tunnels and USB too, and turning it on while connected now takes effect right away.",
                "Shizuku and root: the Mouse pointer lands where it should on Android 15 and older. It used to land at about half the distance and jump near the screen edges.",
                "The Input Leaf title on the home screen is readable on light themes.",
            ),
        ),
        VersionChangelog(
            versionName = "1.4.8",
            versionCode = 22,
            highlights = listOf(
                "Shizuku and root: Android's \"Copied\" popup no longer appears every time your PC's clipboard arrives, for text and images.",
                "New \"Simple\" pointer device: Input Leaf draws its own cursor, for phones where the virtual mouse jumps or misses the screen edges.",
                "New \"Keep reconnecting\" switch: after a drop, Input Leaf waits for your PC and reconnects when it's back. It pauses while Wi-Fi and hotspot are both off.",
                "Settings are now grouped into cards, each opening its own page, and the trickier options have a ? that explains them.",
                "Shizuku and root: the Stylus pointer reaches the whole screen on Android 13 and older, and works when the screen is turned sideways.",
            ),
        ),
        VersionChangelog(
            versionName = "1.4.7",
            versionCode = 19,
            highlights = listOf(
                "Shizuku and root: the mouse lands where your PC puts it, slow or fast, with Android's pointer acceleration on, and enters at the edge instead of the middle of the screen.",
                "Shizuku and root: new setting to keep the mouse and keyboard attached while connected, so apps no longer reload each time the pointer enters or leaves the phone.",
                "Clipboard: images copied on the PC can be pasted on the phone.",
                "Accessibility mode: PC shortcuts work. Alt+Tab opens Recents, Print Screen and Win+Shift+S take a screenshot, Win+N opens notifications, and Win+A opens Quick Settings.",
                "Settings → Share debug logs sends the app's recent logs for a bug report. They never include what you type.",
                "Fixed Shizuku sometimes crashing and dropping the session while connecting.",
                "Games that capture the mouse: with Deskflow's \"relative mouse moves\" on and the cursor locked to the phone (Scroll Lock), movement is passed straight through, so the camera keeps turning past the screen edge.",
                "The connection stays up after you swipe Input Leaf away from Recents. Tap Disconnect in the notification to end it.",
                "Accessibility mode: faster and steadier in browsers and other web-heavy apps.",
                "Accessibility mode: AltGr characters such as @ and € type correctly from a Windows PC.",
            ),
        ),
        VersionChangelog(
            versionName = "1.4.6",
            versionCode = 16,
            highlights = listOf(
                "New Quick Settings tile: tap it to connect to your last server, or to disconnect, straight from the notification shade.",
                "The server list searches every network the phone is on, so a PC on your phone's own hotspot is found even while it is also on Wi-Fi.",
                "With \"Auto-connect on launch\" on, Input Leaf finds your PC again when its address changes after a restart, a hotspot restart or airplane mode. This needs an encrypted (TLS) connection you have already trusted.",
                "Choose any colour for the Accessibility cursor with a hex code, in Settings → Cursor style → Custom.",
                "The number pad types its digits and decimal point instead of acting as Home, End and arrows.",
                "Accessibility mode: Esc and Alt+← now go Back with Input Leap and Deskflow.",
                "Android TV: clicking an app opens it with one click even when its menu opens above the tile.",
                "Clipboard: text copied on the phone now reaches the PC in root mode, and with Shizuku started by root.",
                "Clipboard: images and other non-text clips are left alone, so the phone's clipboard is never cleared by Input Leaf.",
                "Accessibility mode: a small button on the screen edge switches to your phone's own keyboard for emoji, clipboard or voice, and back. Drag it anywhere along the edge.",
            ),
        ),
        VersionChangelog(
            versionName = "1.4.5",
            versionCode = 14,
            highlights = listOf(
                "Updates download and install inside the app: tap Download, then Install. F-Droid installs still update through F-Droid.",
                "The cursor clicks exactly at its tip, and the Input Leaf cursor is sharp on every screen.",
                "Choose the cursor size, and the colour and outline of the Android-style arrow, in Settings → Cursor style.",
                "Accessibility mode always uses its own cursor and keyboard now, even when Shizuku or root is set up.",
                "In Accessibility mode, the Input Leaf keyboard is used only while your mouse is on the phone. Your own keyboard comes back when it leaves, and after a disconnect or crash.",
                "Fixed an extra background process being left behind after every Shizuku session.",
                "Settings shows only the options that apply to the input method you use.",
                "Clipboard sharing: text copied on the PC can be pasted on the phone, and text copied on the phone reaches the PC when the cursor leaves.",
                "Scroll speed setting, and horizontal scrolling with Shizuku or root.",
                "Mouse side buttons work as Back and Forward.",
                "Dragging in Accessibility mode keeps up with the mouse instead of lagging behind.",
                "Fixed Shizuku never connecting on Onyx Boox tablets, where the vendor's Android build crashes Shizuku's service starter. Input Leaf now starts the injector itself as a fallback.",
                "A failed fallback no longer leaves Shizuku broken until the app restarts.",
                "Android TV: clicking an app on the home screen opens it, instead of showing the Open / Move / Info menu.",
                "Android TV: the launcher tile now shows the real Input Leaf logo and name.",
                "Android TV: the scroll wheel moves through rows like the remote, Search / Home / Apps respond to clicks, middle click goes Home, and Esc goes Back.",
            ),
        ),
        VersionChangelog(
            versionName = "1.4.4",
            versionCode = 11,
            highlights = listOf(
                "Fixed connecting a second time (or to another server) with no mouse or keyboard until the app restarted.",
                "Fixed a crash when rotating the phone while connected.",
                "Fixed Accessibility mouse clicks on Android TV devices without touch or fake-touch support.",
                "Left click now activates the accessibility element beneath the software cursor.",
                "Right click now performs Android Back on non-touch Accessibility devices.",
                "Settings can opt in to pre-release updates, and a pre-release install is offered the final release when it ships.",
            ),
        ),
        VersionChangelog(
            versionName = "1.4.3",
            versionCode = 9,
            highlights = listOf(
                "Rooted devices can grant su and inject through a uid-0 HID service, without Shizuku.",
                "New Material 3 Expressive design with dynamic color, edge-to-edge screens, and a refreshed settings layout.",
                "Fixed a crash when connecting on Android 10 and older (including Huawei HarmonyOS tablets).",
                "Saved servers now persist across restarts, with a redesigned servers page and trusted-servers manager.",
                "Optional stylus mode injects a HID pen for apps that want absolute pen input.",
                "Better macOS server key mapping and Android TV launcher support.",
                "Experimental Synergy 3 support, contributed by @joihn.",
            ),
        ),
        VersionChangelog(
            versionName = "1.4.2",
            versionCode = 8,
            highlights = listOf(
                "Show the mouse cursor when using Accessibility Service without draw-over-apps permission.",
                "Use a real HID keyboard (Shizuku) in Shizuku and Accessibility modes, attached only while the cursor is on this device.",
            ),
        ),
        VersionChangelog(
            versionName = "1.4.1",
            versionCode = 7,
            highlights = listOf(
                "Added About & Community section with developer portfolio, GitHub, LinkedIn, and contributor credits.",
                "Added update checker with intelligent F-Droid and GitHub release redirection.",
                "Added 'What's New' changelog display upon upgrading.",
                "Enhanced input injection performance and connection stability.",
            ),
        ),
        VersionChangelog(
            versionName = "1.4.0",
            versionCode = 6,
            highlights = listOf(
                "Added TLS-secured connections with TOFU certificate pinning.",
                "Added client certificate management and custom fingerprints.",
                "Modernized Material 3 UI with enhanced connection cards and favorites.",
            ),
        ),
    )

    fun getChangelog(versionName: String): VersionChangelog {
        val clean = versionName.removePrefix("v").removePrefix("V").substringBefore('-')
        return RELEASES.firstOrNull { it.versionName == clean } ?: RELEASES.first()
    }

    fun getInstallSource(context: Context): InstallSource {
        val installer = readInstallerPackageName(context)
        return resolveInstallSource(installer)
    }

    /** Whether to contact GitHub at launch; null means ask the user first. */
    fun checksOnStart(context: Context, choice: Boolean?): Boolean? =
        checksOnStart(choice, readInstallerPackageName(context), context.packageName)

    fun getCurrentVersion(context: Context): String {
        return versionNameFrom(readPackageInfo(context))
    }

    fun getCurrentVersionCode(context: Context): Long {
        return versionCodeFrom(readPackageInfo(context))
    }

    suspend fun checkUpdate(
        context: Context,
        openConnection: (URL) -> HttpURLConnection = defaultConnectionOpener,
        channel: UpdateChannel = UpdateChannel.STABLE,
    ): UpdateCheckResult {
        val currentVersion = getCurrentVersion(context)
        val isFdroid = getInstallSource(context) == InstallSource.FDROID
        // F-Droid delivers its own updates, so an F-Droid install never contacts GitHub.
        if (isFdroid) return UpdateCheckResult.Error(FDROID_UPDATES_MESSAGE)
        return checkUpdate(currentVersion, isFdroid, openConnection, channel)
    }

    /** A pre-release build stays on the pre-release channel until the user opts out. */
    fun defaultChannel(currentVersion: String): UpdateChannel =
        if ('-' in currentVersion) UpdateChannel.PRERELEASE else UpdateChannel.STABLE

    internal suspend fun checkUpdate(
        currentVersion: String,
        isFdroid: Boolean,
        openConnection: (URL) -> HttpURLConnection,
        channel: UpdateChannel = UpdateChannel.STABLE,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        // F-Droid only ships stable builds, so its users are never pointed at a pre-release.
        val prerelease = channel == UpdateChannel.PRERELEASE && !isFdroid
        try {
            val connection = openConnection(URL(if (prerelease) GITHUB_API_RELEASES else GITHUB_API_LATEST_RELEASE))
            connection.useAndDisconnect {
                val responseCode = responseCode
                if (responseCode != HttpURLConnection.HTTP_OK) {
                    return@withContext httpErrorResult(responseCode)
                }

                val responseBody = inputStream.bufferedReader().use(BufferedReader::readText)
                if (prerelease) {
                    parseReleaseListResponse(responseBody, currentVersion, isFdroid)
                } else {
                    parseLatestReleaseResponse(responseBody, currentVersion, isFdroid)
                }
            }
        } catch (e: Exception) {
            UpdateCheckResult.Error(e.message ?: "Failed to check for updates")
        }
    }

    internal val defaultConnectionOpener: (URL) -> HttpURLConnection = { url ->
        (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github.v3+json")
            setRequestProperty("User-Agent", "InputLeaf-Android")
            connectTimeout = 10000
            readTimeout = 10000
        }
    }

    /** True when [candidate] has higher SemVer precedence than [current]. */
    fun isNewerVersion(candidate: String, current: String): Boolean {
        if (candidate.isBlank() || current.isBlank()) return false
        return compareVersions(candidate, current) > 0
    }

    /**
     * SemVer precedence: the numeric core first, then a pre-release sorts below its
     * release (1.4.4-beta.1 < 1.4.4-beta.2 < 1.4.4-rc.1 < 1.4.4). Comparing the suffix
     * is what lets a pre-release install be offered the final release of the same version.
     */
    fun compareVersions(a: String, b: String): Int {
        val (coreA, preA) = splitVersion(a)
        val (coreB, preB) = splitVersion(b)
        for (i in 0 until maxOf(coreA.size, coreB.size)) {
            val diff = (coreA.getOrNull(i) ?: 0).compareTo(coreB.getOrNull(i) ?: 0)
            if (diff != 0) return diff
        }
        if (preA == null) return if (preB == null) 0 else 1
        if (preB == null) return -1
        for (i in 0 until maxOf(preA.size, preB.size)) {
            val x = preA.getOrNull(i) ?: return -1
            val y = preB.getOrNull(i) ?: return 1
            val xNum = x.toIntOrNull()
            val yNum = y.toIntOrNull()
            val diff = when {
                xNum != null && yNum != null -> xNum.compareTo(yNum)
                xNum != null -> -1
                yNum != null -> 1
                else -> x.compareTo(y)
            }
            if (diff != 0) return diff
        }
        return 0
    }

    private fun splitVersion(version: String): Pair<List<Int>, List<String>?> {
        val clean = version.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        val core = clean.substringBefore('-').split('.').mapNotNull { it.toIntOrNull() }
        val pre = clean.substringAfter('-', "").takeIf { it.isNotEmpty() }?.split('.')
        return core to pre
    }

    private fun readInstallerPackageName(context: Context): String? =
        installerPackageNameForSdk(
            sdkInt = Build.VERSION.SDK_INT,
            modernLookup = { readModernInstallerPackageName(context) },
            legacyLookup = { readLegacyInstallerPackageName(context) },
        )

    private fun readPackageInfo(context: Context): PackageInfo? =
        packageInfoForSdk(
            sdkInt = Build.VERSION.SDK_INT,
            modernLookup = { readModernPackageInfo(context) },
            legacyLookup = { readLegacyPackageInfo(context) },
        )
}

// Only called through installerPackageNameForSdk / packageInfoForSdk, which check the API level.
@SuppressLint("NewApi")
internal fun readModernInstallerPackageName(context: Context): String? =
    installSourcePackageName(context.packageManager.getInstallSourceInfo(context.packageName))

// Only called through installerPackageNameForSdk / packageInfoForSdk, which check the API level.
@SuppressLint("NewApi")
internal fun installSourcePackageName(installSourceInfo: InstallSourceInfo): String? =
    installSourceInfo.installingPackageName

@Suppress("DEPRECATION")
internal fun readLegacyInstallerPackageName(context: Context): String? =
    context.packageManager.getInstallerPackageName(context.packageName)

// Only called through installerPackageNameForSdk / packageInfoForSdk, which check the API level.
@SuppressLint("NewApi")
internal fun readModernPackageInfo(context: Context): PackageInfo =
    context.packageManager.getPackageInfo(
        context.packageName,
        PackageManager.PackageInfoFlags.of(0)
    )

@Suppress("DEPRECATION")
internal fun readLegacyPackageInfo(context: Context): PackageInfo =
    context.packageManager.getPackageInfo(context.packageName, 0)

internal fun installerPackageNameForSdk(
    sdkInt: Int,
    modernLookup: () -> String?,
    legacyLookup: () -> String?,
): String? {
    return try {
        if (sdkInt >= Build.VERSION_CODES.R) {
            modernLookup()
        } else {
            legacyLookup()
        }
    } catch (_: Exception) {
        null
    }
}

internal fun packageInfoForSdk(
    sdkInt: Int,
    modernLookup: () -> PackageInfo,
    legacyLookup: () -> PackageInfo,
): PackageInfo? {
    return try {
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            modernLookup()
        } else {
            legacyLookup()
        }
    } catch (_: Exception) {
        null
    }
}

internal fun resolveInstallSource(installerPackage: String?): InstallSource {
    return when {
        installerPackage != null &&
            (installerPackage.contains("fdroid", ignoreCase = true) ||
                installerPackage.contains("droidify", ignoreCase = true)) ->
            InstallSource.FDROID
        installerPackage != null && installerPackage.contains("vending", ignoreCase = true) ->
            InstallSource.PLAY_STORE
        else ->
            InstallSource.GITHUB
    }
}

/**
 * An APK from f-droid.org installed by hand looks the same as one from GitHub, so an unknown
 * installer is asked about. An update installed by the app itself already came from GitHub.
 */
internal fun checksOnStart(choice: Boolean?, installerPackage: String?, ownPackage: String): Boolean? = when {
    resolveInstallSource(installerPackage) == InstallSource.FDROID -> false
    choice != null -> choice
    installerPackage == ownPackage -> true
    else -> null
}

internal fun versionNameFrom(packageInfo: PackageInfo?): String =
    packageInfo?.versionName ?: UpdateService.RELEASES.first().versionName

// [sdkInt] carries the API check (a parameter so tests can cover both branches).
@SuppressLint("NewApi")
internal fun versionCodeFrom(packageInfo: PackageInfo?, sdkInt: Int = Build.VERSION.SDK_INT): Long {
    if (packageInfo == null) return UpdateService.RELEASES.first().versionCode.toLong()
    return if (sdkInt >= Build.VERSION_CODES.P) {
        packageInfo.longVersionCode
    } else {
        @Suppress("DEPRECATION")
        packageInfo.versionCode.toLong()
    }
}

internal fun httpErrorResult(responseCode: Int): UpdateCheckResult.Error =
    UpdateCheckResult.Error("HTTP error $responseCode from GitHub")

internal fun parseLatestReleaseResponse(
    responseBody: String,
    currentVersion: String,
    isFdroid: Boolean,
): UpdateCheckResult {
    return releaseResult(JSONObject(responseBody), currentVersion, isFdroid)
}

/** Picks the highest-precedence published release, pre-releases included. */
internal fun parseReleaseListResponse(
    responseBody: String,
    currentVersion: String,
    isFdroid: Boolean,
): UpdateCheckResult {
    val releases = JSONArray(responseBody)
    val newest = (0 until releases.length())
        .map(releases::getJSONObject)
        .filter { !it.optBoolean("draft") && it.optString("tag_name").isNotBlank() }
        .maxWithOrNull { a, b -> UpdateService.compareVersions(a.optString("tag_name"), b.optString("tag_name")) }
        ?: return UpdateCheckResult.UpToDate(currentVersion)
    return releaseResult(newest, currentVersion, isFdroid)
}

private fun releaseResult(
    json: JSONObject,
    currentVersion: String,
    isFdroid: Boolean,
    supportedAbis: List<String> = deviceAbis(),
): UpdateCheckResult {
    val rawTagName = json.optString("tag_name", "").trim()
    val latestVersion = rawTagName.removePrefix("v").removePrefix("V")
    val releaseNotes = json.optString("body", "").trim()
    val githubHtmlUrl = json.optString("html_url", UpdateService.GITHUB_RELEASES_WEB_URL)

    val targetUrl = if (isFdroid) {
        UpdateService.FDROID_MARKET_URI
    } else {
        githubHtmlUrl.ifEmpty { UpdateService.GITHUB_RELEASES_WEB_URL }
    }

    return if (UpdateService.isNewerVersion(latestVersion, currentVersion)) {
        UpdateCheckResult.UpdateAvailable(
            latestVersion = latestVersion,
            changelog = releaseNotes,
            updateUrl = targetUrl,
            isFdroid = isFdroid,
            // F-Droid builds are signed by F-Droid, so a GitHub APK could never update them.
            apk = if (isFdroid) null else ReleaseApkPicker.pick(
                ReleaseApkPicker.parseAssets(json), latestVersion, supportedAbis,
            ),
        )
    } else {
        UpdateCheckResult.UpToDate(currentVersion)
    }
}

internal inline fun <T> HttpURLConnection.useAndDisconnect(block: HttpURLConnection.() -> T): T {
    try {
        return block()
    } finally {
        disconnect()
    }
}

internal fun deviceAbis(): List<String> = runCatching { Build.SUPPORTED_ABIS.toList() }.getOrDefault(emptyList())
