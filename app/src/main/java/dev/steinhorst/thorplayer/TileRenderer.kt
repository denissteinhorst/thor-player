package dev.steinhorst.thorplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Farbton pro Sender, leicht variiert je Variante. */
fun stationColor(col: Int, columns: Int, row: Int): Int {
    val hue = (360f * col / columns.coerceAtLeast(1) + (row % 5 - 2) * 6f + 360f) % 360f
    return Color.HSVToColor(floatArrayOf(hue, 0.7f, 0.72f))
}

/** Breite der mittleren Karussell-Kachel: 1 große (1.4x) + 2 kleine + 2 halbe kleine + 4 Abstände = Breite. */
fun centerTileWidth(viewWidth: Float, gap: Float): Float = (viewWidth - 4 * gap) / 4.4f * 1.4f

/** Zeichnet eine Senderkachel (gemeinsam für Karussell und Favoriten-Grid). */
class TileRenderer(context: Context) {

    private val density = context.resources.displayMetrics.density
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val variantPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val path = Path()
    private val logos = Logos(context)
    private val logoPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val logoSrc = Rect()
    private val scrimPaint = Paint()

    /**
     * Kachel der Größe [w]×[h], zentriert um (0, 0).
     * [playState] nur setzen, wenn diese Kachel gerade abgespielt wird.
     * [hold] 0..1 = Fortschritt beim Gedrückthalten.
     */
    fun draw(
        canvas: Canvas, w: Float, h: Float, color: Int, variant: Variant,
        alpha: Float = 1f, saturation: Float = 1f, favorite: Boolean = false,
        playState: RadioPlayer.State? = null, hold: Float = 0f,
    ) {
        val a = (alpha * 255).roundToInt()
        rect.set(-w / 2, -h / 2, w / 2, h / 2)
        boxPaint.color = desaturate(color, saturation)
        boxPaint.alpha = a
        val radius = h * 0.07f
        canvas.drawRoundRect(rect, radius, radius, boxPaint)

        val maxText = w * 0.86f
        val logo = logos.forVariant(variant)
        if (logo != null) {
            drawLogo(canvas, logo, w, h, radius, a, saturation)
            // Variantenname auf dezentem Verlauf, damit er über jedem Logo lesbar bleibt
            scrimPaint.shader = android.graphics.LinearGradient(
                0f, h * 0.18f, 0f, h / 2, Color.TRANSPARENT, Color.argb(170, 0, 0, 0), android.graphics.Shader.TileMode.CLAMP,
            )
            scrimPaint.alpha = a
            canvas.save()
            canvas.clipPath(roundPath(w, h, radius))
            canvas.drawRect(-w / 2, h * 0.18f, w / 2, h / 2, scrimPaint)
            canvas.restore()
        } else {
            fitText(namePaint, variant.station, maxText, h * 0.16f)
            namePaint.alpha = a
            canvas.drawText(variant.station, 0f, -h * 0.22f, namePaint)
        }
        fitText(variantPaint, variant.name, maxText, h * 0.11f)
        variantPaint.alpha = (alpha * 220).roundToInt()
        canvas.drawText(variant.name, 0f, h * 0.40f, variantPaint)

        if (favorite) drawStar(canvas, w / 2 - h * 0.13f, -h / 2 + h * 0.13f, h * 0.065f, alpha)
        if (playState != null && playState != RadioPlayer.State.IDLE && playState != RadioPlayer.State.PAUSED) {
            drawPlayButton(canvas, h, playState, alpha)
        }
        if (hold > 0f) {
            val r = h * 0.2f
            val cy = h * 0.06f
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            paint.alpha = (alpha * 90).roundToInt()
            rect.set(-r, cy - r, r, cy + r)
            canvas.drawArc(rect, -90f, 360f * hold, true, paint)
        }
    }

    /**
     * Logo füllt die Kachel (Seitenverhältnis bleibt erhalten); freie Ränder bekommen
     * die Hintergrundfarbe des Logos.
     */
    private fun drawLogo(canvas: Canvas, logo: Bitmap, w: Float, h: Float, radius: Float, a: Int, saturation: Float) {
        paint.style = Paint.Style.FILL
        paint.color = desaturate(logos.backgroundOf(logo), saturation)
        paint.alpha = a
        rect.set(-w / 2, -h / 2, w / 2, h / 2)
        canvas.drawRoundRect(rect, radius, radius, paint)

        val scale = minOf(w / logo.width, h / logo.height)
        val lw = logo.width * scale
        val lh = logo.height * scale
        logoSrc.set(0, 0, logo.width, logo.height)
        rect.set(-lw / 2, -lh / 2, lw / 2, lh / 2)
        logoPaint.alpha = a
        logoPaint.colorFilter = if (saturation < 1f) {
            android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply { setSaturation(saturation) })
        } else null
        canvas.save()
        canvas.clipPath(roundPath(w, h, radius))
        canvas.drawBitmap(logo, logoSrc, rect, logoPaint)
        canvas.restore()
    }

    private val clipPath = Path()

    /** Abgerundete Kachelform zum Beschneiden. */
    private fun roundPath(w: Float, h: Float, radius: Float): Path {
        clipPath.reset()
        clipPath.addRoundRect(-w / 2, -h / 2, w / 2, h / 2, radius, radius, Path.Direction.CW)
        return clipPath
    }

    /** Play-Button: Dreieck beim Spielen, drehender Bogen beim Puffern, ! bei Fehler. */
    private fun drawPlayButton(canvas: Canvas, h: Float, state: RadioPlayer.State, alpha: Float) {
        val r = h * 0.15f
        val cy = h * 0.06f
        paint.style = Paint.Style.FILL
        paint.color = Color.BLACK
        paint.alpha = (alpha * 110).roundToInt()
        canvas.drawCircle(0f, cy, r, paint)
        paint.color = Color.WHITE
        paint.alpha = (alpha * 255).roundToInt()
        when (state) {
            RadioPlayer.State.PLAYING, RadioPlayer.State.BUFFERING -> {
                val s = r * 0.45f
                path.reset()
                path.moveTo(-s * 0.7f, cy - s)
                path.lineTo(s * 1.1f, cy)
                path.lineTo(-s * 0.7f, cy + s)
                path.close()
                canvas.drawPath(path, paint)
                if (state == RadioPlayer.State.BUFFERING) {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 3 * density
                    paint.strokeCap = Paint.Cap.ROUND
                    val angle = (SystemClock.uptimeMillis() % 1000) * 0.36f
                    rect.set(-r, cy - r, r, cy + r)
                    canvas.drawArc(rect, angle, 90f, false, paint)
                }
            }
            RadioPlayer.State.ERROR -> {
                paint.textAlign = Paint.Align.CENTER
                paint.textSize = r * 1.3f
                paint.isFakeBoldText = true
                canvas.drawText("!", 0f, cy + r * 0.45f, paint)
            }
            RadioPlayer.State.IDLE, RadioPlayer.State.PAUSED -> {}
        }
    }

    private fun drawStar(canvas: Canvas, cx: Float, cy: Float, r: Float, alpha: Float) {
        path.reset()
        for (i in 0 until 10) {
            val radius = if (i % 2 == 0) r else r * 0.45f
            val angle = Math.toRadians(-90.0 + i * 36.0)
            val x = cx + radius * cos(angle).toFloat()
            val y = cy + radius * sin(angle).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.alpha = (alpha * 255).roundToInt()
        canvas.drawPath(path, paint)
    }

    /** Mischt eine Farbe mit ihrem Grauwert; saturation 0 = schwarz-weiß. */
    private fun desaturate(color: Int, saturation: Float): Int {
        if (saturation >= 1f) return color
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        val gray = 0.299f * r + 0.587f * g + 0.114f * b
        fun mix(c: Int) = (gray + (c - gray) * saturation).roundToInt()
        return Color.rgb(mix(r), mix(g), mix(b))
    }

    private fun fitText(paint: Paint, text: String, maxWidth: Float, size: Float) {
        paint.textSize = size
        val w = paint.measureText(text)
        if (w > maxWidth) paint.textSize = size * maxWidth / w
    }
}
