package dev.steinhorst.thorplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory

/** Liest assets/logos.txt ("Sender  Variante|*  Datei") und lädt die Bitmaps aus assets/logos/ bei Bedarf. */
class Logos(private val context: Context) {

    private val separator = Regex("\\t+|\\s{2,}")
    private val files = HashMap<String, String>()
    private val bitmaps = HashMap<String, Bitmap?>()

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

    /** Logo der Variante, sonst das des Senders ("*"); null, wenn keins vorhanden ist. */
    fun forVariant(v: Variant): Bitmap? {
        val file = files["${v.station}\t${v.name}"] ?: files["${v.station}\t*"] ?: return null
        return bitmaps.getOrPut(file) {
            runCatching { context.assets.open("logos/$file").use(BitmapFactory::decodeStream) }.getOrNull()
        }
    }
}
