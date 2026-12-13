package com.virtuamouse.android.gesture

import kotlin.math.PI
import kotlin.math.abs

/**
 * One Euro filter (Casiez et al. 2012): a low-pass filter whose cut-off rises with the signal speed, so slow
 * movement is smoothed hard (no jitter) while fast movement keeps almost no lag.
 *
 * @param minCutoff cut-off in Hz at zero speed (lower = smoother)
 * @param beta speed coefficient: cut-off = minCutoff + beta * |speed| (speed in value units per second)
 * @param dCutoff cut-off in Hz of the speed estimate
 */
class OneEuroFilter(
    private val minCutoff: Double,
    private val beta: Double,
    private val dCutoff: Double = 1.0,
) {
    private var initialised = false
    private var lastT = 0L
    private var lastRaw = 0.0
    private var lastFiltered = 0.0
    private var lastDeriv = 0.0

    /** Filters [value] sampled at [timestampMs]. The first value (after construction or [reset]) passes through. */
    fun filter(value: Double, timestampMs: Long): Double {
        if (!value.isFinite()) return lastFiltered
        if (!initialised) {
            initialised = true
            lastT = timestampMs
            lastRaw = value
            lastFiltered = value
            lastDeriv = 0.0
            return value
        }
        val dt = (timestampMs - lastT) / 1000.0
        if (dt <= 0.0) return lastFiltered // duplicate or out-of-order timestamp: keep the last output
        val rawDeriv = (value - lastRaw) / dt
        val aD = alpha(dCutoff, dt)
        val deriv = aD * rawDeriv + (1.0 - aD) * lastDeriv
        val cutoff = minCutoff + beta * abs(deriv)
        val a = alpha(cutoff, dt)
        val filtered = a * value + (1.0 - a) * lastFiltered
        lastT = timestampMs
        lastRaw = value
        lastFiltered = filtered
        lastDeriv = deriv
        return filtered
    }

    /** Forgets all history: the next value passes through unchanged. */
    fun reset() {
        initialised = false
        lastDeriv = 0.0
    }

    private fun alpha(cutoff: Double, dt: Double): Double {
        val tau = 1.0 / (2.0 * PI * cutoff)
        return 1.0 / (1.0 + tau / dt)
    }
}
