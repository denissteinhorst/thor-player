package dev.steinhorst.thorplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color

/** Liest assets/logos.txt ("Sender  Variante|*  Datei") und lädt die Bitmaps aus assets/logos/ bei Bedarf. */
class Logos(private val context: Context) {

    private val separator = Regex("\\t+|\\s{2,}")
    private val files = HashMap<String, String>()
    private val bitmaps = HashMap<String, Bitmap?>()
    private val backgrounds = HashMap<Bitmap, Int>()

    init {
        context.assets.open("logos.txt").bufferedReader().useLines { lines ->
            lines.map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .forEach { line ->
                    val parts = line.split(separator)
                    if (parts.size >= 3) files["${parts[0]}\t${parts[1]}"] = parts[2]
                }
        }
    }

    /**
     * Hintergrundfarbe eines Logos: Mittel der vier Eckpixel; bei transparentem Hintergrund weiß.
     * Damit wird der Rest der Kachel gefüllt, wenn das Logo ein anderes Seitenverhältnis hat.
     */
    fun backgroundOf(logo: Bitmap): Int = backgrounds.getOrPut(logo) {
        val corners = listOf(
            logo.getPixel(0, 0), logo.getPixel(logo.width - 1, 0),
            logo.getPixel(0, logo.height - 1), logo.getPixel(logo.width - 1, logo.height - 1),
        )
        if (corners.any { Color.alpha(it) < 128 }) Color.WHITE
        else Color.rgb(
            corners.sumOf { Color.red(it) } / 4,
            corners.sumOf { Color.green(it) } / 4,
            corners.sumOf { Color.blue(it) } / 4,
        )
    }

    /** Logo der Variante, sonst das des Senders ("*"); null, wenn keins vorhanden ist. */
    fun forVariant(v: Variant): Bitmap? {
        val file = files["${v.station}\t${v.name}"] ?: files["${v.station}\t*"] ?: return null
        return bitmaps.getOrPut(file) {
            runCatching { context.assets.open("logos/$file").use(BitmapFactory::decodeStream) }.getOrNull()
        }
    }
}
