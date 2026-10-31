package dev.steinhorst.thorplayer

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Hochziehbare Schublade unten mittig mit drei Tabs:
 * „Touchpad“ – Farbe des Flüssigkeits-Effekts (Farbrad, links „Regenbogen“, rechts „Weiß“) und Intensität
 * (ganz links = aus, Strich = Standard, „Zurücksetzen“ springt dorthin);
 * „Visualisierung“ – Farb-Preset des Spektrum-Analyzers und automatisches Einblenden;
 * „Display“ – Dimmen und Ausschalten nach einer Weile ohne Bedienung.
 * Geschlossen ist nur der Griff berührbar, alle anderen Berührungen gehen ans Touchpad darunter.
 */
class ColorDrawer(context: Context) : View(context) {

    /** Wird nach jeder Auswahl aufgerufen (für einen Farbstoß als Vorschau). */
    var onPick: (() -> Unit)? = null

    /** Touchpad darunter: Zwei-Finger-Gesten, die am Griff beginnen, gehören ihm. */
    var handOff: View? = null
    /** Die laufende Geste wird an [handOff] weitergereicht. */
    private var forwarding = false

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val panelHeight = dp(380f)
    private val grabHeight = dp(32f)
    private val wheelRadius = dp(100f)
    private val chipRadius = dp(28f)
    private val chipOffset = dp(190f)
    private val presetRadius = dp(16f)

    /** 0 = zu, 1 = offen. */
    private var progress = 0f
        set(value) { field = value; invalidate() }
    private var animator: ValueAnimator? = null

    private enum class Tab(val label: String) { TOUCHPAD("Touchpad"), SPECTRUM("Visualisierung"), DISPLAY("Display") }
    private var tab = Tab.TOUCHPAD

    /** Ein-/Aus-Schalter mit Zeit-Slider in festen Stufen. */
    private class TimedSetting(
        val title: String,
        val hint: String,
        val steps: IntArray,
        val enabled: () -> Boolean,
        val setEnabled: (Boolean) -> Unit,
        val seconds: () -> Int,
        val setSeconds: (Int) -> Unit,
    ) {
        val index get() = steps.indices.minByOrNull { abs(steps[it] - seconds()) } ?: 0
    }

    private val eqSetting = TimedSetting(
        "Automatisch anzeigen", "Wenn Musik läuft und eine Weile nichts bedient wird",
        IntArray(25) { it * 5 }, { AppState.eqAuto }, { AppState.eqAuto = it },
        { AppState.eqAutoDelay }, { AppState.eqAutoDelay = it },
    )
    private val dimSetting = TimedSetting(
        "Dimmen", "Beide Bildschirme abdunkeln",
        intArrayOf(0, 5, 10, 15, 20, 30, 45, 60, 90, 120), { AppState.dimEnabled }, { AppState.dimEnabled = it },
        { AppState.dimDelay }, { AppState.dimDelay = it },
    )
    private val offSetting = TimedSetting(
        "Ausschalten", "Antippen weckt die Bildschirme wieder",
        intArrayOf(120, 180, 240, 300, 420, 600, 720, 900), { AppState.offEnabled }, { AppState.offEnabled = it },
        { AppState.offDelay }, { AppState.offDelay = it },
    )

    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(22, 22, 22) }
    private val tabBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(44, 44, 44) }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val wheelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rainbowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
        color = Color.WHITE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(13f)
        textAlign = Paint.Align.CENTER
    }

    private val hues = intArrayOf(Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA, Color.RED)

    // Geometrie, abhängig von progress
    private val cx get() = width / 2f
    private val panelTop get() = height - grabHeight - progress * (panelHeight - grabHeight)
    private val left get() = cx - chipOffset
    private val right get() = cx + chipOffset
    private val tabTop get() = panelTop + grabHeight + dp(4f)
    private val tabBottom get() = tabTop + dp(36f)
    private val contentTop get() = tabBottom + dp(20f)

    // Tab „Touchpad“
    private val wheelCy get() = contentTop + dp(8f) + wheelRadius
    private val sliderY get() = wheelCy + wheelRadius + dp(40f)
    private val defaultX get() = left + (right - left) * AppState.DEFAULT_FLUID_INTENSITY

    // Tab „Visualisierung“: Presets, darunter das automatische Einblenden
    private val presetY get() = contentTop + dp(52f)
    private fun presetX(i: Int) = left + (right - left) * i / SpectrumPreset.ALL.lastIndex
    private val eqRowY get() = contentTop + dp(134f)
    private val clockRowY get() = contentTop + dp(238f)

    // Tab „Display“
    private val dimRowY get() = contentTop + dp(18f)
    private val offRowY get() = contentTop + dp(140f)

    /** Schalter rechts in der Titelzeile, Slider [sliderGap] darunter. */
    private val switchW = dp(44f)
    private val switchH = dp(26f)
    private val sliderGap = dp(42f)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Shader um den Ursprung bauen, beim Zeichnen wird verschoben
        wheelPaint.shader = ComposeShader(
            SweepGradient(0f, 0f, hues, null),
            RadialGradient(0f, 0f, wheelRadius, Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP),
            PorterDuff.Mode.SRC_OVER,
        )
        rainbowPaint.shader = SweepGradient(0f, 0f, hues, null)
    }

    override fun onDraw(canvas: Canvas) {
        val top = panelTop
        val a = progress
        if (a > 0f) {
            canvas.drawRoundRect(0f, top, width.toFloat(), height + dp(24f), dp(24f), dp(24f), panelPaint)
        }
        // Griff
        pillPaint.alpha = if (dragging) 230 else 140
        val pw = dp(22f)
        val py = top + grabHeight / 2
        canvas.drawRoundRect(cx - pw, py - dp(2.5f), cx + pw, py + dp(2.5f), dp(2.5f), dp(2.5f), pillPaint)
        if (a <= 0f) return

        drawTabs(canvas, a)
        when (tab) {
            Tab.TOUCHPAD -> drawTouchpad(canvas, a)
            Tab.SPECTRUM -> drawSpectrum(canvas, a)
            Tab.DISPLAY -> drawDisplay(canvas, a)
        }
    }

    /** Segmentierte Tab-Leiste; der aktive Tab ist hinterlegt. */
    private fun drawTabs(canvas: Canvas, a: Float) {
        val r = dp(10f)
        tabBgPaint.alpha = (255 * a).toInt()
        canvas.drawRoundRect(left, tabTop, right, tabBottom, r, r, tabBgPaint)
        val w = (right - left) / Tab.entries.size
        val inset = dp(3f)
        fillPaint.color = Color.rgb(80, 80, 80)
        fillPaint.alpha = (255 * a).toInt()
        val sl = left + tab.ordinal * w
        canvas.drawRoundRect(sl + inset, tabTop + inset, sl + w - inset, tabBottom - inset, r - inset, r - inset, fillPaint)
        val ty = (tabTop + tabBottom) / 2 - (labelPaint.descent() + labelPaint.ascent()) / 2
        for (t in Tab.entries) {
            labelPaint.alpha = ((if (t == tab) 255 else 150) * a).toInt()
            canvas.drawText(t.label, left + t.ordinal * w + w / 2, ty, labelPaint)
        }
    }

    private fun drawTouchpad(canvas: Canvas, a: Float) {
        val alpha = (255 * a).toInt()
        val selected = AppState.fluidColor
        val cy = wheelCy

        // Farbrad
        wheelPaint.alpha = alpha
        canvas.save()
        canvas.translate(cx, cy)
        canvas.drawCircle(0f, 0f, wheelRadius, wheelPaint)
        canvas.restore()
        if (selected != null && selected != Color.WHITE) {
            val hsv = FloatArray(3).also { Color.colorToHSV(selected, it) }
            val angle = Math.toRadians(hsv[0].toDouble())
            val r = hsv[1] * wheelRadius
            val mx = cx + (cos(angle) * r).toFloat()
            val my = cy + (sin(angle) * r).toFloat()
            fillPaint.color = selected
            fillPaint.alpha = alpha
            canvas.drawCircle(mx, my, dp(11f), fillPaint)
            drawRing(canvas, mx, my, dp(11f), alpha)
        }

        // Regenbogen links, Weiß rechts
        val lx = left
        val rx = right
        rainbowPaint.alpha = alpha
        canvas.save()
        canvas.translate(lx, cy)
        canvas.drawCircle(0f, 0f, chipRadius, rainbowPaint)
        canvas.restore()
        fillPaint.color = Color.WHITE
        fillPaint.alpha = alpha
        canvas.drawCircle(rx, cy, chipRadius, fillPaint)
        if (selected == null) drawRing(canvas, lx, cy, chipRadius + dp(6f), alpha)
        if (selected == Color.WHITE) drawRing(canvas, rx, cy, chipRadius + dp(6f), alpha)

        labelPaint.alpha = (200 * a).toInt()
        val ly = cy + chipRadius + dp(26f)
        canvas.drawText("Regenbogen", lx, ly, labelPaint)
        canvas.drawText("Weiß", rx, ly, labelPaint)

        // Intensität (gleiche Optik wie der Lautstärke-Slider); aus = hohler Knopf
        val t = AppState.fluidIntensity
        val sy = sliderY
        val th = dp(2f)
        val tx = left + (right - left) * t
        fillPaint.color = Color.WHITE
        fillPaint.alpha = (60 * a).toInt()
        canvas.drawRoundRect(left, sy - th, right, sy + th, th, th, fillPaint)
        // Standard-Markierung
        val dx = defaultX
        fillPaint.alpha = (140 * a).toInt()
        canvas.drawRoundRect(dx - dp(1f), sy - dp(7f), dx + dp(1f), sy + dp(7f), dp(1f), dp(1f), fillPaint)
        val ty = sy - dp(24f)
        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("Intensität", left, ty, labelPaint)
        labelPaint.textAlign = Paint.Align.RIGHT
        labelPaint.alpha = ((if (t == AppState.DEFAULT_FLUID_INTENSITY) 70 else 200) * a).toInt()
        canvas.drawText("Zurücksetzen", right, ty, labelPaint)
        labelPaint.textAlign = Paint.Align.CENTER
        fillPaint.alpha = alpha
        canvas.drawRoundRect(left, sy - th, tx, sy + th, th, th, fillPaint)
        if (t > 0f) {
            canvas.drawCircle(tx, sy, dp(11f), fillPaint)
        } else {
            fillPaint.color = panelPaint.color
            canvas.drawCircle(tx, sy, dp(11f), fillPaint)
            drawRing(canvas, tx, sy, dp(10f), alpha)
        }
    }

    private fun drawSpectrum(canvas: Canvas, a: Float) {
        val alpha = (255 * a).toInt()
        val py = presetY
        drawSectionLabel(canvas, "Farbe", contentTop + dp(4f), a)
        val small = labelPaint.textSize
        labelPaint.textSize = dp(11f)
        val chosen = AppState.spectrumPreset
        for (i in SpectrumPreset.ALL.indices) {
            val x = presetX(i)
            val colors = SpectrumPreset.previewColors(context, i)
            // Vorschau in derselben Richtung wie auf dem großen Bildschirm
            val r = presetRadius
            fillPaint.color = Color.WHITE
            fillPaint.shader = when (SpectrumPreset.direction(i)) {
                SpectrumPreset.Direction.VERTICAL -> LinearGradient(x, py + r, x, py - r, colors, null, Shader.TileMode.CLAMP)
                SpectrumPreset.Direction.HORIZONTAL -> LinearGradient(x - r, py, x + r, py, colors, null, Shader.TileMode.CLAMP)
                SpectrumPreset.Direction.DIAGONAL -> LinearGradient(x - r, py + r, x + r, py - r, colors, null, Shader.TileMode.CLAMP)
            }
            fillPaint.alpha = alpha
            canvas.drawCircle(x, py, r, fillPaint)
            fillPaint.shader = null
            if (i == chosen) drawRing(canvas, x, py, r + dp(5f), alpha)
            labelPaint.alpha = ((if (i == chosen) 230 else 150) * a).toInt()
            canvas.drawText(SpectrumPreset.ALL[i].name, x, py + r + dp(20f), labelPaint)
        }
        labelPaint.textSize = small
        drawTimed(canvas, eqSetting, eqRowY, a)
        // Uhr statt Balken (nur Schalter)
        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.alpha = (255 * a).toInt()
        val normal = labelPaint.textSize
        labelPaint.textSize = dp(15f)
        canvas.drawText("Uhr statt Visualisierung", left, clockRowY - (labelPaint.descent() + labelPaint.ascent()) / 2, labelPaint)
        labelPaint.textSize = normal
        labelPaint.textAlign = Paint.Align.CENTER
        drawSwitch(canvas, right - switchW, clockRowY, AppState.clockInsteadOfEq, a)
    }

    private fun drawDisplay(canvas: Canvas, a: Float) {
        drawTimed(canvas, dimSetting, dimRowY, a)
        drawTimed(canvas, offSetting, offRowY, a)
    }

    private fun drawSectionLabel(canvas: Canvas, text: String, y: Float, a: Float) {
        labelPaint.alpha = (150 * a).toInt()
        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(text, left, y + dp(4f), labelPaint)
        labelPaint.textAlign = Paint.Align.CENTER
    }

    /** Titelzeile mit Wert und Schalter, darunter der Stufen-Slider und ein Hinweis. Aus = Slider ausgegraut. */
    private fun drawTimed(canvas: Canvas, s: TimedSetting, rowY: Float, a: Float) {
        val on = s.enabled()
        val textY = rowY - (labelPaint.descent() + labelPaint.ascent()) / 2
        // Titel
        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.alpha = (255 * a).toInt()
        val normal = labelPaint.textSize
        labelPaint.textSize = dp(15f)
        canvas.drawText(s.title, left, rowY - (labelPaint.descent() + labelPaint.ascent()) / 2, labelPaint)
        labelPaint.textSize = normal
        // Wert links vom Schalter
        labelPaint.textAlign = Paint.Align.RIGHT
        labelPaint.alpha = ((if (on) 200 else 90) * a).toInt()
        canvas.drawText(formatSeconds(s.seconds()), right - switchW - dp(14f), textY, labelPaint)
        labelPaint.textAlign = Paint.Align.CENTER
        drawSwitch(canvas, right - switchW, rowY, on, a)

        // Stufen-Slider
        val sy = rowY + sliderGap
        val th = dp(2f)
        val f = s.index.toFloat() / s.steps.lastIndex
        val tx = left + (right - left) * f
        val dim = if (on) 1f else 0.35f
        fillPaint.color = Color.WHITE
        fillPaint.alpha = (60 * a * dim).toInt()
        canvas.drawRoundRect(left, sy - th, right, sy + th, th, th, fillPaint)
        // Stufen als Punkte (bei wenigen Stufen)
        if (s.steps.size <= 12) {
            fillPaint.alpha = (110 * a * dim).toInt()
            for (i in s.steps.indices) canvas.drawCircle(left + (right - left) * i / s.steps.lastIndex, sy, dp(2.5f), fillPaint)
        }
        fillPaint.alpha = (255 * a * dim).toInt()
        canvas.drawRoundRect(left, sy - th, tx, sy + th, th, th, fillPaint)
        canvas.drawCircle(tx, sy, dp(11f), fillPaint)
        // Hinweis
        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.alpha = (110 * a).toInt()
        labelPaint.textSize = dp(11f)
        canvas.drawText(s.hint, left, sy + dp(32f), labelPaint)
        labelPaint.textSize = normal
        labelPaint.textAlign = Paint.Align.CENTER
    }

    private fun drawSwitch(canvas: Canvas, x: Float, cy: Float, on: Boolean, a: Float) {
        val r = switchH / 2
        fillPaint.color = if (on) Color.WHITE else Color.rgb(70, 70, 70)
        fillPaint.alpha = ((if (on) 230 else 255) * a).toInt()
        canvas.drawRoundRect(x, cy - r, x + switchW, cy + r, r, r, fillPaint)
        fillPaint.color = if (on) panelPaint.color else Color.rgb(170, 170, 170)
        fillPaint.alpha = (255 * a).toInt()
        val kx = if (on) x + switchW - r else x + r
        canvas.drawCircle(kx, cy, r - dp(3f), fillPaint)
    }

    private fun formatSeconds(s: Int) = when {
        s == 0 -> "sofort"
        s < 60 -> "$s s"
        s % 60 == 0 -> "${s / 60} min"
        else -> "${s / 60}:${(s % 60).toString().padStart(2, '0')} min"
    }

    private fun drawRing(canvas: Canvas, x: Float, y: Float, r: Float, alpha: Int) {
        ringPaint.alpha = alpha
        canvas.drawCircle(x, y, r, ringPaint)
    }

    // --- Berührung ---

    /**
     * WHEEL/SLIDER/STEPS_PENDING: Finger auf Rad bzw. Slider, aber noch unklar, ob gewählt oder zugeklappt wird.
     * STEPS gilt dem Stufen-Slider [activeTimed].
     */
    private enum class Mode { NONE, DRAG, WHEEL_PENDING, WHEEL, SLIDER_PENDING, SLIDER, STEPS_PENDING, STEPS, RESET, OUTSIDE }
    private var mode = Mode.NONE
    private var activeTimed: TimedSetting? = null
    private val dragging get() = mode == Mode.DRAG
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var downProgress = 0f
    private var moved = false
    private var velocity: VelocityTracker? = null

    private fun onGrab(x: Float, y: Float) = abs(x - cx) < dp(100f) && y > panelTop - dp(8f) && y < panelTop + grabHeight + dp(4f)
    private fun tabAt(x: Float, y: Float): Tab? =
        if (y < tabTop - dp(4f) || y > tabBottom + dp(4f) || x < left || x > right) null
        else Tab.entries[((x - left) / ((right - left) / Tab.entries.size)).toInt().coerceIn(0, Tab.entries.lastIndex)]
    private fun onWheel(x: Float, y: Float) = tab == Tab.TOUCHPAD && hypot(x - cx, y - wheelCy) < wheelRadius + dp(8f)
    private fun onSlider(x: Float, y: Float) = tab == Tab.TOUCHPAD && abs(y - sliderY) < dp(18f) && x > left - dp(24f) && x < right + dp(24f)
    private fun onReset(x: Float, y: Float) = tab == Tab.TOUCHPAD &&
        y > sliderY - dp(52f) && y < sliderY - dp(14f) && x > right - dp(120f) && x < right + dp(24f)
    private fun onChip(x: Float, y: Float, chipX: Float) = tab == Tab.TOUCHPAD && hypot(x - chipX, y - wheelCy) < chipRadius + dp(16f)
    private fun presetAt(x: Float, y: Float): Int? = if (tab != Tab.SPECTRUM) null else
        SpectrumPreset.ALL.indices.firstOrNull { abs(x - presetX(it)) < dp(30f) && abs(y - presetY - dp(8f)) < dp(32f) }

    /** Einstellungen des aktiven Tabs mit ihrer Zeilenposition. */
    private fun timedRows(): List<Pair<TimedSetting, Float>> = when (tab) {
        Tab.TOUCHPAD -> emptyList()
        Tab.SPECTRUM -> listOf(eqSetting to eqRowY)
        Tab.DISPLAY -> listOf(dimSetting to dimRowY, offSetting to offRowY)
    }
    /** Die ganze Titelzeile schaltet um (größere Fläche als nur der Schalter). */
    private fun toggleAt(x: Float, y: Float) =
        timedRows().firstOrNull { (_, rowY) -> abs(y - rowY) < dp(20f) && x > left - dp(8f) && x < right + dp(8f) }?.first
    private fun stepsAt(x: Float, y: Float) = timedRows().firstOrNull { (s, rowY) ->
        s.enabled() && abs(y - rowY - sliderGap) < dp(20f) && x > left - dp(24f) && x < right + dp(24f)
    }?.first

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (forwarding) {
            handOff?.dispatchTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) forwarding = false
            return true
        }
        val x = e.x
        val y = e.y
        when (e.actionMasked) {
            // Zweiter Finger: keine Schubladen-Geste – zurückfedern; war sie zu, übernimmt das Touchpad
            MotionEvent.ACTION_POINTER_DOWN -> if (mode != Mode.NONE) {
                velocity?.recycle()
                velocity = null
                mode = Mode.NONE
                activeTimed = null
                animateTo(downProgress)
                val target = handOff
                if (downProgress == 0f && target != null) {
                    forwarding = true
                    val down = MotionEvent.obtain(e.downTime, e.eventTime, MotionEvent.ACTION_DOWN, e.getX(0), e.getY(0), e.metaState)
                    target.dispatchTouchEvent(down)
                    down.recycle()
                    target.dispatchTouchEvent(e)
                }
            }
            MotionEvent.ACTION_DOWN -> {
                // Geschlossen: nur der Griff gehört der Schublade, der Rest dem Touchpad
                if (progress == 0f && !onGrab(x, y)) return false
                animator?.cancel()
                downX = x; downY = y
                downProgress = progress
                moved = false
                velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                val open = progress == 1f
                activeTimed = if (open) stepsAt(x, y) else null
                mode = when {
                    y < panelTop - dp(8f) -> Mode.OUTSIDE
                    open && onWheel(x, y) -> Mode.WHEEL_PENDING
                    open && onSlider(x, y) -> Mode.SLIDER_PENDING
                    open && onReset(x, y) -> Mode.RESET
                    activeTimed != null -> Mode.STEPS_PENDING
                    else -> Mode.DRAG
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(e)
                if (abs(x - downX) > touchSlop || abs(y - downY) > touchSlop) moved = true
                // Erste Bewegung entscheidet: nach unten = zuklappen, sonst wählen
                if (moved && (mode == Mode.WHEEL_PENDING || mode == Mode.SLIDER_PENDING || mode == Mode.STEPS_PENDING)) {
                    val closing = y - downY > abs(x - downX)
                    mode = when {
                        closing -> Mode.DRAG
                        mode == Mode.WHEEL_PENDING -> Mode.WHEEL.also { pickWheel(x, y, preview = true) }
                        mode == Mode.STEPS_PENDING -> Mode.STEPS
                        else -> Mode.SLIDER
                    }
                }
                when (mode) {
                    Mode.DRAG -> if (moved) progress = (downProgress + (downY - y) / (panelHeight - grabHeight)).coerceIn(0f, 1f)
                    Mode.WHEEL -> pickWheel(x, y, preview = false)
                    Mode.SLIDER -> slide(x)
                    Mode.STEPS -> step(activeTimed!!, x)
                    else -> {}
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val up = e.actionMasked == MotionEvent.ACTION_UP
                var vy = 0f
                velocity?.let {
                    it.addMovement(e)
                    it.computeCurrentVelocity(1000)
                    vy = it.yVelocity
                    it.recycle()
                }
                velocity = null
                val tap = !moved && up && progress == 1f
                when (mode) {
                    Mode.OUTSIDE -> animateTo(0f)
                    // Vorschau mit der neuen Stärke
                    Mode.SLIDER -> if (up) onPick?.invoke()
                    // Antippen ohne Bewegung
                    Mode.WHEEL_PENDING -> if (up) pickWheel(x, y, preview = true)
                    Mode.SLIDER_PENDING -> if (up) {
                        slide(x)
                        onPick?.invoke()
                    }
                    Mode.STEPS_PENDING -> if (up) step(activeTimed!!, x)
                    Mode.RESET -> if (up && !moved && AppState.fluidIntensity != AppState.DEFAULT_FLUID_INTENSITY) {
                        AppState.fluidIntensity = AppState.DEFAULT_FLUID_INTENSITY
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onPick?.invoke()
                    }
                    Mode.DRAG -> when {
                        tap && tabAt(x, y) != null -> selectTab(tabAt(x, y)!!)
                        tap && onChip(x, y, left) -> pick(null)
                        tap && onChip(x, y, right) -> pick(Color.WHITE)
                        tap && presetAt(x, y) != null -> pickPreset(presetAt(x, y)!!)
                        tap && toggleAt(x, y) != null -> toggle(toggleAt(x, y)!!)
                        tap && tab == Tab.SPECTRUM && abs(y - clockRowY) < dp(20f) -> {
                            AppState.clockInsteadOfEq = !AppState.clockInsteadOfEq
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        }
                        !moved -> if (onGrab(x, y)) animateTo(if (downProgress > 0.5f) 0f else 1f) else animateTo(downProgress)
                        abs(vy) > dp(400f) -> animateTo(if (vy < 0) 1f else 0f)
                        else -> animateTo(if (progress > 0.5f) 1f else 0f)
                    }
                    else -> {}
                }
                mode = Mode.NONE
                activeTimed = null
                invalidate()
            }
        }
        return true
    }

    private fun selectTab(t: Tab) {
        if (t == tab) return
        tab = t
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        invalidate()
    }

    private fun pickWheel(x: Float, y: Float, preview: Boolean) {
        val dx = x - cx
        val dy = y - wheelCy
        var hue = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
        if (hue < 0) hue += 360f
        val sat = min(hypot(dx, dy) / wheelRadius, 1f)
        // Ganz in der Mitte ist es Weiß; dann lieber gleich den Weiß-Knopf markieren
        val color = if (sat < 0.05f) Color.WHITE else Color.HSVToColor(floatArrayOf(hue, sat, 1f))
        AppState.fluidColor = color
        invalidate()
        if (preview) onPick?.invoke()
    }

    private fun slide(x: Float) {
        var t = ((x - left) / (right - left)).coerceIn(0f, 1f)
        // Rastet beim Standard ein
        if (abs(x - defaultX) < dp(8f)) t = AppState.DEFAULT_FLUID_INTENSITY
        if (t == AppState.fluidIntensity) return
        // Einrasten bei „aus“ und beim Standard spürbar machen
        if (t == 0f || t == AppState.DEFAULT_FLUID_INTENSITY) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        AppState.fluidIntensity = t
        invalidate()
    }

    /** Stufen-Slider: nächstgelegene Stufe, jede neue Stufe ist spürbar. */
    private fun step(s: TimedSetting, x: Float) {
        val f = ((x - left) / (right - left)).coerceIn(0f, 1f)
        val i = (f * s.steps.lastIndex).roundToInt()
        if (i == s.index) return
        s.setSeconds(s.steps[i])
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        invalidate()
    }

    private fun toggle(s: TimedSetting) {
        s.setEnabled(!s.enabled())
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        invalidate()
    }

    private fun pick(color: Int?) {
        AppState.fluidColor = color
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        invalidate()
        onPick?.invoke()
    }

    private fun pickPreset(index: Int) {
        if (index == AppState.spectrumPreset) return
        AppState.spectrumPreset = index
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        invalidate()
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = (250 * abs(target - progress)).toLong().coerceAtLeast(120)
            interpolator = DecelerateInterpolator()
            addUpdateListener { progress = it.animatedValue as Float }
            start()
        }
    }
}
