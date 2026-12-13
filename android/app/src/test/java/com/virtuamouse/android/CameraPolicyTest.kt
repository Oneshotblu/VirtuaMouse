package com.virtuamouse.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraPolicyTest {

    @Test
    fun picks60WhenAvailable() {
        val ranges = listOf(15 to 30, 30 to 30, 15 to 60, 60 to 60, 7 to 24)
        assertEquals(60 to 60, FpsPicker.pick(ranges))
    }

    @Test
    fun picks30WhenNo60() {
        val ranges = listOf(15 to 15, 15 to 30, 30 to 30)
        assertEquals(30 to 30, FpsPicker.pick(ranges))
    }

    @Test
    fun ignoresRangesAbove60AndBrokenRanges() {
        val ranges = listOf(120 to 120, 0 to 30, 20 to 10, 24 to 24)
        assertEquals(24 to 24, FpsPicker.pick(ranges))
    }

    @Test
    fun noUsableRangeGivesNull() {
        assertNull(FpsPicker.pick(emptyList()))
        assertNull(FpsPicker.pick(listOf(120 to 120)))
    }
}
