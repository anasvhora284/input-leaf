package com.inputleaf.android.shizuku.uhid

/**
 * Absolute HID pen. Android 15+ treats this descriptor as a drawing tablet and draws a
 * mouse cursor at the reported position.
 *
 * Report is five bytes: tip / barrel / in-range / mouse-right bits, then 16-bit absolute X and Y
 * scaled to 0..[LOGICAL_MAX].
 *
 * A right-click is a touch with the mouse's right button held: that is what opens context menus.
 * Most apps ignore a pen's barrel button, so it stays 0 (#89).
 */
internal class HidPen(
    private val sink: HidReportSink,
    private val scalesPerAxis: Boolean = !scalesToLongSide(),
) {

    fun report(x: Int, y: Int, maxX: Int, maxY: Int, inRange: Boolean, tip: Boolean, right: Boolean): Boolean {
        // Android 14+ maps both raw axes onto the longer display side with one scale;
        // scaling X by the width alone lands the pointer about 2x too far right there.
        // Android 13 and older scale each axis to its own side, so one scale stops X at 45%.
        val extent = maxOf(maxX, maxY)
        val sx = scale(x, if (scalesPerAxis) maxX else extent)
        val sy = scale(y, if (scalesPerAxis) maxY else extent)
        val bits = (if (tip || right) 0x01 else 0) or (if (inRange) 0x04 else 0) or (if (right) 0x08 else 0)
        val report = byteArrayOf(
            bits.toByte(),
            (sx and 0xFF).toByte(), ((sx shr 8) and 0xFF).toByte(),
            (sy and 0xFF).toByte(), ((sy shr 8) and 0xFF).toByte(),
        )
        return sink.sendReport(report)
    }

    private fun scale(value: Int, max: Int): Int =
        if (max <= 0) 0 else ((value.coerceIn(0, max).toLong() * LOGICAL_MAX) / max).toInt()

    companion object {
        const val LOGICAL_MAX = 32767

        /** Android 14+ maps both raw axes onto the display's longer side; 13 and older use one side per axis. */
        fun scalesToLongSide(sdk: Int = android.os.Build.VERSION.SDK_INT): Boolean = sdk >= 34

        /**
         * Measured on Android 13, 14 and 16: only 16 keeps the pen on the screen when it is
         * turned; 13 and 14 leave it in the natural orientation, so it covers part of the
         * screen (#104). Android 15 wasn't measured, so it takes the safe path too.
         */
        fun followsRotation(sdk: Int = android.os.Build.VERSION.SDK_INT): Boolean = sdk >= 36

        /**
         * Generic Desktop / Pointer. hid-input's low usage byte 0x01 sets INPUT_PROP_POINTER.
         * A Digitizer application is rejected and never becomes an input device.
         */
        fun descriptor(): ByteArray = byteArrayOf(
            0x05, 0x01,
            0x09, 0x01,
            0xA1.toByte(), 0x01,
            0x05, 0x0D,
            0x09, 0x20,
            0xA1.toByte(), 0x00,
            0x09, 0x42,
            0x09, 0x44,
            0x09, 0x32,
            0x15, 0x00,
            0x25, 0x01,
            0x75, 0x01,
            0x95.toByte(), 0x03,
            0x81.toByte(), 0x02,
            // Button 2: the mouse's right button.
            0x05, 0x09,
            0x19, 0x02,
            0x29, 0x02,
            0x95.toByte(), 0x01,
            0x81.toByte(), 0x02,
            0x95.toByte(), 0x04,
            0x81.toByte(), 0x03,
            0x05, 0x01,
            0x09, 0x30,
            0x09, 0x31,
            0x15, 0x00,
            0x26, 0xFF.toByte(), 0x7F,
            0x75, 0x10,
            0x95.toByte(), 0x02,
            0x81.toByte(), 0x02,
            0xC0.toByte(),
            0xC0.toByte(),
        )
    }
}
