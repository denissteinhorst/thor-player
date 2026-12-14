package dev.steinhorst.thorplayer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.LinearInterpolator
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Grid aller Favoriten, das sich an die Anzahl anpasst (1, 2, 2x2, 3x2, 3x3 … 5x5),
 * zentriert und höchstens so groß wie die mittlere Karussell-Kachel. Ab mehr als
 * 5 Zeilen bleibt es bei 5 Spalten, scrollt vertikal und blendet unten aus.
 *
 * Tap spielt ab. Kurz halten hebt die Kachel an, dann lässt sie sich verschieben;
 * weiter halten ohne Bewegung füllt den Kreis und entfernt den Favoriten.
 *
 * Fokus-Markierung für Touchpad/Gamepad; verschwindet bei direktem Touch.
 */
class FavoritesGrid(
    context: Context,
    private val stations: List<Station>,
) : View(context) {

    /** Tap auf einen Favoriten. */
    var onSelect: ((Variant) -> Unit)? = null

    private val maxColumns = 5
    private val maxVisibleRows = 5
    private val aspect = 1.5f
    private val liftScale = 0.12f
    private val density = resources.displayMetrics.density
    private val gap = 16 * density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val renderer = TileRenderer(context)
    private val scroller = OverScroller(context)
    private val fadePaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 255, 255)
        textAlign = Paint.Align.CENTER
        textSize = 20 * density
    }

    private val stationIndex = stations.withIndex().associate { (i, s) -> s.name to i }
    private var items = emptyList<Variant>()
    /** Angezeigte Kachelmitte je Favorit (Inhaltskoordinaten), gleitet zum Zielplatz. */
    private val shown = HashMap<Variant, FloatArray>()

    private var columns = 1
    private var rows = 0
    private var tileW = 0f
    private var tileH = 0f
    private var originX = 0f
    private var originY = 0f
    private var fadeH = 0f
    private var offset = 0f

    private var playing: Variant? = null
    private var playState = RadioPlayer.State.IDLE

    private enum class Gesture { NONE, SCROLL, LIFTED, MOVING, DONE }
    private var gesture = Gesture.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var fingerX = 0f
    private var fingerY = 0f
    private var grabDX = 0f
    private var grabDY = 0f
    private var velocity: VelocityTracker? = null

    private var pressItem: Variant? = null
    private var liftItem: Variant? = null
    private var lift = 0f
    private var liftAnim: ValueAnimator? = null
    private var removeAnim: ValueAnimator? = null
    private var removeProgress = 0f
    private val liftRunnable = Runnable { liftPressed() }

    /** Lädt die Favoriten neu und springt nach oben. */
    fun reload() {
        items = AppState.favoriteVariants(stations)
        offset = 0f
        scroller.forceFinished(true)
        shown.clear()
        layoutTiles()
        focusShown = false
        if (focusByDefault) showFocus()
        invalidate()
    }

    // --- Fokus-Markierung (Touchpad/Gamepad) ---

    /** Markierung standardmäßig zeigen (Zwei-Bildschirm-Modus mit Touchpad). */
    var focusByDefault = false
    private var focusShown = false
    private var focusIndex = 0
    private val focusPos = floatArrayOf(0f, 0f)
    private var accumX = 0f
    private var accumY = 0f
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2 * resources.displayMetrics.density
    }

    private fun showFocus() {
        if (focusShown || items.isEmpty()) return
        focusShown = true
        focusIndex = items.indexOf(playing).takeIf { it >= 0 } ?: 0
        focusPos[0] = slotX(focusIndex)
        focusPos[1] = slotY(focusIndex)
        invalidate()
    }

    /** Fokus um Spalten/Zeilen verschieben (am Rand bleibt er stehen). */
    fun focusMove(dCol: Int, dRow: Int) {
        if (!focusShown) { showFocus(); return }
        if (items.isEmpty()) return
        val col = (focusIndex % columns + dCol).coerceIn(0, columns - 1)
        val row = (focusIndex / columns + dRow).coerceIn(0, rows - 1)
        focusIndex = (row * columns + col).coerceAtMost(items.size - 1)
        // Fokussierte Zeile sichtbar halten
        if (scrollable()) {
            val top = slotY(focusIndex) - tileH / 2 - gap
            val bottom = slotY(focusIndex) + tileH / 2 + fadeH * 0.6f
            offset = offset.coerceIn((bottom - height).coerceAtLeast(0f), top.coerceAtLeast(0f)).coerceIn(0f, maxOffset())
        }
        invalidate()
    }

    fun focusDragStart() {
        showFocus()
        accumX = 0f
        accumY = 0f
    }

    /** Wie beim Karussell: Finger nach links/oben = Fokus nach rechts/unten, je Kachelgröße ein Schritt. */
    fun focusDrag(dx: Float, dy: Float) {
        accumX += dx
        accumY += dy
        val stepX = (tileW + gap) * 0.6f
        val stepY = (tileH + gap) * 0.6f
        while (accumX <= -stepX) { focusMove(1, 0); accumX += stepX }
        while (accumX >= stepX) { focusMove(-1, 0); accumX -= stepX }
        while (accumY <= -stepY) { focusMove(0, 1); accumY += stepY }
        while (accumY >= stepY) { focusMove(0, -1); accumY -= stepY }
    }

    /** Markiert ist ein anderer Sender als der laufende. */
    fun focusedIsOther(): Boolean = focusShown && items.getOrNull(focusIndex)?.let { it != playing } == true

    fun activateFocused() {
        if (!focusShown) { showFocus(); return }
        items.getOrNull(focusIndex)?.let {
            Log.i(TAG, "grid: select ${it.station} / ${it.name} (focus)")
            onSelect?.invoke(it)
        }
    }

    fun setPlayback(variant: Variant?, state: RadioPlayer.State) {
        playing = variant
        playState = state
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        fadeH = h * 0.22f
        fadePaint.shader = LinearGradient(0f, h - fadeH, 0f, h.toFloat(), Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
        layoutTiles()
    }

    /** Spalten = ceil(sqrt(n)) bis max. 5, Kachelgröße passend zum Platz, gedeckelt auf die Karussell-Mitte. */
    private fun layoutTiles() {
        val n = items.size
        if (n == 0 || width == 0) return
        columns = minOf(maxColumns, Math.ceil(Math.sqrt(n.toDouble())).toInt())
        rows = (n + columns - 1) / columns
        val fitRows = minOf(rows, maxVisibleRows)
        val byWidth = (width - (columns + 1) * gap) / columns
        val byHeight = (height - (fitRows + 1) * gap) / fitRows * aspect
        tileW = minOf(byWidth, byHeight, centerTileWidth(width.toFloat(), gap))
        tileH = tileW / aspect
        val gridW = columns * tileW + (columns - 1) * gap
        val gridH = rows * tileH + (rows - 1) * gap
        originX = (width - gridW) / 2
        originY = if (scrollable()) gap else (height - gridH) / 2
        Log.i(TAG, "grid: $n favorites -> ${columns}x$rows, tile ${tileW.toInt()}x${tileH.toInt()}")
        offset = offset.coerceIn(0f, maxOffset())
    }

    private fun scrollable() = rows > maxVisibleRows

    private fun maxOffset(): Float {
        if (!scrollable()) return 0f
        val content = originY + rows * (tileH + gap) + fadeH * 0.6f
        return (content - height).coerceAtLeast(0f)
    }

    private fun slotX(i: Int) = originX + (i % columns) * (tileW + gap) + tileW / 2
    private fun slotY(i: Int) = originY + (i / columns) * (tileH + gap) + tileH / 2

    override fun onDraw(canvas: Canvas) {
        if (items.isEmpty()) {
            canvas.drawText("Noch keine Favoriten – Kachel gedrückt halten", width / 2f, height / 2f, emptyPaint)
            return
        }
        var moving = false
        val layer = canvas.saveLayer(null, null)
        items.forEachIndexed { i, v ->
            val pos = shown.getOrPut(v) { floatArrayOf(slotX(i), slotY(i)) }
            if (gesture == Gesture.MOVING && v == liftItem) {
                // Gezogene Kachel klebt am Finger
                pos[0] = fingerX - grabDX
                pos[1] = fingerY + offset - grabDY
            } else {
                moving = glide(pos, slotX(i), slotY(i)) || moving
            }
            if (v != liftItem) drawItem(canvas, v, pos, 1f)
        }
        // Angehobene Kachel zuletzt, damit sie über den anderen liegt
        liftItem?.let { v -> shown[v]?.let { drawItem(canvas, v, it, 1f + liftScale * lift) } }
        if (focusShown && items.isNotEmpty()) {
            moving = glide(focusPos, slotX(focusIndex.coerceAtMost(items.size - 1)), slotY(focusIndex.coerceAtMost(items.size - 1))) || moving
            val pad = 6 * resources.displayMetrics.density
            val cy = focusPos[1] - offset
            focusPaint.alpha = 170
            canvas.drawRoundRect(
                focusPos[0] - tileW / 2 - pad, cy - tileH / 2 - pad, focusPos[0] + tileW / 2 + pad, cy + tileH / 2 + pad,
                tileH * 0.1f, tileH * 0.1f, focusPaint,
            )
        }
        if (scrollable()) canvas.drawRect(0f, height - fadeH, width.toFloat(), height.toFloat(), fadePaint)
        canvas.restoreToCount(layer)
        if (moving || playState == RadioPlayer.State.BUFFERING) postInvalidateOnAnimation()
    }

    /** Bewegt pos ein Stück Richtung Ziel; true, solange noch unterwegs. */
    private fun glide(pos: FloatArray, tx: Float, ty: Float): Boolean {
        val dx = tx - pos[0]
        val dy = ty - pos[1]
        if (hypot(dx, dy) < 0.5f) {
            pos[0] = tx; pos[1] = ty
            return false
        }
        pos[0] += dx * 0.25f
        pos[1] += dy * 0.25f
        return true
    }

    private fun drawItem(canvas: Canvas, v: Variant, pos: FloatArray, scale: Float) {
        val cy = pos[1] - offset
        if (cy + tileH < 0 || cy - tileH > height) return
        val col = stationIndex[v.station] ?: 0
        val row = stations[col].variants.indexOf(v)
        canvas.save()
        canvas.translate(pos[0], cy)
        canvas.scale(scale, scale)
        renderer.draw(
            canvas, tileW, tileH, stationColor(col, stations.size, row), v,
            playState = if (v == playing) playState else null,
            hold = if (v == liftItem) removeProgress else 0f,
        )
        canvas.restore()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            offset = scroller.currY.toFloat()
            postInvalidateOnAnimation()
        }
    }

    private fun itemAt(px: Float, py: Float): Variant? {
        val y = py + offset - originY
        val x = px - originX
        if (x < 0 || y < 0) return null
        val col = (x / (tileW + gap)).toInt()
        val row = (y / (tileH + gap)).toInt()
        if (col >= columns || x - col * (tileW + gap) > tileW || y - row * (tileH + gap) > tileH) return null
        return items.getOrNull(row * columns + col)
    }

    /** Nächster Platz zur Fingerposition (für das Verschieben). */
    private fun slotAt(px: Float, py: Float): Int {
        val col = ((px - originX + gap / 2) / (tileW + gap)).toInt().coerceIn(0, columns - 1)
        val row = ((py + offset - originY + gap / 2) / (tileH + gap)).toInt().coerceIn(0, rows - 1)
        return (row * columns + col).coerceAtMost(items.size - 1)
    }

    // --- Anheben / Entfernen ---

    private fun liftPressed() {
        val item = pressItem ?: return
        gesture = Gesture.LIFTED
        liftItem = item
        val i = items.indexOf(item)
        grabDX = downX - slotX(i)
        grabDY = downY + offset - slotY(i)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        Log.i(TAG, "grid: lift ${item.station} / ${item.name}")
        animateLift(1f)
        startRemove(item)
    }

    private fun animateLift(target: Float) {
        liftAnim?.cancel()
        liftAnim = ValueAnimator.ofFloat(lift, target).apply {
            duration = 150
            addUpdateListener {
                lift = it.animatedValue as Float
                invalidate()
            }
            if (target == 0f) addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (lift == 0f) liftItem = null
                    invalidate()
                }
            })
            start()
        }
    }

    private fun startRemove(item: Variant) {
        removeAnim?.cancel()
        removeAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 700
            startDelay = 250
            interpolator = LinearInterpolator()
            addUpdateListener {
                removeProgress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    removeProgress = 0f
                    if (cancelled) return
                    gesture = Gesture.DONE
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    AppState.toggleFavorite(item)
                    items = AppState.favoriteVariants(stations)
                    shown.remove(item)
                    liftItem = null
                    lift = 0f
                    layoutTiles()
                    invalidate()
                }
            })
            start()
        }
    }

    private fun cancelRemove() {
        removeAnim?.cancel()
        removeAnim = null
        if (removeProgress != 0f) { removeProgress = 0f; invalidate() }
    }

    /** Verschiebt den gezogenen Favoriten an den Platz unter dem Finger. */
    private fun moveDragged() {
        val item = liftItem ?: return
        val from = items.indexOf(item)
        val to = slotAt(fingerX, fingerY)
        if (from < 0 || from == to) return
        items = items.toMutableList().apply { removeAt(from); add(to, item) }
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        fingerX = event.x
        fingerY = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (focusShown) { focusShown = false; invalidate() }
                scroller.forceFinished(true)
                downX = event.x; downY = event.y; lastY = event.y
                gesture = Gesture.NONE
                velocity = VelocityTracker.obtain().also { it.addMovement(event) }
                pressItem = itemAt(event.x, event.y)
                if (pressItem != null) postDelayed(liftRunnable, 300)
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(event)
                val moved = hypot(event.x - downX, event.y - downY) > touchSlop
                when (gesture) {
                    Gesture.NONE -> if (moved) {
                        removeCallbacks(liftRunnable)
                        gesture = Gesture.SCROLL
                        lastY = event.y
                    }
                    Gesture.LIFTED -> if (moved) {
                        cancelRemove()
                        gesture = Gesture.MOVING
                    }
                    else -> {}
                }
                when (gesture) {
                    Gesture.SCROLL -> {
                        offset = (offset - (event.y - lastY)).coerceIn(0f, maxOffset())
                        lastY = event.y
                        invalidate()
                    }
                    Gesture.MOVING -> moveDragged().also { invalidate() }
                    else -> {}
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(liftRunnable)
                cancelRemove()
                velocity?.let {
                    it.addMovement(event)
                    it.computeCurrentVelocity(1000)
                    if (gesture == Gesture.SCROLL) {
                        scroller.fling(0, offset.toInt(), 0, -it.yVelocity.toInt(), 0, 0, 0, maxOffset().toInt())
                        postInvalidateOnAnimation()
                    }
                    it.recycle()
                }
                velocity = null
                when (gesture) {
                    Gesture.NONE -> if (event.actionMasked == MotionEvent.ACTION_UP) {
                        pressItem?.let {
                            Log.i(TAG, "grid: select ${it.station} / ${it.name}")
                            onSelect?.invoke(it)
                        }
                    }
                    Gesture.MOVING -> {
                        AppState.setFavoriteOrder(items)
                        Log.i(TAG, "grid: dropped at ${items.indexOf(liftItem) + 1}/${items.size}")
                    }
                    else -> {}
                }
                // Gleitet beim Loslassen zurück auf ihren Platz
                gesture = Gesture.NONE
                if (liftItem != null) animateLift(0f)
                pressItem = null
                invalidate()
            }
        }
        return true
    }
}
