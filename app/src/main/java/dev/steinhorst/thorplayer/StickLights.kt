package dev.steinhorst.thorplayer

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Lässt die Leuchtringe der Analogsticks (AYN Thor) wie eine Disco-Beleuchtung im Takt der Musik blitzen.
 *
 * Die Ringe hängen an zwei LED-Treibern, links `sn3112l`, rechts `sn3112r`. Die AYN-Einstellungen
 * (OdinSettings) schreiben dort `enable` (0/1) und `brightness` als "1-R:G:B" (0..255); beide Dateien
 * sind für alle beschreibbar. Läuft nichts bzw. ist die Beleuchtung aus, gilt wieder der Zustand
 * aus den AYN-Einstellungen (`joystick_light_enabled`, `joystick_led_light_picker_color`).
 *
 * FFT über [AudioFft] (derselbe Visualizer wie die Visualisierung, zwei vertragen sich nicht), aufgeteilt
 * wie die EQ-Balken ([SpectrumBands]): Tiefen = die [EDGE_BARS] Balken ganz links, Höhen = die ganz rechts.
 * Schlägt ein Balken aus, leuchtet der Ring sofort auf (nur die oberen Ausschläge zählen, damit es blitzt)
 * und blendet danach schnell aus. Jedes FFT wird sofort geschrieben, dazwischen läuft nur das Ausblenden.
 */
object StickLights {

    private const val LEFT = "/sys/class/sn3112l/led/"
    private const val RIGHT = "/sys/class/sn3112r/led/"

    private const val FRAME_MS = 20L
    private const val IDLE_MS = 250L
    private const val PREVIEW_MS = 900L
    /** So viel später als das Touchpad gehen die LEDs an (GL-Bild plus Weg bis aufs Display, ca. 2 Bilder). */
    private const val LED_DELAY_MS = 30L
    /** Kicks aus der eigenen Analyse so viel früher auslösen: Weg des Strahls bis aufs Display (GL-Bild, Anzeige). */
    private const val BEAT_LEAD_MS = 30L
    /** Bass-Strom: Anteil aus der Balkenhöhe (quadratisch), aus dem Anstieg je FFT, Mindestmenge. */
    private const val FLOW_BASE = 0.35f
    private const val FLOW_RISE = 1f
    private const val FLOW_MIN = 0.03f
    /**
     * Zusätzliche Wartezeit vor dem Auswerten eines FFT. Der Visualizer gleicht die gemeldete Ausgabelatenz schon
     * selbst aus (liefert, was gerade zu hören ist), auch bei Bluetooth. Gemessen am 14.12.2026 (Lautsprecher,
     * Mikrofon): mit 45 ms Wartezeit kam der Strahl 100-120 ms nach dem Kick, die Erkennung allein braucht schon
     * 25-50 ms. Deshalb keine Wartezeit mehr.
     */
    private const val SYNC_MS = 0L

    private var appContext: Context? = null
    private var player: RadioPlayer? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    /** Angemeldet bei [AudioFft] für diese Session (0 = nicht). */
    private var session = 0
    /**
     * Das FFT kommt vor dem hörbaren Ton an (gemessen am Lautsprecher: ca. 90 ms, über Bluetooth deutlich mehr).
     * Deshalb wird jedes FFT erst so weit verzögert ausgewertet, dass der Strahl mit dem Schlag kommt.
     */
    @Volatile private var syncDelayMs = 0L
    private var syncCheckedAt = 0L
    private val fftListener = AudioFft.Listener { fft, hz, rms ->
        val d = syncDelayMs
        if (d <= 0) { if (session != 0) onFft(fft, hz, rms) }
        else handler?.postDelayed({ if (session != 0) onFft(fft, hz, rms) }, d)
    }

    /** Beleuchtung soll leuchten (Schalter an, Intensität > 0, Schreiben klappt). */
    private fun ledsOn() = AppState.stickLights && AppState.stickIntensity > 0f && !broken

    /** Die LEDs gehören gerade uns (sonst gilt die AYN-Einstellung). */
    private var owned = false
    /** Schreiben ging schief (z.B. keine Rechte): nicht weiter versuchen, nur einmal melden. */
    private var broken = false
    private val written = arrayOfNulls<String>(2)
    /** Zuletzt gezeigte Farbe je Stick (für die Wellen auf dem Touchpad). */
    private val shownColor = intArrayOf(Color.WHITE, Color.WHITE)

    /**
     * Ein Fluid, das die Musik bekommt: unten das Touchpad, oben die Visualisierung „Flüssigkeit“.
     * Alle Aufrufe kommen auf dem Stick-Thread.
     */
    interface FluidTarget {
        /** Wellen, Strom und Flimmern im Takt gerade erwünscht. */
        fun waves(): Boolean
        /** Bass-Schlag gerade erwünscht. */
        fun bass(): Boolean
        /** Welle bei einem Ausschlag: links/rechts, Farbe, Stärke 0..1, Bass (sonst Höhen), Breite, Wucht. */
        fun wave(left: Boolean, color: Int, power: Float, bass: Boolean, width: Float, punch: Float)
        fun flow(left: Boolean, color: Int, amount: Float)
        fun levels(treble: Float)
        fun bassKick(power: Float, punch: Float)
    }
    val fluids = java.util.concurrent.CopyOnWriteArrayList<FluidTarget>()
    private fun fluidWaves() = fluids.any { it.waves() }
    /** Bass-Puls mit Stärke 0..1 (für den Zoom der Visualisierung oben), aufgerufen auf dem Stick-Thread. */
    @Volatile var onBass: ((power: Float, punch: Float) -> Unit)? = null
    /** Bass-Balken beim letzten FFT, für den Anstieg im Strom. */
    private var flowPrev = 0f
    /** Farben der Fluid-Wellen: immer aus dem Farbprofil der Visualisierung (auch wenn die Sticks eigene Farben haben). */
    private val fluidColor = intArrayOf(Color.WHITE, Color.WHITE)

    @Volatile private var previewAt = 0L
    private var lastTick = 0L

    private const val EDGE_BARS = 4
    /** Ausblenden: von voll auf aus in gut 0,15 s. */
    private const val FALL_PER_S = 6.5f
    /** Helligkeit ohne Puls (Anteil des Pegels). */
    private const val GLOW = 0.3f
    private const val GLOW_EASE_PER_S = 4f

    private val bands = SpectrumBands()
    /** Zählung fürs Log (alle 2 s). */
    private var statAt = 0L
    private var statBass = 0
    private var statTreble = 0
    // 5 dB: bei Techno grummelt der Bass zwischen den Kicks weiter, ein Kick steigt dann nur um 4-6 dB
    // (Simulation auf Gerätedaten: 74 -> 87 % der Kicks, Hip-Hop unverändert 87 %)
    private val bassEdge = Edge(riseDb = 5f, shareGate = true, lag2 = true)
    private val trebleEdge = Edge(riseDb = 3f)
    /** Frequenzbereiche: Kickdrum/Bass bzw. die obersten EQ-Balken. */
    private val BASS_HZ = 35f..150f
    private val TREBLE_HZ = 7500f..16000f
    /** Darunter gilt der Block als Stille. */
    private const val SILENCE_DB = -70f
    /** Angezeigte Helligkeit (0..1) für Tiefen und Höhen. */
    private var bassLevel = 0f
    private var trebleLevel = 0f
    /** Gedämpftes Glimmen mit dem Pegel: gleitet weich, damit nur Pulse als Blitz zu sehen sind. */
    private var bassGlow = 0f
    private var trebleGlow = 0f
    private var bassGlowTarget = 0f
    private var trebleGlowTarget = 0f
    /** Regenbogen (Touch-Preset ohne feste Farbe): Farbton springt mit jedem Bass-Schlag weiter. */
    private var hueLeft = 0f
    private var hueRight = 180f

    private var colorsAt = 0L
    private var colors = intArrayOf(Color.WHITE, Color.WHITE)
    private var rainbow = false
    private var presetIndex = 0
    /** Aktuelle Höhe (0..1) der linken bzw. rechten Randbalken, wie die Visualisierung sie zeigt. */
    private var barLeft = 0f
    private var barRight = 0f

    fun start(context: Context, player: RadioPlayer) {
        if (thread != null) return
        appContext = context.applicationContext
        this.player = player
        val t = HandlerThread("StickLights").also { it.start() }
        thread = t
        // Falls die App zuletzt mitten im Blitz beendet wurde: erst den AYN-Zustand herstellen
        handler = Handler(t.looper).also { it.post { restore() }; it.post(tick) }
        DebugTrace.register(appContext!!)
        Log.i(TAG, "sticks: started")
    }

    fun stop() {
        val h = handler ?: return
        val t = thread
        handler = null
        thread = null
        h.removeCallbacks(tick)
        h.post {
            detach()
            if (owned) restore()
            owned = false
            player = null
            t?.quitSafely()
        }
        Log.i(TAG, "sticks: stopped")
    }

    /** Kurzer Blitz mit den aktuellen Einstellungen (nach einer Änderung in der Schublade). */
    fun preview() {
        previewAt = SystemClock.uptimeMillis()
        broken = false
        val h = handler ?: return
        h.removeCallbacks(tick)
        h.post(tick)
    }

    private val tick = object : Runnable {
        override fun run() {
            val delay = step()
            handler?.postDelayed(this, delay)
        }
    }

    private fun step(): Long {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastTick == 0L) 0f else ((now - lastTick) / 1000f).coerceAtMost(0.25f)
        lastTick = now
        val leds = ledsOn()
        // Die Auswertung läuft, sobald einer sie braucht: LEDs, Fluid-Wellen oder einer der Bass-Zooms
        val wanted = leds || AppState.spectrumBassZoom || fluids.any { it.waves() || it.bass() }
        val p = player
        // Auch beim Puffern (Titelwechsel) dranbleiben, sonst flackert es zur AYN-Farbe
        val playing = wanted && p != null && p.isActive && hasPermission()
        val preview = leds && now - previewAt < PREVIEW_MS
        if (playing) attach(p!!.audioSessionId) else detach()
        updateBeats(playing)
        if (playing && now - syncCheckedAt > 1000) {
            syncCheckedAt = now
            updateSync()
        }
        if (!playing && !preview) {
            if (owned) {
                restore()
                pending.clear()
                owned = false
                Log.i(TAG, "sticks: released")
            }
            return IDLE_MS
        }
        // Musik läuft weiter, aber die Beleuchtung ist aus: LEDs zurückgeben
        if (!leds && owned) {
            restore()
            pending.clear()
            owned = false
            Log.i(TAG, "sticks: released (lights off)")
        }
        bassLevel = max(0f, bassLevel - FALL_PER_S * dt)
        trebleLevel = max(0f, trebleLevel - FALL_PER_S * dt)
        val ease = min(1f, dt * GLOW_EASE_PER_S)
        bassGlow += (bassGlowTarget - bassGlow) * ease
        trebleGlow += (trebleGlowTarget - trebleGlow) * ease
        // Ohne Musik (Vorschau): ein Blitz, der abklingt
        render(now, if (preview && !playing) exp(-(now - previewAt) / 250f) else 0f)
        return FRAME_MS
    }

    private fun render(now: Long, pulse: Float) {
        val (lv, rv) = when {
            pulse > 0f -> pulse to pulse
            AppState.stickSplit -> max(bassLevel, bassGlow) to max(trebleLevel, trebleGlow)
            else -> maxOf(bassLevel, 0.7f * trebleLevel, max(bassGlow, 0.7f * trebleGlow)).let { it to it }
        }
        updateColors(now)
        val (fl, fr) = when {
            rainbow -> Color.HSVToColor(floatArrayOf(hueLeft, 1f, 1f)) to Color.HSVToColor(floatArrayOf(hueRight, 1f, 1f))
            // Farbe, die der linkeste bzw. rechteste Balken gerade an seiner Spitze zeigt
            else -> SpectrumPreset.geometry.let { g ->
                SpectrumPreset.colorAt(presetIndex, colors, g.edgeFx, g.padFy + g.areaFy * barLeft) to
                    SpectrumPreset.colorAt(presetIndex, colors, 1f - g.edgeFx, g.padFy + g.areaFy * barRight)
            }
        }
        fluidColor[0] = fl
        fluidColor[1] = fr
        val (lc, rc) = if (AppState.stickFollowEq) fl to fr else AppState.stickColorLeft to AppState.stickColorRight
        shownColor[0] = lc
        shownColor[1] = rc
        // Beleuchtung aus: nur die Farben für die Wellen im Fluid weiterführen
        if (!ledsOn()) return
        // Intensität: Normal = Pegel wie gemessen, ganz rechts deutlich kräftiger (sättigt früher)
        val gain = 0.35f + 1.3f * AppState.stickIntensity
        if (!owned) {
            written.fill(null)
            owned = write(LEFT + "enable", "1") and write(RIGHT + "enable", "1")
            Log.i(TAG, "sticks: taking over")
        }
        // Die LEDs reagieren schneller als das Display: Werte erst nach [LED_DELAY_MS] schreiben
        pending.addLast(Frame(now, ledValue(lc, lv * gain), ledValue(rc, rv * gain)))
        flush(now)
    }

    /** Ein berechneter LED-Zustand, der auf seine Ausgabe wartet. */
    private class Frame(val at: Long, val left: String, val right: String)
    private val pending = ArrayDeque<Frame>()
    private val flushLater = Runnable { flush(SystemClock.uptimeMillis()) }

    /** Den jüngsten Zustand schreiben, der alt genug ist. */
    private fun flush(now: Long) {
        var due: Frame? = null
        while (pending.isNotEmpty() && pending.first().at <= now - LED_DELAY_MS) due = pending.removeFirst()
        if (due == null || !owned) return
        if (DebugTrace.on) DebugTrace.log("L ${due.left} ${due.right}")
        show(0, LEFT, due.left)
        show(1, RIGHT, due.right)
    }

    /** Farbe [color] mit Helligkeit [level] (0..1, wahrgenommen; LEDs reagieren etwa quadratisch) als "1-R:G:B". */
    private fun ledValue(color: Int, level: Float): String {
        val b = level.coerceIn(0f, 1f).pow(1.4f)
        return String.format(Locale.ROOT, "1-%d:%d:%d",
            (Color.red(color) * b).toInt(), (Color.green(color) * b).toInt(), (Color.blue(color) * b).toInt())
    }

    private fun show(side: Int, dir: String, v: String) {
        if (v == written[side]) return
        if (write(dir + "brightness", v)) written[side] = v
    }

    private fun write(path: String, value: String): Boolean = try {
        FileOutputStream(path).use { it.write(value.toByteArray()) }
        true
    } catch (e: Exception) {
        if (!broken) Log.e(TAG, "sticks: cannot write $path", e)
        broken = true
        false
    }

    /** Zustand aus den AYN-Einstellungen wiederherstellen (wie OdinSettings ihn schreibt). */
    private fun restore() {
        val cr = appContext?.contentResolver ?: return
        try {
            val enabled = Settings.System.getString(cr, "joystick_light_enabled")?.split(",") ?: listOf("0", "0")
            val picked = Settings.System.getString(cr, "joystick_led_light_picker_color")?.split(",")
            val pct = Settings.System.getFloat(cr, "led_light_brightness_percent", 1f)
            for ((i, dir) in listOf(LEFT, RIGHT).withIndex()) {
                val on = enabled.getOrNull(i)?.trim() == "1"
                writeQuiet(dir + "enable", if (on) "1" else "0")
                val c = picked?.getOrNull(i)?.trim()?.let { runCatching { Color.parseColor(it) }.getOrNull() } ?: continue
                if (on) writeQuiet(dir + "brightness", String.format(Locale.ROOT, "1-%d:%d:%d",
                    (Color.red(c) * pct).toInt(), (Color.green(c) * pct).toInt(), (Color.blue(c) * pct).toInt()))
            }
        } catch (e: Exception) {
            Log.w(TAG, "sticks: cannot restore AYN state", e)
        }
        written.fill(null)
    }

    private fun writeQuiet(path: String, value: String) {
        try { FileOutputStream(path).use { it.write(value.toByteArray()) } } catch (_: Exception) {}
    }

    /** Farben der gewählten Visualisierung (nicht bei jedem Bild neu lesen). */
    private fun updateColors(now: Long) {
        if (now - colorsAt < 200) return
        colorsAt = now
        val ctx = appContext ?: return
        val index = AppState.activePreset
        val preset = SpectrumPreset.ALL[index]
        rainbow = preset.followsTouch && AppState.fluidColor == null
        presetIndex = index
        colors = SpectrumPreset.previewColors(ctx, index)
    }

    private fun hasPermission() =
        appContext?.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun attach(sessionId: Int) {
        if (session == sessionId) return
        session = sessionId
        bands.reset()
        bassEdge.reset()
        trebleEdge.reset()
        handler?.let { AudioFft.subscribe(sessionId, it, fftListener) }
        Log.i(TAG, "sticks: listening to session $sessionId")
    }

    /** Ausgabegerät und gemeldete Latenz fürs Log; die Wartezeit ist fest [SYNC_MS]. */
    private fun updateSync() {
        val am = appContext?.getSystemService(AudioManager::class.java) ?: return
        val bt = try {
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            am.getAudioDevicesForAttributes(attrs).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            }
        } catch (_: Exception) { false }
        // Gemeldete Ausgabelatenz (versteckte API, nur fürs Log: der Visualizer gleicht sie schon selbst aus)
        val latency = try {
            AudioManager::class.java.getMethod("getOutputLatency", Int::class.javaPrimitiveType)
                .invoke(am, AudioManager.STREAM_MUSIC) as Int
        } catch (_: Exception) { -1 }
        val delay = SYNC_MS
        if (delay != syncDelayMs || latency != lastLatency) {
            Log.i(TAG, "sticks: sync ${if (bt) "bluetooth" else "speaker"} delay ${delay}ms (reported output latency ${latency}ms)")
            lastLatency = latency
        }
        syncDelayMs = delay
    }
    private var lastLatency = -2

    private fun detach() {
        if (session == 0) return
        session = 0
        AudioFft.unsubscribe(fftListener)
    }

    private fun onFft(fft: ByteArray, sampleHz: Float, rmsDb: Float) {
        bands.feed(fft, sampleHz)
        val t = bands.target
        val now = SystemClock.uptimeMillis()
        barLeft = (0 until EDGE_BARS).maxOf { t[it] }
        barRight = (t.size - EDGE_BARS until t.size).maxOf { t[it] }
        // Echte Energie der Bänder: Anteil am (normalisierten) Spektrum mal echtem Pegel, in dB
        val binHz = sampleHz / fft.size
        var total = 0f
        var low = 0f
        var high = 0f
        for (i in 1 until fft.size / 2) {
            val re = fft[2 * i].toFloat()
            val im = fft[2 * i + 1].toFloat()
            val e = re * re + im * im
            total += e
            val hz = i * binHz
            if (hz in BASS_HZ) low += e else if (hz in TREBLE_HZ) high += e
        }
        // Echte Energie (FFT mit Pegel wie gespielt), in dB der FFT-Werte; der RMS des Visualizers ist zu träge dafür
        val silent = rmsDb < SILENCE_DB || total <= 0f
        fun db(e: Float) = if (silent) -120f else 10 * log10(max(e, 1e-3f))
        val totalDb = db(total)
        val bass = bassEdge.feed(db(low), totalDb, now)
        val treble = trebleEdge.feed(db(high), totalDb, now)
        // Neuer Ausschlag: Regenbogen bekommt je Stick eine neue Zufallsfarbe, das Touchpad eine Welle
        // Läuft für den Titel die eigene Analyse ([BeatTrack]), kommen die Bass-Pulse von dort ([beatTick])
        val hitBass = bassEdge.hit && beats == null
        val hitTreble = trebleEdge.hit && beats == null
        if (DebugTrace.on) DebugTrace.log(String.format(Locale.ROOT, "F %.1f %.1f %.1f %.3f %.3f %d %d %s %d",
            rmsDb, db(low), db(high), bass, treble, if (hitBass) 1 else 0, if (hitTreble) 1 else 0,
            t.joinToString(",") { String.format(Locale.ROOT, "%.2f", it) }, player?.positionMs ?: -1))
        if (DebugTrace.on) DebugTrace.log("E ${bassEdge.debug} ${if (hitBass) 1 else 0}")
        if (hitBass) statBass++
        if (hitTreble) statTreble++
        if (now - statAt > 2000) {
            Log.d(TAG, "sticks: rms ${rmsDb.toInt()} dB, pulses in ${(now - statAt) / 1000f}s: bass $statBass, treble $statTreble")
            statAt = now; statBass = 0; statTreble = 0
        }
        lastBass = bass
        lastTreble = treble
        bassGlowTarget = bass * GLOW
        trebleGlowTarget = treble * GLOW
        if (fluidWaves()) {
            for (f in fluids) if (f.waves()) f.levels(treble)
            // Wie der EQ unten links: etwas mit der Höhe der Bass-Balken, deutlich mehr, wenn sie gerade steigen.
            // Nicht im selben Takt wie ein Puls (der schießt ohnehin)
            val rise = max(0f, barLeft - flowPrev)
            val amount = (FLOW_BASE * barLeft * barLeft + FLOW_RISE * rise).coerceAtMost(1f)
            if (!hitBass && amount > FLOW_MIN) for (f in fluids) if (f.waves()) {
                f.flow(true, fluidColor[0], amount)
                if (!AppState.stickSplit) f.flow(false, fluidColor[1], amount)
            }
        }
        flowPrev = barLeft
        // Puls-Stärke wie bei [BeatTrack]: mindestens 0,4, damit leisere Kicks im Fluid sichtbar bleiben
        val bassPulse = if (hitBass) 0.4f + 0.6f * sqrt(bass) else bass
        react(now, hitBass, hitTreble, bassPulse, if (hitBass) bassEdge.punch else 0f)
    }

    /** Letzte Pegel (0..1) aus dem FFT, für Pulse aus der eigenen Analyse. */
    private var lastBass = 0f
    private var lastTreble = 0f

    /**
     * Puls(e) zeigen: Farbwechsel, LED-Blitz, Bass-Zoom, Strahlen auf dem Touchpad. [bassPower]: Stärke des
     * Bass-Pulses (aus dem FFT oder aus [BeatTrack]); Höhen und Strahlbreite kommen aus dem letzten FFT.
     */
    private fun react(now: Long, hitBass: Boolean, hitTreble: Boolean, bassPower: Float, punch: Float = 0f,
                      treblePower: Float = lastTreble) {
        val t = bands.target
        val bass = bassPower
        val treble = treblePower
        val split = AppState.stickSplit
        val hitLeft = if (split) hitBass else hitBass || hitTreble
        val hitRight = if (split) hitTreble else hitLeft
        if (hitLeft) hueLeft = randomHue(hueLeft)
        if (hitRight) hueRight = randomHue(hueRight)
        // Sofort hoch, runter nur über das Ausblenden
        // Hell nur bei einem Puls (dann schießt auch das Display), dazwischen nur ein gedämpftes Glimmen mit dem Pegel.
        // Sonst blitzt die LED bei jeder Pegelzunahme, ohne dass auf dem Display etwas passiert.
        if (hitBass) {
            bassLevel = max(bassLevel, bass)
            if (AppState.spectrumBassZoom) onBass?.invoke(bass, punch)
            for (f in fluids) if (f.bass()) f.bassKick(bass, punch)
        }
        if (hitTreble) trebleLevel = max(trebleLevel, treble)
        render(now, 0f)
        // Genau dann schreiben, wenn dieser Ausschlag an der Reihe ist (nicht erst beim nächsten Takt)
        if (owned) handler?.postDelayed(flushLater, LED_DELAY_MS)
        if (!(hitLeft || hitRight) || !fluidWaves()) return
        fun wave(left: Boolean, color: Int, power: Float, isBass: Boolean, width: Float, punch: Float) {
            for (f in fluids) if (f.waves()) f.wave(left, color, power, isBass, width, punch)
        }
        // Breite des Strahls: wie heftig die 2 Balken neben den Randbalken mit ausschlagen
        val spreadBass = spread(t[EDGE_BARS], t[EDGE_BARS + 1])
        val spreadTreble = spread(t[t.size - EDGE_BARS - 1], t[t.size - EDGE_BARS - 2])
        // Ohne Trennung zählt, was gerade überwiegt (ein Bass-Puls aus der eigenen Analyse ist immer Bass)
        val bassWave = !split && (bass >= treble || hitBass && beats != null)
        fun width(isBass: Boolean) = if (isBass) spreadBass else spreadTreble
        // Wucht nur für den Bass-Strahl (bei Trennung ist rechts Höhen)
        if (hitLeft) (split || bassWave).let { wave(true, fluidColor[0], if (split) bass else max(bass, treble), it, width(it), if (it) punch else 0f) }
        if (hitRight) (!split && bassWave).let { wave(false, fluidColor[1], if (split) treble else max(bass, treble), it, width(it), if (it) punch else 0f) }
    }

    // --- Bass-Pulse aus der eigenen Analyse lokaler Titel ---

    /** Analyse des laufenden Titels, sobald fertig (sonst Pulse aus dem FFT). Nur auf dem Stick-Thread. */
    private var beats: BeatTrack.Analysis? = null
    /** Nächster fälliger Kick bzw. Höhen-Schlag in [beats] und die zuletzt gesehene Stelle im Titel (ms), um Sprünge zu erkennen. */
    private var bassIndex = 0
    private var trebleIndex = 0
    private var beatSeenMs = -1L

    /** Analyse für den laufenden lokalen Titel anstoßen bzw. übernehmen (aus [step]). */
    private fun updateBeats(playing: Boolean) {
        val ctx = appContext ?: return
        val uri = if (playing) player?.currentTrack?.uri else null
        BeatTrack.want(ctx, uri)
        val a = BeatTrack.get(uri)
        if (a === beats) return
        beats = a
        beatSeenMs = -1L
        handler?.removeCallbacks(beatTick)
        if (a != null) {
            Log.i(TAG, "sticks: pulses from own analysis (${a.bass.size} kicks, ${a.treble.size} treble)")
            handler?.post(beatTick)
        }
    }

    /**
     * Feuert jeden Kick und Höhen-Schlag genau dann, wenn er zu hören ist, minus [BEAT_LEAD_MS] (so lange braucht der
     * Strahl bis aufs Display; die LEDs warten danach noch [LED_DELAY_MS]). Plant sich bis zum nächsten, höchstens 50 ms.
     */
    private val beatTick = object : Runnable {
        override fun run() {
            val h = handler ?: return
            val a = beats ?: return
            val us = player?.audibleTimeUs()
            if (us == null) { beatSeenMs = -1L; h.postDelayed(this, 100); return }
            val ms = us / 1000 + BEAT_LEAD_MS
            // Erster Lauf, Sprung (Spulen) oder Rücksprung: ab hier weiterzählen, Verpasstes nicht nachholen
            if (beatSeenMs < 0 || ms < beatSeenMs - 50 || ms > beatSeenMs + 500) {
                bassIndex = a.bass.indexFrom(ms - 10)
                trebleIndex = a.treble.indexFrom(ms - 10)
            }
            beatSeenMs = ms
            val now = SystemClock.uptimeMillis()
            // Fällige Schläge je Band: nur frische zeigen (nach einem Hänger nicht mehrere auf einmal)
            var bassHit = -1
            while (bassIndex < a.bass.size && a.bass.timesMs[bassIndex] <= ms + 2) {
                if (ms - a.bass.timesMs[bassIndex] < 60) bassHit = bassIndex
                bassIndex++
            }
            var trebleHit = -1
            while (trebleIndex < a.treble.size && a.treble.timesMs[trebleIndex] <= ms + 2) {
                if (ms - a.treble.timesMs[trebleIndex] < 60) trebleHit = trebleIndex
                trebleIndex++
            }
            if (bassHit >= 0 || trebleHit >= 0) {
                if (DebugTrace.on) DebugTrace.log("K $ms ${if (bassHit >= 0) a.bass.timesMs[bassHit] else -1} " +
                    "${if (trebleHit >= 0) a.treble.timesMs[trebleHit] else -1}")
                if (bassHit >= 0) statBass++
                if (trebleHit >= 0) statTreble++
                react(now, bassHit >= 0, trebleHit >= 0,
                    if (bassHit >= 0) a.bass.power[bassHit] else lastBass,
                    if (bassHit >= 0) a.bass.punch[bassHit] else 0f,
                    if (trebleHit >= 0) a.treble.power[trebleHit] else lastTreble)
            }
            val next = minOf(
                if (bassIndex < a.bass.size) a.bass.timesMs[bassIndex].toLong() else Long.MAX_VALUE,
                if (trebleIndex < a.treble.size) a.treble.timesMs[trebleIndex].toLong() else Long.MAX_VALUE)
            val wait = if (next == Long.MAX_VALUE) 200L else (next - ms).coerceIn(1L, 50L)
            h.postDelayed(this, wait)
        }
    }

    /**
     * Band (Tiefen bzw. Höhen) mit eigener Aussteuerung auf echten Pegeln (dB): Helligkeit relativ zu den lautesten
     * Stellen dieses Bands in den letzten Sekunden, Puls bei einem deutlichen Sprung gegenüber dem letzten FFT.
     * So wird jeder Schlag einer schnellen Folge einzeln erkannt, solange dazwischen etwas Luft ist.
     */
    private class Edge(val riseDb: Float, val shareGate: Boolean = false, val lag2: Boolean = false) {
        /** Jüngster Höchstwert des Anteils dieses Bands am Gesamtpegel (dB), langsam fallend. */
        private var sharePeak = -120f
        private var peak = -120f
        private var prev = -120f
        private var prev2 = -120f
        private var lastFrame = 0L
        private var lastHit = 0L
        /** Messwerte des letzten [feed] für den Mitschnitt: Anstieg, Pegel, Spitze, Anteil, Anteil-Spitze, ms seit Puls. */
        var debug = ""
        /** Wucht des letzten Pulses 0..1: wie weit der Sprung über einem gewöhnlichen Schlag liegt (FFT-Takt, gröber). */
        var punch = 0f
            private set
        /** Ergebnis des letzten [feed]: Puls ja/nein. */
        var hit = false
            private set

        fun reset() {
            peak = -120f
            prev = -120f
            prev2 = -120f
            sharePeak = -120f
            lastFrame = 0L
        }

        /** Energie in dB -> Helligkeit (0..1); setzt [hit]. */
        fun feed(db: Float, totalDb: Float, now: Long): Float {
            val dt = if (lastFrame == 0L) 0f else ((now - lastFrame) / 1000f).coerceAtMost(0.5f)
            lastFrame = now
            peak = max(db, peak - PEAK_RELEASE_DB_PER_S * dt)
            val level = ((db - (peak - RANGE_DB)) / RANGE_DB).coerceIn(0f, 1f)
            // [lag2]: Anstieg gegenüber dem tieferen der beiden letzten FFTs. Ein Anschlag, der zwischen zwei Takte
            // fällt, verteilt sich sonst auf zwei kleine Sprünge (offline gemessen: 99 statt 90 % der Kicks)
            val rise = db - (if (lag2) min(prev, prev2) else prev)
            prev2 = prev
            prev = db
            // Sprung nach oben, und nicht nur im Leisen (nahe an den lauten Stellen dieses Bands)
            // Bass: nur, wenn das Band gerade einen großen Anteil am Ganzen hat (wie bei seinen Kicks). Sonst ist
            // der Sprung nur Snare/Stimme, die im groben FFT in die tiefen Bins streut (gemessen: 70 % Fehlpulse).
            val share = db - totalDb
            sharePeak = max(share, sharePeak - SHARE_RELEASE_DB_PER_S * dt)
            val strong = !shareGate || share > sharePeak - SHARE_WINDOW_DB
            hit = rise > riseDb && db > peak - HIT_WINDOW_DB && now - lastHit > MIN_HIT_MS && strong
            punch = if (hit) ((rise - riseDb - PUNCH_FROM_DB) / PUNCH_SPAN_DB).coerceIn(0f, 1f) else 0f
            if (DebugTrace.on) debug = String.format(Locale.ROOT, "%.1f %.1f %.1f %.1f %.1f %d",
                rise, db, peak, share, sharePeak, now - lastHit)
            if (hit) lastHit = now
            return level * level
        }

        companion object {
            const val PEAK_RELEASE_DB_PER_S = 3f
            /** Helligkeit: so viele dB unter der Spitze ist der Ring dunkel. */
            const val RANGE_DB = 14f
            const val HIT_WINDOW_DB = 9f
            const val MIN_HIT_MS = 90L
            /** Erholung des Anteils-Filters; mit 0,5 dB/s sperrte er nach einer lauten Stelle noch +20-dB-Kicks. */
            const val SHARE_RELEASE_DB_PER_S = 3f
            const val SHARE_WINDOW_DB = 3f
            /** Wucht: ab so viel dB über der Puls-Schwelle, voll nach weiteren [PUNCH_SPAN_DB]. */
            const val PUNCH_FROM_DB = 6f
            const val PUNCH_SPAN_DB = 14f
        }
    }

    /**
     * Breite eines Strahls aus der Höhe der beiden Nachbarbalken (0..1): schmal, wenn nur die Randbalken
     * ausschlagen, deutlich breiter, wenn die Nachbarn heftig mitgehen.
     */
    private fun spread(a: Float, b: Float) = 0.7f + 0.9f * max(a, b).pow(1.5f)

    /** Zufälliger Farbton, mindestens 60° vom bisherigen entfernt (sonst sieht man den Wechsel kaum). */
    private fun randomHue(old: Float) = (old + 60f + Math.random().toFloat() * 240f) % 360f
}
