package com.opencursor.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.MotionEvent
import android.view.View
import com.opencursor.Defaults
import com.opencursor.inject.GestureGeometry.Point
import com.opencursor.input.EdgeSwipe
import com.opencursor.input.TriggerLayout
import kotlin.math.hypot

/**
 * Invisible strip on a screen edge (SPEC.md §5). Swiping into the screen past the activation
 * distance starts a cursor session, and the rest of that swipe drives the cursor.
 *
 * Every other touch (a tap, a long press, a scroll along the edge) isn't ours: it's recorded
 * and handed back to the app underneath once the finger lifts, so the strip doesn't leave a
 * dead zone over keyboard keys or buttons at the edge.
 */
@SuppressLint("ViewConstructor")
class TriggerZoneView(
    context: Context,
    val side: TriggerLayout.Side,
    /** Unit vector pointing from this strip into the screen. */
    private val inwardX: Float,
    private val inwardY: Float,
    private val listener: Listener,
) : View(context) {

    interface Listener {
        fun onTriggerActivated(side: TriggerLayout.Side, x: Float, y: Float)
        fun onTriggerDrag(x: Float, y: Float)
        fun onTriggerReleased(x: Float, y: Float)

        /** The system took the touch away mid-swipe; nothing should run. */
        fun onTriggerCancelled()

        /** A finished touch that wasn't a swipe inward, in screen pixels, to pass on to the app underneath. */
        fun onTriggerPassThrough(view: TriggerZoneView, points: List<Point>, durationMs: Long)
    }

    private val activationDistance = Overlays.dp(context, Defaults.ACTIVATION_DISTANCE_DP)
    private val sampleDistance = Overlays.dp(context, 1f)

    private enum class State { IDLE, WATCHING, CURSOR, PASSING_ON }

    private var state = State.IDLE
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private val points = mutableListOf<Point>()

    /**
     * With gesture navigation, the system's edge-swipe Back gesture would steal our swipe.
     * Excluding the strip hands those touches to us (Android caps this at 200 dp per edge).
     */
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.rawX
        val y = event.rawY
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                downTime = event.eventTime
                points.clear()
                points += Point(x, y)
                state = State.WATCHING
            }
            MotionEvent.ACTION_MOVE -> when (state) {
                State.WATCHING, State.PASSING_ON -> {
                    record(x, y)
                    if (state == State.WATCHING) {
                        when (EdgeSwipe.classify(x - downX, y - downY, inwardX, inwardY, activationDistance)) {
                            EdgeSwipe.Verdict.INWARD -> {
                                state = State.CURSOR
                                listener.onTriggerActivated(side, x, y)
                                listener.onTriggerDrag(x, y)
                            }
                            EdgeSwipe.Verdict.OTHER -> state = State.PASSING_ON
                            EdgeSwipe.Verdict.UNDECIDED -> Unit
                        }
                    }
                }
                State.CURSOR -> listener.onTriggerDrag(x, y)
                State.IDLE -> Unit
            }
            MotionEvent.ACTION_UP -> {
                when (state) {
                    State.CURSOR -> listener.onTriggerReleased(x, y)
                    State.WATCHING, State.PASSING_ON -> {
                        record(x, y)
                        listener.onTriggerPassThrough(this, points.toList(), event.eventTime - downTime)
                    }
                    State.IDLE -> Unit
                }
                state = State.IDLE
            }
            MotionEvent.ACTION_CANCEL -> {
                if (state == State.CURSOR) listener.onTriggerCancelled()
                state = State.IDLE
            }
        }
        return true
    }

    /** Keeps the path light: a new point only after the finger moves about 1 dp, up to a cap. */
    private fun record(x: Float, y: Float) {
        val last = points.lastOrNull()
        if (last != null && hypot(x - last.x, y - last.y) < sampleDistance) return
        if (points.size >= MAX_POINTS) points.removeAt(points.size - 1)
        points += Point(x, y)
    }

    private companion object {
        const val MAX_POINTS = 400
    }
}
