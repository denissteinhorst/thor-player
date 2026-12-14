// SPDX-License-Identifier: 0BSD
package dev.steinhorst.thorplayer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/**
 * Schnellmenü per langem Druck auf die laufende Visualisierung: Darstellung dieses Bildschirms und Farbprofil
 * wählen, wirkt sofort. Antippen außerhalb schließt es, ebenso ein paar Sekunden ohne Berührung.
 * [bottom]: unterer Bildschirm ([AppState.vizBottomStyle]), sonst oben ([AppState.vizTopStyle]).
 */
@SuppressLint("ViewConstructor")
class VizQuickMenu(context: Context, private val bottom: Boolean) : View(context) {

    /** Nach einer Wahl der Darstellung (oben: von der Uhr auf die Visualisierung wechseln). */
    var onStylePicked: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(238, 18, 18, 18) }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val swatchPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = dp(2f)
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(142, 142, 147)
        textSize = dp(12f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(14f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val nameText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(11f)
        textAlign = Paint.Align.CENTER
        color = Color.rgb(200, 200, 204)
    }

    private val styles = VizStyle.values()
    private val panel = RectF()
    private val pills = Array(styles.size) { RectF() }
    private val swatches = Array(SpectrumPreset.ALL.size) { RectF() }
    private var headStyleY = 0f
    private var headColorY = 0f

    init {
        visibility = GONE
        alpha = 0f
    }

    val isOpen get() = visibility == VISIBLE

    private val autoClose = Runnable { close() }

    fun open() {
        if (isOpen) return
        Log.i(TAG, "quick menu: open (${if (bottom) "bottom" else "top"})")
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        bringToFront()
        visibility = VISIBLE
        scaleX = 0.96f; scaleY = 0.96f
        animate().cancel()
        animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160).start()
        restartTimer()
        invalidate()
    }

    fun close() {
        if (!isOpen) return
        removeCallbacks(autoClose)
        animate().cancel()
        animate().alpha(0f).setDuration(180).withEndAction { visibility = GONE }.start()
    }

    private fun restartTimer() {
        removeCallbacks(autoClose)
        postDelayed(autoClose, AUTO_CLOSE_MS)
    }

    private fun currentStyle(): VizStyle? =
        if (bottom) (if (AppState.vizBottom) AppState.vizBottomStyle ?: VizStyle.FLUID else null) else AppState.vizTopStyle

    private fun currentPreset() = AppState.activePreset

    /** Lage von Fläche, Pillen und Farbfeldern für die aktuelle Größe. */
    private fun layout() {
        val pad = dp(18f)
        val pw = min(width - dp(24f), dp(560f))
        val cols = 4
        val gap = dp(8f)
        val pillW = (pw - 2 * pad - (cols - 1) * gap) / cols
        val pillH = dp(40f)
        val pillRows = (styles.size + cols - 1) / cols
        val swCols = 5
        val swCell = (pw - 2 * pad) / swCols
        val swRows = (swatches.size + swCols - 1) / swCols
        val swH = dp(62f)
        val headH = dp(26f)
        val ph = pad + headH + pillRows * pillH + (pillRows - 1) * gap + dp(14f) + headH + swRows * swH + pad - dp(6f)
        val left = (width - pw) / 2
        val top = (height - ph) / 2
        panel.set(left, top, left + pw, top + ph)
        var y = top + pad
        headStyleY = y + dp(12f)
        y += headH
        for (i in styles.indices) {
            val r = i / cols
            val c = i % cols
            val x = left + pad + c * (pillW + gap)
            val py = y + r * (pillH + gap)
            pills[i].set(x, py, x + pillW, py + pillH)
        }
        y += pillRows * pillH + (pillRows - 1) * gap + dp(14f)
        headColorY = y + dp(12f)
        y += headH
        for (i in swatches.indices) {
            val r = i / swCols
            val c = i % swCols
            val x = left + pad + c * swCell
            swatches[i].set(x, y + r * swH, x + swCell, y + (r + 1) * swH)
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (width == 0) return
        layout()
        // Bild dahinter leicht abdunkeln
        canvas.drawColor(Color.argb(90, 0, 0, 0))
        canvas.drawRoundRect(panel, dp(18f), dp(18f), panelPaint)
        canvas.drawText("DARSTELLUNG ${if (bottom) "UNTEN" else "OBEN"}", panel.left + dp(20f), headStyleY, headPaint)
        val sel = currentStyle()
        for (i in styles.indices) {
            val r = pills[i]
            val on = styles[i] == sel
            pillPaint.color = if (on) Color.WHITE else Color.rgb(44, 44, 46)
            canvas.drawRoundRect(r, r.height() / 2, r.height() / 2, pillPaint)
            pillText.color = if (on) Color.BLACK else Color.WHITE
            canvas.drawText(styles[i].label, r.centerX(), r.centerY() - (pillText.ascent() + pillText.descent()) / 2, pillText)
        }
        canvas.drawText("FARBPROFIL", panel.left + dp(20f), headColorY, headPaint)
        val preset = currentPreset()
        val rad = dp(16f)
        for (i in swatches.indices) {
            val r = swatches[i]
            val cx = r.centerX()
            val cy = r.top + rad + dp(6f)
            val colors = SpectrumPreset.previewColors(context, i).let { if (it.size >= 2) it else intArrayOf(it[0], it[0]) }
            swatchPaint.shader = LinearGradient(cx - rad, cy + rad, cx + rad, cy - rad, colors, null, Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, rad, swatchPaint)
            if (i == preset) canvas.drawCircle(cx, cy, rad + dp(4f), ringPaint)
            canvas.drawText(SpectrumPreset.ALL[i].name, cx, cy + rad + dp(17f), nameText)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isOpen) return false
        restartTimer()
        if (e.actionMasked != MotionEvent.ACTION_UP) return true
        val x = e.x
        val y = e.y
        if (!panel.contains(x, y)) { close(); return true }
        for (i in styles.indices) if (pills[i].contains(x, y)) {
            val s = styles[i]
            Log.i(TAG, "quick menu: style $s (${if (bottom) "bottom" else "top"})")
            if (bottom) { AppState.vizBottom = true; AppState.vizBottomStyle = s } else AppState.vizTopStyle = s
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onStylePicked?.invoke()
            invalidate()
            return true
        }
        for (i in swatches.indices) if (swatches[i].contains(x, y)) {
            Log.i(TAG, "quick menu: preset ${SpectrumPreset.ALL[i].name}")
            if (AppState.quietMode) AppState.quietPreset = i else AppState.spectrumPreset = i
            StickLights.preview()
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            invalidate()
            return true
        }
        return true
    }

    companion object {
        const val AUTO_CLOSE_MS = 6000L
    }
}
