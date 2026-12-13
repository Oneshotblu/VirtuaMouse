package com.virtuamouse.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot

/**
 * Overlay of the Touchpad: a "Quick launch" pill at the top centre (inside the safe area, set by the padding)
 * and the drawer of 20 tiles it pulls down. The layer only takes touches that start on the pill, or anywhere
 * while the drawer is (partly) open; every other touch falls through to the touchpad underneath.
 * It only reports a slot NUMBER: the PC decides what runs.
 */
class QuickLaunchLayer(context: Context) : FrameLayout(context) {

    /** A launchable (connected, filled) tile was tapped. */
    var onLaunch: ((slot: Int) -> Unit)? = null

    /** The drawer started opening (true) or is fully closed again (false). */
    var onOpenChanged: ((Boolean) -> Unit)? = null

    /** PNG of the icon with this CRC (cached on the phone), or null. */
    var iconLoader: (Long) -> Bitmap? = { null }

    var config: Protocol.QlConfig? = null
        set(value) {
            field = value
            refresh()
        }

    var connected = false
        set(value) {
            field = value
            refresh()
        }

    /** The drawer is at least partly open: the touchpad must not move or click. */
    val isOpen: Boolean get() = progress > 0f
    val isFullyOpen: Boolean get() = progress >= 1f

    /** 0 = closed ... 1 = fully open. */
    var progress = 0f
        private set

    private fun dp(value: Float): Int = context.dp(value)

    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val flingPx = dp(400f).toFloat()
    private val handleHeight = dp(28f)

    private val scrim = View(context).apply { setBackgroundColor(Color.argb(170, 0, 0, 0)) }
    private val gridHolder = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val hint = TextView(context).apply {
        setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        gravity = Gravity.CENTER
        setPadding(0, dp(6f), 0, 0)
    }
    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(10f), dp(10f), dp(10f), dp(8f))
        val r = dp(18f).toFloat()
        background = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.vm_surface))
            cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, r, r, r, r)
            setStroke(dp(1f), ContextCompat.getColor(context, R.color.vm_surface_high))
        }
        addView(gridHolder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    private val handle = TextView(context).apply {
        text = HANDLE_CLOSED
        setTextColor(ContextCompat.getColor(context, R.color.vm_text))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        gravity = Gravity.CENTER
        setPadding(dp(16f), 0, dp(16f), 0)
        minimumHeight = handleHeight
        background = roundedBackground(
            ContextCompat.getColor(context, R.color.vm_surface_high),
            handleHeight / 2f,
            ContextCompat.getColor(context, R.color.vm_accent)
        )
        contentDescription = "Quick launch drawer"
        isClickable = true
        setOnClickListener { toggle() }
    }
    private val tiles = List(Protocol.QL_SLOTS) { Tile(it) }
    private var columns = 0
    private val bitmaps = HashMap<Long, Bitmap?>()

    private var animator: ValueAnimator? = null
    private var tracker: VelocityTracker? = null
    private var owned = false
    private var target = Target.PANEL
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var startProgress = 0f
    private var wasOpen = false

    private enum class Target { HANDLE, SCRIM, PANEL }

    init {
        clipToPadding = false
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        addView(scrim, FrameLayout.LayoutParams(match, match))
        addView(panel, FrameLayout.LayoutParams(match, match).apply {
            bottomMargin = handleHeight + dp(6f)
        })
        addView(handle, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, handleHeight, Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = dp(34f) })
        scrim.alpha = 0f
        panel.visibility = INVISIBLE
        refresh()
    }

    // ------------------------------------------------------------------ public

    /** Vertical position of the closed pill, in pixels below the top padding (e.g. under the status strip). */
    fun setHandleTop(px: Int) {
        val params = handle.layoutParams as FrameLayout.LayoutParams
        if (params.topMargin != px) {
            params.topMargin = px
            handle.layoutParams = params
        }
    }

    fun toggle(animate: Boolean = true) = setOpen(progress < 0.5f, animate)

    fun open(animate: Boolean = true) = setOpen(true, animate)

    fun close(animate: Boolean = true) = setOpen(false, animate)

    fun setOpen(open: Boolean, animate: Boolean = true) {
        animator?.cancel()
        val to = if (open) 1f else 0f
        if (!animate || width == 0) {
            moveTo(to)
            return
        }
        animator = ValueAnimator.ofFloat(progress, to).apply {
            duration = (abs(to - progress) * 240f).toLong().coerceAtLeast(60L)
            interpolator = DecelerateInterpolator()
            addUpdateListener { moveTo(it.animatedValue as Float) }
            start()
        }
    }

    // ------------------------------------------------------------------ content

    /** Rebinds the 20 tiles and the hint line to [config] / [connected]. */
    fun refresh() {
        val known = config
        bitmaps.keys.retainAll((known?.slots ?: emptyList()).map { it.iconCrc }.toSet())
        for (tile in tiles) tile.bind(known?.slots?.getOrNull(tile.slot))
        val allEmpty = known == null || known.slots.all { it.kind == Protocol.QL_KIND_EMPTY }
        val lines = ArrayList<String>()
        if (!connected) lines.add("Not connected: the buttons work again once the PC is connected.")
        if (allEmpty) lines.add("Configure these buttons in VirtuaMouse on your PC → Quick launch")
        hint.text = lines.joinToString("\n")
        hint.visibility = if (lines.isEmpty()) GONE else VISIBLE
    }

    private fun bitmapFor(crc: Long): Bitmap? =
        if (crc == 0L) null else bitmaps.getOrPut(crc) { iconLoader(crc) }

    private fun buildGrid(cols: Int) {
        columns = cols
        gridHolder.removeAllViews()
        for (tile in tiles) (tile.parent as? ViewGroup)?.removeView(tile)
        val rows = ceil(Protocol.QL_SLOTS / cols.toFloat()).toInt()
        for (r in 0 until rows) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until cols) {
                val index = r * cols + c
                if (index < tiles.size) {
                    row.addView(tiles[index], LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        setMargins(dp(3f), dp(3f), dp(3f), dp(3f))
                    })
                }
            }
            gridHolder.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val wanted = if (w >= h) 5 else 4
        if (wanted != columns) buildGrid(wanted)
        // Room below the panel for the pill and a strip of dimmed touchpad to tap on (= close).
        val params = panel.layoutParams as FrameLayout.LayoutParams
        val gap = handleHeight + dp(6f) + (h * 0.14f).toInt()
        if (params.bottomMargin != gap) params.bottomMargin = gap
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        applyProgress()
    }

    // ----------------------------------------------------------------- progress

    private fun moveTo(value: Float) {
        progress = value.coerceIn(0f, 1f)
        applyProgress()
        val open = progress > 0f
        if (open != wasOpen) {
            wasOpen = open
            onOpenChanged?.invoke(open)
        }
    }

    /** Distance the pill travels from closed (under the status strip) to fully open (right below the panel). */
    private fun travel(): Float = (panel.top + panel.height - handle.top).toFloat().coerceAtLeast(1f)

    private fun applyProgress() {
        panel.translationY = -(1f - progress) * (panel.top + panel.height)
        handle.translationY = progress * travel()
        scrim.alpha = progress
        panel.visibility = if (progress > 0f) VISIBLE else INVISIBLE
        val text = if (progress >= 0.5f) HANDLE_OPEN else HANDLE_CLOSED
        if (handle.text.toString() != text) handle.text = text
    }

    // -------------------------------------------------------------------- touch

    private fun onHandle(x: Float, y: Float): Boolean {
        val padX = dp(28f)
        val padY = dp(12f)
        val top = handle.top + handle.translationY
        return x >= handle.left - padX && x <= handle.right + padX &&
            y >= top - padY && y <= top + handle.height + padY
    }

    private fun panelBottom(): Float = panel.bottom + panel.translationY

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            owned = progress > 0f || onHandle(ev.x, ev.y)
            if (!owned) return false // falls through to the touchpad underneath
            tracker?.recycle()
            tracker = VelocityTracker.obtain()
        } else if (!owned) {
            return false
        }
        tracker?.addMovement(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                animator?.cancel()
                downX = ev.x
                downY = ev.y
                startProgress = progress
                dragging = false
                target = when {
                    onHandle(ev.x, ev.y) -> Target.HANDLE
                    progress > 0f && ev.y > panelBottom() -> Target.SCRIM
                    else -> Target.PANEL
                }
                return target != Target.PANEL
            }
            MotionEvent.ACTION_MOVE -> if (target == Target.PANEL && !dragging && startsUpwardDrag(ev)) {
                beginPanelDrag(ev)
                return true
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    val upward = target != Target.PANEL || startsUpwardDrag(ev)
                    if (upward && hypot(ev.x - downX, ev.y - downY) > slop) {
                        if (target == Target.PANEL) beginPanelDrag(ev) else dragging = true
                    }
                }
                if (dragging) moveTo(startProgress + (ev.y - downY) / travel())
            }
            MotionEvent.ACTION_UP -> finish(cancelled = false)
            MotionEvent.ACTION_CANCEL -> finish(cancelled = true)
        }
        return true
    }

    private fun startsUpwardDrag(ev: MotionEvent): Boolean {
        val dy = ev.y - downY
        return dy < -slop && abs(dy) > abs(ev.x - downX)
    }

    private fun beginPanelDrag(ev: MotionEvent) {
        dragging = true
        downY = ev.y
        startProgress = progress
    }

    private fun finish(cancelled: Boolean) {
        val vt = tracker
        vt?.computeCurrentVelocity(1000)
        val vy = vt?.yVelocity ?: 0f
        vt?.recycle()
        tracker = null
        when {
            cancelled -> setOpen(progress >= 0.5f)
            !dragging -> when (target) {
                Target.HANDLE -> setOpen(startProgress < 0.5f)
                Target.SCRIM -> setOpen(false)
                Target.PANEL -> Unit
            }
            vy > flingPx -> setOpen(true)
            vy < -flingPx -> setOpen(false)
            else -> setOpen(progress >= 0.5f)
        }
        dragging = false
    }

    // -------------------------------------------------------------------- tiles

    private fun onTileTap(tile: Tile) {
        val info = config?.slots?.getOrNull(tile.slot)
        when {
            info == null || info.kind == Protocol.QL_KIND_EMPTY ->
                Toast.makeText(context, "Set up this button on your PC", Toast.LENGTH_SHORT).show()
            !connected -> Toast.makeText(context, "Not connected", Toast.LENGTH_SHORT).show()
            else -> {
                tile.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                tile.flash()
                onLaunch?.invoke(tile.slot)
            }
        }
    }

    private inner class Tile(val slot: Int) : LinearLayout(context) {
        private val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        private val cap = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            background = roundedBackground(
                ContextCompat.getColor(context, R.color.vm_bg),
                dp(8f).toFloat(),
                ContextCompat.getColor(context, R.color.vm_text_dim)
            )
        }
        private val label = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        private val visual = FrameLayout(context).apply {
            addView(icon, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(cap, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(2f), dp(4f), dp(2f), dp(4f))
            isClickable = true
            isFocusable = true
            val radius = dp(12f).toFloat()
            background = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    roundedBackground(ContextCompat.getColor(context, R.color.vm_accent), radius)
                )
                addState(
                    intArrayOf(android.R.attr.state_selected),
                    roundedBackground(ContextCompat.getColor(context, R.color.vm_accent), radius)
                )
                addState(
                    intArrayOf(),
                    roundedBackground(
                        ContextCompat.getColor(context, R.color.vm_surface_high),
                        radius,
                        ContextCompat.getColor(context, R.color.vm_grid)
                    )
                )
            }
            addView(visual, LinearLayout.LayoutParams(dp(40f), 0, 1f).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setOnClickListener { onTileTap(this) }
        }

        fun bind(info: Protocol.QlSlot?) {
            val empty = info == null || info.kind == Protocol.QL_KIND_EMPTY
            val bitmap = if (empty) null else bitmapFor(info!!.iconCrc)
            alpha = when {
                empty -> 0.4f
                !connected -> 0.55f
                else -> 1f
            }
            contentDescription = if (empty) "Empty button, set up on the PC" else info!!.label
            icon.visibility = if (bitmap != null) VISIBLE else GONE
            icon.setImageBitmap(bitmap)
            cap.visibility = if (bitmap != null) GONE else VISIBLE
            label.visibility = VISIBLE
            when {
                empty -> {
                    cap.text = "+"
                    cap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    label.text = "Set up on PC"
                }
                bitmap != null -> label.text = info!!.label
                info!!.kind == Protocol.QL_KIND_KEYS -> {
                    // Key-cap tile: the key name sits in the cap itself.
                    cap.text = info.label
                    cap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    label.visibility = GONE
                }
                else -> {
                    cap.text = info.label.trim().take(1).uppercase()
                    cap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    label.text = info.label
                }
            }
        }

        fun flash() {
            isSelected = true
            postDelayed({ isSelected = false }, 220L)
        }
    }

    companion object {
        private const val HANDLE_CLOSED = "Quick launch ▾"
        private const val HANDLE_OPEN = "Quick launch ▴"
    }
}
