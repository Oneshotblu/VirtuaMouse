package com.virtuamouse.android

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

fun Context.dp(value: Float): Int = (value * resources.displayMetrics.density).roundToInt()

/** "USB" or "Bluetooth": the link that carries the session, shown on every screen. */
fun linkName(link: Int): String = if (link == Protocol.LINK_USB) "USB" else "Bluetooth"

fun ConnectionState.statusText(): String = when (this) {
    is ConnectionState.BluetoothOff -> "Bluetooth is off"
    is ConnectionState.Idle -> message
    is ConnectionState.Connecting -> "Connecting…"
    is ConnectionState.PairingPending -> "Confirm on your PC"
    is ConnectionState.Connected -> {
        val rtt = rttMs
        if (rtt == null) "Connected to $pcName" else "Connected to $pcName · $rtt ms"
    }
    is ConnectionState.Reconnecting -> if (reason.isNullOrBlank()) "Reconnecting…" else "Reconnecting… ($reason)"
    is ConnectionState.Failed -> message
}

fun ConnectionState.statusStripText(): String = when (this) {
    is ConnectionState.Connected -> {
        val transport = linkName(link)
        val rtt = rttMs
        if (rtt == null) "Connected to $pcName · $transport"
        else "Connected to $pcName · $transport · $rtt ms"
    }
    else -> statusText()
}

fun ConnectionState.statusColor(context: Context): Int = when (this) {
    is ConnectionState.Connected -> ContextCompat.getColor(context, R.color.vm_green)
    is ConnectionState.Connecting, is ConnectionState.PairingPending, is ConnectionState.Reconnecting ->
        ContextCompat.getColor(context, R.color.vm_amber)
    is ConnectionState.BluetoothOff, is ConnectionState.Failed ->
        ContextCompat.getColor(context, R.color.vm_red)
    is ConnectionState.Idle -> ContextCompat.getColor(context, R.color.vm_text_dim)
}

fun roundedBackground(color: Int, radiusDp: Float, strokeColor: Int? = null, strokeDp: Float = 1f): GradientDrawable {
    val drawable = GradientDrawable()
    drawable.shape = GradientDrawable.RECTANGLE
    drawable.setColor(color)
    drawable.cornerRadius = radiusDp
    if (strokeColor != null) drawable.setStroke(strokeDp.roundToInt().coerceAtLeast(1), strokeColor)
    return drawable
}

fun Context.statusDot(color: Int): View = View(this).apply {
    val size = dp(12f)
    layoutParams = android.widget.LinearLayout.LayoutParams(size, size).apply {
        marginEnd = dp(8f)
    }
    background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }
}

/** The connection status strip (dot + PC + link + ms) shown at the top of every screen after the main one. */
class StatusStrip(context: Context) : LinearLayout(context) {

    private val dot = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(context.dp(10f), context.dp(10f)).apply { marginEnd = context.dp(8f) }
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(context, R.color.vm_text_dim))
        }
    }
    private val label = TextView(context).apply {
        text = "Not connected"
        setTextColor(ContextCompat.getColor(context, R.color.vm_text))
        textSize = 13f
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(12f), context.dp(5f), context.dp(12f), context.dp(5f))
        background = roundedBackground(
            ContextCompat.getColor(context, R.color.vm_surface),
            context.dp(12f).toFloat(),
            ContextCompat.getColor(context, R.color.vm_surface_high)
        )
        addView(dot)
        addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    fun render(state: ConnectionState) {
        val color = state.statusColor(context)
        label.text = state.statusStripText()
        label.setTextColor(color)
        (dot.background as? GradientDrawable)?.setColor(color)
    }
}
