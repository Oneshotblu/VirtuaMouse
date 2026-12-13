package com.virtuamouse.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The one-item parking place that keeps a loaded model alive for a short while (pure JVM). */
class WarmTrackersTest {

    private val closed = CopyOnWriteArrayList<String>()

    private fun waitFor(timeoutMs: Long = 3000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("condition not reached in time")
            Thread.sleep(5)
        }
    }

    @Test
    fun aParkedItemComesBackOnceAndIsNotClosed() {
        val slot = WarmSlot<String>(60_000) { closed.add(it) }
        assertNull(slot.take())
        slot.park("face")
        assertSame("face", slot.take())
        assertNull("it left the slot", slot.take())
        Thread.sleep(50)
        assertTrue(closed.isEmpty())
    }

    @Test
    fun anItemNobodyTakesIsClosedWhenTheTimeIsUp() {
        val slot = WarmSlot<String>(40) { closed.add(it) }
        slot.park("face")
        waitFor { closed.contains("face") }
        assertNull(slot.take())
    }

    @Test
    fun parkingASecondItemClosesTheFirstAndClearClosesTheLast() {
        val slot = WarmSlot<String>(60_000) { closed.add(it) }
        slot.park("a")
        slot.park("b")
        waitFor { closed.contains("a") }
        assertEquals(listOf("a"), closed.toList())
        slot.clear()
        waitFor { closed.contains("b") }
        assertNull(slot.take())
    }

    @Test
    fun aCloseThatThrowsNeverBreaksTheSlot() {
        val slot = WarmSlot<String>(20) { throw IllegalStateException("native close failed") }
        slot.park("a")
        Thread.sleep(100)
        slot.park("b")
        assertSame("b", slot.take())
    }
}
