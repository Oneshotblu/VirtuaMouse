package com.virtuamouse.android

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/** What the ongoing notification says for a connection state (null = no notification wanted). */
object ConnectionNotification {

    /** [serviceRunning]: a connect attempt right after a link loss keeps the notification instead of removing it. */
    fun title(state: ConnectionState, serviceRunning: Boolean): String? = when (state) {
        is ConnectionState.Connected -> "Connected to ${state.pcName}"
        is ConnectionState.Reconnecting -> "Reconnecting to ${state.pcName}…"
        is ConnectionState.Connecting -> if (serviceRunning) "Connecting to ${state.pcName}…" else null
        is ConnectionState.PairingPending -> if (serviceRunning) "Pairing with ${state.pcName}…" else null
        else -> null
    }

    fun detail(state: ConnectionState): String = when (state) {
        is ConnectionState.Connected ->
            "${linkName(state.link)} · tap to open"
        is ConnectionState.Reconnecting -> state.reason ?: "Tap to open"
        else -> "Tap to open"
    }

    fun build(context: Context, state: ConnectionState): Notification {
        ConnectionService.ensureChannel(context)
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val disconnect = PendingIntent.getService(
            context,
            1,
            Intent(context, ConnectionService::class.java).setAction(ConnectionService.ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(context, ConnectionService.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title(state, true) ?: "VirtuaMouse")
            .setContentText(detail(state))
            .setContentIntent(open)
            .addAction(0, "Disconnect", disconnect)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}

/**
 * Foreground service (type connectedDevice) that runs while the phone is connected or reconnecting to a PC.
 * It owns nothing: the connection lives in [ConnectionManager] (a process singleton), the service only keeps
 * the process at foreground priority and shows the ongoing notification with a Disconnect button.
 */
class ConnectionService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        ensureChannel(this)
    }

    override fun onDestroy() {
        running = false
        startRequested = false
        lastTitle = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = ConnectionManager.get(this)
        if (intent?.action == ACTION_DISCONNECT) {
            DiagLog.log("service", "Disconnect pressed in the notification")
            manager.disconnect()
            leaveForeground()
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val notification = ConnectionNotification.build(this, manager.currentState())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            DiagLog.log("service", "startForeground failed: ${e.javaClass.simpleName}: ${e.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun leaveForeground() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (ignored: Exception) {
        }
    }

    companion object {
        const val ACTION_DISCONNECT = "com.virtuamouse.android.action.DISCONNECT"
        const val CHANNEL_ID = "virtuamouse_connection"
        const val NOTIFICATION_ID = 1001

        @Volatile
        var running = false
            private set

        @Volatile
        private var startRequested = false

        @Volatile
        private var lastTitle: String? = null

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Connection to PC", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while VirtuaMouse is connected to a PC"
                    setShowBadge(false)
                }
            )
        }

        /**
         * Called by [ConnectionManager] on every state change: starts the service while connected or
         * reconnecting, refreshes the notification text when it changes, stops the service otherwise.
         * Never throws (starting a foreground service from the background can be refused on Android 12+).
         */
        @SuppressLint("MissingPermission") // POST_NOTIFICATIONS is optional: without it the notification is just hidden
        fun sync(context: Context, state: ConnectionState) = synchronized(this) {
            val app = context.applicationContext
            val title = ConnectionNotification.title(state, running || startRequested)
            try {
                if (title == null) {
                    if (running || startRequested) {
                        app.stopService(Intent(app, ConnectionService::class.java))
                    }
                    startRequested = false
                    lastTitle = null
                    return@synchronized
                }
                if (title == lastTitle && (running || startRequested)) return@synchronized
                lastTitle = title
                if (running) {
                    NotificationManagerCompat.from(app).notify(NOTIFICATION_ID, ConnectionNotification.build(app, state))
                } else {
                    ContextCompat.startForegroundService(app, Intent(app, ConnectionService::class.java))
                    startRequested = true
                }
            } catch (e: Exception) {
                DiagLog.log("service", "sync failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }
}
