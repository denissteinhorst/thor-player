package dev.steinhorst.thorplayer

import android.content.Context
import java.text.Collator
import java.util.Locale

data class Variant(val station: String, val name: String, val url: String)

data class Station(val name: String, val variants: List<Variant>)

/** Liest assets/stations.txt: "Sender  Variante  URL", getrennt durch Tab oder 2+ Leerzeichen; Sender und Varianten alphabetisch sortiert, "Live" zuerst. */
fun loadStations(context: Context): List<Station> {
    val separator = Regex("\\t+|\\s{2,}")
    val byStation = LinkedHashMap<String, MutableList<Variant>>()
    context.assets.open("stations.txt").bufferedReader().useLines { lines ->
        lines.map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .forEach { line ->
                val parts = line.split(separator)
                if (parts.size < 3) return@forEach
                val (station, name, url) = parts
                byStation.getOrPut(station) { mutableListOf() } += Variant(station, name, url)
            }
    }
    // Alphabetisch (deutsch, ohne Groß-/Kleinschreibung); Variante "Live" steht immer zuerst
    val collator = Collator.getInstance(Locale.GERMAN).apply { strength = Collator.SECONDARY }
    val variantOrder = compareBy<Variant> { !it.name.equals("Live", ignoreCase = true) }
        .thenBy(collator) { it.name }
    return byStation.map { (name, variants) -> Station(name, variants.sortedWith(variantOrder)) }
        .sortedWith(compareBy(collator) { it.name })
}
