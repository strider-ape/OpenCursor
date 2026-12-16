package com.opencursor.inject

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewConfiguration
import com.opencursor.Defaults
import com.opencursor.inject.GestureGeometry.Point
import com.opencursor.inject.GestureGeometry.Stroke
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

    private fun Stroke.toAndroid(): GestureDescription.StrokeDescription {
        val path = Path().apply {
            moveTo(points[0].x, points[0].y)
            // A single point becomes a zero-length line: Android treats that as a touch that doesn't move.
            if (points.size == 1) lineTo(points[0].x, points[0].y)
            for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
        }
        return GestureDescription.StrokeDescription(path, startMs, durationMs)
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
    }
}
