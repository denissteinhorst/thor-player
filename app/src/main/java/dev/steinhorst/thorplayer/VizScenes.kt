// SPDX-License-Identifier: 0BSD
package dev.steinhorst.thorplayer

import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/** Darstellungen der Visualisierung; oben und unten einzeln wählbar ([AppState.vizTopStyle], [AppState.vizBottomStyle]). */
enum class VizStyle(val label: String) {
    BARS("Balken"),
    /** Fluid-Simulation ([FluidView]); kein Bild in [VizScenes], die Aktivität legt das Fluid darunter. */
    FLUID("Flüssigkeit"),
    RING("Ring"),
    MIRROR("Spiegel"),
    LINE("Linie"),
    RIBBON("Band"),
    PARTICLES("Partikel"),
    HORIZON("Horizont");

    companion object {
        fun byName(name: String?) = values().firstOrNull { it.name == name }
    }
}

/**
 * Die Darstellungen außer den Balken. Alle nehmen die Farben des gewählten Presets ([SpectrumPreset]) und dieselben
 * Pegel je Band wie die Balken ([SpectrumView], 0..1, Index 0 = Bass). Gestaltet wie die LED-Balken: Neon in Schichten
 * (weicher Schein additiv, deckende Farbe, heller Kern), unbeleuchtete Segmente, Spitzenwerte, weiches Glühen.
 * Eigene Umsetzung, keine fremden Vorlagen.
 */
class VizScenes(private val density: Float) {

    private val bars = SpectrumBands.BARS
    private fun dp(v: Float) = v * density

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val path2 = Path()
    private var time = 0f
    private var frame = 0

    // --- Verläufe: je Darstellung passend zum Preset aufgespannt, neu bei anderen Farben oder anderer Größe ---
    // „hot“ = dieselben Farben, stark aufgehellt: der helle Kern einer Neonröhre bzw. LED

    private var shaderKey: Any? = null
    private var mid = Color.WHITE
    private var midHot = Color.WHITE
    /** Ringsum; waagerechte Presets links -> rechts (oben und unten gleich), senkrechte unten -> oben. */
    private var sweep: Shader? = null
    private var sweepHot: Shader? = null
    /** Von beiden Rändern zur Mitte (Linie, Band). */
    private var edge: Shader? = null
    private var edgeHot: Shader? = null
    /** Spiegel und Horizont: senkrechte Presets vom Horizont nach oben, sonst vom Rand zur Mitte. */
    private var wall: Shader? = null
    private var wallHot: Shader? = null
    /** [wall] nach unten ausblendend (Spiegelungen), nach oben ausblendend (Fläche) und Boden (nach vorn heller). */
    private var wallReflect: Shader? = null
    private var wallFill: Shader? = null
    private var grid: Shader? = null
    private var gridHot: Shader? = null
    /** Ganze Fläche wie die Balken (Partikel). */
    private var area: Shader? = null
    private var areaHot: Shader? = null
    /** Weiches Licht im Ring und hinter dem Horizont. */
    private var ringGlow: Shader? = null
    private var sun: Shader? = null

    private fun lighten(c: Int, t: Float) = Color.rgb(
        (Color.red(c) + (255 - Color.red(c)) * t).toInt(),
        (Color.green(c) + (255 - Color.green(c)) * t).toInt(),
        (Color.blue(c) + (255 - Color.blue(c)) * t).toInt(),
    )

    private fun withAlpha(c: Int, a: Int) = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))

    /** [base] mit einem Deckkraft-Verlauf von ([x0], [y0]) mit [a0] nach ([x1], [y1]) mit [a1]. */
    private fun masked(base: Shader, x0: Float, y0: Float, x1: Float, y1: Float, a0: Int, a1: Int): Shader =
        ComposeShader(base, LinearGradient(x0, y0, x1, y1, Color.argb(a0, 255, 255, 255), Color.argb(a1, 255, 255, 255),
            Shader.TileMode.CLAMP), PorterDuff.Mode.DST_IN)

    private fun updateShaders(w: Int, h: Int, colors: IntArray, direction: SpectrumPreset.Direction) {
        val key = listOf(w, h, direction, colors.toList())
        if (key == shaderKey) return
        shaderKey = key
        val cols = if (colors.size >= 2) colors else IntArray(2) { colors.firstOrNull() ?: Color.WHITE }
        val hot = IntArray(cols.size) { lighten(cols[it], HOT) }
        mid = cols[cols.size / 2]
        midHot = hot[hot.size / 2]
        val fw = w.toFloat()
        val fh = h.toFloat()
        val cx = fw / 2
        val cy = fh / 2
        val vertical = direction == SpectrumPreset.Direction.VERTICAL
        // Geschlossen: hin und wieder zurück, damit keine Kante entsteht
        fun closed(c: IntArray) = c + c.reversedArray().copyOfRange(1, c.size)
        val rot = Matrix().apply { setRotate(if (vertical) 90f else 180f, cx, cy) }
        sweep = SweepGradient(cx, cy, closed(cols), null).apply { setLocalMatrix(rot) }
        sweepHot = SweepGradient(cx, cy, closed(hot), null).apply { setLocalMatrix(rot) }
        edge = LinearGradient(0f, 0f, cx, 0f, cols, null, Shader.TileMode.MIRROR)
        edgeHot = LinearGradient(0f, 0f, cx, 0f, hot, null, Shader.TileMode.MIRROR)
        val horizon = fh * HORIZON_Y
        val top = PAD_DP * density
        val w0 = if (vertical) LinearGradient(0f, horizon, 0f, top, cols, null, Shader.TileMode.MIRROR) else edge!!
        val w1 = if (vertical) LinearGradient(0f, horizon, 0f, top, hot, null, Shader.TileMode.MIRROR) else edgeHot!!
        wall = w0
        wallHot = w1
        wallReflect = masked(w0, 0f, horizon, 0f, horizon + (fh - horizon) * 0.8f, 120, 0)
        wallFill = masked(w0, 0f, horizon, 0f, top, 150, 0)
        grid = masked(w0, 0f, horizon, 0f, fh, 10, 255)
        gridHot = masked(w1, 0f, horizon, 0f, fh, 0, 200)
        area = when (direction) {
            SpectrumPreset.Direction.DIAGONAL -> LinearGradient(0f, fh, fw, fh * 0.2f, cols, null, Shader.TileMode.CLAMP)
            SpectrumPreset.Direction.VERTICAL -> LinearGradient(0f, fh, 0f, 0f, cols, null, Shader.TileMode.CLAMP)
            SpectrumPreset.Direction.HORIZONTAL -> LinearGradient(0f, 0f, fw, 0f, cols, null, Shader.TileMode.CLAMP)
        }
        areaHot = when (direction) {
            SpectrumPreset.Direction.DIAGONAL -> LinearGradient(0f, fh, fw, fh * 0.2f, hot, null, Shader.TileMode.CLAMP)
            SpectrumPreset.Direction.VERTICAL -> LinearGradient(0f, fh, 0f, 0f, hot, null, Shader.TileMode.CLAMP)
            SpectrumPreset.Direction.HORIZONTAL -> LinearGradient(0f, 0f, fw, 0f, hot, null, Shader.TileMode.CLAMP)
        }
        val r = min(fw, fh) * RING_RADIUS * 0.86f
        ringGlow = RadialGradient(cx, cy, r, intArrayOf(Color.TRANSPARENT, withAlpha(mid, 40), withAlpha(mid, 255)),
            floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
        sun = RadialGradient(cx, horizon, fw * 0.55f, intArrayOf(withAlpha(midHot, 255), withAlpha(mid, 110), Color.TRANSPARENT),
            floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP)
    }

    /**
     * Neonröhre: breiter und schmaler Schein (additiv, Überlagerungen werden heller), deckende Farbe, heller Kern.
     * [draw] malt die Form mit dem übergebenen Stift.
     */
    private inline fun neon(width: Float, base: Shader?, hot: Shader?, strength: Float = 1f, draw: (Paint) -> Unit) {
        val k = strength.coerceIn(0f, 2f)
        line.shader = base
        line.blendMode = BlendMode.PLUS
        line.strokeWidth = width * 6f
        line.alpha = (22 * k).toInt()
        draw(line)
        line.strokeWidth = width * 2.6f
        line.alpha = (60 * k).toInt()
        draw(line)
        line.blendMode = null
        line.strokeWidth = width
        line.alpha = 255
        draw(line)
        line.shader = hot
        line.strokeWidth = width * 0.4f
        line.alpha = 230
        draw(line)
    }

    /** Pegel an der Stelle [t] (0 = tiefstes, 1 = höchstes Band), zwischen den Bändern weich. */
    private fun bandAt(level: FloatArray, t: Float): Float {
        val f = t.coerceIn(0f, 1f) * (bars - 1)
        val i = f.toInt().coerceAtMost(bars - 2)
        val k = f - i
        return level[i] * (1 - k) + level[i + 1] * k
    }

    private fun avg(level: FloatArray, from: Int, to: Int): Float {
        var s = 0f
        for (i in from until to) s += level[i]
        return s / (to - from)
    }

    /** Weich nachgeführte Pegel für Bass, Mitten, Höhen (schnell hoch, langsamer runter). */
    private var low = 0f
    private var mids = 0f
    private var high = 0f
    private fun follow(old: Float, new: Float, dt: Float) =
        old + (new - old) * min(1f, dt * if (new > old) 18f else 5f)

    /** Bass-Puls (beliebiger Thread): die Partikel bekommen einen Stoß. */
    @Volatile private var pendingKick = 0f

    fun kick(power: Float, punch: Float) {
        pendingKick = max(pendingKick, (0.4f + 0.6f * power.coerceIn(0f, 1f)) * (1f + punch.coerceIn(0f, 1f)))
    }

    fun reset() {
        count = 0
        low = 0f; mids = 0f; high = 0f
        pendingKick = 0f
        histCount = 0
    }

    fun draw(
        style: VizStyle, canvas: Canvas, w: Int, h: Int, level: FloatArray, peak: FloatArray, dt: Float,
        colors: IntArray, direction: SpectrumPreset.Direction, @Suppress("UNUSED_PARAMETER") presetShader: Shader?,
        preset: SpectrumPreset, glow: (Canvas, (Canvas) -> Unit) -> Unit,
    ) {
        if (w <= 0 || h <= 0) return
        updateShaders(w, h, colors, direction)
        time += dt
        frame++
        low = follow(low, avg(level, 0, 8), dt)
        mids = follow(mids, avg(level, 8, 20), dt)
        high = follow(high, avg(level, 20, bars), dt)
        when (style) {
            VizStyle.RING -> drawRing(canvas, w, h, level, peak, dt, preset, glow)
            VizStyle.MIRROR -> drawMirror(canvas, w, h, level, peak, preset, glow)
            VizStyle.LINE -> drawLine(canvas, w, h, dt, glow)
            VizStyle.RIBBON -> drawRibbon(canvas, w, h, dt, glow)
            VizStyle.PARTICLES -> drawParticles(canvas, w, h, level, dt, glow)
            VizStyle.HORIZON -> drawHorizon(canvas, w, h, level, peak, dt, glow)
            VizStyle.BARS, VizStyle.FLUID -> {}
        }
    }

    // --- Ring: Neonring, ringsum LED-Strahlen aus Segmenten (Bass unten, beide Seiten gleich) mit Spitzenwerten ---

    private var ringRot = 0f
    private var ringLit = FloatArray(0)
    private var ringCap = FloatArray(0)
    private val ringGhost = Array(GHOST_ROWS) { FloatArray(0) }
    private val ringGhostN = IntArray(GHOST_ROWS)

    private fun seg(arr: FloatArray, i: Int, cx: Float, cy: Float, c: Float, s: Float, ra: Float, rb: Float): Int {
        arr[i] = cx + c * ra; arr[i + 1] = cy + s * ra
        arr[i + 2] = cx + c * rb; arr[i + 3] = cy + s * rb
        return i + 4
    }

    private fun drawRing(
        canvas: Canvas, w: Int, h: Int, level: FloatArray, peak: FloatArray, dt: Float, preset: SpectrumPreset,
        glow: (Canvas, (Canvas) -> Unit) -> Unit,
    ) {
        val cx = w / 2f
        val cy = h / 2f
        val minD = min(w, h).toFloat()
        val r = minD * RING_RADIUS * (1f + 0.06f * low)
        ringRot = (ringRot + dt * RING_TURN_DEG_PER_S) % 360f
        val r0 = r * 1.17f
        val segLen = max(dp(3f), minD * 0.011f)
        val stepR = segLen * 1.65f
        val segs = max(4, ((minD * 0.5f - r0 - dp(PAD_DP.toFloat())) / stepR).toInt())
        val n = RING_SPOKES
        val spokeW = (2 * PI.toFloat() * r0 / n) * 0.55f
        if (ringLit.size < n * segs * 4) {
            ringLit = FloatArray(n * segs * 4)
            for (g in 0 until GHOST_ROWS) ringGhost[g] = FloatArray(n * 4)
        }
        if (ringCap.size < n * 4) ringCap = FloatArray(n * 4)
        var ln = 0
        var cn = 0
        ringGhostN.fill(0)
        for (i in 0 until n) {
            val u = i.toFloat() / n
            val t = if (u < 0.5f) u * 2 else (1 - u) * 2
            val a = Math.toRadians(90.0 + ringRot + u * 360.0).toFloat()
            val c = cos(a)
            val s = sin(a)
            val lit = (bandAt(level, t) * segs).toInt()
            for (k in 0 until lit) ln = seg(ringLit, ln, cx, cy, c, s, r0 + k * stepR, r0 + k * stepR + segLen)
            for (g in 0 until GHOST_ROWS) {
                val k = lit + g
                if (k >= segs) break
                ringGhostN[g] = seg(ringGhost[g], ringGhostN[g], cx, cy, c, s, r0 + k * stepR, r0 + k * stepR + segLen)
            }
            val pk = (bandAt(peak, t) * segs).toInt()
            if (pk >= lit && pk < segs) cn = seg(ringCap, cn, cx, cy, c, s, r0 + pk * stepR, r0 + pk * stepR + segLen)
        }
        val ringW = r * (0.05f + 0.03f * low)
        glow(canvas) { gc ->
            line.blendMode = null
            line.shader = sweep
            line.alpha = 255
            line.strokeWidth = spokeW * 2f
            gc.drawLines(ringLit, 0, ln, line)
            line.strokeWidth = ringW * 3f
            gc.drawCircle(cx, cy, r, line)
        }
        // Licht im Ring, pulsiert mit dem Bass
        fill.shader = ringGlow
        fill.blendMode = BlendMode.PLUS
        fill.alpha = (50 + 150 * low).toInt().coerceAtMost(255)
        canvas.drawCircle(cx, cy, r * 0.86f, fill)
        fill.blendMode = null
        // Unbeleuchtete Segmente über dem Pegel, nach außen auslaufend
        line.shader = sweep
        line.blendMode = null
        line.strokeWidth = spokeW
        for (g in 0 until GHOST_ROWS) {
            val f = 1f - g.toFloat() / GHOST_ROWS
            line.alpha = (255 * GHOST_ALPHA * f * f).toInt()
            canvas.drawLines(ringGhost[g], 0, ringGhostN[g], line)
        }
        line.alpha = 255
        canvas.drawLines(ringLit, 0, ln, line)
        line.shader = sweepHot
        line.strokeWidth = spokeW * 0.4f
        line.alpha = 150
        canvas.drawLines(ringLit, 0, ln, line)
        // Spitzenwerte wie bei den Balken
        line.strokeWidth = spokeW
        if (preset.cap != null) { line.shader = null; line.color = preset.cap; line.alpha = 255 }
        else { line.shader = sweep; line.alpha = 140 }
        canvas.drawLines(ringCap, 0, cn, line)
        neon(ringW, sweep, sweepHot, 0.8f + 0.8f * low) { canvas.drawCircle(cx, cy, r, it) }
        neon(dp(1.4f), sweepHot, sweepHot, 0.5f + mids) { canvas.drawCircle(cx, cy, r * 0.86f, it) }
    }

    // --- Spiegel: LED-Wand in Perspektive (außen größer, Bass außen), Raster sichtbar, Spiegelung darunter ---

    private var mirrorKey = 0L
    private var colX = FloatArray(0)
    private var colS = FloatArray(0)
    private var colLit = IntArray(0)
    private var pts = FloatArray(0)

    private fun layoutMirror(w: Int, h: Int) {
        val key = w.toLong() shl 32 or h.toLong()
        if (key == mirrorKey) return
        mirrorKey = key
        val half = w / 2f
        val s0 = dp(MIRROR_DOT_DP)
        val xs = ArrayList<Float>()
        val ss = ArrayList<Float>()
        var x = 0f
        while (true) {
            val sc = s0 * (0.55f + 0.9f * (x / half))
            if (x + sc > half - dp(4f)) break
            xs += x + sc / 2; ss += sc
            x += sc
        }
        colX = xs.toFloatArray()
        colS = ss.toFloatArray()
        colLit = IntArray(colX.size)
        val maxRows = ((h * HORIZON_Y) / (s0 * 0.55f)).toInt() + 2
        pts = FloatArray(maxRows * 4)
    }

    private fun drawMirror(
        canvas: Canvas, w: Int, h: Int, level: FloatArray, peak: FloatArray, preset: SpectrumPreset,
        glow: (Canvas, (Canvas) -> Unit) -> Unit,
    ) {
        layoutMirror(w, h)
        val horizon = h * HORIZON_Y
        val half = w / 2f
        val top = dp(PAD_DP.toFloat())
        val height = horizon - top
        for (c in colX.indices) {
            val rows = (height / colS[c]).toInt()
            colLit[c] = (bandAt(level, 1f - colX[c] / half) * rows).toInt()
        }
        glow(canvas) { gc ->
            fill.shader = wall
            fill.alpha = 255
            fill.blendMode = null
            for (c in colX.indices) {
                val s = colS[c]
                val hgt = colLit[c] * s
                gc.drawRect(half - colX[c] - s / 2, horizon - hgt, half - colX[c] + s / 2, horizon + hgt * 0.4f, fill)
                gc.drawRect(half + colX[c] - s / 2, horizon - hgt, half + colX[c] + s / 2, horizon + hgt * 0.4f, fill)
            }
        }
        for (c in colX.indices) {
            val s = colS[c]
            val xl = half - colX[c]
            val xr = half + colX[c]
            val rows = (height / s).toInt()
            val lit = colLit[c]
            dot.strokeWidth = s * 0.74f
            dot.blendMode = null
            // Unbeleuchtetes Raster: knapp über dem Pegel deutlicher, darüber kaum zu ahnen
            dot.shader = wall
            var n = 0
            for (r in lit + GHOST_ROWS until rows) {
                val y = horizon - (r + 0.5f) * s
                pts[n++] = xl; pts[n++] = y; pts[n++] = xr; pts[n++] = y
            }
            dot.alpha = PANEL_ALPHA
            canvas.drawPoints(pts, 0, n, dot)
            for (g in 0 until GHOST_ROWS) {
                val r = lit + g
                if (r >= rows) break
                val y = horizon - (r + 0.5f) * s
                val f = 1f - g.toFloat() / GHOST_ROWS
                dot.alpha = max(PANEL_ALPHA, (255 * GHOST_ALPHA * f * f).toInt())
                pts[0] = xl; pts[1] = y; pts[2] = xr; pts[3] = y
                canvas.drawPoints(pts, 0, 4, dot)
            }
            // Spiegelung: blendet nach unten aus
            n = 0
            val down = min((lit * 0.65f).toInt(), ((h - horizon) / s).toInt())
            for (k in 0 until down) {
                val y = horizon + (k + 0.5f) * s
                pts[n++] = xl; pts[n++] = y; pts[n++] = xr; pts[n++] = y
            }
            dot.shader = wallReflect
            dot.alpha = 255
            canvas.drawPoints(pts, 0, n, dot)
            // Leuchtende LEDs mit hellem Kern
            n = 0
            for (r in 0 until lit) {
                val y = horizon - (r + 0.5f) * s
                pts[n++] = xl; pts[n++] = y; pts[n++] = xr; pts[n++] = y
            }
            dot.shader = wall
            canvas.drawPoints(pts, 0, n, dot)
            dot.shader = wallHot
            dot.strokeWidth = s * 0.32f
            dot.alpha = 170
            canvas.drawPoints(pts, 0, n, dot)
            // Spitzenwert
            val pk = (bandAt(peak, 1f - colX[c] / half) * rows).toInt()
            if (pk >= lit && pk < rows) {
                val y = horizon - (pk + 0.5f) * s
                pts[0] = xl; pts[1] = y; pts[2] = xr; pts[3] = y
                dot.strokeWidth = s * 0.74f
                if (preset.cap != null) { dot.shader = null; dot.color = preset.cap; dot.alpha = 255 }
                else { dot.shader = wall; dot.alpha = 140 }
                canvas.drawPoints(pts, 0, 4, dot)
            }
        }
        neon(dp(1.1f), edge, edgeHot, 0.5f + low) { canvas.drawLine(0f, horizon, w.toFloat(), horizon, it) }
    }

    // --- Linie: Neonlinie mit Wellenpaket aus Bass, Mitten und Höhen, Nachleuchten und feinen Echos ---

    private var linePhase = 0f
    private var lineYs = FloatArray(0)
    private val hist = Array(LINE_TRAILS) { FloatArray(0) }
    private var histHead = 0
    private var histCount = 0

    private fun waveAt(x: Float, w: Int, h: Int, phase: Float): Float {
        val d = (x - w / 2f) / w
        fun packet(amp: Float, sigma: Float, waves: Float, speed: Float): Float {
            val g = exp(-(d / sigma) * (d / sigma))
            return amp * g * sin(2 * PI.toFloat() * d * waves - phase * speed)
        }
        return packet(h * 0.30f * low, 0.11f + 0.05f * low, 7f, 1f) +
            packet(h * 0.20f * mids, 0.07f, 16f, 1.6f) +
            packet(h * 0.12f * high, 0.04f, 34f, 2.3f)
    }

    private fun pathOf(ys: FloatArray, w: Int, cy: Float, scale: Float) {
        path.reset()
        val n = ys.size
        for (i in 0 until n) {
            val x = i * w / (n - 1f)
            val y = cy + ys[i] * scale
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
    }

    private fun drawLine(canvas: Canvas, w: Int, h: Int, dt: Float, glow: (Canvas, (Canvas) -> Unit) -> Unit) {
        linePhase += LINE_SPEED * dt * (0.4f + low + mids)
        val cy = h / 2f
        val n = (w / dp(2f)).toInt() + 2
        if (lineYs.size != n) {
            lineYs = FloatArray(n)
            for (k in hist.indices) hist[k] = FloatArray(n)
            histCount = 0
        }
        for (i in 0 until n) lineYs[i] = waveAt(i * w / (n - 1f), w, h, linePhase).coerceIn(-h * 0.45f, h * 0.45f)
        // Nachleuchten: frühere Lagen der Welle, je älter desto blasser
        line.blendMode = BlendMode.PLUS
        line.shader = edge
        line.strokeWidth = dp(2f)
        for (k in 0 until histCount) {
            val idx = (histHead - histCount + k + LINE_TRAILS) % LINE_TRAILS
            pathOf(hist[idx], w, cy, 1f)
            line.alpha = (70f * (k + 1) / (LINE_TRAILS + 1)).toInt()
            canvas.drawPath(path, line)
        }
        // Feine Echos: gegenläufig und gedämpft
        line.shader = edgeHot
        line.strokeWidth = dp(1.2f)
        pathOf(lineYs, w, cy, -0.45f)
        line.alpha = 70
        canvas.drawPath(path, line)
        pathOf(lineYs, w, cy, 0.6f)
        line.alpha = 55
        canvas.drawPath(path, line)
        line.blendMode = null
        pathOf(lineYs, w, cy, 1f)
        glow(canvas) { gc ->
            line.blendMode = null
            line.shader = edge
            line.alpha = 255
            line.strokeWidth = dp(12f)
            gc.drawPath(path, line)
        }
        neon(dp(3f), edge, edgeHot, 0.8f + low + mids) { canvas.drawPath(path, it) }
        if (frame % 2 == 0) {
            lineYs.copyInto(hist[histHead])
            histHead = (histHead + 1) % LINE_TRAILS
            histCount = min(histCount + 1, LINE_TRAILS)
        }
    }

    // --- Band: feine Fäden bilden ein sich drehendes Band; wo sie sich bündeln, leuchtet es (additiv) ---

    private var ribbonLines = Array(RIBBON_LEVELS) { FloatArray(0) }
    private val ribbonN = IntArray(RIBBON_LEVELS)
    private var ribbonPrev = FloatArray(0)
    private val sparkle = Array(3) { FloatArray(RIBBON_SPARKS * 2) }
    private val sparkleN = IntArray(3)
    private val dust = FloatArray(RIBBON_DUST * 2)
    private val dustSeed = FloatArray(RIBBON_DUST * 3) { Random.nextFloat() }

    private fun twistAt(fx: Float) = sin(2 * PI.toFloat() * fx * 1.3f + time * 0.6f)

    private fun ribbonY(x: Float, j: Int, w: Int, h: Int): Float {
        val s = j.toFloat() / (RIBBON_STRANDS - 1) - 0.5f
        val fx = x / w
        // Wellen über die ganze Breite: in der Mitte am stärksten, außen sanft weiter
        val d = fx - 0.5f
        val env = 0.35f + 0.65f * exp(-(d / 0.22f) * (d / 0.22f))
        val loud = 0.08f + 0.9f * low + 0.5f * mids
        val wave = sin(2 * PI.toFloat() * fx * 3.2f - linePhase + s * 0.9f) * 0.65f +
            sin(2 * PI.toFloat() * fx * 7.5f - linePhase * 1.7f + s * 1.6f) * 0.35f * (0.3f + mids + high)
        return h / 2f + env * loud * h * 0.28f * wave + s * h * RIBBON_WIDTH * twistAt(fx)
    }

    private fun drawRibbon(canvas: Canvas, w: Int, h: Int, dt: Float, glow: (Canvas, (Canvas) -> Unit) -> Unit) {
        linePhase += LINE_SPEED * dt * 0.6f * (0.5f + low + mids)
        val n = (w / dp(5f)).toInt() + 2
        val need = RIBBON_STRANDS * n * 4
        if (ribbonLines[0].size < need) ribbonLines = Array(RIBBON_LEVELS) { FloatArray(need) }
        if (ribbonPrev.size < n) ribbonPrev = FloatArray(n)
        ribbonN.fill(0)
        for (j in 0 until RIBBON_STRANDS) {
            val s = j.toFloat() / (RIBBON_STRANDS - 1) - 0.5f
            val edgeBoost = 0.55f + 0.45f * (2 * abs(s))
            for (i in 0 until n) {
                val x = i * w / (n - 1f)
                val y = ribbonY(x, j, w, h)
                if (i > 0) {
                    val px = (i - 1) * w / (n - 1f)
                    // Wo das Band sich dreht und die Fäden zusammenlaufen, leuchtet es heller
                    val tw = abs(twistAt((px + x) / 2 / w))
                    val bright = (0.2f + 0.8f * (1 - tw) * (1 - tw)) * edgeBoost
                    val b = (bright * RIBBON_LEVELS).toInt().coerceIn(0, RIBBON_LEVELS - 1)
                    val arr = ribbonLines[b]
                    var k = ribbonN[b]
                    arr[k++] = px; arr[k++] = ribbonPrev[i - 1]; arr[k++] = x; arr[k++] = y
                    ribbonN[b] = k
                }
                ribbonPrev[i] = y
            }
        }
        glow(canvas) { gc ->
            path.reset()
            var x = 0f
            path.moveTo(0f, ribbonY(0f, RIBBON_STRANDS / 2, w, h))
            while (x <= w) { path.lineTo(x, ribbonY(x, RIBBON_STRANDS / 2, w, h)); x += dp(10f) }
            line.blendMode = null
            line.shader = edge
            line.alpha = 255
            line.strokeWidth = h * RIBBON_WIDTH * 0.7f
            gc.drawPath(path, line)
        }
        // Staub im Hintergrund, treibt langsam
        var dn = 0
        for (i in 0 until RIBBON_DUST) {
            val sx = dustSeed[i * 3]
            val sy = dustSeed[i * 3 + 1]
            val sp = dustSeed[i * 3 + 2]
            dust[dn++] = ((sx + time * (0.005f + 0.02f * sp)) % 1f) * w
            dust[dn++] = h * (0.15f + 0.7f * sy) + sin(time * 0.5f + i) * h * 0.02f
        }
        dot.blendMode = BlendMode.PLUS
        dot.shader = edgeHot
        dot.strokeWidth = dp(1.6f)
        dot.alpha = 45
        canvas.drawPoints(dust, 0, dn, dot)
        // Fäden additiv: Überlagerungen werden heller
        line.blendMode = BlendMode.PLUS
        line.shader = edge
        line.strokeWidth = max(1f, dp(1.1f))
        for (b in 0 until RIBBON_LEVELS) {
            line.alpha = (35 + 170f * (b + 1) / RIBBON_LEVELS).toInt()
            canvas.drawLines(ribbonLines[b], 0, ribbonN[b], line)
        }
        line.shader = edgeHot
        line.strokeWidth = max(1f, dp(0.6f))
        line.alpha = 120
        for (b in RIBBON_LEVELS - 2 until RIBBON_LEVELS) canvas.drawLines(ribbonLines[b], 0, ribbonN[b], line)
        line.blendMode = null
        // Funken auf dem Band: wandern und blinken, einige größer
        sparkleN.fill(0)
        for (i in 0 until RIBBON_SPARKS) {
            val seed = i * 0.6180339f
            val fx = (seed + time * (0.01f + 0.02f * (i % 5) / 5f)) % 1f
            val j = (i * 7) % RIBBON_STRANDS
            val x = fx * w
            val y = ribbonY(x, j, w, h) + sin(i * 12.9898f + time) * h * 0.035f
            val tw = 0.5f + 0.5f * sin(time * (2f + i % 7) + i)
            val b = (tw * 3).toInt().coerceIn(0, 2)
            sparkle[b][sparkleN[b]++] = x
            sparkle[b][sparkleN[b]++] = y
        }
        dot.shader = edgeHot
        for (b in 0 until 3) {
            dot.alpha = (60 + 195 * (b + 1) / 3f * (0.5f + 0.5f * high + 0.3f)).toInt().coerceAtMost(255)
            dot.strokeWidth = dp(1.6f + b * 0.9f)
            canvas.drawPoints(sparkle[b], 0, sparkleN[b], dot)
        }
        dot.blendMode = null
    }

    // --- Partikel: Lichtfunken steigen je Band auf und wirbeln; additiv, mit Bewegungsschweif und hellem Kern ---

    private val px = FloatArray(PARTICLES)
    private val py = FloatArray(PARTICLES)
    private val vx = FloatArray(PARTICLES)
    private val vy = FloatArray(PARTICLES)
    private val age = FloatArray(PARTICLES)
    private val life = FloatArray(PARTICLES)
    private var count = 0
    private val spawnAcc = FloatArray(SpectrumBands.BARS)
    private val buckets = Array(PARTICLE_BUCKETS) { FloatArray(PARTICLES * 4) }
    private val bucketN = IntArray(PARTICLE_BUCKETS)

    private fun drawParticles(
        canvas: Canvas, w: Int, h: Int, level: FloatArray, dt: Float, glow: (Canvas, (Canvas) -> Unit) -> Unit,
    ) {
        val pad = dp(PAD_DP.toFloat())
        for (b in 0 until bars) {
            val v = level[b]
            spawnAcc[b] += PARTICLE_RATE * v.pow(1.6f) * dt
            while (spawnAcc[b] >= 1f) {
                spawnAcc[b] -= 1f
                if (count >= PARTICLES) continue
                val i = count++
                px[i] = pad + (b + Random.nextFloat()) / bars * (w - 2 * pad)
                py[i] = h - pad * 0.5f - Random.nextFloat() * h * 0.05f
                vx[i] = (Random.nextFloat() - 0.5f) * w * 0.08f
                vy[i] = -h * (0.15f + 0.8f * v) * (0.6f + 0.6f * Random.nextFloat())
                age[i] = 0f
                life[i] = 1.4f + 1.8f * Random.nextFloat()
            }
        }
        val kick = pendingKick
        pendingKick = 0f
        val cx = w / 2f
        val t = time
        bucketN.fill(0)
        var i = 0
        while (i < count) {
            var x = px[i]
            var y = py[i]
            // Wirbel aus überlagerten Sinuswellen
            val fx = sin(y * 0.0045f + t * 0.8f) + 0.5f * sin(x * 0.011f - t * 1.3f)
            val fy = cos(x * 0.004f + t * 0.6f)
            vx[i] += fx * w * 0.14f * dt
            vy[i] += (fy * h * 0.06f + h * PARTICLE_GRAVITY) * dt
            if (kick > 0f) {
                vy[i] -= h * 0.35f * kick * (0.5f + 0.5f * Random.nextFloat())
                vx[i] += (x - cx) / w * w * 0.5f * kick
            }
            vx[i] *= 1f - min(1f, 0.9f * dt)
            vy[i] *= 1f - min(1f, 0.5f * dt)
            x += vx[i] * dt
            y += vy[i] * dt
            age[i] += dt
            if (age[i] >= life[i] || y > h + 10 || y < -h * 0.2f || x < -20 || x > w + 20) {
                // Letzten an diese Stelle holen
                count--
                px[i] = px[count]; py[i] = py[count]; vx[i] = vx[count]; vy[i] = vy[count]
                age[i] = age[count]; life[i] = life[count]
                continue
            }
            px[i] = x; py[i] = y
            // Ein- und Ausblenden: kurz aufleuchten, langsam verglühen
            val a = 1f - age[i] / life[i]
            val k = (a * PARTICLE_BUCKETS).toInt().coerceIn(0, PARTICLE_BUCKETS - 1)
            val arr = buckets[k]
            var m = bucketN[k]
            arr[m++] = x - vx[i] * STREAK_S; arr[m++] = y - vy[i] * STREAK_S; arr[m++] = x; arr[m++] = y
            bucketN[k] = m
            i++
        }
        glow(canvas) { gc ->
            line.blendMode = null
            line.shader = area
            line.alpha = 255
            line.strokeWidth = dp(9f)
            for (k in 0 until PARTICLE_BUCKETS) gc.drawLines(buckets[k], 0, bucketN[k], line)
        }
        line.blendMode = BlendMode.PLUS
        line.shader = area
        line.strokeWidth = dp(2.4f)
        for (k in 0 until PARTICLE_BUCKETS) {
            line.alpha = (255 * (k + 1f) / PARTICLE_BUCKETS).toInt()
            canvas.drawLines(buckets[k], 0, bucketN[k], line)
        }
        // Junge Funken mit hellem Kern
        line.shader = areaHot
        line.strokeWidth = dp(1.1f)
        line.alpha = 200
        for (k in PARTICLE_BUCKETS - 2 until PARTICLE_BUCKETS) canvas.drawLines(buckets[k], 0, bucketN[k], line)
        line.blendMode = null
    }

    // --- Horizont: Neon-Gitterboden in Perspektive, Licht am Horizont, dichtes Linien-Gebirge (Bass in der Mitte) ---

    private val horizonNoise = FloatArray(HORIZON_LINES)
    private val horizonLines = FloatArray(HORIZON_LINES * 4)
    private val horizonReflect = FloatArray(HORIZON_LINES * 4)
    private val horizonTips = FloatArray(HORIZON_LINES * 2)
    private val gridLines = FloatArray((HORIZON_GRID_ROWS + HORIZON_GRID_COLS * 2 + 1) * 4)
    private var gridScroll = 0f

    private fun drawHorizon(
        canvas: Canvas, w: Int, h: Int, level: FloatArray, peak: FloatArray, dt: Float,
        glow: (Canvas, (Canvas) -> Unit) -> Unit,
    ) {
        val horizon = h * HORIZON_Y
        val cx = w / 2f
        val fw = w.toFloat()
        val maxH = horizon - dp(PAD_DP.toFloat()) * 2.5f

        // Licht hinter dem Gebirge, pulsiert mit dem Bass
        fill.shader = sun
        fill.blendMode = BlendMode.PLUS
        fill.alpha = (40 + 120 * low).toInt().coerceAtMost(255)
        canvas.save()
        canvas.clipRect(0f, 0f, fw, horizon)
        canvas.drawCircle(cx, horizon, fw * 0.55f, fill)
        canvas.restore()
        fill.blendMode = null

        // Boden: waagerechte Linien rücken nach vorn (dichter am Horizont), senkrechte laufen zum Fluchtpunkt
        gridScroll = (gridScroll + dt * (0.25f + 0.9f * low)) % 1f
        var n = 0
        val depth = h - horizon
        for (k in 0 until HORIZON_GRID_ROWS) {
            val f = (k + gridScroll) / HORIZON_GRID_ROWS
            val y = horizon + depth * f * f
            gridLines[n++] = 0f; gridLines[n++] = y; gridLines[n++] = fw; gridLines[n++] = y
        }
        for (k in -HORIZON_GRID_COLS..HORIZON_GRID_COLS) {
            val xb = cx + k * fw * 2.2f / HORIZON_GRID_COLS
            val xt = cx + k * fw * 0.35f / HORIZON_GRID_COLS
            gridLines[n++] = xt; gridLines[n++] = horizon; gridLines[n++] = xb; gridLines[n++] = h.toFloat()
        }
        neon(dp(1.1f), grid, gridHot, 0.7f + 0.6f * low) { canvas.drawLines(gridLines, 0, n, it) }

        // Feine Linien: Pegel je Stelle (Mitte = Bass), dazu schnelles Zittern je Linie, stärker bei Höhen
        val step = fw / HORIZON_LINES
        var m = 0
        var tips = 0
        path.reset()
        path.moveTo(0f, horizon)
        path2.reset()
        for (i in 0 until HORIZON_LINES) {
            val x = (i + 0.5f) * step
            val t = abs(x - cx) / cx
            horizonNoise[i] += (Random.nextFloat() - horizonNoise[i]) * min(1f, dt * (8f + 30f * high))
            val v = bandAt(level, t) * (0.7f + 0.6f * horizonNoise[i])
            val top = horizon - (0.02f + v) * maxH
            horizonLines[m] = x; horizonLines[m + 1] = horizon; horizonLines[m + 2] = x; horizonLines[m + 3] = top
            horizonReflect[m] = x; horizonReflect[m + 1] = horizon
            horizonReflect[m + 2] = x; horizonReflect[m + 3] = horizon + (horizon - top) * 0.4f
            m += 4
            path.lineTo(x, top)
            if (i == 0) path2.moveTo(x, top) else path2.lineTo(x, top)
            // Funkelnde Spitzen, wo die Linie an ihren Spitzenwert heranreicht
            if (v > 0.25f && v >= bandAt(peak, t) * 0.9f) { horizonTips[tips++] = x; horizonTips[tips++] = top }
        }
        path.lineTo(fw, horizon)
        path.close()
        glow(canvas) { gc ->
            fill.shader = wall
            fill.alpha = 255
            fill.blendMode = null
            gc.drawPath(path, fill)
        }
        // Gebirge als Fläche, die nach oben ausläuft; darunter die Spiegelung
        fill.shader = wallFill
        fill.alpha = 255
        canvas.drawPath(path, fill)
        line.blendMode = BlendMode.PLUS
        line.shader = wallReflect
        line.strokeWidth = max(1f, step * 0.5f)
        line.alpha = 255
        canvas.drawLines(horizonReflect, 0, m, line)
        line.blendMode = null
        line.shader = wall
        line.alpha = 220
        canvas.drawLines(horizonLines, 0, m, line)
        line.shader = wallHot
        line.strokeWidth = max(1f, step * 0.2f)
        line.alpha = 110
        canvas.drawLines(horizonLines, 0, m, line)
        // Kontur der Spitzen als feine Neonlinie
        neon(dp(1.2f), wall, wallHot, 0.4f + low) { canvas.drawPath(path2, it) }
        dot.blendMode = BlendMode.PLUS
        dot.shader = wallHot
        dot.strokeWidth = step * 1.2f
        dot.alpha = 230
        canvas.drawPoints(horizonTips, 0, tips, dot)
        dot.blendMode = null
        neon(dp(1.4f), wall, wallHot, 0.6f + low) { canvas.drawLine(0f, horizon, fw, horizon, it) }
    }

    companion object {
        const val PAD_DP = SpectrumView.PAD_DP
        /** Kern von Neon und LEDs: so weit zu Weiß aufgehellt. */
        const val HOT = 0.6f
        /** Unbeleuchtete Segmente über dem Pegel (wie die Balken): so viele, so hell direkt über dem Pegel. */
        const val GHOST_ROWS = 6
        const val GHOST_ALPHA = 0.24f
        /** Spiegel: Helligkeit des übrigen LED-Rasters. */
        const val PANEL_ALPHA = 14
        /** Ring: Radius (Anteil der kürzeren Seite), Zahl der Strahlen, Drehung. */
        const val RING_RADIUS = 0.22f
        const val RING_SPOKES = 72
        const val RING_TURN_DEG_PER_S = 5f
        /** Spiegel: Punktabstand in der Mitte (außen bis 2,5-mal so groß). */
        const val MIRROR_DOT_DP = 9f
        /** Spiegel und Horizont: Lage des Horizonts (Anteil der Höhe). */
        const val HORIZON_Y = 0.62f
        /** Linie und Band: Phasenschritt je Sekunde (Bogenmaß); Linie: Zahl der Nachleucht-Lagen. */
        const val LINE_SPEED = 5.4f
        const val LINE_TRAILS = 7
        /** Band: Fäden, Breite (Anteil der Höhe), Helligkeitsstufen, Funken, Staub. */
        const val RIBBON_STRANDS = 40
        const val RIBBON_WIDTH = 0.09f
        const val RIBBON_LEVELS = 5
        const val RIBBON_SPARKS = 110
        const val RIBBON_DUST = 160
        /** Partikel: höchstens so viele, neue je Band und Sekunde bei Vollpegel, Schwerkraft, Schweiflänge (s). */
        const val PARTICLES = 2600
        const val PARTICLE_RATE = 220f
        const val PARTICLE_GRAVITY = 0.12f
        const val PARTICLE_BUCKETS = 4
        const val STREAK_S = 0.035f
        /** Horizont: Zahl der feinen Linien, Bodenlinien quer und je Seite längs. */
        const val HORIZON_LINES = 180
        const val HORIZON_GRID_ROWS = 12
        const val HORIZON_GRID_COLS = 10
    }
}
