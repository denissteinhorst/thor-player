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
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Flüssigkeits-Effekt hinter dem Touchpad. Eigene Umsetzung von „Stable Fluids“ (Stam 1999) auf der GPU nach
 * Harris, „Fast Fluid Dynamics Simulation on the GPU“ (GPU Gems, Kap. 38), plus Wirbelverstärkung
 * („Vorticity Confinement“, Fedkiw/Stam/Jensen 2001).
 *
 * Finger ziehen farbige Schlieren, Aufsetzen gibt einen kleinen Farbstoß. Gerechnet wird nur, solange noch
 * Farbe sichtbar ist. Farbe und Stärke kommen aus [AppState] (Schublade [ColorDrawer]).
 */
class FluidView(context: Context) : GLSurfaceView(context) {

    /** Ein Anstoß: Mitte und Radius in View-Pixeln, Geschwindigkeit in View-Pixeln/s (y nach unten), Farbe linear. */
    private class Impulse(
        val x: Float, val y: Float, val radius: Float,
        val vx: Float, val vy: Float,
        val r: Float, val g: Float, val b: Float,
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

    /** Touch-Ereignisse vom Touchpad (gleiche Koordinaten, beide füllen den ganzen Bildschirm). */
    fun touch(e: MotionEvent) {
        val k = strength
        if (k <= 0f) {
            fingers.clear()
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
            val now = SystemClock.uptimeMillis()
            val dt = min((now - lastFrame) / 1000f, 1f / 60f)
            lastFrame = now
            val k = max(strength, 0.1f)

            while (true) applyImpulse(impulses.poll() ?: break, vel)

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

            displayShader.use()
            displayShader.sampler("dye", dye.cur, 0)
            glUniform1f(displayShader.loc("exposure"), EXPOSURE)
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
            glUniform1f(impulseShader.loc("radius"), i.radius)
            glEnable(GL_BLEND)
            glEnable(GL_SCISSOR_TEST)

            // Pixel/s → Zellen/s, y nach oben
            val cells = vel.cur.w.toFloat() / viewW
            glUniform4f(impulseShader.loc("amount"), i.vx * cells, -i.vy * cells, 0f, 0f)
            splatInto(vel.cur, i)
            glUniform4f(impulseShader.loc("amount"), i.r, i.g, i.b, 0f)
            splatInto(dye.cur, i)

            glDisable(GL_SCISSOR_TEST)
            glDisable(GL_BLEND)
        }

        private fun splatInto(t: Target, i: Impulse) {
            val s = t.w.toFloat() / viewW
            val reach = i.radius * 3f * s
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
    uniform float radius;
    uniform vec4 amount;
    void main() {
        vec2 d = (uv - center) * viewSize;
        result = amount * exp(-dot(d, d) / (radius * radius));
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
    uniform float exposure;
    float height(vec2 p) { vec3 c = texture(dye, p).rgb; return max(c.r, max(c.g, c.b)); }
    void main() {
        vec2 px = 1.0 / vec2(textureSize(dye, 0));
        vec3 c = texture(dye, uv).rgb;
        vec2 slope = vec2(height(uv + vec2(px.x, 0.0)) - height(uv - vec2(px.x, 0.0)),
                          height(uv + vec2(0.0, px.y)) - height(uv - vec2(0.0, px.y)));
        vec3 n = normalize(vec3(-slope * 4.0, 1.0));
        float light = mix(0.7, 1.0, clamp(dot(n, normalize(vec3(-0.4, 0.4, 1.0))), 0.0, 1.0));
        result = vec4(1.0 - exp(-c * exposure * light), 1.0);
    }
"""
