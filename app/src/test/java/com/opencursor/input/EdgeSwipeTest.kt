package com.opencursor.input

import com.opencursor.input.EdgeSwipe.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

class EdgeSwipeTest {

    private val activation = 50f // 20 dp at 2.5x

    /** Right-edge strip: into the screen is towards -x. */
    private fun right(dx: Float, dy: Float) = EdgeSwipe.classify(dx, dy, -1f, 0f, activation)

    /** Bottom-edge strip: into the screen is towards -y. */
    private fun bottom(dx: Float, dy: Float) = EdgeSwipe.classify(dx, dy, 0f, -1f, activation)

    @Test
    fun shortMovesAreUndecided() {
        assertEquals(Verdict.UNDECIDED, right(-30f, -30f))
        assertEquals(Verdict.UNDECIDED, right(0f, 0f))
    }

    @Test
    fun swipesInwardStartTheCursor() {
        assertEquals(Verdict.INWARD, right(-60f, 0f))
        // The usual thumb swipe: in and up at 45°.
        assertEquals(Verdict.INWARD, right(-50f, -50f))
        // Steep, but still within about 63° of straight in.
        assertEquals(Verdict.INWARD, right(-30f, -58f))
    }

    @Test
    fun scrollingAlongTheEdgeIsPassedOn() {
        assertEquals(Verdict.OTHER, right(0f, -80f))
        assertEquals(Verdict.OTHER, right(-10f, 80f))
        assertEquals(Verdict.OTHER, right(-20f, -60f))
    }

    @Test
    fun movingOutwardIsPassedOn() {
        assertEquals(Verdict.OTHER, right(60f, 0f))
    }

    @Test
    fun bottomStripsSwipeUp() {
        assertEquals(Verdict.INWARD, bottom(10f, -60f))
        assertEquals(Verdict.OTHER, bottom(80f, -5f))
        assertEquals(Verdict.OTHER, bottom(0f, 60f))
    }
}
