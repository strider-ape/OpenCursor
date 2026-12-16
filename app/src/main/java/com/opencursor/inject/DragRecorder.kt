package com.opencursor.inject

import com.opencursor.inject.GestureGeometry.TimedPoint

/**
 * Records the cursor's path, with its timing, while the pad traces a drag. Android cancels
 * injected touches while a real finger is on the screen, so the drag is played back from
 * this record once the finger lifts.
 *
 * [fromLongPress]: the playback starts with a long press, to pick something up.
 */
class DragRecorder(x: Float, y: Float, private val startTime: Long, val fromLongPress: Boolean) {

    private val points = mutableListOf(TimedPoint(x, y, 0))

    /** The path so far, timed from the start of the drag. */
    val path: List<TimedPoint> get() = points.toList()

    /** Adds the cursor position at [time] (same clock as the start time). */
    fun add(x: Float, y: Float, time: Long) {
        val t = time - startTime
        if (t > MAX_MS) return
        val last = points.last()
        if (x == last.x && y == last.y) return
        // No moves arrive while the finger rests, so after a gap it only started moving again
        // just now: hold the last point until then, or the playback would creep through the pause.
        if (t - last.t > PAUSE_MS) points += TimedPoint(last.x, last.y, t - FRAME_MS)
        points += TimedPoint(x, y, t)
    }

    /**
     * How long the playback holds still before lifting, for a finger that lifted at [time]:
     * as long as it rested at the end, but at least long enough that the app sees no fling.
     */
    fun tailMs(time: Long): Long = (time - startTime - points.last().t).coerceIn(MIN_TAIL_MS, MAX_TAIL_MS)

    companion object {
        /** Longest drag recorded; the cursor still moves after that, but the drag stops there. */
        const val MAX_MS = 15_000L

        /** A gap between moves longer than this means the finger rested. */
        const val PAUSE_MS = 40L
        const val FRAME_MS = 16L

        /** Android stops measuring fling speed after 40 ms without movement. */
        const val MIN_TAIL_MS = 60L
        const val MAX_TAIL_MS = 400L
    }
}
