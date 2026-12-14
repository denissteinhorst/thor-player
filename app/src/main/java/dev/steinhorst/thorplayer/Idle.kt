package dev.steinhorst.thorplayer

import android.app.Activity
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * Ruhezustand beider Bildschirme: nach einer Weile ohne Bedienung die Visualisierung zeigen
 * (nur bei laufender Musik), dimmen und ausschalten. Jede Berührung/Taste auf einem der Bildschirme
 * setzt alles zurück und wirkt dabei ganz normal (nichts wird geschluckt).
 */
object Idle {

    private val handler = Handler(Looper.getMainLooper())
    private var lastActivity = SystemClock.uptimeMillis()
    private val listeners = mutableListOf<() -> Unit>()

    /** Visualisierung fällig (die TopActivity zeigt sie). */
    var eqDue = false
        private set
    var dimmed = false
        private set
    var off = false
        private set

    /** Kann die Visualisierung gerade automatisch erscheinen? (gesetzt von der TopActivity) */
    var eqAvailable: () -> Boolean = { false }

    private val tick = object : Runnable {
        override fun run() {
            update(false)
            handler.postDelayed(this, 500)
        }
    }

    fun addListener(l: () -> Unit) {
        if (listeners.isEmpty()) handler.post(tick)
        listeners += l
    }

    fun removeListener(l: () -> Unit) {
        listeners -= l
        if (listeners.isEmpty()) handler.removeCallbacks(tick)
    }

    /** Bedienung: Ruhezustand verlassen. */
    fun userActivity() {
        lastActivity = SystemClock.uptimeMillis()
        update(false)
    }

    fun settingsChanged() = update(true)

    private fun update(force: Boolean) {
        val idle = (SystemClock.uptimeMillis() - lastActivity) / 1000
        // „sofort“ heißt: kurz nach der letzten Berührung
        // Balken nur bei laufender Musik, die Uhr immer
        // Ruhe-Modus: die Uhr kommt immer wieder (auch ohne Musik), gedimmt wird nach seiner eigenen Zeit
        val quiet = AppState.quietMode
        val eq = (quiet || AppState.eqAuto) && idle >= maxOf(AppState.eqAutoDelay, MIN_DELAY_S) &&
            (quiet || AppState.player?.state == RadioPlayer.State.PLAYING) && eqAvailable()
        val dim = if (quiet) AppState.quietDim > 0 && idle >= maxOf(AppState.quietDim, MIN_DELAY_S)
            else AppState.dimEnabled && idle >= maxOf(AppState.dimDelay, MIN_DELAY_S)
        val o = AppState.offEnabled && idle >= AppState.offDelay
        if (!force && eq == eqDue && dim == dimmed && o == off) return
        eqDue = eq; dimmed = dim; off = o
        listeners.toList().forEach { it() }
    }

    private const val MIN_DELAY_S = 2
}

/**
 * Dimmt bzw. schwärzt einen Bildschirm per Abdeckung (und minimaler Helligkeit beim Ausschalten).
 * Ist Ausschalten aktiv, bleibt der Bildschirm bis dahin an und darf danach vom System ausgeschaltet werden.
 */
class IdleShade(private val activity: Activity, root: FrameLayout) {

    private val shade = View(activity).apply {
        setBackgroundColor(Color.BLACK)
        alpha = 0f
        visibility = View.GONE
    }
    private val listener: () -> Unit = ::apply

    init {
        root.addView(shade, FrameLayout.LayoutParams(-1, -1))
        Idle.addListener(listener)
        apply()
    }

    fun release() = Idle.removeListener(listener)

    /** In onResume: zurück aus dem (echten) Bildschirm-Aus zählt als Bedienung. */
    fun resume() { Idle.userActivity() }

    private fun apply() {
        val target = when {
            Idle.off -> 1f
            Idle.dimmed -> DIM_ALPHA
            else -> 0f
        }
        shade.bringToFront()
        shade.animate().cancel()
        if (target > 0f) shade.visibility = View.VISIBLE
        // Langsam abdunkeln, sofort aufwachen
        shade.animate().alpha(target).setDuration(if (target > shade.alpha) 800 else 150)
            .withEndAction { if (target == 0f) shade.visibility = View.GONE }.start()
        val window = activity.window
        window.attributes = window.attributes.apply {
            screenBrightness = if (Idle.off) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
                else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        if (AppState.offEnabled && !Idle.off) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** In dispatchTouchEvent/dispatchKeyEvent aufrufen: weckt auf, das Ereignis läuft normal weiter. */
    fun onInput() = Idle.userActivity()

    private companion object {
        const val DIM_ALPHA = 0.7f
    }
}
