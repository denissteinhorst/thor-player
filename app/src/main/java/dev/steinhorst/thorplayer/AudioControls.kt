package dev.steinhorst.thorplayer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.media.AudioDeviceInfo
import android.view.MotionEvent
import android.view.View

/** Ausgabegeräte, die als Musik-Ausgang taugen. */
fun outputLabel(device: AudioDeviceInfo): String? = when (device.type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Lautsprecher"
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Kopfhörer"
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER -> device.productName?.toString()?.ifBlank { null } ?: "Bluetooth"
    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB: ${device.productName}"
    AudioDeviceInfo.TYPE_HDMI -> "HDMI"
    else -> null
}

/**
 * Runder Mute-Button mit Lautsprecher-Symbol; durchgestrichen, wenn stumm.
 * (Tippen/Doppeltippen wertet die [ControlsBar] aus.)
 */
class MuteButton(context: Context) : View(context) {

    var muted = false
        set(value) { field = value; invalidate() }

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) / 2f - 2 * density
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2 * density
        paint.alpha = ICON_ALPHA
        canvas.drawCircle(cx, cy, r, paint)

        // Lautsprecher, so groß wie Vor/Zurück; Symbol (Box bis Schallwellen) mittig im Kreis
        val s = 8.5f * density
        val ox = cx - s * 0.15f
        paint.alpha = ICON_ALPHA // stumm erkennt man am Kreuz
        paint.style = Paint.Style.FILL
        path.reset()
        path.moveTo(ox - s * 0.9f, cy - s * 0.35f)
        path.lineTo(ox - s * 0.4f, cy - s * 0.35f)
        path.lineTo(ox + s * 0.15f, cy - s * 0.85f)
        path.lineTo(ox + s * 0.15f, cy + s * 0.85f)
        path.lineTo(ox - s * 0.4f, cy + s * 0.35f)
        path.lineTo(ox - s * 0.9f, cy + s * 0.35f)
        path.close()
        canvas.drawPath(path, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f * density
        if (muted) {
            // Kreuz statt Schallwellen
            val x = ox + s * 0.75f
            val d = s * 0.32f
            canvas.drawLine(x - d, cy - d, x + d, cy + d, paint)
            canvas.drawLine(x - d, cy + d, x + d, cy - d, paint)
        } else {
            for (i in 1..2) {
                val w = s * (0.35f + 0.35f * i)
                rect.set(ox + s * 0.15f - w, cy - w, ox + s * 0.15f + w, cy + w)
                canvas.drawArc(rect, -45f, 90f, false, paint)
            }
        }
    }
}

/** Minimalistischer Lautstärke-Slider; meldet Werte 0..max über [onChange]. */
class VolumeSlider(context: Context) : View(context) {

    var max = 15
    var value = 0
        set(v) { field = v.coerceIn(0, max); invalidate() }
    var dimmed = false
        set(v) { field = v; invalidate() }
    var onChange: ((Int) -> Unit)? = null
    /** Finger auf (true) / losgelassen (false). */
    var onTouchActive: ((Boolean) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val trackH = 4 * density
    private val thumbR = 11 * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    override fun onDraw(canvas: Canvas) {
        val left = thumbR
        val right = width - thumbR
        val cy = height / 2f
        val x = left + (right - left) * value / max.coerceAtLeast(1)
        paint.alpha = 45
        canvas.drawRoundRect(left, cy - trackH / 2, right, cy + trackH / 2, trackH, trackH, paint)
        paint.alpha = if (dimmed) 70 else ICON_ALPHA
        canvas.drawRoundRect(left, cy - trackH / 2, x, cy + trackH / 2, trackH, trackH, paint)
        canvas.drawCircle(x, cy, thumbR, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onTouchActive?.invoke(false)
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) onTouchActive?.invoke(true)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent.requestDisallowInterceptTouchEvent(true)
                val t = ((event.x - thumbR) / (width - 2 * thumbR)).coerceIn(0f, 1f)
                val v = Math.round(t * max)
                if (v != value) {
                    value = v
                    onChange?.invoke(v)
                }
            }
        }
        return true
    }
}

/** Art des Ausgabegeräts, bestimmt das Symbol auf dem [OutputButton]. */
enum class OutputKind { SPEAKER, HEADPHONES, BLUETOOTH }

fun outputKind(device: AudioDeviceInfo?): OutputKind = when (device?.type) {
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER -> OutputKind.BLUETOOTH
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_USB_HEADSET -> OutputKind.HEADPHONES
    else -> OutputKind.SPEAKER
}

/** Runder Button mit Symbol des aktuellen Ausgabegeräts (Lautsprecher, Kopfhörer, Bluetooth). */
class OutputButton(context: Context) : View(context) {

    var kind = OutputKind.SPEAKER
        set(value) { field = value; invalidate() }

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) / 2f - 2 * density
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2 * density
        paint.alpha = ICON_ALPHA
        canvas.drawCircle(cx, cy, r, paint)

        val s = 9 * density // so groß wie Vor/Zurück
        paint.alpha = ICON_ALPHA
        paint.strokeWidth = 2f * density
        when (kind) {
            OutputKind.SPEAKER -> {
                // Lautsprecher-Box mit Membran
                rect.set(cx - s * 0.6f, cy - s * 0.85f, cx + s * 0.6f, cy + s * 0.85f)
                canvas.drawRoundRect(rect, s * 0.15f, s * 0.15f, paint)
                canvas.drawCircle(cx, cy + s * 0.22f, s * 0.3f, paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy - s * 0.48f, s * 0.1f, paint)
            }
            OutputKind.HEADPHONES -> {
                rect.set(cx - s * 0.8f, cy - s * 0.8f, cx + s * 0.8f, cy + s * 0.8f)
                canvas.drawArc(rect, 180f, 180f, false, paint)
                paint.style = Paint.Style.FILL
                canvas.drawRoundRect(cx - s * 0.95f, cy, cx - s * 0.55f, cy + s * 0.75f, s * 0.12f, s * 0.12f, paint)
                canvas.drawRoundRect(cx + s * 0.55f, cy, cx + s * 0.95f, cy + s * 0.75f, s * 0.12f, s * 0.12f, paint)
            }
            OutputKind.BLUETOOTH -> {
                // Bluetooth-Rune
                val h = s * 0.95f
                val w = s * 0.5f
                path.reset()
                path.moveTo(cx - w, cy - h * 0.5f)
                path.lineTo(cx + w, cy + h * 0.5f)
                path.lineTo(cx, cy + h)
                path.lineTo(cx, cy - h)
                path.lineTo(cx + w, cy - h * 0.5f)
                path.lineTo(cx - w, cy + h * 0.5f)
                canvas.drawPath(path, paint)
            }
        }
    }
}
