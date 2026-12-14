// SPDX-License-Identifier: 0BSD
package dev.steinhorst.thorplayer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.provider.Settings
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.View
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Spektrum-Analyzer im Retro-Stil: segmentierte Balken mit Farbverlauf (blau -> grün -> orange)
 * und weißen Spitzenwert-Kappen, die kurz stehen bleiben und dann herabfallen.
 * Liest das FFT der eigenen Audio-Session über [AudioFft] (Visualizer, braucht RECORD_AUDIO).
 */
class SpectrumView(context: Context, private val primary: Boolean = true) : View(context) {

    private val density = resources.displayMetrics.density
    private val barPaint = Paint()
    private val peakPaint = Paint()
    private val clockPath = android.graphics.Path()
    private val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    /** Segmentdicke, für die der Eckenradius zuletzt gesetzt wurde. */
    private var clockCornerT = 0f
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.5f * density
    }
    /** Punktraster im Hintergrund (nur Presets mit [SpectrumPreset.grid]): Fläche und hellere Achsen unten/links. */
    /** Eingeblendeter Liedtitel (groß) und Interpret (kleiner), seit [titleSince] (ns). */
    private var title: String? = null
    private var subtitle: String? = null
    private var titleSince = 0L
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 40 * density
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
        setShadowLayer(8 * density, 0f, 2 * density, Color.BLACK)
    }
    private val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 24 * density
        textAlign = Paint.Align.CENTER
        setShadowLayer(8 * density, 0f, 2 * density, Color.BLACK)
    }
    /** Dauerhafte Zeile oben mittig: „Interpret - Titel“ (abschaltbar, [AppState.spectrumShowSong]). */
    private var song: String? = null
    private val songPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22 * density
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
        setShadowLayer(6 * density, 0f, 2 * density, Color.BLACK)
    }
    private val backdropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    /** Spulen per Touchpad: Titelanzeige mit Fortschritt; nach dem Loslassen kurz stehen lassen, dann ausblenden. */
    private var scrubTitle: String? = null
    private var scrubArtist: String? = null
    private var scrubPos = 0
    private var scrubDur = 0
    private var scrubActive = false
    private var scrubEndedAt = 0L
    private var gridDots = FloatArray(0)
    private var axisDots = FloatArray(0)
    /** Preset/Touch-Farbe, für die der Verlauf zuletzt gebaut wurde. */
    private var shaderKey: Any? = null

    private val fftListener = AudioFft.Listener { fft, hz, _ -> if (running && !clock) onFft(fft, hz) }
    /** Zielhöhe je Band (0..1) aus dem letzten FFT ([SpectrumBands]), angezeigte Höhe und Spitzenwerte. */
    private val bands = SpectrumBands()
    private val target get() = bands.target
    private val level = FloatArray(BARS)
    private val peak = FloatArray(BARS)
    private val peakHold = FloatArray(BARS)
    private val peakSpeed = FloatArray(BARS)
    private var lastFrame = 0L

    // Hintergrund malt [onDraw]: bei „Flüssigkeit“ durchsichtig, damit das Fluid darunter durchscheint

    /** Uhr statt Balken (braucht keinen Visualizer). */
    private var clock = false
    private var running = false

    /** Animation starten: Balken an der Audio-Session bzw. die Uhr ([clock]). */
    fun start(sessionId: Int, clock: Boolean = false) {
        if (running) return
        running = true
        this.clock = clock
        lastFrame = 0L
        postInvalidateOnAnimation()
        if (clock) return
        AudioFft.subscribe(sessionId, handler ?: android.os.Handler(android.os.Looper.getMainLooper()), fftListener)
        Log.i(TAG, "spectrum: listening to session $sessionId")
    }

    /** Liedwechsel: Titel einige Sekunden mittig einblenden. */
    fun showTitle(title: String, subtitle: String?) {
        this.title = title
        this.subtitle = subtitle?.takeIf { it.isNotBlank() && it != title }
        titleSince = System.nanoTime()
        Log.i(TAG, "spectrum: title \"$title\" / ${this.subtitle}")
        postInvalidateOnAnimation()
    }

    /** Bedien-Symbol in der Mitte (Play, Pause, Stopp, Weiter, Zurück): erscheint, zoomt ein Stück und verblasst. */
    enum class Flash { PLAY, PAUSE, STOP, NEXT, PREVIOUS }
    private var flash: Flash? = null
    private var flashSince = 0L
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        setShadowLayer(10 * density, 0f, 3 * density, Color.argb(160, 0, 0, 0))
    }
    private val flashPath = android.graphics.Path()

    fun flash(kind: Flash) {
        flash = kind
        flashSince = System.nanoTime()
        Log.i(TAG, "spectrum: flash $kind")
        postInvalidateOnAnimation()
    }

    /** Laufendes Lied für die Zeile oben; null blendet sie aus. */
    fun setSong(text: String?) {
        song = text?.takeIf { it.isNotBlank() }
        invalidate()
    }

    fun showScrub(title: String, artist: String?, positionMs: Int, durationMs: Int) {
        scrubTitle = title
        scrubArtist = artist?.takeIf { it.isNotBlank() && it != title }
        scrubPos = positionMs
        scrubDur = durationMs
        scrubActive = true
        this.title = null // die Titel-Einblendung macht Platz
        postInvalidateOnAnimation()
    }

    fun scrubEnd() {
        if (!scrubActive) return
        scrubActive = false
        scrubEndedAt = System.nanoTime()
    }

    fun stop() {
        running = false
        AudioFft.unsubscribe(fftListener)
        bands.reset(); level.fill(0f); peak.fill(0f)
        scenes.reset()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    private fun onFft(fft: ByteArray, sampleHz: Float) = bands.feed(fft, sampleHz)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        shaderKey = null
        val pad = PAD_DP * density
        // Nur die obere Visualisierung bestimmt die Lage der Randbalken für die Stick-LEDs
        if (primary) SpectrumPreset.measure(w, h, density)
        val spacing = 14 * density
        val cols = ((w - 2 * pad) / spacing).toInt()
        val rows = ((h - 2 * pad) / spacing).toInt()
        val grid = ArrayList<Float>()
        val axis = ArrayList<Float>()
        for (c in 0..cols) for (r in 0..rows) {
            val x = pad + c * spacing
            val y = h - pad - r * spacing
            (if (c == 0 || r == 0) axis else grid).apply { add(x); add(y) }
        }
        gridDots = grid.toFloatArray()
        axisDots = axis.toFloatArray()
    }

    /** Verlauf neu bauen, wenn in der Schublade ein anderes Preset bzw. eine andere Touch-Farbe gewählt wurde. */
    private fun updateColors() {
        val index = AppState.activePreset
        val preset = SpectrumPreset.ALL[index]
        val colors = SpectrumPreset.previewColors(context, index)
        val key = index to colors.toList()
        if (key == shaderKey) return
        shaderKey = key
        currentColors = colors
        val w = width.toFloat()
        val h = height.toFloat()
        val direction = SpectrumPreset.direction(index)
        barPaint.shader = when (direction) {
            SpectrumPreset.Direction.DIAGONAL -> LinearGradient(0f, h, w, h * 0.2f, colors, null, Shader.TileMode.CLAMP)
            SpectrumPreset.Direction.VERTICAL -> LinearGradient(0f, h, 0f, 0f, colors, null, Shader.TileMode.CLAMP)
            SpectrumPreset.Direction.HORIZONTAL -> LinearGradient(0f, 0f, w, 0f, colors, null, Shader.TileMode.CLAMP)
        }
        peakPaint.color = preset.peak
    }

    /** Farben des Presets, für die der Verlauf zuletzt gebaut wurde (für die anderen Darstellungen). */
    private var currentColors = IntArray(0)
    /** Ring, Spiegel, Linie, Band und Partikel ([VizStyle]); Balken und Uhr malt diese Klasse selbst. */
    private val scenes = VizScenes(density)

    /** Darstellung, die diese Visualisierung gerade zeigt (oben bzw. unten eingestellt). */
    private val style get() = if (primary) AppState.vizTopStyle else AppState.vizBottomStyle ?: VizStyle.BARS

    /** Zeitpunkt (System.nanoTime) und Stärke des letzten Bass-Pulses, für den Zoom. */
    @Volatile private var kickAt = 0L
    @Volatile private var kickAmp = 0f

    /** Bass-Puls von [StickLights] (beliebiger Thread): die Balken zoomen kurz radial heran. */
    fun bassKick(power: Float, punch: Float = 0f) {
        if (!AppState.spectrumBassZoom) return
        scenes.kick(power, punch)
        // Großer Sprung (Wucht): bis doppelt so weit
        kickAmp = (0.5f + 0.5f * sqrt(power.coerceIn(0f, 1f))) * (1f + punch.coerceIn(0f, 1f))
        kickAt = System.nanoTime()
    }

    /** Zoomfaktor-Zuschlag jetzt: schnell rein ([KICK_ATTACK_MS]), weich zurück (Zeitkonstante [KICK_DECAY_MS]). */
    private fun kickZoom(now: Long): Float {
        if (kickAt == 0L) return 0f
        val ms = (now - kickAt) / 1e6f
        val env = if (ms < KICK_ATTACK_MS) ms / KICK_ATTACK_MS else exp(-(ms - KICK_ATTACK_MS) / KICK_DECAY_MS)
        return if (env < 0.01f) 0f else KICK_ZOOM * kickAmp * env
    }

    override fun onDraw(canvas: Canvas) {
        val now = System.nanoTime()
        val dt = if (lastFrame == 0L) 0f else ((now - lastFrame) / 1e9f).coerceAtMost(0.1f)
        lastFrame = now
        animateLevels(dt)
        updateColors()

        val preset = SpectrumPreset.ALL[AppState.activePreset]
        val style = style
        if (clock || style != VizStyle.FLUID) canvas.drawColor(Color.BLACK)
        // Bass-Zoom nur fürs Spektrum (nicht Uhr, Titel, Spulen): Raster und Balken um die Mitte vergrößert
        val zoom = if (clock) 0f else kickZoom(now)
        val zoomed = zoom > 0f
        if (zoomed) { canvas.save(); canvas.scale(1f + zoom, 1f + zoom, width / 2f, height / 2f) }
        if (!clock && style != VizStyle.FLUID) preset.grid?.let {
            gridPaint.color = it
            canvas.drawPoints(gridDots, gridPaint)
            gridPaint.color = preset.axis
            canvas.drawPoints(axisDots, gridPaint)
        }
        when {
            clock -> drawClock(canvas)
            style == VizStyle.FLUID -> {}
            style != VizStyle.BARS -> scenes.draw(style, canvas, width, height, level, peak, dt, currentColors,
                SpectrumPreset.direction(AppState.activePreset), barPaint.shader, preset, ::drawGlow)
            preset.solid -> drawSolidBars(canvas)
            else -> drawSegmentedBars(canvas)
        }
        if (zoomed) canvas.restore()
        drawSong(canvas)
        drawTitle(canvas)
        drawScrub(canvas)
        drawFlash(canvas)
        if (!running) return
        // Uhr ohne Einblendungen: einmal pro Sekunde reicht
        if (clock && title == null && scrubTitle == null && flash == null) postInvalidateDelayed(1000 - System.currentTimeMillis() % 1000)
        else postInvalidateOnAnimation()
    }

    /** Durchgehende Balken, darüber eine dünne Kappe mit kleinem Abstand. */
    private fun drawSolidBars(canvas: Canvas) {
        val pad = PAD_DP * density
        val areaH = height - 2 * pad
        val slot = (width - 2 * pad) / BARS
        val bottom = height - pad
        val barW = slot * 0.7f
        val capH = 4 * density
        val gap = 3 * density
        for (b in 0 until BARS) {
            val left = pad + b * slot + (slot - barW) / 2
            val top = bottom - level[b] * (areaH - capH - gap)
            if (level[b] > 0f) canvas.drawRect(left, top, left + barW, bottom, barPaint)
            val capY = bottom - peak[b] * (areaH - capH - gap) - gap
            canvas.drawRect(left, capY - capH, left + barW, capY, peakPaint)
        }
    }

    /** Glühen hinter den Segmenten: Balken klein in [glowBitmap] gemalt, weichgezeichnet und hochskaliert. */
    private var glowBitmap: android.graphics.Bitmap? = null
    private var glowCanvas: Canvas? = null
    private var glowPixels = IntArray(0)
    private var glowTmp = IntArray(0)
    private val glowDrawPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        alpha = (255 * GLOW_ALPHA).toInt()
        blendMode = android.graphics.BlendMode.PLUS
    }
    private val glowSrc = android.graphics.Rect()
    private val glowDst = android.graphics.RectF()
    private val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    /** Spitzenwert-Kappe in der Balkenfarbe, halb durchsichtig ([CAP_ALPHA]). */
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { alpha = (255 * CAP_ALPHA).toInt() }

    /**
     * LED-Optik wie ein Studio-EQ: abgerundete Segmente, die unbeleuchteten darüber schwach sichtbar
     * (nach oben auslaufend), dahinter ein weiches Glühen in der Balkenfarbe. Spitzenwert-Kappe in der Balkenfarbe, halb durchsichtig.
     */
    private fun drawSegmentedBars(canvas: Canvas) {
        val pad = PAD_DP * density
        val areaH = height - 2 * pad
        val slot = (width - 2 * pad) / BARS
        val bottom = height - pad
        val segH = 6 * density
        val segGap = 3 * density
        val step = segH + segGap
        val segments = ((areaH + segGap) / step).toInt()
        val barW = slot * 0.84f
        val r = segH / 2
        segPaint.shader = barPaint.shader
        val cap = SpectrumPreset.ALL[AppState.activePreset].cap
        if (cap != null) {
            capPaint.shader = null
            capPaint.color = cap
        } else {
            capPaint.shader = barPaint.shader
            capPaint.alpha = (255 * CAP_ALPHA).toInt()
        }
        ghostPaint.shader = barPaint.shader

        // Etwas breiter als die Balken, damit das Licht auch in die Lücken fällt
        val extra = (slot - barW) / 2 + slot * 0.1f
        drawGlow(canvas) { gc ->
            for (b in 0 until BARS) {
                val lit = (level[b] * segments).toInt()
                if (lit == 0) continue
                val left = pad + b * slot + (slot - barW) / 2
                gc.drawRect(left - extra, bottom - lit * step, left + barW + extra, bottom, barPaint)
            }
        }

        val fade = max(4, (segments * GHOST_FADE).toInt())
        for (b in 0 until BARS) {
            val left = pad + b * slot + (slot - barW) / 2
            val lit = (level[b] * segments).toInt()
            for (s in 0 until lit) {
                val y = bottom - s * step
                canvas.drawRoundRect(left, y - segH, left + barW, y, r, r, segPaint)
            }
            // Unbeleuchtete Segmente: knapp über dem Pegel noch zu ahnen, nach oben ins Schwarz
            for (s in lit until minOf(segments, lit + fade)) {
                val f = 1f - (s - lit).toFloat() / fade
                ghostPaint.alpha = (255 * GHOST_ALPHA * f * f).toInt()
                val y = bottom - s * step
                canvas.drawRoundRect(left, y - segH, left + barW, y, r, r, ghostPaint)
            }
            // Kappe schwebt über dem höchsten Segment, das der Spitzenwert erreicht hat
            val capY = bottom - (peak[b] * segments).toInt() * step - segGap
            canvas.drawRoundRect(left, capY - segH, left + barW, capY, r, r, capPaint)
        }
    }

    /** Weiches Glühen: [paint] malt in die kleine Glühfläche (in Bildschirm-Koordinaten), die dann weichgezeichnet wird. */
    private fun drawGlow(canvas: Canvas, paint: (Canvas) -> Unit) {
        val gw = max(1, width / GLOW_SCALE)
        val gh = max(1, height / GLOW_SCALE)
        var bmp = glowBitmap
        if (bmp == null || bmp.width != gw || bmp.height != gh) {
            bmp = android.graphics.Bitmap.createBitmap(gw, gh, android.graphics.Bitmap.Config.ARGB_8888)
            glowBitmap = bmp
            glowCanvas = Canvas(bmp).apply { scale(gw / width.toFloat(), gh / height.toFloat()) }
            glowPixels = IntArray(gw * gh)
            glowTmp = IntArray(gw * gh)
        }
        val gc = glowCanvas ?: return
        gc.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        paint(gc)
        bmp.getPixels(glowPixels, 0, gw, 0, 0, gw, gh)
        repeat(2) {
            boxBlur(glowPixels, glowTmp, gw, gh, GLOW_RADIUS, horizontal = true)
            boxBlur(glowTmp, glowPixels, gw, gh, GLOW_RADIUS, horizontal = false)
        }
        bmp.setPixels(glowPixels, 0, gw, 0, 0, gw, gh)
        glowSrc.set(0, 0, gw, gh)
        glowDst.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawBitmap(bmp, glowSrc, glowDst, glowDrawPaint)
    }

    /** Einfacher Kastenfilter über ARGB-Pixel (laufende Summe je Kanal), [src] nach [dst]. */
    private fun boxBlur(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Int, horizontal: Boolean) {
        val len = if (horizontal) w else h
        val lines = if (horizontal) h else w
        val div = 2 * radius + 1
        for (line in 0 until lines) {
            fun idx(i: Int) = if (horizontal) line * w + i else i * w + line
            var sa = 0; var sr = 0; var sg = 0; var sb = 0
            for (i in -radius..radius) {
                val p = src[idx(i.coerceIn(0, len - 1))]
                sa += p ushr 24; sr += (p shr 16) and 0xFF; sg += (p shr 8) and 0xFF; sb += p and 0xFF
            }
            for (i in 0 until len) {
                dst[idx(i)] = ((sa / div) shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                val out = src[idx((i - radius).coerceIn(0, len - 1))]
                val inp = src[idx((i + radius + 1).coerceIn(0, len - 1))]
                sa += (inp ushr 24) - (out ushr 24)
                sr += ((inp shr 16) and 0xFF) - ((out shr 16) and 0xFF)
                sg += ((inp shr 8) and 0xFF) - ((out shr 8) and 0xFF)
                sb += (inp and 0xFF) - (out and 0xFF)
            }
        }
    }

    /**
     * Uhr HH:MM als 7-Segment-Anzeige wie ein LED-Wecker (leicht kursiv), in den Farben des Presets
     * (gleicher Verlauf wie die Balken). Nicht höher als die mittlere Karte im Karussell.
     */
    private fun drawClock(canvas: Canvas) {
        val cal = java.util.Calendar.getInstance()
        val h = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val m = cal.get(java.util.Calendar.MINUTE)
        val digitH = minOf(centerTileWidth(width.toFloat(), 16 * density) / 1.5f, height * 0.8f)
        val digitW = digitH * 0.56f
        val t = digitH * 0.12f // Segmentdicke, für alle Segmente gleich
        val digitGap = digitW * 0.32f
        val colonW = digitW * 0.85f // Platz für den Doppelpunkt, wie beim Wecker deutlich luftiger als zwischen Ziffern
        val totalW = 4 * digitW + 2 * digitGap + colonW
        var x = (width - totalW) / 2
        val top = (height - digitH) / 2
        clockPath.reset()
        for ((i, d) in intArrayOf(h / 10, h % 10, m / 10, m % 10).withIndex()) {
            addDigit(d, x, top, digitW, digitH, t)
            x += digitW
            if (i == 1) {
                // Doppelpunkt: zwei runde Punkte
                for (fy in floatArrayOf(0.27f, 0.73f)) clockPath.addCircle(x + colonW / 2, top + digitH * fy, t * 0.75f, android.graphics.Path.Direction.CW)
                x += colonW
            } else if (i < 3) {
                x += digitGap
            }
        }
        clockPaint.shader = barPaint.shader
        // Abgerundete Segmentecken
        if (clockCornerT != t) {
            clockCornerT = t
            clockPaint.pathEffect = android.graphics.CornerPathEffect(t * 0.2f)
        }
        // Leicht nach rechts geneigt, um die Mitte
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.skew(-CLOCK_SLANT, 0f)
        canvas.translate(-width / 2f, -height / 2f)
        canvas.drawPath(clockPath, clockPaint)
        canvas.restore()
    }

    /**
     * Ziffer [d] aus Segmenten a–g (oben, rechts oben, rechts unten, unten, links unten, links oben, Mitte):
     * äußere Segmente als Trapez mit 45°-Schrägen in den Ecken und spitzem Ende zur Mitte, die Mitte als Sechseck.
     */
    private fun addDigit(d: Int, left: Float, top: Float, w: Float, h: Float, t: Float) {
        val mask = DIGIT_SEGMENTS[d]
        val g = t * 0.22f // Fuge
        val r = left + w
        val b = top + h
        val mid = top + h / 2
        val half = t / 2
        fun seg(bit: Int, vararg pts: Float) {
            if (mask and (1 shl bit) == 0) return
            clockPath.moveTo(pts[0], pts[1])
            for (i in 2 until pts.size step 2) clockPath.lineTo(pts[i], pts[i + 1])
            clockPath.close()
        }
        seg(0, left + g, top, r - g, top, r - t - g, top + t, left + t + g, top + t)
        seg(3, left + g, b, r - g, b, r - t - g, b - t, left + t + g, b - t)
        seg(6, left + half + g, mid, left + t + g, mid - half, r - t - g, mid - half, r - half - g, mid, r - t - g, mid + half, left + t + g, mid + half)
        seg(5, left, top + g, left + t, top + t + g, left + t, mid - half - g, left + half, mid - g, left, mid - half - g)
        seg(4, left, b - g, left + t, b - t - g, left + t, mid + half + g, left + half, mid + g, left, mid + half + g)
        seg(1, r, top + g, r - t, top + t + g, r - t, mid - half - g, r - half, mid - g, r, mid - half - g)
        seg(2, r, b - g, r - t, b - t - g, r - t, mid + half + g, r - half, mid + g, r, mid + half + g)
    }

    /** Titelanzeige beim Spulen: Titel, Interpret, Fortschrittsbalken und Zeit, mittig auf dunklem Grund. */
    private fun drawScrub(canvas: Canvas) {
        val t = scrubTitle ?: return
        val alpha = if (scrubActive) 1f else {
            val age = (System.nanoTime() - scrubEndedAt) / 1e9f - SCRUB_LINGER_S
            if (age >= TITLE_FADE_OUT_S) { scrubTitle = null; return }
            (1f - age / TITLE_FADE_OUT_S).coerceAtMost(1f)
        }
        val barW = width * 0.55f
        val maxW = width * 0.8f
        val line1 = TextUtils.ellipsize(t, titlePaint, maxW, TextUtils.TruncateAt.END).toString()
        val line2 = scrubArtist?.let { TextUtils.ellipsize(it, subtitlePaint, maxW, TextUtils.TruncateAt.END).toString() }
        val time = "${formatTime(scrubPos)} / ${formatTime(scrubDur)}"
        val gap = 10 * density
        val barH = 10 * density
        val h1 = titlePaint.descent() - titlePaint.ascent()
        val h2 = if (line2 != null) subtitlePaint.descent() - subtitlePaint.ascent() + gap else 0f
        val hTime = subtitlePaint.descent() - subtitlePaint.ascent()
        val total = h1 + h2 + 2 * gap + barH + gap + hTime
        val boxW = maxOf(barW, titlePaint.measureText(line1), line2?.let(subtitlePaint::measureText) ?: 0f)
        val padX = 32 * density
        val padY = 20 * density
        val cx = width / 2f
        var y = (height - total) / 2
        backdropPaint.alpha = (190 * alpha).toInt()
        canvas.drawRoundRect(cx - boxW / 2 - padX, y - padY, cx + boxW / 2 + padX, y + total + padY, 20 * density, 20 * density, backdropPaint)
        titlePaint.alpha = (255 * alpha).toInt()
        canvas.drawText(line1, cx, y - titlePaint.ascent(), titlePaint)
        y += h1
        if (line2 != null) {
            subtitlePaint.alpha = (210 * alpha).toInt()
            canvas.drawText(line2, cx, y + gap - subtitlePaint.ascent(), subtitlePaint)
            y += h2
        }
        y += 2 * gap
        val f = if (scrubDur > 0) (scrubPos.toFloat() / scrubDur).coerceIn(0f, 1f) else 0f
        progressPaint.alpha = (60 * alpha).toInt()
        canvas.drawRoundRect(cx - barW / 2, y, cx + barW / 2, y + barH, barH / 2, barH / 2, progressPaint)
        progressPaint.alpha = (255 * alpha).toInt()
        canvas.drawRoundRect(cx - barW / 2, y, cx - barW / 2 + barW * f, y + barH, barH / 2, barH / 2, progressPaint)
        canvas.drawCircle(cx - barW / 2 + barW * f, y + barH / 2, barH, progressPaint)
        y += barH + gap
        subtitlePaint.alpha = (255 * alpha).toInt()
        canvas.drawText(time, cx, y - subtitlePaint.ascent(), subtitlePaint)
    }

    private fun formatTime(ms: Int): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /** „Interpret - Titel“ oben mittig, solange etwas läuft oder pausiert. */
    private fun drawSong(canvas: Canvas) {
        val text = song ?: return
        if (!AppState.spectrumShowSong) return
        val state = AppState.player?.state
        if (state != RadioPlayer.State.PLAYING && state != RadioPlayer.State.BUFFERING && state != RadioPlayer.State.PAUSED) return
        val line = TextUtils.ellipsize(text, songPaint, width * 0.9f, TextUtils.TruncateAt.END).toString()
        canvas.drawText(line, width / 2f, SONG_TOP_DP * density - songPaint.ascent(), songPaint)
    }

    private fun drawFlash(canvas: Canvas) {
        val kind = flash ?: return
        val t = (System.nanoTime() - flashSince) / 1e6f / FLASH_MS
        if (t >= 1f) { flash = null; return }
        // Weich herauszoomen (schnell, dann langsamer), Deckkraft erst kurz voll, dann ausblenden
        val ease = 1f - (1f - t) * (1f - t)
        val scale = 1f + (FLASH_ZOOM - 1f) * ease
        val alpha = if (t < 0.15f) 1f else 1f - (t - 0.15f) / 0.85f
        flashPaint.alpha = (255 * alpha).toInt()
        val h = FLASH_SIZE_DP * density / 2 // halbe Höhe des Symbols
        // Weiter/Zurück am rechten bzw. linken Rand (auch gezoomt mit Abstand zum Rand), alles andere mittig
        val edge = FLASH_EDGE_DP * density + h * 1.3f * FLASH_ZOOM
        val cx = when (kind) {
            Flash.NEXT -> width - edge
            Flash.PREVIOUS -> edge
            else -> width / 2f
        }
        val cy = height / 2f
        canvas.save()
        canvas.scale(scale, scale, cx, cy)
        val p = flashPath
        p.reset()
        fun triangle(left: Float, right: Float) { p.moveTo(left, cy - h); p.lineTo(right, cy); p.lineTo(left, cy + h); p.close() }
        val bar = h * 0.36f
        when (kind) {
            Flash.PLAY -> triangle(cx - h * 0.75f, cx + h * 0.95f)
            Flash.PAUSE -> {
                p.addRoundRect(cx - h * 0.75f, cy - h, cx - h * 0.75f + bar * 1.3f, cy + h, bar * 0.25f, bar * 0.25f, android.graphics.Path.Direction.CW)
                p.addRoundRect(cx + h * 0.75f - bar * 1.3f, cy - h, cx + h * 0.75f, cy + h, bar * 0.25f, bar * 0.25f, android.graphics.Path.Direction.CW)
            }
            Flash.STOP -> p.addRoundRect(cx - h * 0.85f, cy - h * 0.85f, cx + h * 0.85f, cy + h * 0.85f, h * 0.12f, h * 0.12f, android.graphics.Path.Direction.CW)
            Flash.NEXT -> {
                triangle(cx - h, cx + h * 0.55f)
                p.addRect(cx + h * 0.6f, cy - h, cx + h * 0.6f + bar, cy + h, android.graphics.Path.Direction.CW)
            }
            Flash.PREVIOUS -> {
                p.moveTo(cx + h, cy - h); p.lineTo(cx - h * 0.55f, cy); p.lineTo(cx + h, cy + h); p.close()
                p.addRect(cx - h * 0.6f - bar, cy - h, cx - h * 0.6f, cy + h, android.graphics.Path.Direction.CW)
            }
        }
        canvas.drawPath(p, flashPaint)
        canvas.restore()
    }

    /** Titel mittig auf dunklem Grund: kurz einblenden, stehen lassen, langsam ausblenden. */
    private fun drawTitle(canvas: Canvas) {
        val t = title ?: return
        val age = (System.nanoTime() - titleSince) / 1e9f
        val alpha = when {
            age < TITLE_FADE_IN_S -> age / TITLE_FADE_IN_S
            age < TITLE_FADE_IN_S + TITLE_HOLD_S -> 1f
            age < TITLE_FADE_IN_S + TITLE_HOLD_S + TITLE_FADE_OUT_S -> 1f - (age - TITLE_FADE_IN_S - TITLE_HOLD_S) / TITLE_FADE_OUT_S
            else -> { title = null; return }
        }
        val maxW = width * 0.8f
        val line1 = TextUtils.ellipsize(t, titlePaint, maxW, TextUtils.TruncateAt.END).toString()
        val line2 = subtitle?.let { TextUtils.ellipsize(it, subtitlePaint, maxW, TextUtils.TruncateAt.END).toString() }
        val gap = 10 * density
        val h1 = titlePaint.descent() - titlePaint.ascent()
        val h2 = if (line2 != null) subtitlePaint.descent() - subtitlePaint.ascent() + gap else 0f
        val textW = maxOf(titlePaint.measureText(line1), line2?.let(subtitlePaint::measureText) ?: 0f)
        val padX = 32 * density
        val padY = 20 * density
        val top = (height - h1 - h2) / 2
        backdropPaint.alpha = (170 * alpha).toInt()
        canvas.drawRoundRect(width / 2f - textW / 2 - padX, top - padY, width / 2f + textW / 2 + padX, top + h1 + h2 + padY,
            20 * density, 20 * density, backdropPaint)
        titlePaint.alpha = (255 * alpha).toInt()
        canvas.drawText(line1, width / 2f, top - titlePaint.ascent(), titlePaint)
        if (line2 != null) {
            subtitlePaint.alpha = (210 * alpha).toInt()
            canvas.drawText(line2, width / 2f, top + h1 + gap - subtitlePaint.ascent(), subtitlePaint)
        }
    }

    /** Balken steigen sofort und sinken gleichmäßig; Kappen halten kurz und fallen dann beschleunigt. */
    private fun animateLevels(dt: Float) {
        for (b in 0 until BARS) {
            level[b] = if (target[b] > level[b]) target[b] else max(target[b], level[b] - FALL_PER_S * dt)
            if (level[b] >= peak[b]) {
                peak[b] = level[b]
                peakHold[b] = PEAK_HOLD_S
                peakSpeed[b] = 0f
            } else if (peakHold[b] > 0f) {
                peakHold[b] -= dt
            } else {
                peakSpeed[b] += PEAK_GRAVITY * dt
                peak[b] = max(level[b], peak[b] - peakSpeed[b] * dt)
            }
        }
    }

    companion object {
        const val PAD_DP = 24
        /** EQ-Glühen: Verkleinerung der Glühfläche, Weichzeichner-Radius (in kleinen Pixeln) und Stärke. */
        const val GLOW_SCALE = 10
        const val GLOW_RADIUS = 3
        const val GLOW_ALPHA = 0.55f
        /** Unbeleuchtete Segmente: Helligkeit direkt über dem Pegel, Auslauf als Anteil der Segmentzahl. */
        const val GHOST_ALPHA = 0.22f
        const val GHOST_FADE = 0.45f
        /** Deckkraft der Spitzenwert-Kappe. */
        const val CAP_ALPHA = 0.5f
        /** Bass-Zoom: höchstens so viel größer (Anteil), Anstieg und Abklingen in ms. */
        const val KICK_ZOOM = 0.03f
        const val KICK_ATTACK_MS = 35f
        const val KICK_DECAY_MS = 130f
        /** Neigung der Uhrziffern (tan des Winkels, ca. 6°). */
        const val CLOCK_SLANT = 0.1f
        /** Segmente a–g je Ziffer als Bits (a = Bit 0 … g = Bit 6). */
        val DIGIT_SEGMENTS = intArrayOf(0x3F, 0x06, 0x5B, 0x4F, 0x66, 0x6D, 0x7D, 0x07, 0x7F, 0x6F)
        const val TITLE_FADE_IN_S = 0.3f
        const val TITLE_HOLD_S = 4f
        const val TITLE_FADE_OUT_S = 0.8f
        const val SCRUB_LINGER_S = 1f
        /** Bedien-Symbol: Dauer, Endgröße (Vielfaches) und Höhe. */
        const val FLASH_MS = 650f
        const val FLASH_ZOOM = 1.4f
        const val FLASH_SIZE_DP = 90
        /** Abstand von Weiter/Zurück zum Bildschirmrand. */
        const val FLASH_EDGE_DP = 20
        /** Abstand der Liedzeile vom oberen Rand. */
        const val SONG_TOP_DP = 16
        const val BARS = SpectrumBands.BARS
        const val FALL_PER_S = 1.6f
        const val PEAK_HOLD_S = 0.6f
        const val PEAK_GRAVITY = 1.5f
    }
}

/**
 * FFT -> [BARS] Bänder (0..1) wie die Balken des Spektrum-Analyzers; auch für die Stick-LEDs.
 * Bins werden logarithmisch verteilt, je Band die Energie in dB. Die Skala richtet sich nach dem
 * lautesten Band der letzten Sekunden, damit nur Spitzen oben anschlagen.
 */
class SpectrumBands {
    /** Zielhöhe je Band (0..1) aus dem letzten FFT. */
    val target = FloatArray(BARS)
    /** Bezugspegel (dB) für die Vollaussteuerung: folgt lauten Stellen zügig, sinkt langsam wieder. */
    private var refDb = 0f
    private var lastFft = 0L
    private val bandDb = FloatArray(BARS)
    /** Langzeit-Mittel je Band, um dauerhaft lautere Bänder (meist Bässe) auszugleichen. */
    private val bandAvg = FloatArray(BARS)
    /** Leistung je FFT-Bin des letzten Frames. */
    private var power = FloatArray(0)

    fun reset() {
        target.fill(0f)
        refDb = 0f
        lastFft = 0L
    }

    fun feed(fft: ByteArray, sampleHz: Float) {
        val bins = fft.size / 2
        val binHz = sampleHz / fft.size
        var frameMax = 0f
        if (power.size != bins) power = FloatArray(bins)
        for (i in 1 until bins) {
            val re = fft[2 * i].toFloat()
            val im = fft[2 * i + 1].toFloat()
            power[i] = re * re + im * im
        }
        for (b in 0 until BARS) {
            val loHz = bandEdge(b)
            val hiHz = bandEdge(b + 1)
            val widthBins = (hiHz - loHz) / binHz
            val energy = if (widthBins < 2f) {
                // Band schmaler als das FFT-Raster (Bässe): zwischen den Nachbarwerten an der Bandmitte interpolieren,
                // sonst lesen mehrere Bänder denselben Wert und schlagen als Gruppe aus
                val pos = (sqrt(loHz * hiHz) / binHz).coerceIn(1f, bins - 1.001f)
                val i = pos.toInt()
                val f = pos - i
                (power[i] * (1 - f) + power[i + 1] * f) * max(1f, widthBins)
            } else {
                val lo = (loHz / binHz).toInt().coerceIn(1, bins - 1)
                val hi = (hiHz / binHz).toInt().coerceIn(lo + 1, bins)
                var sum = 0f
                for (i in lo until hi) sum += power[i]
                sum
            }
            bandDb[b] = 10 * log10(max(energy, 1f))
            frameMax = max(frameMax, bandDb[b])
        }
        val now = System.nanoTime()
        val first = lastFft == 0L
        val dt = if (first) 0f else ((now - lastFft) / 1e9f).coerceAtMost(0.5f)
        lastFft = now
        // Dauerhafte Unterschiede zwischen den Bändern zur Hälfte ausgleichen, kurze Ausschläge bleiben
        val k = (dt / BAND_AVG_S).coerceAtMost(1f)
        for (b in 0 until BARS) bandAvg[b] = if (first) bandDb[b] else bandAvg[b] + (bandDb[b] - bandAvg[b]) * k
        val avgAll = bandAvg.average().toFloat()
        frameMax = 0f
        for (b in 0 until BARS) {
            bandDb[b] -= BAND_EQ * (bandAvg[b] - avgAll)
            frameMax = max(frameMax, bandDb[b])
        }
        // Bezug steigt nur zügig statt sofort: plötzliche Spitzen dürfen kurz oben anschlagen
        refDb = if (first) frameMax
            else if (frameMax > refDb) refDb + (frameMax - refDb).coerceAtMost(REF_ATTACK_DB_PER_S * dt)
            else max(MIN_REF_DB, refDb - REF_RELEASE_DB_PER_S * dt)
        val floor = refDb + HEADROOM_DB - RANGE_DB
        for (b in 0 until BARS) target[b] = ((bandDb[b] - floor) / RANGE_DB).coerceIn(0f, 1f)
    }

    private fun bandEdge(i: Int) = MIN_HZ * (MAX_HZ / MIN_HZ).pow(i.toFloat() / BARS)

    companion object {
        const val BARS = 32
        const val MIN_HZ = 50f
        const val MAX_HZ = 16000f
        /** Dynamikbereich der Balken; das lauteste Band bleibt [HEADROOM_DB] unter der Oberkante. */
        const val RANGE_DB = 36f
        const val HEADROOM_DB = 9f
        const val REF_ATTACK_DB_PER_S = 25f
        const val BAND_AVG_S = 4f
        const val BAND_EQ = 0.6f
        const val REF_RELEASE_DB_PER_S = 3f
        const val MIN_REF_DB = 6f
    }
}

/**
 * Farb-Presets des Spektrum-Analyzers. [colors] verlaufen vom unteren Rand (bzw. unten links / links)
 * nach oben; [followsTouch] übernimmt die Farbe des Flüssigkeits-Effekts auf dem Touchpad,
 * [followsLeds] die im AYN-Panel eingestellten Farben der Stick-LEDs (links -> rechts).
 * [solid]: durchgehende statt segmentierte Balken; [grid]: Punktraster im Hintergrund, Achsen in [axis].
 */
class SpectrumPreset(
    val name: String,
    val colors: IntArray,
    val direction: Direction = Direction.VERTICAL,
    val peak: Int = 0xFF5A5A5A.toInt(),
    val followsTouch: Boolean = false,
    val followsLeds: Boolean = false,
    /** Eigenes Profil: Farbe links und rechts aus [AppState.customLeft]/[AppState.customRight]. */
    val custom: Boolean = false,
    /** Feste, deckende Farbe der Spitzenwert-Kappe; null = Balkenfarbe, halb durchsichtig. */
    val cap: Int? = null,
    val solid: Boolean = false,
    val grid: Int? = null,
    val axis: Int = 0,
) {
    enum class Direction { DIAGONAL, VERTICAL, HORIZONTAL }

    companion object {
        private fun c(vararg argb: Long) = IntArray(argb.size) { argb[it].toInt() }

        private val RAINBOW = c(0xFFFF0000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF, 0xFF0000FF, 0xFFFF00FF)
        private val LED_FALLBACK = c(0xFF0000FF, 0xFFF5007A)
        /** AYN Thor: Farben der Stick-LEDs, z.B. "#ff0000ff,#fff5007a" (links, rechts). */
        private const val LED_SETTING = "joystick_led_light_picker_color"

        val ALL = listOf(
            SpectrumPreset("Touch", RAINBOW, Direction.HORIZONTAL, followsTouch = true),
            SpectrumPreset("Standard", c(0xFF0A3CFF, 0xFF10C8D0, 0xFF3CF07A, 0xFF8CD24A, 0xFFD27828), Direction.DIAGONAL),
            SpectrumPreset("LEDs", LED_FALLBACK, Direction.HORIZONTAL, followsLeds = true),
            SpectrumPreset("Feuer", c(0xFF8B0000, 0xFFE02010, 0xFFFF7A00, 0xFFFFC820, 0xFFFFF0A0)),
            SpectrumPreset("Eis", c(0xFF0A1E64, 0xFF1E64C8, 0xFF50B4F0, 0xFFA0E6FF, 0xFFF0FCFF)),
            SpectrumPreset("Nacht", c(0xFFC23A2E, 0xFFC23A2E), peak = 0xFFC23A2E.toInt()),
            SpectrumPreset("Neon", c(0xFF00E5FF, 0xFF4060FF, 0xFF9B30FF, 0xFFE020D0, 0xFFFF3080), Direction.DIAGONAL),
            SpectrumPreset("Winamp", c(0xFF2FA82F, 0xFF46C23A, 0xFF8FCC2E, 0xFFE0C02A, 0xFFE8862C, 0xFFD8432A),
                peak = 0xFFB4B4B4.toInt(), solid = true, grid = 0xFF1A2440.toInt(), axis = 0xFF2F5FB8.toInt()),
            // Schwarz-Weiß: unten hell, darüber grau, Kappen weiß
            SpectrumPreset("Schwarz", c(0xFFF0F0F0, 0xFF9A9A9A, 0xFF6A6A6A, 0xFF5E5E5E, 0xFF6A6A6A), cap = 0xFFFFFFFF.toInt()),
            SpectrumPreset("Eigenes", LED_FALLBACK, Direction.HORIZONTAL, custom = true),
        )
        const val DEFAULT = 1
        /** „Nacht“ (rot): ab Werk das Profil des Ruhe-Modus. */
        val NIGHT = ALL.indexOfFirst { it.name == "Nacht" }

        /** Touch-Farbe als Verlauf von dunkel (unten) über die Farbe bis heller (oben); Regenbogen quer über die Balken. */
        fun touchColors(color: Int?): IntArray {
            if (color == null) return RAINBOW
            fun mix(to: Int, t: Float) = Color.rgb(
                (Color.red(color) + (Color.red(to) - Color.red(color)) * t).toInt(),
                (Color.green(color) + (Color.green(to) - Color.green(color)) * t).toInt(),
                (Color.blue(color) + (Color.blue(to) - Color.blue(color)) * t).toInt(),
            )
            return intArrayOf(mix(Color.BLACK, 0.55f), color, mix(Color.WHITE, 0.45f))
        }

        /** Stick-LEDs: linke Farbe links, rechte rechts, über die ganze Breite weich ineinander verlaufend. */
        fun ledColors(context: Context): IntArray {
            val (left, right) = try {
                Settings.System.getString(context.contentResolver, LED_SETTING)
                    ?.split(",")?.map { Color.parseColor(it.trim()) }?.takeIf { it.size >= 2 }
                    ?: return LED_FALLBACK
            } catch (e: Exception) {
                Log.w(TAG, "spectrum: cannot read LED colors", e)
                return LED_FALLBACK
            }
            return intArrayOf(left, right)
        }

        /** Lage der Visualisierung: Größe, Mitte der Randbalken (Anteil der Breite), unterer Rand und Balkenbereich (Anteil der Höhe). */
        class Geometry(val w: Float, val h: Float, val edgeFx: Float, val padFy: Float, val areaFy: Float)
        @Volatile var geometry = Geometry(1080f, 1920f, 0.06f, 0.03f, 0.94f)

        /**
         * Lage aus der Größe der Visualisierung (bzw. der Fläche, die sie füllt, auch solange sie ausgeblendet ist):
         * Mitte der je 4 Randbalken für die Stick-LEDs.
         */
        fun measure(w: Int, h: Int, density: Float) {
            if (w <= 0 || h <= 0) return
            val pad = SpectrumView.PAD_DP * density
            val slot = (w - 2 * pad) / SpectrumBands.BARS
            geometry = Geometry(w.toFloat(), h.toFloat(), (pad + slot * 2) / w, pad / h, (h - 2 * pad) / h)
        }

        /**
         * Farbe, die der Verlauf des Presets an der Stelle [fx] (0 = links, 1 = rechts) und [fy] (0 = unten, 1 = oben)
         * zeigt – genau wie [SpectrumView] ihn aufspannt.
         */
        fun colorAt(index: Int, colors: IntArray, fx: Float, fy: Float): Int {
            val g = geometry
            val t = when (direction(index)) {
                Direction.VERTICAL -> fy
                Direction.HORIZONTAL -> fx
                // Von unten links (0, h) nach (w, 0,2 h)
                Direction.DIAGONAL -> (fx * g.w * g.w + fy * 0.8f * g.h * g.h) / (g.w * g.w + 0.64f * g.h * g.h)
            }.coerceIn(0f, 1f)
            if (colors.size == 1) return colors[0]
            val f = t * colors.lastIndex
            val i = f.toInt().coerceAtMost(colors.lastIndex - 1)
            val k = f - i
            val a = colors[i]
            val b = colors[i + 1]
            return Color.rgb(
                (Color.red(a) + (Color.red(b) - Color.red(a)) * k).toInt(),
                (Color.green(a) + (Color.green(b) - Color.green(a)) * k).toInt(),
                (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).toInt(),
            )
        }

        /** Verlaufsrichtung; eine einzelne Touch-Farbe verläuft dunkel unten -> hell oben, Regenbogen quer. */
        fun direction(index: Int): Direction = ALL[index].let {
            if (it.followsTouch && AppState.fluidColor != null) Direction.VERTICAL else it.direction
        }

        /** Aktuelle Farben eines Presets (Touch: Touch-Farbe, LEDs: Panel-Einstellung); auch für die Vorschau in der Schublade. */
        fun previewColors(context: Context, index: Int): IntArray = ALL[index].let {
            when {
                it.followsTouch -> touchColors(AppState.fluidColor)
                it.followsLeds -> ledColors(context)
                it.custom -> intArrayOf(AppState.customLeft, AppState.customRight)
                else -> it.colors
            }
        }
    }
}

/** Icon für die Uhr: Zifferblatt mit zwei Zeigern; hell, solange sie läuft. */
class ClockIconView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val density = resources.displayMetrics.density
    var active = false
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val r = 9 * density // 18 dp wie die anderen Icons
        val cx = width / 2f
        val cy = height / 2f
        paint.alpha = if (active) 255 else ICON_ALPHA
        paint.strokeWidth = 2 * density
        canvas.drawCircle(cx, cy, r - density, paint)
        canvas.drawLine(cx, cy, cx, cy - r * 0.55f, paint)
        canvas.drawLine(cx, cy, cx + r * 0.4f, cy, paint)
    }
}

/** Icon für den Spektrum-Analyzer: drei unterschiedlich hohe Balken; hell, solange er läuft. */
class SpectrumIconView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val density = resources.displayMetrics.density
    var active = false
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val size = 18 * density // wie das Grid-Icon
        val left = (width - size) / 2
        val bottom = (height + size) / 2
        val barW = size * 0.24f
        val gap = (size - 3 * barW) / 2
        paint.alpha = if (active) 255 else ICON_ALPHA
        for ((i, h) in floatArrayOf(0.55f, 1f, 0.75f).withIndex()) {
            val x = left + i * (barW + gap)
            canvas.drawRoundRect(x, bottom - size * h, x + barW, bottom, barW * 0.25f, barW * 0.25f, paint)
        }
    }
}
