package com.inputleaf.android.shizuku

import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Root cannot read the clipboard in the background, and root posing as shell makes Android
 * clear it (#77). The shell user can, so a root injector starts [ClipboardHelperMain] as
 * shell (uid 2000) for each new text clip and takes the text from its output. Writing goes
 * the same way, so a root write also comes from shell and the "Copied" overlay stays
 * hidden (#99).
 */
internal object ShellClipboardReader {
    private const val TAG = "ShellClipboardReader"
    private const val TIMEOUT_MS = 4_000L

    fun read(): String? {
        val command = command() ?: return null
        return runCatching {
            val process = ProcessBuilder("su", "2000", "-c", command).start()
            var output = ""
            val reader = Thread { output = process.inputStream.bufferedReader().readText() }.apply { start() }
            reader.join(TIMEOUT_MS)
            if (reader.isAlive) {
                process.destroy()
                Log.w(TAG, "Clipboard helper timed out")
                return null
            }
            ClipboardHelperOutput.parse(output)
        }.onFailure { Log.w(TAG, "Clipboard helper failed", it) }.getOrNull()
    }

    /**
     * Writes through the helper as shell: [text] on stdin, [uri] and [mimeType] as arguments
     * (empty stdin is fine only with a uri); false on any failure.
     */
    fun write(text: String?, uri: String?, mimeType: String?): Boolean {
        val command = (if (uri == null) command(ClipboardHelperMain.WRITE)
        else command(ClipboardHelperMain.WRITE, "'$uri'", "'$mimeType'")) ?: return false
        return runCatching {
            val process = ProcessBuilder("su", "2000", "-c", command).start()
            // Fed from its own thread so a helper that never reads can't outlast the timeout.
            Thread { runCatching { process.outputStream.use { it.write((text ?: "").toByteArray(Charsets.UTF_8)) } } }
                .apply { isDaemon = true }.start()
            if (!process.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroy()
                Log.w(TAG, "Clipboard helper timed out")
                return false
            }
            process.exitValue() == 0
        }.onFailure { Log.w(TAG, "Clipboard helper failed", it) }.getOrDefault(false)
    }

    private fun command(vararg args: String): String? {
        val apk = ownApk() ?: return null.also { Log.w(TAG, "Input Leaf's APK path not found") }
        return "CLASSPATH='$apk' exec app_process /system/bin ${ClipboardHelperMain::class.java.name} " +
            args.joinToString(" ")
    }

    /** libsu starts its daemon from its own jar, so find the APK this code was loaded from. */
    private fun ownApk(): String? = runCatching {
        File("/proc/self/maps").useLines { lines -> ClipboardHelperOutput.apkIn(lines) }
    }.getOrNull()
}

/**
 * Run as the shell user by [ShellClipboardReader]: prints the clipboard text and exits, or
 * with [WRITE] puts the text from stdin on the clipboard and exits 0 only if that worked.
 */
object ClipboardHelperMain {
    const val WRITE = "write"

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.firstOrNull() == WRITE) {
            // Empty means su dropped stdin: refuse rather than wipe the clipboard, so the app writes it.
            val text = System.`in`.bufferedReader().readText()
            val uri = args.getOrNull(1)
            val ok = (text.isNotEmpty() || uri != null) &&
                ClipboardAccess.writeText(text.ifEmpty { null }, uri, args.getOrNull(2))
            exitProcess(if (ok) 0 else 1)
        }
        val text = ClipboardAccess.readClipText()
        println(ClipboardHelperOutput.encode(text))
        exitProcess(0)
    }
}
