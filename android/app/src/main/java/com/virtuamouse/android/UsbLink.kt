package com.virtuamouse.android

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.provider.Settings
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * The USB link of the SpaceView mode. There is no USB host code on the phone: SpaceView on the PC listens on 127.0.0.1 and
 * runs `adb reverse tcp:<port> tcp:<port>` for every phone with USB debugging on and authorized, so the phone just opens
 * a TCP socket to ITS OWN 127.0.0.1:<port>. Only SpaceView supports it: VirtuaMouse for Windows never listens there.
 */
object UsbLink {
    const val HOST = "127.0.0.1"
    const val CONNECT_TIMEOUT_MS = 500

    /** A probe counts as "alive" when the PC keeps the socket open (it waits for our HELLO) this long. */
    const val PROBE_WAIT_MS = 250
    const val PROBE_EVERY_MS = 4000L

    /** After a handshake over USB failed although something answered, USB is left alone for this long (no flapping). */
    const val BACKOFF_MS = 30_000L

    /** Only the SpaceView program offers USB. */
    fun wanted(kind: PcKind): Boolean = kind == PcKind.SPACEVIEW

    /** The port from the QR (`usb`), else the standard one. */
    fun port(pc: PairedPc): Int = if (pc.usbPort in 1..65535) pc.usbPort else Protocol.USB_DEFAULT_PORT

    /**
     * The line that says what is missing for USB while the session runs over Bluetooth (null = nothing to say).
     * [adbEnabled] null = the phone does not tell.
     */
    fun helpLine(adbEnabled: Boolean?, cablePlugged: Boolean): String? = when {
        adbEnabled == false -> "USB: turn on USB debugging (Settings > Developer options) to link through the cable"
        adbEnabled == true && cablePlugged ->
            "USB cable seen: accept the USB debugging prompt on this phone and keep SpaceView open on the PC"
        else -> null
    }

    /** True when something is listening behind 127.0.0.1:[port] and keeps the connection open (adb reverse set, SpaceView up). */
    fun probe(port: Int): Boolean {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(HOST, port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = PROBE_WAIT_MS
            return try {
                socket.getInputStream().read() != -1
            } catch (e: SocketTimeoutException) {
                true // nobody closed it: the PC is waiting for the HELLO
            }
        } catch (e: IOException) {
            return false
        } finally {
            try {
                socket.close()
            } catch (ignored: IOException) {
            }
        }
    }

    /** USB debugging switched on in the developer options; null when the phone does not say. */
    fun adbEnabled(context: Context): Boolean? = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED) != 0
    } catch (e: Exception) {
        null
    }

    /** A USB cable is plugged in (charger or computer: the phone cannot tell which). */
    fun cablePlugged(context: Context): Boolean = try {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) and BatteryManager.BATTERY_PLUGGED_USB != 0
    } catch (e: Exception) {
        false
    }
}
