package dev.steinhorst.thorplayer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * Transport-Buttons: Shuffle | Zurück | Play/Pause | Vor | Repeat.
 * Bedient den Player aus [AppState.player]; Shuffle/Repeat nur bei lokaler Musik aktiv.
 * [modesOnly]: nur Shuffle | Note | Repeat, sichtbar nur in der Datei-Ansicht (Zwei-Bildschirm-Modus);
 * die Note springt im Explorer zum laufenden Titel.
 */
class TransportBar(context: Context, private val modesOnly: Boolean = false) : View(context) {

    /** Sichtbare Buttons (0 Shuffle, 1 Zurück, 2 Play/Pause, 3 Vor, 4 Repeat, 5 Zum laufenden Titel). */
    private val slots = if (modesOnly) intArrayOf(0, 5, 4) else intArrayOf(0, 1, 2, 3, 4)

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val rect = RectF()
    private val controlListener: () -> Unit = { postInvalidate() }
    private var pressed = -1

    private val player get() = AppState.player

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        player?.addControlListener(controlListener)
        AppState.addExplorerListener(explorerListener)
    }

    override fun onDetachedFromWindow() {
        player?.removeControlListener(controlListener)
        AppState.removeExplorerListener(explorerListener)
        super.onDetachedFromWindow()
    }

    private val explorerListener: (Boolean) -> Unit = { updateVisibility(); invalidate() }

    init { updateVisibility() }

    private fun updateVisibility() {
        if (modesOnly) visibility = if (AppState.explorerOpen) VISIBLE else INVISIBLE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val per = if (modesOnly) 72 else 60
        setMeasuredDimension((slots.size * per * density).toInt(), MeasureSpec.getSize(heightMeasureSpec))
    }

    private fun slotCenter(button: Int) = width / slots.size.toFloat() * (slots.indexOf(button) + 0.5f)

    /** Shuffle/Repeat sind sinnvoll bei lokaler Musik oder offenem Explorer. */
    private fun localModes() = player?.isLocal == true || AppState.explorerOpen

    override fun onDraw(canvas: Canvas) {
        val p = player
        val cy = height / 2f
        val s = 10 * density
        val local = localModes()

        drawShuffle(canvas, slotCenter(0), cy, s, alphaFor(0, p?.shuffle == true, local))
        if (!modesOnly) {
            drawSkip(canvas, slotCenter(1), cy, s, forward = false, alpha = alphaFor(1, false, true))
            if (p?.isActive == true) drawPause(canvas, slotCenter(2), cy, s * 1.5f, alphaFor(2, false, true))
            else drawPlay(canvas, slotCenter(2), cy, s * 1.5f, alphaFor(2, false, true))
            drawSkip(canvas, slotCenter(3), cy, s, forward = true, alpha = alphaFor(3, false, true))
        }
        drawRepeat(canvas, slotCenter(4), cy, s, alphaFor(4, p?.repeat == true, local))
        if (modesOnly) drawNote(canvas, slotCenter(5), cy, s, alphaFor(5, false, p?.isLocal == true))

        // Kleiner Punkt unter aktivem Shuffle/Repeat
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        if (local && p?.shuffle == true) canvas.drawCircle(slotCenter(0), cy + s * 1.8f, 2.2f * density, paint)
        if (local && p?.repeat == true) canvas.drawCircle(slotCenter(4), cy + s * 1.8f, 2.2f * density, paint)
    }

    private fun alphaFor(i: Int, on: Boolean, enabled: Boolean): Int = when {
        !enabled -> 50
        i == pressed -> 255
        on -> 255
        else -> ICON_ALPHA
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val slot = slots[(event.x / (width / slots.size.toFloat())).toInt().coerceIn(0, slots.size - 1)]
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { pressed = slot; invalidate() }
            MotionEvent.ACTION_UP -> {
                if (slot == pressed) click(slot)
                pressed = -1
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { pressed = -1; invalidate() }
        }
        return true
    }

    private fun click(slot: Int) {
        val p = player ?: return
        when (slot) {
            0 -> if (localModes()) p.toggleShuffle()
            1 -> p.previous()
            2 -> p.playPause()
            3 -> p.next()
            4 -> if (localModes()) p.toggleRepeat()
            5 -> if (p.isLocal) AppState.revealPlaying?.invoke()
        }
        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
    }

    // --- Symbole ---

    private fun drawPlay(canvas: Canvas, cx: Float, cy: Float, s: Float, alpha: Int) {
        paint.style = Paint.Style.FILL
        paint.alpha = alpha
        path.reset()
        path.moveTo(cx - s * 0.6f, cy - s)
        path.lineTo(cx + s * 0.85f, cy)
        path.lineTo(cx - s * 0.6f, cy + s)
        path.close()
        canvas.drawPath(path, paint)
    }

    private fun drawPause(canvas: Canvas, cx: Float, cy: Float, s: Float, alpha: Int) {
        paint.style = Paint.Style.FILL
        paint.alpha = alpha
        val w = s * 0.32f
        val r = w * 0.3f
        canvas.drawRoundRect(cx - s * 0.55f, cy - s * 0.9f, cx - s * 0.55f + w, cy + s * 0.9f, r, r, paint)
        canvas.drawRoundRect(cx + s * 0.55f - w, cy - s * 0.9f, cx + s * 0.55f, cy + s * 0.9f, r, r, paint)
    }

    /** Zwei Dreiecke (wie im Vorbild), nach links oder rechts. */
    private fun drawSkip(canvas: Canvas, cx: Float, cy: Float, s: Float, forward: Boolean, alpha: Int) {
        paint.style = Paint.Style.FILL
        paint.alpha = alpha
        val d = if (forward) 1f else -1f
        for (k in 0..1) {
            val ox = cx + d * (k - 0.5f) * s * 0.95f
            path.reset()
            path.moveTo(ox - d * s * 0.5f, cy - s * 0.75f)
            path.lineTo(ox + d * s * 0.6f, cy)
            path.lineTo(ox - d * s * 0.5f, cy + s * 0.75f)
            path.close()
            canvas.drawPath(path, paint)
        }
    }

    /** Zwei sich kreuzende Linien, die rechts in gefüllten Pfeilspitzen enden. */
    /** Breite Doppelnote (♫): zwei Notenköpfe, Hälse und ein dicker Balken. */
    private fun drawNote(canvas: Canvas, cx: Float, cy: Float, s: Float, alpha: Int) {
        paint.alpha = alpha
        paint.style = Paint.Style.FILL
        val headW = s * 0.62f
        val headH = s * 0.46f
        val lx = cx - s * 0.6f
        val rx = cx + s * 0.75f
        val headY = cy + s * 0.62f
        val top = cy - s * 0.85f
        for (x in floatArrayOf(lx, rx)) {
            canvas.save()
            canvas.rotate(-20f, x, headY)
            canvas.drawOval(x - headW, headY - headH / 2, x, headY + headH / 2, paint)
            canvas.restore()
        }
        val stem = 1.8f * density
        canvas.drawRect(lx - stem, top, lx, headY - headH * 0.2f, paint)
        canvas.drawRect(rx - stem, top + s * 0.2f, rx, headY - headH * 0.2f, paint)
        // Balken leicht schräg
        path.reset()
        path.moveTo(lx - stem, top)
        path.lineTo(rx, top + s * 0.2f)
        path.lineTo(rx, top + s * 0.2f + s * 0.32f)
        path.lineTo(lx - stem, top + s * 0.32f)
        path.close()
        canvas.drawPath(path, paint)
    }

    private fun drawShuffle(canvas: Canvas, cx: Float, cy: Float, s: Float, alpha: Int) {
        paint.alpha = alpha
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.2f * density
        val l = cx - s
        val r = cx + s
        val t = cy - s * 0.55f
        val b = cy + s * 0.55f
        val head = s * 0.42f
        val end = r - head * 0.8f // Linien enden in der Pfeilspitze
        path.reset()
        path.moveTo(l, b)
        path.lineTo(cx - s * 0.35f, b)
        path.lineTo(cx + s * 0.25f, t)
        path.lineTo(end, t)
        path.moveTo(l, t)
        path.lineTo(cx - s * 0.35f, t)
        path.lineTo(cx + s * 0.25f, b)
        path.lineTo(end, b)
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
        for (y in floatArrayOf(t, b)) {
            path.reset()
            path.moveTo(r, y)
            path.lineTo(r - head, y - head * 0.65f)
            path.lineTo(r - head, y + head * 0.65f)
            path.close()
            canvas.drawPath(path, paint)
        }
    }

    private fun drawRepeat(canvas: Canvas, cx: Float, cy: Float, s: Float, alpha: Int) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.2f * density
        paint.alpha = alpha
        val l = cx - s
        val r = cx + s
        val t = cy - s * 0.55f
        val b = cy + s * 0.55f
        val rad = s * 0.35f
        path.reset()
        // Oben von links nach rechts, rechts runter
        path.moveTo(l, cy)
        path.lineTo(l, t + rad)
        path.quadTo(l, t, l + rad, t)
        path.lineTo(r - s * 0.15f, t)
        // Unten von rechts nach links, links hoch
        path.moveTo(r, cy)
        path.lineTo(r, b - rad)
        path.quadTo(r, b, r - rad, b)
        path.lineTo(l + s * 0.15f, b)
        val a = s * 0.32f
        path.moveTo(r - s * 0.15f - a, t - a); path.lineTo(r - s * 0.15f, t); path.lineTo(r - s * 0.15f - a, t + a)
        path.moveTo(l + s * 0.15f + a, b - a); path.lineTo(l + s * 0.15f, b); path.lineTo(l + s * 0.15f + a, b + a)
        canvas.drawPath(path, paint)
    }
}
