package com.virtuamouse.android.gesture

import java.util.Random
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OneEuroFilterTest {

    private fun std(v: List<Double>): Double {
        val m = v.average()
        return sqrt(v.sumOf { (it - m) * (it - m) } / v.size)
    }

    @Test fun firstValuePassesThrough() {
        val f = OneEuroFilter(1.0, 0.0)
        assertEquals(42.5, f.filter(42.5, 1000), 0.0)
    }

    @Test fun constantInputStaysConstant() {
        val f = OneEuroFilter(1.0, 0.1)
        for (i in 0..100) assertEquals(7.0, f.filter(7.0, 1000L + i * 33), 1e-9)
    }

    @Test fun stepConvergesWithoutOvershoot() {
        val f = OneEuroFilter(2.0, 0.0)
        f.filter(0.0, 0)
        var last = 0.0
        for (i in 1..200) {
            val y = f.filter(10.0, i * 33L)
            assertTrue(y >= last - 1e-9 && y <= 10.0 + 1e-9)
            last = y
        }
        assertEquals(10.0, last, 0.01)
    }

    @Test fun jitterIsAttenuatedAtRest() {
        val rnd = Random(3)
        val f = OneEuroFilter(0.8, 0.0)
        val raw = ArrayList<Double>()
        val out = ArrayList<Double>()
        for (i in 0 until 600) {
            val v = rnd.nextGaussian()
            raw += v
            out += f.filter(v, i * 33L)
        }
        assertTrue("raw ${std(raw)} out ${std(out)}", std(out) < 0.35 * std(raw))
    }

    @Test fun higherBetaMeansLessLagOnFastMotion() {
        fun lag(beta: Double): Double {
            val f = OneEuroFilter(0.6, beta)
            var err = 0.0
            for (i in 0 until 90) {
                val x = i * 0.5 // 15 units per second
                val y = f.filter(x, i * 33L)
                if (i >= 45) err += x - y
            }
            return err / 45
        }
        val slow = lag(0.0)
        val fast = lag(0.05)
        assertTrue("beta 0: $slow, beta .05: $fast", fast < slow * 0.5 && fast >= 0.0)
    }

    @Test fun smoothingGrowsWithLowerCutoff() {
        fun response(minCutoff: Double): Double {
            val f = OneEuroFilter(minCutoff, 0.0)
            f.filter(0.0, 0)
            var y = 0.0
            for (i in 1..5) y = f.filter(1.0, i * 33L)
            return y
        }
        assertTrue(response(0.5) < response(3.0))
    }

    @Test fun resetForgetsHistory() {
        val f = OneEuroFilter(0.6, 0.0)
        for (i in 0..20) f.filter(100.0, i * 33L)
        f.reset()
        assertEquals(-5.0, f.filter(-5.0, 10_000), 0.0)
        val next = f.filter(-5.0, 10_033)
        assertEquals(-5.0, next, 1e-9)
    }

    @Test fun badTimestampsAndValuesAreHarmless() {
        val f = OneEuroFilter(1.0, 0.1)
        f.filter(1.0, 100)
        val a = f.filter(2.0, 133)
        assertEquals(a, f.filter(3.0, 133), 0.0) // same timestamp: keeps output
        assertEquals(a, f.filter(3.0, 50), 0.0) // time going backwards: keeps output
        assertEquals(a, f.filter(Double.NaN, 200), 0.0)
        assertTrue(abs(f.filter(2.0, 233)).isFinite())
    }
}
