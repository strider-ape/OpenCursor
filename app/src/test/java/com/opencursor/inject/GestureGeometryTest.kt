package com.opencursor.inject

import com.opencursor.inject.GestureGeometry.Point
import com.opencursor.inject.GestureGeometry.Stroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gestures near the screen edges must stay on screen: Android throws on any negative point. */
class GestureGeometryTest {

    private val w = 1080
    private val h = 2400
    private val swipeLen = 175f // 70 dp at 2.5x
    private val pinchOuter = 250f // 100 dp at 2.5x

    private fun List<Stroke>.points() = flatMap { it.points }

    private fun assertOnScreen(strokes: List<Stroke>) {
        for (p in strokes.points()) {
            assertTrue("$p is off a ${w}x$h screen", p.x in 0f..(w - 1f) && p.y in 0f..(h - 1f))
        }
    }

    private fun fit(strokes: List<Stroke>) = GestureGeometry.fitToScreen(strokes, w, h)

    @Test
    fun swipeUpNearTheTopKeepsItsLength() {
        val fitted = fit(GestureGeometry.swipe(500f, 40f, 0, -1, swipeLen, 80))
        assertOnScreen(fitted)
        assertEquals(swipeLen, fitted.single().length, 0.01f)
        assertEquals(Point(500f, 0f), fitted.single().points.last())
    }

    @Test
    fun swipeLeftNearTheLeftEdgeKeepsItsLength() {
        val fitted = fit(GestureGeometry.swipe(30f, 900f, -1, 0, swipeLen, 80))
        assertOnScreen(fitted)
        assertEquals(swipeLen, fitted.single().length, 0.01f)
    }

    @Test
    fun swipesNearTheFarEdgesStayOnScreen() {
        assertOnScreen(fit(GestureGeometry.swipe(1070f, 900f, 1, 0, swipeLen, 80)))
        assertOnScreen(fit(GestureGeometry.swipe(500f, 2390f, 0, 1, swipeLen, 80)))
    }

    @Test
    fun swipeAwayFromEdgesIsUntouched() {
        val swipe = GestureGeometry.swipe(500f, 900f, 0, -1, swipeLen, 80)
        assertEquals(swipe, fit(swipe))
    }

    @Test
    fun pinchesInTheTopLeftCornerKeepTheirShape() {
        for (zoomIn in listOf(true, false)) {
            val pinch = GestureGeometry.pinch(60f, 60f, pinchOuter, zoomIn, 500)
            val fitted = fit(pinch)
            assertOnScreen(fitted)
            // Moved as a whole: both fingers travel as far as before.
            pinch.zip(fitted).forEach { (before, after) -> assertEquals(before.length, after.length, 0.01f) }
        }
    }

    @Test
    fun pinchInTheBottomRightCornerStaysOnScreen() {
        assertOnScreen(fit(GestureGeometry.pinch(1075f, 2395f, pinchOuter, zoomIn = false, durationMs = 500)))
    }

    @Test
    fun pressesAreClampedOntoTheScreen() {
        assertEquals(Point(0f, h - 1f), fit(GestureGeometry.press(-3f, 5000f, 5)).single().points.single())
    }

    @Test
    fun gestureLargerThanTheScreenIsClamped() {
        val huge = listOf(Stroke(listOf(Point(-500f, 100f), Point(2000f, 100f)), 0, 300))
        assertOnScreen(fit(huge))
    }
}
