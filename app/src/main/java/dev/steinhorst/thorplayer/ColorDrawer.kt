package dev.steinhorst.thorplayer

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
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
import kotlin.math.sin

/**
 * Hochziehbare Schublade unten mittig: Farbe des Flüssigkeits-Effekts aus einem Farbrad wählen,
 * links „Regenbogen“ (zufällig wechselnd), rechts „Weiß“, darunter die Intensität (ganz links = aus, Strich = Standard,
 * „Zurücksetzen“ springt dorthin). Geschlossen ist nur der Griff berührbar,
 * alle anderen Berührungen gehen ans Touchpad darunter.
 */
class ColorDrawer(context: Context) : View(context) {

    /** Wird nach jeder Auswahl aufgerufen (für einen Farbstoß als Vorschau). */
    var onPick: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val panelHeight = dp(320f)
    private val grabHeight = dp(32f)
    private val wheelRadius = dp(100f)
    private val chipRadius = dp(28f)
    private val chipOffset = dp(190f)

    /** 0 = zu, 1 = offen. */
    private var progress = 0f
        set(value) { field = value; invalidate() }
    private var animator: ValueAnimator? = null

    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(22, 22, 22) }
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
    private val wheelCy get() = panelTop + grabHeight + dp(12f) + wheelRadius
    private val sliderY get() = wheelCy + wheelRadius + dp(36f)
    private val sliderLeft get() = cx - chipOffset
    private val sliderRight get() = cx + chipOffset
    private val defaultX get() = sliderLeft + (sliderRight - sliderLeft) * AppState.DEFAULT_FLUID_INTENSITY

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
        val lx = cx - chipOffset
        val rx = cx + chipOffset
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
        val tx = sliderLeft + (sliderRight - sliderLeft) * t
        fillPaint.color = Color.WHITE
        fillPaint.alpha = (60 * a).toInt()
        canvas.drawRoundRect(sliderLeft, sy - th, sliderRight, sy + th, th, th, fillPaint)
        // Standard-Markierung
        val dx = defaultX
        fillPaint.alpha = (140 * a).toInt()
        canvas.drawRoundRect(dx - dp(1f), sy - dp(7f), dx + dp(1f), sy + dp(7f), dp(1f), dp(1f), fillPaint)
        val ty = sy - dp(24f)
        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("Intensität", sliderLeft, ty, labelPaint)
        labelPaint.textAlign = Paint.Align.RIGHT
        labelPaint.alpha = ((if (t == AppState.DEFAULT_FLUID_INTENSITY) 70 else 200) * a).toInt()
        canvas.drawText("Zurücksetzen", sliderRight, ty, labelPaint)
        labelPaint.textAlign = Paint.Align.CENTER
        fillPaint.alpha = alpha
        canvas.drawRoundRect(sliderLeft, sy - th, tx, sy + th, th, th, fillPaint)
        if (t > 0f) {
            canvas.drawCircle(tx, sy, dp(11f), fillPaint)
        } else {
            fillPaint.color = panelPaint.color
            canvas.drawCircle(tx, sy, dp(11f), fillPaint)
            drawRing(canvas, tx, sy, dp(10f), alpha)
        }
    }

    private fun drawRing(canvas: Canvas, x: Float, y: Float, r: Float, alpha: Int) {
        ringPaint.alpha = alpha
        canvas.drawCircle(x, y, r, ringPaint)
    }

    // --- Berührung ---

    /** WHEEL/SLIDER_PENDING: Finger auf Rad bzw. Slider, aber noch unklar, ob gewählt oder zugeklappt wird. */
    private enum class Mode { NONE, DRAG, WHEEL_PENDING, WHEEL, SLIDER_PENDING, SLIDER, RESET, OUTSIDE }
    private var mode = Mode.NONE
    private val dragging get() = mode == Mode.DRAG
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var downProgress = 0f
    private var moved = false
    private var velocity: VelocityTracker? = null

    private fun onGrab(x: Float, y: Float) = abs(x - cx) < dp(100f) && y > panelTop - dp(8f) && y < panelTop + grabHeight + dp(4f)
    private fun onWheel(x: Float, y: Float) = hypot(x - cx, y - wheelCy) < wheelRadius + dp(8f)
    private fun onSlider(x: Float, y: Float) = abs(y - sliderY) < dp(18f) && x > sliderLeft - dp(24f) && x < sliderRight + dp(24f)
    private fun onReset(x: Float, y: Float) = y > sliderY - dp(52f) && y < sliderY - dp(14f) && x > sliderRight - dp(120f) && x < sliderRight + dp(24f)
    private fun onChip(x: Float, y: Float, chipX: Float) = hypot(x - chipX, y - wheelCy) < chipRadius + dp(16f)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.x
        val y = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Geschlossen: nur der Griff gehört der Schublade, der Rest dem Touchpad
                if (progress == 0f && !onGrab(x, y)) return false
                animator?.cancel()
                downX = x; downY = y
                downProgress = progress
                moved = false
                velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                mode = when {
                    y < panelTop - dp(8f) -> Mode.OUTSIDE
                    onWheel(x, y) && progress == 1f -> Mode.WHEEL_PENDING
                    onSlider(x, y) && progress == 1f -> Mode.SLIDER_PENDING
                    onReset(x, y) && progress == 1f -> Mode.RESET
                    else -> Mode.DRAG
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(e)
                if (abs(x - downX) > touchSlop || abs(y - downY) > touchSlop) moved = true
                // Erste Bewegung entscheidet: nach unten = zuklappen, sonst wählen
                if (moved && (mode == Mode.WHEEL_PENDING || mode == Mode.SLIDER_PENDING)) {
                    val closing = y - downY > abs(x - downX)
                    mode = when {
                        closing -> Mode.DRAG
                        mode == Mode.WHEEL_PENDING -> Mode.WHEEL.also { pickWheel(x, y, preview = true) }
                        else -> Mode.SLIDER
                    }
                }
                when (mode) {
                    Mode.DRAG -> if (moved) progress = (downProgress + (downY - y) / (panelHeight - grabHeight)).coerceIn(0f, 1f)
                    Mode.WHEEL -> pickWheel(x, y, preview = false)
                    Mode.SLIDER -> slide(x)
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
                    Mode.RESET -> if (up && !moved && AppState.fluidIntensity != AppState.DEFAULT_FLUID_INTENSITY) {
                        AppState.fluidIntensity = AppState.DEFAULT_FLUID_INTENSITY
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onPick?.invoke()
                    }
                    Mode.DRAG -> when {
                        !moved && up && progress == 1f && onChip(x, y, cx - chipOffset) -> pick(null)
                        !moved && up && progress == 1f && onChip(x, y, cx + chipOffset) -> pick(Color.WHITE)
                        !moved -> if (onGrab(x, y)) animateTo(if (downProgress > 0.5f) 0f else 1f) else animateTo(downProgress)
                        abs(vy) > dp(400f) -> animateTo(if (vy < 0) 1f else 0f)
                        else -> animateTo(if (progress > 0.5f) 1f else 0f)
                    }
                    else -> {}
                }
                mode = Mode.NONE
                invalidate()
            }
        }
        return true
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
        var t = ((x - sliderLeft) / (sliderRight - sliderLeft)).coerceIn(0f, 1f)
        // Rastet beim Standard ein
        if (abs(x - defaultX) < dp(8f)) t = AppState.DEFAULT_FLUID_INTENSITY
        if (t == AppState.fluidIntensity) return
        // Einrasten bei „aus“ und beim Standard spürbar machen
        if (t == 0f || t == AppState.DEFAULT_FLUID_INTENSITY) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        AppState.fluidIntensity = t
        invalidate()
    }

    private fun pick(color: Int?) {
        AppState.fluidColor = color
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        invalidate()
        onPick?.invoke()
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
