package dev.steinhorst.thorplayer

import android.annotation.SuppressLint
import android.content.Context
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

/** Empfänger der Touchpad-Gesten (die TopActivity mit Karussell, Grid bzw. Explorer). */
interface TouchpadTarget {
    /** Ein Finger ziehen (im Explorer ohne Wirkung – dort scrollen zwei Finger). */
    fun padDragStart(horizontal: Boolean)
    fun padDrag(dx: Float, dy: Float)
    fun padRelease(vx: Float, vy: Float)
    /** Zwei Finger hoch/runter: vertikal scrollen. */
    fun padScrollStart()
    fun padScroll(dy: Float)
    fun padScrollRelease(vy: Float)
    fun padTap()
    /**
     * Doppeltippen rechts (true) = weiter, links (false) = zurück bzw. Titel neu starten.
     * false, wenn stattdessen der markierte Eintrag geöffnet/gespielt wurde.
     */
    fun padSkip(forward: Boolean): Boolean
    /** Halten: Spulen beginnen; false, wenn gerade nicht gespult werden kann. */
    fun padHoldStart(): Boolean
    fun padHoldMove(fraction: Float)
    fun padHoldEnd(commit: Boolean)
    /** Randwischen aktiv (nur im Explorer). */
    fun padEdgeEnabled(): Boolean
    /** Vom linken (true) bzw. rechten (false) Rand zur Mitte gewischt. */
    fun padEdge(fromLeft: Boolean)
    /** Drei Finger hoch (true) = Visualisierung zeigen, runter (false) = wieder die Liste. */
    fun padVisualizer(show: Boolean)
}

/**
 * Unsichtbares Touchpad auf dem unteren Bildschirm (Zwei-Bildschirm-Modus):
 * ein Finger = ziehen/tippen/halten+spulen/Randwischen, zwei Finger hoch/runter = scrollen,
 * drei Finger hoch/runter = Visualisierung zeigen/ausblenden,
 * Doppeltippen rechts/links = nächster/voriger Titel (danach zählt kurz jeder weitere Tipp ebenso).
 */
class TouchpadView(context: Context) : View(context) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val target: TouchpadTarget? get() = AppState.touchpadTarget
    /** Bekommt jedes Touch-Ereignis unverändert mit (Flüssigkeits-Effekt). */
    var onRawTouch: ((MotionEvent) -> Unit)? = null

    // --- Gesten ---

    private enum class Mode { NONE, DRAG, SCROLL, THREE, HOLD, EDGE, IGNORE }
    /** Drei-Finger-Wisch hat in dieser Geste schon ausgelöst. */
    private var threeFired = false
    private val threeDistance = 60 * resources.displayMetrics.density
    private var mode = Mode.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var prevX = 0f
    private var prevY = 0f
    private var holdX = 0f
    private var edgeFromLeft: Boolean? = null
    private var edgeFired = false
    private var velocity: VelocityTracker? = null

    // Tippen: einzeln = abspielen/pausieren (verzögert), doppelt = Titel wechseln
    private var lastTapAt = 0L
    private var skipWindowUntil = 0L
    private val singleTap = Runnable { target?.padTap() }

    private fun onTap(x: Float) {
        val t = target ?: return
        val now = android.os.SystemClock.uptimeMillis()
        val forward = x > width / 2f
        when {
            // Nach einem Doppeltippen zählt kurz jeder weitere Tipp als Zurück/Weiter
            now < skipWindowUntil -> skip(t, forward, now)
            now - lastTapAt < DOUBLE_TAP_MS -> {
                removeCallbacks(singleTap)
                skip(t, forward, now)
            }
            else -> {
                lastTapAt = now
                postDelayed(singleTap, DOUBLE_TAP_MS)
            }
        }
    }

    private fun skip(t: TouchpadTarget, forward: Boolean, now: Long) {
        lastTapAt = 0
        skipWindowUntil = now + SKIP_WINDOW_MS
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        // Markierten Eintrag gespielt statt gesprungen: weitere Tipps zählen wieder normal
        if (!t.padSkip(forward)) skipWindowUntil = 0
    }

    private companion object {
        const val DOUBLE_TAP_MS = 280L
        const val SKIP_WINDOW_MS = 700L
    }

    private val holdRunnable = Runnable {
        if (mode != Mode.NONE) return@Runnable
        if (target?.padHoldStart() == true) {
            mode = Mode.HOLD
            holdX = lastX
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        } else {
            mode = Mode.IGNORE
        }
    }

    /** Mittlere Y-Position aller Finger. */
    private fun avgY(e: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until e.pointerCount) sum += e.getY(i)
        return sum / e.pointerCount
    }

    /** Mittlere Y-Geschwindigkeit aller Finger. */
    private fun avgVy(v: VelocityTracker, e: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until e.pointerCount) sum += v.getYVelocity(e.getPointerId(i))
        return sum / e.pointerCount
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        onRawTouch?.invoke(event)
        val t = target ?: return true
        lastX = event.x
        velocity?.addMovement(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mode = Mode.NONE
                downX = event.x; downY = event.y
                prevX = event.x; prevY = event.y
                edgeFired = false
                edgeFromLeft = when {
                    event.x < width * 0.12f -> true
                    event.x > width * 0.88f -> false
                    else -> null
                }
                velocity = VelocityTracker.obtain().also { it.addMovement(event) }
                postDelayed(holdRunnable, 300)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Zweiter Finger: vertikal scrollen (beendet ggf. eine Ein-Finger-Geste)
                removeCallbacks(holdRunnable)
                when (mode) {
                    Mode.DRAG -> t.padRelease(0f, 0f)
                    Mode.HOLD -> t.padHoldEnd(false)
                    else -> {}
                }
                if (event.pointerCount == 3 && (mode == Mode.SCROLL || mode == Mode.IGNORE)) {
                    // Dritter Finger: Scrollen beenden, Wisch hoch/runter abwarten
                    if (mode == Mode.SCROLL) t.padScrollRelease(0f)
                    mode = Mode.THREE
                    threeFired = false
                    prevY = avgY(event)
                    android.util.Log.i(TAG, "touchpad: three-finger swipe start")
                } else if (event.pointerCount == 2) {
                    mode = Mode.SCROLL
                    prevY = avgY(event)
                    android.util.Log.i(TAG, "touchpad: two-finger scroll start")
                    t.padScrollStart()
                } else {
                    mode = Mode.IGNORE
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode == Mode.THREE) {
                    val dy = avgY(event) - prevY
                    if (!threeFired && abs(dy) > threeDistance) {
                        threeFired = true
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        android.util.Log.i(TAG, "touchpad: three-finger swipe ${if (dy < 0) "up" else "down"}")
                        // Hoch = gewählte Punkte (Schublade, Tab „3x-Swipe“) an, runter = aus
                        val on = dy < 0
                        AppState.applySwipe(on)
                        if (AppState.swipeEq) t.padVisualizer(on)
                    }
                    return true
                }
                if (mode == Mode.SCROLL) {
                    val y = avgY(event)
                    t.padScroll(y - prevY)
                    prevY = y
                    return true
                }
                val dx = event.x - downX
                val dy = event.y - downY
                if (mode == Mode.NONE && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    removeCallbacks(holdRunnable)
                    val horizontal = abs(dx) > abs(dy)
                    if (horizontal && edgeFromLeft != null && t.padEdgeEnabled()) {
                        mode = Mode.EDGE
                    } else {
                        mode = Mode.DRAG
                        t.padDragStart(horizontal)
                    }
                }
                when (mode) {
                    Mode.DRAG -> t.padDrag(event.x - prevX, event.y - prevY)
                    Mode.HOLD -> t.padHoldMove((event.x - holdX) / width)
                    Mode.EDGE -> {
                        val fromLeft = edgeFromLeft ?: return true
                        val toCenter = if (fromLeft) dx else -dx
                        if (!edgeFired && toCenter > width * 0.25f) {
                            edgeFired = true
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            t.padEdge(fromLeft)
                        }
                    }
                    else -> {}
                }
                prevX = event.x
                prevY = event.y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // Ein Finger hebt ab: Scrollen mit Schwung beenden, Rest der Geste ignorieren
                if (mode == Mode.SCROLL) {
                    val v = velocity
                    var vy = 0f
                    if (v != null) {
                        v.computeCurrentVelocity(1000)
                        vy = avgVy(v, event)
                    }
                    android.util.Log.i(TAG, "touchpad: two-finger scroll end vy=${vy.toInt()}")
                    t.padScrollRelease(vy)
                }
                mode = Mode.IGNORE
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(holdRunnable)
                val up = event.actionMasked == MotionEvent.ACTION_UP
                var vx = 0f
                var vy = 0f
                velocity?.let {
                    it.computeCurrentVelocity(1000)
                    vx = it.xVelocity; vy = it.yVelocity
                    it.recycle()
                }
                velocity = null
                when (mode) {
                    Mode.NONE -> if (up) onTap(event.x)
                    Mode.DRAG -> t.padRelease(vx, vy)
                    Mode.HOLD -> t.padHoldEnd(up)
                    else -> {}
                }
                mode = Mode.NONE
            }
        }
        return true
    }
}
