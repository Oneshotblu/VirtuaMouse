package com.virtuamouse.android

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.hardware.camera2.CameraCharacteristics
import android.hardware.display.DisplayManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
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
import com.virtuamouse.android.gesture.HandFrame
import com.virtuamouse.android.gesture.TwoHandTarget
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Camera mode, hand-gesture flavour. The FRONT camera watches the hand; MediaPipe HandLandmarker finds 21 joints,
 * the gesture engine (package `gesture`) turns them into MOVE / BUTTON, and only those go to the PC through the
 * existing [ConnectionManager]. Frames and landmarks stay on the phone: nothing is stored or sent.
 *
 * Flat open hand = move, index finger = left click, index + middle = right click, index + little finger = drag,
 * fist = pause the cursor so the hand can be repositioned. Pinch thumb + index = the left button (let go = click,
 * twice quickly = double click, move while pinching = drag), keep it closed and still for half a second = right
 * click; pinch with both hands = the distance between them zooms (or scrolls); both hands in view, thumbs together =
 * minimize the PC window. Each gesture can be switched off on the screen or in Settings; changes apply live. "Show camera image" OFF
 * leaves the camera preview unbound (analysis only) and draws just the skeleton. Portrait and landscape are supported.
 */
class HandGestureActivity : AppCompatActivity() {

    private lateinit var settings: InputSettings
    private lateinit var manager: ConnectionManager
    private lateinit var pipeline: GesturePipeline

    private lateinit var root: LinearLayout
    private lateinit var status: StatusStrip
    private lateinit var previewView: PreviewView
    private lateinit var overlay: HandOverlayView
    private lateinit var flashView: View
    private lateinit var actionLabel: TextView
    private lateinit var messageText: TextView
    private lateinit var statsText: TextView
    private lateinit var tipsCard: View
    private lateinit var pauseButton: Button
    private val legendRows = ArrayList<LegendRow>()
    private lateinit var cameraRow: LegendRow

    private class LegendRow(val kinds: Set<ActionKind>, val container: LinearLayout, val toggle: Switch, val subtitle: TextView)

    private val uiHandler = Handler(Looper.getMainLooper())
    private val renderPending = AtomicBoolean(false)

    @Volatile private var resumed = false
    @Volatile private var connected = false

    // Tracker. Created off the main thread; the lock keeps close() from overlapping a detect() call.
    private val detectorLock = Any()
    @Volatile private var detector: HandDetector? = null
    private val detectorGeneration = AtomicInteger()
    private var allowGpu = true
    private var detectorError: String? = null
    private var cameraError: String? = null
    private var detectorBackend = ""
    private var detectorHands = 0 // numHands the running (or starting) tracker was made for

    private var initExecutor: ExecutorService? = null
    private var analysisExecutor: ExecutorService? = null
    private val frameBuffer = RgbaFrameBuffer()
    private var lastTimestampMs = 0L

    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraBound = false
    private var boundWithPreview = true
    private var previewUseCase: Preview? = null
    private var analysisUseCase: ImageAnalysis? = null

    /** Last rotation of the analysed frames (degrees), analysis thread only; -1 = none yet. */
    private var lastFrameRotation = -1

    /**
     * A 180-degree flip (portrait <-> reverse portrait, landscape <-> reverse landscape) does not recreate the
     * activity, so CameraX would keep the old target rotation: the display listener updates it.
     */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            applyRotation()
        }
    }
    private var permissionAsked = false
    private var permissionDialog: AlertDialog? = null

    private var shownAction: ActionKind? = null
    private var lastStatsMs = 0L

    private val stateListener = ConnectionManager.Listener { state ->
        runOnUiThread { render(state) }
    }

    private val detectorListener = object : HandDetectorListener {
        override fun onResult(frames: List<HandFrame>, imageAspect: Float, timestampMs: Long) {
            if (!resumed) return
            pipeline.onDetection(frames, imageAspect, timestampMs, SystemClock.elapsedRealtime())
            requestRender()
        }

        override fun onError(message: String) {
            uiHandler.post { onDetectorFailure(message) }
        }
    }

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                if (resumed) startCamera()
            } else {
                Toast.makeText(
                    this,
                    "The camera is needed to see your hand. Choose another pointer mode in Settings.",
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }

    /** Watchdog: feeds "no hand" when results stop arriving, and refreshes the small stats text. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!resumed) return
            pipeline.tick(SystemClock.elapsedRealtime())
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

        settings = InputSettings(this)
        manager = ConnectionManager.get(this)
        pipeline = GesturePipeline(
            settings.gestureConfig(),
            ManagerGestureSink(manager) { button, down -> if (down) uiHandler.post { flash(button) } },
        )
        buildUi()

        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)) {
            Toast.makeText(this, "This phone has no front camera. Choose another pointer mode in Settings.", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        loadSettings()
        pipeline.start()
        manager.addListener(stateListener)
        manager.setTouchpadVisible(true)
        render(manager.currentState())
        applyImmersive()
        (getSystemService(DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, uiHandler)
        detectorError = null
        cameraError = null
        renderStatic()
        uiHandler.postDelayed(watchdog, WATCHDOG_MS)
        startDetector()
        ensureCameraPermissionThenStart()
    }

    override fun onPause() {
        resumed = false
        uiHandler.removeCallbacks(watchdog)
        (getSystemService(DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener)
        stopCamera()
        stopDetector()
        permissionDialog?.dismiss()
        permissionDialog = null
        // Releases a held drag button, then tells the PC to release everything (like the other mouse screens).
        pipeline.stop()
        manager.setTouchpadVisible(false)
        manager.releaseAll()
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

    private fun loadSettings() {
        settings = InputSettings(this)
        pipeline.updateConfig(settings.gestureConfig())
        for (row in legendRows) {
            val enabled = when (row.kinds.first()) {
                ActionKind.MOVE -> settings.gestureMoveEnabled
                ActionKind.PINCH_CLICK -> settings.gesturePinchClickEnabled
                ActionKind.PINCH_RIGHT -> settings.gesturePinchRightClickEnabled
                ActionKind.ZOOM -> settings.gestureTwoHandPinchEnabled
                ActionKind.MINIMIZE -> settings.gestureThumbsMinimizeEnabled
                else -> settings.gestureDragEnabled
            }
            if (row.toggle.isChecked != enabled) row.toggle.isChecked = enabled
            when (row.kinds.first()) {
                ActionKind.PINCH_CLICK -> row.subtitle.text = pinchSubtitle()
                ActionKind.ZOOM -> row.subtitle.text = twoHandSubtitle()
                else -> Unit
            }
        }
        if (cameraRow.toggle.isChecked != settings.gestureShowCamera) cameraRow.toggle.isChecked = settings.gestureShowCamera
        applyCameraImage()
    }

    /** Camera image OFF: the preview surface stays alive (so the camera session doesn't stall), alpha = 0 hides the picture. */
    private fun applyCameraImage() {
        previewView.alpha = if (settings.gestureShowCamera) 1f else 0f
        previewView.visibility = View.VISIBLE
    }

    // ----------------------------------------------------------------- tracker

    private fun initThread(): ExecutorService =
        initExecutor ?: Executors.newSingleThreadExecutor { r -> Thread(r, "hand-detector-init") }.also { initExecutor = it }

    /** The tracker looks for two hands only while a two-hand gesture is on (one hand is cheaper). */
    private fun handsWanted() = if (settings.gestureThumbsMinimizeEnabled || settings.gestureTwoHandPinchEnabled) 2 else 1

    private fun pinchSubtitle() =
        "Pinch and let go = click, twice within ${settings.gestureDoublePinchMs} ms = double click; pinch and move = drag"

    private fun twoHandSubtitle() = when (settings.gestureTwoHandTarget) {
        TwoHandTarget.ZOOM -> "Pinch with both hands: apart = zoom in, closer = zoom out"
        TwoHandTarget.SCROLL -> "Pinch with both hands: apart = scroll up, closer = scroll down"
        TwoHandTarget.HSCROLL -> "Pinch with both hands: apart = scroll right, closer = scroll left"
    }

    private fun startDetector() {
        val generation = detectorGeneration.incrementAndGet()
        val gpu = allowGpu
        val hands = handsWanted()
        detectorHands = hands
        initThread().execute {
            try {
                val created = HandDetectors.factory.create(applicationContext, detectorListener, gpu, hands)
                var keep = false
                synchronized(detectorLock) {
                    if (generation == detectorGeneration.get() && resumed) {
                        detector = created
                        keep = true
                    }
                }
                if (keep) {
                    detectorBackend = created.backend
                    uiHandler.post { if (generation == detectorGeneration.get()) renderStatic() }
                } else {
                    created.close()
                }
            } catch (e: HandDetectorException) {
                uiHandler.post { if (generation == detectorGeneration.get()) showDetectorError(e.message ?: "Could not start the hand tracker.") }
            } catch (t: Throwable) {
                uiHandler.post { if (generation == detectorGeneration.get()) showDetectorError("Could not start the hand tracker.") }
            }
        }
    }

    private fun stopDetector() {
        detectorGeneration.incrementAndGet()
        val old = synchronized(detectorLock) { detector.also { detector = null } } ?: return
        // Closing the native tracker can take a moment: never on the main thread.
        try {
            initThread().execute { try { old.close() } catch (ignored: Throwable) { } }
        } catch (e: Exception) {
            try { old.close() } catch (ignored: Throwable) { }
        }
    }

    private fun onDetectorFailure(message: String) {
        if (!resumed) return
        if (detector?.backend == "GPU" && allowGpu) {
            // The GPU path failed while running: restart once on the CPU.
            allowGpu = false
            stopDetector()
            startDetector()
            return
        }
        showDetectorError(message)
    }

    private fun showDetectorError(message: String) {
        detectorError = message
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
                "Hand gestures use the front camera to see your hand. " +
                    "Pictures are analysed on the phone only and are never saved or sent."
            )
            .setCancelable(false)
            .setNegativeButton("Not now") { _, _ ->
                Toast.makeText(this, "Hand gestures need the camera.", Toast.LENGTH_SHORT).show()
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
                Toast.makeText(this, "This phone has no front camera. Choose another pointer mode in Settings.", Toast.LENGTH_LONG).show()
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

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun bindCamera(provider: ProcessCameraProvider) {
        val show = settings.gestureShowCamera
        val useCases = buildUseCases(show, frontFpsRange(provider))
        provider.unbindAll()
        val camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, *useCases.toTypedArray())
        cameraBound = true
        boundWithPreview = show
        cameraError = null
        camera.cameraInfo.cameraState.observe(this) { cameraState ->
            if (cameraState.error != null) {
                showCameraError("Camera problem: it may be in use by another app.")
            } else if (cameraError != null) {
                cameraError = null
                renderStatic()
            }
        }
    }

    /**
     * What the camera runs: the analysis always (small RGBA frames, newest only, [fps] requested from the camera),
     * and the preview always (the surface must stay alive even when "Show camera image" is off; alpha=0 hides the picture).
     */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    internal fun buildUseCases(showCamera: Boolean, fps: Pair<Int, Int>?): List<UseCase> {
        val rotation = currentRotation()
        val previewResolution = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            .build()
        val preview = Preview.Builder().setResolutionSelector(previewResolution).setTargetRotation(rotation).build()
            .also { it.surfaceProvider = previewView.surfaceProvider }

        // ~480 x 360 (or the closest the camera has): the tracker scales the picture down anyway.
        val analysisResolution = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(Size(480, 360), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            .build()
        val builder = ImageAnalysis.Builder()
            .setResolutionSelector(analysisResolution)
            .setTargetRotation(rotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
        fps?.let { Camera2Interop.Extender(builder).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it.first, it.second)) }
        val analysis = builder.build()
        previewUseCase = preview
        analysisUseCase = analysis
        // The tracker works on its own thread (never the main one), a little above normal priority.
        val executor = analysisExecutor ?: Executors.newSingleThreadExecutor { r ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
                r.run()
            }, "hand-analysis")
        }.also { analysisExecutor = it }
        analysis.setAnalyzer(executor) { image -> analyse(image) }
        return listOf(preview, analysis)
    }

    /** AE target range of the front camera: the highest it offers up to 60 fps ([60,60], else [30,60] ...), or null (silent fallback). */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun frontFpsRange(provider: ProcessCameraProvider): Pair<Int, Int>? {
        return try {
            val info = CameraSelector.DEFAULT_FRONT_CAMERA.filter(provider.availableCameraInfos).firstOrNull()
                ?: return null
            val ranges = Camera2CameraInfo.from(info)
                .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?: return null
            FpsPicker.pick(ranges.map { it.lower to it.upper })
        } catch (e: Exception) {
            null
        }
    }

    private fun stopCamera() {
        try {
            cameraProvider?.unbindAll()
        } catch (ignored: Exception) {
        }
        cameraBound = false
        previewUseCase = null
        analysisUseCase = null
    }

    private fun currentRotation(): Int = previewView.display?.rotation ?: Surface.ROTATION_0

    /** Points the preview and the analysis at the current screen rotation (also after a 180-degree flip). */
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
            if (!resumed || detector == null) return
            val plane = image.planes[0]
            val pixels = frameBuffer.pixels(plane.buffer, plane.rowStride, image.width, image.height)
            // Strictly increasing timestamps (ms) are required by the live-stream tracker.
            val ts = max(SystemClock.elapsedRealtime(), lastTimestampMs + 1)
            lastTimestampMs = ts
            // The tracker gets the rotation of THIS frame, so the landmarks are always in the upright picture.
            val rotation = image.imageInfo.rotationDegrees
            if (rotation != lastFrameRotation) {
                // The picture turned (phone rotated): the old hand position means nothing now. Release a held
                // drag and start the movement again, so the cursor does not jump.
                if (lastFrameRotation != -1) {
                    pipeline.stop()
                    pipeline.start()
                }
                lastFrameRotation = rotation
            }
            synchronized(detectorLock) { detector?.detect(pixels, image.width, image.height, rotation, ts) }
        } catch (e: Exception) {
            // A bad frame must never crash the mouse: skip it.
        } finally {
            image.close()
        }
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
        val controls = buildControls()

        if (landscape) {
            root.addView(previewArea, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            side.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val scroll = ScrollView(this).apply { addView(controls) }
            side.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            root.addView(side, LinearLayout.LayoutParams(dp(300f), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginStart = dp(10f) })
        } else {
            root.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            root.addView(previewArea, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(8f)
                bottomMargin = dp(8f)
            })
            root.addView(controls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(root)
    }

    private fun buildPreviewArea(): View {
        val area = FrameLayout(this).apply {
            setBackgroundColor(0xFF05070A.toInt())
            clipToOutline = true
            background = roundedBackground(0xFF05070A.toInt(), dp(14f).toFloat())
        }
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
        area.addView(previewView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = HandOverlayView(this)
        area.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        flashView = View(this).apply { alpha = 0f }
        area.addView(flashView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        actionLabel = TextView(this).apply {
            text = ActionKind.NO_HAND.title
            textSize = 26f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(18f), dp(8f), dp(18f), dp(8f))
        }
        area.addView(actionLabel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(12f)
        })
        styleActionLabel(ActionKind.NO_HAND)

        messageText = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            background = roundedBackground(0xCC000000.toInt(), dp(12f).toFloat())
            visibility = View.GONE
        }
        area.addView(messageText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(36f)
            marginStart = dp(12f)
            marginEnd = dp(12f)
        })

        statsText = TextView(this).apply {
            textSize = 11f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            setPadding(dp(10f), dp(4f), dp(10f), dp(6f))
        }
        area.addView(statsText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))

        tipsCard = buildTipsCard()
        tipsCard.visibility = if (settings.gestureTipsSeen) View.GONE else View.VISIBLE
        area.addView(tipsCard, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            marginStart = dp(14f)
            marginEnd = dp(14f)
        })
        return area
    }

    private fun buildTipsCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(14f), dp(16f), dp(12f))
            background = roundedBackground(
                0xF2171C24.toInt(), dp(16f).toFloat(),
                ContextCompat.getColor(context, R.color.vm_accent), 2f
            )
        }
        card.addView(TextView(this).apply {
            text = "Before you start"
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
        })
        card.addView(TextView(this).apply {
            text = TIPS_TEXT
            textSize = 13f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            setLineSpacing(0f, 1.15f)
            setPadding(0, dp(8f), 0, dp(10f))
        })
        card.addView(Button(this).apply {
            text = "Got it"
            isAllCaps = false
            setTextColor(android.graphics.Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.vm_accent))
            setOnClickListener {
                settings.gestureTipsSeen = true
                card.visibility = View.GONE
            }
        })
        return card
    }

    private fun buildControls(): View {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        legendRows.clear()
        fun add(kinds: Set<ActionKind>, title: String, subtitle: String, enabled: Boolean, onChange: (Boolean) -> Unit) {
            val row = legendRow(kinds, title, subtitle, enabled, onChange)
            legendRows.add(row)
            column.addView(row.container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(5f)
            })
        }
        add(setOf(ActionKind.MOVE), "Open hand · Move", "Flat hand moves the cursor", settings.gestureMoveEnabled) {
            settings.gestureMoveEnabled = it
            applyLiveSettings()
        }
        add(setOf(ActionKind.DRAG), "Index + little finger · Drag", "Holds the left button while you move", settings.gestureDragEnabled) {
            settings.gestureDragEnabled = it
            applyLiveSettings()
        }
        add(setOf(ActionKind.PINCH_CLICK, ActionKind.PINCH_DOUBLE), "Thumb + index = click", pinchSubtitle(), settings.gesturePinchClickEnabled) {
            settings.gesturePinchClickEnabled = it
            applyLiveSettings()
        }
        add(setOf(ActionKind.PINCH_RIGHT), "Thumb + index held = right click", "Keep the pinch closed and still for half a second", settings.gesturePinchRightClickEnabled) {
            settings.gesturePinchRightClickEnabled = it
            applyLiveSettings()
        }
        add(setOf(ActionKind.ZOOM, ActionKind.SCROLL, ActionKind.HSCROLL), "Two-hand pinch", twoHandSubtitle(), settings.gestureTwoHandPinchEnabled) {
            settings.gestureTwoHandPinchEnabled = it
            applyLiveSettings()
        }
        add(setOf(ActionKind.MINIMIZE), "Thumbs together (two hands) = minimize window", "Show both hands and touch the thumbs", settings.gestureThumbsMinimizeEnabled) {
            settings.gestureThumbsMinimizeEnabled = it
            applyLiveSettings()
        }
        cameraRow = legendRow(emptySet(), "Show camera image", "Off: only the hand skeleton on a dark background", settings.gestureShowCamera) {
            settings.gestureShowCamera = it
            applyLiveSettings()
        }
        column.addView(cameraRow.container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(5f)
        })

        column.addView(TextView(this).apply {
            text = "Fist = pause the cursor and reposition your hand."
            textSize = 11f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            setPadding(dp(4f), dp(2f), dp(4f), dp(6f))
        })

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pauseButton = Button(this).apply {
            text = "Pause"
            isAllCaps = false
            textSize = 15f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.vm_surface_high))
            setOnClickListener { togglePause() }
        }
        buttons.addView(pauseButton, LinearLayout.LayoutParams(0, dp(50f), 1f).apply { marginEnd = dp(8f) })
        buttons.addView(Button(this).apply {
            text = "Tips"
            isAllCaps = false
            textSize = 15f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.vm_surface_high))
            setOnClickListener {
                tipsCard.visibility = if (tipsCard.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }, LinearLayout.LayoutParams(dp(96f), dp(50f)))
        column.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return column
    }

    private fun legendRow(kinds: Set<ActionKind>, title: String, subtitle: String, enabled: Boolean, onChange: (Boolean) -> Unit): LegendRow {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(6f), dp(8f), dp(6f))
            background = legendBackground(null)
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = title
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
        })
        val subtitleView = TextView(this).apply {
            text = subtitle
            textSize = 11f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
        }
        texts.addView(subtitleView)
        container.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val toggle = Switch(this).apply {
            isChecked = enabled
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }
        container.addView(toggle)
        return LegendRow(kinds, container, toggle, subtitleView)
    }

    private fun legendBackground(active: ActionKind?) = roundedBackground(
        ContextCompat.getColor(this, R.color.vm_surface),
        dp(12f).toFloat(),
        ContextCompat.getColor(this, active?.colorRes() ?: R.color.vm_surface_high),
        if (active != null) 3f else 1f,
    )

    private fun applyLiveSettings() {
        pipeline.updateConfig(settings.gestureConfig())
        // Switching the two-hand gesture on or off changes what the tracker looks for: start it again.
        if (resumed && handsWanted() != detectorHands) {
            stopDetector()
            startDetector()
        }
        // "Show camera image" only changes the preview alpha; the camera stays bound with the same use cases.
        applyCameraImage()
    }

    private fun togglePause() {
        val paused = !pipeline.isPaused()
        pipeline.setPaused(paused)
        manager.releaseAll()
        pauseButton.text = if (paused) "Resume" else "Pause"
        pauseButton.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (paused) R.color.vm_accent else R.color.vm_surface_high)
        )
        requestRender()
    }

    private fun styleActionLabel(kind: ActionKind) {
        val color = ContextCompat.getColor(this, kind.colorRes())
        actionLabel.text = kind.title
        actionLabel.setTextColor(color)
        actionLabel.background = roundedBackground(0xCC000000.toInt(), dp(14f).toFloat(), color, 2f)
    }

    private fun flash(button: Int) {
        if (!::flashView.isInitialized) return
        val kind = if (button == Protocol.BUTTON_RIGHT) ActionKind.RIGHT_CLICK else ActionKind.LEFT_CLICK
        flashView.setBackgroundColor(ContextCompat.getColor(this, kind.colorRes()))
        flashView.animate().cancel()
        flashView.alpha = 0.4f
        flashView.animate().alpha(0f).setDuration(FLASH_MS).start()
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
        val snap = pipeline.snapshot()
        val color = ContextCompat.getColor(this, snap.action.colorRes())
        overlay.update(snap.frames, snap.state.primaryIndex, snap.imageAspect, color, snap.state.twoHand != null)
        if (snap.action != shownAction) {
            shownAction = snap.action
            styleActionLabel(snap.action)
            val active = if (snap.action == ActionKind.DRAG) ActionKind.DRAG else snap.action
            for (row in legendRows) {
                row.container.background = legendBackground(if (active in row.kinds) active else null)
            }
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatsMs >= 500L) {
            lastStatsMs = now
            val backend = if (detectorBackend.isEmpty()) "" else " · $detectorBackend"
            statsText.text = "${snap.fps} fps · ${snap.latencyMs} ms$backend"
        }
        renderStatic(snap.action)
    }

    /** The message in the middle of the preview: the most important thing the person has to know. */
    private fun renderStatic(action: ActionKind = shownAction ?: ActionKind.NO_HAND) {
        if (!::messageText.isInitialized) return
        val text = GestureMessages.pick(
            detectorError, cameraError, detector != null, connected, pipeline.isPaused(), action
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
        status.render(state)
        renderStatic()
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
        if (view.paddingLeft != left || view.paddingTop != top ||
            view.paddingRight != right || view.paddingBottom != bottom
        ) {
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
        const val FLASH_MS = 220L
        const val TIPS_TEXT =
            "• Stand the phone facing you, or lay it screen-up with your hand above it.\n" +
                "• Keep your hand 30–60 cm from the camera, in good light.\n" +
                "• Open hand moves the cursor. Index finger = left click, index + middle = right click, " +
                "index + little finger = drag.\n" +
                "• Make a fist to pause the cursor and reposition your hand.\n" +
                "• Pinch thumb + index and let go = click (twice quickly = double click); pinch and move your hand = drag; keep it closed and still for half a second = right click.\n" +
                "• Pinch with both hands: hands apart = zoom in, closer = zoom out (Settings: zoom, scroll or horizontal scroll).\n" +
                "• Show both hands and touch the thumbs together = minimize the PC window.\n" +
                "• \"Show camera image\" off = only the hand skeleton on a dark background (a bit lighter on the phone)."
    }
}
