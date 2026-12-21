package com.virtuamouse.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** On-screen keyboard state: layouts, Shift, one-shot Ctrl / Alt, special keys. */
class KeyboardStateTest {

    private var now = 0L
    private val state = KeyboardState(KeyboardLayoutId.ITA) { now }

    private fun key(layout: KeyboardLayoutId, base: String) =
        KeyboardLayouts.rows(layout, symbols = false).flatten().first { it.base == base }

    private fun kind(kind: KeyDef.Kind) =
        (KeyboardLayouts.extraRow + KeyboardLayouts.rows(state.layout, symbols = false).flatten())
            .first { it.kind == kind }

    private fun allChars(layout: KeyboardLayoutId): String {
        val normal = KeyboardLayouts.rows(layout, symbols = false).flatten()
        val symbols = KeyboardLayouts.rows(layout, symbols = true).flatten()
        return (normal + symbols).joinToString("") { it.base + it.shifted }
    }

    @Test
    fun bothLayoutsHaveTheirCharacters() {
        val ita = allChars(KeyboardLayoutId.ITA)
        for (ch in listOf('è', 'é', 'ò', 'à', 'ù', 'ì', '€', '°', '§', '£')) assertTrue("ITA $ch", ita.contains(ch))
        val eng = allChars(KeyboardLayoutId.ENG)
        for (ch in "qwertyuiopasdfghjklzxcvbnm") assertTrue("ENG $ch", eng.contains(ch))
        assertTrue("ENG symbols", eng.contains("@") && eng.contains("{"))
    }

    @Test
    fun layoutKeySwitchesAndTextIsUnicode() {
        assertEquals(emptyList<KeyOut>(), state.press(kind(KeyDef.Kind.LAYOUT)))
        assertEquals(KeyboardLayoutId.ENG, state.layout)
        assertEquals(listOf<KeyOut>(KeyOut.Text("a")), state.press(key(KeyboardLayoutId.ENG, "a")))
        state.press(kind(KeyDef.Kind.LAYOUT))
        assertEquals(KeyboardLayoutId.ITA, state.layout)
        assertEquals(listOf<KeyOut>(KeyOut.Text("è")), state.press(key(KeyboardLayoutId.ITA, "è")))
    }

    @Test
    fun shiftOnceUppercasesOneKeyAndDoublePressLocks() {
        val shift = kind(KeyDef.Kind.SHIFT)
        state.press(shift)
        assertEquals(KeyboardState.Shift.ONCE, state.shift)
        assertEquals(listOf<KeyOut>(KeyOut.Text("Q")), state.press(key(KeyboardLayoutId.ITA, "q")))
        assertEquals(KeyboardState.Shift.OFF, state.shift)
        assertEquals(listOf<KeyOut>(KeyOut.Text("q")), state.press(key(KeyboardLayoutId.ITA, "q")))

        now = 1000
        state.press(shift)
        now = 1100
        state.press(shift)
        assertEquals(KeyboardState.Shift.LOCK, state.shift)
        assertEquals(listOf<KeyOut>(KeyOut.Text("Q")), state.press(key(KeyboardLayoutId.ITA, "q")))
        assertEquals(listOf<KeyOut>(KeyOut.Text("Q")), state.press(key(KeyboardLayoutId.ITA, "q")))
        state.press(shift)
        assertEquals(KeyboardState.Shift.OFF, state.shift)
    }

    @Test
    fun ctrlAndAltAreOneShotAndSendTheLetterVk() {
        state.press(kind(KeyDef.Kind.CTRL))
        state.press(kind(KeyDef.Kind.ALT))
        assertEquals(
            listOf<KeyOut>(KeyOut.Key(Protocol.MOD_CTRL or Protocol.MOD_ALT, 'C'.code)),
            state.press(key(KeyboardLayoutId.ITA, "c"))
        )
        assertEquals(listOf<KeyOut>(KeyOut.Text("c")), state.press(key(KeyboardLayoutId.ITA, "c")))
        assertTrue(!state.ctrl && !state.alt)
    }

    @Test
    fun specialKeysUseTheirVirtualKey() {
        val esc = KeyboardLayouts.extraRow.first()
        assertEquals(listOf<KeyOut>(KeyOut.Key(0, 0x1B)), state.press(esc))
        val backspace = KeyboardLayouts.rows(KeyboardLayoutId.ITA, false).flatten().first { it.kind == KeyDef.Kind.BACKSPACE }
        assertEquals(listOf<KeyOut>(KeyOut.Key(0, 0x08)), state.press(backspace))
        val enter = KeyboardLayouts.rows(KeyboardLayoutId.ITA, false).flatten().first { it.kind == KeyDef.Kind.ENTER }
        assertEquals(listOf<KeyOut>(KeyOut.Key(0, 0x0D)), state.press(enter))
    }
}
