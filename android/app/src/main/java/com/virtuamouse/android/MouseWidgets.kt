package com.virtuamouse.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import androidx.core.content.ContextCompat

/** Big mouse button that sends BUTTON down on touch down and BUTTON up on up / cancel (haptic tick on down). */
@SuppressLint("ClickableViewAccessibility")
fun Context.mouseButton(
    label: String,
    button: Int,
    manager: ConnectionManager,
    held: MutableSet<Int>,
    textSizeSp: Float = 22f
): Button = Button(this).apply {
    text = label
    isAllCaps = false
    textSize = textSizeSp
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
                if (held.add(button)) manager.sendButton(button, true)
                view.isPressed = true
                true
            }
            MotionEvent.ACTION_UP -> {
                if (held.remove(button)) manager.sendButton(button, false)
                view.isPressed = false
                view.performClick()
                true
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                if (held.remove(button)) manager.sendButton(button, false)
                view.isPressed = false
                true
            }
            else -> false
        }
    }
}

/** Drag strip: 120 scroll units (one notch) per 36 dp of vertical drag; fingers down = scroll up like the touchpad. */
class ScrollStripView(context: Context, private val rotateLabel: Boolean = true) : View(context) {

    var onScroll: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private var pressedNow = false
    private var lastY = 0f
    private var accumulator = 0f

    override fun onDraw(canvas: Canvas) {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14f * density
            setColor(ContextCompat.getColor(context, if (pressedNow) R.color.vm_accent else R.color.vm_surface))
            if (!pressedNow) setStroke(
                (1f * density).toInt().coerceAtLeast(1),
                ContextCompat.getColor(context, R.color.vm_surface_high)
            )
        }
        bg.setBounds(0, 0, width, height)
        bg.draw(canvas)
        paint.color = ContextCompat.getColor(context, if (pressedNow) R.color.vm_bg else R.color.vm_text_dim)
        canvas.save()
        if (rotateLabel) canvas.rotate(90f, width / 2f, height / 2f)
        canvas.drawText(if (rotateLabel) "SCROLL" else "SCROLL  ↕", width / 2f, height / 2f, paint)
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressedNow = true
                lastY = event.y
                accumulator = 0f
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.y - lastY
                lastY = event.y
                accumulator += dy / (36f * density) * NOTCH
                val notches = (accumulator / NOTCH).toInt()
                if (notches != 0) {
                    accumulator -= notches * NOTCH
                    onScroll?.invoke((notches * NOTCH).toInt())
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pressedNow = false
                accumulator = 0f
                invalidate()
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private companion object {
        const val NOTCH = 120f
    }
}
