package com.virtuamouse.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/** One-time questions already put to the user (so each is asked at most once). */
class AppFlags(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("app_flags", Context.MODE_PRIVATE)

    var batteryOffered: Boolean
        get() = prefs.getBoolean(KEY_BATTERY_OFFERED, false)
        set(value) = prefs.edit().putBoolean(KEY_BATTERY_OFFERED, value).apply()

    var notificationsAsked: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATIONS_ASKED, false)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFICATIONS_ASKED, value).apply()

    private companion object {
        const val KEY_BATTERY_OFFERED = "battery_offered"
        const val KEY_NOTIFICATIONS_ASKED = "notifications_asked"
    }
}

/** Samsung (and others) stop background connections aggressively; being exempt from battery optimisation helps. */
object BatteryOptimization {

    fun isIgnoring(context: Context): Boolean {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return try {
            power.isIgnoringBatteryOptimizations(context.packageName)
        } catch (e: Exception) {
            true
        }
    }

    /** The system dialog "Allow VirtuaMouse to always run in the background?". */
    fun requestIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
}
