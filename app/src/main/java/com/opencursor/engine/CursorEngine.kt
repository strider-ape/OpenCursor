package com.opencursor.engine

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.RectF
import android.graphics.Point
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.opencursor.Defaults
import com.opencursor.actions.Action
import com.opencursor.feedback.Haptics
import com.opencursor.inject.DragRecorder
import com.opencursor.inject.GestureGeometry
import com.opencursor.inject.GestureInjector
import com.opencursor.input.CursorMapper
import com.opencursor.input.EdgeActionResolver
import com.opencursor.input.TriggerLayout
import com.opencursor.overlay.CanvasView
import com.opencursor.overlay.Overlays
import com.opencursor.overlay.PieMenu
import com.opencursor.overlay.PreviewScene
import com.opencursor.overlay.TrackerView
import com.opencursor.overlay.TriggerZoneView
import com.opencursor.settings.Settings
import kotlin.math.hypot

/**
 * Owns the overlays and runs a cursor session:
 * swipe in from the edge -> tracker + cursor appear -> move the tracker to aim ->
 * tap the tracker to tap at the cursor -> hides after a short idle time.
 */
class CursorEngine(private val service: AccessibilityService) :
    TriggerZoneView.Listener, TrackerView.Listener {

    private val wm = service.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val injector = GestureInjector(service)

    private val settings = Settings(service)
    private var trackerSize = 0

    private var canvas: CanvasView? = null
    /** Trigger strips on screen, with their window parameters (needed to make one untouchable). */
    private val triggers = mutableMapOf<TriggerZoneView, WindowManager.LayoutParams>()

    /** Touches still being played back through each strip; it turns touchable again when its count is zero. */
    private val passThroughs = mutableMapOf<TriggerZoneView, Int>()
    private val zones = mutableMapOf<TriggerLayout.Side, TriggerLayout.Zone>()
    private var tracker: TrackerView? = null
    private var trackerParams: WindowManager.LayoutParams? = null
    private var mapper: CursorMapper? = null
    private var screen = Point()
    private var densityDpi = 0
    private val haptics = Haptics(service)
    private var edgeResolver: EdgeActionResolver? = null

    /** Edge action currently highlighted; it fires after a short hold or on release. */
    private var armedEdge: EdgeActionResolver.Hit? = null

    /** Active while an edge volume bar is being slid. */
    private var volumeBar: VolumeBar? = null

    /** True while one of our own gestures is being injected. */
    private var injecting = false

    /** Set while the pad traces a drag; it's played back when the finger lifts. */
    private var drag: DragRecorder? = null

    private val hideRunnable = Runnable { endSession() }
    private val clearPreviewRunnable = Runnable { canvas?.preview = null }
    private val fireEdgeRunnable = Runnable { fireEdgeAction() }

    /** Held as a field: SharedPreferences only keeps weak references to listeners. */
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        // An import writes dozens of values at once; rebuild once after they settle.
        handler.removeCallbacks(applySettingsRunnable)
        handler.postDelayed(applySettingsRunnable, SETTINGS_SETTLE_MS)
    }
    private val applySettingsRunnable = Runnable { if (canvas != null) applySettings() }

    fun start() {
        val view = CanvasView(service)
        if (!addWindow(view, Overlays.canvasParams())) return
        canvas = view
        applySettings()
        settings.prefs.registerOnSharedPreferenceChangeListener(settingsListener)
        LivePreview.sink = { p -> handler.post { showPreview(p) } }
        ContextCompat.registerReceiver(
            service,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    /** Triggers only exist while the screen is on and unlocked (SPEC.md §4 states). */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> userPresent = false
                Intent.ACTION_USER_PRESENT -> userPresent = true
            }
            if (canvas != null) applySettings()
        }
    }

    /**
     * Set by the unlock broadcast. It can arrive while the unlock animation still reports
     * the keyguard as locked, so it is trusted on its own; cleared when the screen turns off.
     */
    private var userPresent = !service.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun screenUsable(): Boolean {
        val power = service.getSystemService(PowerManager::class.java)
        val keyguard = service.getSystemService(KeyguardManager::class.java)
        return power.isInteractive && (userPresent || !keyguard.isKeyguardLocked)
    }

    /**
     * Self-heal, called on every window change: if the triggers should be showing but
     * aren't (say an unlock signal was missed), put them back.
     */
    fun onWindowChanged() {
        if (canvas == null || triggers.isNotEmpty()) return
        if (!settings.leftTrigger && !settings.rightTrigger) return
        if (!screenUsable()) return
        updateScreen()
        addTriggers()
    }

    /** Rebuilds everything that depends on settings or screen size. */
    private fun applySettings() {
        endSession()
        removeTriggers()
        updateScreen()
        canvas?.cursorSizePx = Overlays.dp(service, settings.cursorSizeDp)
        if (screenUsable()) addTriggers()
    }

    private fun updateScreen() {
        screen = Overlays.screenSize(service)
        densityDpi = service.resources.configuration.densityDpi
        canvas?.screenWidth = screen.x
        canvas?.screenHeight = screen.y
        edgeResolver = if (settings.edgeActionsEnabled) {
            EdgeActionResolver(settings.edgeBindings(), Overlays.dp(service, settings.edgeThresholdDp), screen.x, screen.y)
        } else {
            null
        }
    }

    fun stop() {
        try {
            service.unregisterReceiver(screenReceiver)
        } catch (_: IllegalArgumentException) {
        }
        settings.prefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
        LivePreview.sink = null
        handler.removeCallbacks(clearPreviewRunnable)
        handler.removeCallbacks(applySettingsRunnable)
        endSession()
        removeTriggers()
        removeView(canvas)
        canvas = null
    }

    /**
     * Rotation, display size or density changed: rebuild the edge triggers for the new screen.
     * Other configuration changes (dark mode, language) leave a running session alone.
     */
    fun onScreenChanged() {
        if (Overlays.screenSize(service) == screen && service.resources.configuration.densityDpi == densityDpi) return
        applySettings()
    }

    /** Trigger strips plus their thumb and cursor areas, from the simple-mode levels (SPEC.md §5–6). */
    private fun addTriggers() {
        val portrait = screen.x < screen.y
        val sides = buildList {
            if (settings.leftTrigger) add(TriggerLayout.Side.LEFT)
            if (settings.rightTrigger) add(TriggerLayout.Side.RIGHT)
        }
        val layout = TriggerLayout.zones(
            sides = sides,
            width = screen.x,
            height = screen.y,
            levels = (if (portrait) settings.portrait else settings.landscape).toLayout(),
            triggerThickness = Overlays.dp(service, settings.triggerWidthDp).toInt().toFloat(),
            dp200 = Overlays.dp(service, 200f),
        )
        for (zone in layout) {
            zones[zone.side] = zone
            val t = zone.trigger
            val params = Overlays.triggerParams(t.width.toInt(), t.height.toInt(), t.left.toInt(), t.top.toInt())
            val view = TriggerZoneView(service, zone.side, zone.inwardX, zone.inwardY, this)
            if (addWindow(view, params)) triggers[view] = params
        }
    }

    private fun removeTriggers() {
        triggers.keys.forEach(::removeView)
        triggers.clear()
        passThroughs.clear()
        zones.clear()
    }

    // --- Session

    private fun startSession(side: TriggerLayout.Side, x: Float, y: Float) {
        handler.removeCallbacks(hideRunnable)
        val zone = zones[side] ?: return
        mapper = CursorMapper(zone.move.toRectF(), zone.cursor.toRectF(), screen.x, screen.y)
        if (tracker == null) {
            trackerSize = Overlays.dp(service, settings.trackerSizeDp).toInt()
            val params = Overlays.trackerParams(trackerSize)
            val view = TrackerView(service, this).apply {
                doubleTapEnabled = settings.doubleTapAction != Action.NOTHING
                longTapMs = settings.longTapMs.toLong()
                holdToDrag = settings.holdToDrag
            }
            if (!addWindow(view, params)) {
                mapper = null
                return
            }
            tracker = view
            trackerParams = params
        }
        moveTo(x, y)
    }

    private fun moveTo(x: Float, y: Float) {
        val view = tracker ?: return
        val params = trackerParams ?: return
        val cx = x.coerceIn(0f, screen.x.toFloat())
        val cy = y.coerceIn(0f, screen.y.toFloat())
        view.centerX = cx
        view.centerY = cy
        params.x = (cx - trackerSize / 2f).toInt()
        params.y = (cy - trackerSize / 2f).toInt()
        wm.updateViewLayout(view, params)

        val m = mapper ?: return
        val cursor = m.map(cx, cy)
        volumeBar?.let {
            it.update(cursor.x)
            canvas?.volumeLevel = it.fraction
            return
        }
        canvas?.showCursor(cursor.x, cursor.y)
        drag?.let {
            // A drag only traces a path: pushing past an edge mid-drag runs no edge action.
            it.add(cursor.x, cursor.y, SystemClock.uptimeMillis())
            canvas?.extendTrail(cursor.x, cursor.y)
            return
        }
        updateEdge(edgeResolver?.resolve(m.unclamped))
    }

    private fun updateEdge(hit: EdgeActionResolver.Hit?) {
        if (hit?.action == Action.VOLUME_BAR) {
            startVolumeBar()
            return
        }
        if (hit == armedEdge) return
        handler.removeCallbacks(fireEdgeRunnable)
        armedEdge = hit
        canvas?.showEdge(hit)
        if (hit != null) {
            vibrate()
            // A gesture can't be injected while the finger is still down (Android would cancel
            // it), so gesture edge actions wait for the release instead of the hold timer.
            if (!hit.action.isGesture) handler.postDelayed(fireEdgeRunnable, settings.edgeDelayMs.toLong())
        }
    }

    /** Runs the highlighted edge action at the cursor; reads the cursor before the session ends and clears it. */
    private fun fireEdgeAction() {
        val hit = armedEdge ?: return
        val c = mapper?.cursor
        val x = c?.x ?: -1f
        val y = c?.y ?: -1f
        endSession()
        hit.action.perform(service, x, y)
    }

    /** Edge "volume bar": the cursor turns into a slider until the finger lifts. */
    private fun startVolumeBar() {
        val x = mapper?.cursor?.x ?: return
        handler.removeCallbacks(fireEdgeRunnable)
        armedEdge = null
        canvas?.showEdge(null)
        canvas?.hideCursor()
        volumeBar = VolumeBar(service, x, screen.x).also { canvas?.volumeLevel = it.fraction }
        vibrate()
    }

    /** Finger lifted after dragging: run a highlighted edge action, otherwise start the idle timer. */
    private fun onDragFinished() {
        if (volumeBar != null) endSession() else if (armedEdge != null) fireEdgeAction() else scheduleHide()
    }

    /** The system took the touch away (a system gesture, say): disarm what it lit up and run nothing. */
    private fun abandonTouch() {
        handler.removeCallbacks(fireEdgeRunnable)
        armedEdge = null
        canvas?.showEdge(null)
        canvas?.pie = null
        drag = null
        canvas?.clearTrail()
        if (volumeBar != null) endSession() else scheduleHide()
    }

    private fun endSession() {
        volumeBar = null
        canvas?.volumeLevel = null
        handler.removeCallbacks(hideRunnable)
        handler.removeCallbacks(fireEdgeRunnable)
        armedEdge = null
        canvas?.showEdge(null)
        removeView(tracker)
        tracker = null
        trackerParams = null
        mapper = null
        drag = null
        canvas?.clearTrail()
        canvas?.pie = null
        canvas?.hideCursor()
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, settings.hideTimeoutMs.toLong())
    }

    /** Injects a gesture at the cursor with the tracker made untouchable so it can't catch it. */
    private fun actAtCursor(longTap: Boolean) {
        val cursor = mapper?.cursor ?: return
        val x = cursor.x
        val y = cursor.y
        injecting = true
        setTrackerTouchable(false)
        if (settings.rippleOnClick) canvas?.playRipple(x, y)
        val done = {
            setTrackerTouchable(true)
            handler.postDelayed({ injecting = false }, 50)
            scheduleHide()
        }
        if (longTap) injector.longTap(x, y, done) else injector.tap(x, y, done)
    }

    private fun setTrackerTouchable(touchable: Boolean) {
        setTouchable(tracker ?: return, trackerParams ?: return, touchable)
    }

    /** Lets touches through one of our windows (or stops them again), so an injected touch reaches the app below. */
    private fun setTouchable(view: View, params: WindowManager.LayoutParams, touchable: Boolean) {
        val flags = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (flags == params.flags) return
        params.flags = flags
        try {
            wm.updateViewLayout(view, params)
        } catch (_: IllegalArgumentException) {
            // The window was removed in the meantime (the triggers were rebuilt).
        }
    }

    private fun vibrate() {
        if (settings.vibrateOnCursorAction) haptics.tick()
    }

    private fun TriggerLayout.Box.toRectF() = RectF(left, top, right, bottom)

    /** Draws what a settings slider means, then fades it out shortly after the last change. */
    private fun showPreview(p: Preview) {
        val c = canvas ?: return
        c.preview = when (p) {
            is Preview.Layout -> {
                if ((screen.x < screen.y) != p.portrait) {
                    PreviewScene.Note("Turn the phone to ${if (p.portrait) "portrait" else "landscape"} to preview this")
                } else {
                    val sides = buildList {
                        if (p.left) add(TriggerLayout.Side.LEFT)
                        if (p.right) add(TriggerLayout.Side.RIGHT)
                    }
                    PreviewScene.Layout(
                        TriggerLayout.zones(
                            sides, screen.x, screen.y, p.levels,
                            Overlays.dp(service, p.thicknessDp).toInt().toFloat(), Overlays.dp(service, 200f),
                        ),
                    )
                }
            }
            is Preview.CursorSize -> PreviewScene.Cursor(Overlays.dp(service, p.dp))
            is Preview.PadSize -> PreviewScene.Pad(Overlays.dp(service, p.dp))
            is Preview.EdgePush -> PreviewScene.EdgePush(Overlays.dp(service, p.dp))
        }
        handler.removeCallbacks(clearPreviewRunnable)
        handler.postDelayed(clearPreviewRunnable, PREVIEW_LINGER_MS)
    }

    /**
     * Adds an overlay window, or reports false when Android refuses it. That happens when the
     * system has just withdrawn the service's window token (the service is being switched off
     * or the app updated) while a strip still delivers a touch; it used to crash the app.
     */
    private fun addWindow(view: View, params: WindowManager.LayoutParams): Boolean = try {
        wm.addView(view, params)
        true
    } catch (e: WindowManager.BadTokenException) {
        false
    } catch (e: IllegalStateException) {
        false
    }

    /**
     * Always asks the window manager to drop the view: a window added just before the
     * screen locked may not report attached yet, and skipping it left an orphaned pad.
     */
    private fun removeView(view: View?) {
        if (view == null) return
        try {
            wm.removeViewImmediate(view)
        } catch (_: IllegalArgumentException) {
            // Never added, or already gone.
        }
    }

    // --- Trigger zone

    override fun onTriggerActivated(side: TriggerLayout.Side, x: Float, y: Float) = startSession(side, x, y)

    override fun onTriggerDrag(x: Float, y: Float) = moveTo(x, y)

    override fun onTriggerReleased(x: Float, y: Float) = onDragFinished()

    override fun onTriggerCancelled() = abandonTouch()

    /**
     * A touch on a strip that wasn't a swipe inward belongs to the app underneath: make the strip
     * untouchable for a moment and play the touch back there. A quick tap is played back as one
     * short tap, so it lands before the user's next touch; longer presses and swipes keep their
     * timing, so a long press on a keyboard key still gets its accents.
     */
    override fun onTriggerPassThrough(view: TriggerZoneView, points: List<GestureGeometry.Point>, durationMs: Long) {
        val params = triggers[view] ?: return
        val start = points.firstOrNull() ?: return
        val slop = Overlays.dp(service, Defaults.CLICK_DISTANCE_DP)
        val stationary = points.all { hypot(it.x - start.x, it.y - start.y) < slop }
        val path = if (stationary) listOf(start) else points
        val duration = if (stationary && durationMs < ViewConfiguration.getLongPressTimeout()) Defaults.TAP_DURATION_MS else durationMs
        // Quick typing can overlap two playbacks: the strip stays untouchable until the last one
        // is done, or a played-back touch could land on the strip itself.
        passThroughs[view] = (passThroughs[view] ?: 0) + 1
        setTouchable(view, params, false)
        var finished = false
        val finish = Runnable {
            if (finished) return@Runnable
            finished = true
            val left = (passThroughs[view] ?: 1) - 1
            if (left > 0) {
                passThroughs[view] = left
            } else {
                passThroughs.remove(view)
                setTouchable(view, params, true)
            }
        }
        // Wait until the window manager has applied the change, or the touch would land on the strip again.
        handler.postDelayed({
            injector.replay(path, duration) {
                handler.removeCallbacks(finish)
                finish.run()
            }
        }, PASS_THROUGH_DELAY_MS)
        // Never leave the strip dead if the injection's callback doesn't come.
        handler.postDelayed(finish, PASS_THROUGH_DELAY_MS + duration + PASS_THROUGH_SAFETY_MS)
    }

    // --- Tracker pad

    override fun onTrackerMove(centerX: Float, centerY: Float) = moveTo(centerX, centerY)

    override fun onTrackerTap() = actAtCursor(longTap = false)

    /** Held still past the long-press time: open the pie, or buzz to say that lifting now long-presses. */
    override fun onTrackerLongPress() {
        if (settings.longTapOpensPie) openPie() else vibrate()
    }

    /** Injected only now that the finger is off the screen: while it was down, Android would have cancelled it. */
    override fun onTrackerLongPressRelease() = actAtCursor(longTap = true)

    override fun onTrackerTouchCancelled() = abandonTouch()

    /** Second buzz: a drag started now picks up what's under the cursor with a long press first. */
    override fun onTrackerLongPressHeld() = vibrate()

    override fun onTrackerDragStart(fromLongPress: Boolean) {
        val c = mapper?.cursor ?: return
        handler.removeCallbacks(fireEdgeRunnable)
        armedEdge = null
        canvas?.showEdge(null)
        drag = DragRecorder(c.x, c.y, SystemClock.uptimeMillis(), fromLongPress)
        canvas?.startTrail(c.x, c.y)
    }

    /**
     * Plays the traced drag back at the cursor's path, now that the finger is off the screen.
     * The dotted line stays until it has finished: touching the screen before then cancels it.
     */
    override fun onTrackerDragRelease() {
        val d = drag ?: return scheduleHide()
        drag = null
        injecting = true
        setTrackerTouchable(false)
        injector.drag(d.path, d.fromLongPress, d.tailMs(SystemClock.uptimeMillis())) {
            setTrackerTouchable(true)
            canvas?.clearTrail()
            handler.postDelayed({ injecting = false }, 50)
            scheduleHide()
        }
    }

    // --- Tracker actions pie

    private fun openPie() {
        val view = tracker ?: return
        view.pieMode = true
        canvas?.pie = PieMenu(
            view.centerX,
            view.centerY,
            settings.pieActions,
            Overlays.dp(service, Defaults.PIE_INSIDE_DP) / 2f,
            Overlays.dp(service, Defaults.PIE_OUTSIDE_DP) / 2f,
        )
        vibrate()
    }

    override fun onPieDrag(x: Float, y: Float) {
        val pie = canvas?.pie ?: return
        if (pie.track(x, y)) {
            canvas?.invalidate()
            if (pie.selected >= 0) vibrate()
        }
    }

    override fun onPieRelease() {
        val action = canvas?.pie?.selectedAction()
        canvas?.pie = null
        if (action != null && action != Action.NOTHING) runAtCursor(action) else scheduleHide()
    }

    /** Runs any action at the cursor, keeping the tracker out of the way of its gesture. */
    private fun runAtCursor(action: Action) {
        val c = mapper?.cursor ?: return
        injecting = true
        setTrackerTouchable(false)
        action.perform(service, c.x, c.y)
        handler.postDelayed({
            setTrackerTouchable(true)
            injecting = false
            scheduleHide()
        }, GESTURE_SETTLE_MS)
    }

    override fun onTrackerTouchStart() = handler.removeCallbacks(hideRunnable)

    override fun onTrackerDoubleTap() {
        vibrate()
        runAtCursor(settings.doubleTapAction)
    }

    override fun onTrackerTouchEnd(flung: Boolean) {
        if (flung && armedEdge == null && settings.hideOnFling) endSession() else onDragFinished()
    }

    override fun onTouchOutside() {
        if (!injecting && settings.hideOnOutsideTouch) endSession()
    }

    private companion object {
        const val SETTINGS_SETTLE_MS = 150L

        /** How long a slider preview stays after the last change. */
        const val PREVIEW_LINGER_MS = 1200L

        /** Long enough for the slowest injected gesture (a 500 ms pinch). */
        const val GESTURE_SETTLE_MS = 600L

        /** Time for the window manager to make a strip untouchable before a touch is played back through it. */
        const val PASS_THROUGH_DELAY_MS = 40L

        /** Extra time after a played-back touch before the strip is made touchable again regardless. */
        const val PASS_THROUGH_SAFETY_MS = 1_000L
    }
}
