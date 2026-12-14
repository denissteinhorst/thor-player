package dev.steinhorst.thorplayer

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin

/**
 * Eigene Bass-Analyse für lokale Titel: dekodiert die Datei einmal komplett im Hintergrund (MediaExtractor und
 * MediaCodec) und findet die Kicks in voller Auflösung (5-ms-Raster). Der Visualizer liefert nur 20 FFTs pro
 * Sekunde mit je 23 ms Audio; unter durchgehendem Bass (Techno) verschluckt er so jeden siebten Kick oder mehr.
 *
 * Ablauf: Bassband 35-150 Hz (zwei Tiefpässe, ein Hochpass), Energie je 5 ms in dB, Kick = Anstieg um mehr als
 * [RISE_DB] gegenüber dem Tiefstwert der letzten 40 ms, am steilsten Punkt, und nicht leiser als [LEVEL_DB] unter
 * der jüngsten Spitze (sonst wären es Töne der Basslinie). Offline gegengeprüft am 14.12.2026. Dazu die Höhen ([TREBLE]).
 */
object BeatTrack {

    /** Ergebnis für einen Titel: Kicks (Bass) und Schläge in den Höhen (Hi-Hats, Becken). */
    class Analysis(val uri: Uri, val bass: Hits, val treble: Hits)

    /** Schläge eines Bands: Zeit im Titel (ms, aufsteigend), Stärke 0..1 und Wucht 0..1 (großer Sprung, z. B. nach einem Break). */
    class Hits(val timesMs: IntArray, val power: FloatArray, val punch: FloatArray) {
        val size get() = timesMs.size

        /** Index des ersten Schlags ab [ms]. */
        fun indexFrom(ms: Long): Int {
            var lo = 0
            var hi = timesMs.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (timesMs[mid] < ms) lo = mid + 1 else hi = mid
            }
            return lo
        }
    }

    private const val HOP_MS = 5
    /** Rückblick für den Anstieg (Hops, = 40 ms). */
    private const val BACK = 8
    /** 8 dB: Hardstyle-Kicks mit langem Ausklang steigen nur um 10-11 dB (mit 10 dB fehlte jeder zweite). */
    private const val RISE_DB = 8f
    private const val LEVEL_DB = 9f
    private const val PEAK_RELEASE_DB_PER_S = 3f
    private const val MIN_GAP_MS = 90
    /** Helligkeit wie bei den Sticks: so viele dB unter der Spitze ist ein Kick ganz schwach. */
    private const val RANGE_DB = 14f
    private const val CACHE = 8
    /**
     * Wucht aus dem Anstieg: ein Kick im laufenden Takt steigt um ca. 12 dB (Median dreier Songs), die größten
     * 10 % um 22 dB und mehr (Einsatz nach einem Break). Ab [PUNCH_FROM_DB] wächst die Wucht, bei [PUNCH_FULL_DB] ist sie voll.
     */
    private const val PUNCH_FROM_DB = 13f
    private const val MIN_POWER = 0.4f
    private const val PUNCH_FULL_DB = 28f

    /**
     * Höhen (7,5-16 kHz, wie die obersten EQ-Balken): Im FFT des Visualizers (8 Bit, Pegel wie gespielt) gehen leise
     * Hi-Hats in der Rundung unter (gemessen: Pegel klebt am Boden, 1 statt ca. 4 Schläge pro Sekunde). Hier in voller
     * Auflösung: Anstieg über 30 ms, auch noch 18 dB unter der jüngsten Spitze.
     */
    private val TREBLE = Band(back = 6, riseDb = 6f, levelDb = 18f, rangeDb = 18f, punch = false)
    private val BASS = Band(back = BACK, riseDb = RISE_DB, levelDb = LEVEL_DB, rangeDb = RANGE_DB, punch = true)

    private class Band(val back: Int, val riseDb: Float, val levelDb: Float, val rangeDb: Float, val punch: Boolean)

    private val cache = object : LinkedHashMap<Uri, Analysis>(CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uri, Analysis>) = size > CACHE
    }
    @Volatile private var wanted: Uri? = null
    /** Titel, deren Analyse scheiterte (nicht erneut versuchen). */
    private val failed = java.util.Collections.synchronizedSet(HashSet<Uri>())
    private var worker: Thread? = null

    /** Analyse für [uri], sobald fertig (sonst null). */
    fun get(uri: Uri?): Analysis? = uri?.let { synchronized(cache) { cache[it] } }

    /** Analyse für [uri] im Hintergrund anstoßen (null: nichts mehr gebraucht). Nur ein Titel gleichzeitig. */
    fun want(context: Context, uri: Uri?) {
        if (uri == wanted) return
        wanted = uri
        if (uri == null || get(uri) != null || uri in failed) return
        synchronized(this) {
            if (worker?.isAlive == true) return // nimmt danach den neuen Wunsch mit
            worker = Thread({ loop(context.applicationContext) }, "BeatTrack").also { it.start() }
        }
    }

    private fun loop(context: Context) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        while (true) {
            val uri = wanted ?: break
            if (get(uri) != null || uri in failed) break
            val started = SystemClock.uptimeMillis()
            val result = try { analyze(context, uri) } catch (e: Exception) {
                Log.e(TAG, "beats: analysis failed for $uri", e); failed += uri; null
            }
            if (result == null) {
                // Abgebrochen (anderer Titel gewünscht) oder Fehler (steht dann in [failed])
                if (wanted == uri) { failed += uri; break } else continue
            }
            synchronized(cache) { cache[uri] = result }
            Log.i(TAG, "beats: ${result.bass.size} kicks, ${result.treble.size} treble hits in ${SystemClock.uptimeMillis() - started} ms")
        }
        synchronized(this) { worker = null }
        // Wunsch kam während des Aufräumens: erneut anstoßen
        val late = wanted
        if (late != null && get(late) == null && late !in failed) { wanted = null; want(context, late) }
    }

    /** Ganze Datei dekodieren, Bass-Hüllkurve bilden, Kicks finden. Null, wenn inzwischen ein anderer Titel gewünscht ist. */
    private fun analyze(context: Context, uri: Uri): Analysis? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(track)
            val inFormat = extractor.getTrackFormat(track)
            codec = MediaCodec.createDecoderByType(inFormat.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(inFormat, null, null, 0)
            codec.start()

            var env = Envelope(inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            var high = Envelope(env.rate, treble = true)
            var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var float = false
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            while (true) {
                if (wanted != uri) return null
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    float = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    val rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (rate != env.rate && env.isEmpty) { env = Envelope(rate); high = Envelope(rate, treble = true) }
                } else if (o >= 0) {
                    val buf = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    if (float) {
                        val fb = buf.asFloatBuffer()
                        while (fb.remaining() >= channels) {
                            var s = 0f
                            repeat(channels) { s += fb.get() }
                            env.add(s / channels)
                            high.add(s / channels)
                        }
                    } else {
                        val sb = buf.asShortBuffer()
                        while (sb.remaining() >= channels) {
                            var s = 0f
                            repeat(channels) { s += sb.get() / 32768f }
                            env.add(s / channels)
                            high.add(s / channels)
                        }
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            return Analysis(uri, detect(env.db(), BASS), detect(high.db(), TREBLE))
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }

    /** Schläge in der Hüllkurve [e] (dB je [HOP_MS]) nach den Regeln von [band]. */
    private fun detect(e: FloatArray, band: Band): Hits {
        val back = band.back
        val times = ArrayList<Int>()
        val power = ArrayList<Float>()
        val punch = ArrayList<Float>()
        var peak = -120f
        var last = Int.MIN_VALUE / 2
        val release = PEAK_RELEASE_DB_PER_S * HOP_MS / 1000f
        fun rise(i: Int): Float {
            var lo = Float.MAX_VALUE
            for (j in i - back until i) lo = minOf(lo, e[j])
            return e[i] - lo
        }
        for (i in back until e.size - 1) {
            peak = max(e[i], peak - release)
            val t = i * HOP_MS
            val r = rise(i)
            if (r > band.riseDb && r >= rise(i + 1) && e[i] > peak - band.levelDb && t - last > MIN_GAP_MS) {
                last = t
                // Hörbarer Einsatz: Mitte des Anstiegs
                times += t - back * HOP_MS / 2
                val level = ((e[i] - (peak - band.rangeDb)) / band.rangeDb).coerceIn(0f, 1f)
                // Jeder gefundene Kick ist echt: mindestens [MIN_POWER], sonst verschwinden leisere Kicks (6-9 dB
                // unter einer lauten Stelle) im Fluid fast ganz
                power += MIN_POWER + (1f - MIN_POWER) * level
                punch += if (!band.punch) 0f else ((r - PUNCH_FROM_DB) / (PUNCH_FULL_DB - PUNCH_FROM_DB)).coerceIn(0f, 1f)
            }
        }
        return Hits(times.toIntArray(), power.toFloatArray(), punch.toFloatArray())
    }

    /** Bassband (35-150 Hz) bzw. Höhen ([treble], 7,5-16 kHz) eines Mono-Signals, Energie je [HOP_MS] in dB. */
    private class Envelope(val rate: Int, treble: Boolean = false) {
        private val f1 = if (treble) Biquad.highPass(rate, 7500.0) else Biquad.lowPass(rate, 150.0)
        private val f2 = if (treble) Biquad.highPass(rate, 7500.0) else Biquad.lowPass(rate, 150.0)
        private val f3 = if (treble) Biquad.lowPass(rate, minOf(16000.0, rate * 0.45)) else Biquad.highPass(rate, 35.0)
        private val hop = rate * HOP_MS / 1000
        private var acc = 0.0
        private var n = 0
        private var out = FloatArray(1 shl 14)
        private var count = 0
        val isEmpty get() = count == 0 && n == 0

        fun add(x: Float) {
            val y = f3.run(f2.run(f1.run(x.toDouble())))
            acc += y * y
            if (++n == hop) {
                if (count == out.size) out = out.copyOf(out.size * 2)
                out[count++] = (10 * log10(acc / hop + 1e-12)).toFloat()
                acc = 0.0
                n = 0
            }
        }

        /** Hüllkurve, über zwei Hops geglättet (10 ms). */
        fun db(): FloatArray {
            val e = FloatArray(count)
            for (i in 0 until count) e[i] = if (i == 0) out[0] else (out[i] + out[i - 1]) / 2
            return e
        }
    }

    private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        fun run(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }

        companion object {
            private const val Q = 0.7071
            fun lowPass(rate: Int, f: Double) = make(rate, f, low = true)
            fun highPass(rate: Int, f: Double) = make(rate, f, low = false)
            private fun make(rate: Int, f: Double, low: Boolean): Biquad {
                val w = 2 * PI * f / rate
                val c = cos(w)
                val alpha = sin(w) / (2 * Q)
                val a0 = 1 + alpha
                val b0 = (if (low) (1 - c) / 2 else (1 + c) / 2) / a0
                val b1 = (if (low) 1 - c else -(1 + c)) / a0
                return Biquad(b0, b1, b0, -2 * c / a0, (1 - alpha) / a0)
            }
        }
    }
}
