package com.inputleaf.android.inject

/**
 * How a privileged HID session presents the pointer.
 *
 * [MOUSE] is the relative HID mouse. [STYLUS] is the absolute pen Android treats as a
 * drawing tablet. [SIMPLE] opens no pointer device: motion goes through injected motion
 * events and Input Leaf draws its own cursor (for phones where the HID mouse tracks wrong).
 * The HID keyboard is unaffected. Accessibility does not use this choice.
 */
enum class PointerDevice {
    MOUSE,
    STYLUS,
    SIMPLE,
    ;

    val storageValue: String
        get() = when (this) {
            MOUSE -> "mouse"
            STYLUS -> "stylus"
            SIMPLE -> "simple"
        }

    companion object {
        fun fromStorage(value: String?): PointerDevice = when (value) {
            "stylus" -> STYLUS
            "simple" -> SIMPLE
            else -> MOUSE
        }
    }
}
