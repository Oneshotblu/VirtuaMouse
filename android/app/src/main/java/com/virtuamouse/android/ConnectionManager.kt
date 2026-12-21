package com.virtuamouse.android

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

sealed class ConnectionState {
    object BluetoothOff : ConnectionState()
    data class Idle(val message: String = "Not connected") : ConnectionState()
    data class Connecting(val pcName: String) : ConnectionState()
    data class PairingPending(val pcName: String, val sas: String) : ConnectionState()

    /**
     * [link] is the link that carries the session (Protocol.LINK_BLUETOOTH / LINK_USB);
     * [note] is a short line under the status (for example what is missing for USB).
     */
    data class Connected(
        val pcName: String,
        val rttMs: Long?,
        val link: Int = Protocol.LINK_BLUETOOTH,
        val note: String? = null
    ) : ConnectionState()

    /** [seconds]: delay before the next attempt (0 = trying right now); [reason]: why the last link ended. */
    data class Reconnecting(val pcName: String, val seconds: Int, val reason: String? = null) : ConnectionState()
    data class Failed(val message: String) : ConnectionState()
}

/**
 * One active session at a time, over ONE link: Bluetooth RFCOMM (always possible, and the only way to pair) or, for a
 * SpaceView PC, USB: a TCP socket to 127.0.0.1 that the PC's `adb reverse` forwards to SpaceView. A SpaceView session tries
 * USB first and falls back to Bluetooth; while it runs over Bluetooth a watcher moves it to USB as soon as the cable
 * answers, and a lost USB link reconnects through the same two steps. The link has exactly one writer thread (a queue),
 * so frames are never interleaved.
 */
class ConnectionManager private constructor(context: Context) {

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 8000
        private const val USB_ATTEMPTS = 4
        private const val WAKE_LOCK_TIMEOUT_MS = 12L * 60 * 60 * 1000
        private const val HEAD_POSE_MAX_PENDING = 3

        @Volatile
        private var instance: ConnectionManager? = null

        fun get(context: Context): ConnectionManager =
            instance ?: synchronized(this) {
                instance ?: ConnectionManager(context.applicationContext).also { instance = it }
            }
    }

    fun interface Listener {
        fun onStateChanged(state: ConnectionState)
    }

    /** Quick launch events, always delivered on the main thread. */
    interface QuickListener {
        /** The cached config or an icon of the active PC changed. */
        fun onQuickChanged()

        /** QL_RESULT from the PC for the last launch. */
        fun onQuickResult(slot: Int, ok: Boolean, message: String)
    }

    private class TransportException(message: String) : Protocol.ProtocolException(message)

    /** The PC answered the handshake with REJECT [reason]. */
    private class RejectException(val reason: Int) : Protocol.ProtocolException(Protocol.rejectReasonText(reason))

    /**
     * A failed attempt that may go away by itself, so the retries go on: no radio contact, the link dropping in the middle of
     * the handshake (the PC app still starting), or REJECT_BUSY (the PC still holds the old session of this very phone, for a
     * few seconds, after the app was updated or killed). Everything else (unknown phone, bad key...) needs the user.
     */
    private fun isRetryable(e: Exception): Boolean =
        e is TransportException || (e is RejectException && e.reason == Protocol.REJECT_BUSY) ||
            (e is java.io.IOException && e !is Protocol.ProtocolException)

    private val appContext = context.applicationContext

    init {
        DiagLog.init(appContext)
    }

    private val store = SecureStore.get(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newScheduledThreadPool(4)
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val quickListeners = CopyOnWriteArrayList<QuickListener>()
    private val quickStore = QuickLaunchStore(File(appContext.filesDir, "quicklaunch"))
    private val quickIcons = QuickIconAssembler()
    private val quickIconRequested = HashSet<Long>()

    @Volatile
    private var state: ConnectionState = ConnectionState.Idle("Not paired")
    /** The socket of the link in use (Bluetooth or USB), so a shutdown can close it even during the handshake. */
    @Volatile
    private var socket: java.io.Closeable? = null
    @Volatile
    private var linkWriter: LinkWriter? = null
    @Volatile
    private var session: Protocol.SecureSession? = null
    @Volatile
    private var active = false
    @Volatile
    private var currentPc: PairedPc? = null
    @Volatile
    private var lastPc: PairedPc? = null
    @Volatile
    private var autoReconnect = false
    @Volatile
    private var manualStop = false
    @Volatile
    private var sessionEpoch = 0
    /** Wall-clock time of the last frame of any kind received from the PC. */
    @Volatile
    private var lastRxAt = 0L
    @Volatile
    private var lastDisconnectReason: String? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var touchpadVisible = false
    @Volatile
    private var lastRtt: Long? = null
    /** A short line under the status (for example how to get the USB link); null = nothing to say. */
    @Volatile
    private var linkNote: String? = null

    // USB link (SpaceView)
    @Volatile
    private var usbActive = false
    /** After a USB attempt that failed although something answered on the port, USB is not tried again before this time. */
    @Volatile
    private var usbBackoffUntil = 0L
    private var usbWatchFuture: ScheduledFuture<*>? = null

    private val heldButtons = mutableSetOf<Int>()
    private val pacer: MovePacer = MovePacer(
        nanoClock = System::nanoTime,
        emit = { dx, dy -> sendInput(Protocol.move(dx, dy)) },
        scheduleFlush = { delayNanos ->
            try {
                scheduler.schedule({ pacer.flush() }, delayNanos, TimeUnit.NANOSECONDS)
            } catch (ignored: Exception) {
            }
        },
        // 8 ms (125 Hz) on Bluetooth, 4 ms on USB.
        intervalNanos = { LinkPolicy.moveIntervalNanos(usbActive) }
    )
    private var pingFuture: ScheduledFuture<*>? = null
    private var keepAliveFuture: ScheduledFuture<*>? = null
    private var reconnectFuture: ScheduledFuture<*>? = null
    private var reconnectAttempt = 0
    private var receiverRegistered = false

    private val bluetoothAdapter: BluetoothAdapter?
        get() = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            DiagLog.log("bluetooth", "adapter state: ${bluetoothStateName(btState)}")
            when (btState) {
                BluetoothAdapter.STATE_OFF -> {
                    cancelReconnect()
                    sessionEpoch++
                    if (active) lastDisconnectReason = "Bluetooth was switched off"
                    shutdown(null)
                    setState(ConnectionState.BluetoothOff)
                }
                BluetoothAdapter.STATE_ON -> {
                    val pc = lastPc
                    if (!manualStop && autoReconnect && pc != null && !pc.revoked) {
                        reconnectAttempt = 0
                        beginConnect(pc, null)
                    } else if (state is ConnectionState.BluetoothOff) {
                        setState(ConnectionState.Idle(if (store.pairedPcs().isEmpty()) "Not paired" else "Disconnected"))
                        autoConnectLast()
                    }
                }
            }
        }
    }

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
        val snapshot = state
        mainHandler.post { listener.onStateChanged(snapshot) }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun currentState(): ConnectionState = state

    // ------------------------------------------------------------ quick launch

    fun addQuickListener(listener: QuickListener) {
        if (!quickListeners.contains(listener)) quickListeners.add(listener)
    }

    fun removeQuickListener(listener: QuickListener) {
        quickListeners.remove(listener)
    }

    /** The PC whose quick launch buttons are shown: the active one, else the last used, else the newest paired. */
    private fun quickPcId(): UUID? =
        (currentPc ?: lastPc)?.pcId ?: store.pairedPcs().firstOrNull { !it.revoked }?.pcId

    /** Cached config of the active PC (available before the session is up), or null when the PC never sent one. */
    fun quickConfig(): Protocol.QlConfig? = quickPcId()?.let { quickStore.load(it) }

    /** Cached icon PNG of the active PC for [crc], or null. */
    fun quickIconFile(crc: Long): File? = quickPcId()?.let { quickStore.icon(it, crc) }

    /** Launching is possible only while the session is up. */
    fun quickLaunchEnabled(): Boolean = active

    /**
     * Asks the PC to run button [slot]. Only the slot number and the config revision go over the link; the PC
     * decides what runs. Returns false (nothing sent) when disconnected, the config is unknown or the slot is empty.
     */
    fun sendQuickLaunch(slot: Int): Boolean {
        if (!active || slot !in 0 until Protocol.QL_SLOTS) return false
        val pc = currentPc ?: return false
        val config = quickStore.load(pc.pcId) ?: return false
        if (config.slots[slot].kind == Protocol.QL_KIND_EMPTY) return false
        return linkWriter?.send(Protocol.qlLaunch(slot, config.revision)) ?: false
    }

    private fun onQuickConfig(pc: PairedPc, config: Protocol.QlConfig) {
        quickStore.save(pc.pcId, config)
        // One request per missing icon (slots may share an icon).
        for ((slot, item) in config.slots.withIndex()) {
            if (item.iconCrc == 0L || quickStore.icon(pc.pcId, item.iconCrc) != null) continue
            val first = synchronized(quickIconRequested) { quickIconRequested.add(item.iconCrc) }
            if (first) linkWriter?.send(Protocol.qlIconRequest(slot))
        }
        notifyQuickChanged()
    }

    private fun onQuickIcon(pc: PairedPc, chunk: Protocol.QlIconChunk) {
        val png = quickIcons.add(chunk) ?: return
        val wanted = quickStore.load(pc.pcId)?.slots?.any { it.iconCrc == chunk.iconCrc } == true
        if (wanted && Protocol.crc32(png) == chunk.iconCrc) {
            quickStore.saveIcon(pc.pcId, chunk.iconCrc, png)
            notifyQuickChanged()
        } else {
            // Bad or unwanted icon: forget the request so the next QL_CONFIG asks again.
            synchronized(quickIconRequested) { quickIconRequested.remove(chunk.iconCrc) }
            DiagLog.log("quick", "icon ${chunk.iconCrc} rejected (${png.size} bytes)")
        }
    }

    private fun notifyQuickChanged() {
        mainHandler.post { for (listener in quickListeners) listener.onQuickChanged() }
    }

    private fun notifyQuickResult(result: Protocol.QlResult) {
        mainHandler.post { for (listener in quickListeners) listener.onQuickResult(result.slot, result.ok, result.message) }
    }

    fun activePcId(): UUID? = if (active) currentPc?.pcId else null

    /** Link that carries the session right now. */
    fun activeLink(): Int = if (usbActive) Protocol.LINK_USB else Protocol.LINK_BLUETOOTH

    /** The program of the PC this phone is linked to or connecting to (null = no PC at the moment): drives the main menu. */
    fun linkedKind(): PcKind? = when (state) {
        is ConnectionState.Connected, is ConnectionState.Connecting, is ConnectionState.Reconnecting,
        is ConnectionState.PairingPending -> (currentPc ?: lastPc)?.kind
        else -> null
    }

    fun start() {
        DiagLog.init(appContext)
        if (!receiverRegistered) {
            try {
                ContextCompat.registerReceiver(
                    appContext,
                    bluetoothReceiver,
                    IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                receiverRegistered = true
            } catch (ignored: Exception) {
            }
        }
        if (!hasConnectPermission()) {
            setState(ConnectionState.Idle(if (store.pairedPcs().isEmpty()) "Not paired" else "Not connected"))
            return
        }
        val adapter = bluetoothAdapter
        when {
            adapter == null -> setState(ConnectionState.Failed("Bluetooth is not available"))
            !adapter.isEnabled -> setState(ConnectionState.BluetoothOff)
            state is ConnectionState.BluetoothOff || state is ConnectionState.Failed || state is ConnectionState.Idle ->
                setState(ConnectionState.Idle(if (store.pairedPcs().isEmpty()) "Not paired" else "Not connected"))
        }
    }

    /**
     * App start (or Bluetooth switched on): reconnect to the PC used last (the most recent successful
     * connection, not revoked). Does nothing when a session or attempt is running, after a manual
     * disconnect, or without the Bluetooth permission. Only a PC that was paired and authenticated
     * before is ever contacted.
     */
    fun autoConnectLast() {
        if (active || manualStop || state !is ConnectionState.Idle) return
        if (!hasConnectPermission()) return
        val pc = store.pairedPcs().firstOrNull { !it.revoked && it.lastConnected > 0L } ?: return
        connect(pc)
    }

    /**
     * A screen that needs the PC running [kind] (VirtuaMouse for the mouse modes, SpaceView for its own screen) was opened:
     * - the link is up to the PC of the other program: the session is closed WITHOUT a BYE (a BYE reads as "the user ended
     *   it" on the PC) and the phone connects to the right PC; the automatic retries then follow that one;
     * - the link is not up and nothing is being attempted: connect to that PC at once (also after a manual disconnect:
     *   opening the screen is the user asking for the PC); a retry that is only waiting out its pause is tried right now.
     * From there the normal automatic retries (0.5 s ... 15 s, for ever) keep going until the PC answers. Only a PC that was
     * paired and authenticated before is ever contacted; with none of that [kind] nothing happens.
     */
    fun ensureConnected(kind: PcKind) {
        start() // after a process restart on this screen nobody else did (idempotent)
        if (!hasConnectPermission()) return
        val pc = PcSelection.forKind(store.pairedPcs(), kind) ?: return
        val onIt = (if (active) currentPc else lastPc)?.pcId == pc.pcId
        if (active && onIt) return
        when (state) {
            is ConnectionState.PairingPending, is ConnectionState.BluetoothOff -> return
            is ConnectionState.Connecting -> if (onIt) return
            is ConnectionState.Reconnecting -> if (onIt && reconnectFuture == null) return // an attempt is running right now
            else -> Unit
        }
        if (active) {
            DiagLog.log("connect", "switching from ${currentPc?.pcName} to ${pc.pcName} (${kind.programName}), no BYE")
            sessionEpoch++
            shutdown(null)
            currentPc = null
        }
        DiagLog.log("connect", "screen opened without a link: connecting to ${pc.pcName}")
        connect(pc)
    }

    // ------------------------------------------------------------ user actions

    fun connect(pc: PairedPc) {
        manualStop = false
        autoReconnect = !pc.revoked
        lastPc = pc
        reconnectAttempt = 0
        cancelReconnect()
        beginConnect(pc, null)
    }

    fun connectPairing(offer: Protocol.PairingOffer) {
        val pc = PairedPc(
            pcId = offer.pcId,
            pcName = offer.pcName,
            btAddress = offer.btAddress,
            pcPublicKey = offer.pcPublicKey,
            pairedAt = 0L,
            lastConnected = 0L,
            serviceUuid = offer.serviceUuid,
            usbPort = offer.usbPort
        )
        manualStop = false
        autoReconnect = false
        lastPc = pc
        reconnectAttempt = 0
        cancelReconnect()
        beginConnect(pc, offer)
    }

    fun disconnect() {
        DiagLog.log("disconnect", "disconnected by the user")
        manualStop = true
        autoReconnect = false
        cancelReconnect()
        sessionEpoch++
        shutdown(Protocol.BYE_USER)
        currentPc = null
        setState(ConnectionState.Idle(if (store.pairedPcs().isEmpty()) "Not paired" else "Disconnected"))
    }

    fun removePairedPc(pc: PairedPc) {
        val isTarget = lastPc?.pcId == pc.pcId || currentPc?.pcId == pc.pcId
        if (isTarget) {
            manualStop = true
            autoReconnect = false
            cancelReconnect()
            sessionEpoch++
            val wasActive = active
            shutdown(if (wasActive) Protocol.BYE_REMOVED else null)
            currentPc = null
            setState(ConnectionState.Idle(if (store.pairedPcs().size <= 1) "Not paired" else "Disconnected"))
        }
        store.removePc(pc.pcId)
        quickStore.delete(pc.pcId)
    }

    /**
     * A mouse screen is open (true) or not (false). While one is open the CPU is kept awake with a
     * PARTIAL_WAKE_LOCK so the link keeps flowing with the screen dimmed; it is released as soon as the
     * screen pauses.
     */
    fun setTouchpadVisible(visible: Boolean) {
        touchpadVisible = visible
        if (visible) acquireWakeLock() else releaseWakeLock()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        try {
            val lock = wakeLock ?: (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VirtuaMouse:mouse")
                ?.apply { setReferenceCounted(false) }
                ?.also { wakeLock = it }
            lock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        } catch (e: Exception) {
            DiagLog.log("wakelock", "acquire failed: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            val lock = wakeLock
            if (lock != null && lock.isHeld) lock.release()
        } catch (e: Exception) {
            DiagLog.log("wakelock", "release failed: ${e.message}")
        }
    }

    /** Last reason a link ended (shown while reconnecting). */
    fun lastDisconnectReason(): String? = lastDisconnectReason

    fun releaseAll() {
        synchronized(heldButtons) { heldButtons.clear() }
        sendInput(Protocol.releaseAll())
    }

    // --------------------------------------------------------------- sending

    fun sendMove(dx: Float, dy: Float) {
        if (!active) return
        pacer.add(dx, dy)
    }

    fun sendButton(button: Int, down: Boolean) {
        if (!active) {
            // Link down (or not yet authenticated): nothing is sent and no held button is remembered, so a
            // press made during an outage can never come back as a stuck button after the reconnect.
            synchronized(heldButtons) { heldButtons.remove(button) }
            return
        }
        synchronized(heldButtons) {
            if (down) heldButtons.add(button) else heldButtons.remove(button)
        }
        pacer.flush()
        sendInput(Protocol.button(button, down))
    }

    fun sendScroll(vertical: Int, horizontal: Int) {
        if (vertical == 0 && horizontal == 0) return
        pacer.flush()
        sendInput(Protocol.scroll(vertical, horizontal))
    }

    /** Types [text] on the PC (Unicode, independent of the PC keyboard layout), in pieces of at most [Protocol.MAX_TEXT_BYTES] bytes.
     *  A piece never splits a character (surrogate pairs included). Nothing is sent while the link is down. */
    fun sendText(text: String) {
        if (!active || text.isEmpty()) return
        pacer.flush()
        var start = 0
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val n = Character.charCount(cp)
            val size = when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp < 0x10000 -> 3; else -> 4 }
            if (bytes + size > Protocol.MAX_TEXT_BYTES) {
                sendInput(Protocol.text(text.substring(start, i).toByteArray(Charsets.UTF_8)))
                start = i
                bytes = 0
            }
            bytes += size
            i += n
        }
        sendInput(Protocol.text(text.substring(start).toByteArray(Charsets.UTF_8)))
    }

    /** Presses one key with modifiers ([Protocol.MOD_CTRL] etc.); [vk] is a Windows virtual-key code. */
    fun sendKey(mods: Int, vk: Int) {
        if (!active || vk !in 1..255) return
        pacer.flush()
        sendInput(Protocol.key(mods, vk))
    }

    /** Asks the PC for one fixed window action ([Protocol.WINDOW_MINIMIZE]); nothing else is ever sent for it. */
    fun sendWindowAction(action: Int) {
        pacer.flush()
        sendInput(Protocol.windowAction(action))
    }

    fun sendZoom(delta: Int) {
        if (delta == 0) return
        pacer.flush()
        sendInput(Protocol.zoom(delta))
    }

    /**
     * HEAD_POSE for SpaceView (protocol v1.4). A pose is only worth its freshness: when the link is behind
     * ([HEAD_POSE_MAX_PENDING] frames waiting) the new one is dropped instead of queued, so the head never lags.
     */
    fun sendHeadPose(x: Float, y: Float, z: Float, confidence: Float, yaw: Float, tMs: Long): Boolean {
        if (!active) return false
        val writer = linkWriter ?: return false
        if (writer.pending() > HEAD_POSE_MAX_PENDING) return false
        return writer.send(Protocol.headPose(x, y, z, confidence, yaw, tMs))
    }

    /** HAND_FRAME for SpaceView (protocol v1.5): same freshness rule as [sendHeadPose]. */
    fun sendHandFrame(tMs: Long, hands: List<Protocol.HandWire>): Boolean {
        if (!active) return false
        val writer = linkWriter ?: return false
        if (writer.pending() > HEAD_POSE_MAX_PENDING) return false
        return writer.send(Protocol.handFrame(tMs, hands))
    }

    /** Queues an input message on the link. Never blocks. */
    private fun sendInput(plain: ByteArray): Boolean {
        if (!active) return false
        return linkWriter?.send(plain) ?: false
    }

    /** KEEPALIVE keeps the Bluetooth radio awake: Bluetooth only, and only when nothing else was sent for 100 ms. */
    private fun keepAliveTick(epoch: Int) {
        if (epoch != sessionEpoch || !active || !touchpadVisible || usbActive) return
        val writer = linkWriter ?: return
        if (writer.pending() == 0 && KeepAlivePolicy.due(true, writer.idleNanos(), usbActive)) {
            writer.send(Protocol.keepalive())
        }
    }

    // ---------------------------------------------------------- connection core

    private fun beginConnect(pc: PairedPc, offer: Protocol.PairingOffer?, retry: Boolean = false) {
        val adapter = bluetoothAdapter
        if (adapter == null) {
            setState(ConnectionState.Failed("Bluetooth is not available"))
            return
        }
        if (!adapter.isEnabled) {
            setState(ConnectionState.BluetoothOff)
            return
        }
        if (!hasConnectPermission()) {
            setState(ConnectionState.Failed("Bluetooth permission is required"))
            return
        }
        shutdown(if (active) Protocol.BYE_USER else null)
        val epoch = ++sessionEpoch
        currentPc = null
        DiagLog.log("connect", "${if (retry) "retry" else "connecting"} to ${pc.pcName} (attempt ${reconnectAttempt + 1})")
        // While retrying the user keeps seeing "Reconnecting..." with the reason, not a flickering "Connecting...".
        setState(
            if (retry) ConnectionState.Reconnecting(pc.pcName, 0, lastDisconnectReason)
            else ConnectionState.Connecting(pc.pcName)
        )
        // Bluetooth connect() blocks: always on the background thread.
        io.execute { runConnection(pc, offer, epoch) }
    }

    /** A link that is up and past the handshake: socket, streams, and what the PC answered. */
    private class Opened(
        val link: Int,
        val closeable: java.io.Closeable,
        val input: InputStream,
        val output: OutputStream,
        val handshake: HandshakeResult
    )

    @SuppressLint("MissingPermission")
    private fun runConnection(pc: PairedPc, offer: Protocol.PairingOffer?, epoch: Int) {
        var established = false
        try {
            val adapter = bluetoothAdapter
                ?: throw Protocol.ProtocolException("Bluetooth is not available")
            if (!adapter.isEnabled) {
                if (epoch == sessionEpoch) setState(ConnectionState.BluetoothOff)
                return
            }
            // SpaceView: the cable first (only to reconnect: a pairing is always made over Bluetooth), then Bluetooth.
            val tryUsb = offer == null && UsbLink.wanted(pc.kind) && System.currentTimeMillis() >= usbBackoffUntil
            val viaUsb = if (tryUsb) openUsb(pc, epoch) else null
            if (epoch != sessionEpoch) return
            val opened = viaUsb ?: openBluetooth(adapter, pc, offer, epoch) ?: return
            if (epoch != sessionEpoch) return

            val pcStatic = offer?.pcPublicKey ?: pc.pcPublicKey
            val name = opened.handshake.pcName.ifBlank { pc.pcName }
            val now = System.currentTimeMillis()
            val callback = opened.handshake.keys
            val secure = Protocol.SecureSession(callback.kP2c, callback.kC2p)
            val paired = PairedPc(
                pcId = pc.pcId,
                pcName = name,
                btAddress = pc.btAddress,
                pcPublicKey = pcStatic,
                pairedAt = store.findPc(pc.pcId)?.pairedAt?.takeIf { it > 0 } ?: now,
                lastConnected = now,
                revoked = false,
                serviceUuid = pc.serviceUuid,
                usbPort = pc.usbPort
            )
            store.savePairing(paired, replaceSameKind = offer != null).forEach { quickStore.delete(it.pcId) }
            currentPc = paired
            lastPc = paired
            session = secure
            val writer = LinkWriter(
                name = if (opened.link == Protocol.LINK_USB) "usb" else "bt",
                output = opened.output,
                encrypt = secure::encrypt,
                onFailure = { e ->
                    scheduler.execute {
                        if (epoch == sessionEpoch && active) {
                            loseConnection(paired, "Lost connection to ${paired.pcName}: ${e.message ?: "write failed"}")
                        }
                    }
                }
            )
            writer.start()
            linkWriter = writer
            usbActive = opened.link == Protocol.LINK_USB
            pacer.reset()
            quickIcons.reset()
            synchronized(quickIconRequested) { quickIconRequested.clear() }
            synchronized(heldButtons) { heldButtons.clear() }
            // A fresh authenticated session starts with every button up, whatever the previous one left behind.
            writer.send(Protocol.releaseAll())
            linkNote = null
            lastRtt = null
            active = true
            lastRxAt = now
            established = true
            reconnectAttempt = 0
            DiagLog.log("connect", "connected to ${paired.pcName} over ${linkName(opened.link)}")
            setState(connectedState())
            startHeartbeat(epoch)
            if (!usbActive && UsbLink.wanted(paired.kind)) startUsbWatch(epoch, paired)

            val end = readEncryptedLoop(epoch, paired, secure, opened.input)
            if (epoch != sessionEpoch) return

            when (end) {
                is EndReject -> {
                    shutdown(null)
                    autoReconnect = false
                    setState(ConnectionState.Failed(Protocol.rejectReasonText(end.reason)))
                }
                is EndBye -> {
                    shutdown(null)
                    autoReconnect = false
                    DiagLog.log("disconnect", "PC ended the session (BYE reason ${end.reason})")
                    when (end.reason) {
                        Protocol.BYE_REVOKED -> {
                            store.markRevoked(paired.pcId)
                            setState(ConnectionState.Failed("This phone was revoked by the PC"))
                        }
                        Protocol.BYE_REMOVED -> setState(ConnectionState.Idle("Pairing removed on the phone"))
                        Protocol.BYE_PC_CLOSING -> setState(ConnectionState.Idle("PC app closed"))
                        else -> setState(ConnectionState.Idle("Disconnected by the PC"))
                    }
                }
                EndEof -> {
                    shutdown(null)
                    if (established) handleLinkLost(paired, "Connection closed")
                }
            }
        } catch (e: Exception) {
            if (epoch == sessionEpoch) {
                shutdown(null)
                DiagLog.log("connect", "attempt ended: ${e.javaClass.simpleName}: ${e.message}")
                if (established) {
                    handleLinkLost(pc, e.message ?: "Connection lost")
                } else if (isRetryable(e) && autoReconnect && !manualStop && !pc.revoked) {
                    lastDisconnectReason = e.message ?: lastDisconnectReason
                    scheduleReconnect(pc)
                } else {
                    autoReconnect = false
                    setState(ConnectionState.Failed(e.message ?: "Connection failed"))
                }
            }
        }
    }

    /** Bluetooth: RFCOMM socket and handshake. Null = this attempt was overtaken by a newer one. */
    @SuppressLint("MissingPermission")
    private fun openBluetooth(adapter: BluetoothAdapter, pc: PairedPc, offer: Protocol.PairingOffer?, epoch: Int): Opened? {
        val device = try {
            adapter.getRemoteDevice(pc.btAddress)
        } catch (e: Exception) {
            throw Protocol.ProtocolException("Invalid Bluetooth address")
        }
        try {
            adapter.cancelDiscovery()
        } catch (ignored: Exception) {
        }

        // SpaceView publishes its own service UUID (QR `svc`); PCs without one (VirtuaMouse for Windows) use the standard UUID.
        val serviceUuid = pc.serviceUuid ?: UUID.fromString(Protocol.SERVICE_UUID)
        DiagLog.log("connect", "looking up Bluetooth service $serviceUuid${if (pc.serviceUuid == null) " (standard)" else ""}")
        val newSocket = device.createInsecureRfcommSocketToServiceRecord(serviceUuid)
        try {
            newSocket.connect()
        } catch (e: Exception) {
            closeQuietly(newSocket)
            throw TransportException("Could not connect to ${pc.pcName}")
        }
        if (epoch != sessionEpoch) {
            closeQuietly(newSocket)
            return null
        }
        socket = newSocket
        val output = newSocket.outputStream
        val input = newSocket.inputStream
        val pcStatic = offer?.pcPublicKey ?: pc.pcPublicKey
        val mode = if (offer != null) Protocol.MODE_PAIR else Protocol.MODE_RECONNECT
        val handshake = performHandshake(pc, pcStatic, mode, offer?.token, epoch, input, output)
        return Opened(Protocol.LINK_BLUETOOTH, newSocket, input, output, handshake)
    }

    /**
     * USB (SpaceView): TCP to 127.0.0.1 on the phone, which `adb reverse` carries to the PC; same handshake as Bluetooth
     * (RECONNECT). Null = no USB link (no cable, no USB debugging, SpaceView not running...): the caller uses Bluetooth.
     * REJECT_BUSY (the PC still holds the Bluetooth session that was just closed) is retried a few times.
     */
    private fun openUsb(pc: PairedPc, epoch: Int): Opened? {
        val port = UsbLink.port(pc)
        for (attempt in 1..USB_ATTEMPTS) {
            val tcp = Socket()
            try {
                tcp.tcpNoDelay = true
                tcp.connect(InetSocketAddress(UsbLink.HOST, port), UsbLink.CONNECT_TIMEOUT_MS)
            } catch (e: Exception) {
                closeQuietly(tcp)
                DiagLog.log("usb", "no USB link on $port (${e.message ?: e.javaClass.simpleName}): using Bluetooth")
                return null
            }
            socket = tcp
            if (epoch != sessionEpoch) {
                closeQuietly(tcp)
                return null
            }
            try {
                val input = tcp.getInputStream()
                val output = tcp.getOutputStream()
                tcp.soTimeout = HANDSHAKE_TIMEOUT_MS
                val handshake = performHandshake(pc, pc.pcPublicKey, Protocol.MODE_RECONNECT, null, epoch, input, output)
                tcp.soTimeout = 0
                return Opened(Protocol.LINK_USB, tcp, input, output, handshake)
            } catch (e: Exception) {
                closeQuietly(tcp)
                if (epoch != sessionEpoch) return null
                DiagLog.log("usb", "handshake over USB failed: ${e.message ?: e.javaClass.simpleName}")
                if (e is RejectException && e.reason == Protocol.REJECT_BUSY && attempt < USB_ATTEMPTS) {
                    try {
                        Thread.sleep(500)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                    continue
                }
                usbBackoffUntil = System.currentTimeMillis() + UsbLink.BACKOFF_MS
                return null
            }
        }
        return null
    }

    /**
     * While a SpaceView session runs over Bluetooth, every few seconds: does the cable answer now (adb reverse set, SpaceView
     * listening)? Then the session moves to USB (the Bluetooth one ends without a BYE, like a change of PC). Otherwise the
     * status gets the line that says what is missing for USB, if anything.
     */
    private fun startUsbWatch(epoch: Int, pc: PairedPc) {
        usbWatchFuture?.cancel(false)
        usbWatchFuture = scheduler.scheduleWithFixedDelay({
            try {
                usbWatchTick(epoch, pc)
            } catch (ignored: Exception) {
            }
        }, UsbLink.PROBE_EVERY_MS, UsbLink.PROBE_EVERY_MS, TimeUnit.MILLISECONDS)
    }

    private fun usbWatchTick(epoch: Int, pc: PairedPc) {
        if (epoch != sessionEpoch || !active || usbActive) return
        if (System.currentTimeMillis() >= usbBackoffUntil && UsbLink.probe(UsbLink.port(pc))) {
            DiagLog.log("usb", "the USB link answers: moving the session from Bluetooth to USB")
            sessionEpoch++
            shutdown(null)
            beginConnect(pc, null)
            return
        }
        val note = UsbLink.helpLine(UsbLink.adbEnabled(appContext), UsbLink.cablePlugged(appContext))
        if (note != linkNote) {
            linkNote = note
            publishConnected()
        }
    }

    private class HandshakeResult(val keys: Protocol.SessionKeys, val pcName: String)

    private sealed class EndReason
    private data class EndReject(val reason: Int) : EndReason()
    private data class EndBye(val reason: Int) : EndReason()
    private object EndEof : EndReason()

    /**
     * Handshake on one link. Runs on the connecting thread BEFORE the link's writer thread exists, so it
     * writes directly (one write per frame) and nobody else writes at the same time.
     */
    private fun performHandshake(
        pc: PairedPc,
        pcStatic: ByteArray,
        mode: Int,
        psk: ByteArray?,
        epoch: Int,
        input: InputStream,
        output: OutputStream
    ): HandshakeResult {
        val identity = store.phoneIdentity()
        val ephemeral = Protocol.generateP256KeyPair()
        val nonce = Protocol.randomBytes(16)
        val hello = Protocol.buildHello(
            mode = mode,
            targetPcId = pc.pcId,
            phoneId = identity.phoneId,
            ephPublicKey = Protocol.p256PublicBytes(ephemeral.public),
            staticPublicKey = identity.publicKey,
            noncePh = nonce,
            phoneName = identity.phoneName
        )
        try {
            writeFrameOnce(output, hello)
        } catch (e: Exception) {
            throw TransportException("Could not send HELLO")
        }

        val challengePayload = Protocol.readFrame(input)
            ?: throw TransportException("PC closed the connection")
        when (challengePayload[0].toInt() and 0xFF) {
            Protocol.TYPE_REJECT -> throw RejectException(Protocol.parseReject(challengePayload))
            Protocol.TYPE_CHALLENGE -> Unit
            else -> throw Protocol.ProtocolException("Unexpected reply from PC")
        }
        val challenge = Protocol.parseChallenge(challengePayload)
        if (challenge.pcId != pc.pcId) {
            throw Protocol.ProtocolException("That QR code belongs to a different PC")
        }

        val keys = Protocol.deriveKeys(
            hello = hello,
            challenge = challengePayload,
            phoneEphPrivate = ephemeral.private,
            phoneStaticPrivate = identity.privateKey,
            pcEphPublic = challenge.ephPublicKey,
            pcStaticPublic = pcStatic,
            token = psk
        )
        val auth = byteArrayOf(Protocol.TYPE_AUTH.toByte()) + keys.authTag()
        try {
            writeFrameOnce(output, auth)
        } catch (e: Exception) {
            throw TransportException("Could not send AUTH")
        }

        var reply = Protocol.readFrame(input)
            ?: throw TransportException("PC closed the connection")
        if (Protocol.isPending(reply)) {
            if (mode == Protocol.MODE_PAIR && epoch == sessionEpoch) {
                setState(ConnectionState.PairingPending(pc.pcName, keys.sasString()))
            }
            reply = Protocol.readFrame(input)
                ?: throw TransportException("PC closed the connection")
        }

        return when (reply[0].toInt() and 0xFF) {
            Protocol.TYPE_ACCEPT -> {
                val accept = Protocol.parseAccept(reply)
                if (!Protocol.constantTimeEquals(accept.tag, keys.acceptTag())) {
                    throw Protocol.ProtocolException("PC identity check failed")
                }
                // An accepted pairing is a normal pairing from now on: a later drop must reconnect by itself.
                if (mode == Protocol.MODE_PAIR && epoch == sessionEpoch) autoReconnect = true
                HandshakeResult(keys, accept.pcName)
            }
            Protocol.TYPE_REJECT -> throw RejectException(Protocol.parseReject(reply))
            else -> throw Protocol.ProtocolException("Unexpected reply from PC")
        }
    }

    private fun readEncryptedLoop(
        epoch: Int,
        pc: PairedPc,
        secure: Protocol.SecureSession,
        input: InputStream
    ): EndReason {
        while (epoch == sessionEpoch && active) {
            val payload = Protocol.readFrame(input) ?: return EndEof
            lastRxAt = System.currentTimeMillis()
            when (payload[0].toInt() and 0xFF) {
                Protocol.TYPE_DATA -> {
                    val plain = secure.decrypt(payload)
                    val bye = handleMessage(plain, pc)
                    if (bye != null) return EndBye(bye)
                }
                Protocol.TYPE_REJECT -> return EndReject(Protocol.parseReject(payload))
                else -> Unit
            }
        }
        return EndEof
    }

    /** Handles a decrypted PC->phone message. Returns a BYE reason when the PC ended the session. */
    private fun handleMessage(plain: ByteArray, pc: PairedPc): Int? {
        if (plain.isEmpty()) return null
        when (plain[0].toInt() and 0xFF) {
            Protocol.OP_PONG -> {
                val sentAt = Protocol.decodePong(plain)
                if (sentAt != null) {
                    val now = System.currentTimeMillis()
                    val rtt = (now - sentAt).coerceAtLeast(0)
                    if (rtt > LinkPolicy.RTT_SPIKE_MS) {
                        DiagLog.log("ping", "round trip $rtt ms on ${linkName(activeLink())}")
                    }
                    lastRtt = rtt
                    publishConnected()
                }
            }
            Protocol.OP_BYE -> return Protocol.decodeBye(plain) ?: 0
            Protocol.OP_QL_CONFIG -> Protocol.parseQlConfig(plain)?.let { onQuickConfig(pc, it) }
            Protocol.OP_QL_ICON -> Protocol.parseQlIcon(plain)?.let { onQuickIcon(pc, it) }
            Protocol.OP_QL_RESULT -> Protocol.parseQlResult(plain)?.let { notifyQuickResult(it) }
        }
        return null
    }

    private fun closeQuietly(closeable: java.io.Closeable?) {
        try {
            closeable?.close()
        } catch (ignored: Exception) {
        }
    }

    // ------------------------------------------------------------- heartbeat

    private fun startHeartbeat(epoch: Int) {
        pingFuture?.cancel(false)
        keepAliveFuture?.cancel(false)
        // PING every second. The link is lost when nothing at all (PONG or any other frame) arrived for 8 s,
        // or when a socket write has been blocked for 3 s: a stuck write must never freeze the app.
        pingFuture = scheduler.scheduleAtFixedRate({
            try {
                heartbeatTick(epoch)
            } catch (ignored: Exception) {
            }
        }, LinkPolicy.PING_INTERVAL_MS, LinkPolicy.PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
        keepAliveFuture = scheduler.scheduleAtFixedRate({
            try {
                keepAliveTick(epoch)
            } catch (ignored: Exception) {
            }
        }, 50, 50, TimeUnit.MILLISECONDS)
    }

    private fun heartbeatTick(epoch: Int) {
        if (epoch != sessionEpoch || !active) {
            pingFuture?.cancel(false)
            return
        }
        val now = System.currentTimeMillis()
        val pc = currentPc
        val stalled = linkWriter?.blockedNanos() ?: 0L
        if (LinkPolicy.writeStalled(stalled)) {
            DiagLog.log("stall", "${linkName(activeLink())} write blocked for ${stalled / 1_000_000L} ms")
            if (pc != null) loseConnection(pc, "${linkName(activeLink())} write stalled")
            return
        }
        if (LinkPolicy.linkTimedOut(now, lastRxAt)) {
            DiagLog.log("timeout", "nothing received from the PC for ${now - lastRxAt} ms")
            if (pc != null) loseConnection(pc, "No answer from ${pc.pcName}")
            return
        }
        linkWriter?.send(Protocol.ping(now))
    }

    private fun loseConnection(pc: PairedPc, message: String) {
        if (!active) return
        sessionEpoch++
        shutdown(null)
        handleLinkLost(pc, message)
    }

    private fun handleLinkLost(pc: PairedPc, message: String) {
        lastDisconnectReason = message
        DiagLog.log("disconnect", "link lost: $message")
        if (manualStop || !autoReconnect || pc.revoked) {
            setState(ConnectionState.Failed(message))
            return
        }
        scheduleReconnect(pc)
    }

    /**
     * Reconnect after a lost link: first retry at once, then after 0.5, 1, 2, 4, 8 and 15 s (15 s from then
     * on). The state stays "Reconnecting" (with the reason the last link ended) during the waits and the attempts.
     */
    private fun scheduleReconnect(pc: PairedPc) {
        cancelReconnect()
        if (manualStop || !autoReconnect || pc.revoked) return
        val delayMs = LinkPolicy.reconnectDelayMs(reconnectAttempt)
        reconnectAttempt++
        val reason = lastDisconnectReason
        DiagLog.log("reconnect", "attempt $reconnectAttempt in $delayMs ms (reason: ${reason ?: "unknown"})")
        setState(ConnectionState.Reconnecting(pc.pcName, ((delayMs + 999L) / 1000L).toInt(), reason))
        reconnectFuture = scheduler.schedule({
            reconnectFuture = null
            if (!manualStop && autoReconnect && !pc.revoked && !active) beginConnect(pc, null, retry = true)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun cancelReconnect() {
        reconnectFuture?.cancel(false)
        reconnectFuture = null
    }

    private fun shutdown(sendByeReason: Int?) {
        active = false
        pingFuture?.cancel(false)
        pingFuture = null
        keepAliveFuture?.cancel(false)
        keepAliveFuture = null
        usbWatchFuture?.cancel(false)
        usbWatchFuture = null
        pacer.reset()
        synchronized(heldButtons) { heldButtons.clear() }
        usbActive = false
        linkNote = null
        val writer = linkWriter
        linkWriter = null
        if (writer != null) {
            writer.close(if (sendByeReason != null) Protocol.bye(sendByeReason) else null)
        }
        session = null
        closeSocket()
    }

    private fun closeSocket() {
        val old = socket
        socket = null
        closeQuietly(old)
    }

    private fun connectedState(): ConnectionState.Connected =
        ConnectionState.Connected(currentPc?.pcName ?: lastPc?.pcName ?: "PC", lastRtt, activeLink(), linkNote)

    private fun publishConnected() {
        if (active) setState(connectedState())
    }

    private fun setState(newState: ConnectionState) {
        state = newState
        ConnectionService.sync(appContext, newState)
        mainHandler.post {
            for (listener in listeners) listener.onStateChanged(newState)
        }
    }

    private fun bluetoothStateName(state: Int): String = when (state) {
        BluetoothAdapter.STATE_OFF -> "OFF"
        BluetoothAdapter.STATE_TURNING_ON -> "TURNING_ON"
        BluetoothAdapter.STATE_ON -> "ON"
        BluetoothAdapter.STATE_TURNING_OFF -> "TURNING_OFF"
        else -> "UNKNOWN($state)"
    }

    private fun hasConnectPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }
}
