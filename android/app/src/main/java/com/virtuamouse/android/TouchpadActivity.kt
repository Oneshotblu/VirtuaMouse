package com.virtuamouse.android

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.max

/**
 * Landscape touchpad: a big trackpad surface (with the connection status inside it, bottom right, and the Scan and
 * Keyboard buttons in its top corners) and the Left / wheel / Right buttons, under the pad or in a column on its left.
 * The Keyboard button opens the on-screen keyboard at the bottom. Content is kept clear of the display cutout (front
 * camera) and of the system gesture / navigation areas. A "Quick launch" pill at the top centre pulls down a drawer
 * with the 20 buttons configured on the PC (see QuickLaunchLayer).
 */
class TouchpadActivity : AppCompatActivity() {

    private lateinit var manager: ConnectionManager
    private lateinit var frame: FrameLayout
    private lateinit var root: LinearLayout
    private lateinit var body: LinearLayout
    private lateinit var padFrame: FrameLayout
    private lateinit var quickLayer: QuickLaunchLayer
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var touchpad: TouchpadView
    private lateinit var buttonRow: LinearLayout
    private lateinit var wheel: WheelView
    private lateinit var leftButton: Button
    private lateinit var rightButton: Button
    private lateinit var keyboard: VirtualKeyboardView
    private lateinit var keyboardToggle: PadIconButton

    private val settings by lazy { InputSettings(this) }
    private var buttonsLeft = false

    private val heldButtons = LinkedHashSet<Int>()

    /** Buttons lit by a touchpad gesture (tap, tap-drag, two and three finger taps), indexed by [Protocol.BUTTON_LEFT] ... */
    private val gestureLit = BooleanArray(3)

    private val stateListener = ConnectionManager.Listener { state ->
        runOnUiThread { render(state) }
    }

    private val quickListener = object : ConnectionManager.QuickListener {
        override fun onQuickChanged() = refreshQuick()

        override fun onQuickResult(slot: Int, ok: Boolean, message: String) {
            val text = message.ifBlank { if (ok) "Done" else "Could not run it" }
            Toast.makeText(this@TouchpadActivity, if (ok) "✓ $text" else text, Toast.LENGTH_SHORT).show()
        }
    }

    /** Back closes the drawer first; enabled only while the drawer is open. */
    private val closeDrawerOnBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = quickLayer.close()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        manager = ConnectionManager.get(this)
        buildUi()
        applyImmersive()
    }

    override fun onResume() {
        super.onResume()
        manager.addListener(stateListener)
        manager.addQuickListener(quickListener)
        manager.setTouchpadVisible(true)
        touchpad.speed = settings.touchpadSpeed
        keyboard.layoutId = settings.keyboardLayout
        if (buttonsLeft != (settings.buttonsPosition == ButtonsPosition.LEFT)) applyArrangement()
        render(manager.currentState())
        refreshQuick()
        applyImmersive()
    }

    override fun onPause() {
        manager.setTouchpadVisible(false)
        quickLayer.close(animate = false)
        touchpad.cancelActiveGesture()
        wheel.cancelGesture()
        releaseHeldButtons()
        manager.releaseAll()
        manager.removeListener(stateListener)
        manager.removeQuickListener(quickListener)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    // -------------------------------------------------------------------- UI

    private fun buildUi() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.vm_bg))
            fitsSystemWindows = false
        }
        frame = FrameLayout(this)
        ViewCompat.setOnApplyWindowInsetsListener(frame) { _, insets ->
            applyInsets(root, insets)
            applyInsets(quickLayer, insets)
            insets
        }

        touchpad = TouchpadView(this).apply {
            sink = object : TouchpadView.Sink {
                override fun move(dx: Float, dy: Float) = manager.sendMove(dx, dy)
                override fun leftClick() {
                    manager.sendButton(Protocol.BUTTON_LEFT, true)
                    manager.sendButton(Protocol.BUTTON_LEFT, false)
                }
                override fun leftDown() = manager.sendButton(Protocol.BUTTON_LEFT, true)
                override fun leftUp() = manager.sendButton(Protocol.BUTTON_LEFT, false)
                override fun rightClick() {
                    manager.sendButton(Protocol.BUTTON_RIGHT, true)
                    manager.sendButton(Protocol.BUTTON_RIGHT, false)
                }
                override fun middleClick() {
                    manager.sendButton(Protocol.BUTTON_MIDDLE, true)
                    manager.sendButton(Protocol.BUTTON_MIDDLE, false)
                }
                override fun scroll(vertical: Int, horizontal: Int) = manager.sendScroll(vertical, horizontal)
                override fun zoom(delta: Int) = manager.sendZoom(delta)
            }
            onButtonLit = { button, on ->
                gestureLit[button] = on
                refreshLook(button)
            }
        }

        // The pad, with the status text inside it (bottom right) and the Scan / Keyboard buttons in its top corners.
        // The two buttons are clickable views and the status row swallows touches, so none of them reach the pad.
        padFrame = FrameLayout(this)
        padFrame.addView(touchpad, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val scan = PadIconButton(this, PadIconButton.Icon.SCAN, "Scan").apply { setOnClickListener { openScanner() } }
        padFrame.addView(scan, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START
        ).apply { setMargins(dp(10f), dp(10f), 0, 0) })
        keyboardToggle = PadIconButton(this, PadIconButton.Icon.KEYBOARD, "Keyboard").apply {
            setOnClickListener { setKeyboardOpen(keyboard.visibility != View.VISIBLE) }
        }
        padFrame.addView(keyboardToggle, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END
        ).apply { setMargins(0, dp(10f), dp(10f), 0) })

        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8f), dp(8f)).apply { marginEnd = dp(6f) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(context, R.color.vm_red))
            }
        }
        statusText = TextView(this).apply {
            text = "Not connected"
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            textSize = 12f
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(statusDot)
            addView(statusText)
            // Part of the pad's bottom-right corner: swallow touches so a tap there never clicks the pad.
            isClickable = true
            setOnTouchListener { _, _ -> true }
        }
        padFrame.addView(statusRow, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END
        ).apply { setMargins(dp(60f), 0, dp(14f), dp(10f)) })

        wheel = WheelView(this).apply {
            onScroll = { units -> manager.sendScroll(units, 0) }
            onMiddleDown = { if (!quickLayer.isOpen) manager.sendButton(Protocol.BUTTON_MIDDLE, true) }
            onMiddleUp = { manager.sendButton(Protocol.BUTTON_MIDDLE, false) }
        }
        leftButton = heldButton("Left", Protocol.BUTTON_LEFT)
        rightButton = heldButton("Right", Protocol.BUTTON_RIGHT)

        // [Left ~42 %] [wheel ~16 %] [Right ~42 %]: a row under the pad, or a column on its left (applyArrangement).
        buttonRow = LinearLayout(this)
        buttonRow.addView(leftButton)
        buttonRow.addView(wheel)
        buttonRow.addView(rightButton)

        body = LinearLayout(this)
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        keyboard = VirtualKeyboardView(this).apply {
            visibility = View.GONE
            layoutId = settings.keyboardLayout
            onText = { text -> manager.sendText(text) }
            onKey = { mods, vk -> manager.sendKey(mods, vk) }
            onLayoutChanged = { settings.keyboardLayout = it }
        }
        root.addView(keyboard, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6f) })
        applyArrangement()

        quickLayer = QuickLaunchLayer(this).apply {
            iconLoader = { crc -> manager.quickIconFile(crc)?.let { BitmapFactory.decodeFile(it.path) } }
            onLaunch = { slot -> manager.sendQuickLaunch(slot) }
            onOpenChanged = { open ->
                // Open drawer: the touchpad sends nothing and no button stays held.
                touchpad.inputBlocked = open
                closeDrawerOnBack.isEnabled = open
                if (open) {
                    touchpad.cancelActiveGesture()
                    wheel.cancelGesture()
                    releaseHeldButtons()
                    manager.releaseAll()
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, closeDrawerOnBack)

        val match = ViewGroup.LayoutParams.MATCH_PARENT
        frame.addView(root, FrameLayout.LayoutParams(match, match))
        frame.addView(quickLayer, FrameLayout.LayoutParams(match, match))
        setContentView(frame)

        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> adaptLayout() }
    }

    /**
     * Puts the pad and the three buttons where the setting says: buttons in a row under the pad (default), or in a
     * column on its left (Left button on top, wheel in the middle, Right button at the bottom).
     */
    private fun applyArrangement() {
        val left = settings.buttonsPosition == ButtonsPosition.LEFT
        buttonsLeft = left
        body.removeAllViews()
        body.orientation = if (left) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        buttonRow.orientation = if (left) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        buttonRow.gravity = if (left) Gravity.START else Gravity.BOTTOM
        buttonRow.minimumHeight = if (left) 0 else dp(72f)
        buttonRow.visibility = View.VISIBLE
        val gap = dp(10f)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        fun slot(weight: Float, last: Boolean) =
            if (left) LinearLayout.LayoutParams(match, 0, weight).apply { if (!last) bottomMargin = gap }
            else LinearLayout.LayoutParams(0, match, weight).apply { if (!last) marginEnd = gap }
        leftButton.layoutParams = slot(42f, last = false)
        wheel.layoutParams = slot(16f, last = false)
        rightButton.layoutParams = slot(42f, last = true)
        if (left) {
            // About 22 % of the width (28 % in a portrait window) for the buttons, the rest for the pad.
            body.addView(buttonRow, LinearLayout.LayoutParams(0, match, LEFT_COLUMN_LANDSCAPE).apply { marginEnd = gap })
            body.addView(padFrame, LinearLayout.LayoutParams(0, match, 100f - LEFT_COLUMN_LANDSCAPE))
        } else {
            body.addView(padFrame, LinearLayout.LayoutParams(match, 0, 1f).apply { bottomMargin = gap })
            // About 28 % of the free height (the trackpad keeps the rest) with a 72 dp floor.
            body.addView(buttonRow, LinearLayout.LayoutParams(match, 0, BUTTON_WEIGHT))
        }
    }

    /** Sizes that depend on the window: button column share, button row floor, buttons hidden under a tall keyboard. */
    private fun adaptLayout() {
        val inner = root.height - root.paddingTop - root.paddingBottom
        if (inner <= 0) return
        val keyboardOpen = keyboard.visibility == View.VISIBLE
        if (buttonsLeft) {
            val column = if (root.width > root.height) LEFT_COLUMN_LANDSCAPE else LEFT_COLUMN_PORTRAIT
            val params = buttonRow.layoutParams as LinearLayout.LayoutParams
            if (params.weight != column) {
                params.weight = column
                buttonRow.layoutParams = params
                val padParams = padFrame.layoutParams as LinearLayout.LayoutParams
                padParams.weight = 100f - column
                padFrame.layoutParams = padParams
            }
        } else {
            // A short window with the keyboard open: the pad gets the room, the buttons step aside.
            val free = inner - if (keyboardOpen) dp(VirtualKeyboardView.HEIGHT_DP) + dp(6f) else 0
            val visibility = if (keyboardOpen && free < dp(BUTTONS_NEED_DP)) View.GONE else View.VISIBLE
            if (buttonRow.visibility != visibility) buttonRow.visibility = visibility
            // Enforce the 72 dp floor in very short windows while keeping the ~28 % share.
            val floor = dp(72f)
            if (buttonRow.height in 1 until floor) {
                val params = buttonRow.layoutParams as LinearLayout.LayoutParams
                params.height = floor
                params.weight = 0f
                buttonRow.layoutParams = params
            }
        }
        // The pill sits at the top of the pad, inside the safe area.
        quickLayer.setHandleTop(dp(6f))
    }

    private fun setKeyboardOpen(open: Boolean) {
        keyboard.visibility = if (open) View.VISIBLE else View.GONE
        keyboardToggle.active = open
    }

    private fun openScanner() {
        try {
            startActivity(Intent().setClassName(packageName, "com.virtuamouse.android.ScanActivity"))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "The scanner is not available", Toast.LENGTH_SHORT).show()
        }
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
                    press(button)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    release(button)
                    view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                    release(button)
                    true
                }
                else -> false
            }
        }
    }

    private fun press(button: Int) {
        if (quickLayer.isOpen) return
        if (heldButtons.add(button)) manager.sendButton(button, true)
        refreshLook(button)
    }

    private fun release(button: Int) {
        if (heldButtons.remove(button)) manager.sendButton(button, false)
        refreshLook(button)
    }

    private fun releaseHeldButtons() {
        if (heldButtons.isEmpty()) return
        val released = heldButtons.toList()
        for (button in released) manager.sendButton(button, false)
        heldButtons.clear()
        for (button in released) refreshLook(button)
    }

    /** A button looks pressed while the finger holds it or a pad gesture lights it. */
    private fun refreshLook(button: Int) {
        val on = heldButtons.contains(button) || gestureLit[button]
        when (button) {
            Protocol.BUTTON_LEFT -> leftButton.isPressed = on
            Protocol.BUTTON_RIGHT -> rightButton.isPressed = on
            Protocol.BUTTON_MIDDLE -> wheel.lit = on
        }
    }

    private fun render(state: ConnectionState) {
        statusText.text = state.statusStripText()
        val dot = when (state) {
            is ConnectionState.Connected -> R.color.vm_green
            is ConnectionState.Connecting, is ConnectionState.PairingPending, is ConnectionState.Reconnecting -> R.color.vm_amber
            else -> R.color.vm_red
        }
        (statusDot.background as? GradientDrawable)?.setColor(ContextCompat.getColor(this, dot))
        buttonRow.alpha = if (state is ConnectionState.Connected) 1f else 0.55f
        quickLayer.connected = state is ConnectionState.Connected
    }

    private fun refreshQuick() {
        quickLayer.config = manager.quickConfig()
        quickLayer.connected = manager.quickLaunchEnabled()
    }

    companion object {
        private const val BUTTON_WEIGHT = 0.39f
        private const val LEFT_COLUMN_LANDSCAPE = 22f
        private const val LEFT_COLUMN_PORTRAIT = 28f

        /** With the keyboard open, the button row stays only if it leaves at least this much height for pad and buttons. */
        private const val BUTTONS_NEED_DP = 250f
    }
}
