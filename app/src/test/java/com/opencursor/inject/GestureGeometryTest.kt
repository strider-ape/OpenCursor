package com.opencursor.inject

import com.opencursor.inject.GestureGeometry.Point
import com.opencursor.inject.GestureGeometry.Segment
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
    private fun timed(vararg p: Triple<Float, Float, Long>) = p.map { GestureGeometry.TimedPoint(it.first, it.second, it.third) }

    private fun drag(path: List<GestureGeometry.TimedPoint>, hold: Long = 0, tail: Long = 0) =
        GestureGeometry.dragSegments(path, hold, tail, w, h, minSegmentMs = 48)

    @Test
    fun dragLegsJoinExactlyOnWholePixels() {
        val path = (0..30).map { i -> GestureGeometry.TimedPoint(100.3f + i * 7.7f, 900.6f - i * 3.1f, i * 16L) }
        val legs = drag(path, hold = 600, tail = 60)
        legs.zipWithNext().forEach { (a, b) -> assertEquals(a.points.last(), b.points.first()) }
        for (p in legs.flatMap { it.points }) {
            assertEquals(p.x, Math.round(p.x).toFloat(), 0f)
            assertEquals(p.y, Math.round(p.y).toFloat(), 0f)
        }
    }

    @Test
    fun dragKeepsItsTiming() {
        val path = (0..30).map { i -> GestureGeometry.TimedPoint(100f + i * 8, 900f, i * 16L) }
        val legs = drag(path, hold = 600, tail = 60)
        assertEquals(600 + 30 * 16 + 60L, legs.sumOf { it.durationMs })
        // Long-press first: one still point, then legs of at least 48 ms, then a still tail.
        assertEquals(Segment(listOf(Point(100f, 900f)), 600), legs.first())
        assertEquals(Segment(listOf(Point(340f, 900f)), 60), legs.last())
        legs.drop(1).dropLast(2).forEach { assertTrue(it.durationMs >= 48) }
    }

    @Test
    fun plainDragStartsMovingAtOnce() {
        val legs = drag(timed(Triple(500f, 500f, 0L), Triple(520f, 500f, 16L), Triple(560f, 500f, 64L)))
        assertTrue(legs.first().points.size > 1)
        assertEquals(64L, legs.sumOf { it.durationMs })
    }

    @Test
    fun dragPointsAreKeptOnScreen() {
        val legs = drag(timed(Triple(-20f, 10f, 0L), Triple(500f, -5f, 50L), Triple(1200f, 2500f, 100L)), tail = 60)
        for (p in legs.flatMap { it.points }) assertTrue("$p", p.x in 0f..(w - 1f) && p.y in 0f..(h - 1f))
    }
    @Test
    fun aRestMidDragBecomesAStillLeg() {
        val legs = drag(timed(Triple(0f, 0f, 0L), Triple(10f, 0f, 16L), Triple(10f, 0f, 500L), Triple(30f, 0f, 516L)), tail = 60)
        assertEquals(
            listOf(
                Segment(listOf(Point(0f, 0f), Point(10f, 0f)), 16),
                Segment(listOf(Point(10f, 0f)), 484),
                Segment(listOf(Point(10f, 0f), Point(30f, 0f)), 16),
                Segment(listOf(Point(30f, 0f)), 60),
            ),
            legs,
        )
    }

    @Test
    fun aRestRightAfterTheLongPressLengthensIt() {
        val legs = drag(timed(Triple(5f, 5f, 0L), Triple(5f, 5f, 100L), Triple(20f, 5f, 116L)), hold = 600)
        assertEquals(listOf(Segment(listOf(Point(5f, 5f)), 700), Segment(listOf(Point(5f, 5f), Point(20f, 5f)), 16)), legs)
    }
}
