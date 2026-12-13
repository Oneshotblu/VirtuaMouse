package com.virtuamouse.android

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Range
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraFilter
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Observer
import com.virtuamouse.android.gesture.HandFrame
import com.virtuamouse.android.gesture.Landmark
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * "Minority report (SpaceView)": the phone sits above (or below) the monitor with the front camera towards you and tells the
 * PC where your head and your hands are, so SpaceView can draw the 3D view as a window and follow the gestures. On the
 * same camera frames MediaPipe FaceLandmarker finds the face (position in mm by [HeadPoseMath], same formula as SpaceView,
 * sent as HEAD_POSE, up to 60 per second) and HandLandmarker the hands (21 image landmarks each, sent as HAND_FRAME, up to
 * 60 per second). The two switches Head and Hands are remembered; when the phone cannot run both models on every frame
 * they take turns ([TrackerSchedule]). The camera is the front one with the widest view and the zoom is at its lowest;
 * the real field of view is worked out from the numbers the camera reports for every frame. Pictures are analysed in
 * memory and never stored or sent.
 */
class HeadTrackActivity : AppCompatActivity() {

    private lateinit var manager: ConnectionManager
    private lateinit var settings: InputSettings
    private lateinit var root: LinearLayout
    private lateinit var status: StatusStrip
    private lateinit var previewView: PreviewView
    private lateinit var overlay: FaceOverlayView
    private lateinit var handOverlay: HandOverlayView
    private lateinit var messageText: TextView
    private lateinit var statsText: TextView
    private lateinit var xText: TextView
    private lateinit var yText: TextView
    private lateinit var zText: TextView
    private lateinit var sendText: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private val renderPending = AtomicBoolean(false)

    @Volatile private var resumed = false
    @Volatile private var connected = false
    @Volatile private var reconnecting = false

    // The two switches (remembered between launches).
    @Volatile private var headOn = true
    @Volatile private var handsOn = true

    // Face tracker. Created off the main thread; the lock keeps close() from overlapping a detect() call.
    private val trackerLock = Any()
    @Volatile private var tracker: FaceTracker? = null
    private val trackerGeneration = AtomicInteger()
    private var allowGpu = true
    private var trackerError: String? = null
    private var trackerBackend = ""

    // Hand tracker: same arrangement.
    private val handLock = Any()
    @Volatile private var handTracker: HandDetector? = null
    private val handGeneration = AtomicInteger()
    private var allowHandGpu = true
    private var handError: String? = null
    private var handBackend = ""

    private var cameraError: String? = null

    private var initExecutor: ExecutorService? = null
    private var analysisExecutor: ExecutorService? = null
    private val frameBuffer = RgbaFrameBuffer()
    private var lastTimestampMs = 0L
    private val schedule = TrackerSchedule()

    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraBound = false
    private var previewUseCase: Preview? = null
    private var analysisUseCase: ImageAnalysis? = null
    private var permissionAsked = false
    private var permissionDialog: AlertDialog? = null

    // Camera choice: the front camera with the widest view (see FrontCameraPicker). A lens behind a logical camera may be
    // refused by the phone: then the logical camera is used.
    private var physicalAllowed = true
    @Volatile private var cameraLabel = ""
    private var boundCameraId: String? = null
    private var boundPhysicalId: String? = null
    private val characteristicsCache = HashMap<String, CameraCharacteristics>()

    /** What the camera can tell about its field of view; null until the camera is bound (or if it does not say). */
    @Volatile private var optics: HeadPoseMath.Optics? = null

    // The last numbers of the capture results the optics were worked out from (the camera thread only).
    private var liveFocal = 0f
    private var liveCropW = -1
    private var liveCropH = -1
    private var liveZoom = 0f
    private var liveActiveId: String? = null

    /** Field of view of the analysed picture, upright (degrees); 0 until the first frame. */
    @Volatile private var fovH = 0.0
    @Volatile private var fovV = 0.0

    /**
     * The upright size and the focal length (pixels) of an analysed frame, when it was handed over, and when the camera took
     * it (elapsedRealtime ms; the hand-over time when the camera clock is not comparable), kept until its result arrives.
     */
    private class FrameInfo(val width: Int, val height: Int, val focalPx: Double, val submittedAt: Long, val capturedAt: Long)

    /** True when the camera stamps its frames with SystemClock.elapsedRealtimeNanos(): then the picture's age can be measured. */
    @Volatile private var sensorRealtime = false

    private val headInfos = ConcurrentSkipListMap<Long, FrameInfo>()
    private val handInfos = ConcurrentSkipListMap<Long, FrameInfo>()

    private val sent = AtomicLong()
    private val streamer = HeadPoseStreamer { x, y, z, confidence, yaw, tMs ->
        manager.sendHeadPose(x, y, z, confidence, yaw, tMs).also { if (it) sent.incrementAndGet() }
    }
    private val handSent = AtomicLong()
    private val handStreamer = HandFrameStreamer { tMs, hands ->
        manager.sendHandFrame(tMs, hands).also { if (it) handSent.incrementAndGet() }
    }

    // Last results, for the screen. Written by the tracker threads, read on the main thread.
    private class Snapshot(val landmarks: List<Landmark>?, val pose: HeadPoseMath.Pose?, val aspect: Float)
    private class HandSnapshot(val frames: List<HandFrame>, val aspect: Float)

    @Volatile private var snapshot = Snapshot(null, null, 3f / 4f)
    @Volatile private var handSnapshot = HandSnapshot(emptyList(), 3f / 4f)
    @Volatile private var lastResultAt = 0L
    @Volatile private var lastHandResultAt = 0L
    private val results = AtomicInteger()
    private val handResults = AtomicInteger()
    private var lastStatsMs = 0L
    private var lastStatsResults = 0
    private var lastStatsHandResults = 0
    private var lastStatsSent = 0L
    private var lastStatsHandSent = 0L
    private var headFps = 0
    private var handsFps = 0
    private var headHz = 0
    private var handsHz = 0

    // Smoothed delay (ms) from the moment the camera took the picture to the moment its message was handed to the link; 0 = none yet.
    @Volatile private var headLatencyMs = 0.0
    @Volatile private var handsLatencyMs = 0.0

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}

        // A 180-degree flip does not recreate the activity: CameraX would keep the old target rotation.
        override fun onDisplayChanged(displayId: Int) {
            applyRotation()
        }
    }

    private val stateListener = ConnectionManager.Listener { state -> runOnUiThread { render(state) } }

    private val trackerListener = object : FaceTrackerListener {
        override fun onResult(face: FaceFrame?, timestampMs: Long) {
            if (!resumed || !headOn) return
            val info = takeFrameInfo(headInfos, timestampMs)
            val now = SystemClock.elapsedRealtime()
            lastResultAt = now
            results.incrementAndGet()
            info?.let { schedule.onHeadLatency((now - it.submittedAt).toDouble()) }
            val pose = if (face != null && info != null) {
                HeadPoseMath.faceToCameraMm(face.landmarks, info.width, info.height, face.yawRad, info.focalPx)
            } else {
                null
            }
            if (pose != null && pose.confidence > 0f) {
                val wasSent = synchronized(streamer) { streamer.onFace(pose, now) }
                if (wasSent) headLatencyMs = smooth(headLatencyMs, SystemClock.elapsedRealtime() - info!!.capturedAt)
                snapshot = Snapshot(face!!.landmarks, pose, info!!.width.toFloat() / info.height)
            } else {
                synchronized(streamer) { streamer.onNoFace(now) }
                snapshot = Snapshot(null, null, snapshot.aspect)
            }
            requestRender()
        }

        override fun onError(message: String) {
            uiHandler.post { onTrackerFailure(message) }
        }
    }

    private val handListener = object : HandDetectorListener {
        override fun onResult(frames: List<HandFrame>, imageAspect: Float, timestampMs: Long) {
            if (!resumed || !handsOn) return
            val info = takeFrameInfo(handInfos, timestampMs)
            val now = SystemClock.elapsedRealtime()
            lastHandResultAt = now
            handResults.incrementAndGet()
            info?.let { schedule.onHandsLatency((now - it.submittedAt).toDouble()) }
            val wires = frames.take(Protocol.HAND_FRAME_MAX_HANDS).map { hand ->
                val xyz = FloatArray(Protocol.HAND_POINTS * 3)
                for (i in 0 until Protocol.HAND_POINTS) {
                    val p = hand.image[i]
                    xyz[i * 3] = p.x
                    xyz[i * 3 + 1] = p.y
                    xyz[i * 3 + 2] = p.z
                }
                Protocol.HandWire(Protocol.handSide(hand.handedness), hand.score, xyz)
            }
            val wasSent = synchronized(handStreamer) { handStreamer.onHands(wires, now) }
            if (wasSent && wires.isNotEmpty() && info != null) handsLatencyMs = smooth(handsLatencyMs, SystemClock.elapsedRealtime() - info.capturedAt)
            handSnapshot = HandSnapshot(frames, if (imageAspect > 0f) imageAspect else handSnapshot.aspect)
            requestRender()
        }

        override fun onError(message: String) {
            uiHandler.post { onHandFailure(message) }
        }
    }

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                if (resumed) startCamera()
            } else {
                Toast.makeText(this, "The camera is needed to see your face and hands.", Toast.LENGTH_LONG).show()
                finish()
            }
        }

    /** The camera thread: every capture result tells the focal length, the crop and the zoom that were really used. */
    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            try {
                onCaptureResult(result)
            } catch (e: Exception) {
                // never let a number we cannot read stop the camera
            }
        }
    }

    /** Watchdog: when the camera or a tracker stops delivering results the PC must hear "no face" / "no hand", and the numbers fall. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!resumed) return
            val now = SystemClock.elapsedRealtime()
            if (headOn && now - lastResultAt > STALL_MS) {
                synchronized(streamer) { streamer.onNoFace(now) }
                snapshot = Snapshot(null, null, snapshot.aspect)
            }
            if (handsOn && now - lastHandResultAt > STALL_MS) {
                synchronized(handStreamer) { handStreamer.onNoHands(now) }
                handSnapshot = HandSnapshot(emptyList(), handSnapshot.aspect)
            }
            requestRender()
            uiHandler.postDelayed(this, WATCHDOG_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        manager = ConnectionManager.get(this)
        settings = InputSettings(this)
        headOn = settings.spaceViewHead
        handsOn = settings.spaceViewHands
        buildUi()
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)) {
            Toast.makeText(this, "This phone has no front camera.", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        manager.addListener(stateListener)
        manager.setTouchpadVisible(true) // keeps the CPU awake so the link keeps flowing
        // The PC is needed here: when the link is down, reconnect to the last PC by itself (and keep trying while it does not answer).
        manager.ensureConnected(PcKind.SPACEVIEW)
        headLatencyMs = 0.0
        handsLatencyMs = 0.0
        render(manager.currentState())
        applyImmersive()
        (getSystemService(DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, uiHandler)
        trackerError = null
        handError = null
        cameraError = null
        lastResultAt = SystemClock.elapsedRealtime()
        lastHandResultAt = lastResultAt
        renderStatic()
        statsText.text = statsLines()
        uiHandler.postDelayed(watchdog, WATCHDOG_MS)
        startTracker()
        startHandTracker()
        ensureCameraPermissionThenStart()
    }

    override fun onPause() {
        resumed = false
        uiHandler.removeCallbacks(watchdog)
        (getSystemService(DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener)
        stopCamera()
        // The models stay loaded for a while: coming back (rotation, another app for a moment) does not load them again.
        stopTracker(keepWarm = true)
        stopHandTracker(keepWarm = true)
        permissionDialog?.dismiss()
        permissionDialog = null
        // The PC hears that the head and the hands are gone instead of waiting for its own timeout.
        val now = SystemClock.elapsedRealtime()
        if (headOn) synchronized(streamer) { streamer.onNoFace(now) }
        if (handsOn) synchronized(handStreamer) { handStreamer.onNoHands(now) }
        manager.setTouchpadVisible(false)
        manager.removeListener(stateListener)
        super.onPause()
    }

    override fun onDestroy() {
        analysisExecutor?.shutdownNow()
        analysisExecutor = null
        initExecutor?.shutdown()
        initExecutor = null
        frameBuffer.release()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    // ----------------------------------------------------------------- switches

    private fun onHeadSwitch(on: Boolean) {
        headOn = on
        settings.spaceViewHead = on
        if (!resumed) return
        val now = SystemClock.elapsedRealtime()
        if (on) {
            lastResultAt = now
            startTracker()
        } else {
            stopTracker()
            // The PC is told once that the head is gone, then nothing more.
            synchronized(streamer) { streamer.onNoFace(now) }
            snapshot = Snapshot(null, null, snapshot.aspect)
            trackerError = null
        }
        statsText.text = statsLines()
        requestRender()
        renderStatic()
    }

    private fun onHandsSwitch(on: Boolean) {
        handsOn = on
        settings.spaceViewHands = on
        if (!resumed) return
        val now = SystemClock.elapsedRealtime()
        if (on) {
            lastHandResultAt = now
            startHandTracker()
        } else {
            stopHandTracker()
            synchronized(handStreamer) { handStreamer.onNoHands(now) }
            handSnapshot = HandSnapshot(emptyList(), handSnapshot.aspect)
            handError = null
        }
        statsText.text = statsLines()
        requestRender()
        renderStatic()
    }

    // ----------------------------------------------------------------- trackers

    // Two threads: the face model and the hand model load side by side instead of one after the other.
    private fun initThread(): ExecutorService =
        initExecutor ?: Executors.newFixedThreadPool(2) { r -> Thread(r, "tracker-init") }.also { initExecutor = it }

    private fun startTracker() {
        if (!headOn) return
        val generation = trackerGeneration.incrementAndGet()
        val gpu = allowGpu
        initThread().execute {
            try {
                val created = WarmTrackers.face(applicationContext, trackerListener, gpu)
                var keep = false
                synchronized(trackerLock) {
                    if (generation == trackerGeneration.get() && resumed && headOn) {
                        tracker = created
                        keep = true
                    }
                }
                if (keep) {
                    trackerBackend = created.backend
                    uiHandler.post { if (generation == trackerGeneration.get()) renderStatic() }
                } else {
                    WarmTrackers.release(created, keepWarm = true)
                }
            } catch (e: FaceTrackerException) {
                uiHandler.post { if (generation == trackerGeneration.get()) showTrackerError(e.message ?: "Could not start the face tracker.") }
            } catch (t: Throwable) {
                uiHandler.post { if (generation == trackerGeneration.get()) showTrackerError("Could not start the face tracker.") }
            }
        }
    }

    /** [keepWarm]: the screen is only leaving, the loaded model is parked for the next one; otherwise it is closed (off the main thread). */
    private fun stopTracker(keepWarm: Boolean = false) {
        trackerGeneration.incrementAndGet()
        val old = synchronized(trackerLock) { tracker.also { tracker = null } } ?: return
        if (keepWarm) {
            WarmTrackers.release(old, keepWarm = true)
            return
        }
        // Closing the native tracker can take a moment: never on the main thread.
        try {
            initThread().execute { try { WarmTrackers.release(old, keepWarm = false) } catch (ignored: Throwable) { } }
        } catch (e: Exception) {
            try { WarmTrackers.release(old, keepWarm = false) } catch (ignored: Throwable) { }
        }
    }

    private fun onTrackerFailure(message: String) {
        if (!resumed || !headOn) return
        if (tracker?.backend == "GPU" && allowGpu) {
            // The GPU path failed while running: restart once on the CPU.
            allowGpu = false
            stopTracker()
            startTracker()
            return
        }
        showTrackerError(message)
    }

    private fun showTrackerError(message: String) {
        trackerError = message
        renderStatic()
    }

    private fun startHandTracker() {
        if (!handsOn) return
        val generation = handGeneration.incrementAndGet()
        val gpu = allowHandGpu
        initThread().execute {
            try {
                val created = WarmTrackers.hands(applicationContext, handListener, gpu, Protocol.HAND_FRAME_MAX_HANDS)
                var keep = false
                synchronized(handLock) {
                    if (generation == handGeneration.get() && resumed && handsOn) {
                        handTracker = created
                        keep = true
                    }
                }
                if (keep) {
                    handBackend = created.backend
                    uiHandler.post { if (generation == handGeneration.get()) renderStatic() }
                } else {
                    WarmTrackers.release(created, keepWarm = true)
                }
            } catch (e: HandDetectorException) {
                uiHandler.post { if (generation == handGeneration.get()) showHandError(e.message ?: "Could not start the hand tracker.") }
            } catch (t: Throwable) {
                uiHandler.post { if (generation == handGeneration.get()) showHandError("Could not start the hand tracker.") }
            }
        }
    }

    private fun stopHandTracker(keepWarm: Boolean = false) {
        handGeneration.incrementAndGet()
        val old = synchronized(handLock) { handTracker.also { handTracker = null } } ?: return
        if (keepWarm) {
            WarmTrackers.release(old, keepWarm = true)
            return
        }
        try {
            initThread().execute { try { WarmTrackers.release(old, keepWarm = false) } catch (ignored: Throwable) { } }
        } catch (e: Exception) {
            try { WarmTrackers.release(old, keepWarm = false) } catch (ignored: Throwable) { }
        }
    }

    private fun onHandFailure(message: String) {
        if (!resumed || !handsOn) return
        if (handTracker?.backend == "GPU" && allowHandGpu) {
            allowHandGpu = false
            stopHandTracker()
            startHandTracker()
            return
        }
        showHandError(message)
    }

    private fun showHandError(message: String) {
        handError = message
        renderStatic()
    }

    // ------------------------------------------------------------------ camera

    private fun ensureCameraPermissionThenStart() {
        if (isFinishing) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
            return
        }
        if (permissionAsked || permissionDialog?.isShowing == true) return
        permissionAsked = true
        permissionDialog = AlertDialog.Builder(this)
            .setTitle("Camera access")
            .setMessage(
                "SpaceView uses the front camera to find your face and your hands and to measure where they are. " +
                    "Pictures are analysed on the phone only and are never saved or sent: only the head position and the hand points (a few numbers) go to your PC."
            )
            .setCancelable(false)
            .setNegativeButton("Not now") { _, _ ->
                Toast.makeText(this, "SpaceView needs the camera.", Toast.LENGTH_SHORT).show()
                finish()
            }
            .setPositiveButton("Allow") { _, _ -> cameraPermission.launch(Manifest.permission.CAMERA) }
            .show()
    }

    private fun startCamera() {
        if (cameraBound || isFinishing) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (cameraBound || !resumed || isFinishing) return@addListener
            val provider = try {
                future.get()
            } catch (e: Exception) {
                showCameraError("Could not open the camera.")
                return@addListener
            }
            cameraProvider = provider
            val hasFront = try {
                provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
            } catch (e: Exception) {
                false
            }
            if (!hasFront) {
                Toast.makeText(this, "This phone has no front camera.", Toast.LENGTH_LONG).show()
                finish()
                return@addListener
            }
            try {
                bindCamera(provider)
            } catch (e: Exception) {
                showCameraError("Could not start the camera.")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** Every front camera and every lens behind one, with the numbers FrontCameraPicker needs (never throws). */
    private fun frontCandidates(): List<FrontCameraPicker.Candidate> {
        val out = ArrayList<FrontCameraPicker.Candidate>()
        try {
            val cameras = getSystemService(CAMERA_SERVICE) as CameraManager
            for (id in cameras.cameraIdList) {
                val ch = cameras.getCameraCharacteristics(id)
                if (ch.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT) continue
                characteristicsCache[id] = ch
                // The camera itself: the first focal length (a logical camera lists the lenses behind it) and its lowest zoom.
                val minZoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.lower ?: 1f else 1f
                candidateOf(id, null, ch, minZoom, firstFocal = true)?.let { out.add(it) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    for (physicalId in ch.physicalCameraIds) {
                        try {
                            val pc = cameras.getCameraCharacteristics(physicalId)
                            characteristicsCache[physicalId] = pc
                            candidateOf(id, physicalId, pc, 1f, firstFocal = false)?.let { out.add(it) }
                        } catch (e: Exception) {
                            // a lens we cannot read is simply not a candidate
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // no list: the default front camera is used
        }
        return out
    }

    private fun candidateOf(id: String, physicalId: String?, ch: CameraCharacteristics, minZoom: Float, firstFocal: Boolean): FrontCameraPicker.Candidate? {
        val physical = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val focals = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: return null
        val focal = (if (firstFocal) focals.firstOrNull() else focals.minOrNull()) ?: return null
        val pixels = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val active = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val (w, h) = if (pixels != null && active != null) {
            HeadPoseMath.activeArrayMm(physical.width, physical.height, pixels.width, pixels.height, active.width(), active.height())
        } else {
            physical.width to physical.height
        }
        return FrontCameraPicker.Candidate(id, physicalId, focal, w, h, minZoom)
    }

    /** The camera CameraX must open for [choice]; null = the default front camera. */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun selectorFor(choice: FrontCameraPicker.Candidate?): CameraSelector {
        if (choice == null) return CameraSelector.DEFAULT_FRONT_CAMERA
        val builder = CameraSelector.Builder()
            .requireLensFacing(CameraSelector.LENS_FACING_FRONT)
            .addCameraFilter(CameraFilter { infos ->
                val wanted = infos.filter { Camera2CameraInfo.from(it).cameraId == choice.cameraId }
                if (wanted.isEmpty()) infos else wanted
            })
        if (choice.physicalId != null) builder.setPhysicalCameraId(choice.physicalId)
        return builder.build()
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun bindCamera(provider: ProcessCameraProvider) {
        val rotation = currentRotation()
        val candidates = frontCandidates()
        val choice = FrontCameraPicker.pick(if (physicalAllowed) candidates else candidates.filter { it.physicalId == null })
        val preview = Preview.Builder()
            // 4:3 = the whole sensor of a front camera (a 16:9 picture would crop the top and bottom: less field of view).
            // Small on purpose: it is only a mirror for the person, and every pixel of it is work for the camera and the GPU.
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(android.util.Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build()
            )
            .setTargetRotation(rotation)
            .build()
            .also { it.surfaceProvider = previewView.surfaceProvider }
        // 640 x 480 (4:3, the whole sensor): enough pixels between the pupils at 1 m for a distance good to a couple of centimetres.
        val analysisBuilder = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(android.util.Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build()
            )
            .setTargetRotation(rotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
        // The capture results tell the focal length, the crop and the zoom that were really used.
        val extender = Camera2Interop.Extender(analysisBuilder).setSessionCaptureCallback(captureCallback)
        // A fixed high frame rate (the highest the camera has, up to 60): the auto-exposure may not drop to 15 fps in a dim room,
        // and the newest picture is never more than a few milliseconds old.
        frontFpsRange(choice)?.let { extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it.first, it.second)) }
        val analysis = analysisBuilder.build()
        val executor = analysisExecutor ?: Executors.newSingleThreadExecutor { r ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
                r.run()
            }, "head-analysis")
        }.also { analysisExecutor = it }
        analysis.setAnalyzer(executor) { image -> analyse(image) }
        previewUseCase = preview
        analysisUseCase = analysis

        provider.unbindAll()
        var used = choice
        val camera: Camera = try {
            provider.bindToLifecycle(this, selectorFor(choice), preview, analysis)
        } catch (e: Exception) {
            // The phone does not take that camera (or that lens) with these use cases: the default front camera.
            used = null
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)
        }
        cameraBound = true
        cameraError = null
        val info = Camera2CameraInfo.from(camera.cameraInfo)
        boundCameraId = info.cameraId
        boundPhysicalId = used?.physicalId
        sensorRealtime = characteristicsOf(info.cameraId)?.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        cameraLabel = if (used != null) FrontCameraPicker.label(used) else "camera ${info.cameraId}"
        optics = if (used != null) {
            HeadPoseMath.Optics(used.focalMm, used.sensorWmm, used.sensorHmm)
        } else {
            readOptics(info)
        }
        if (optics == null) {
            showCameraError(NO_OPTICS)
        }
        // The lowest zoom the camera takes (below 1 on a phone that has an ultra-wide lens behind its front camera).
        camera.cameraInfo.zoomState.observe(this, Observer<ZoomState> { zoom ->
            if (zoom.zoomRatio > zoom.minZoomRatio + 0.001f) camera.cameraControl.setZoomRatio(zoom.minZoomRatio)
        })
        camera.cameraInfo.cameraState.observe(this) { cameraState ->
            if (cameraState.error != null) {
                if (boundPhysicalId != null && physicalAllowed) {
                    // The lens behind the camera did not work: the camera itself, once.
                    physicalAllowed = false
                    stopCamera()
                    startCamera()
                } else {
                    showCameraError("Camera problem: it may be in use by another app.")
                }
            } else if (cameraError != null && optics != null) {
                cameraError = null
                renderStatic()
            }
        }
    }

    /** The AE frame-rate range to ask for: the best one of the chosen camera (or of any front camera); null = leave it to the phone. */
    private fun frontFpsRange(choice: FrontCameraPicker.Candidate?): Pair<Int, Int>? {
        val characteristics = choice?.let { characteristicsCache[it.cameraId] }
            ?: characteristicsCache.values.firstOrNull { it.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT }
            ?: return null
        val ranges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        return FpsPicker.pick(ranges.map { it.lower to it.upper })
    }

    /** Focal length and the size of the active pixel array, as the camera reports them (null if a number is missing). */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun readOptics(info: Camera2CameraInfo): HeadPoseMath.Optics? {
        return try {
            val physical = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
            val focal = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
            val pixels = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val active = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val (w, h) = if (pixels != null && active != null) {
                HeadPoseMath.activeArrayMm(physical.width, physical.height, pixels.width, pixels.height, active.width(), active.height())
            } else {
                physical.width to physical.height
            }
            HeadPoseMath.Optics(focal, w, h).takeIf { it.focalLengthMm > 0f && it.arrayWidthMm > 0f && it.arrayHeightMm > 0f }
        } catch (e: Exception) {
            null
        }
    }

    private fun characteristicsOf(id: String?): CameraCharacteristics? {
        if (id == null) return null
        characteristicsCache[id]?.let { return it }
        return try {
            (getSystemService(CAMERA_SERVICE) as CameraManager).getCameraCharacteristics(id).also { characteristicsCache[id] = it }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Camera thread, every capture result: when the focal length, the crop region, the zoom or the active lens change, the
     * optics are worked out again from the sensor that is really working (so the head distance uses the REAL field of view).
     */
    private fun onCaptureResult(result: TotalCaptureResult) {
        val focal = result.get(CaptureResult.LENS_FOCAL_LENGTH) ?: return
        val crop = result.get(CaptureResult.SCALER_CROP_REGION)
        val zoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1f else 1f
        val activeId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null
        val cropW = crop?.width() ?: 0
        val cropH = crop?.height() ?: 0
        if (focal == liveFocal && cropW == liveCropW && cropH == liveCropH && zoom == liveZoom && activeId == liveActiveId) return
        liveFocal = focal
        liveCropW = cropW
        liveCropH = cropH
        liveZoom = zoom
        liveActiveId = activeId
        val base = characteristicsOf(boundCameraId) ?: return
        val sensor = characteristicsOf(activeId ?: boundPhysicalId) ?: base
        val physical = sensor.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return
        val pixels = sensor.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: return
        val active = sensor.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val baseActive = base.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: active
        // The crop region is in the active array of the camera that was opened: scaled to the sensor that is really working.
        val scaleW = if (baseActive.width() > 0) active.width().toDouble() / baseActive.width() else 1.0
        val scaleH = if (baseActive.height() > 0) active.height().toDouble() / baseActive.height() else 1.0
        val live = HeadPoseMath.lensOptics(
            focal, physical.width, physical.height, pixels.width, pixels.height,
            active.width(), active.height(), (cropW * scaleW).roundToInt(), (cropH * scaleH).roundToInt(), zoom,
        ) ?: return
        optics = live
        if (cameraError == NO_OPTICS) uiHandler.post { if (optics != null) { cameraError = null; renderStatic() } }
    }

    private fun stopCamera() {
        try {
            cameraProvider?.unbindAll()
        } catch (ignored: Exception) {
        }
        cameraBound = false
        previewUseCase = null
        analysisUseCase = null
        optics = null
        boundCameraId = null
        boundPhysicalId = null
        liveFocal = 0f
        liveCropW = -1
        liveCropH = -1
        liveZoom = 0f
        liveActiveId = null
    }

    private fun currentRotation(): Int = previewView.display?.rotation ?: Surface.ROTATION_0

    private fun applyRotation() {
        val rotation = currentRotation()
        previewUseCase?.targetRotation = rotation
        analysisUseCase?.targetRotation = rotation
    }

    private fun showCameraError(message: String) {
        cameraError = message
        renderStatic()
    }

    /** Runs on the analysis thread for every frame; every frame is closed. */
    private fun analyse(image: ImageProxy) {
        try {
            val face = if (headOn) tracker else null
            val hand = if (handsOn) handTracker else null
            val lens = optics
            if (!resumed || lens == null) return
            val plan = schedule.next(face != null, hand != null)
            if (!plan.head && !plan.hands) return
            val focalPx = HeadPoseMath.focalPx(lens, image.width, image.height) ?: return
            val plane = image.planes[0]
            val pixels = frameBuffer.pixels(plane.buffer, plane.rowStride, image.width, image.height)
            // Strictly increasing timestamps (ms) are required by the live-stream trackers.
            val ts = max(SystemClock.elapsedRealtime(), lastTimestampMs + 1)
            lastTimestampMs = ts
            // The trackers get the rotation of THIS frame, so the landmarks are always in the upright picture.
            val rotation = image.imageInfo.rotationDegrees
            val sideways = rotation == 90 || rotation == 270
            val w = if (sideways) image.height else image.width
            val h = if (sideways) image.width else image.height
            fovH = HeadPoseMath.fovDeg(focalPx, w)
            fovV = HeadPoseMath.fovDeg(focalPx, h)
            val info = FrameInfo(w, h, focalPx, ts, capturedAtMs(image, SystemClock.elapsedRealtime()))
            if (plan.head) {
                headInfos[ts] = info
                while (headInfos.size > MAX_PENDING_FRAMES) headInfos.pollFirstEntry()
                synchronized(trackerLock) { tracker?.detect(pixels, image.width, image.height, rotation, ts) }
            }
            if (plan.hands) {
                handInfos[ts] = info
                while (handInfos.size > MAX_PENDING_FRAMES) handInfos.pollFirstEntry()
                synchronized(handLock) { handTracker?.detect(pixels, image.width, image.height, rotation, ts) }
            }
        } catch (e: Exception) {
            // A bad frame must never crash the screen: skip it.
        } finally {
            image.close()
        }
    }

    /** When the camera took [image], on the elapsedRealtime clock; [now] when the camera's clock is another one or its stamp is not believable. */
    private fun capturedAtMs(image: ImageProxy, now: Long): Long {
        if (!sensorRealtime) return now
        val ms = image.imageInfo.timestamp / 1_000_000L
        return if (ms in (now - MAX_FRAME_AGE_MS)..now) ms else now
    }

    private fun smooth(old: Double, sample: Long): Double = if (old == 0.0) sample.toDouble() else old + (sample - old) * 0.2

    /** The size and focal length of the frame a result belongs to; older frames (dropped by the tracker) are forgotten. */
    private fun takeFrameInfo(infos: ConcurrentSkipListMap<Long, FrameInfo>, timestampMs: Long): FrameInfo? {
        val info = infos[timestampMs] ?: infos.lastEntry()?.value
        infos.headMap(timestampMs, true).clear()
        return info
    }

    // ---------------------------------------------------------------------- UI

    private fun buildUi() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        root = LinearLayout(this).apply {
            orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.vm_bg))
            fitsSystemWindows = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            applyInsets(view, insets)
            insets
        }

        status = StatusStrip(this)
        val previewArea = buildPreviewArea()
        val info = buildInfo()

        if (landscape) {
            root.addView(previewArea, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            side.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            side.addView(ScrollView(this).apply { addView(info) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            root.addView(side, LinearLayout.LayoutParams(dp(300f), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginStart = dp(10f) })
        } else {
            root.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            root.addView(previewArea, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(8f)
                bottomMargin = dp(8f)
            })
            root.addView(info, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(root)
    }

    private fun buildPreviewArea(): View {
        val area = FrameLayout(this).apply {
            clipToOutline = true
            background = roundedBackground(0xFF05070A.toInt(), dp(14f).toFloat())
        }
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
        area.addView(previewView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = FaceOverlayView(this)
        area.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        handOverlay = HandOverlayView(this)
        area.addView(handOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        messageText = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            background = roundedBackground(0xCC000000.toInt(), dp(12f).toFloat())
            visibility = View.GONE
        }
        area.addView(messageText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            marginStart = dp(12f)
            marginEnd = dp(12f)
        })

        statsText = TextView(this).apply {
            textSize = 11f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            setPadding(dp(10f), dp(4f), dp(10f), dp(6f))
        }
        area.addView(statsText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
        return area
    }

    private fun buildInfo(): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            background = roundedBackground(
                ContextCompat.getColor(context, R.color.vm_surface), dp(12f).toFloat(),
                ContextCompat.getColor(context, R.color.vm_surface_high)
            )
        }
        val switches = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        switches.addView(switchCell("Head", headOn) { onHeadSwitch(it) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        switches.addView(switchCell("Hands", handsOn) { onHandsSwitch(it) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        column.addView(switches, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6f) })

        val numbers = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        xText = numberCell(numbers, "X (right)")
        yText = numberCell(numbers, "Y (up)")
        zText = numberCell(numbers, "Z (distance)")
        column.addView(numbers, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        sendText = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(8f), 0, 0)
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
        }
        column.addView(sendText)
        column.addView(TextView(this).apply {
            text = HINT
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            setPadding(0, dp(6f), 0, 0)
        })
        return column
    }

    /** A switch with its label; the listener is attached after the initial state is set (it must not fire for that). */
    private fun switchCell(label: String, on: Boolean, onChange: (Boolean) -> Unit): SwitchCompat =
        SwitchCompat(this).apply {
            text = label
            textSize = 15f
            isChecked = on
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }

    private fun numberCell(parent: LinearLayout, label: String): TextView {
        val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        cell.addView(TextView(this).apply {
            text = label
            textSize = 11f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
        })
        val value = TextView(this).apply {
            text = NO_VALUE
            textSize = 22f
            setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
        }
        cell.addView(value)
        parent.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return value
    }

    /** At most one pending refresh: results can arrive faster than the screen redraws. */
    private fun requestRender() {
        if (renderPending.compareAndSet(false, true)) {
            uiHandler.post {
                renderPending.set(false)
                if (resumed) renderFrame()
            }
        }
    }

    private fun renderFrame() {
        val snap = snapshot
        val handSnap = handSnapshot
        overlay.update(if (headOn) snap.landmarks else null, snap.aspect)
        handOverlay.update(if (handsOn) handSnap.frames else emptyList(), 0, handSnap.aspect, ContextCompat.getColor(this, R.color.vm_accent))
        val pose = if (headOn) snap.pose else null
        // Only when the text really changes: setText makes the view measure itself again, 30 to 60 times a second.
        setIfChanged(xText, pose?.let { signed(it.x) } ?: NO_VALUE)
        setIfChanged(yText, pose?.let { signed(it.y) } ?: NO_VALUE)
        setIfChanged(zText, pose?.let { "${it.z.roundToInt()} mm" } ?: NO_VALUE)
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatsMs >= 500L) {
            val seconds = (now - lastStatsMs) / 1000.0
            val total = results.get()
            val totalHands = handResults.get()
            val totalSent = sent.get()
            val totalHandSent = handSent.get()
            if (lastStatsMs != 0L && seconds > 0) {
                headFps = ((total - lastStatsResults) / seconds).roundToInt()
                handsFps = ((totalHands - lastStatsHandResults) / seconds).roundToInt()
                headHz = ((totalSent - lastStatsSent) / seconds).roundToInt()
                handsHz = ((totalHandSent - lastStatsHandSent) / seconds).roundToInt()
            }
            lastStatsMs = now
            lastStatsResults = total
            lastStatsHandResults = totalHands
            lastStatsSent = totalSent
            lastStatsHandSent = totalHandSent
            statsText.text = statsLines()
            val head = if (!headOn) "head off" else if (pose == null) "head: no face" else "head $headHz Hz"
            val hands = if (!handsOn) "hands off" else if (handSnap.frames.isEmpty()) "hands: none" else "hands $handsHz Hz"
            sendText.text = if (connected) "To the PC: $head · $hands" else "Not connected to a PC"
        }
        renderStatic()
    }

    private fun setIfChanged(view: TextView, text: String) {
        if (view.text.toString() != text) view.text = text
    }

    /**
     * Two lines on the preview: for each tracker its rate, the delay from the camera picture to the message handed to the
     * link (ms) and where it runs (GPU or CPU); then the real field of view and the camera chosen.
     */
    private fun statsLines(): String {
        fun part(name: String, on: Boolean, fps: Int, latency: Double, backend: String): String {
            if (!on) return "$name off"
            val ms = if (latency > 0.0) "${latency.roundToInt()} ms" else "— ms"
            return "$name $fps fps · $ms" + if (backend.isEmpty()) "" else " · $backend"
        }
        val turns = if (headOn && handsOn && schedule.alternating) " · taking turns" else ""
        val fov = if (fovH > 0) "FOV H ${fovH.roundToInt()}° · V ${fovV.roundToInt()}°" else "FOV —"
        val camera = if (cameraLabel.isEmpty()) "" else " · $cameraLabel"
        return "${part("head", headOn, headFps, headLatencyMs, trackerBackend)}\n" +
            "${part("hands", handsOn, handsFps, handsLatencyMs, handBackend)}$turns\n$fov$camera"
    }

    /** The message in the middle of the preview: the most important thing the person has to know. */
    private fun renderStatic() {
        if (!::messageText.isInitialized) return
        val ready = (!headOn || tracker != null) && (!handsOn || handTracker != null)
        val text = SpaceViewMessages.pick(
            headOn, handsOn, trackerError ?: handError, cameraError, ready, connected,
            snapshot.pose != null, handSnapshot.frames.isNotEmpty(), reconnecting,
        )
        if (text == null) {
            messageText.visibility = View.GONE
        } else {
            if (messageText.text.toString() != text) messageText.text = text
            messageText.visibility = View.VISIBLE
        }
    }

    private fun render(state: ConnectionState) {
        connected = state is ConnectionState.Connected
        reconnecting = state is ConnectionState.Connecting || state is ConnectionState.Reconnecting
        status.render(state)
        renderStatic()
    }

    private fun signed(mm: Float): String {
        val v = mm.roundToInt()
        return (if (v > 0) "+$v" else "$v") + " mm"
    }

    private fun applyInsets(view: View, insets: WindowInsetsCompat) {
        val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
        val gestures = insets.getInsets(WindowInsetsCompat.Type.systemGestures())
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        val margin = dp(8f)
        val left = max(max(cutout.left, gestures.left), bars.left) + margin
        val top = max(max(cutout.top, gestures.top), bars.top) + margin
        val right = max(max(cutout.right, gestures.right), bars.right) + margin
        val bottom = max(max(cutout.bottom, gestures.bottom), bars.bottom) + margin
        if (view.paddingLeft != left || view.paddingTop != top || view.paddingRight != right || view.paddingBottom != bottom) {
            view.setPadding(left, top, right, bottom)
        }
    }

    private fun applyImmersive() {
        val controller = WindowCompat.getInsetsController(window, root)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private companion object {
        const val WATCHDOG_MS = 100L
        const val STALL_MS = 400L
        const val MAX_PENDING_FRAMES = 64
        const val MAX_FRAME_AGE_MS = 1000L
        const val NO_VALUE = "—"
        const val HINT = "Put the phone above the centre of the monitor, camera facing you."
        const val NO_OPTICS = "This camera does not report its field of view (sensor size and focal length): the distance cannot be measured."
    }
}

/**
 * The face drawn over the camera preview: a box around the 478 landmarks, the two irises and the line between them.
 * Landmarks are in the upright analysed image (x right, y down, 0..1); the front-camera preview is mirrored like a
 * mirror, so x is flipped, and the preview uses FIT_CENTER, so the same fit rectangle is computed here from [aspect].
 */
class FaceOverlayView(context: android.content.Context) : View(context) {

    private var landmarks: List<Landmark>? = null
    private var aspect = 3f / 4f
    private val color = ContextCompat.getColor(context, R.color.vm_green)
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2f).toFloat()
        color = this@FaceOverlayView.color
    }
    private val irisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = this@FaceOverlayView.color
    }

    fun update(landmarks: List<Landmark>?, aspect: Float) {
        this.landmarks = landmarks
        if (aspect > 0f) this.aspect = aspect
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val points = landmarks ?: return
        if (width == 0 || height == 0 || points.isEmpty()) return
        val fit = HandOverlayGeometry.fitRect(width.toFloat(), height.toFloat(), aspect)
        fun px(p: Landmark) = fit.left + HandOverlayGeometry.mirror(p.x) * fit.width
        fun py(p: Landmark) = fit.top + p.y * fit.height
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (p in points) {
            minX = minOf(minX, px(p)); maxX = maxOf(maxX, px(p))
            minY = minOf(minY, py(p)); maxY = maxOf(maxY, py(p))
        }
        canvas.drawRoundRect(minX, minY, maxX, maxY, context.dp(10f).toFloat(), context.dp(10f).toFloat(), boxPaint)
        if (points.size >= 478) {
            val a = points[468]
            val b = points[473]
            canvas.drawLine(px(a), py(a), px(b), py(b), boxPaint)
            canvas.drawCircle(px(a), py(a), context.dp(4f).toFloat(), irisPaint)
            canvas.drawCircle(px(b), py(b), context.dp(4f).toFloat(), irisPaint)
        }
    }
}
