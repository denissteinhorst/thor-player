package dev.steinhorst.thorplayer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.Log
import android.view.View

const val REQUEST_MUSIC_ROOT = 42

/** Öffnet die System-Ordnerauswahl für das Musik-Wurzelverzeichnis (Ergebnis via [handleMusicRootResult]). */
fun Activity.pickMusicRoot() {
    Log.i(TAG, "music: pick root")
    startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),
        REQUEST_MUSIC_ROOT,
    )
}

/** In onActivityResult aufrufen: übernimmt den gewählten Ordner dauerhaft und öffnet den Explorer. */
fun Activity.handleMusicRootResult(requestCode: Int, resultCode: Int, data: Intent?) {
    if (requestCode != REQUEST_MUSIC_ROOT) return
    val uri = data?.data
    if (resultCode != Activity.RESULT_OK || uri == null) return
    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    AppState.setMusicRoot(uri)
    AppState.setExplorerOpen(true)
}

/**
 * Ordner-Icon: Tap öffnet/schließt den Explorer (beim ersten Mal Ordnerauswahl),
 * lange drücken wählt ein neues Wurzelverzeichnis. Zeigt ein Radio-Symbol, solange der Explorer offen ist.
 */
class FolderIconView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 2.5f * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val path = Path()
    private val listener: (Boolean) -> Unit = { invalidate() }

    init {
        setOnClickListener {
            if (AppState.musicRoot == null) (context as? Activity)?.pickMusicRoot()
            else AppState.setExplorerOpen(!AppState.explorerOpen)
        }
        setOnLongClickListener {
            (context as? Activity)?.pickMusicRoot()
            true
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        AppState.addExplorerListener(listener)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        AppState.removeExplorerListener(listener)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val s = 10 * density // wie Vor/Zurück in der TransportBar
        val cx = width / 2f
        val cy = height / 2f
        paint.style = Paint.Style.STROKE
        if (AppState.explorerOpen) {
            // Radio-Symbol: zurück zum Karussell
            paint.alpha = ICON_ALPHA
            canvas.drawRoundRect(cx - s, cy - s * 0.45f, cx + s, cy + s * 0.8f, s * 0.15f, s * 0.15f, paint)
            canvas.drawLine(cx - s * 0.5f, cy - s * 0.45f, cx + s * 0.55f, cy - s * 1.0f, paint)
            canvas.drawCircle(cx - s * 0.4f, cy + s * 0.18f, s * 0.3f, paint)
            canvas.drawLine(cx + s * 0.2f, cy, cx + s * 0.65f, cy, paint)
            canvas.drawLine(cx + s * 0.2f, cy + s * 0.35f, cx + s * 0.65f, cy + s * 0.35f, paint)
        } else {
            paint.alpha = ICON_ALPHA
            path.reset()
            path.moveTo(cx - s, cy - s * 0.7f)
            path.lineTo(cx - s * 0.25f, cy - s * 0.7f)
            path.lineTo(cx, cy - s * 0.4f)
            path.lineTo(cx + s, cy - s * 0.4f)
            path.lineTo(cx + s, cy + s * 0.75f)
            path.lineTo(cx - s, cy + s * 0.75f)
            path.close()
            canvas.drawPath(path, paint)
        }
    }
}
