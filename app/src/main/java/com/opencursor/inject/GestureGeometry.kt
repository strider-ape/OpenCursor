package com.opencursor.inject

import kotlin.math.hypot

/**
 * Gesture shapes in screen pixels, before they become Android strokes. Kept free of
 * Android classes so the geometry can be unit-tested.
 *
 * Android throws if any point of a stroke is negative, which used to crash the app on
 * swipes and pinches near the top or left edge, so every gesture goes through [fitToScreen].
 */
object GestureGeometry {

    data class Point(val x: Float, val y: Float)

    /** One finger: its path, and when it starts and how long it takes, in milliseconds. */
    data class Stroke(val points: List<Point>, val startMs: Long, val durationMs: Long) {
        val length: Float get() = points.zipWithNext { a, b -> hypot(b.x - a.x, b.y - a.y) }.sum()
    }

    /** A touch that doesn't move. */
    fun press(x: Float, y: Float, durationMs: Long) = listOf(Stroke(listOf(Point(x, y)), 0, durationMs))

    /** A straight swipe from ([x], [y]) in the direction ([dx], [dy]), each -1, 0 or 1. */
    fun swipe(x: Float, y: Float, dx: Int, dy: Int, lengthPx: Float, durationMs: Long) =
        listOf(Stroke(listOf(Point(x, y), Point(x + dx * lengthPx, y + dy * lengthPx)), 0, durationMs))

    /**
     * Two fingers on a diagonal through ([x], [y]) (SPEC.md §8): they slide together for a
     * pinch in, apart for a pinch out. The inner offset is the outer one ÷ 8 (in) or ÷ 5 (out).
     */
    fun pinch(x: Float, y: Float, outerPx: Float, zoomIn: Boolean, durationMs: Long): List<Stroke> {
        val inner = outerPx / if (zoomIn) 8f else 5f
        val (from, to) = if (zoomIn) outerPx to inner else inner to outerPx
        fun finger(sign: Float) = Stroke(
            listOf(Point(x + sign * from, y + sign * from), Point(x + sign * to, y + sign * to)),
            0,
            durationMs,
        )
        return listOf(finger(-1f), finger(1f))
    }

    /**
     * Slides the whole gesture inward until it lies on a [width] × [height] screen, keeping
     * its shape: a swipe or pinch near an edge still covers its full distance, just a little
     * further in. A gesture larger than the screen is also clamped point by point.
     */
    fun fitToScreen(strokes: List<Stroke>, width: Int, height: Int): List<Stroke> {
        val points = strokes.flatMap { it.points }
        if (points.isEmpty()) return strokes
        val maxX = (width - 1).coerceAtLeast(0).toFloat()
        val maxY = (height - 1).coerceAtLeast(0).toFloat()
        val shiftX = shiftInto(points.minOf { it.x }, points.maxOf { it.x }, maxX)
        val shiftY = shiftInto(points.minOf { it.y }, points.maxOf { it.y }, maxY)
        return strokes.map { stroke ->
            stroke.copy(
                points = stroke.points.map {
                    Point((it.x + shiftX).coerceIn(0f, maxX), (it.y + shiftY).coerceIn(0f, maxY))
                },
            )
        }
    }

    /** How far to move the span [lo]..[hi] so it lies within 0..[max]. */
    private fun shiftInto(lo: Float, hi: Float, max: Float): Float = when {
        lo < 0f || hi - lo > max -> -lo
        hi > max -> max - hi
        else -> 0f
    }
}
