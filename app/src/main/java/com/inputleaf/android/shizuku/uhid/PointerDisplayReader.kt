package com.inputleaf.android.shizuku.uhid

/**
 * Reads which display Android puts the mouse pointer on from `dumpsys input` (#112). The public
 * DisplayTopology (Android 17) doesn't say which display is primary. The pointer starts on the
 * primary one, so this also answers while no mouse exists yet.
 */
internal object PointerDisplayReader {
    /** The primary display's id, or null when Android has no topology (before 16, or no monitor). */
    fun parse(dump: String): Int? =
        Regex("""\bPrimaryDisplayId: (-?\d+)""").find(dump)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it >= 0 }

    fun read(command: List<String> = CursorScaleReader.DUMPSYS_INPUT): Int? = CursorScaleReader.dump(command)?.let(::parse)
}
