package com.virtuamouse.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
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
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Full-screen barcode / QR reader for the touchpad: back camera preview, aim frame with animated scan line,
 * decoded text sent to the PC (or copied) and reader settings saved in "scanner_settings".
 */
class ScanActivity : AppCompatActivity() {

    private lateinit var manager: ConnectionManager
    private lateinit var settings: ScanSettings
    private lateinit var previewView: PreviewView
    private lateinit var overlay: ScanOverlayView
    private lateinit var root: FrameLayout
    private lateinit var topBar: FrameLayout
    private lateinit var torchButton: Button
    private lateinit var gearButton: Button
    private lateinit var panelHolder: FrameLayout
    private lateinit var resultPanel: LinearLayout
    private lateinit var panelStatus: TextView
    private lateinit var codeText: TextView
    private lateinit var sendButton: Button
    private lateinit var copyButton: Button
    private lateinit var scanAgainButton: Button
    private lateinit var closeButton: Button
    private lateinit var settingsScrim: FrameLayout
    private lateinit var torchNote: TextView
    private lateinit var torchModeButtons: List<Button>

    private val codec = ScanCodec()
    private val handler = Handler(Looper.getMainLooper())
    private var analysisExecutor: ExecutorService? = null

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var analysisUseCase: ImageAnalysis? = null
    private var cameraBound = false
    private var resumed = false
    private var permissionAsked = false

    @Volatile
    private var scanning = false
    private var resultShowing = false
    private var connected = false

    private var torchMaxLevel = 0 // 0 = not known yet, 1 = only on/off
    private var torchEnabled = false

    private var lastCode: String? = null
    private var lastCodeAt = 0L

    private val resumeRunnable = Runnable { if (resumed && !resultShowing) resumeScanning() }

    private val stateListener = ConnectionManager.Listener { state ->
        runOnUiThread { renderConnection(state) }
    }

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                if (resumed) startCamera()
            } else {
                Toast.makeText(this, "The camera is needed to scan codes.", Toast.LENGTH_LONG).show()
                finish()
            }
        }

    private val closeSettingsOnBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeSettings()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        manager = ConnectionManager.get(this)
        settings = ScanSettings(this)
        analysisExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "scan-analysis") }
        buildUi()
        applyImmersive()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        manager.addListener(stateListener)
        renderConnection(manager.currentState())
        applyImmersive()
        resumeScanning()
        ensureCameraPermissionThenStart()
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(resumeRunnable)
        scanning = false
        torchEnabled = false
        overlay.reset()
        applyTorch()
        analysisUseCase?.clearAnalyzer()
        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            // Camera already released.
        }
        camera = null
        analysisUseCase = null
        cameraBound = false
        manager.removeListener(stateListener)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        analysisExecutor?.shutdownNow()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    private fun applyImmersive() {
        val controller = WindowCompat.getInsetsController(window, root)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    // -------------------------------------------------------------------- UI

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(0xFF05070A.toInt()) }

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        root.addView(previewView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        overlay = ScanOverlayView(this)
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        topBar = FrameLayout(this)
        torchButton = overlayButton("Torch off") { toggleTorch() }
        topBar.addView(torchButton, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        gearButton = overlayButton("⚙") { openSettings() }.apply { contentDescription = "Scanner settings"; textSize = 22f }
        topBar.addView(gearButton, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
        root.addView(topBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        panelHolder = FrameLayout(this)
        resultPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            background = roundedBackground(
                ContextCompat.getColor(context, R.color.vm_surface),
                dp(18f).toFloat(),
                ContextCompat.getColor(context, R.color.vm_surface_high)
            )
        }
        panelStatus = TextView(this).apply {
            text = "Not connected"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            visibility = View.GONE
        }
        codeText = TextView(this).apply {
            textSize = 19f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            maxLines = 4
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextIsSelectable(true)
            setPadding(0, dp(4f), 0, dp(10f))
        }
        sendButton = styledButton("Send to PC", primary = true) { sendCurrentCode() }
        copyButton = styledButton("Copy") { copyCurrentCode() }
        scanAgainButton = styledButton("Scan again") { startScanningAgain() }
        closeButton = styledButton("Close") { finish() }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(sendButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f).apply { marginEnd = dp(8f) })
        row1.addView(copyButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8f), 0, 0) }
        row2.addView(scanAgainButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) })
        row2.addView(closeButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        resultPanel.addView(panelStatus)
        resultPanel.addView(codeText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        resultPanel.addView(row1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        resultPanel.addView(row2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        resultPanel.visibility = View.GONE
        panelHolder.addView(resultPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(panelHolder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        settingsScrim = buildSettings()
        root.addView(settingsScrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        onBackPressedDispatcher.addCallback(this, closeSettingsOnBack)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            applyInsets(topBar, insets, 8f)
            applyInsets(panelHolder, insets, 12f)
            applyInsets(settingsScrim, insets, 0f)
            insets
        }

        setContentView(root)
    }

    private fun overlayButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(ContextCompat.getColor(context, R.color.vm_text))
        background = roundedBackground(0xB3171C24.toInt(), dp(12f).toFloat(), ContextCompat.getColor(context, R.color.vm_surface_high))
        backgroundTintList = null
        minimumWidth = 0
        minWidth = 0
        setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
        setOnClickListener { onClick() }
    }

    private fun styledButton(label: String, primary: Boolean = false, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTypeface(typeface, Typeface.BOLD)
        val accent = ContextCompat.getColor(context, R.color.vm_accent)
        val surfaceHigh = ContextCompat.getColor(context, R.color.vm_surface_high)
        setTextColor(if (primary) ContextCompat.getColor(context, R.color.vm_bg) else ContextCompat.getColor(context, R.color.vm_text))
        background = roundedBackground(if (primary) accent else surfaceHigh, dp(12f).toFloat())
        backgroundTintList = null
        minHeight = dp(44f)
        minimumHeight = dp(44f)
        setPadding(dp(12f), 0, dp(12f), 0)
        setOnClickListener { onClick() }
    }

    private fun buildSettings(): FrameLayout {
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(0xB3000000.toInt())
            visibility = View.GONE
            isClickable = true
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(18f), dp(20f), dp(18f))
            background = roundedBackground(
                ContextCompat.getColor(context, R.color.vm_surface),
                dp(18f).toFloat(),
                ContextCompat.getColor(context, R.color.vm_surface_high)
            )
        }
        val title = TextView(this).apply {
            text = "Scanner settings"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            setPadding(0, 0, 0, dp(10f))
        }
        card.addView(title)

        val autoSwitch = settingSwitch("Send automatically after reading", settings.autoSend) { checked ->
            settings.autoSend = checked
        }
        card.addView(autoSwitch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, dp(6f), 0, dp(6f)) })

        val enterSwitch = settingSwitch("Press Enter after the code", settings.enterAfter) { checked ->
            settings.enterAfter = checked
        }
        card.addView(enterSwitch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, dp(6f), 0, dp(10f)) })

        val torchLabel = TextView(this).apply {
            text = "Torch while scanning"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            setPadding(0, dp(6f), 0, dp(8f))
        }
        card.addView(torchLabel)

        torchModeButtons = listOf("Off", "Low", "Medium", "High").mapIndexed { index, label ->
            styledButton(label) { setTorchMode(index) }
        }
        val torchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        torchModeButtons.forEachIndexed { index, button ->
            torchRow.addView(
                button,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index < 3) marginEnd = dp(6f)
                }
            )
        }
        card.addView(torchRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        torchNote = TextView(this).apply {
            text = "This phone supports only on/off"
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            setPadding(0, dp(8f), 0, 0)
            visibility = if (torchMaxLevel == 1) View.VISIBLE else View.GONE
        }
        card.addView(torchNote)

        val done = styledButton("Done", primary = true) { closeSettings() }
        card.addView(done, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(18f) })

        val scroll = ScrollView(this).apply {
            addView(card, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        scrim.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            leftMargin = dp(18f)
            rightMargin = dp(18f)
        })
        refreshTorchButtons()
        return scrim
    }

    private fun settingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit): Switch = Switch(this).apply {
        text = label
        textSize = 15f
        setTextColor(ContextCompat.getColor(context, R.color.vm_text))
        isChecked = checked
        buttonTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.vm_accent))
        setOnCheckedChangeListener { _, value -> onChange(value) }
    }

    private fun applyInsets(view: View, insets: WindowInsetsCompat, marginDp: Float) {
        val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        val margin = dp(marginDp)
        val left = maxOf(cutout.left, bars.left) + margin
        val top = maxOf(cutout.top, bars.top) + margin
        val right = maxOf(cutout.right, bars.right) + margin
        val bottom = maxOf(cutout.bottom, bars.bottom) + margin
        if (view.paddingLeft != left || view.paddingTop != top || view.paddingRight != right || view.paddingBottom != bottom) {
            view.setPadding(left, top, right, bottom)
        }
    }

    // ----------------------------------------------------------------- settings

    private fun openSettings() {
        refreshTorchButtons()
        torchNote.visibility = if (torchMaxLevel == 1) View.VISIBLE else View.GONE
        settingsScrim.visibility = View.VISIBLE
        closeSettingsOnBack.isEnabled = true
    }

    private fun closeSettings() {
        settingsScrim.visibility = View.GONE
        closeSettingsOnBack.isEnabled = false
    }

    private fun setTorchMode(mode: Int) {
        settings.torchMode = mode
        refreshTorchButtons()
        if (scanning) {
            torchEnabled = settings.torchMode > 0
            updateTorchButton()
            applyTorch()
        }
    }

    private fun refreshTorchButtons() {
        val accent = ContextCompat.getColor(this, R.color.vm_accent)
        val surfaceHigh = ContextCompat.getColor(this, R.color.vm_surface_high)
        val bg = ContextCompat.getColor(this, R.color.vm_bg)
        val text = ContextCompat.getColor(this, R.color.vm_text)
        val mode = settings.torchMode
        torchModeButtons.forEachIndexed { index, button ->
            val selected = index == mode
            button.background = roundedBackground(if (selected) accent else surfaceHigh, dp(12f).toFloat())
            button.setTextColor(if (selected) bg else text)
        }
    }

    // ----------------------------------------------------------------- camera

    private fun ensureCameraPermissionThenStart() {
        if (isFinishing) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
            return
        }
        if (permissionAsked) return
        permissionAsked = true
        cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        if (cameraBound || isFinishing) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (cameraBound || !resumed || isFinishing) return@addListener
            val provider = try {
                future.get()
            } catch (e: Exception) {
                Toast.makeText(this, "Could not open the camera.", Toast.LENGTH_LONG).show()
                finish()
                return@addListener
            }
            cameraProvider = provider
            if (!provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                Toast.makeText(this, "This phone has no back camera.", Toast.LENGTH_LONG).show()
                finish()
                return@addListener
            }
            try {
                bindCamera(provider)
            } catch (e: Exception) {
                Toast.makeText(this, "Could not start the camera.", Toast.LENGTH_LONG).show()
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindCamera(provider: ProcessCameraProvider) {
        val rotation = previewView.display?.rotation ?: Surface.ROTATION_0
        val preview = Preview.Builder().setTargetRotation(rotation).build().apply {
            surfaceProvider = previewView.surfaceProvider
        }
        val analysis = ImageAnalysis.Builder()
            .setTargetRotation(rotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(analysisExecutor!!) { image -> analyze(image) }
        provider.unbindAll()
        val cam = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        camera = cam
        analysisUseCase = analysis
        cameraBound = true
        torchMaxLevel = readTorchMaxLevel(cam)
        updateTorchButton()
        applyTorch()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun readTorchMaxLevel(cam: Camera): Int {
        if (Build.VERSION.SDK_INT < 35) return 1
        return try {
            val info = Camera2CameraInfo.from(cam.cameraInfo)
            val max: Int? = info.getCameraCharacteristic(CameraCharacteristics.FLASH_TORCH_STRENGTH_MAX_LEVEL)
            (max ?: 1).coerceAtLeast(1)
        } catch (e: Exception) {
            1
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyTorch() {
        val cam = camera ?: return
        val on = torchEnabled && scanning && resumed
        val mode = if (settings.torchMode > 0) settings.torchMode else 3
        try {
            if (torchMaxLevel > 1 && Build.VERSION.SDK_INT >= 35) {
                val builder = CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(
                        CaptureRequest.FLASH_MODE,
                        if (on) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
                    )
                if (on) {
                    builder.setCaptureRequestOption(
                        CaptureRequest.FLASH_STRENGTH_LEVEL,
                        ScanSettings.torchStrength(mode, torchMaxLevel)
                    )
                }
                Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(builder.build())
                if (!on) cam.cameraControl.enableTorch(false)
            } else {
                cam.cameraControl.enableTorch(on)
            }
        } catch (e: Exception) {
            // Torch unavailable on this camera.
        }
    }

    private fun toggleTorch() {
        if (!scanning) return
        torchEnabled = !torchEnabled
        updateTorchButton()
        applyTorch()
    }

    private fun updateTorchButton() {
        torchButton.text = if (torchEnabled && scanning) "Torch on" else "Torch off"
        val color = if (torchEnabled && scanning) ContextCompat.getColor(this, R.color.vm_accent) else ContextCompat.getColor(this, R.color.vm_text)
        torchButton.setTextColor(color)
    }

    // ---------------------------------------------------------------- scanning

    private fun analyze(image: ImageProxy) {
        if (!scanning) {
            image.close()
            return
        }
        val code = try {
            val plane = image.planes[0]
            val y = codec.readY(plane.buffer, plane.rowStride, plane.pixelStride, image.width, image.height)
            codec.decodeY(y, image.width, image.height)
        } catch (e: Exception) {
            null
        } finally {
            image.close()
        }
        if (!code.isNullOrEmpty()) handler.post { onCode(code) }
    }

    private fun onCode(code: String) {
        if (!resumed || resultShowing) return
        val now = SystemClock.elapsedRealtime()
        if (code == lastCode && now - lastCodeAt < 2000L) return
        lastCode = code
        lastCodeAt = now

        scanning = false
        val auto = settings.autoSend && connected
        if (auto) {
            sendCode(code)
            torchEnabled = false
            updateTorchButton()
            applyTorch()
        }
        root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        overlay.flashGreen {
            if (!resumed) return@flashGreen
            showResult(code, auto)
            if (auto) handler.postDelayed(resumeRunnable, 1100L)
        }
    }

    private fun sendCode(code: String) {
        manager.sendText(code)
        if (settings.enterAfter) manager.sendKey(0, 0x0D)
    }

    private fun showResult(code: String, autoSent: Boolean) {
        resultShowing = true
        codeText.text = code
        panelHolder.visibility = View.VISIBLE
        resultPanel.visibility = View.VISIBLE
        panelStatus.visibility = View.GONE
        if (autoSent) {
            panelStatus.text = "Sent"
            panelStatus.setTextColor(ContextCompat.getColor(this, R.color.vm_green))
            panelStatus.visibility = View.VISIBLE
            sendButton.visibility = View.GONE
            copyButton.visibility = View.GONE
            scanAgainButton.visibility = View.GONE
            closeButton.visibility = View.GONE
        } else {
            sendButton.visibility = View.VISIBLE
            copyButton.visibility = View.VISIBLE
            scanAgainButton.visibility = View.VISIBLE
            closeButton.visibility = View.VISIBLE
            renderConnection(manager.currentState())
        }
        codeText.setTextColor(ContextCompat.getColor(this, R.color.vm_text))
    }

    private fun sendCurrentCode() {
        val code = codeText.text?.toString().orEmpty()
        if (code.isEmpty()) return
        if (manager.currentState() !is ConnectionState.Connected) return
        sendCode(code)
        panelStatus.text = "Sent"
        panelStatus.setTextColor(ContextCompat.getColor(this, R.color.vm_green))
        panelStatus.visibility = View.VISIBLE
    }

    private fun copyCurrentCode() {
        val code = codeText.text?.toString().orEmpty()
        if (code.isEmpty()) return
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("code", code))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    private fun startScanningAgain() {
        handler.removeCallbacks(resumeRunnable)
        resumeScanning()
    }

    private fun resumeScanning() {
        if (!resumed) return
        resultShowing = false
        panelHolder.visibility = View.GONE
        resultPanel.visibility = View.GONE
        scanning = true
        overlay.startScanning()
        torchEnabled = settings.torchMode > 0
        updateTorchButton()
        applyTorch()
    }

    private fun renderConnection(state: ConnectionState) {
        connected = state is ConnectionState.Connected
        sendButton.isEnabled = connected
        sendButton.alpha = if (connected) 1f else 0.4f
        if (resultShowing && panelStatus.text != "Sent") {
            panelStatus.text = "Not connected"
            panelStatus.setTextColor(ContextCompat.getColor(this, R.color.vm_text_dim))
            panelStatus.visibility = if (connected) View.GONE else View.VISIBLE
        }
    }
}
