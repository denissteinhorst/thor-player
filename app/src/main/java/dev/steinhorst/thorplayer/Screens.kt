package dev.steinhorst.thorplayer

import android.app.Activity
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.WindowInsetsController

const val TAG = "ThorPlayer"

/** Grundhelligkeit aller Icons (inaktiv); aktiv/gedrückt = 255. */
const val ICON_ALPHA = 140

/** Vollbild ohne System-Bars, Bars per Wisch kurz einblendbar. */
fun Activity.goFullscreen() {
    window.setDecorFitsSystemWindows(false)
    window.insetsController?.apply {
        hide(WindowInsets.Type.systemBars())
        systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}

fun keyName(keyCode: Int): String = KeyEvent.keyCodeToString(keyCode)

/** Kurzbeschreibung des Displays, auf dem die Activity gerade läuft. */
fun Activity.screenInfo(): String {
    val d = display ?: return "kein Display"
    val b = windowManager.currentWindowMetrics.bounds
    return "display ${d.displayId} · ${b.width()}x${b.height()} · ${d.name} · rot ${d.rotation}"
}

/**
 * Bildschirm-Tausch (Thor: Zurück-Taste halten) verschiebt die Activities auf das
 * jeweils andere Display. Getauscht = die Activity läuft nicht auf ihrem Stamm-Display.
 */
fun Activity.isSwapped(homeIsDefault: Boolean): Boolean =
    (display?.displayId == Display.DEFAULT_DISPLAY) != homeIsDefault

/** Meldet Display-Änderungen (Größe, Name, Zuordnung) aller Displays. */
fun Activity.displayChangeListener(onChange: (String) -> Unit) = object : DisplayManager.DisplayListener {
    override fun onDisplayAdded(displayId: Int) = onChange("display $displayId added")
    override fun onDisplayRemoved(displayId: Int) = onChange("display $displayId removed")
    override fun onDisplayChanged(displayId: Int) {
        val d = getSystemService(DisplayManager::class.java).getDisplay(displayId) ?: return
        val mode = d.mode
        onChange("display $displayId changed: ${d.name} ${mode.physicalWidth}x${mode.physicalHeight} rot ${d.rotation} state ${d.state}")
    }
}
