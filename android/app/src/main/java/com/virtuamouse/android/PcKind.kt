package com.virtuamouse.android

import java.util.UUID

/**
 * The two PC programs this phone talks to. They publish different RFCOMM service UUIDs (QR `svc`), so the phone can be paired
 * with one of each at the same time. Every mouse mode (touchpad, motion, "Minority report") talks only to
 * [VIRTUAMOUSE]; "Minority report (SpaceView)" only to [SPACEVIEW].
 */
enum class PcKind(val programName: String) {
    VIRTUAMOUSE("VirtuaMouse"),
    SPACEVIEW("SpaceView");

    /** Shown when a mode needs this program's PC and none is paired yet. */
    fun pairFirstMessage(): String = when (this) {
        SPACEVIEW -> "Abbina prima SpaceView: inquadra il QR nella finestra Telefono di SpaceView"
        VIRTUAMOUSE -> "Abbina prima VirtuaMouse: inquadra il QR mostrato dal programma VirtuaMouse sul PC"
    }

    companion object {
        /** No `svc` (VirtuaMouse for Windows, every pairing made before SpaceView existed) or the standard UUID = VirtuaMouse. */
        fun of(serviceUuid: UUID?): PcKind =
            if (serviceUuid == null || serviceUuid == UUID.fromString(Protocol.SERVICE_UUID)) VIRTUAMOUSE else SPACEVIEW
    }
}

/** Which program this paired PC runs. Derived from the saved `svc`, so pairings made before 1.0.18 need no migration. */
val PairedPc.kind: PcKind get() = PcKind.of(serviceUuid)

/** Which entries the main screen shows, by the program of the PC the phone is linked to (null = not linked to any PC). */
object MainMenu {
    class Items(val mouseModes: Boolean, val spaceView: Boolean)

    fun forPc(kind: PcKind?): Items = when (kind) {
        PcKind.SPACEVIEW -> Items(mouseModes = false, spaceView = true)
        PcKind.VIRTUAMOUSE -> Items(mouseModes = true, spaceView = false)
        null -> Items(mouseModes = true, spaceView = true)
    }
}

object PcSelection {
    /**
     * The PC the phone must be connected to for a mode of [kind]: the most recently connected one of that program that is not
     * revoked. A PC that was never authenticated (lastConnected 0) is never contacted. Null = not paired: the mode says so
     * and opens the pairing.
     */
    fun forKind(pcs: List<PairedPc>, kind: PcKind): PairedPc? =
        pcs.filter { it.kind == kind && !it.revoked && it.lastConnected > 0L }.maxByOrNull { it.lastConnected }
}
