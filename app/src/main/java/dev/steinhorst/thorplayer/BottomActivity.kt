package dev.steinhorst.thorplayer

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout

/** Unterer Bildschirm: Icons oben, Touchpad (inkl. Doppeltippen = Titelwechsel), Steuerleiste unten. Nur im Zwei-Bildschirm-Modus. */
class BottomActivity : Activity() {

    private val displayManager by lazy { getSystemService(DisplayManager::class.java) }
    private val displayLogListener by lazy { displayChangeListener { Log.i(TAG, "bottom: $it") } }
    private lateinit var fluid: FluidView
    private lateinit var quickMenu: VizQuickMenu
    /** Gewählte Darstellung ([AppState.vizBottomStyle]), solange oben die Visualisierung läuft; liegt über dem Fluid. */
    private lateinit var viz: SpectrumView
    @Volatile private var vizShownSession = 0
    private val vizListener: () -> Unit = { updateViz() }
    private lateinit var idleShade: IdleShade
    private lateinit var controls: FrameLayout
    private val hideControls = Runnable { if (controlsMayHide()) showControls(false) }
    /** Visualisierung/Uhr oben: Icons erst zeigen, nach ein paar Sekunden ausblenden; weg: wieder zeigen. */
    private val spectrumListener: (Boolean) -> Unit = {
        showControls(true)
        scheduleHide()
    }
    /** Party-/Ruhe-Modus und Einstellungen: Ausblenden neu planen, Fluid zeigen oder ruhig stellen. */
    private val modeListener: () -> Unit = {
        if (!AppState.stickTouchpad) fluid.clear()
        updateViz()
        fluid.visibility = if (AppState.quietMode && !AppState.quietBottomEffect) View.INVISIBLE else View.VISIBLE
        showControls(true)
        scheduleHide()
    }
    private val quitListener: () -> Unit = { finishAndRemoveTask() }

    /** Dürfen Icons und Steuerleiste gerade verschwinden? (Ruhe-Modus: immer; sonst nur bei Visualisierung oben) */
    private fun controlsMayHide() = AppState.quietMode || AppState.spectrumVisible

    /** Nach wie vielen ms Icons und Steuerleiste verschwinden; null = bleiben stehen. */
    private fun controlsHideMs(): Long? = when {
        AppState.quietMode -> AppState.quietControlsHide.takeIf { it > 0 }?.let { it * 1000L }
        AppState.iconsAlways && (!AppState.partyMode || AppState.iconsAlwaysParty) -> null
        else -> CONTROLS_HIDE_MS
    }

    private fun scheduleHide() {
        controls.removeCallbacks(hideControls)
        if (controlsMayHide()) controlsHideMs()?.let { controls.postDelayed(hideControls, it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "bottom: onCreate on display ${display?.displayId}")
        AppState.init(this)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            // Ein zweiter Finger geht an dieselbe View wie der erste (wichtig fürs Zwei-Finger-Scrollen)
            isMotionEventSplittingEnabled = false
            // Flüssigkeits-Effekt ganz unten, gespeist vom Touchpad darüber
            fluid = FluidView(context)
            addView(fluid, FrameLayout.LayoutParams(-1, -1))
            // Visualisierung unten: nimmt keine Berührung an, das Touchpad darüber bleibt bedienbar
            viz = SpectrumView(context, primary = false).apply { visibility = View.GONE; alpha = 0f }
            addView(viz, FrameLayout.LayoutParams(-1, -1))
            // Touchpad liegt unter allen Buttons; Fadenkreuz nur im freien Bereich zwischen Buttons und Steuerleiste
            val touchpad = TouchpadView(context).apply {
                setPadding(0, dp(88), 0, dp(120))
                onRawTouch = fluid::touch
                // Langer Druck, solange unten eine Visualisierung läuft: Schnellmenü
                onLongPress = { (vizShownSession != 0 || fluidIsViz()).also { if (it) quickMenu.open() } }
            }
            addView(touchpad, FrameLayout.LayoutParams(-1, -1))
            // Icons und Steuerleiste gemeinsam, damit sie sich bei Visualisierung/Uhr oben ausblenden lassen
            controls = FrameLayout(context).apply { isMotionEventSplittingEnabled = false }
            addView(controls, FrameLayout.LayoutParams(-1, -1))
            controls.addView(FolderIconView(context), FrameLayout.LayoutParams(dp(64), dp(64), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(12); marginEnd = dp(20)
            })
            controls.addView(GridIconView(context), FrameLayout.LayoutParams(dp(64), dp(64), Gravity.TOP or Gravity.START).apply {
                topMargin = dp(12); marginStart = dp(20)
            })
            // Shuffle | Repeat oben mittig (nur in der Datei-Ansicht sichtbar)
            controls.addView(TransportBar(context, modesOnly = true), FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(64), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(12)
            })
            controls.addView(ControlsBar(context), FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(96), Gravity.BOTTOM).apply {
                bottomMargin = dp(12)
            })
            // Farbwahl für den Effekt, unten mittig hochziehbar; liegt über allem
            addView(ColorDrawer(context).apply {
                // Vorschau oberhalb der geöffneten Schublade
                onPick = { fluid.burst(0.3f + Math.random().toFloat() * 0.4f, 0.2f) }
                handOff = touchpad
            }, FrameLayout.LayoutParams(-1, -1))
            quickMenu = VizQuickMenu(context, bottom = true)
            addView(quickMenu, FrameLayout.LayoutParams(-1, -1))
        }
        setContentView(root)
        // Wellen der Stick-Beleuchtung: links sitzt der Stick höher (Höhe in Anteilen des Touchpads)
        // Direkt vom Stick-Thread (die Tupfer-Warteschlange ist threadsicher), ohne Umweg über den Haupt-Thread
        StickLights.fluids += fluidTarget
        idleShade = IdleShade(this, root)
        AppState.addSpectrumListener(spectrumListener)
        AppState.addModeListener(modeListener)
        AppState.addVizListener(vizListener)
        AppState.addQuitListener(quitListener)
        modeListener()
        displayManager.registerDisplayListener(displayLogListener, null)
        goFullscreen()
    }

    override fun onResume() {
        super.onResume()
        fluid.onResume()
        Log.i(TAG, "bottom: onResume ${screenInfo()}")
        idleShade.resume()
    }

    override fun onPause() {
        super.onPause()
        fluid.onPause()
        Log.i(TAG, "bottom: onPause")
    }

    override fun onDestroy() {
        displayManager.unregisterDisplayListener(displayLogListener)
        idleShade.release()
        AppState.removeSpectrumListener(spectrumListener)
        AppState.removeModeListener(modeListener)
        AppState.removeVizListener(vizListener)
        AppState.removeQuitListener(quitListener)
        StickLights.fluids -= fluidTarget
        Log.i(TAG, "bottom: onDestroy")
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val swapped = isSwapped(false)
        Log.i(TAG, "bottom: config changed -> ${screenInfo()} swapped=$swapped")
        // Getauscht: das Karussell übernimmt die Steuerung, dieses Display wird freigegeben
        if (swapped) finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        handleMusicRootResult(requestCode, resultCode, data)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goFullscreen()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        idleShade.onInput()
        return AppState.keyHandler?.invoke(event) == true || super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        idleShade.onInput()
        val handled = super.dispatchTouchEvent(ev)
        // Erst nach dem Zustellen einblenden, damit derselbe Tipp keinen Button auslöst
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && controlsMayHide()) {
            showControls(true)
            scheduleHide()
        }
        return handled
    }

    /** Icons und Steuerleiste weich ein- bzw. ausblenden. */
    private fun showControls(show: Boolean) {
        controls.animate().cancel()
        if (show) {
            controls.visibility = View.VISIBLE
            controls.animate().alpha(1f).setDuration(200).start()
        } else {
            controls.animate().alpha(0f).setDuration(300).withEndAction { controls.visibility = View.GONE }.start()
        }
    }

    /** Zurück darf diesen Bildschirm nicht schließen (Steuerung soll bleiben). */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {}

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        Log.i(TAG, "bottom: key down ${keyName(keyCode)}")
        return super.onKeyDown(keyCode, event)
    }

    /** Darstellung unten zeigen, solange oben die Visualisierung läuft und unten eine gewählt ist; sonst wieder das Fluid. */
    private fun updateViz() {
        val session = AppState.vizSession
        val style = AppState.vizBottomStyle
        val show = session != 0 && AppState.vizBottom && style != null && style != VizStyle.FLUID && !AppState.quietMode
        val target = if (show) session else 0
        if (!show && !fluidIsViz()) quickMenu.close()
        if (target == vizShownSession) return
        Log.i(TAG, "bottom: viz ${AppState.vizBottomStyle} ${if (show) "on" else "off"}")
        vizShownSession = target
        viz.stop()
        viz.animate().cancel()
        if (show) {
            viz.start(session)
            viz.visibility = View.VISIBLE
            viz.animate().alpha(1f).setDuration(400).start()
        } else {
            viz.animate().alpha(0f).setDuration(300).withEndAction { viz.visibility = View.GONE }.start()
        }
    }

    /** Unten ist „Flüssigkeit“ gewählt und oben läuft die Visualisierung: das Fluid spielt dann mit, wie eine Darstellung. */
    private fun fluidIsViz() = AppState.vizSession != 0 && AppState.vizBottom && !AppState.quietMode &&
        AppState.vizBottomStyle.let { it == null || it == VizStyle.FLUID }

    /** Musik fürs Fluid bzw. den Bass-Zoom der Darstellung darüber; ohne Visualisierung oben gelten die Touchpad-Schalter. */
    private val fluidTarget = object : StickLights.FluidTarget {
        override fun waves() = AppState.vizBottom && vizShownSession == 0 && (AppState.stickTouchpad || fluidIsViz())
        override fun bass() = if (vizShownSession != 0) AppState.spectrumBassZoom
            else AppState.vizBottom && (AppState.fluidBassZoom || fluidIsViz() && AppState.spectrumBassZoom)
        override fun wave(left: Boolean, color: Int, power: Float, bass: Boolean, width: Float, punch: Float) =
            fluid.wave(left, stickY(left), color, power, bass, width, punch)
        override fun flow(left: Boolean, color: Int, amount: Float) = fluid.flow(left, stickY(left), color, amount)
        override fun levels(treble: Float) = fluid.levels(treble)
        override fun bassKick(power: Float, punch: Float) =
            if (vizShownSession != 0) viz.bassKick(power, punch) else fluid.bassKick(power, punch)
    }

    /** Höhe der Sticks neben dem Touchpad (Anteil von oben): links sitzt der Stick höher. */
    private fun stickY(left: Boolean) = if (left) 0.3f else 0.72f
}

/** So lange bleiben Icons und Steuerleiste unten bei Visualisierung/Uhr oben stehen. */
private const val CONTROLS_HIDE_MS = 5000L
