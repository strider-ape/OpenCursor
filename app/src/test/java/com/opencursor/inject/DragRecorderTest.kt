package com.opencursor.inject

import com.opencursor.inject.GestureGeometry.TimedPoint
import org.junit.Assert.assertEquals
import org.junit.Test

class DragRecorderTest {

    @Test
    fun recordsTimesFromTheStart() {
        val r = DragRecorder(10f, 20f, startTime = 1000, fromLongPress = false)
        r.add(15f, 20f, 1016)
        r.add(20f, 20f, 1032)
        assertEquals(listOf(TimedPoint(10f, 20f, 0), TimedPoint(15f, 20f, 16), TimedPoint(20f, 20f, 32)), r.path)
    }

    @Test
    fun aRestHoldsStillUntilTheFingerMovesAgain() {
        val r = DragRecorder(10f, 20f, startTime = 0, fromLongPress = false)
        r.add(15f, 20f, 16)
        r.add(40f, 20f, 516) // rested about half a second, then moved on
        assertEquals(listOf(TimedPoint(10f, 20f, 0), TimedPoint(15f, 20f, 16), TimedPoint(15f, 20f, 500), TimedPoint(40f, 20f, 516)), r.path)
    }

    @Test
    fun ignoresMovesThatDontMoveTheCursor() {
        val r = DragRecorder(10f, 20f, startTime = 0, fromLongPress = false)
        r.add(10f, 20f, 16)
        assertEquals(1, r.path.size)
    }

    @Test
    fun stopsRecordingAfterTheLongestDrag() {
        val r = DragRecorder(10f, 20f, startTime = 0, fromLongPress = false)
        r.add(11f, 20f, DragRecorder.MAX_MS + 1)
        assertEquals(1, r.path.size)
    }

    @Test
    fun tailCoversTheRestButStaysBetweenItsLimits() {
        val r = DragRecorder(10f, 20f, startTime = 0, fromLongPress = false)
        r.add(30f, 20f, 100)
        assertEquals(DragRecorder.MIN_TAIL_MS, r.tailMs(110)) // still moving when it lifted
        assertEquals(200L, r.tailMs(300))
        assertEquals(DragRecorder.MAX_TAIL_MS, r.tailMs(5000))
    }
}
