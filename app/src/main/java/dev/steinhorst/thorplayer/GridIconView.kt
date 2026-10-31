package dev.steinhorst.thorplayer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

/**
 * Kleines 3x3-Grid-Icon, öffnet/schließt das Favoriten-Grid; heller, solange es offen ist.
 * Bei offenem Explorer wird es zum Listen-Icon und schaltet auf die Lieblingstitel um.
 */
class GridIconView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val density = resources.displayMetrics.density
    private val gridListener: (Boolean) -> Unit = { invalidate() }

    init {
        setOnClickListener {
            if (AppState.explorerOpen) AppState.setExplorerFavorites(!AppState.explorerFavorites)
            else AppState.setGridOpen(!AppState.gridOpen)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        AppState.addGridListener(gridListener)
        AppState.addExplorerListener(gridListener)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        AppState.removeGridListener(gridListener)
        AppState.removeExplorerListener(gridListener)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val size = 18 * density // optisch so groß wie Vor/Zurück in der TransportBar
        if (AppState.explorerOpen) {
            drawList(canvas, size)
            return
        }
        val cell = size / 3
        val dot = cell * 0.72f
        val left = (width - size) / 2
        val top = (height - size) / 2
        paint.alpha = if (AppState.gridOpen) 255 else ICON_ALPHA
        for (r in 0 until 3) for (c in 0 until 3) {
            val x = left + c * cell + (cell - dot) / 2
            val y = top + r * cell + (cell - dot) / 2
            canvas.drawRoundRect(x, y, x + dot, y + dot, dot * 0.25f, dot * 0.25f, paint)
        }
    }

    /** Listen-Icon: drei Zeilen mit Punkt; hell, solange die Lieblingstitel gezeigt werden. */
    private fun drawList(canvas: Canvas, size: Float) {
        val left = (width - size) / 2
        val top = (height - size) / 2
        val h = size * 0.16f
        paint.alpha = if (AppState.explorerFavorites) 255 else ICON_ALPHA
        for (i in 0 until 3) {
            val y = top + size * (0.12f + i * 0.38f)
            canvas.drawCircle(left + h / 2, y + h / 2, h / 2, paint)
            canvas.drawRoundRect(left + h * 1.8f, y, left + size, y + h, h / 2, h / 2, paint)
        }
    }
}
