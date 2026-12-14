package dev.steinhorst.thorplayer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.HapticFeedbackConstants
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Horizontales Karussell aus Kacheln: Sender = Spalte, Variante = Zeile.
 * Drei Kacheln voll sichtbar, die äußeren zwei halb und zum Rand ausgeblendet;
 * die mittlere ist größer und farbig, alle anderen schwarz-weiß. Vertikal
 * (Geste irgendwo auf dem Screen) scrollt die mittlere Spalte zirkulär durch
 * die Varianten; ein Tap auf die mittlere Kachel startet/stoppt den Stream,
 * Gedrückthalten schaltet den Favoriten-Stern um. Darüber steht der Sendername, darunter
 * (wenn er läuft) der aktuelle Liedtitel, zu lange Titel als Laufschrift.
 */
class BoxCarousel(
    context: Context,
    private val stations: List<Station>,
) : View(context) {

    /** Tap auf die mittlere Kachel. */
    var onTileTap: ((Variant) -> Unit)? = null

    private val columns = stations.size
    private val density = resources.displayMetrics.density
    private val gap = 16 * density
    private val radius = 18 * density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3 * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val renderer = TileRenderer(context)
    private val leftFade = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    private val rightFade = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    private var fadeW = 0f
    private val topFade = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    private val bottomFade = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    private var fadeH = 0f
    private val path = Path()

    // Maße, berechnet in onSizeChanged
    private var smallW = 0f
    private var bigW = 0f
    private var bigH = 0f
    private var spacing = 0f
    private var extra = 0f
    private val aspect = 1.5f

    /** Horizontale Position in Spalten, fließend. */
    private var colPos = 0f
    /** Vertikale Position je Spalte in Zeilen, fließend und unbegrenzt (zirkulär). */
    private val rowPos = FloatArray(columns)
    /** 0 = nur aktuelle Zeile, 1 = Nachbarzeilen der mittleren Kachel eingeblendet. */
    private var reveal = 0f

    private var centerCol = 0
    private val selectedRow = IntArray(columns)

    private var playing: Variant? = null
    private var playState = RadioPlayer.State.IDLE

    /** Von Icons bzw. Steuerleiste belegter Rand oben/unten (kombinierte Ansicht); Name und Titel bleiben frei davon. */
    var insetTop = 0f
        set(value) { field = value; invalidate() }
    var insetBottom = 0f
        set(value) { field = value; invalidate() }
    /** Liedtitel des laufenden Senders und seit wann er angezeigt wird (Start der Laufschrift). */
    private var streamTitle: String? = null
    private var titleSince = 0L
    private val stationPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 26 * density
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val songPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        alpha = 200
        textSize = 17 * density
    }

    private enum class Drag { NONE, HORIZONTAL, VERTICAL }
    private var drag = Drag.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var velocity: VelocityTracker? = null
    private var colAnim: ValueAnimator? = null
    private var rowAnim: ValueAnimator? = null
    private var revealAnim: ValueAnimator? = null
    private var holdAnim: ValueAnimator? = null
    /** 0..1 Fortschritt beim Gedrückthalten der mittleren Kachel. */
    private var holdProgress = 0f
    private var holdFired = false

    /** Merkt sich Sender und Variante je Sender über App-Neustarts hinweg (per Name). */
    private val prefs = context.getSharedPreferences("selection", Context.MODE_PRIVATE)

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        // Kein grauer System-Fokusrahmen bei D-Pad/Gamepad-Bedienung
        defaultFocusHighlightEnabled = false
        val savedCenter = prefs.getString("center", null)
        centerCol = stations.indexOfFirst { it.name == savedCenter }.coerceAtLeast(0)
        colPos = centerCol.toFloat()
        stations.forEachIndexed { col, station ->
            val saved = prefs.getString("row_${station.name}", null)
            selectedRow[col] = station.variants.indexOfFirst { it.name == saved }.coerceAtLeast(0)
            rowPos[col] = selectedRow[col].toFloat()
        }
        Log.i(TAG, "top: ${stations.size} stations, restored ${currentVariant()?.let { "${it.station} / ${it.name}" }}")
    }

    fun setPlayback(variant: Variant?, state: RadioPlayer.State) {
        if (variant != playing) streamTitle = null
        playing = variant
        playState = state
        invalidate()
    }

    /** Liedtitel des laufenden Senders (null = keiner). */
    fun setStreamTitle(title: String?) {
        if (title == streamTitle) return
        streamTitle = title
        titleSince = SystemClock.uptimeMillis()
        invalidate()
    }

    private fun currentVariant(): Variant? = stations.getOrNull(centerCol)?.variants?.getOrNull(selectedRow[centerCol])

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        bigW = centerTileWidth(w.toFloat(), gap)
        smallW = bigW / 1.4f
        bigH = bigW / aspect
        spacing = smallW + gap
        extra = (bigW - smallW) / 2
        // Rand-Ausblendung über die halb sichtbaren äußeren Kacheln
        fadeW = smallW * 0.5f + gap
        val edge = Color.argb(220, 0, 0, 0)
        leftFade.shader = LinearGradient(0f, 0f, fadeW, 0f, edge, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        rightFade.shader = LinearGradient(w - fadeW, 0f, w.toFloat(), 0f, Color.TRANSPARENT, edge, Shader.TileMode.CLAMP)
        // Vertikal genauso: vom Rand bis kurz vor die mittlere Kachel (Nachbarzeilen blenden zum Rand aus)
        fadeH = (h / 2f - bigH / 2 - gap).coerceAtLeast(0f)
        topFade.shader = LinearGradient(0f, 0f, 0f, fadeH, edge, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        bottomFade.shader = LinearGradient(0f, h - fadeH, 0f, h.toFloat(), Color.TRANSPARENT, edge, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        if (columns == 0) return
        val cx = width / 2f
        val cy = height / 2f
        val layer = canvas.saveLayer(null, null)
        val first = (floor(colPos).toInt() - 3).coerceAtLeast(0)
        val last = (floor(colPos).toInt() + 4).coerceAtMost(columns - 1)
        for (col in first..last) {
            val d = col - colPos
            val ad = abs(d)
            val t = (1f - ad).coerceIn(0f, 1f) // 1 = in der Mitte
            val scale = lerp(smallW, bigW, t) / bigW
            val x = cx + d * spacing + sign(d) * extra * ad.coerceAtMost(1f)
            val active = col == centerCol
            drawColumn(canvas, col, x, cy, scale, t, if (active) reveal else 0f)
            if (active) drawIndicators(canvas, x, cy, bigH * scale, t * (1f - reveal))
        }
        canvas.drawRect(0f, 0f, fadeW, height.toFloat(), leftFade)
        canvas.drawRect(width - fadeW, 0f, width.toFloat(), height.toFloat(), rightFade)
        canvas.drawRect(0f, 0f, width.toFloat(), fadeH, topFade)
        canvas.drawRect(0f, height - fadeH, width.toFloat(), height.toFloat(), bottomFade)
        canvas.restoreToCount(layer)
        drawHeader(canvas)
        if (playState == RadioPlayer.State.BUFFERING) postInvalidateOnAnimation()
    }

    /**
     * Sendername (groß) mittig zwischen oberem Rand und oberem Chevron, Liedtitel mittig zwischen
     * unterem Chevron und unterem Rand, beide über die Breite der drei mittleren Kacheln.
     * Der Titel gehört zum laufenden Sender und erscheint nur, wenn dieser in der Mitte steht.
     */
    private fun drawHeader(canvas: Canvas) {
        val v = currentVariant() ?: return
        val regionW = bigW + 2 * smallW + 2 * gap
        val left = (width - regionW) / 2
        // Äußere Enden der Chevrons (siehe drawIndicators)
        val chevronReach = bigH / 2 + gap * 0.9f + 6 * density
        val name = if (v.name.equals("Live", ignoreCase = true)) v.station else "${v.station} · ${v.name}"
        val line1 = TextUtils.ellipsize(name, android.text.TextPaint(stationPaint), regionW, TextUtils.TruncateAt.END).toString()
        val mid1 = (insetTop + height / 2f - chevronReach) / 2
        canvas.drawText(line1, width / 2f, mid1 - (stationPaint.ascent() + stationPaint.descent()) / 2, stationPaint)

        val song = streamTitle?.takeIf {
            v == playing && (playState == RadioPlayer.State.PLAYING || playState == RadioPlayer.State.BUFFERING)
        } ?: return
        val pad = 16 * density
        val textL = left + pad
        val textR = left + regionW - pad
        val mid2 = (height / 2f + chevronReach + height - insetBottom) / 2
        val base2 = mid2 - (songPaint.ascent() + songPaint.descent()) / 2
        val textW = songPaint.measureText(song)
        if (textW <= textR - textL) {
            canvas.drawText(song, width / 2f - textW / 2, base2, songPaint)
            return
        }
        // Laufschrift wie bei den Dateinamen: warten, bis zum Ende laufen, warten, zurückspringen
        val overflow = textW - (textR - textL)
        val speed = 35 * density / 1000f // px pro ms
        val pause = 5000L
        val scroll = (overflow / speed).toLong()
        val t = (SystemClock.uptimeMillis() - titleSince) % (pause + scroll + pause)
        val offset = when {
            t < pause -> 0f
            t < pause + scroll -> (t - pause) * speed
            else -> overflow
        }
        canvas.save()
        canvas.clipRect(textL, base2 + songPaint.ascent(), textR, base2 + songPaint.descent())
        canvas.drawText(song, textL - offset, base2, songPaint)
        canvas.restore()
        postInvalidateOnAnimation()
    }

    private fun drawColumn(canvas: Canvas, col: Int, x: Float, cy: Float, scale: Float, t: Float, reveal: Float) {
        val variants = stations[col].variants
        val pos = rowPos[col]
        val step = bigH * scale + gap
        val dim = lerp(0.6f, 1f, t)
        // Zeilen sind zirkulär: i läuft unbegrenzt, row ist der echte Index
        for (i in floor(pos).toInt() - 3..floor(pos).toInt() + 3) {
            // Bei nur einer Variante keine Wiederholungen ober-/unterhalb
            if (variants.size == 1 && i != 0) continue
            val row = Math.floorMod(i, variants.size)
            val dist = abs(i - pos)
            val centerAlpha = (1f - dist).coerceIn(0f, 1f)
            val neighborAlpha = reveal * (1.3f - dist * 0.45f).coerceIn(0f, 1f)
            val alpha = maxOf(centerAlpha, neighborAlpha) * dim
            if (alpha <= 0.01f) continue
            // Farbig nur die aktive Kachel (Spalte mittig, Zeile mittig)
            val saturation = t * centerAlpha
            canvas.save()
            canvas.translate(x, cy + (i - pos) * step)
            canvas.scale(scale, scale)
            val v = variants[row]
            val hold = if (col == centerCol && row == selectedRow[col]) holdProgress else 0f
            renderer.draw(
                canvas, bigW, bigH, stationColor(col, columns, row), v, alpha, saturation,
                favorite = AppState.isFavorite(v),
                playState = if (v == playing) playState else null,
                hold = hold,
            )
            canvas.restore()
        }
    }

    /** Dezente Chevrons über/unter der Kachel (zirkulär, daher immer beide). */
    private fun drawIndicators(canvas: Canvas, x: Float, cy: Float, bh: Float, alpha: Float) {
        if (alpha <= 0.01f || stations[centerCol].variants.size < 2) return
        val halfW = 14 * density
        val h = 6 * density
        val offset = bh / 2 + gap * 0.9f
        indicatorPaint.alpha = (alpha * 160).roundToInt()
        for (dir in intArrayOf(-1, 1)) {
            val y = cy + dir * offset
            path.reset()
            path.moveTo(x - halfW, y)
            path.lineTo(x, y + dir * h)
            path.lineTo(x + halfW, y)
            canvas.drawPath(path, indicatorPaint)
        }
    }

    /** Mittlere Kachel inkl. Toleranz von 25 % in die Nachbarkacheln. */
    private fun inCenterTapArea(px: Float, py: Float): Boolean {
        val halfW = bigW / 2 + gap + smallW * 0.25f
        val halfH = bigH / 2 + gap + bigH * 0.25f
        return abs(px - width / 2f) <= halfW && abs(py - height / 2f) <= halfH
    }

    /** Spalte unter einem Tap, oder -1. */
    private fun columnAt(px: Float): Int {
        val cx = width / 2f
        for (col in 0 until columns) {
            val d = col - colPos
            val bw = lerp(smallW, bigW, (1f - abs(d)).coerceIn(0f, 1f))
            val x = cx + d * spacing + sign(d) * extra * abs(d).coerceAtMost(1f)
            if (abs(px - x) <= bw / 2) return col
        }
        return -1
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (columns == 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y
                lastX = event.x; lastY = event.y
                drag = Drag.NONE
                holdFired = false
                velocity = VelocityTracker.obtain().also { it.addMovement(event) }
                if (inCenterTapArea(event.x, event.y) && abs(colPos - centerCol) < 0.05f) startHold()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(event)
                if (drag == Drag.NONE) {
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    if (dx > touchSlop || dy > touchSlop) {
                        drag = if (dx > dy) Drag.HORIZONTAL else Drag.VERTICAL
                        lastX = event.x; lastY = event.y
                        cancelHold()
                        if (drag == Drag.HORIZONTAL) colAnim?.cancel()
                        if (drag == Drag.VERTICAL) { rowAnim?.cancel(); animateReveal(1f) }
                    }
                }
                when (drag) {
                    Drag.HORIZONTAL -> {
                        colPos = (colPos - (event.x - lastX) / spacing).coerceIn(-0.4f, columns - 0.6f)
                        updateCenter(colPos.roundToInt().coerceIn(0, columns - 1))
                    }
                    Drag.VERTICAL -> rowPos[centerCol] -= (event.y - lastY) / (bigH + gap)
                    else -> {}
                }
                lastX = event.x; lastY = event.y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                var vx = 0f
                var vy = 0f
                velocity?.let {
                    it.addMovement(event)
                    it.computeCurrentVelocity(1000)
                    vx = it.xVelocity; vy = it.yVelocity
                    it.recycle()
                }
                velocity = null
                cancelHold()
                if (holdFired) { drag = Drag.NONE; return true }
                when (drag) {
                    Drag.HORIZONTAL -> snapColumn((colPos - vx / spacing * 0.2f).roundToInt())
                    Drag.VERTICAL -> snapRow((rowPos[centerCol] - vy / (bigH + gap) * 0.25f).roundToInt())
                    Drag.NONE -> if (event.actionMasked == MotionEvent.ACTION_UP) {
                        if (inCenterTapArea(event.x, event.y)) {
                            tapCenter()
                        } else {
                            val col = columnAt(event.x)
                            if (col >= 0 && col != centerCol) snapColumn(col)
                        }
                    }
                }
                drag = Drag.NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (columns == 0) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> snapColumn(centerCol - 1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> snapColumn(centerCol + 1)
            KeyEvent.KEYCODE_DPAD_UP -> { animateReveal(1f); snapRow(selectedRow[centerCol] - 1) }
            KeyEvent.KEYCODE_DPAD_DOWN -> { animateReveal(1f); snapRow(selectedRow[centerCol] + 1) }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_A -> tapCenter()
            else -> return super.onKeyDown(keyCode, event)
        }
        Log.i(TAG, "top: key ${keyName(keyCode)}")
        return true
    }

    private fun startHold() {
        holdAnim?.cancel()
        holdAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 700
            startDelay = 180 // kurze Taps sollen keinen Kreis aufblitzen lassen
            interpolator = LinearInterpolator()
            addUpdateListener {
                holdProgress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    holdProgress = 0f
                    if (cancelled) return
                    holdFired = true
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    currentVariant()?.let { AppState.toggleFavorite(it) }
                    invalidate()
                }
            })
            start()
        }
    }

    private fun cancelHold() {
        holdAnim?.cancel()
        holdAnim = null
        if (holdProgress != 0f) { holdProgress = 0f; invalidate() }
    }

    // --- Externe Steuerung (Touchpad auf dem unteren Bildschirm), wie ein Finger auf dem Karussell ---

    private var extHorizontal = true

    fun extDragStart(horizontal: Boolean) {
        extHorizontal = horizontal
        cancelHold()
        if (horizontal) colAnim?.cancel() else { rowAnim?.cancel(); animateReveal(1f) }
    }

    fun extDrag(dx: Float, dy: Float) {
        if (columns == 0) return
        if (extHorizontal) {
            colPos = (colPos - dx / spacing).coerceIn(-0.4f, columns - 0.6f)
            updateCenter(colPos.roundToInt().coerceIn(0, columns - 1))
        } else {
            rowPos[centerCol] -= dy / (bigH + gap)
        }
        invalidate()
    }

    /** Loslassen: langsam = nächste Kachel, mit Schwung weiter; rastet weich ein. */
    fun extRelease(vx: Float, vy: Float) {
        if (columns == 0) return
        if (extHorizontal) snapColumn((colPos - vx / spacing * 0.2f).roundToInt())
        else snapRow((rowPos[centerCol] - vy / (bigH + gap) * 0.25f).roundToInt())
    }

    fun extTap() = tapCenter()

    /** In der Mitte steht ein anderer Sender als der laufende. */
    fun centerIsOther(): Boolean = currentVariant()?.let { it != playing } == true

    /** Wechselt um [delta] Sender (0 = aktueller) und gibt die dann mittlere Variante zurück. */
    fun step(delta: Int): Variant? {
        if (delta != 0) snapColumn(centerCol + delta)
        return currentVariant()
    }

    /** Scrollt zu Sender und Variante. */
    fun scrollTo(variant: Variant) {
        val col = stations.indexOfFirst { it.name == variant.station }
        if (col < 0) return
        val row = stations[col].variants.indexOf(variant)
        snapColumn(col)
        if (row >= 0) snapRow(row)
    }

    private fun tapCenter() {
        val variant = currentVariant() ?: return
        Log.i(TAG, "top: tap ${variant.station} / ${variant.name}")
        onTileTap?.invoke(variant)
    }

    private fun updateCenter(col: Int) {
        if (col == centerCol) return
        centerCol = col
        reveal = 0f
        prefs.edit().putString("center", stations[col].name).apply()
        Log.i(TAG, "top: center ${stations[col].name} (${currentVariant()?.name})")
    }

    private fun snapColumn(target: Int) {
        val col = target.coerceIn(0, columns - 1)
        colAnim?.cancel()
        colAnim = ValueAnimator.ofFloat(colPos, col.toFloat()).apply {
            duration = 300
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                colPos = it.animatedValue as Float
                invalidate()
            }
            start()
        }
        updateCenter(col)
    }

    /** Rastet auf [target] ein; zirkulär, es wird die nächstgelegene Wiederholung angesteuert. */
    private fun snapRow(target: Int) {
        val col = centerCol
        val rows = stations[col].variants.size
        val end = if (rows == 1) 0 else target + rows * ((rowPos[col] - target) / rows).roundToInt()
        val row = Math.floorMod(end, rows)
        rowAnim?.cancel()
        rowAnim = ValueAnimator.ofFloat(rowPos[col], end.toFloat()).apply {
            duration = 280
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                rowPos[col] = it.animatedValue as Float
                invalidate()
            }
            // Nach dem Einrasten in den Bereich 0 until rows zurückholen (nicht bei Abbruch)
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) rowPos[col] = row.toFloat()
                }
            })
            start()
        }
        if (row != selectedRow[col]) {
            selectedRow[col] = row
            prefs.edit().putString("row_${stations[col].name}", stations[col].variants[row].name).apply()
            Log.i(TAG, "top: ${stations[col].name} -> ${stations[col].variants[row].name}")
        }
        animateReveal(0f, delay = 450)
    }

    private fun animateReveal(target: Float, delay: Long = 0) {
        revealAnim?.cancel()
        revealAnim = ValueAnimator.ofFloat(reveal, target).apply {
            duration = 250
            startDelay = delay
            addUpdateListener {
                reveal = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
}
