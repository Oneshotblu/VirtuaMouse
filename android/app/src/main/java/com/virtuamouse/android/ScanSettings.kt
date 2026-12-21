package com.virtuamouse.android

import android.content.Context

/** Scanner preferences, stored in SharedPreferences "scanner_settings". */
class ScanSettings(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Send the code to the PC as soon as it is read. */
    var autoSend: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SEND, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SEND, value).apply()

    /** Press Enter on the PC after sending the code. */
    var enterAfter: Boolean
        get() = prefs.getBoolean(KEY_ENTER, true)
        set(value) = prefs.edit().putBoolean(KEY_ENTER, value).apply()

    /** Torch while scanning: 0 off, 1 low, 2 medium, 3 high. */
    var torchMode: Int
        get() = prefs.getInt(KEY_TORCH, 0).coerceIn(0, 3)
        set(value) = prefs.edit().putInt(KEY_TORCH, value.coerceIn(0, 3)).apply()

    companion object {
        const val PREFS = "scanner_settings"
        private const val KEY_AUTO_SEND = "auto_send"
        private const val KEY_ENTER = "enter_after"
        private const val KEY_TORCH = "torch_mode"

        /** Torch strength level for [mode] (1 low, 2 medium, 3 high) out of [max]: 1/3, 2/3 or max, rounded, at least 1. */
        fun torchStrength(mode: Int, max: Int): Int {
            if (mode <= 0 || max < 1) return 0
            val fraction = when (mode) {
                1 -> 1.0 / 3.0
                2 -> 2.0 / 3.0
                else -> 1.0
            }
            return Math.round(max * fraction).toInt().coerceIn(1, max)
        }
    }
}
