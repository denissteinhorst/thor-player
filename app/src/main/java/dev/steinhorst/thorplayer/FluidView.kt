package dev.steinhorst.thorplayer

import android.content.Context
import android.graphics.Color
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.util.Log
import android.util.SparseArray
import android.view.MotionEvent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Flüssigkeits-Effekt hinter dem Touchpad. Eigene Umsetzung von „Stable Fluids“ (Stam 1999) auf der GPU nach
 * Harris, „Fast Fluid Dynamics Simulation on the GPU“ (GPU Gems, Kap. 38), plus Wirbelverstärkung
 * („Vorticity Confinement“, Fedkiw/Stam/Jensen 2001).
 *
 * Finger ziehen farbige Schlieren, Aufsetzen gibt einen kleinen Farbstoß; [wave] schickt bei einem Ausschlag
 * der Stick-LEDs eine Welle vom Rand aus herein ([StickLights]). Gerechnet wird nur, solange noch
 * Farbe sichtbar ist. Farbe und Stärke kommen aus [AppState] (Schublade [ColorDrawer]).
 */
class FluidView(context: Context) : GLSurfaceView(context) {

    /** Ein Anstoß: Mitte und Radius in View-Pixeln, Geschwindigkeit in View-Pixeln/s (y nach unten), Farbe linear. */
    private class Impulse(
        val x: Float, val y: Float, val radius: Float,
        val vx: Float, val vy: Float,
        val r: Float, val g: Float, val b: Float,
        /** Schub-Fläche: Höhe als Vielfaches der Breite (1 = rund, > 1 = breite Druckfront). */
        val stretch: Float = 1f,
        /** Radius der Farbe als Vielfaches von [radius]. */
        val dyeScale: Float = 1f,
        /** Profil des Schubs: 1 = Glocke (Mitte läuft voraus, spitz), 2 = flach (ganze Front drückt gleich, stumpf). */
        val flat: Float = 1f,
    )

    private class Finger(var x: Float, var y: Float) {
        var color = nextColor()
        var colorSince = SystemClock.uptimeMillis()
    }

    private val impulses = ConcurrentLinkedQueue<Impulse>()
    private val fingers = SparseArray<Finger>()
    @Volatile private var lastInputAt = 0L
    private val density = resources.displayMetrics.density

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        preserveEGLContextOnPause = true
        setRenderer(Sim())
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    private var threeFingers = false

    /** Touch-Ereignisse vom Touchpad (gleiche Koordinaten, beide füllen den ganzen Bildschirm). */
    fun touch(e: MotionEvent) {
        val k = strength
        if (k <= 0f) {
            fingers.clear()
            return
        }
        // Drei Finger sind eine Geste (Visualisierung zeigen/ausblenden): nichts malen, bis alle Finger weg sind
        if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN && e.pointerCount >= 3) {
            threeFingers = true
            fingers.clear()
        }
        if (threeFingers) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) threeFingers = false
            return
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                val f = Finger(e.getX(i), e.getY(i))
                fingers.put(e.getPointerId(i), f)
                drop(f.x, f.y, f.color, TAP_BOOST, TAP_SPEED, k)
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) {
                val f = fingers[e.getPointerId(i)] ?: continue
                // Zwischenpunkte mitnehmen, damit schnelle Striche nicht zu Perlen zerfallen
                for (h in 0 until e.historySize) stroke(f, e.getHistoricalX(i, h), e.getHistoricalY(i, h), k)
                stroke(f, e.getX(i), e.getY(i), k)
            }
            MotionEvent.ACTION_POINTER_UP -> fingers.remove(e.getPointerId(e.actionIndex))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> fingers.clear()
        }
    }

    /** Farbstoß an einer Stelle (Anteile von Breite/Höhe, y von oben), z. B. als Vorschau der gewählten Farbe. */
    fun burst(fx: Float, fy: Float) {
        val k = strength
        if (k <= 0f) return
        drop(fx * width, fy * height, nextColor(), BURST_BOOST, BURST_SPEED, k)
    }

    /** Beim nächsten Bild alles löschen (Farbe, Strömung, Leuchten). */
    @Volatile private var clearPending = false

    /** Effekt sofort leeren statt ausklingen lassen (z. B. Drei-Finger-Wisch runter). */
    fun clear() {
        impulses.clear()
        waveAt = 0L
        thump = 0f
        shimmer = 0f
        kickAt = 0L
        clearPending = true
        requestRender()
    }

    /** Zuletzt eine Stick-Welle angestoßen: so lange rechnet die Simulation mit [waveStrength]. */
    @Volatile private var waveAt = 0L
    /** Simulationsstärke nach Wellen: bestimmt, wie lange sie stehen bleiben (Sticks-Intensität). */
    @Volatile private var waveStrength = WAVE_STRENGTH

    /** Sticks-Slider -> Simulationsstärke nach Wellen (ganz links 0,4-fach, Standard 1-fach, ganz rechts knapp 2-fach). */
    private fun touchWave() {
        waveAt = SystemClock.uptimeMillis()
        val rel = AppState.stickIntensity / AppState.DEFAULT_STICK_INTENSITY
        waveStrength = WAVE_STRENGTH * (0.4f + 0.6f * rel.pow(1.4f))
    }

    /** Pegel der Höhen (0..1) von den Sticks: lässt das Leuchten (Bloom) flimmern. */
    @Volatile private var shimmer = 0f

    /** Leucht-Stoß eines Bass-Schlags mit Wucht (0..1), klingt schnell ab. */
    @Volatile private var thump = 0f

    /** Zeitpunkt (System.nanoTime) und Stärke des letzten Bass-Schlags, für den Zoom. */
    @Volatile private var kickAt = 0L
    @Volatile private var kickAmp = 0f

    /** Bass-Puls von [StickLights] (beliebiger Thread): Bild zoomt kurz heran wie das Spektrum oben, Wucht bis doppelt so weit. */
    fun bassKick(power: Float, punch: Float) {
        kickAmp = (0.5f + 0.5f * sqrt(power.coerceIn(0f, 1f))) * (1f + punch.coerceIn(0f, 1f))
        kickAt = System.nanoTime()
        if (renderMode != RENDERMODE_CONTINUOUSLY) renderMode = RENDERMODE_CONTINUOUSLY
    }

    /** Zoomfaktor-Zuschlag jetzt: schnell rein ([KICK_ATTACK_MS]), weich zurück (Zeitkonstante [KICK_DECAY_MS]). */
    private fun kickZoom(now: Long): Float {
        if (kickAt == 0L) return 0f
        val ms = (now - kickAt) / 1e6f
        val env = if (ms < KICK_ATTACK_MS) ms / KICK_ATTACK_MS else exp(-(ms - KICK_ATTACK_MS) / KICK_DECAY_MS)
        return if (env < 0.01f) 0f else KICK_ZOOM * kickAmp * env
    }

    /**
     * Ausschlag eines Sticks am linken bzw. rechten Rand auf Höhe [fy] (Anteil der Höhe, von oben); [power] 0..1.
     * Ein Schuss aus dem Stick: mehrere Tupfer hintereinander auf einer geraden Linie ins Bild, alle mit demselben
     * kräftigen Schub. So steht sofort ein langgezogener Strahl da, der klar vom Stick ausgeht.
     * Bass: kein Strahl, sondern ein Schlag: breite, flache Druckfront (hoch statt lang), großer runder Farbklecks
     * am Rand und ein kurzer Leucht-Stoß. Höhen: schlanker, schneller Strahl.
     */
    fun wave(fromLeft: Boolean, fy: Float, color: Int, power: Float, bass: Boolean, spread: Float = 1f, punch: Float = 0f) {
        if (width == 0) return
        val p = power.coerceIn(0f, 1f)
        if (p < (if (bass) BASS_MIN else TREBLE_MIN)) return
        touchWave()
        if (DebugTrace.on) DebugTrace.log("W ${if (fromLeft) "L" else "R"} ${if (bass) "B" else "T"} $p $spread $punch")
        val side = if (fromLeft) 1f else -1f
        val x0 = if (fromLeft) 0f else width.toFloat()
        val y = fy * height
        // [spread]: breiter, wenn die Nachbarfrequenzen mit ausschlagen (Farbmenge wächst mit der Fläche mit)
        // [punch] 0..1: großer Sprung (z. B. Einsatz nach einem Break) schießt mehr Farbe, schneller und breiter
        val k = punch.coerceIn(0f, 1f)
        val r = radius(WAVE_STRENGTH) * (if (bass) BASS_SIZE else TREBLE_SIZE) * spread * (1f + PUNCH_SIZE * k)
        val n = if (bass) BASS_SHOT else TREBLE_SHOT
        val speed = (if (bass) BASS_SPEED else TREBLE_SPEED) * (0.5f + 0.5f * p) * (1f + PUNCH_SPEED * k)
        // Helligkeit wie bei den Höhen (linear mit der Stärke); ein großer Sprung im EQ (Wucht) legt beim Bass drauf
        val a = BRIGHTNESS / n * sqrt(spread) * (if (bass) BASS_GAIN * p * (1f + PUNCH_GAIN * k) else TREBLE_GAIN * p)
        if (bass) {
            // Aufleuchten nur bei Wucht (großer Sprung), quadratisch: normale Schläge leuchten praktisch nicht
            thump = max(thump, p * k * k)
            // Farbklecks ist größer als ein Tupfer: Menge je Fläche zurücknehmen, damit es nicht dauerhaft überstrahlt
            val ad = a / (BASS_DYE * BASS_DYE)
            push(Impulse(x0 + side * r * BASS_INSET, y, r, side * speed, 0f,
                Color.red(color) / 255f * ad, Color.green(color) / 255f * ad, Color.blue(color) / 255f * ad,
                stretch = BASS_STRETCH, dyeScale = BASS_DYE, flat = BASS_FLAT))
            return
        }
        for (i in 0 until n) {
            push(Impulse(x0 + side * r * TREBLE_STEP * i, y, r, side * speed, 0f,
                Color.red(color) / 255f * a, Color.green(color) / 255f * a, Color.blue(color) / 255f * a))
        }
    }

    /**
     * Leiser Bass-Strom von den Sticks (bei jedem FFT, [amount] 0..1): ein kleiner, schwacher Tupfer vom Stick ins Bild,
     * damit auch Bass ohne erkannten Kick sichtbar mitfließt.
     */
    fun flow(fromLeft: Boolean, fy: Float, color: Int, amount: Float) {
        if (width == 0) return
        val k = amount.coerceIn(0f, 1f)
        touchWave()
        val side = if (fromLeft) 1f else -1f
        val r = radius(WAVE_STRENGTH) * FLOW_SIZE * (0.7f + 0.6f * k)
        val x = (if (fromLeft) 0f else width.toFloat()) + side * r * 0.3f
        val a = BRIGHTNESS * FLOW_GAIN * k
        push(Impulse(x, fy * height, r, side * FLOW_SPEED * (0.4f + 0.6f * k), 0f,
            Color.red(color) / 255f * a, Color.green(color) / 255f * a, Color.blue(color) / 255f * a))
    }

    /** Pegel von den Sticks bei jedem FFT: hält den Musik-Modus wach, Höhen steuern das Flimmern. */
    fun levels(treble: Float) {
        shimmer = treble.coerceIn(0f, 1f)
        if (treble > 0.05f) touchWave()
    }

    private fun stroke(f: Finger, x: Float, y: Float, k: Float) {
        val dx = x - f.x
        val dy = y - f.y
        if (dx == 0f && dy == 0f) return
        f.x = x; f.y = y
        val now = SystemClock.uptimeMillis()
        if (now - f.colorSince > COLOR_CHANGE_MS) {
            f.color = nextColor()
            f.colorSince = now
        }
        val c = f.color
        val a = BRIGHTNESS * k
        push(Impulse(x, y, radius(k), dx * DRAG_GAIN * k, dy * DRAG_GAIN * k, c[0] * a, c[1] * a, c[2] * a))
    }

    /** Farbe ohne Fingerbewegung, mit zufälligem Schubs bis [speed] (View-Pixel/s). */
    private fun drop(x: Float, y: Float, c: FloatArray, boost: Float, speed: Float, k: Float) {
        val a = BRIGHTNESS * boost * k
        push(Impulse(x, y, radius(k),
            speed * k * (Math.random().toFloat() - 0.5f), speed * k * (Math.random().toFloat() - 0.5f),
            c[0] * a, c[1] * a, c[2] * a))
    }

    /** Fläche wächst linear mit der Stärke. */
    private fun radius(k: Float) = SPLAT_RADIUS_DP * density * sqrt(k)

    private fun push(i: Impulse) {
        impulses.add(i)
        lastInputAt = SystemClock.uptimeMillis()
        if (renderMode != RENDERMODE_CONTINUOUSLY) renderMode = RENDERMODE_CONTINUOUSLY
    }

    private companion object {
        /** Kürzere Seite des Geschwindigkeitsgitters bzw. der Farbebene in Zellen. */
        const val GRID = 128
        const val DYE_GRID = 1024
        const val JACOBI_STEPS = 20
        /** Anteil des letzten Drucks als Startwert für den Löser. */
        const val PRESSURE_CARRY = 0.1f
        /** Abklingrate pro Sekunde (e-Funktion) für Farbe bzw. Bewegung. */
        const val DYE_FADE = 2.9f
        const val VELOCITY_FADE = 2.3f
        /** Stärke der Wirbelverstärkung (ε bei Fedkiw). */
        const val VORTICITY = 6.9f
        /** Radius eines Farbtupfers (1/e), in dp. */
        const val SPLAT_RADIUS_DP = 25.5f
        /** Fingerweg in Pixeln → Anstoß in Pixeln/s. */
        const val DRAG_GAIN = 34f
        const val TAP_SPEED = 43f
        const val BURST_SPEED = 2150f
        /** Farbmenge pro Tupfer; Aufsetzen und Vorschau geben ein Vielfaches. */
        const val BRIGHTNESS = 0.19f
        const val TAP_BOOST = 10f
        const val BURST_BOOST = 8f
        /** Belichtung der Anzeige; viel Farbe läuft weich ins Helle statt hart abzuschneiden. */
        const val EXPOSURE = 1.5f
        const val COLOR_CHANGE_MS = 100L
        /** Stick-Wellen: Simulationsstärke danach (Verblassen, Wirbel) und wie lange sie gilt. */
        const val WAVE_STRENGTH = 1.4f
        const val WAVE_HOLD_MS = 2000L
        /** Musik-Schüsse: ab welcher Stärke, Farbmenge (gesamt), Dicke (Vielfaches eines Tupfers), Tempo (Pixel/s), Tupfer je Schuss. */
        const val BASS_MIN = 0.08f
        /** Farbmenge eines Bass-Schusses: gleich wie bei den Höhen ([TREBLE_GAIN]), dazu die Wucht ([PUNCH_GAIN]). */
        const val BASS_GAIN = 4.5f
        const val BASS_SIZE = 1.45f
        const val BASS_SPEED = 2000f
        const val BASS_SHOT = 1
        /** Bass-Schlag: Druckfront Höhe/Breite, Farbklecks (Vielfaches der Dicke), Mitte so weit vom Rand (Vielfaches der Dicke). */
        const val BASS_STRETCH = 1.7f
        const val BASS_DYE = 1.3f
        /** Flaches Schub-Profil des Bass-Schlags (siehe [Impulse.flat]). */
        const val BASS_FLAT = 2.5f
        const val BASS_INSET = 0.3f
        /** Leucht-Stoß des Bass-Schlags bei voller Wucht (wie volles Höhen-Flimmern), Abklingrate pro Sekunde. */
        const val BLOOM_THUMP = 0.45f
        const val THUMP_FADE = 9f
        /** Bass-Zoom wie beim Spektrum ([SpectrumView]): höchstens so viel größer (Anteil), Anstieg und Abklingen in ms. */
        const val KICK_ZOOM = 0.03f
        const val KICK_ATTACK_MS = 35f
        const val KICK_DECAY_MS = 130f
        const val TREBLE_MIN = 0.08f
        const val TREBLE_GAIN = 7f
        const val TREBLE_SIZE = 0.75f
        const val TREBLE_SPEED = 4600f
        const val TREBLE_SHOT = 3
        /** Abstand der Tupfer im Höhen-Schuss (Vielfaches der Dicke). */
        /** Wucht (großer Sprung) bei voller Stärke: Farbmenge (Bass), Dicke und Tempo als Zuschlag (1 = doppelt). */
        const val PUNCH_GAIN = 2.5f
        /** Bass-Strom (20 Tupfer/s): Farbmenge je Tupfer bei voller Menge, Dicke (Vielfaches eines Tupfers), Tempo (Pixel/s). */
        const val FLOW_GAIN = 0.35f
        const val FLOW_SIZE = 0.8f
        const val FLOW_SPEED = 1400f
        const val PUNCH_SIZE = 0.6f
        const val PUNCH_SPEED = 1.6f
        const val TREBLE_STEP = 0.8f
        /** Bloom: Gitter der ersten Stufe, Anzahl Stufen, Schwelle mit weichem Übergang, Stärke, Flimmern durch Höhen. */
        const val BLOOM_GRID = 256
        const val BLOOM_LEVELS = 6
        const val BLOOM_THRESHOLD = 0.45f
        const val BLOOM_KNEE = 0.35f
        const val BLOOM_AMOUNT = 0.35f
        const val BLOOM_SHIMMER = 0.45f
        /** So lange nach der letzten Berührung ist alles verblasst; danach ruht der Renderer. */
        const val IDLE_AFTER_MS = 12000L

        /** Multiplikator auf alle Werte: Slider-Standard = 1, ganz rechts = doppelt, ganz links = aus. */
        val strength get() = AppState.fluidIntensity / AppState.DEFAULT_FLUID_INTENSITY

        /** Gewählte Farbe bzw. bei Regenbogen eine zufällige, als RGB 0..1. */
        fun nextColor(): FloatArray {
            val c = AppState.fluidColor ?: Color.HSVToColor(floatArrayOf(Math.random().toFloat() * 360f, 1f, 1f))
            return floatArrayOf(Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f)
        }
    }

    // --- GPU ---

    /** Textur mit Framebuffer. */
    private class Target(val w: Int, val h: Int, internalFormat: Int, format: Int, linear: Boolean) {
        val tex: Int
        val fbo: Int

        init {
            val id = IntArray(1)
            glGenTextures(1, id, 0)
            tex = id[0]
            glBindTexture(GL_TEXTURE_2D, tex)
            val filter = if (linear) GL_LINEAR else GL_NEAREST
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
            glTexImage2D(GL_TEXTURE_2D, 0, internalFormat, w, h, 0, format, GL_HALF_FLOAT, null)
            glGenFramebuffers(1, id, 0)
            fbo = id[0]
            glBindFramebuffer(GL_FRAMEBUFFER, fbo)
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0)
            glViewport(0, 0, w, h)
            glClearColor(0f, 0f, 0f, 0f)
            glClear(GL_COLOR_BUFFER_BIT)
        }

        fun release() {
            glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            glDeleteTextures(1, intArrayOf(tex), 0)
        }
    }

    /** Zwei Targets im Wechsel: aus [cur] lesen, in [next] schreiben, dann [flip]. */
    private class Field(w: Int, h: Int, internalFormat: Int, format: Int, linear: Boolean) {
        var cur = Target(w, h, internalFormat, format, linear)
        var next = Target(w, h, internalFormat, format, linear)
        fun flip() { val t = cur; cur = next; next = t }
        fun release() { cur.release(); next.release() }
    }

    private class Shader(vertex: Int, fragment: String) {
        val program = glCreateProgram()
        private val locations = HashMap<String, Int>()

        init {
            glAttachShader(program, vertex)
            glAttachShader(program, compileShader(GL_FRAGMENT_SHADER, fragment))
            glLinkProgram(program)
            val ok = IntArray(1)
            glGetProgramiv(program, GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) Log.e(TAG, "fluid: link failed: ${glGetProgramInfoLog(program)}")
        }

        fun use() = glUseProgram(program)
        fun loc(name: String) = locations.getOrPut(name) { glGetUniformLocation(program, name) }

        /** Textur an [unit] binden und dem Sampler [name] zuweisen. */
        fun sampler(name: String, t: Target, unit: Int) {
            glActiveTexture(GL_TEXTURE0 + unit)
            glBindTexture(GL_TEXTURE_2D, t.tex)
            glUniform1i(loc(name), unit)
        }
    }

    private inner class Sim : Renderer {
        private var viewW = 1
        private var viewH = 1
        private var lastFrame = 0L

        private lateinit var impulseShader: Shader
        private lateinit var advectShader: Shader
        private lateinit var curlShader: Shader
        private lateinit var confineShader: Shader
        private lateinit var divergenceShader: Shader
        private lateinit var scaleShader: Shader
        private lateinit var jacobiShader: Shader
        private lateinit var projectShader: Shader
        private lateinit var displayShader: Shader
        private lateinit var prefilterShader: Shader
        private lateinit var blurShader: Shader
        /** Bloom-Stufen, jede halb so groß wie die vorige. */
        private var bloom = emptyList<Target>()
        /** Angezeigte Bloom-Stärke (geglättet). */
        private var bloomShown = 0f

        private var velocity: Field? = null
        private lateinit var dye: Field
        private lateinit var pressure: Field
        private lateinit var curl: Target
        private lateinit var divergence: Target

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            val vs = compileShader(GL_VERTEX_SHADER, QUAD_VS)
            impulseShader = Shader(vs, IMPULSE_FS)
            advectShader = Shader(vs, ADVECT_FS)
            curlShader = Shader(vs, CURL_FS)
            confineShader = Shader(vs, CONFINE_FS)
            divergenceShader = Shader(vs, DIVERGENCE_FS)
            scaleShader = Shader(vs, SCALE_FS)
            jacobiShader = Shader(vs, JACOBI_FS)
            projectShader = Shader(vs, PROJECT_FS)
            displayShader = Shader(vs, DISPLAY_FS)
            prefilterShader = Shader(vs, PREFILTER_FS)
            blurShader = Shader(vs, BLUR_FS)
            bloom = emptyList()

            // Ein Rechteck über das ganze Ziel, als Dreiecksstreifen
            val corners = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
            val buf = ByteBuffer.allocateDirect(corners.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(corners)
            buf.position(0)
            val id = IntArray(1)
            glGenBuffers(1, id, 0)
            glBindBuffer(GL_ARRAY_BUFFER, id[0])
            glBufferData(GL_ARRAY_BUFFER, corners.size * 4, buf, GL_STATIC_DRAW)
            glEnableVertexAttribArray(0)
            glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, 0)
            // Tupfer werden aufaddiert
            glBlendFunc(GL_ONE, GL_ONE)
            // Neuer Kontext: alte Texturen sind ungültig
            velocity = null
            lastFrame = SystemClock.uptimeMillis()
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewW = width; viewH = height
            velocity?.let {
                it.release(); dye.release(); pressure.release(); curl.release(); divergence.release()
            }
            val (gw, gh) = gridSize(GRID)
            val (dw, dh) = gridSize(DYE_GRID)
            velocity = Field(gw, gh, GL_RG16F, GL_RG, true)
            pressure = Field(gw, gh, GL_R16F, GL_RED, false)
            curl = Target(gw, gh, GL_R16F, GL_RED, false)
            divergence = Target(gw, gh, GL_R16F, GL_RED, false)
            dye = Field(dw, dh, GL_RGBA16F, GL_RGBA, true)
            bloom.forEach { it.release() }
            val (bw, bh) = gridSize(BLOOM_GRID)
            bloom = (0 until BLOOM_LEVELS).map { Target(max(bw shr it, 2), max(bh shr it, 2), GL_RGBA16F, GL_RGBA, true) }
        }

        /**
         * Bloom: helle Stellen herausfiltern, schrittweise verkleinern (jede Stufe weicher) und wieder
         * aufaddieren; das Ergebnis liegt in der ersten Stufe.
         */
        private fun bloomPass() {
            prefilterShader.use()
            prefilterShader.sampler("source", dye.cur, 0)
            glUniform1f(prefilterShader.loc("threshold"), BLOOM_THRESHOLD)
            glUniform1f(prefilterShader.loc("knee"), BLOOM_KNEE)
            run(bloom[0])
            blurShader.use()
            for (i in 1 until bloom.size) {
                blurShader.sampler("source", bloom[i - 1], 0)
                run(bloom[i])
            }
            glEnable(GL_BLEND)
            for (i in bloom.lastIndex downTo 1) {
                blurShader.sampler("source", bloom[i], 0)
                run(bloom[i - 1])
            }
            glDisable(GL_BLEND)
        }

        /** Gitter im Seitenverhältnis der View mit quadratischen Zellen, kürzere Seite = [short] Zellen. */
        private fun gridSize(short: Int): Pair<Int, Int> =
            if (viewW >= viewH) (short.toFloat() * viewW / viewH).roundToInt() to short
            else short to (short.toFloat() * viewH / viewW).roundToInt()

        /** Shader über das ganze Ziel laufen lassen (null = Bildschirm). */
        private fun run(out: Target?) {
            if (out == null) {
                glBindFramebuffer(GL_FRAMEBUFFER, 0)
                glViewport(0, 0, viewW, viewH)
            } else {
                glBindFramebuffer(GL_FRAMEBUFFER, out.fbo)
                glViewport(0, 0, out.w, out.h)
            }
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        }

        override fun onDrawFrame(gl: GL10?) {
            val vel = velocity ?: return
            if (clearPending) {
                clearPending = false
                impulses.clear()
                for (t in listOf(vel.cur, vel.next, dye.cur, dye.next, pressure.cur, pressure.next, curl, divergence) + bloom) {
                    glBindFramebuffer(GL_FRAMEBUFFER, t.fbo)
                    glViewport(0, 0, t.w, t.h)
                    glClearColor(0f, 0f, 0f, 0f)
                    glClear(GL_COLOR_BUFFER_BIT)
                }
                bloomShown = 0f
                glBindFramebuffer(GL_FRAMEBUFFER, 0)
                glViewport(0, 0, viewW, viewH)
                glClearColor(0f, 0f, 0f, 1f)
                glClear(GL_COLOR_BUFFER_BIT)
                renderMode = RENDERMODE_WHEN_DIRTY
                return
            }
            val now = SystemClock.uptimeMillis()
            val dt = min((now - lastFrame) / 1000f, 1f / 60f)
            lastFrame = now
            // Nach einer Stick-Welle mit voller Stärke rechnen, sonst nach dem Slider
            val music = now - waveAt < WAVE_HOLD_MS * max(waveStrength / WAVE_STRENGTH, 1f)
            val k = if (music) max(strength, waveStrength) else max(strength, 0.1f)
            // Bloom nur zur Musik; Höhen lassen ihn flimmern, An- und Abschwellen weich
            // Bass-Schlag mit Wucht: sofort hell, dann schnell zurück; nie dunkler als die Höhen, aber auch nicht obendrauf
            val hit = thump
            thump = hit * exp(-THUMP_FADE * dt)
            val bloomTarget = if (music) BLOOM_AMOUNT + max(BLOOM_SHIMMER * shimmer, BLOOM_THUMP * hit) else 0f
            bloomShown += (bloomTarget - bloomShown) * (if (bloomTarget > bloomShown) 1f else min(1f, dt * 14f))

            var applied = 0
            while (true) { applyImpulse(impulses.poll() ?: break, vel); applied++ }
            if (applied > 0 && DebugTrace.on) DebugTrace.log("R $applied")

            // 1. Bewegung mit sich selbst mitführen
            advect(vel.cur, vel.next, vel, exp(-VELOCITY_FADE / k * dt), dt)
            vel.flip()

            // 2. Wirbel verstärken (Fedkiw): Kraft ε·ω·(N × z), N zeigt zu stärkeren Wirbeln
            curlShader.use()
            curlShader.sampler("velocity", vel.cur, 0)
            run(curl)
            confineShader.use()
            confineShader.sampler("velocity", vel.cur, 0)
            confineShader.sampler("curl", curl, 1)
            glUniform1f(confineShader.loc("epsilon"), VORTICITY * k)
            glUniform1f(confineShader.loc("dt"), dt)
            run(vel.next)
            vel.flip()

            // 3. Divergenzfrei machen: Poisson-Gleichung für den Druck per Jacobi lösen, dann dessen Gradient abziehen
            divergenceShader.use()
            divergenceShader.sampler("velocity", vel.cur, 0)
            run(divergence)
            scaleShader.use()
            scaleShader.sampler("source", pressure.cur, 0)
            glUniform1f(scaleShader.loc("factor"), PRESSURE_CARRY)
            run(pressure.next)
            pressure.flip()
            jacobiShader.use()
            jacobiShader.sampler("divergence", divergence, 1)
            repeat(JACOBI_STEPS) {
                jacobiShader.sampler("pressure", pressure.cur, 0)
                run(pressure.next)
                pressure.flip()
            }
            projectShader.use()
            projectShader.sampler("velocity", vel.cur, 0)
            projectShader.sampler("pressure", pressure.cur, 1)
            run(vel.next)
            vel.flip()

            // 4. Farbe mit der Strömung mitführen
            advect(dye.cur, dye.next, vel, exp(-DYE_FADE / k * dt), dt)
            dye.flip()

            val glow = bloomShown > 0.01f
            if (glow) bloomPass()
            displayShader.use()
            displayShader.sampler("dye", dye.cur, 0)
            displayShader.sampler("bloom", bloom[0], 1)
            glUniform1f(displayShader.loc("exposure"), EXPOSURE)
            glUniform1f(displayShader.loc("bloomAmount"), if (glow) bloomShown else 0f)
            glUniform1f(displayShader.loc("zoom"), kickZoom(System.nanoTime()))
            run(null)

            if (now - lastInputAt > IDLE_AFTER_MS * max(k, 1f) && impulses.isEmpty()) renderMode = RENDERMODE_WHEN_DIRTY
        }

        /** Semi-Lagrange: jeder Punkt holt sich, was vor dt stromaufwärts lag, und verblasst um [fade]. */
        private fun advect(source: Target, into: Target, vel: Field, fade: Float, dt: Float) {
            advectShader.use()
            advectShader.sampler("velocity", vel.cur, 0)
            advectShader.sampler("source", source, 1)
            glUniform1f(advectShader.loc("dt"), dt)
            glUniform1f(advectShader.loc("fade"), fade)
            run(into)
        }

        /** Gauß-Tupfer additiv in Geschwindigkeit und Farbe, beschränkt auf seine Umgebung. */
        private fun applyImpulse(i: Impulse, vel: Field) {
            impulseShader.use()
            glUniform2f(impulseShader.loc("center"), i.x / viewW, 1f - i.y / viewH)
            glUniform2f(impulseShader.loc("viewSize"), viewW.toFloat(), viewH.toFloat())
            glUniform2f(impulseShader.loc("radius"), i.radius, i.radius * i.stretch)
            glUniform1f(impulseShader.loc("profile"), i.flat)
            glEnable(GL_BLEND)
            glEnable(GL_SCISSOR_TEST)

            // Pixel/s → Zellen/s, y nach oben
            val cells = vel.cur.w.toFloat() / viewW
            glUniform4f(impulseShader.loc("amount"), i.vx * cells, -i.vy * cells, 0f, 0f)
            splatInto(vel.cur, i, i.radius * max(1f, i.stretch))
            glUniform2f(impulseShader.loc("radius"), i.radius * i.dyeScale, i.radius * i.dyeScale)
            glUniform1f(impulseShader.loc("profile"), 1f)
            glUniform4f(impulseShader.loc("amount"), i.r, i.g, i.b, 0f)
            splatInto(dye.cur, i, i.radius * i.dyeScale)

            glDisable(GL_SCISSOR_TEST)
            glDisable(GL_BLEND)
        }

        private fun splatInto(t: Target, i: Impulse, radius: Float) {
            val s = t.w.toFloat() / viewW
            val reach = radius * 3f * s
            val cx = i.x * s
            val cy = (viewH - i.y) * s
            val x0 = (cx - reach).toInt().coerceIn(0, t.w)
            val y0 = (cy - reach).toInt().coerceIn(0, t.h)
            val x1 = (cx + reach).toInt().coerceIn(0, t.w)
            val y1 = (cy + reach).toInt().coerceIn(0, t.h)
            if (x1 <= x0 || y1 <= y0) return
            glScissor(x0, y0, x1 - x0 + 1, y1 - y0 + 1)
            run(t)
        }
    }
}

private fun compileShader(type: Int, src: String): Int {
    val s = glCreateShader(type)
    glShaderSource(s, src.trimIndent())
    glCompileShader(s)
    val ok = IntArray(1)
    glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
    if (ok[0] == 0) Log.e(TAG, "fluid: compile failed: ${glGetShaderInfoLog(s)}")
    return s
}

// --- Shader (GLSL ES 3.00). Gitter-Shader lesen Nachbarzellen per texelFetch; außerhalb gilt die Randzelle. ---

private const val QUAD_VS = """
    #version 300 es
    layout(location = 0) in vec2 corner;
    out vec2 uv;
    void main() {
        uv = corner * 0.5 + 0.5;
        gl_Position = vec4(corner, 0.0, 1.0);
    }
"""

/** Gemeinsamer Kopf der Gitter-Shader: eigene Zelle und Zugriff auf Nachbarn. */
private const val GRID_HEAD = """
    #version 300 es
    precision highp float;
    precision highp int;
    out vec4 result;
    ivec2 cell() { return ivec2(gl_FragCoord.xy); }
    vec4 at(sampler2D t, ivec2 c) { return texelFetch(t, clamp(c, ivec2(0), textureSize(t, 0) - 1), 0); }
"""

private const val IMPULSE_FS = """
    #version 300 es
    precision highp float;
    in vec2 uv;
    out vec4 result;
    uniform vec2 center;
    uniform vec2 viewSize;
    uniform vec2 radius;
    uniform float profile;
    uniform vec4 amount;
    void main() {
        vec2 d = (uv - center) * viewSize / radius;
        result = amount * exp(-pow(dot(d, d), profile));
    }
"""

private const val ADVECT_FS = """
    #version 300 es
    precision highp float;
    in vec2 uv;
    out vec4 result;
    uniform sampler2D velocity;
    uniform sampler2D source;
    uniform float dt;
    uniform float fade;
    void main() {
        // Geschwindigkeit ist in Zellen/s des Geschwindigkeitsgitters
        vec2 v = texture(velocity, uv).xy;
        vec2 from = uv - dt * v / vec2(textureSize(velocity, 0));
        result = texture(source, from) * fade;
    }
"""

private const val CURL_FS = GRID_HEAD + """
    uniform sampler2D velocity;
    void main() {
        ivec2 c = cell();
        float dvdx = at(velocity, c + ivec2(1, 0)).y - at(velocity, c - ivec2(1, 0)).y;
        float dudy = at(velocity, c + ivec2(0, 1)).x - at(velocity, c - ivec2(0, 1)).x;
        result = vec4(0.5 * (dvdx - dudy), 0.0, 0.0, 1.0);
    }
"""

private const val CONFINE_FS = GRID_HEAD + """
    uniform sampler2D velocity;
    uniform sampler2D curl;
    uniform float epsilon;
    uniform float dt;
    void main() {
        ivec2 c = cell();
        vec2 grad = 0.5 * vec2(
            abs(at(curl, c + ivec2(1, 0)).x) - abs(at(curl, c - ivec2(1, 0)).x),
            abs(at(curl, c + ivec2(0, 1)).x) - abs(at(curl, c - ivec2(0, 1)).x));
        vec2 n = grad / (length(grad) + 1e-5);
        float w = at(curl, c).x;
        vec2 v = at(velocity, c).xy + dt * epsilon * w * vec2(n.y, -n.x);
        result = vec4(clamp(v, -1000.0, 1000.0), 0.0, 1.0);
    }
"""

private const val DIVERGENCE_FS = GRID_HEAD + """
    uniform sampler2D velocity;
    void main() {
        ivec2 c = cell();
        float dudx = at(velocity, c + ivec2(1, 0)).x - at(velocity, c - ivec2(1, 0)).x;
        float dvdy = at(velocity, c + ivec2(0, 1)).y - at(velocity, c - ivec2(0, 1)).y;
        result = vec4(0.5 * (dudx + dvdy), 0.0, 0.0, 1.0);
    }
"""

private const val SCALE_FS = GRID_HEAD + """
    uniform sampler2D source;
    uniform float factor;
    void main() { result = at(source, cell()) * factor; }
"""

private const val JACOBI_FS = GRID_HEAD + """
    uniform sampler2D pressure;
    uniform sampler2D divergence;
    void main() {
        ivec2 c = cell();
        float sum = at(pressure, c + ivec2(1, 0)).x + at(pressure, c - ivec2(1, 0)).x
                  + at(pressure, c + ivec2(0, 1)).x + at(pressure, c - ivec2(0, 1)).x;
        result = vec4((sum - at(divergence, c).x) * 0.25, 0.0, 0.0, 1.0);
    }
"""

/** Druckgradient abziehen; an den Wänden fließt nichts hinaus (Normalanteil = 0). */
private const val PROJECT_FS = GRID_HEAD + """
    uniform sampler2D velocity;
    uniform sampler2D pressure;
    void main() {
        ivec2 c = cell();
        ivec2 last = textureSize(velocity, 0) - 1;
        vec2 grad = 0.5 * vec2(
            at(pressure, c + ivec2(1, 0)).x - at(pressure, c - ivec2(1, 0)).x,
            at(pressure, c + ivec2(0, 1)).x - at(pressure, c - ivec2(0, 1)).x);
        vec2 v = at(velocity, c).xy - grad;
        if (c.x == 0 || c.x == last.x) v.x = 0.0;
        if (c.y == 0 || c.y == last.y) v.y = 0.0;
        result = vec4(v, 0.0, 1.0);
    }
"""

/** Farbe mit etwas Relief (Licht von oben links, Helligkeit als Höhe) und weicher Sättigung. */
private const val DISPLAY_FS = """
    #version 300 es
    precision highp float;
    in vec2 uv;
    out vec4 result;
    uniform sampler2D dye;
    uniform sampler2D bloom;
    uniform float exposure;
    uniform float bloomAmount;
    uniform float zoom;
    float height(vec2 p) { vec3 c = texture(dye, p).rgb; return max(c.r, max(c.g, c.b)); }
    void main() {
        // Bass-Zoom: um die Mitte vergrößert anzeigen
        vec2 zuv = (uv - 0.5) / (1.0 + zoom) + 0.5;
        vec2 px = 1.0 / vec2(textureSize(dye, 0));
        vec3 c = texture(dye, zuv).rgb;
        vec2 slope = vec2(height(zuv + vec2(px.x, 0.0)) - height(zuv - vec2(px.x, 0.0)),
                          height(zuv + vec2(0.0, px.y)) - height(zuv - vec2(0.0, px.y)));
        vec3 n = normalize(vec3(-slope * 4.0, 1.0));
        float light = mix(0.7, 1.0, clamp(dot(n, normalize(vec3(-0.4, 0.4, 1.0))), 0.0, 1.0));
        c = c * light + texture(bloom, zuv).rgb * bloomAmount;
        result = vec4(1.0 - exp(-c * exposure), 1.0);
    }
"""

/** Bloom, Schritt 1: nur was über der Schwelle liegt, mit weichem Übergang ([knee]). */
private const val PREFILTER_FS = """
    #version 300 es
    precision highp float;
    in vec2 uv;
    out vec4 result;
    uniform sampler2D source;
    uniform float threshold;
    uniform float knee;
    void main() {
        vec3 c = texture(source, uv).rgb;
        float br = max(c.r, max(c.g, c.b));
        float soft = clamp(br - threshold + knee, 0.0, 2.0 * knee);
        soft = soft * soft / (4.0 * knee + 1e-4);
        float w = max(soft, br - threshold) / max(br, 1e-4);
        result = vec4(c * w, 1.0);
    }
"""

/** Bloom, Verkleinern und Vergrößern: vier versetzte, linear gefilterte Abtastungen der Quelle. */
private const val BLUR_FS = """
    #version 300 es
    precision highp float;
    in vec2 uv;
    out vec4 result;
    uniform sampler2D source;
    void main() {
        vec2 t = 1.0 / vec2(textureSize(source, 0));
        vec3 c = texture(source, uv + vec2(-t.x, -t.y)).rgb + texture(source, uv + vec2(t.x, -t.y)).rgb
               + texture(source, uv + vec2(-t.x, t.y)).rgb + texture(source, uv + vec2(t.x, t.y)).rgb;
        result = vec4(c * 0.25, 1.0);
    }
"""
