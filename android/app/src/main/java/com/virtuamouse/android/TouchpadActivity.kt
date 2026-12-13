package com.virtuamouse.android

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
 * Landscape touchpad: status strip, big trackpad surface and two large buttons.
 * Content is kept clear of the display cutout (front camera) and of the
 * system gesture / navigation areas. A "Quick launch" pill at the top centre pulls down a drawer
 * with the 20 buttons configured on the PC (see QuickLaunchLayer).
 */
class TouchpadActivity : AppCompatActivity() {

    private lateinit var manager: ConnectionManager
    private lateinit var frame: FrameLayout
    private lateinit var root: LinearLayout
    private lateinit var statusCard: LinearLayout
    private lateinit var quickLayer: QuickLaunchLayer
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var touchpad: TouchpadView
    private lateinit var buttonRow: LinearLayout
    private lateinit var wheel: WheelView

    private val heldButtons = LinkedHashSet<Int>()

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

        statusCard = LinearLayout(this).apply {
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
        statusCard.addView(statusDot)
        statusCard.addView(statusText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(statusCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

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
        }
        root.addView(touchpad, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(8f)
            bottomMargin = dp(10f)
        })

        wheel = WheelView(this).apply {
            onScroll = { units -> manager.sendScroll(units, 0) }
            onMiddleDown = { if (!quickLayer.isOpen) manager.sendButton(Protocol.BUTTON_MIDDLE, true) }
            onMiddleUp = { manager.sendButton(Protocol.BUTTON_MIDDLE, false) }
        }

        buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            minimumHeight = dp(72f)
        }
        // [Left ~42 %] [wheel ~16 %] [Right ~42 %] of the bottom row.
        buttonRow.addView(
            heldButton("Left", Protocol.BUTTON_LEFT),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 42f).apply { marginEnd = dp(10f) }
        )
        buttonRow.addView(
            wheel,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 16f).apply { marginEnd = dp(10f) }
        )
        buttonRow.addView(
            heldButton("Right", Protocol.BUTTON_RIGHT),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 42f)
        )
        // About 28 % of the free height (the trackpad keeps the rest) with a 72 dp floor.
        root.addView(buttonRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, BUTTON_WEIGHT))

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

        // Enforce the 72 dp floor in very short windows while keeping the ~28 % share.
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val floor = dp(72f)
            if (buttonRow.height in 1 until floor) {
                val params = buttonRow.layoutParams as LinearLayout.LayoutParams
                params.height = floor
                params.weight = 0f
                buttonRow.layoutParams = params
            }
            // The pill sits right under the status strip, inside the safe area.
            if (statusCard.height > 0) quickLayer.setHandleTop(statusCard.height + dp(2f))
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
        if (quickLayer.isOpen) return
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
        quickLayer.connected = state is ConnectionState.Connected
    }

    private fun refreshQuick() {
        quickLayer.config = manager.quickConfig()
        quickLayer.connected = manager.quickLaunchEnabled()
    }

    companion object {
        private const val BUTTON_WEIGHT = 0.39f
    }
}
