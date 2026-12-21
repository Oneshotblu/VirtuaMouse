package com.virtuamouse.android

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/** Layout of the on-screen keyboard of the touchpad screen. */
enum class KeyboardLayoutId { ITA, ENG }

/** One key of the keyboard. [weight] is its share of the row; [vk] is the Windows virtual-key code of a special key. */
class KeyDef(
    val kind: Kind,
    val label: String = "",
    val base: String = "",
    val shifted: String = base,
    val weight: Float = 1f,
    val vk: Int = 0
) {
    enum class Kind { CHAR, SPACE, ENTER, BACKSPACE, SPECIAL, SHIFT, CTRL, ALT, SYMBOLS, LAYOUT, SPACER }
}

/** What the phone sends for a key press: text typed as Unicode, or a key with modifiers ([Protocol.MOD_CTRL] ...). */
sealed class KeyOut {
    data class Text(val text: String) : KeyOut()
    data class Key(val mods: Int, val vk: Int) : KeyOut()
}

/** The key tables of the two layouts (ITA = Italian QWERTY, ENG = US QWERTY), pure data. */
object KeyboardLayouts {

    const val VK_BACK = 0x08
    const val VK_TAB = 0x09
    const val VK_ENTER = 0x0D
    const val VK_ESC = 0x1B
    const val VK_SPACE = 0x20
    const val VK_LEFT = 0x25
    const val VK_UP = 0x26
    const val VK_RIGHT = 0x27
    const val VK_DOWN = 0x28
    const val VK_DELETE = 0x2E

    private fun c(base: String, shifted: String = base.uppercase(), weight: Float = 1f) =
        KeyDef(KeyDef.Kind.CHAR, base = base, shifted = shifted, weight = weight)

    /** Symbols have no shifted form. */
    private fun sym(chars: String) = chars.map { c(it.toString(), it.toString()) }

    private fun special(label: String, vk: Int, weight: Float = 1f) =
        KeyDef(KeyDef.Kind.SPECIAL, label = label, weight = weight, vk = vk)

    /** The extra row on top: Esc, Tab, Ctrl, Alt, the four arrows and Del. */
    val extraRow: List<KeyDef> = listOf(
        special("Esc", VK_ESC, 1.33f),
        special("Tab", VK_TAB, 1.33f),
        KeyDef(KeyDef.Kind.CTRL, label = "Ctrl", weight = 1.33f),
        KeyDef(KeyDef.Kind.ALT, label = "Alt", weight = 1.33f),
        special("\u2190", VK_LEFT, 1.33f),
        special("\u2191", VK_UP, 1.33f),
        special("\u2193", VK_DOWN, 1.33f),
        special("\u2192", VK_RIGHT, 1.33f),
        special("Del", VK_DELETE, 1.33f)
    )

    private val backspace = KeyDef(KeyDef.Kind.BACKSPACE, label = "Bksp", weight = 2f, vk = VK_BACK)
    private val shift = KeyDef(KeyDef.Kind.SHIFT, label = "Shift", weight = 2f)

    private fun digits(shifted: String) = "1234567890".mapIndexed { i, d -> c(d.toString(), shifted[i].toString()) }

    private fun letters(chars: String) = chars.map { c(it.toString()) }

    /** The five rows under [extraRow]: numbers, three rows of letters (or symbols), the bottom row. */
    fun rows(layout: KeyboardLayoutId, symbols: Boolean): List<List<KeyDef>> {
        val numbers: List<KeyDef>
        val upper: List<List<KeyDef>>
        if (layout == KeyboardLayoutId.ITA) {
            numbers = digits("!\"\u00a3$%&/()=") + backspace
            upper = if (symbols) listOf(
                sym("!\"\u00a3$\u20ac%&/()=?"),
                sym("'^*+-_@#[]{}"),
                sym("\\|~<>;:\u00e9\u00e7\u00b0\u00a7`")
            ) else listOf(
                letters("qwertyuiop") + listOf(c("\u00e8"), c("\u00ec")),
                letters("asdfghjkl") + listOf(c("\u00f2"), c("\u00e0"), c("\u00f9")),
                listOf(shift) + letters("zxcvbnm") + listOf(c(",", ";"), c(".", ":"), c("-", "_"))
            )
        } else {
            numbers = digits("!@#$%^&*()") + backspace
            upper = if (symbols) listOf(
                sym("-_=+[]{}\\|;:"),
                sym("'\",./?<>`~!@"),
                sym("#$%^&*()\u20ac\u00a3\u00b0\u00a7")
            ) else listOf(
                letters("qwertyuiop") + listOf(c("[", "{"), c("]", "}")),
                listOf(KeyDef(KeyDef.Kind.SPACER, weight = 0.5f)) + letters("asdfghjkl") +
                    listOf(c(";", ":"), c("'", "\""), KeyDef(KeyDef.Kind.SPACER, weight = 0.5f)),
                listOf(shift) + letters("zxcvbnm") + listOf(c(",", "<"), c(".", ">"), c("/", "?"))
            )
        }
        val bottom = listOf(
            KeyDef(KeyDef.Kind.SYMBOLS, label = if (symbols) "ABC" else "?123", weight = 2f),
            KeyDef(KeyDef.Kind.LAYOUT, label = layout.name, weight = 2f),
            KeyDef(KeyDef.Kind.SPACE, label = "space", weight = 6f),
            KeyDef(KeyDef.Kind.ENTER, label = "Enter", weight = 2f, vk = VK_ENTER)
        )
        return listOf(numbers) + upper + listOf(bottom)
    }
}

/**
 * The logic of the keyboard, without any view: Shift (one press = one capital, a quick second press = lock), Ctrl and
 * Alt that wait for the next key, the symbols page and the layout. [press] says what to send for a key.
 */
class KeyboardState(var layout: KeyboardLayoutId, private val now: () -> Long = System::currentTimeMillis) {

    enum class Shift { OFF, ONCE, LOCK }

    var shift = Shift.OFF
        private set
    var ctrl = false
        private set
    var alt = false
        private set
    var symbols = false
        private set

    private var lastShiftAt = Long.MIN_VALUE / 2

    /** What the key shows and types right now (capital while Shift is on). */
    fun textOf(key: KeyDef): String = if (shift != Shift.OFF) key.shifted else key.base

    fun press(key: KeyDef): List<KeyOut> {
        when (key.kind) {
            KeyDef.Kind.SHIFT -> toggleShift()
            KeyDef.Kind.CTRL -> ctrl = !ctrl
            KeyDef.Kind.ALT -> alt = !alt
            KeyDef.Kind.SYMBOLS -> symbols = !symbols
            KeyDef.Kind.LAYOUT -> layout = if (layout == KeyboardLayoutId.ITA) KeyboardLayoutId.ENG else KeyboardLayoutId.ITA
            KeyDef.Kind.SPACER -> Unit
            KeyDef.Kind.CHAR -> return typed(textOf(key))
            KeyDef.Kind.SPACE -> return typed(" ")
            KeyDef.Kind.ENTER, KeyDef.Kind.BACKSPACE, KeyDef.Kind.SPECIAL -> {
                val out = KeyOut.Key(mods(withShift = true), key.vk)
                consume()
                return listOf(out)
            }
        }
        return emptyList()
    }

    private fun toggleShift() {
        val t = now()
        shift = when (shift) {
            Shift.OFF -> Shift.ONCE
            Shift.ONCE -> if (t - lastShiftAt <= DOUBLE_PRESS_MS) Shift.LOCK else Shift.OFF
            Shift.LOCK -> Shift.OFF
        }
        lastShiftAt = t
    }

    private fun mods(withShift: Boolean): Int =
        (if (ctrl) Protocol.MOD_CTRL else 0) or (if (alt) Protocol.MOD_ALT else 0) or
            (if (withShift && shift != Shift.OFF) Protocol.MOD_SHIFT else 0)

    /** A character: plain text, or (Ctrl / Alt waiting) the key of that letter or digit with the modifiers. */
    private fun typed(text: String): List<KeyOut> {
        val vk = if (ctrl || alt) vkOf(text) else null
        val out = if (vk != null) KeyOut.Key(mods(withShift = true), vk) else KeyOut.Text(text)
        consume()
        return listOf(out)
    }

    /** The next key used the one-shot modifiers. */
    private fun consume() {
        if (shift == Shift.ONCE) shift = Shift.OFF
        ctrl = false
        alt = false
    }

    private fun vkOf(text: String): Int? {
        if (text.length != 1) return null
        val ch = text[0]
        return when (ch) {
            in 'a'..'z' -> ch.uppercaseChar().code
            in 'A'..'Z', in '0'..'9' -> ch.code
            ' ' -> KeyboardLayouts.VK_SPACE
            else -> null
        }
    }

    companion object {
        const val DOUBLE_PRESS_MS = 400L
    }
}

/**
 * The keyboard panel drawn by the app (not the system one): six rows of keys at least [KEY_DP] tall. Characters go out
 * through [onText] (Unicode, independent of the PC layout), special keys and Ctrl / Alt combinations through [onKey].
 * Holding Backspace repeats it. The layout (ITA / ENG) is changed with its key and reported to [onLayoutChanged].
 */
class VirtualKeyboardView(context: Context) : LinearLayout(context) {

    var onText: ((String) -> Unit)? = null
    var onKey: ((mods: Int, vk: Int) -> Unit)? = null
    var onLayoutChanged: ((KeyboardLayoutId) -> Unit)? = null

    private val state = KeyboardState(KeyboardLayoutId.ITA)
    private val keys = ArrayList<Pair<KeyDef, TextView>>()
    private var repeating: KeyDef? = null

    private val repeatTick = object : Runnable {
        override fun run() {
            val key = repeating ?: return
            send(state.press(key))
            postDelayed(this, REPEAT_MS)
        }
    }

    var layoutId: KeyboardLayoutId
        get() = state.layout
        set(value) {
            if (state.layout == value) return
            state.layout = value
            rebuild()
        }

    init {
        orientation = VERTICAL
        setPadding(context.dp(4f), context.dp(2f), context.dp(4f), context.dp(2f))
        background = roundedBackground(
            ContextCompat.getColor(context, R.color.vm_surface),
            context.dp(12f).toFloat(),
            ContextCompat.getColor(context, R.color.vm_surface_high)
        )
        rebuild()
    }

    override fun onDetachedFromWindow() {
        stopRepeat()
        super.onDetachedFromWindow()
    }

    private fun rebuild() {
        stopRepeat()
        removeAllViews()
        keys.clear()
        addRow(KeyboardLayouts.extraRow)
        for (row in KeyboardLayouts.rows(state.layout, state.symbols)) addRow(row)
        refresh()
    }

    private fun addRow(defs: List<KeyDef>) {
        val row = LinearLayout(context).apply { orientation = HORIZONTAL }
        for (def in defs) {
            if (def.kind == KeyDef.Kind.SPACER) {
                row.addView(View(context), LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, def.weight))
                continue
            }
            val view = keyView(def)
            keys.add(def to view)
            row.addView(view, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, def.weight).apply {
                setMargins(context.dp(2f), 0, context.dp(2f), 0)
            })
        }
        // Round up so the keys are at least KEY_DP tall on every density.
        val keyHeight = kotlin.math.ceil(KEY_DP * resources.displayMetrics.density).toInt()
        addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, keyHeight).apply {
            topMargin = context.dp(1f)
            bottomMargin = context.dp(1f)
        })
    }

    private fun keyView(def: KeyDef): TextView = TextView(context).apply {
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (def.kind == KeyDef.Kind.CHAR) 18f else 14f)
        setTypeface(typeface, if (def.kind == KeyDef.Kind.CHAR) Typeface.NORMAL else Typeface.BOLD)
        isSingleLine = true
        isHapticFeedbackEnabled = true
        contentDescription = def.label.ifEmpty { def.base }
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    val out = state.press(def)
                    send(out)
                    if (def.kind == KeyDef.Kind.LAYOUT) onLayoutChanged?.invoke(state.layout)
                    if (def.kind == KeyDef.Kind.BACKSPACE) startRepeat(def)
                    // The page and the layout change the whole keyboard: after this touch, not during it.
                    if (def.kind == KeyDef.Kind.SYMBOLS || def.kind == KeyDef.Kind.LAYOUT) post { rebuild() } else refresh()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    stopRepeat()
                }
            }
            true
        }
    }

    private fun send(outs: List<KeyOut>) {
        for (out in outs) when (out) {
            is KeyOut.Text -> onText?.invoke(out.text)
            is KeyOut.Key -> onKey?.invoke(out.mods, out.vk)
        }
    }

    private fun startRepeat(def: KeyDef) {
        repeating = def
        postDelayed(repeatTick, REPEAT_DELAY_MS)
    }

    private fun stopRepeat() {
        repeating = null
        removeCallbacks(repeatTick)
    }

    /** Captions and the look of Shift / Ctrl / Alt follow the state. */
    private fun refresh() {
        for ((def, view) in keys) {
            val on = when (def.kind) {
                KeyDef.Kind.CTRL -> state.ctrl
                KeyDef.Kind.ALT -> state.alt
                KeyDef.Kind.SHIFT -> state.shift == KeyboardState.Shift.LOCK
                else -> false
            }
            val outlined = def.kind == KeyDef.Kind.SHIFT && state.shift == KeyboardState.Shift.ONCE
            view.text = if (def.kind == KeyDef.Kind.CHAR) state.textOf(def) else def.label
            view.setTextColor(
                ContextCompat.getColor(
                    context,
                    when {
                        on -> R.color.vm_bg
                        outlined -> R.color.vm_accent
                        else -> R.color.vm_text
                    }
                )
            )
            view.background = keyBackground(on, outlined)
        }
    }

    private fun keyBackground(on: Boolean, outlined: Boolean): StateListDrawable {
        val radius = context.dp(8f).toFloat()
        fun fill(color: Int, stroke: Int? = null): GradientDrawable = roundedBackground(color, radius, stroke, 2f * resources.displayMetrics.density)
        val accent = ContextCompat.getColor(context, R.color.vm_accent)
        val high = ContextCompat.getColor(context, R.color.vm_surface_high)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), fill(accent))
            addState(
                intArrayOf(),
                when {
                    on -> fill(accent)
                    outlined -> fill(high, accent)
                    else -> fill(high)
                }
            )
        }
    }

    companion object {
        const val KEY_DP = 42f

        /** Height of the whole panel: six rows of [KEY_DP] with 1 dp above and below each, plus the 2 dp padding. */
        const val HEIGHT_DP = 6 * (KEY_DP + 2f) + 4f

        private const val REPEAT_DELAY_MS = 400L
        private const val REPEAT_MS = 60L
    }
}
