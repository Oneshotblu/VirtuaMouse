package com.virtuamouse.android

import android.content.Context
import com.virtuamouse.android.gesture.HandFrame
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Loading a MediaPipe model (and compiling it for the GPU) is the slowest part of entering SpaceView. A screen that goes
 * away (rotation, a glance at another app, the screen going off) therefore does not close its trackers: it parks them here
 * for [WarmTrackers.KEEP_MS], and the next SpaceView screen picks them up instead of loading the models again.
 * A parked tracker is idle (no frames are given to it) and reports to nobody until someone takes it.
 */

/** Results of one tracker go to whichever screen holds it now; null while it is parked. */
internal class FaceRoute : FaceTrackerListener {
    @Volatile var target: FaceTrackerListener? = null
    override fun onResult(face: FaceFrame?, timestampMs: Long) { target?.onResult(face, timestampMs) }
    override fun onError(message: String) { target?.onError(message) }
}

internal class HandRoute : HandDetectorListener {
    @Volatile var target: HandDetectorListener? = null
    override fun onResult(frames: List<HandFrame>, imageAspect: Float, timestampMs: Long) {
        target?.onResult(frames, imageAspect, timestampMs)
    }
    override fun onError(message: String) { target?.onError(message) }
}

/** A tracker plus the route of its results and the factory that made it (a parked tracker of another factory is never reused). */
internal class WarmFaceTracker(private val inner: FaceTracker, val route: FaceRoute, val origin: Any) : FaceTracker by inner

internal class WarmHandDetector(private val inner: HandDetector, val route: HandRoute, val origin: Any, val numHands: Int) : HandDetector by inner

/** One parked item that is closed on its own after [keepMs]. Thread-safe; the closing never runs on the caller's thread. */
internal class WarmSlot<T : Any>(private val keepMs: Long, private val close: (T) -> Unit) {
    private val lock = Any()
    private var parked: T? = null
    private var expiry: ScheduledFuture<*>? = null

    /** The parked item, if any: it leaves the slot. */
    fun take(): T? = synchronized(lock) {
        expiry?.cancel(false)
        expiry = null
        parked.also { parked = null }
    }

    /** Keeps [item] for [keepMs]; an item already parked is closed. */
    fun park(item: T) {
        val replaced = synchronized(lock) {
            val old = parked
            expiry?.cancel(false)
            parked = item
            expiry = TIMER.schedule({ expire(item) }, keepMs, TimeUnit.MILLISECONDS)
            old
        }
        replaced?.let { closeLater(it) }
    }

    /** Closes whatever is parked now. */
    fun clear() {
        take()?.let { closeLater(it) }
    }

    private fun expire(item: T) {
        val mine = synchronized(lock) {
            if (parked === item) {
                parked = null
                expiry = null
                true
            } else {
                false
            }
        }
        if (mine) closeNow(item)
    }

    private fun closeLater(item: T) {
        try {
            TIMER.execute { closeNow(item) }
        } catch (e: Exception) {
            closeNow(item)
        }
    }

    private fun closeNow(item: T) {
        try {
            close(item)
        } catch (ignored: Throwable) {
        }
    }

    private companion object {
        val TIMER = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "tracker-warm").apply { isDaemon = true } }
    }
}

object WarmTrackers {
    const val KEEP_MS = 30_000L

    private val faceSlot = WarmSlot<WarmFaceTracker>(KEEP_MS) { it.close() }
    private val handSlot = WarmSlot<WarmHandDetector>(KEEP_MS) { it.close() }

    /** A ready face tracker reporting to [listener]: the parked one if it fits, else a new one (slow: not on the main thread). */
    @Throws(FaceTrackerException::class)
    fun face(context: Context, listener: FaceTrackerListener, allowGpu: Boolean): FaceTracker {
        val factory = FaceTrackers.factory
        faceSlot.take()?.let { warm ->
            if (warm.origin === factory && (allowGpu || warm.backend != "GPU")) {
                warm.route.target = listener
                return warm
            }
            warm.close()
        }
        val route = FaceRoute().also { it.target = listener }
        return WarmFaceTracker(factory.create(context, route, allowGpu), route, factory)
    }

    /** The screen is done with [tracker]: parked for the next screen ([keepWarm]) or closed now (may take a moment). */
    fun release(tracker: FaceTracker, keepWarm: Boolean) {
        if (tracker !is WarmFaceTracker) {
            tracker.close()
            return
        }
        tracker.route.target = null
        if (keepWarm) faceSlot.park(tracker) else tracker.close()
    }

    @Throws(HandDetectorException::class)
    fun hands(context: Context, listener: HandDetectorListener, allowGpu: Boolean, numHands: Int): HandDetector {
        val factory = HandDetectors.factory
        handSlot.take()?.let { warm ->
            if (warm.origin === factory && warm.numHands == numHands && (allowGpu || warm.backend != "GPU")) {
                warm.route.target = listener
                return warm
            }
            warm.close()
        }
        val route = HandRoute().also { it.target = listener }
        return WarmHandDetector(factory.create(context, route, allowGpu, numHands), route, factory, numHands)
    }

    fun release(detector: HandDetector, keepWarm: Boolean) {
        if (detector !is WarmHandDetector) {
            detector.close()
            return
        }
        detector.route.target = null
        if (keepWarm) handSlot.park(detector) else detector.close()
    }

    /** Closes everything parked (tests, and any time the memory is wanted back). */
    fun clear() {
        faceSlot.clear()
        handSlot.clear()
    }
}
