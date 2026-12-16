package com.opencursor.inject

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.ViewConfiguration
import com.opencursor.Defaults
import com.opencursor.inject.GestureGeometry.Point
import com.opencursor.inject.GestureGeometry.Segment
import com.opencursor.inject.GestureGeometry.Stroke
import com.opencursor.inject.GestureGeometry.TimedPoint
import com.opencursor.overlay.Overlays

/**
 * Performs taps, swipes and pinches by injecting gestures (SPEC.md §8).
 *
 * Android cancels an injected gesture as soon as a real finger touches the screen, and
 * starting one cancels the user's own touch. So callers inject only once the finger has
 * lifted; a gesture that starts while the user is still touching won't survive.
 */
class GestureInjector(private val service: AccessibilityService) {

    private val handler = Handler(Looper.getMainLooper())

    /** A single short touch at ([x], [y]). Negative coordinates mean "nowhere": nothing happens. */
    fun tap(x: Float, y: Float, onDone: () -> Unit = {}) =
        at(x, y, onDone) { GestureGeometry.press(x, y, Defaults.TAP_DURATION_MS) }

    /** A touch held for 1.5 × the system long-press timeout. */
    fun longTap(x: Float, y: Float, onDone: () -> Unit = {}) =
        at(x, y, onDone) { GestureGeometry.press(x, y, longTapDurationMs()) }

    /** Two taps 50 ms apart (SPEC.md §8). */
    fun doubleTap(x: Float, y: Float, onDone: () -> Unit = {}) =
        tap(x, y) { handler.postDelayed({ tap(x, y, onDone) }, DOUBLE_TAP_GAP_MS) }

    /** A straight swipe from ([x], [y]): 35 dp × 2 (medium) long, 80 ms (SPEC.md §8). */
    fun swipe(x: Float, y: Float, dx: Int, dy: Int, onDone: () -> Unit = {}) =
        at(x, y, onDone) { GestureGeometry.swipe(x, y, dx, dy, dp(SWIPE_LENGTH_DP), Defaults.SWIPE_DURATION_MS) }

    /** Two diagonal strokes around ([x], [y]); medium: 100 dp outer, 500 ms (SPEC.md §8). */
    fun pinch(x: Float, y: Float, zoomIn: Boolean, onDone: () -> Unit = {}) =
        at(x, y, onDone) { GestureGeometry.pinch(x, y, dp(PINCH_OUTER_DP), zoomIn, Defaults.PINCH_DURATION_MS) }

    /**
     * Plays back a touch the user made on one of our own windows, so it reaches the app
     * underneath: one finger along [points] over [durationMs].
     */
    fun replay(points: List<Point>, durationMs: Long, onDone: () -> Unit = {}) {
        if (points.isEmpty()) return onDone()
        perform(listOf(Stroke(points, 0, durationMs.coerceIn(Defaults.TAP_DURATION_MS, MAX_REPLAY_MS))), onDone)
    }

    /**
     * Plays back a recorded drag as one unbroken touch along [path], keeping its timing.
     * [longPressFirst] holds still at the start for a long press first; [tailMs] holds still
     * at the end before lifting.
     *
     * A stroke moves at an even speed, so the drag is sent as a chain of legs, each continuing
     * the last one's stroke. Moving legs are sent together: Android queues each behind the one
     * before. But Android sends no events while a finger holds still and starts each leg right
     * after the last event it sent, so a leg after a still one is sent only once the still time
     * is over; a still leg in the middle isn't sent at all (Android refuses a leg with no
     * events). [onDone] runs once, when the touch lifts or anything cancels it.
     */
    fun drag(path: List<TimedPoint>, longPressFirst: Boolean, tailMs: Long, onDone: () -> Unit = {}) {
        val screen = Overlays.screenSize(service)
        val hold = if (longPressFirst) longTapDurationMs() else 0L
        val segments = GestureGeometry.dragSegments(path, hold, tailMs, screen.x, screen.y, DRAG_SEGMENT_MS)
        if (segments.isEmpty()) return onDone()
        // The first leg puts the finger down and the last one lifts it; the rest are sent only if they move.
        val sent = segments.indices.filter { it == 0 || it == segments.lastIndex || segments[it].points.size > 1 }
        val gestures = try {
            var stroke: GestureDescription.StrokeDescription? = null
            sent.associateWith { i ->
                val segment = segments[i]
                val more = i != segments.lastIndex
                val next = stroke?.continueStroke(segment.toPath(), 0, segment.durationMs, more)
                    ?: GestureDescription.StrokeDescription(segment.toPath(), 0, segment.durationMs, more)
                stroke = next
                GestureDescription.Builder().addStroke(next).build()
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Skipped a drag Android refused", e)
            return onDone()
        }
        val token = Any()
        var finished = false
        val finish = {
            if (!finished) {
                finished = true
                handler.removeCallbacksAndMessages(token)
                onDone()
            }
        }
        val start = SystemClock.uptimeMillis()
        var elapsed = 0L
        var sendAt = 0L
        for ((i, segment) in segments.withIndex()) {
            val gesture = gestures[i]
            if (gesture != null) {
                val last = i == segments.lastIndex
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (last) finish()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        Log.d(TAG, "Drag cancelled (a real touch or another gesture interrupted it)")
                        finish()
                    }
                }
                handler.postAtTime({
                    val ok = try {
                        service.dispatchGesture(gesture, callback, null)
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "Couldn't dispatch a drag", e)
                        false
                    }
                    if (!ok) finish()
                }, token, start + sendAt)
            }
            elapsed += segment.durationMs
            if (segment.points.size == 1) sendAt = elapsed
        }
    }

    private inline fun at(x: Float, y: Float, noinline onDone: () -> Unit, strokes: () -> List<Stroke>) {
        if (x < 0 || y < 0) return onDone()
        perform(strokes(), onDone)
    }

    private fun perform(strokes: List<Stroke>, onDone: () -> Unit) {
        val screen = Overlays.screenSize(service)
        val gesture = try {
            GestureDescription.Builder().apply {
                GestureGeometry.fitToScreen(strokes, screen.x, screen.y).forEach { addStroke(it.toAndroid()) }
            }.build()
        } catch (e: IllegalArgumentException) {
            // Fitting should make this impossible; never let a bad gesture take the service down.
            Log.w(TAG, "Skipped a gesture Android refused", e)
            return onDone()
        }
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = onDone()
            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Gesture cancelled (a real touch or another gesture interrupted it)")
                onDone()
            }
        }
        val sent = try {
            service.dispatchGesture(gesture, callback, null)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Couldn't dispatch a gesture", e)
            false
        }
        if (!sent) onDone()
    }

    private fun Stroke.toAndroid() = GestureDescription.StrokeDescription(pathThrough(points), startMs, durationMs)

    private fun Segment.toPath() = pathThrough(points)

    private fun pathThrough(points: List<Point>) = Path().apply {
        moveTo(points[0].x, points[0].y)
        // A single point becomes a zero-length line: Android treats that as a touch that doesn't move.
        if (points.size == 1) lineTo(points[0].x, points[0].y)
        for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
    }

    private fun longTapDurationMs() =
        (ViewConfiguration.getLongPressTimeout() * Defaults.LONG_TAP_TIMEOUT_FACTOR).toLong()

    private fun dp(v: Float) = v * service.resources.displayMetrics.density

    private companion object {
        const val TAG = "OpenCursor"
        const val DOUBLE_TAP_GAP_MS = 50L
        const val SWIPE_LENGTH_DP = 70f
        const val PINCH_OUTER_DP = 100f

        /** Longest touch we play back; anything longer is sped up to fit. */
        const val MAX_REPLAY_MS = 5_000L

        /** Shortest leg of a played-back drag: about three frames, enough to keep its changes of speed. */
        const val DRAG_SEGMENT_MS = 48L
    }
}
