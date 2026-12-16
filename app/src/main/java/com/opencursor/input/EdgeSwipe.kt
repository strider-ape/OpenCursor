package com.opencursor.input

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Tells a swipe into the screen, which calls the cursor (SPEC.md §5), from every other touch
 * that starts on an edge strip: taps, long presses and scrolls along the edge. Those belong to
 * the app underneath and are passed on to it.
 */
object EdgeSwipe {

    enum class Verdict {
        /** The finger hasn't travelled the activation distance yet. */
        UNDECIDED,

        /** A swipe into the screen: start the cursor. */
        INWARD,

        /** Moving along the edge or back out of the screen: not ours. */
        OTHER,
    }

    /**
     * The inward part of the travel must be at least this share of the sideways part, so swipes
     * up to about 63° off straight-in count. Thumbs arc, so a strict 45° would miss some.
     */
    const val INWARD_RATIO = 0.5f

    /**
     * [dx], [dy]: finger travel since touch-down. [inwardX], [inwardY]: unit vector from the
     * strip into the screen. [activationPx]: the travel needed before deciding.
     */
    fun classify(dx: Float, dy: Float, inwardX: Float, inwardY: Float, activationPx: Float): Verdict {
        if (hypot(dx, dy) <= activationPx) return Verdict.UNDECIDED
        val inward = dx * inwardX + dy * inwardY
        val sideways = abs(dx * inwardY - dy * inwardX)
        return if (inward > 0f && inward >= sideways * INWARD_RATIO) Verdict.INWARD else Verdict.OTHER
    }
}
