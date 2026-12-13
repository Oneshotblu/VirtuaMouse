package com.virtuamouse.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import androidx.core.content.ContextCompat
import com.virtuamouse.android.gesture.GestureSink
import com.virtuamouse.android.gesture.HandFrame
import java.nio.ByteBuffer

/** Colour (resource id) of a gesture on the skeleton, the big label and the legend. */
fun ActionKind.colorRes(): Int = when (this) {
    ActionKind.MOVE -> R.color.vm_green
    ActionKind.LEFT_CLICK -> R.color.vm_accent
    ActionKind.RIGHT_CLICK -> R.color.vm_amber
    ActionKind.DRAG -> R.color.vm_purple
    ActionKind.PINCH_CLICK, ActionKind.PINCH_DOUBLE -> R.color.vm_accent
    ActionKind.PINCH_RIGHT -> R.color.vm_amber
    ActionKind.MINIMIZE -> R.color.vm_amber
    ActionKind.ZOOM, ActionKind.SCROLL, ActionKind.HSCROLL -> R.color.vm_purple
    ActionKind.FIST, ActionKind.PAUSED -> R.color.vm_text_dim
    ActionKind.READY -> R.color.vm_text
    ActionKind.NO_HAND -> R.color.vm_red
}

/**
 * The sink of the engine: MOVE, BUTTON, SCROLL, ZOOM and WINDOW_ACTION go to the PC through [ConnectionManager]
 * (its pacing / coalescing already exists). [onButton] tells the screen about a press so it can flash.
 */
class ManagerGestureSink(
    private val manager: ConnectionManager,
    private val onButton: (button: Int, down: Boolean) -> Unit,
) : GestureSink {
    override fun move(dx: Int, dy: Int) {
        if (dx != 0 || dy != 0) manager.sendMove(dx.toFloat(), dy.toFloat())
    }

    override fun button(button: Int, down: Boolean) {
        manager.sendButton(button, down)
        onButton(button, down)
    }

    override fun windowAction(action: Int) {
        manager.sendWindowAction(action)
    }

    override fun scroll(vertical: Int, horizontal: Int) {
        manager.sendScroll(vertical, horizontal)
    }

    override fun zoom(delta: Int) {
        manager.sendZoom(delta)
    }
}

/**
 * Hand skeleton (21 joints + bones) drawn over the camera preview. Landmarks are in the upright analysed image
 * (x right, y down, 0..1). The front-camera preview is mirrored like a mirror, so x is flipped; the preview uses
 * FIT_CENTER, so the same fit rectangle is computed here from [aspect].
 */
class HandOverlayView(context: Context) : View(context) {

    private var frames: List<HandFrame> = emptyList()
    private var primary = 0
    private var aspect = 3f / 4f
    private var color = ContextCompat.getColor(context, R.color.vm_text)

    private val bonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = context.dp(3f).toFloat()
    }
    private val jointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1.5f).toFloat()
        color = 0xCC000000.toInt()
    }
    private val points = FloatArray(HandOverlayGeometry.JOINTS * 2)
    private var linked = false

    /**
     * [primary] = index in [frames] of the hand that moves the cursor (bright); the others are dimmed.
     * [linked] = two-hand pinch: a line joins the two pinch points.
     */
    fun update(frames: List<HandFrame>, primary: Int, aspect: Float, color: Int, linked: Boolean = false) {
        this.frames = frames
        this.primary = primary
        this.linked = linked
        if (aspect > 0f) this.aspect = aspect
        this.color = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (width == 0 || height == 0) return
        val fit = HandOverlayGeometry.fitRect(width.toFloat(), height.toFloat(), aspect)
        for (index in HandOverlayGeometry.drawOrder(frames.size, primary)) {
            drawHand(canvas, frames[index], fit, index == primary)
        }
        if (linked && frames.size >= 2) drawLink(canvas, fit, frames[0], frames[1])
    }

    private fun drawLink(canvas: Canvas, fit: HandOverlayGeometry.Rect, a: HandFrame, b: HandFrame) {
        val (ax, ay) = HandOverlayGeometry.pinchPoint(a)
        val (bx, by) = HandOverlayGeometry.pinchPoint(b)
        val x1 = fit.left + HandOverlayGeometry.mirror(ax) * fit.width
        val y1 = fit.top + ay * fit.height
        val x2 = fit.left + HandOverlayGeometry.mirror(bx) * fit.width
        val y2 = fit.top + by * fit.height
        bonePaint.color = color
        bonePaint.alpha = 255
        canvas.drawLine(x1, y1, x2, y2, bonePaint)
        jointPaint.color = color
        jointPaint.alpha = 255
        ringPaint.alpha = 0xCC
        val r = context.dp(8f).toFloat()
        canvas.drawCircle(x1, y1, r, jointPaint)
        canvas.drawCircle(x2, y2, r, jointPaint)
        canvas.drawCircle(x1, y1, r, ringPaint)
        canvas.drawCircle(x2, y2, r, ringPaint)
    }

    private fun drawHand(canvas: Canvas, hand: HandFrame, fit: HandOverlayGeometry.Rect, bright: Boolean) {
        if (hand.image.size < HandOverlayGeometry.JOINTS) return
        for (i in 0 until HandOverlayGeometry.JOINTS) {
            val p = hand.image[i]
            points[i * 2] = fit.left + HandOverlayGeometry.mirror(p.x) * fit.width
            points[i * 2 + 1] = fit.top + p.y * fit.height
        }
        val alpha = if (bright) 255 else DIM_ALPHA
        bonePaint.color = color
        bonePaint.alpha = alpha
        for (bone in HandOverlayGeometry.BONES) {
            canvas.drawLine(points[bone.first * 2], points[bone.first * 2 + 1], points[bone.second * 2], points[bone.second * 2 + 1], bonePaint)
        }
        jointPaint.color = color
        jointPaint.alpha = alpha
        ringPaint.alpha = if (bright) 0xCC else DIM_ALPHA / 2
        val small = context.dp(3.5f).toFloat()
        val big = context.dp(6f).toFloat()
        for (i in 0 until HandOverlayGeometry.JOINTS) {
            val r = if (i in HandOverlayGeometry.FINGERTIPS) big else small
            canvas.drawCircle(points[i * 2], points[i * 2 + 1], r, jointPaint)
            canvas.drawCircle(points[i * 2], points[i * 2 + 1], r, ringPaint)
        }
    }

    private companion object {
        const val DIM_ALPHA = 110
    }
}

/** Geometry of the overlay, kept free of android.* so it can be unit-tested. */
object HandOverlayGeometry {
    const val JOINTS = 21

    class Rect(val left: Float, val top: Float, val width: Float, val height: Float)

    /** MediaPipe hand bones (joint index pairs). */
    val BONES: List<Pair<Int, Int>> = listOf(
        0 to 1, 1 to 2, 2 to 3, 3 to 4, // thumb
        0 to 5, 5 to 6, 6 to 7, 7 to 8, // index
        5 to 9, 9 to 10, 10 to 11, 11 to 12, // middle
        9 to 13, 13 to 14, 14 to 15, 15 to 16, // ring
        13 to 17, 17 to 18, 18 to 19, 19 to 20, // pinky
        0 to 17, // palm edge
    )

    val FINGERTIPS = setOf(4, 8, 12, 16, 20)

    /** Indices of [count] hands in drawing order: the [primary] one last, so it ends up on top. */
    fun drawOrder(count: Int, primary: Int): List<Int> = (0 until count).sortedBy { it == primary }

    /** Where the thumb tip (4) and the index tip (8) meet: the middle between them, in image coordinates. */
    fun pinchPoint(hand: HandFrame): Pair<Float, Float> =
        (hand.image[4].x + hand.image[8].x) / 2f to (hand.image[4].y + hand.image[8].y) / 2f

    /** Selfie preview: the picture is mirrored, so a landmark at x is drawn at 1 - x. */
    fun mirror(x: Float): Float = 1f - x

    /** Largest centred rectangle of ratio [aspect] (width / height) inside a [w] x [h] view (FIT_CENTER). */
    fun fitRect(w: Float, h: Float, aspect: Float): Rect {
        val a = if (aspect > 0f) aspect else w / h
        return if (w / h > a) {
            val fw = h * a
            Rect((w - fw) / 2f, 0f, fw, h)
        } else {
            val fh = w / a
            Rect(0f, (h - fh) / 2f, w, fh)
        }
    }
}

/**
 * Gives the tracker the RGBA_8888 plane of a CameraX frame as one tight width * height * 4 direct buffer (analysis
 * thread only). Normally that is the plane's own buffer: no copy at all. Only when the rows are padded (or the buffer
 * is not direct) the rows are packed into a reused buffer.
 */
class RgbaFrameBuffer {
    private var packed: ByteBuffer? = null

    fun pixels(source: ByteBuffer, rowStride: Int, width: Int, height: Int): ByteBuffer {
        val row = width * 4
        source.rewind()
        if (source.isDirect && rowStride == row && source.capacity() == row * height) return source
        var out = packed
        if (out == null || out.capacity() != row * height) {
            out = ByteBuffer.allocateDirect(row * height)
            packed = out
        }
        out.clear()
        for (y in 0 until height) {
            source.position(y * rowStride) // the last row may be shorter than the stride
            source.limit(minOf(source.capacity(), y * rowStride + row))
            out.position(y * row)
            out.put(source)
            source.limit(source.capacity())
        }
        out.rewind()
        return out
    }

    fun release() {
        packed = null
    }
}
