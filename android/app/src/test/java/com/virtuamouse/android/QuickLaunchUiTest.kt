package com.virtuamouse.android

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.virtuamouse.android.TestEnv.allViews
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Quick launch on the phone, on the JVM: per-PC cache in the manager, launch gating, and the drawer. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34, 35])
class QuickLaunchUiTest {

    @Before
    fun setUp() = TestEnv.reset()

    // ------------------------------------------------------------------ helpers

    private fun config(revision: Long, first: String, crc: Long = 0): Protocol.QlConfig {
        val list = ArrayList<Protocol.QlSlot>()
        list.add(Protocol.QlSlot(Protocol.QL_KIND_PROGRAM, first, crc))
        list.add(Protocol.QlSlot(Protocol.QL_KIND_KEYS, "Copy", 0))
        while (list.size < Protocol.QL_SLOTS) list.add(Protocol.QlSlot(Protocol.QL_KIND_EMPTY, "", 0))
        return Protocol.QlConfig(revision, list)
    }

    private fun pc(name: String) = PairedPc(UUID.randomUUID(), name, "AA:BB:CC:DD:EE:FF", ByteArray(65), 0L, 0L)

    private fun setField(target: Any, name: String, value: Any?) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    /** Delivers a PC->phone message as if it had been decrypted from the session of [pc]. */
    private fun deliver(manager: ConnectionManager, pc: PairedPc, plain: ByteArray) {
        val method = ConnectionManager::class.java.getDeclaredMethod("handleMessage", ByteArray::class.java, PairedPc::class.java)
        method.isAccessible = true
        method.invoke(manager, plain, pc)
        ShadowLooper.idleMainLooper()
    }

    /** Pretends [pc] is connected; everything the phone sends ends up (as plaintext frames) in the returned stream. */
    private fun connectFake(manager: ConnectionManager, pc: PairedPc): ByteArrayOutputStream {
        val out = ByteArrayOutputStream()
        val writer = LinkWriter("test", out, { it }, {})
        writer.start()
        setField(manager, "linkWriter", writer)
        setField(manager, "currentPc", pc)
        setField(manager, "lastPc", pc)
        setField(manager, "active", true)
        return out
    }

    private fun sentFrames(out: ByteArrayOutputStream, op: Int, atLeast: Int, waitMs: Long = 2000): List<ByteArray> {
        val end = SystemClock.uptimeMillis() + waitMs
        var found: List<ByteArray>
        do {
            found = parseFrames(out.toByteArray()).filter { (it[0].toInt() and 0xFF) == op }
            if (found.size >= atLeast) return found
            Thread.sleep(20)
        } while (SystemClock.uptimeMillis() < end)
        return found
    }

    private fun parseFrames(bytes: ByteArray): List<ByteArray> {
        val frames = ArrayList<ByteArray>()
        var o = 0
        while (o + 2 <= bytes.size) {
            val len = Protocol.readU16(bytes, o)
            if (o + 2 + len > bytes.size) break
            frames.add(bytes.copyOfRange(o + 2, o + 2 + len))
            o += 2 + len
        }
        return frames
    }

    // ------------------------------------------------------------- manager: per PC

    @Test
    fun eachPcKeepsItsOwnQuickLaunchConfig() {
        val manager = ConnectionManager.get(TestEnv.app())
        val a = pc("Office PC")
        val b = pc("Home PC")
        setField(manager, "currentPc", a)
        deliver(manager, a, Protocol.qlConfig(7, config(7, "Notepad").slots))
        setField(manager, "currentPc", b)
        assertNull("PC B has nothing yet", manager.quickConfig())
        deliver(manager, b, Protocol.qlConfig(3, config(3, "Calculator").slots))
        assertEquals("Calculator", manager.quickConfig()!!.slots[0].label)
        setField(manager, "currentPc", a)
        assertEquals(7L, manager.quickConfig()!!.revision)
        assertEquals("Notepad", manager.quickConfig()!!.slots[0].label)
    }

    @Test
    fun cachedConfigIsShownBeforeTheSessionIsUp() {
        val manager = ConnectionManager.get(TestEnv.app())
        val a = pc("Office PC")
        setField(manager, "lastPc", a)
        deliver(manager, a, Protocol.qlConfig(2, config(2, "Notepad").slots))
        assertFalse(manager.quickLaunchEnabled())
        assertEquals("Notepad", manager.quickConfig()!!.slots[0].label)
    }

    // ------------------------------------------------------------ manager: launching

    @Test
    fun launchIsDisabledWhileDisconnectedAndOnlySendsSlotAndRevision() {
        val manager = ConnectionManager.get(TestEnv.app())
        val a = pc("Office PC")
        setField(manager, "lastPc", a)
        setField(manager, "currentPc", a)
        deliver(manager, a, Protocol.qlConfig(7, config(7, "Notepad").slots))
        assertFalse("disconnected", manager.sendQuickLaunch(0))

        val out = connectFake(manager, a)
        assertTrue(manager.quickLaunchEnabled())
        assertTrue(manager.sendQuickLaunch(0))
        val launches = sentFrames(out, Protocol.OP_QL_LAUNCH, 1)
        assertEquals(1, launches.size)
        assertArrayEquals(Protocol.qlLaunch(0, 7), launches[0])
        assertFalse("empty slot is never sent", manager.sendQuickLaunch(5))
        assertFalse(manager.sendQuickLaunch(-1))
        assertFalse(manager.sendQuickLaunch(Protocol.QL_SLOTS))
    }

    @Test
    fun missingIconsAreRequestedOnceAndStoredWhenTheCrcMatches() {
        val manager = ConnectionManager.get(TestEnv.app())
        val a = pc("Office PC")
        val out = connectFake(manager, a)
        val png = "not-really-a-png".toByteArray()
        val crc = Protocol.crc32(png)
        val plain = Protocol.qlConfig(1, config(1, "Notepad", crc).slots)
        deliver(manager, a, plain)
        deliver(manager, a, plain) // the PC resends the config: no second request
        val requests = sentFrames(out, Protocol.OP_QL_ICON_REQUEST, 1)
        Thread.sleep(150)
        assertEquals(1, sentFrames(out, Protocol.OP_QL_ICON_REQUEST, 1, waitMs = 100).size)
        assertArrayEquals(Protocol.qlIconRequest(0), requests[0])
        assertNull(manager.quickIconFile(crc))

        // Corrupt data (wrong CRC) is not stored; a good two-chunk icon is.
        deliver(manager, a, Protocol.qlIcon(0, crc, 0, 1, "garbage".toByteArray()))
        assertNull(manager.quickIconFile(crc))
        val half = png.size / 2
        deliver(manager, a, Protocol.qlIcon(0, crc, 0, 2, png.copyOfRange(0, half)))
        assertNull("not complete yet", manager.quickIconFile(crc))
        deliver(manager, a, Protocol.qlIcon(0, crc, 1, 2, png.copyOfRange(half, png.size)))
        assertArrayEquals(png, manager.quickIconFile(crc)!!.readBytes())
    }

    @Test
    fun resultIsDeliveredToTheListener() {
        val manager = ConnectionManager.get(TestEnv.app())
        val a = pc("Office PC")
        var got: Triple<Int, Boolean, String>? = null
        manager.addQuickListener(object : ConnectionManager.QuickListener {
            override fun onQuickChanged() = Unit
            override fun onQuickResult(slot: Int, ok: Boolean, message: String) {
                got = Triple(slot, ok, message)
            }
        })
        deliver(manager, a, Protocol.qlResult(5, false, "Buttons changed on the PC"))
        assertEquals(Triple(5, false, "Buttons changed on the PC"), got)
    }

    // ------------------------------------------------------------------- the drawer

    private fun newLayer(width: Int = 1000, height: Int = 600): QuickLaunchLayer {
        val layer = QuickLaunchLayer(TestEnv.app())
        layer.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        layer.layout(0, 0, width, height)
        return layer
    }

    private fun handleOf(layer: QuickLaunchLayer): TextView =
        allViews(layer).filterIsInstance<TextView>().first { it.text.startsWith("Quick launch") }

    private fun tilesOf(layer: QuickLaunchLayer): List<View> =
        allViews(layer).filter { it.javaClass.simpleName == "Tile" }

    private var clock = SystemClock.uptimeMillis()

    /** Dispatches one touch event [dtMs] after the previous one (slow gestures = big dtMs, a fling = small). */
    private fun touch(layer: View, action: Int, x: Float, y: Float, dtMs: Long = 16): Boolean {
        clock += dtMs
        val event = MotionEvent.obtain(clock - dtMs, clock, action, x, y, 0)
        return try {
            layer.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun settle() {
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
    }

    @Test
    fun drawerFollowsTheFingerAndSnapsOpenOrClosed() {
        val layer = newLayer()
        val handle = handleOf(layer)
        val x = (handle.left + handle.right) / 2f
        val y = handle.top + handle.height / 2f
        val opened = ArrayList<Boolean>()
        layer.onOpenChanged = { opened.add(it) }
        assertFalse(layer.isOpen)

        // A short, slow pull comes back.
        assertTrue(touch(layer, MotionEvent.ACTION_DOWN, x, y))
        touch(layer, MotionEvent.ACTION_MOVE, x, y + 40f, dtMs = 500)
        assertTrue("drawer follows the finger", layer.progress > 0f && layer.progress < 0.3f)
        touch(layer, MotionEvent.ACTION_UP, x, y + 40f)
        settle()
        assertFalse(layer.isOpen)
        assertEquals(listOf(true, false), opened)

        // A short but fast flick opens it.
        touch(layer, MotionEvent.ACTION_DOWN, x, y)
        touch(layer, MotionEvent.ACTION_MOVE, x, y + 40f, dtMs = 16)
        touch(layer, MotionEvent.ACTION_UP, x, y + 40f)
        settle()
        assertTrue("fling down opens", layer.isFullyOpen)
        layer.close(animate = false)

        // A long pull opens fully.
        touch(layer, MotionEvent.ACTION_DOWN, x, y)
        touch(layer, MotionEvent.ACTION_MOVE, x, y + 200f)
        touch(layer, MotionEvent.ACTION_MOVE, x, y + 420f)
        assertTrue("almost open while dragging", layer.progress > 0.9f)
        touch(layer, MotionEvent.ACTION_UP, x, y + 420f)
        settle()
        assertTrue(layer.isFullyOpen)
        assertEquals("Quick launch ▴", handle.text.toString())
    }

    @Test
    fun tapOnThePillTogglesAndTapOutsideOrDragUpCloses() {
        val layer = newLayer()
        val handle = handleOf(layer)
        val hx = (handle.left + handle.right) / 2f
        val hy = handle.top + handle.height / 2f

        touch(layer, MotionEvent.ACTION_DOWN, hx, hy)
        touch(layer, MotionEvent.ACTION_UP, hx, hy)
        settle()
        assertTrue("tap opens", layer.isFullyOpen)

        // Tap below the panel (dimmed touchpad) closes it.
        touch(layer, MotionEvent.ACTION_DOWN, 40f, 590f)
        touch(layer, MotionEvent.ACTION_UP, 40f, 590f)
        settle()
        assertFalse("tap outside closes", layer.isOpen)

        layer.open(animate = false)
        assertTrue(layer.isFullyOpen)
        // Drag up inside the panel closes it.
        touch(layer, MotionEvent.ACTION_DOWN, 500f, 300f)
        touch(layer, MotionEvent.ACTION_MOVE, 500f, 250f)
        touch(layer, MotionEvent.ACTION_MOVE, 500f, 100f)
        assertTrue("follows the upward drag", layer.progress < 0.9f)
        touch(layer, MotionEvent.ACTION_MOVE, 500f, -150f)
        touch(layer, MotionEvent.ACTION_UP, 500f, -150f)
        settle()
        assertFalse("drag up closes", layer.isOpen)

        // The pill toggles from accessibility services too.
        handle.performClick()
        settle()
        assertTrue(layer.isFullyOpen)
    }

    @Test
    fun touchesAwayFromThePillFallThroughToTheTouchpadWhileClosed() {
        val layer = newLayer()
        assertFalse("not handled: the touchpad underneath gets it", touch(layer, MotionEvent.ACTION_DOWN, 100f, 300f))
        assertFalse(layer.isOpen)
        layer.open(animate = false)
        assertTrue("open drawer owns every touch", touch(layer, MotionEvent.ACTION_DOWN, 100f, 300f))
        touch(layer, MotionEvent.ACTION_UP, 100f, 300f)
    }

    @Test
    fun tilesLaunchOnlyWhenConnectedAndFilled() {
        val layer = newLayer()
        val launched = ArrayList<Int>()
        layer.onLaunch = { launched.add(it) }
        layer.config = config(7, "Notepad")
        val tiles = tilesOf(layer)
        assertEquals(20, tiles.size)

        layer.connected = false
        tiles[0].performClick()
        assertTrue("disabled while disconnected", launched.isEmpty())

        layer.connected = true
        tiles[0].performClick()
        tiles[1].performClick()
        tiles[7].performClick() // empty tile
        assertEquals(listOf(0, 1), launched)
        assertTrue(allViews(layer).any { it is TextView && it.text.toString() == "Set up on PC" })
    }

    @Test
    fun hintAppearsWhenEverythingIsEmptyAndGridFollowsTheOrientation() {
        val landscape = newLayer(1000, 500)
        val hint = "Configure these buttons in VirtuaMouse on your PC → Quick launch"
        assertTrue(allViews(landscape).any { it is TextView && it.text.contains(hint) })
        assertEquals("landscape: 5 columns", 5, (tilesOf(landscape)[0].parent as android.view.ViewGroup).childCount)

        landscape.config = config(1, "Notepad")
        assertFalse(allViews(landscape).any { it is TextView && it.isShown && it.text.contains(hint) })

        landscape.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        landscape.layout(0, 0, 400, 800)
        assertEquals("portrait: 4 columns", 4, (tilesOf(landscape)[0].parent as android.view.ViewGroup).childCount)
    }

    // ------------------------------------------------------------------ the activity

    @Test
    fun touchpadSendsNothingWhileTheDrawerIsOpenAndBackClosesIt() {
        ActivityScenario.launch(TouchpadActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
                val layer = allViews(root).filterIsInstance<QuickLaunchLayer>().single()
                val pad = allViews(root).filterIsInstance<TouchpadView>().single()
                val moves = ArrayList<Pair<Float, Float>>()
                pad.sink = object : TouchpadView.Sink {
                    override fun move(dx: Float, dy: Float) { moves.add(dx to dy) }
                    override fun leftClick() = Unit
                    override fun rightClick() = Unit
                    override fun middleClick() = Unit
                    override fun scroll(vertical: Int, horizontal: Int) = Unit
                    override fun zoom(delta: Int) = Unit
                }
                fun drag() {
                    touch(pad, MotionEvent.ACTION_DOWN, 100f, 100f)
                    touch(pad, MotionEvent.ACTION_MOVE, 160f, 100f)
                    touch(pad, MotionEvent.ACTION_MOVE, 220f, 100f)
                    touch(pad, MotionEvent.ACTION_UP, 220f, 100f)
                }

                drag()
                assertTrue("touchpad moves normally", moves.isNotEmpty())
                moves.clear()

                layer.open(animate = false)
                assertTrue(pad.inputBlocked)
                drag()
                assertTrue("no movement while the drawer is open", moves.isEmpty())

                activity.onBackPressedDispatcher.onBackPressed()
                settle()
                assertFalse("back closes the drawer first", layer.isOpen)
                assertFalse(pad.inputBlocked)
                assertNotNull(activity)
                drag()
                assertTrue("touchpad works again", moves.isNotEmpty())
            }
        }
    }
}
