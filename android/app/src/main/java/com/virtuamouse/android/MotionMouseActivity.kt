package com.virtuamouse.android

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.max

/**
 * Portrait mouse driven by the phone's motion sensors.
 *
 * AIR_POINTER: the phone is held like a remote with its top edge pointing at the PC
 * screen; the heading (yaw) and elevation (pitch) of the top axis are mapped to MOVE.
 * TILT: the tilt of the phone relative to a neutral pose (captured automatically, or
 * with Recenter) sets the pointer speed.
 *
 * All sensor data is processed on the phone and only MOVE/SCROLL/BUTTON messages reach
 * the existing [ConnectionManager]; nothing is stored or sent anywhere else.
 */
class MotionMouseActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var settings: InputSettings
    private lateinit var manager: ConnectionManager
    private lateinit var pointer: MotionPointer

    private lateinit var root: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var hintText: TextView
    private lateinit var holdArea: View
    private lateinit var holdLabel: TextView
    private lateinit var holdSubLabel: TextView
    private lateinit var buttonRow: LinearLayout
    private var recenterButton: Button? = null
    private var pauseButton: Button? = null

    private var style = MotionStyle.AIR_POINTER
    private var holdToMove = true
    private var paused = false
    private var holding = false
    private var pointerArmed = false

    private lateinit var sensorManager: SensorManager
    private var rotationSensor: Sensor? = null
    private var gyroSensor: Sensor? = null
    private var accelSensor: Sensor? = null

    private var lastEventNanos = 0L
    private var gyroYaw = 0.0
    private var gyroPitch = 0.0
    private var gyroSeeded = false
    private var accelLowPass: DoubleArray? = null
    private var neutralTilt: DoubleArray? = null
    // Reused on every rotation sensor event (SENSOR_DELAY_FASTEST): no per-event allocation.
    private val rotationMatrix = FloatArray(9)

    private val heldButtons = LinkedHashSet<Int>()

    private val stateListener = ConnectionManager.Listener { state ->
        runOnUiThread { render(state) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)

        settings = InputSettings(this)
        manager = ConnectionManager.get(this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        style = settings.motionStyle
        holdToMove = settings.motionHoldToMove
        applySettings()
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        settings = InputSettings(this)
        if (style != settings.motionStyle || holdToMove != settings.motionHoldToMove) {
            style = settings.motionStyle
            holdToMove = settings.motionHoldToMove
            paused = false
            buildUi()
        }
        applySettings()
        registerSensors()
        manager.addListener(stateListener)
        manager.setTouchpadVisible(true)
        render(manager.currentState())
        applyImmersive()
    }

    override fun onPause() {
        sensorManager.unregisterListener(this)
        manager.setTouchpadVisible(false)
        releaseHeldButtons()
        manager.releaseAll()
        manager.removeListener(stateListener)
        holding = false
        pointerArmed = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    // ---------------------------------------------------------------- settings

    private fun applySettings() {
        pointer = MotionPointer(
            deadZone = settings.motionDeadZone,
            smoothing = settings.motionSmoothing,
            sensitivity = settings.motionSensitivity,
            invertY = settings.motionInvertY,
        )
        pointerArmed = false
        neutralTilt = null
        accelLowPass = null
        gyroSeeded = false
        lastEventNanos = 0L
    }

    // ------------------------------------------------------------------ sensor

    private fun registerSensors() {
        sensorManager.unregisterListener(this)
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        for (sensor in listOfNotNull(rotationSensor, gyroSensor, accelSensor)) {
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST)
        }
        val missing = when (style) {
            MotionStyle.AIR_POINTER -> rotationSensor == null && gyroSensor == null
            MotionStyle.TILT -> accelSensor == null
        }
        if (missing) {
            hintText.text = "This phone has no usable motion sensor for this mode."
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                if (style == MotionStyle.AIR_POINTER) handleRotation(event)
            }
            Sensor.TYPE_GYROSCOPE -> {
                if (style == MotionStyle.AIR_POINTER && rotationSensor == null) handleGyroscope(event)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                if (style == MotionStyle.TILT) handleAccelerometer(event)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun handleRotation(event: SensorEvent) {
        val dt = stepSeconds(event)
        if (!movementAllowed()) return
        val rotation = rotationMatrix
        try {
            SensorManager.getRotationMatrixFromVector(rotation, event.values)
        } catch (e: IllegalArgumentException) {
            return
        }
        // Column 1 of the device->world matrix is the phone's top (Y) axis in world
        // coordinates: heading grows when the top swings right, elevation grows when
        // it points up. dy is the negated elevation so raising the top moves the
        // pointer up on the PC.
        val yaw = MotionPointer.heading(rotation[1].toDouble(), rotation[4].toDouble())
        val pitch = MotionPointer.elevation(rotation[7].toDouble())
        emitAir(yaw, pitch, dt)
    }

    /**
     * Fallback when the phone has no rotation vector: integrate the gyroscope. Held
     * like a remote, aiming right is a rotation about -Y and raising the top about -X.
     */
    private fun handleGyroscope(event: SensorEvent) {
        val dt = stepSeconds(event)
        if (!movementAllowed()) return
        if (!gyroSeeded) {
            gyroSeeded = true
            gyroYaw = 0.0
            gyroPitch = 0.0
        }
        gyroYaw += -event.values[1] * dt
        gyroPitch += -event.values[0] * dt
        emitAir(gyroYaw, gyroPitch, dt)
    }

    private fun handleAccelerometer(event: SensorEvent) {
        val dt = stepSeconds(event)
        val values = event.values
        val previous = accelLowPass
        val filtered = if (previous == null) {
            doubleArrayOf(values[0].toDouble(), values[1].toDouble(), values[2].toDouble())
        } else {
            // Low pass (about 0.2 s at 100 Hz): removes hand tremor, keeps real tilts.
            for (i in 0..2) previous[i] += (values[i] - previous[i]) * ACCEL_ALPHA
            previous
        }
        accelLowPass = filtered
        val angles = MotionPointer.tiltFromGravity(filtered[0], filtered[1], filtered[2]) ?: return
        val neutral = neutralTilt
        if (neutral == null) {
            neutralTilt = angles
            return
        }
        if (!movementAllowed()) return
        // Positive = the phone leans right / back, so the pointer goes right / down.
        val tiltX = MotionPointer.angleDelta(angles[0], neutral[0])
        val tiltY = MotionPointer.angleDelta(angles[1], neutral[1])
        val delta = pointer.tiltPointer(tiltX, tiltY, dt)
        send(delta)
    }

    private fun stepSeconds(event: SensorEvent): Double {
        val nanos = event.timestamp
        val dt = if (lastEventNanos == 0L) 1.0 / 60.0 else (nanos - lastEventNanos) / 1_000_000_000.0
        lastEventNanos = nanos
        return dt
    }

    private fun movementAllowed(): Boolean =
        if (holdToMove) holding else !paused

    private fun emitAir(yaw: Double?, pitch: Double, dt: Double) {
        if (!movementAllowed()) {
            pointerArmed = false
            return
        }
        if (!pointerArmed) {
            pointer.resetAirPointer()
            pointerArmed = true
        }
        send(pointer.airPointer(yaw, pitch, dt))
    }

    private fun send(delta: PointerDelta) {
        if (delta.isZero) return
        manager.sendMove(delta.dx.toFloat(), delta.dy.toFloat())
    }

    // ---------------------------------------------------------------------- UI

    private fun buildUi() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.vm_bg))
            fitsSystemWindows = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            applyInsets(view, insets)
            insets
        }

        root.addView(buildStatusCard())

        hintText = TextView(this).apply {
            text = if (style == MotionStyle.AIR_POINTER) {
                "Hold the phone like a remote, top edge pointing at the PC screen."
            } else {
                "Tilt the phone: small tilts for precision, big tilts for speed."
            }
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            textSize = 12f
            setPadding(dp(4f), dp(8f), dp(4f), dp(6f))
        }
        root.addView(hintText)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(6f)
            bottomMargin = dp(10f)
        })

        holdArea = buildHoldArea()
        body.addView(holdArea, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
            marginEnd = dp(10f)
        })
        body.addView(ScrollStripView(this).apply {
            onScroll = { units -> manager.sendScroll(units, 0) }
        }, LinearLayout.LayoutParams(dp(56f), ViewGroup.LayoutParams.MATCH_PARENT))

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        if (style == MotionStyle.TILT) {
            recenterButton = flatButton("Recenter").apply {
                setOnClickListener { recenter() }
            }
            controls.addView(recenterButton, LinearLayout.LayoutParams(0, dp(46f), 1f).apply {
                marginEnd = dp(8f)
            })
        }
        if (!holdToMove) {
            pauseButton = flatButton("Pause").apply {
                setOnClickListener { togglePause() }
            }
            controls.addView(pauseButton, LinearLayout.LayoutParams(0, dp(46f), 1f))
        }
        if (controls.childCount > 0) {
            root.addView(controls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8f)
            })
        }

        buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            minimumHeight = dp(96f)
        }
        buttonRow.addView(
            heldButton("Left", Protocol.BUTTON_LEFT),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(10f) }
        )
        buttonRow.addView(
            heldButton("Right", Protocol.BUTTON_RIGHT),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        )
        root.addView(buttonRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, BUTTON_WEIGHT))

        setContentView(root)
    }

    private fun buildStatusCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
            background = roundedBackground(
                ContextCompat.getColor(context, R.color.vm_surface),
                dp(12f).toFloat(),
                ContextCompat.getColor(context, R.color.vm_surface_high)
            )
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10f), dp(10f)).apply { marginEnd = dp(8f) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            }
        }
        statusText = TextView(this).apply {
            text = "Not connected"
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 13f
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        card.addView(statusDot)
        card.addView(statusText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return card
    }

    private fun buildHoldArea(): View {
        val area = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = holdBackground(false)
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        holding = true
                        pointerArmed = false
                        view.background = holdBackground(true)
                        holdLabel.setTextColor(ContextCompat.getColor(context, R.color.vm_bg))
                        holdSubLabel.setTextColor(ContextCompat.getColor(context, R.color.vm_bg))
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                        stopHolding(view)
                        true
                    }
                    else -> false
                }
            }
        }
        holdLabel = TextView(this).apply {
            text = if (holdToMove) "HOLD TO MOVE" else "MOVE"
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            gravity = Gravity.CENTER
        }
        holdSubLabel = TextView(this).apply {
            text = when {
                holdToMove -> "Press and hold here, then move the phone."
                style == MotionStyle.TILT -> "Tilt to steer. Pause stops the pointer."
                else -> "Move the phone to steer the pointer."
            }
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(dp(16f), dp(8f), dp(16f), 0)
        }
        area.addView(holdLabel)
        area.addView(holdSubLabel)
        return area
    }

    private val ctx: Context get() = this

    private fun holdBackground(pressed: Boolean): GradientDrawable =
        if (pressed) {
            roundedBackground(ContextCompat.getColor(ctx, R.color.vm_accent), dp(18f).toFloat())
        } else {
            roundedBackground(
                ContextCompat.getColor(ctx, R.color.vm_surface),
                dp(18f).toFloat(),
                ContextCompat.getColor(ctx, R.color.vm_surface_high)
            )
        }

    private fun stopHolding(view: View) {
        holding = false
        pointerArmed = false
        view.background = holdBackground(false)
        holdLabel.setTextColor(ContextCompat.getColor(ctx, R.color.vm_text))
        holdSubLabel.setTextColor(ContextCompat.getColor(ctx, R.color.vm_text_dim))
    }

    private fun togglePause() {
        paused = !paused
        pointerArmed = false
        pauseButton?.text = if (paused) "Resume" else "Pause"
        if (pauseButton != null) {
            pauseButton?.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(ctx, if (paused) R.color.vm_accent else R.color.vm_surface_high)
            )
        }
        holdSubLabel.text = when {
            paused -> "Pointer paused."
            style == MotionStyle.TILT -> "Tilt to steer. Pause stops the pointer."
            else -> "Move the phone to steer the pointer."
        }
    }

    private fun recenter() {
        neutralTilt = null
        accelLowPass = null
        pointer.resetTilt()
        pointerArmed = false
        holdSubLabel.text = "Hold the phone in the pose you like…"
        holdArea.postDelayed({
            if (!isFinishing) {
                holdSubLabel.text = if (paused) "Pointer paused." else "Recenter done."
            }
        }, 900)
    }

    private fun flatButton(label: String): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        setTextColor(ContextCompat.getColor(context, R.color.vm_text))
        backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.vm_surface_high))
    }

    private fun heldButton(label: String, button: Int): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 22f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
            intArrayOf(
                ContextCompat.getColor(context, R.color.vm_bg),
                ContextCompat.getColor(context, R.color.vm_text)
            )
        ))
        background = StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                roundedBackground(ContextCompat.getColor(context, R.color.vm_accent), dp(16f).toFloat())
            )
            addState(
                intArrayOf(),
                roundedBackground(
                    ContextCompat.getColor(context, R.color.vm_surface_high),
                    dp(16f).toFloat(),
                    ContextCompat.getColor(context, R.color.vm_surface_high)
                )
            )
        }
        isHapticFeedbackEnabled = true
        backgroundTintList = null
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    press(button, view)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    release(button, view)
                    view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                    release(button, view)
                    true
                }
                else -> false
            }
        }
    }

    private fun press(button: Int, view: View) {
        if (heldButtons.add(button)) manager.sendButton(button, true)
        view.isPressed = true
    }

    private fun release(button: Int, view: View) {
        if (heldButtons.remove(button)) manager.sendButton(button, false)
        view.isPressed = false
    }

    private fun releaseHeldButtons() {
        if (heldButtons.isEmpty()) return
        for (button in heldButtons.toList()) manager.sendButton(button, false)
        heldButtons.clear()
    }

    private fun render(state: ConnectionState) {
        val color = state.statusColor(this)
        statusText.text = state.statusStripText()
        statusText.setTextColor(color)
        (statusDot.background as? GradientDrawable)?.setColor(color)
        buttonRow.alpha = if (state is ConnectionState.Connected) 1f else 0.55f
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
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    companion object {
        private const val BUTTON_WEIGHT = 0.30f
        private const val ACCEL_ALPHA = 0.2
    }
}
