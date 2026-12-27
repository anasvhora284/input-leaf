package com.inputleaf.android.shizuku.uhid

/** How Android turns our mouse's counts into pixels the app sees. */
internal data class CursorScale(
    /** XScale: applied to the counts, so it also feeds the acceleration. */
    val counts: Double,
    /** Applied to the finished move, after the acceleration. */
    val resolution: Double = 1.0,
    /** Longest side of the resolution [resolution] is in use for; 0 when unknown, -1 while it changes. */
    val longSide: Int = 0,
)

/**
 * Reads the XScale Android applies to a mouse's counts from `dumpsys input` (#88). There is
 * no API for it; it is printed under the device's "Cursor Input Mapper".
 */
internal object CursorScaleReader {
    val DUMPSYS_INPUT = listOf("dumpsys", "input")

    /** The XScale for the device named [deviceName], or null when it isn't listed. */
    fun parse(dump: String, deviceName: String): Double? {
        val start = Regex("""^\s*Device -?\d+: ${Regex.escape(deviceName)}\s*$""", RegexOption.MULTILINE)
            .find(dump) ?: return null
        val rest = dump.substring(start.range.last + 1)
        val section = rest.substring(0, Regex("""^\s*Device -?\d+: """, RegexOption.MULTILINE).find(rest)?.range?.first ?: rest.length)
        return Regex("""XScale: ([0-9.]+)""").find(section)?.groupValues?.get(1)?.toDoubleOrNull()
    }

    /**
     * Pixels the app sees per pixel of the panel on the pointer's display: 0.75 for a 1440 px
     * wide phone set to 1080. Android moves a mouse in panel pixels, then shrinks the move to
     * the chosen resolution (measured on the Android 14 emulator). 1.0 when it isn't listed.
     */
    fun parseResolutionScale(dump: String): Double = parseLongSides(dump)?.let { (l, p) -> l.toDouble() / p } ?: 1.0

    /** Longest side of the resolution apps see and of the panel, on the pointer's display. */
    private fun parseLongSides(dump: String): Pair<Int, Int>? {
        val display = PointerDisplayReader.parse(dump) ?: 0
        val frames = Regex("""Viewport \w+: displayId=$display, .*?logicalFrame=\[([^]]*)], physicalFrame=\[([^]]*)]""")
            .find(dump) ?: return null
        // The longest side, so the panel's and the app's idea of rotation needn't agree.
        fun longSide(frame: String): Int {
            val (left, top, right, bottom) = frame.split(",").map { it.trim().toIntOrNull() ?: 0 }
            return maxOf(right - left, bottom - top)
        }
        val logical = longSide(frames.groupValues[1])
        val physical = longSide(frames.groupValues[2])
        return if (logical > 0 && physical > 0) logical to physical else null
    }

    fun read(deviceName: String, command: List<String> = DUMPSYS_INPUT): CursorScale? =
        dump(command)?.let { dump ->
            parse(dump, deviceName)?.let { CursorScale(it, parseResolutionScale(dump), parseLongSideInUse(dump)) }
        }

    /**
     * Android scales the pointer's moves by its own copy of the display's size, which comes from
     * the compositor and changes later than the viewport (seen on slow Android 14 and 16
     * emulators). The input dispatcher has a copy too, for when no pointer is printed yet.
     */
    private fun parseLongSideInUse(dump: String): Int {
        val viewport = parseLongSides(dump)?.first ?: return 0
        val display = PointerDisplayReader.parse(dump) ?: 0
        val copies = listOf(
            """DisplayViewport\[id=$display]\s+Width=(\d+), Height=(\d+)""",
            """Display: $display\s+logicalSize=(\d+)x(\d+)""",
        ).mapNotNull { Regex(it).find(dump)?.destructured }
        return if (copies.all { (w, h) -> maxOf(w.toInt(), h.toInt()) == viewport }) viewport else -1
    }

    /** Runs `dumpsys input`; needs shell or root, as the injector process has. */
    fun dump(command: List<String>): String? = runCatching {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val dump = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        dump
    }.getOrNull()
}
