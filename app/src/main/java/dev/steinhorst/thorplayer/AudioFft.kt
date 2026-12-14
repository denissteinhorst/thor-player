package dev.steinhorst.thorplayer

import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log

/**
 * Ein einziger [Visualizer] für die Audio-Session des Players, geteilt von Visualisierung und Stick-LEDs.
 * Zwei Visualizer auf derselben Session vertragen sich nicht (der zweite scheitert an setCaptureSize).
 * Läuft, solange jemand angemeldet ist; jedes FFT geht als Kopie an den Handler des Abonnenten.
 *
 * Das FFT kommt mit dem Pegel wie gespielt (SCALING_MODE_AS_PLAYED). Im normalisierten Modus zieht der Visualizer
 * jeden kleinen Audiopuffer einzeln auf volle Aussteuerung; das ebnet den Anschlag einer Kickdrum ein (gemessen:
 * Kick in der MP3 +15 dB, im normalisierten FFT kaum 2 dB). Der RMS-Pegel des Visualizers ist über ca. 400 ms
 * gemittelt und taugt nur noch zum Erkennen von Stille.
 */
object AudioFft {

    fun interface Listener {
        /** [rmsDb]: gemittelter Pegel in dB (0 = Vollaussteuerung, -96 = Stille), träge (ca. 400 ms). */
        fun onFft(fft: ByteArray, sampleHz: Float, rmsDb: Float)
    }

    private class Sub(val listener: Listener, val handler: Handler, val session: Int)

    private val subs = mutableListOf<Sub>()
    private val thread = HandlerThread("AudioFft").also { it.start() }
    private val handler = Handler(thread.looper)

    // Nur auf [thread]
    private var visualizer: Visualizer? = null
    private var session = 0
    private var sampleHz = 44100f

    fun subscribe(session: Int, handler: Handler, listener: Listener) {
        synchronized(subs) {
            subs.removeAll { it.listener === listener }
            subs += Sub(listener, handler, session)
        }
        this.handler.post(::update)
    }

    fun unsubscribe(listener: Listener) {
        synchronized(subs) { subs.removeAll { it.listener === listener } }
        handler.post(::update)
    }

    /** Visualizer passend zu den Abonnenten an- bzw. abschalten; bei Fehlern später erneut versuchen. */
    private fun update() {
        handler.removeCallbacks(retry)
        val wanted = synchronized(subs) { subs.lastOrNull()?.session }
        if (wanted == null) return release()
        if (visualizer != null && session == wanted) return
        release()
        try {
            visualizer = Visualizer(wanted).apply {
                captureSize = Visualizer.getCaptureSizeRange()[1]
                scalingMode = Visualizer.SCALING_MODE_AS_PLAYED
                measurementMode = Visualizer.MEASUREMENT_MODE_PEAK_RMS
                setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer, data: ByteArray, rate: Int) {}
                    override fun onFftDataCapture(v: Visualizer, fft: ByteArray, rate: Int) = dispatch(v, fft)
                }, Visualizer.getMaxCaptureRate(), false, true)
                sampleHz = samplingRate / 1000f
                enabled = true
            }
            session = wanted
            Log.i(TAG, "fft: attached to session $wanted")
        } catch (e: Exception) {
            Log.e(TAG, "fft: cannot attach visualizer (${SystemClock.uptimeMillis()})", e)
            release()
            handler.postDelayed(retry, 2000)
        }
    }

    private val retry = Runnable { update() }

    private fun release() {
        val v = visualizer ?: return
        visualizer = null
        try { v.enabled = false; v.release() } catch (_: Exception) {}
        Log.i(TAG, "fft: released")
    }

    private val peakRms = Visualizer.MeasurementPeakRms()

    private fun dispatch(v: Visualizer, fft: ByteArray) {
        val hz = sampleHz
        val rms = try {
            if (v.getMeasurementPeakRms(peakRms) == Visualizer.SUCCESS) peakRms.mRms / 100f else -96f
        } catch (_: Exception) { -96f }
        val targets = synchronized(subs) { subs.toList() }
        for (s in targets) {
            val copy = fft.copyOf()
            s.handler.post { s.listener.onFft(copy, hz, rms) }
        }
    }
}
