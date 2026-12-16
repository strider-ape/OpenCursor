package com.opencursor.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.view.View
import com.opencursor.Defaults
import com.opencursor.input.EdgeActionResolver
import kotlin.math.hypot

/**
 * The full-screen, untouchable layer. It never moves; the cursor is drawn at a position
 * in screen coordinates, offset by where this window actually sits on screen.
 *
 * It hides itself whenever there is nothing to draw, so the system doesn't have to compose
 * an empty full-screen layer over every app all day.
 */
class CanvasView(context: Context) : View(context) {

    /** Cursor diameter in pixels, kept current by the engine. */
    var cursorSizePx = Overlays.dp(context, Defaults.CURSOR_SIZE_DP)
        set(value) {
            field = value
            invalidate()
        }
    private val dotRadius = Overlays.dp(context, Defaults.CURSOR_TIP_DP) / 2f
    private val rippleMaxRadius = Overlays.dp(context, Defaults.RIPPLE_SIZE_DP) / 2f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Defaults.CURSOR_FILL_COLOR
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Overlays.dp(context, Defaults.CURSOR_STROKE_DP)
        color = Defaults.CURSOR_STROKE_COLOR
        setShadowLayer(4f, 0f, 0f, 0x66000000)
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Defaults.CURSOR_DOT_COLOR
        setShadowLayer(3f, 0f, 0f, 0x66000000)
    }
    private val ripple = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edgeBar = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Defaults.EDGE_COLOR
        alpha = (Defaults.EDGE_OPACITY * 255).toInt()
    }
    private val edgeLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Defaults.EDGE_COLOR
        textSize = Overlays.dp(context, 14f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        setShadowLayer(4f, 0f, 0f, 0xAA000000.toInt())
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Overlays.dp(context, 4f)
        strokeCap = Paint.Cap.ROUND
        color = Defaults.EDGE_COLOR
        // Round caps on near-zero dashes draw a dotted line.
        pathEffect = DashPathEffect(floatArrayOf(0.1f, Overlays.dp(context, 9f)), 0f)
    }
    private val trailStartPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Overlays.dp(context, 3f)
        color = Defaults.EDGE_COLOR
    }
    private val trailStartRadius = Overlays.dp(context, 7f)
    private val trailStep = Overlays.dp(context, 1f)

    /** A drag being traced, in screen coordinates; empty when there is none. */
    private val trail = Path()
    private var trailVisible = false
    private var trailStartX = 0f
    private var trailStartY = 0f
    private var trailEndX = 0f
    private var trailEndY = 0f
    private val barThickness = Overlays.dp(context, Defaults.EDGE_BAR_DP)
    private val labelInset = Overlays.dp(context, 28f)
    private var edgeHit: EdgeActionResolver.Hit? = null

    private val previewPainter = PreviewPainter(context)

    /** Temporary settings-slider preview; null when none. */
    var preview: PreviewScene? = null
        set(value) {
            field = value
            changed()
        }

    private val volumeSlider = VolumeSlider(context)

    /** Volume level (0..1) while the edge volume bar is active; null hides it. */
    var volumeLevel: Float? = null
        set(value) {
            field = value
            changed()
        }

    /** Open tracker actions pie, drawn above the cursor; null when closed. */
    var pie: PieMenu? = null
        set(value) {
            field = value
            changed()
        }
    private val piePaints = PieMenu.Paints(
        outer = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Defaults.PIE_OUTSIDE_COLOR },
        inner = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Defaults.PIE_INSIDE_COLOR },
        selected = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Defaults.EDGE_COLOR; alpha = 170 },
        label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = Overlays.dp(context, 13f)
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        },
    )

    /** Display size in pixels, kept current by the engine. */
    var screenWidth = 0
    var screenHeight = 0

    private val location = IntArray(2)
    private var cursorVisible = false
    private var cursorX = 0f
    private var cursorY = 0f

    private var rippleX = 0f
    private var rippleY = 0f
    private var rippleProgress = -1f
    private var rippleAnimator: ValueAnimator? = null

    init {
        // Shadow layers on shapes need software rendering before Android 9. Since then the GPU
        // draws them, which matters here: in software, every cursor move repainted a full-screen
        // bitmap on the CPU and uploaded it again.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) setLayerType(LAYER_TYPE_SOFTWARE, null)
        visibility = INVISIBLE
    }

    fun showCursor(x: Float, y: Float) {
        cursorVisible = true
        cursorX = x
        cursorY = y
        changed()
    }

    fun hideCursor() {
        cursorVisible = false
        changed()
    }

    /** Redraws, and shows or hides the window depending on whether anything is left to draw. */
    private fun changed() {
        val busy = cursorVisible || preview != null || edgeHit != null || volumeLevel != null ||
            pie != null || rippleAnimator != null || trailVisible
        val wanted = if (busy) VISIBLE else INVISIBLE
        if (visibility != wanted) visibility = wanted
        invalidate()
    }

    /** Starts the dotted line that shows a drag being traced from ([x], [y]). */
    fun startTrail(x: Float, y: Float) {
        trail.rewind()
        trail.moveTo(x, y)
        trailStartX = x
        trailStartY = y
        trailEndX = x
        trailEndY = y
        trailVisible = true
        changed()
    }

    fun extendTrail(x: Float, y: Float) {
        if (!trailVisible || hypot(x - trailEndX, y - trailEndY) < trailStep) return
        trail.lineTo(x, y)
        trailEndX = x
        trailEndY = y
        invalidate()
    }

    fun clearTrail() {
        if (!trailVisible) return
        trailVisible = false
        trail.rewind()
        changed()
    }

    /** Highlights the selected edge segment and names its action; null clears it. */
    fun showEdge(hit: EdgeActionResolver.Hit?) {
        if (hit == edgeHit) return
        edgeHit = hit
        changed()
    }

    /** Expanding, fading circle at a tap point (SPEC.md §10 click feedback). */
    fun playRipple(x: Float, y: Float) {
        rippleX = x
        rippleY = y
        rippleAnimator?.cancel()
        rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = Defaults.RIPPLE_DURATION_MS
            addUpdateListener {
                rippleProgress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (rippleAnimator !== animation) return
                    rippleAnimator = null
                    rippleProgress = -1f
                    changed()
                }
            })
            start()
        }
        changed()
    }

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(location)
        val ox = location[0].toFloat()
        val oy = location[1].toFloat()

        if (rippleProgress in 0f..<1f) {
            ripple.color = Defaults.RIPPLE_COLOR
            ripple.alpha = ((1f - rippleProgress) * 160).toInt()
            canvas.drawCircle(rippleX - ox, rippleY - oy, rippleMaxRadius * rippleProgress, ripple)
        }

        preview?.let { previewPainter.draw(canvas, it, ox, oy, screenWidth, screenHeight) }
        edgeHit?.let { drawEdge(canvas, it, ox, oy) }
        volumeLevel?.let { volumeSlider.draw(canvas, it, screenWidth / 2f - ox, screenHeight * 0.08f - oy, screenWidth) }

        if (trailVisible) {
            canvas.save()
            canvas.translate(-ox, -oy)
            canvas.drawPath(trail, trailPaint)
            canvas.drawCircle(trailStartX, trailStartY, trailStartRadius, trailStartPaint)
            canvas.restore()
        }

        if (!cursorVisible) return
        val cx = cursorX - ox
        val cy = cursorY - oy
        canvas.drawCircle(cx, cy, cursorSizePx / 2f, fill)
        canvas.drawCircle(cx, cy, cursorSizePx / 2f, stroke)
        canvas.drawCircle(cx, cy, dotRadius, dot)
        pie?.draw(canvas, ox, oy, piePaints)
    }

    private fun drawEdge(canvas: Canvas, hit: EdgeActionResolver.Hit, ox: Float, oy: Float) {
        val w = screenWidth.toFloat()
        val h = screenHeight.toFloat()
        val vertical = hit.edge == EdgeActionResolver.Edge.LEFT || hit.edge == EdgeActionResolver.Edge.RIGHT
        val segment = (if (vertical) h else w) / hit.segmentCount
        val start = segment * hit.segment
        val end = start + segment
        val bar = when (hit.edge) {
            EdgeActionResolver.Edge.LEFT -> RectF(0f, start, barThickness, end)
            EdgeActionResolver.Edge.RIGHT -> RectF(w - barThickness, start, w, end)
            EdgeActionResolver.Edge.TOP -> RectF(start, 0f, end, barThickness)
            EdgeActionResolver.Edge.BOTTOM -> RectF(start, h - barThickness, end, h)
        }
        bar.offset(-ox, -oy)
        canvas.drawRect(bar, edgeBar)

        val label = hit.action.name.replace('_', ' ')
        val (lx, ly) = when (hit.edge) {
            EdgeActionResolver.Edge.LEFT -> labelInset * 2 to bar.centerY()
            EdgeActionResolver.Edge.RIGHT -> bar.left - labelInset * 2 to bar.centerY()
            EdgeActionResolver.Edge.TOP -> bar.centerX() to bar.bottom + labelInset * 2
            EdgeActionResolver.Edge.BOTTOM -> bar.centerX() to bar.top - labelInset
        }
        canvas.drawText(label, lx, ly, edgeLabel)
    }
}
