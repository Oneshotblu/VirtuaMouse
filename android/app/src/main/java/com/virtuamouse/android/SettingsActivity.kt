package com.virtuamouse.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.virtuamouse.android.gesture.HandPref
import com.virtuamouse.android.gesture.TwoHandTarget
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pointer mode and per-mode options. Everything is saved straight into
 * [InputSettings] (plain SharedPreferences), so the mouse activities pick the new
 * values up when they resume.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var settings: InputSettings
    private lateinit var manager: ConnectionManager
    private lateinit var root: LinearLayout
    private lateinit var modeContainer: LinearLayout
    private lateinit var optionsContainer: LinearLayout
    private lateinit var statusStrip: StatusStrip
    private lateinit var diagText: TextView
    private lateinit var updates: UpdateStore
    private lateinit var updateStatusText: TextView

    private val stateListener = ConnectionManager.Listener { state ->
        runOnUiThread { statusStrip.render(state) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = InputSettings(this)
        manager = ConnectionManager.get(this)
        updates = UpdateStore(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        buildUi()
        // Dark background: white status/navigation icons, both drawn above the app content.
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    override fun onResume() {
        super.onResume()
        manager.addListener(stateListener)
        statusStrip.render(manager.currentState())
    }

    override fun onPause() {
        manager.removeListener(stateListener)
        super.onPause()
    }

    private fun buildUi() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.vm_bg))
            fitsSystemWindows = false
            setPadding(dp(20f), dp(16f), dp(20f), dp(12f))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            applyInsets(view, insets)
            insets
        }

        statusStrip = StatusStrip(this)
        root.addView(statusStrip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10f) })

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12f))
        }
        header.addView(TextView(this).apply {
            text = "Settings"
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 24f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(this).apply {
            text = "Done"
            setTextColor(ContextCompat.getColor(context, R.color.vm_accent))
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(12f), dp(6f), dp(4f), dp(6f))
            setOnClickListener { finish() }
        })
        root.addView(header)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(content)

        content.addView(sectionLabel("POINTER MODE"))
        modeContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(modeContainer)

        // Options of the selected mode only (rebuilt by refreshModes()).
        optionsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(optionsContainer)

        content.addView(sectionLabel("DIAGNOSTICS"))
        content.addView(explanation("Connection events kept on this phone only: connects, disconnect reasons, slow replies. The newest ${DiagLog.SHOWN_LINES} lines."))
        content.addView(diagnosticsView())

        content.addView(sectionLabel("UPDATES"))
        updateStatusText = TextView(this).apply {
            text = UpdateStatus.Unknown.text()
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 13f
            setPadding(dp(4f), 0, dp(4f), dp(8f))
        }
        content.addView(updateStatusText)
        content.addView(diagButton("Check now") { checkUpdates() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(4f) })
        content.addView(switchRow("Check automatically", updates.checkAutomatically) { updates.checkAutomatically = it })
        content.addView(explanation("Reads the public release list of VirtuaMouse on GitHub; nothing about this phone is sent. Checked on start at most every 12 hours."))

        content.addView(sectionLabel("LICENCES"))
        content.addView(explanation(getString(R.string.licenses)))

        content.addView(TextView(this).apply {
            text = "Options are saved on this phone. Sensor and camera data never leave it."
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            textSize = 11f
            setPadding(dp(4f), dp(18f), dp(4f), dp(16f))
        })

        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        refreshModes()
    }

    // ------------------------------------------------------------ diagnostics

    private fun diagnosticsView(): View {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(diagButton("Copy") { copyDiagnostics() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(8f) })
        buttons.addView(diagButton("Refresh") { refreshDiagnostics() })
        column.addView(buttons)
        diagText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            setTextIsSelectable(true)
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            background = roundedBackground(
                ContextCompat.getColor(context, R.color.vm_surface),
                dp(10f).toFloat(),
                ContextCompat.getColor(context, R.color.vm_surface_high)
            )
        }
        column.addView(diagText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8f) })
        refreshDiagnostics()
        return column
    }

    private fun diagButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(ContextCompat.getColor(context, R.color.vm_text))
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
        background = roundedBackground(ContextCompat.getColor(context, R.color.vm_surface_high), dp(18f).toFloat())
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun diagnosticsText(): String {
        val lines = DiagLog.lastLines(DiagLog.SHOWN_LINES)
        return if (lines.isEmpty()) "No events recorded yet." else lines.joinToString("\n")
    }

    private fun refreshDiagnostics() {
        diagText.text = diagnosticsText()
    }

    private fun copyDiagnostics() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("VirtuaMouse diagnostics", diagnosticsText()))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- updates

    /** "Check now" works even when the automatic check is off. */
    private fun checkUpdates() {
        checkForUpdate(this, updates) { status ->
            if (isFinishing) return@checkForUpdate
            updateStatusText.text = status.text()
            updateStatusText.setTextColor(
                ContextCompat.getColor(
                    this@SettingsActivity,
                    if (status is UpdateStatus.Failed) R.color.vm_red else R.color.vm_text
                )
            )
        }
    }

    // ------------------------------------------------------------------ mode

    private fun refreshModes() {
        modeContainer.removeAllViews()
        val current = settings.mode
        for (mode in InputMode.entries) {
            modeContainer.addView(modeCard(mode, mode == current))
        }
        optionsContainer.removeAllViews()
        when (current) {
            InputMode.TOUCHPAD -> buildTouchpadOptions()
            InputMode.MOTION -> buildMotionOptions()
            InputMode.MINORITY_REPORT -> buildMinorityReportOptions()
        }
    }

    /** The mode names, in the order they are listed everywhere. */
    private fun modeName(mode: InputMode): String = mode.label(this)

    private fun buildTouchpadOptions() {
        optionsContainer.addView(sectionLabel(modeName(InputMode.TOUCHPAD)))
        optionsContainer.addView(explanation("Drag on the screen like a laptop trackpad (landscape); the mouse buttons sit below the pad or in a column on its left."))
        optionsContainer.addView(sliderRow(
            label = "Touchpad speed",
            min = InputSettings.MIN_TOUCHPAD_SPEED,
            max = InputSettings.MAX_TOUCHPAD_SPEED,
            value = settings.touchpadSpeed,
            format = { String.format("%.1f\u00D7", it) },
        ) { settings.touchpadSpeed = it })
        optionsContainer.addView(segmentRow(
            label = "Buttons position",
            options = listOf("Bottom", "Left side"),
            selected = settings.buttonsPosition.ordinal,
        ) { settings.buttonsPosition = ButtonsPosition.entries[it] })
        optionsContainer.addView(segmentRow(
            label = "Keyboard layout",
            options = listOf("ITA", "ENG"),
            selected = settings.keyboardLayout.ordinal,
        ) { settings.keyboardLayout = KeyboardLayoutId.entries[it] })
    }

    private fun buildMotionOptions() {
        optionsContainer.addView(sectionLabel(modeName(InputMode.MOTION)))
        optionsContainer.addView(explanation("Air pointer: hold the phone like a remote. Tilt: lean it to set the speed."))
        optionsContainer.addView(styleRow())
        optionsContainer.addView(sliderRow(
            label = "Sensitivity",
            min = InputSettings.MIN_SENSITIVITY,
            max = InputSettings.MAX_SENSITIVITY,
            value = settings.motionSensitivity,
            format = { String.format("%.1f\u00D7", it) },
        ) { settings.motionSensitivity = it })
        optionsContainer.addView(sliderRow(
            label = "Dead zone",
            min = InputSettings.MIN_DEAD_ZONE,
            max = InputSettings.MAX_DEAD_ZONE,
            value = settings.motionDeadZone,
            format = { String.format("%.2f", it) },
        ) { settings.motionDeadZone = it })
        optionsContainer.addView(sliderRow(
            label = "Smoothing",
            min = InputSettings.MIN_SMOOTHING,
            max = InputSettings.MAX_SMOOTHING,
            value = settings.motionSmoothing,
            format = { String.format("%.2f", it) },
        ) { settings.motionSmoothing = it })
        optionsContainer.addView(switchRow("Move only while holding", settings.motionHoldToMove) { settings.motionHoldToMove = it })
        optionsContainer.addView(switchRow("Invert Y", settings.motionInvertY) { settings.motionInvertY = it })
    }

    private fun buildMinorityReportOptions() {
        optionsContainer.addView(sectionLabel(modeName(InputMode.MINORITY_REPORT)))
        optionsContainer.addView(explanation("Open hand moves, index finger = left click, index + middle = right click, index + little finger = drag. Fist pauses the cursor. Pinch thumb + index = the left button: let go quickly = click (twice = double click), move while pinching = drag, keep it closed and still for half a second = right click. Pinch with both hands: the distance between them zooms (or scrolls). With both hands in view, thumbs together = minimize the PC window."))
        optionsContainer.addView(switchRow("Move (open hand)", settings.gestureMoveEnabled) { settings.gestureMoveEnabled = it })
        optionsContainer.addView(switchRow("Drag (index + little finger)", settings.gestureDragEnabled) { settings.gestureDragEnabled = it })
        optionsContainer.addView(switchRow("Thumb + index = click", settings.gesturePinchClickEnabled) { settings.gesturePinchClickEnabled = it })
        optionsContainer.addView(switchRow("Thumb + index held = right click", settings.gesturePinchRightClickEnabled) { settings.gesturePinchRightClickEnabled = it })
        optionsContainer.addView(switchRow("Two-hand pinch", settings.gestureTwoHandPinchEnabled) { settings.gestureTwoHandPinchEnabled = it })
        optionsContainer.addView(switchRow("Thumbs together (two hands) = minimize window", settings.gestureThumbsMinimizeEnabled) { settings.gestureThumbsMinimizeEnabled = it })
        optionsContainer.addView(switchRow("Show camera image", settings.gestureShowCamera) { settings.gestureShowCamera = it })
        optionsContainer.addView(sliderRow(
            label = "Sensitivity",
            min = InputSettings.MIN_GESTURE_SENSITIVITY,
            max = InputSettings.MAX_GESTURE_SENSITIVITY,
            value = settings.gestureSensitivity,
            format = { String.format("%.1f\u00D7", it) },
        ) { settings.gestureSensitivity = it })
        optionsContainer.addView(sliderRow(
            label = "Smoothing",
            min = 0f,
            max = 1f,
            value = settings.gestureSmoothing,
            format = { String.format("%.2f", it) },
        ) { settings.gestureSmoothing = it })
        optionsContainer.addView(sliderRow(
            label = "Gesture hold time",
            min = InputSettings.MIN_GESTURE_HOLD_MS.toFloat(),
            max = InputSettings.MAX_GESTURE_HOLD_MS.toFloat(),
            value = settings.gestureHoldMs.toFloat(),
            format = { "${it.roundToInt()} ms" },
        ) { settings.gestureHoldMs = it.roundToInt() })
        optionsContainer.addView(sliderRow(
            label = "Double pinch interval",
            min = InputSettings.MIN_DOUBLE_PINCH_MS.toFloat(),
            max = InputSettings.MAX_DOUBLE_PINCH_MS.toFloat(),
            value = settings.gestureDoublePinchMs.toFloat(),
            format = { "${it.roundToInt()} ms" },
        ) { settings.gestureDoublePinchMs = it.roundToInt() })
        optionsContainer.addView(segmentRow(
            label = "Two-hand pinch controls",
            options = listOf("Zoom", "Scroll", "Horizontal scroll"),
            selected = settings.gestureTwoHandTarget.ordinal,
        ) { settings.gestureTwoHandTarget = TwoHandTarget.entries[it] })
        optionsContainer.addView(switchRow("Mirror left/right", settings.gestureMirrorX) { settings.gestureMirrorX = it })
        optionsContainer.addView(switchRow("Invert up/down", settings.gestureInvertY) { settings.gestureInvertY = it })
        optionsContainer.addView(segmentRow(
            label = "Hand",
            options = listOf("Any", "Left", "Right"),
            selected = settings.gestureHand.ordinal,
        ) { settings.gestureHand = HandPref.entries[it] })
    }

    private fun modeCard(mode: InputMode, selected: Boolean): View {
        val description = when (mode) {
            InputMode.TOUCHPAD -> "Drag on the screen like a laptop trackpad (landscape)."
            InputMode.MOTION -> "Wave the phone like a remote, or tilt it to set the speed."
            InputMode.MINORITY_REPORT -> "Hand gestures in front of the phone camera move the pointer."
        }
        val title = modeName(mode)
        val textColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        textColumn.addView(TextView(this).apply {
            text = title
            setTextColor(ContextCompat.getColor(
                context,
                if (selected) R.color.vm_accent else R.color.vm_text
            ))
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        textColumn.addView(TextView(this).apply {
            text = description
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            textSize = 12f
            setPadding(0, dp(3f), 0, 0)
        })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = roundedBackground(
                ContextCompat.getColor(context, R.color.vm_surface),
                dp(14f).toFloat(),
                ContextCompat.getColor(
                    context,
                    if (selected) R.color.vm_accent else R.color.vm_surface_high
                ),
                if (selected) 2f else 1f
            )
            isClickable = true
            setOnClickListener {
                if (settings.mode != mode) {
                    settings.mode = mode
                    refreshModes()
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8f) }
        }

        val radio = View(this).apply {
            background = roundedBackground(
                ContextCompat.getColor(
                    context,
                    if (selected) R.color.vm_accent else R.color.vm_surface_high
                ),
                dp(11f).toFloat(),
                ContextCompat.getColor(context, R.color.vm_text_dim),
                1.5f
            )
        }
        card.addView(radio, LinearLayout.LayoutParams(dp(22f), dp(22f)).apply { marginEnd = dp(12f) })
        card.addView(textColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return card
    }

    private fun styleRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6f), 0, dp(6f))
        }
        row.addView(TextView(this).apply {
            text = "Style"
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 15f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER_VERTICAL
        })
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (style in MotionStyle.values()) {
            val selected = settings.motionStyle == style
            val segment = TextView(this).apply {
                text = if (style == MotionStyle.AIR_POINTER) "Air pointer" else "Tilt"
                // Color.WHITE is an ARGB value, not a resource id: only the resource branch goes through getColor().
                setTextColor(
                    if (selected) android.graphics.Color.WHITE
                    else ContextCompat.getColor(context, R.color.vm_text)
                )
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
                background = roundedBackground(
                    ContextCompat.getColor(
                        context,
                        if (selected) R.color.vm_accent else R.color.vm_surface_high
                    ),
                    dp(18f).toFloat()
                )
                setOnClickListener {
                    if (settings.motionStyle != style) {
                        settings.motionStyle = style
                        replaceRow(row)
                    }
                }
            }
            buttons.addView(segment, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (style == MotionStyle.AIR_POINTER) marginEnd = dp(6f)
            })
        }
        row.addView(buttons)
        row.tag = "styleRow"
        return row
    }

    /** A row with a label and a few mutually exclusive buttons; restyles itself in place. */
    private fun segmentRow(label: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, dp(6f))
        }
        row.addView(TextView(this).apply {
            text = label
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 15f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val segments = ArrayList<TextView>()
        fun restyle(current: Int) {
            segments.forEachIndexed { index, segment ->
                val on = index == current
                segment.setTextColor(
                    if (on) android.graphics.Color.WHITE else ContextCompat.getColor(this, R.color.vm_text)
                )
                segment.background = roundedBackground(
                    ContextCompat.getColor(this, if (on) R.color.vm_accent else R.color.vm_surface_high),
                    dp(18f).toFloat()
                )
            }
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        options.forEachIndexed { index, option ->
            val segment = TextView(this).apply {
                text = option
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
                isClickable = true
                setOnClickListener {
                    restyle(index)
                    onSelect(index)
                }
            }
            segments.add(segment)
            buttons.addView(segment, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (index < options.size - 1) marginEnd = dp(6f) })
        }
        restyle(selected)
        row.addView(buttons)
        return row
    }

    private fun replaceRow(row: View) {
        val parent = row.parent as? LinearLayout ?: return
        val index = parent.indexOfChild(row)
        parent.removeViewAt(index)
        parent.addView(styleRow(), index)
    }

    // -------------------------------------------------------- option widgets

    private fun sliderRow(
        label: String,
        min: Float,
        max: Float,
        value: Float,
        format: (Float) -> String,
        onChange: (Float) -> Unit,
    ): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6f), 0, dp(6f))
        }
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        line.addView(TextView(this).apply {
            text = label
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 15f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val valueText = TextView(this).apply {
            text = format(value)
            setTextColor(ContextCompat.getColor(context, R.color.vm_accent))
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        line.addView(valueText)
        column.addView(line)

        val steps = 1000
        val bar = SeekBar(this).apply {
            this.max = steps
            progress = (((value - min) / (max - min)) * steps).roundToInt().coerceIn(0, steps)
            progressTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(context, R.color.vm_accent)
            )
            thumbTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(context, R.color.vm_accent)
            )
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    val newValue = (min + (max - min) * progress / steps.toFloat()).coerceIn(min, max)
                    valueText.text = format(newValue)
                    if (fromUser) onChange(newValue)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
            setPadding(dp(6f), 0, dp(6f), 0)
        }
        column.addView(bar)
        return column
    }

    private fun switchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4f), 0, dp(4f))
        }
        row.addView(TextView(this).apply {
            text = label
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 15f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val toggle = Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, enabled -> onChange(enabled) }
        }
        row.addView(toggle)
        return row
    }

    private fun explanation(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
        textSize = 12f
        setPadding(dp(4f), 0, dp(4f), dp(8f))
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
        textSize = 11f
        letterSpacing = 0.12f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(dp(2f), dp(18f), 0, dp(8f))
    }

    private fun applyInsets(view: View, insets: WindowInsetsCompat) {
        val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
        val gestures = insets.getInsets(WindowInsetsCompat.Type.systemGestures())
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        // Keep the design padding, then add whatever the bars/cutout take.
        val left = max(max(cutout.left, gestures.left), bars.left) + dp(20f)
        val top = max(max(cutout.top, gestures.top), bars.top) + dp(16f)
        val right = max(max(cutout.right, gestures.right), bars.right) + dp(20f)
        val bottom = max(max(cutout.bottom, gestures.bottom), bars.bottom) + dp(12f)
        if (view.paddingLeft != left || view.paddingTop != top ||
            view.paddingRight != right || view.paddingBottom != bottom
        ) {
            view.setPadding(left, top, right, bottom)
        }
    }
}

