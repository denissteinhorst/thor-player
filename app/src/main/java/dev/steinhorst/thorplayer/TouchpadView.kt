package dev.steinhorst.thorplayer

import android.annotation.SuppressLint
import android.content.Context
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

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
    /** Doppeltippen in der Mitte: Wiedergabe stoppen. */
    fun padStop()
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
 * Doppeltippen in den äußeren 20 % rechts/links = nächster/voriger Titel (danach zählt kurz jeder weitere Tipp ebenso),
 * Doppeltippen in der Mitte = Stopp,
 * ein Finger im Kreis = Lautstärke (rechtsrum lauter, linksrum leiser).
 */
class TouchpadView(context: Context) : View(context) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val target: TouchpadTarget? get() = AppState.touchpadTarget
    /** Bekommt jedes Touch-Ereignis unverändert mit (Flüssigkeits-Effekt). */
    var onRawTouch: ((MotionEvent) -> Unit)? = null

    // --- Gesten ---

    private enum class Mode { NONE, DRAG, SCROLL, THREE, HOLD, EDGE, CIRCLE, IGNORE }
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

    // Kreisgeste: Drehung der Bewegungsrichtung aufsummieren (Mittelpunkt egal)
    private val circleStep = 10 * resources.displayMetrics.density
    private var circleX = 0f
    private var circleY = 0f
    private var circleHeading = Float.NaN
    /** Aufsummierte Drehung in Grad, positiv = rechtsrum (im Uhrzeigersinn). */
    private var circleTurn = 0f
    /** Im Kreis-Modus: noch nicht in Lautstärke umgesetzte Drehung. */
    private var circleRest = 0f

    private fun circleReset(x: Float, y: Float) {
        circleX = x; circleY = y
        circleHeading = Float.NaN
        circleTurn = 0f
        circleRest = 0f
    }

    /** Neuen Punkt auswerten; liefert die Drehung seit dem letzten Messpunkt (Grad, rechtsrum positiv). */
    private fun circleTrack(x: Float, y: Float): Float {
        val dx = x - circleX
        val dy = y - circleY
        if (hypot(dx, dy) < circleStep) return 0f
        circleX = x; circleY = y
        val heading = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
        val last = circleHeading
        circleHeading = heading
        if (last.isNaN()) return 0f
        var d = heading - last
        while (d > 180f) d -= 360f
        while (d < -180f) d += 360f
        // Scharfer Knick (Hin und Her) ist kein Kreis
        if (abs(d) > CIRCLE_MAX_KINK) { circleTurn = 0f; return 0f }
        circleTurn += d
        return d
    }

    // Tippen: einzeln = abspielen/pausieren (verzögert), doppelt = Titel wechseln bzw. stoppen
    private var lastTapAt = 0L
    private var skipWindowUntil = 0L
    private val singleTap = Runnable { target?.padTap() }

    /**
     * Tippen: einfach überall = [TouchpadTarget.padTap] (verzögert, falls ein zweiter Tipp folgt);
     * doppelt in den äußeren Streifen = Zurück/Weiter, in der Mitte = Stopp.
     */
    private fun onTap(x: Float) {
        val t = target ?: return
        onZoneTap(t, x, android.os.SystemClock.uptimeMillis())
    }

    /** Außen Zurück/Weiter Zurück/Weiter, Mitte Stopp; nach einem Sprung zählt kurz jeder Tipp außen als weiterer. */
    private fun onZoneTap(t: TouchpadTarget, x: Float, now: Long) {
        val fx = x / width
        val side = when {
            fx < SIDE_ZONE -> false
            fx > 1f - SIDE_ZONE -> true
            else -> null
        }
        when {
            side != null && now < skipWindowUntil -> skip(t, side, now)
            now - lastTapAt < DOUBLE_TAP_MS && side == lastTapSide -> {
                removeCallbacks(singleTap)
                if (side != null) skip(t, side, now)
                else {
                    lastTapAt = 0
                    skipWindowUntil = 0
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    t.padStop()
                }
            }
            else -> {
                // Anderer Bereich als der vorige, noch wartende Tipp: den vorigen gleich als einfachen Tipp ausführen
                if (now - lastTapAt < DOUBLE_TAP_MS) { removeCallbacks(singleTap); t.padTap() }
                skipWindowUntil = 0
                lastTapAt = now
                lastTapSide = side
                postDelayed(singleTap, DOUBLE_TAP_MS)
            }
        }
    }
    /** Bereich des letzten Tipps: false = links, true = rechts, null = Mitte. */
    private var lastTapSide: Boolean? = null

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
        /** Breite der Sprung-Streifen links und rechts (Anteil der Breite). */
        const val SIDE_ZONE = 0.2f
        /** Ab so viel Drehung (Grad) gilt die Ein-Finger-Geste als Kreis. */
        const val CIRCLE_ENTER = 240f
        /** Größter Richtungswechsel zwischen zwei Messpunkten, der noch als Kreis zählt. */
        const val CIRCLE_MAX_KINK = 75f
        /** Grad Drehung pro Lautstärkeschritt (1 von 100); eine volle Runde = 24. */
        const val CIRCLE_DEG_PER_STEP = 15f
        /** So lange still halten, bis das Schnellmenü aufgeht (nur wenn eine Visualisierung läuft). */
        const val MENU_HOLD_MS = 650L
    }

    /** Langes Stillhalten (Finger bewegt sich nicht, auch nicht beim Spulen): Schnellmenü; true = geöffnet, die Geste endet. */
    var onLongPress: (() -> Boolean)? = null
    private val menuRunnable = Runnable {
        if (mode != Mode.NONE && mode != Mode.HOLD) return@Runnable
        if (onLongPress?.invoke() != true) return@Runnable
        removeCallbacks(holdRunnable)
        if (mode == Mode.HOLD) target?.padHoldEnd(false)
        mode = Mode.IGNORE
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
                circleReset(event.x, event.y)
                edgeFromLeft = when {
                    event.x < width * 0.12f -> true
                    event.x > width * 0.88f -> false
                    else -> null
                }
                velocity = VelocityTracker.obtain().also { it.addMovement(event) }
                postDelayed(holdRunnable, 300)
                postDelayed(menuRunnable, MENU_HOLD_MS)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Zweiter Finger: vertikal scrollen (beendet ggf. eine Ein-Finger-Geste)
                removeCallbacks(holdRunnable)
                removeCallbacks(menuRunnable)
                when (mode) {
                    Mode.DRAG -> t.padRelease(0f, 0f)
                    Mode.HOLD -> t.padHoldEnd(false)
                    Mode.CIRCLE -> AppState.volumeGesture(false)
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
                        // Hoch = Party-Modus an, runter = aus; den Ruhe-Modus schaltet der Wisch nie
                        if (!AppState.quietMode) AppState.setParty(dy < 0)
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
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) removeCallbacks(menuRunnable)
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
                if (mode == Mode.DRAG) {
                    circleTrack(event.x, event.y)
                    if (abs(circleTurn) > CIRCLE_ENTER) {
                        // Kreis erkannt: Ziehen beenden, ab jetzt regelt die Drehung die Lautstärke
                        t.padRelease(0f, 0f)
                        mode = Mode.CIRCLE
                        circleRest = 0f
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        android.util.Log.i(TAG, "touchpad: circle volume start ${if (circleTurn > 0) "cw" else "ccw"}")
                        AppState.volumeGesture(true)
                    }
                }
                when (mode) {
                    Mode.DRAG -> t.padDrag(event.x - prevX, event.y - prevY)
                    Mode.CIRCLE -> {
                        circleRest += circleTrack(event.x, event.y)
                        val steps = (circleRest / CIRCLE_DEG_PER_STEP).toInt()
                        if (steps != 0) {
                            circleRest -= steps * CIRCLE_DEG_PER_STEP
                            val old = AppState.volume
                            val v = (old + steps).coerceIn(0, 100)
                            if (v != old) {
                                AppState.setVolume(v)
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                        }
                    }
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
                if (mode == Mode.CIRCLE) AppState.volumeGesture(false)
                mode = Mode.IGNORE
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(holdRunnable)
                removeCallbacks(menuRunnable)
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
                    Mode.CIRCLE -> AppState.volumeGesture(false)
                    else -> {}
                }
                mode = Mode.NONE
            }
        }
        return true
    }
}
