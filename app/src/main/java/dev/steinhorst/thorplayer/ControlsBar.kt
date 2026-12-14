package dev.steinhorst.thorplayer

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.PopupMenu

/**
 * Steuerleiste: Mute-Button (Tippen = Lautstärkeleiste, Doppeltippen = Mute) | Ausgabegerät.
 * Die Leiste blendet 500 ms nach dem Einstellen wieder aus. Beides gilt für das aktuelle Ausgabegerät.
 */
class ControlsBar(context: Context) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val volume = VolumeSlider(context).apply {
        max = 100
        alpha = 0f
        isEnabled = false
        onChange = { AppState.setVolume(it) }
        // Während der Bedienung sichtbar lassen, 500 ms nach dem Loslassen ausblenden
        onTouchActive = { active -> if (active) removeCallbacks(hideVolume) else scheduleHide(500) }
    }
    private val hideVolume = Runnable { showVolume(false) }
    private var lastMuteTap = 0L
    private val muteButton = MuteButton(context).apply {
        // Tippen = Lautstärkeleiste, Doppeltippen = Mute
        setOnClickListener {
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastMuteTap < 300) {
                lastMuteTap = 0
                showVolume(false)
                AppState.setMuted(!AppState.muted)
            } else {
                lastMuteTap = now
                showVolume(true)
                scheduleHide(3000)
            }
        }
    }

    private fun showVolume(show: Boolean) {
        removeCallbacks(hideVolume)
        volume.isEnabled = show
        volume.animate().cancel()
        volume.animate().alpha(if (show) 1f else 0f).setStartDelay(0).setDuration(if (show) 150 else 250).start()
    }

    private fun scheduleHide(delayMs: Long) {
        removeCallbacks(hideVolume)
        postDelayed(hideVolume, delayMs)
    }

    private val output = OutputButton(context).apply { setOnClickListener { showOutputMenu() } }
    private val audioListener: () -> Unit = { update() }
    /** Kreisgeste auf dem Touchpad: Lautstärkeleiste währenddessen zeigen, danach ausblenden. */
    private val volumeGestureListener: (Boolean) -> Unit = { active ->
        if (active) showVolume(true) else scheduleHide(800)
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(24), 0, dp(24), 0)
        addView(muteButton, LayoutParams(dp(56), dp(56)))
        addView(volume, LayoutParams(0, dp(56), 1f).apply { marginStart = dp(24); marginEnd = dp(24) })
        addView(output, LayoutParams(dp(56), dp(56)))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        AppState.addAudioListener(audioListener)
        AppState.addVolumeGestureListener(volumeGestureListener)
        update()
    }

    override fun onDetachedFromWindow() {
        AppState.removeAudioListener(audioListener)
        AppState.removeVolumeGestureListener(volumeGestureListener)
        super.onDetachedFromWindow()
    }

    /** Slider, Mute und Geräte-Symbol auf das aktuelle Ausgabegerät setzen. */
    fun update() {
        volume.value = AppState.volume
        muteButton.muted = AppState.muted
        volume.dimmed = AppState.muted
        output.kind = outputKind(AppState.effectiveOutput())
    }

    private fun showOutputMenu() {
        val devices = AppState.outputs()
        Log.i(TAG, "controls: outputs ${devices.map { "${outputLabel(it)} (type ${it.type})" }}")
        PopupMenu(context, output, Gravity.END).apply {
            val preferred = AppState.preferredOutput
            menu.add(0, ITEM_AUTO, 0, "Automatisch (${AppState.autoOutput()?.let(::outputLabel) ?: "–"})")
                .isChecked = preferred == null
            devices.forEachIndexed { i, d -> menu.add(0, i, i + 1, outputLabel(d)).isChecked = d.id == preferred?.id }
            menu.setGroupCheckable(0, true, true)
            menu.add(1, ITEM_PAIR, devices.size + 1, "Bluetooth-Gerät koppeln…")
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    ITEM_AUTO -> AppState.setPreferredOutput(null)
                    ITEM_PAIR -> context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    else -> AppState.setPreferredOutput(devices[item.itemId])
                }
                true
            }
            show()
        }
    }

    private companion object {
        const val ITEM_AUTO = 1000
        const val ITEM_PAIR = 1001
    }
}
