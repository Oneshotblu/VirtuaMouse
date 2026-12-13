package com.virtuamouse.android

/**
 * Small pure-Kotlin (no android.*) decisions of the camera screens (hand gestures and SpaceView), so they are unit-tested on the JVM.
 */

/** Picks the camera frame-rate range to request through Camera2 (CONTROL_AE_TARGET_FPS_RANGE). */
object FpsPicker {
    const val MAX_FPS = 60

    /**
     * [ranges] are (lower, upper) pairs reported by the camera. Returns the range with the highest upper bound
     * up to [maxFps] (60 when the camera has it, else 30, ...); among those the one with the highest lower bound,
     * because a fixed frame rate keeps the time between frames constant. Null when nothing is usable.
     */
    fun pick(ranges: List<Pair<Int, Int>>, maxFps: Int = MAX_FPS): Pair<Int, Int>? {
        val usable = ranges.filter { it.first in 1..it.second && it.second <= maxFps }
        if (usable.isEmpty()) return null
        val top = usable.maxOf { it.second }
        return usable.filter { it.second == top }.maxByOrNull { it.first }
    }
}
