package dev.steinhorst.thorplayer

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Hochziehbare Einstellungs-Schublade unten mittig, als gruppierte Liste mit Unterseiten.
 * Kurz hochgezogen (halb offen): Schnellwahl Party, Ruhe und Beenden. Ganz offen: Startseite mit den Bereichen,
 * ein Tipp schiebt die Unterseite herein, oben links geht es zurück.
 * Geschlossen ist nur der Griff berührbar, alle anderen Berührungen gehen ans Touchpad darunter.
 */
class ColorDrawer(context: Context) : View(context) {

    /** Vorschau nach einer Änderung am Touchpad-Effekt (Farbstoß). */
    var onPick: (() -> Unit)? = null

    /** Touchpad darunter: Zwei-Finger-Gesten, die am Griff beginnen, gehören ihm. */
    var handOff: View? = null
    /** Die laufende Geste wird an [handOff] weitergereicht. */
    private var forwarding = false

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val panelHeight = dp(410f)
    private val halfHeight = dp(150f)
    private val grabHeight = dp(32f)
    private val rowH = dp(40f)
    private val navH = dp(40f)
    private val headerH = dp(24f)
    private val groupR = dp(10f)
    private val pad = dp(12f)
    private val iconSize = dp(21f)
    private val switchW = dp(42f)
    private val switchH = dp(25f)
    private val wheelRadius = dp(100f)
    private val swatchLineH = dp(54f)
    private val swatchCols = 5

    /** 0 = zu, [half] = Schnellwahl, 1 = alle Einstellungen. */
    private var progress = 0f
        set(value) { field = value; invalidate() }
    private val half get() = (halfHeight - grabHeight) / (panelHeight - grabHeight)
    private var animator: ValueAnimator? = null

    // --- Farben und Stifte (monochrom) ---

    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(18, 18, 18) }
    private val groupPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(35, 35, 37) }
    private val sepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(51, 51, 54); strokeWidth = dp(0.7f) }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wheelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val swatchPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.WHITE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TEXT; textSize = dp(14f) }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TEXT
        textSize = dp(16f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val smallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SECONDARY; textSize = dp(11f) }

    private val hues = intArrayOf(Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA, Color.RED)
    private val icons = mutableMapOf<Int, Drawable>()
    private fun icon(id: Int) = icons.getOrPut(id) { context.getDrawable(id)!!.mutate() }

    // --- Geometrie ---

    private val cx get() = width / 2f
    private val left get() = cx - dp(182f)
    private val right get() = cx + dp(182f)
    private val panelTop get() = height - grabHeight - progress * (panelHeight - grabHeight)
    private val navTop get() = panelTop + grabHeight
    private val contentTop get() = navTop + navH

    // --- Inhalt: Seiten aus Blöcken, Gruppen aus Zeilen ---

    private sealed class Row
    private class Link(val icon: Int?, val label: String, val value: String, val dot: IntArray? = null, val to: () -> Page) : Row()
    private class Toggle(val icon: Int?, val label: String, val get: () -> Boolean, val set: (Boolean) -> Unit) : Row()
    private class Slider(val label: String, val get: () -> Float, val set: (Float) -> Unit, val default: Float, val sticks: Boolean) : Row()
    private class Choice(val label: String, val selected: Boolean, val dot: IntArray? = null, val pick: () -> Unit) : Row()
    private class Button(val label: String, val color: Int, val action: () -> Unit) : Row()
    private class Info(val label: String, val value: String) : Row()
    private class Wheel(val get: () -> Int?, val set: (Int) -> Unit) : Row()
    private class DualWheel(
        val left: () -> Int, val setLeft: (Int) -> Unit, val right: () -> Int, val setRight: (Int) -> Unit,
        val labelLeft: String, val labelRight: String, val sticks: Boolean,
    ) : Row()
    private class Swatches(val selected: Int, val pick: (Int) -> Unit) : Row()

    private sealed class Block
    private class Header(val text: String) : Block()
    private class Footer(val text: String) : Block()
    private class Gap(val h: Float) : Block()
    private class Preview(val colors: IntArray) : Block()
    private class Group(val rows: List<Row>) : Block()

    private class Page(val title: String, val blocks: () -> List<Block>)

    private fun group(vararg rows: Row?) = Group(rows.filterNotNull())

    // Seiten

    private val rootPage: Page = Page("Einstellungen") {
        listOf(
            Gap(dp(4f)),
            group(
                Toggle(R.drawable.ic_set_party, "Party-Modus", { AppState.partyMode }) { AppState.setParty(it); if (it) ensureAudio() },
                Link(R.drawable.ic_set_quiet, "Ruhe-Modus", onOff(AppState.quietMode)) { quietPage },
            ),
            Footer("Drei Finger hoch schaltet den Party-Modus ein, runter aus."),
            Gap(dp(10f)),
            group(
                Link(R.drawable.ic_set_visual, "Visualisierung", presetName(AppState.spectrumPreset),
                    SpectrumPreset.previewColors(context, AppState.spectrumPreset)) { vizPage },
                Link(R.drawable.ic_set_touchpad, "Touchpad", fluidName()) { padPage },
                Link(R.drawable.ic_set_sticks, "Sticks", onOff(AppState.stickLights)) { sticksPage },
                Link(R.drawable.ic_set_display, "Display",
                    if (AppState.dimEnabled) "Dimmen nach ${formatSeconds(AppState.dimDelay)}" else "Nicht dimmen") { displayPage },
            ),
            Gap(dp(10f)),
            group(Link(R.drawable.ic_set_help, "Hilfe und Updates", "") { helpPage }),
        )
    }

    private val quietPage: Page = Page("Ruhe-Modus") {
        listOf(
            Gap(dp(4f)),
            group(Toggle(null, "Ruhe-Modus", { AppState.quietMode }) { AppState.setQuiet(it) }),
            Header("Im Ruhe-Modus"),
            group(
                Link(null, "Farbprofil", presetName(AppState.quietPreset), SpectrumPreset.previewColors(context, AppState.quietPreset)) { quietProfilePage },
                Link(null, "Unten", if (AppState.quietBottomEffect) "Touchpad-Effekt" else "Nichts") { quietBottomPage },
                Link(null, "Steuerung ausblenden", formatSeconds(AppState.quietControlsHide, never = true)) { quietControlsPage },
                Link(null, "Dimmen", formatSeconds(AppState.quietDim, never = true)) { quietDimPage },
            ),
            Footer("Oben läuft die Uhr. Der Wisch mit drei Fingern ändert den Ruhe-Modus nicht."),
        )
    }

    private val quietProfilePage: Page = Page("Farbprofil") {
        listOf(
            Gap(dp(4f)),
            group(Swatches(AppState.quietPreset) { AppState.quietPreset = it }),
            Footer("„Eigenes“ nutzt die Farben aus Visualisierung, Eigenes."),
        )
    }

    private val quietBottomPage: Page = Page("Unten") {
        listOf(
            Gap(dp(4f)),
            group(
                Choice("Nichts", !AppState.quietBottomEffect) { AppState.quietBottomEffect = false },
                Choice("Touchpad-Effekt", AppState.quietBottomEffect) { AppState.quietBottomEffect = true },
            ),
        )
    }

    private val quietControlsPage: Page = timePage("Steuerung ausblenden", listOf(0, 5, 10, 30),
        { AppState.quietControlsHide }, { AppState.quietControlsHide = it }, "Icons und Steuerleiste unten verschwinden; antippen holt sie zurück.")

    private val quietDimPage: Page = timePage("Dimmen", listOf(0, 10, 30, 60, 120),
        { AppState.quietDim }, { AppState.quietDim = it }, null)

    private val vizPage: Page = Page("Visualisierung") {
        listOf(
            Header("Darstellung"),
            group(
                Link(null, "Oben", AppState.vizTopStyle.label) { vizTopPage },
                Link(null, "Unten", vizBottomName()) { vizBottomPage },
            ),
            Header("Farbprofil"),
            group(Swatches(AppState.spectrumPreset) { i ->
                // Ein zweiter Tipp auf „Eigenes“ (oder der erste) öffnet seine Farben
                AppState.spectrumPreset = i
                if (SpectrumPreset.ALL[i].custom) push(customPage)
            }),
            Gap(dp(10f)),
            group(
                Toggle(null, "Zoom bei Bass", { AppState.spectrumBassZoom }) { AppState.spectrumBassZoom = it },
                Toggle(null, "Interpret und Titel", { AppState.spectrumShowSong }) { AppState.spectrumShowSong = it },
                Link(null, "Automatisch anzeigen", if (AppState.eqAuto) formatSeconds(AppState.eqAutoDelay) else "Nie") { autoPage },
            ),
        )
    }

    private val vizTopPage: Page = Page("Oben") {
        listOf(
            Gap(dp(4f)),
            group(*VizStyle.values().map { st ->
                Choice(st.label, AppState.vizTopStyle == st) { AppState.vizTopStyle = st }
            }.toTypedArray()),
            Footer("Alle Darstellungen nutzen das gewählte Farbprofil."),
        )
    }

    private val vizBottomPage: Page = Page("Unten") {
        val on = AppState.vizBottom
        val st = AppState.vizBottomStyle
        listOf(
            Gap(dp(4f)),
            group(
                Choice("Nur Touchpad", !on) { AppState.vizBottom = false },
            ),
            Header("Darstellung"),
            group(*VizStyle.values().map { s ->
                val sel = on && (st == s || st == null && s == VizStyle.FLUID)
                Choice(s.label, sel) { AppState.vizBottom = true; AppState.vizBottomStyle = s }
            }.toTypedArray()),
            Footer("Die Darstellung läuft unten, solange oben die Visualisierung zu sehen ist. Sonst bleibt die Flüssigkeit, " +
                "das Touchpad ist immer bedienbar."),
        )
    }

    private fun vizBottomName() = when {
        !AppState.vizBottom -> "Nur Touchpad"
        else -> (AppState.vizBottomStyle ?: VizStyle.FLUID).label
    }

    private val customPage: Page = Page("Eigenes Profil") {
        listOf(
            Preview(intArrayOf(AppState.customLeft, AppState.customRight)),
            group(DualWheel({ AppState.customLeft }, { AppState.customLeft = it }, { AppState.customRight }, { AppState.customRight = it },
                "Links", "Rechts", sticks = false)),
            Footer("Folgen die Sticks der Visualisierung, leuchtet links die linke und rechts die rechte Farbe."),
        )
    }

    private val autoPage: Page = timePage("Automatisch anzeigen", listOf(0, 5, 15, 30, 60, 120),
        { if (AppState.eqAuto) AppState.eqAutoDelay else 0 },
        { if (it == 0) AppState.eqAuto = false else { AppState.eqAuto = true; AppState.eqAutoDelay = it } },
        "Wenn Musik läuft und eine Weile nichts bedient wird.")

    private val padPage: Page = Page("Touchpad") {
        listOf(
            Gap(dp(4f)),
            group(
                Link(null, "Farbe", fluidName()) { padColorPage },
                Slider("Intensität", { AppState.fluidIntensity }, { AppState.fluidIntensity = it }, AppState.DEFAULT_FLUID_INTENSITY, sticks = false),
            ),
            Header("Musik"),
            group(
                Toggle(null, "Wellen im Takt", { AppState.stickTouchpad }) { AppState.stickTouchpad = it; if (it) ensureAudio() },
                Toggle(null, "Bass-Schlag", { AppState.fluidBassZoom }) { AppState.fluidBassZoom = it; if (it) ensureAudio() },
            ),
            Footer("Der Party-Modus schaltet beides ein. Wirkt nicht bei Visualisierung, Unten: „Nur Touchpad“."),
        )
    }

    private val padColorPage: Page = Page("Farbe") {
        val c = AppState.fluidColor
        listOf(
            Gap(dp(4f)),
            group(
                Choice("Regenbogen", c == null) { AppState.fluidColor = null; onPick?.invoke() },
                Choice("Weiß", c == Color.WHITE) { AppState.fluidColor = Color.WHITE; onPick?.invoke() },
                Choice("Eigene Farbe", c != null && c != Color.WHITE) {
                    if (c == null || c == Color.WHITE) AppState.fluidColor = DEFAULT_OWN_COLOR
                    onPick?.invoke()
                },
            ),
            Gap(dp(10f)),
            group(Wheel({ AppState.fluidColor?.takeIf { it != Color.WHITE } }) { AppState.fluidColor = it }),
        )
    }

    private val sticksPage: Page = Page("Sticks") {
        listOf(
            Gap(dp(4f)),
            group(Toggle(null, "Beleuchtung", { AppState.stickLights }) { AppState.stickLights = it; if (it) ensureAudio() }),
            Header("Farbe"),
            group(
                Link(null, "Farbe", if (AppState.stickFollowEq) "Wie Visualisierung" else "Eigene Farben") { stickColorPage },
                Toggle(null, "Tiefen links, Höhen rechts", { AppState.stickSplit }) { AppState.stickSplit = it },
            ),
            Header("Helligkeit"),
            group(Slider("Helligkeit", { AppState.stickIntensity }, { AppState.stickIntensity = it }, AppState.DEFAULT_STICK_INTENSITY, sticks = true)),
        )
    }

    private val stickColorPage: Page = Page("Farbe") {
        val split = AppState.stickSplit
        listOf(
            Gap(dp(4f)),
            group(
                Choice("Wie Visualisierung", AppState.stickFollowEq) { AppState.stickFollowEq = true; StickLights.preview() },
                Choice("Eigene Farben", !AppState.stickFollowEq) { AppState.stickFollowEq = false; StickLights.preview() },
            ),
            Gap(dp(10f)),
            group(DualWheel({ AppState.stickColorLeft }, { AppState.stickColorLeft = it; AppState.stickFollowEq = false },
                { AppState.stickColorRight }, { AppState.stickColorRight = it; AppState.stickFollowEq = false },
                if (split) "Tiefen" else "Links", if (split) "Höhen" else "Rechts", sticks = true)),
        )
    }

    private val displayPage: Page = Page("Display") {
        val always = AppState.iconsAlways
        listOf(
            Header("Ohne Bedienung"),
            group(
                Link(null, "Dimmen", if (AppState.dimEnabled) formatSeconds(AppState.dimDelay) else "Nie") { dimPage },
                Link(null, "Ausschalten", if (AppState.offEnabled) formatSeconds(AppState.offDelay) else "Nie") { offPage },
            ),
            Footer("Gilt für beide Bildschirme. Antippen weckt sie wieder."),
            Header("Unterer Bildschirm"),
            group(
                Toggle(null, "Icons immer anzeigen", { AppState.iconsAlways }) {
                    AppState.iconsAlways = it
                    if (!it) AppState.iconsAlwaysParty = false
                },
                if (always) Toggle(null, "Auch im Party-Modus", { AppState.iconsAlwaysParty }) { AppState.iconsAlwaysParty = it } else null,
            ),
            Footer(when {
                !always -> "Icons und Steuerleiste verschwinden nach 5 s, sobald oben die Visualisierung läuft."
                AppState.iconsAlwaysParty -> "Icons und Steuerleiste bleiben immer sichtbar."
                else -> "Im Party-Modus verschwinden sie nach 5 s."
            }),
        )
    }

    private val dimPage: Page = timePage("Dimmen", listOf(0, 10, 15, 30, 60, 120),
        { if (AppState.dimEnabled) AppState.dimDelay else 0 },
        { if (it == 0) AppState.dimEnabled = false else { AppState.dimEnabled = true; AppState.dimDelay = it } }, null)

    private val offPage: Page = timePage("Ausschalten", listOf(0, 120, 300, 600, 900),
        { if (AppState.offEnabled) AppState.offDelay else 0 },
        { if (it == 0) AppState.offEnabled = false else { AppState.offEnabled = true; AppState.offDelay = it } }, null)

    /** Zurücksetzen braucht einen zweiten Tipp. */
    private var resetArmed = false

    private val helpPage: Page = Page("Hilfe und Updates") {
        listOf(
            Gap(dp(4f)),
            group(
                Link(null, "Gesten", "") { gesturesPage },
                Info("Version", versionName),
                Button("Nach Updates suchen", TEXT) { (context as? Activity)?.let(AppUpdate::check) },
                Link(null, "Lizenz und Quellcode", "") { licensePage },
                Button("Fehler melden", TEXT) { (context as? Activity)?.let { AppUpdate.open(it, "${AppUpdate.REPOSITORY}/issues") } },
            ),
            Gap(dp(10f)),
            group(Button(if (resetArmed) "Wirklich zurücksetzen?" else "Auf Standard zurücksetzen", DANGER) {
                if (resetArmed) {
                    AppState.resetSettings()
                    resetArmed = false
                } else resetArmed = true
            }),
            Footer("Setzt alle Einstellungen auf Werkseinstellungen. Favoriten und Lautstärke bleiben."),
        )
    }

    private val licensePage: Page = Page("Lizenz und Quellcode") {
        listOf(
            Gap(dp(4f)),
            Footer("Copyright © 2026 Denis Steinhorst und Mitwirkende. Thor Player ist freie Software unter der GNU General Public License Version 3 oder später und wird ohne Gewährleistung bereitgestellt. Geänderte Versionen müssen das Original nennen und einen eigenen Namen verwenden."),
            Footer("Based on Thor Player by Denis Steinhorst"),
            group(
                Button("GNU GPL v3 lesen", TEXT) { showLicense("GNU GPL v3", "LICENSE") },
                Button("Zusätzliche Bedingungen", TEXT) { showLicense("Zusätzliche Bedingungen", "ADDITIONAL_TERMS") },
                Button("Weitere Lizenzhinweise", TEXT) { showLicense("Weitere Lizenzhinweise", "THIRD_PARTY_NOTICES") },
                Button("Apache-Lizenz lesen", TEXT) { showLicense("Apache License 2.0", "APACHE-2.0.txt") },
                Button("Quellcode auf GitHub", TEXT) { (context as? Activity)?.let { AppUpdate.open(it, AppUpdate.REPOSITORY) } },
            ),
        )
    }

    private fun showLicense(title: String, asset: String) {
        val text = context.assets.open(asset).bufferedReader().use { it.readText() }
        AlertDialog.Builder(context).setTitle(title).setMessage(text)
            .setPositiveButton("Schließen", null).show()
    }

    private val gesturesPage: Page = Page("Gesten") {
        listOf(
            Gap(dp(4f)),
            group(
                Info("Drei Finger hoch / runter", "Party an / aus"),
                Info("Auf dem Touchpad kreisen", "Lautstärke"),
                Info("Griff kurz hochziehen", "Schnellwahl"),
                Info("Griff ganz hochziehen", "Einstellungen"),
            ),
        )
    }

    /** Auswahlliste für eine Zeit; 0 = nie. Ein Wert außerhalb der Liste bleibt wählbar. */
    private fun timePage(title: String, options: List<Int>, get: () -> Int, set: (Int) -> Unit, footer: String?) = Page(title) {
        val current = get()
        listOfNotNull(
            Gap(dp(4f)),
            Group((options + current).distinct().sorted().map { s -> Choice(formatSeconds(s, never = true), s == current) { set(s) } }),
            footer?.let(::Footer),
        )
    }

    private val versionName: String by lazy {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"
    }

    private fun onOff(on: Boolean) = if (on) "An" else "Aus"
    private fun presetName(i: Int) = SpectrumPreset.ALL[i].name
    private fun fluidName() = when (AppState.fluidColor) {
        null -> "Regenbogen"
        Color.WHITE -> "Weiß"
        else -> "Eigene Farbe"
    }

    private fun formatSeconds(s: Int, never: Boolean = false) = when {
        s == 0 -> if (never) "Nie" else "sofort"
        s < 60 -> "$s s"
        s % 60 == 0 -> "${s / 60} min"
        else -> "${s / 60}:${(s % 60).toString().padStart(2, '0')} min"
    }

    // --- Seitenstapel ---

    private val stack = mutableListOf(rootPage)
    private val page get() = stack.last()
    /** Seitenwechsel: 0 = gerade gewechselt, 1 = fertig; [pageDir] 1 = hinein, -1 = zurück. */
    private var pageT = 1f
        set(value) { field = value; invalidate() }
    private var pageDir = 1
    private var pageAnimator: ValueAnimator? = null

    private fun push(p: Page) {
        stack += p
        changedPage(1)
    }

    private fun back() {
        if (stack.size <= 1) return
        stack.removeAt(stack.lastIndex)
        changedPage(-1)
    }

    private fun changedPage(dir: Int) {
        resetArmed = false
        pageScroll = 0f
        pageDir = dir
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        pageAnimator?.cancel()
        pageAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { pageT = it.animatedValue as Float }
            start()
        }
    }

    // --- Anordnung ---

    private class Placed(val row: Row, val top: Float, val bottom: Float)
    private class Laid(val rows: List<Placed>, val groups: List<RectF>, val texts: List<Triple<Block, Float, Float>>, val bottom: Float)

    /** Seite nach oben geschoben (px), wenn sie länger ist als der Platz unter der Titelzeile. */
    private var pageScroll = 0f
    private var downScroll = 0f
    /** Oberkante des Seiteninhalts, verschoben um [pageScroll]. */
    private val pageTop get() = contentTop - pageScroll
    private fun maxScroll(): Float {
        val laid = layout(page, contentTop)
        return max(0f, laid.bottom + dp(16f) - height)
    }

    private fun rowHeight(r: Row) = when (r) {
        is Wheel -> dp(160f)
        is DualWheel -> dp(130f)
        is Swatches -> (SpectrumPreset.ALL.size + swatchCols - 1) / swatchCols * swatchLineH + dp(8f)
        else -> rowH
    }

    private fun footerLines(text: String): List<String> {
        val maxW = right - left - 2 * pad
        val lines = mutableListOf<String>()
        var line = ""
        for (word in text.split(" ")) {
            val next = if (line.isEmpty()) word else "$line $word"
            if (smallPaint.measureText(next) > maxW && line.isNotEmpty()) { lines += line; line = word } else line = next
        }
        if (line.isNotEmpty()) lines += line
        return lines
    }

    private fun layout(p: Page, top: Float): Laid {
        var y = top
        val rows = mutableListOf<Placed>()
        val groups = mutableListOf<RectF>()
        val texts = mutableListOf<Triple<Block, Float, Float>>()
        for (b in p.blocks()) when (b) {
            is Header -> { texts += Triple(b, y, y + headerH); y += headerH }
            is Footer -> { val h = footerLines(b.text).size * dp(14f) + dp(6f); texts += Triple(b, y, y + h); y += h }
            is Gap -> y += b.h
            is Preview -> { texts += Triple(b, y + dp(8f), y + dp(52f)); y += dp(60f) }
            is Group -> {
                val gTop = y
                for (r in b.rows) { val h = rowHeight(r); rows += Placed(r, y, y + h); y += h }
                groups += RectF(left, gTop, right, y)
            }
        }
        return Laid(rows, groups, texts, y)
    }

    // --- Zeichnen ---

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Shader um den Ursprung bauen, beim Zeichnen wird verschoben und skaliert
        wheelPaint.shader = ComposeShader(
            SweepGradient(0f, 0f, hues, null),
            RadialGradient(0f, 0f, wheelRadius, Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP),
            PorterDuff.Mode.SRC_OVER,
        )
    }

    override fun onDraw(canvas: Canvas) {
        val top = panelTop
        if (progress > 0f) canvas.drawRoundRect(0f, top, width.toFloat(), height + dp(24f), dp(24f), dp(24f), panelPaint)
        // Griff
        pillPaint.alpha = if (dragging) 230 else 140
        val pw = dp(22f)
        val py = top + grabHeight / 2
        canvas.drawRoundRect(cx - pw, py - dp(2.5f), cx + pw, py + dp(2.5f), dp(2.5f), dp(2.5f), pillPaint)
        if (progress <= 0f) return

        canvas.save()
        canvas.clipRect(0f, top, width.toFloat(), height.toFloat())
        // Schnellwahl bis zur halben Höhe, darüber blenden die Einstellungen über
        val f = ((progress - half) / (1f - half)).coerceIn(0f, 1f)
        val quickA = (1f - f * 2f).coerceIn(0f, 1f)
        val fullA = (f * 2f - 1f).coerceIn(0f, 1f)
        if (quickA > 0f) drawQuick(canvas, quickA)
        if (fullA > 0f) drawPage(canvas, fullA)
        canvas.restore()
    }

    // Schnellwahl

    private fun quickRect(i: Int): RectF {
        val gap = dp(10f)
        val w = (right - left - 2 * gap) / 3
        val x = left + i * (w + gap)
        val y = navTop + dp(8f)
        return RectF(x, y, x + w, y + dp(84f))
    }

    private fun drawQuick(canvas: Canvas, a: Float) {
        val items = listOf(
            Triple(R.drawable.ic_set_party, "Party", AppState.partyMode),
            Triple(R.drawable.ic_set_quiet, "Ruhe", AppState.quietMode),
            Triple(R.drawable.ic_set_power, "Beenden", false),
        )
        for ((i, item) in items.withIndex()) {
            val (ic, label, on) = item
            val r = quickRect(i)
            fillPaint.color = if (on) TEXT else groupPaint.color
            fillPaint.alpha = (255 * a).toInt()
            canvas.drawRoundRect(r, dp(14f), dp(14f), fillPaint)
            val fg = if (on) panelPaint.color else TEXT
            drawIcon(canvas, ic, r.centerX() - dp(13f), r.top + dp(16f), dp(26f), fg, a)
            textPaint.color = fg
            textPaint.alpha = (255 * a).toInt()
            textPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(label, r.centerX(), r.bottom - dp(16f), textPaint)
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.color = TEXT
        }
        smallPaint.alpha = (255 * a).toInt()
        smallPaint.textAlign = Paint.Align.CENTER
        canvas.drawText("Weiter hochziehen für alle Einstellungen", cx, quickRect(0).bottom + dp(20f), smallPaint)
        smallPaint.textAlign = Paint.Align.LEFT
    }

    // Seite

    private fun drawPage(canvas: Canvas, a0: Float) {
        val a = a0 * (0.3f + 0.7f * pageT)
        canvas.save()
        canvas.translate((1f - pageT) * dp(36f) * pageDir, 0f)
        drawNav(canvas, a)
        canvas.save()
        canvas.clipRect(0f, contentTop, width.toFloat(), height.toFloat())
        val laid = layout(page, pageTop)
        for (g in laid.groups) {
            groupPaint.alpha = (255 * a).toInt()
            canvas.drawRoundRect(g, groupR, groupR, groupPaint)
        }
        groupPaint.alpha = 255
        for ((b, t, btm) in laid.texts) drawText(canvas, b, t, btm, a)
        for ((i, p) in laid.rows.withIndex()) {
            // Trennlinie zur vorigen Zeile derselben Gruppe
            if (i > 0 && laid.rows[i - 1].bottom == p.top) {
                sepPaint.alpha = (255 * a).toInt()
                val inset = left + pad + (if ((p.row as? Link)?.icon != null || (p.row as? Toggle)?.icon != null) iconSize + dp(12f) else 0f)
                canvas.drawLine(inset, p.top, right, p.top, sepPaint)
            }
            drawRow(canvas, p, a)
        }
        canvas.restore()
        canvas.restore()
    }

    private fun drawNav(canvas: Canvas, a: Float) {
        val cy = navTop + navH / 2
        titlePaint.alpha = (255 * a).toInt()
        canvas.drawText(page.title, cx, baseline(titlePaint, cy), titlePaint)
        if (stack.size > 1) {
            val x = left + dp(2f)
            linePaint.color = TEXT
            linePaint.alpha = (200 * a).toInt()
            val path = Path().apply {
                moveTo(x + dp(7f), cy - dp(7f)); lineTo(x, cy); lineTo(x + dp(7f), cy + dp(7f))
            }
            canvas.drawPath(path, linePaint)
            textPaint.color = Color.rgb(207, 207, 207)
            textPaint.alpha = (255 * a).toInt()
            canvas.drawText(stack[stack.size - 2].title.let { if (it.length > 14) "Zurück" else it }, x + dp(14f), baseline(textPaint, cy), textPaint)
            textPaint.color = TEXT
        }
    }

    private fun drawText(canvas: Canvas, b: Block, top: Float, bottom: Float, a: Float) {
        when (b) {
            is Header -> {
                smallPaint.alpha = (255 * a).toInt()
                canvas.drawText(b.text.uppercase(), left + pad, bottom - dp(6f), smallPaint)
            }
            is Footer -> {
                smallPaint.alpha = (255 * a).toInt()
                var y = top + dp(14f)
                for (line in footerLines(b.text)) { canvas.drawText(line, left + pad, y, smallPaint); y += dp(14f) }
            }
            is Preview -> {
                swatchPaint.shader = LinearGradient(left, 0f, right, 0f, b.colors, null, Shader.TileMode.CLAMP)
                swatchPaint.alpha = (255 * a).toInt()
                canvas.drawRoundRect(left, top, right, bottom, groupR, groupR, swatchPaint)
                swatchPaint.shader = null
            }
            else -> {}
        }
    }

    private fun drawRow(canvas: Canvas, p: Placed, a: Float) {
        val alpha = (255 * a).toInt()
        val cy = (p.top + p.bottom) / 2
        var x = left + pad
        fun label(text: String) {
            textPaint.alpha = alpha
            canvas.drawText(text, x, baseline(textPaint, cy), textPaint)
        }
        fun value(text: String, endX: Float, dot: IntArray? = null) {
            textPaint.color = SECONDARY
            textPaint.alpha = alpha
            textPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(text, endX, baseline(textPaint, cy), textPaint)
            if (dot != null) drawDot(canvas, endX - textPaint.measureText(text) - dp(12f), cy, dp(7f), dot, alpha)
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.color = TEXT
        }
        fun withIcon(id: Int?) {
            if (id == null) return
            drawIcon(canvas, id, x, cy - iconSize / 2, iconSize, TEXT, a)
            x += iconSize + dp(12f)
        }
        when (val r = p.row) {
            is Link -> {
                withIcon(r.icon)
                label(r.label)
                drawChevron(canvas, right - pad, cy, a)
                if (r.value.isNotEmpty() || r.dot != null) value(r.value, right - pad - dp(16f), r.dot)
            }
            is Toggle -> {
                withIcon(r.icon)
                label(r.label)
                drawSwitch(canvas, right - pad - switchW, cy, r.get(), a)
            }
            is Choice -> {
                if (r.dot != null) { drawDot(canvas, x + dp(7f), cy, dp(7f), r.dot, alpha); x += dp(24f) }
                label(r.label)
                if (r.selected) drawCheck(canvas, right - pad, cy, a)
            }
            is Button -> {
                textPaint.color = r.color
                label(r.label)
                textPaint.color = TEXT
            }
            is Info -> {
                label(r.label)
                value(r.value, right - pad)
            }
            is Slider -> drawSlider(canvas, r, cy, a)
            is Wheel -> drawWheel(canvas, cx, cy, dp(68f), r.get(), alpha)
            is DualWheel -> {
                val wy = p.top + dp(54f)
                for (rightSide in listOf(false, true)) {
                    val wx = dualWheelX(rightSide)
                    drawWheel(canvas, wx, wy, DUAL_R * density, if (rightSide) r.right() else r.left(), alpha)
                    smallPaint.alpha = alpha
                    smallPaint.textAlign = Paint.Align.CENTER
                    canvas.drawText(if (rightSide) r.labelRight else r.labelLeft, wx, wy + DUAL_R * density + dp(18f), smallPaint)
                    smallPaint.textAlign = Paint.Align.LEFT
                }
            }
            is Swatches -> drawSwatches(canvas, r, p.top, a)
        }
    }

    private fun baseline(paint: Paint, cy: Float) = cy - (paint.descent() + paint.ascent()) / 2

    private fun drawIcon(canvas: Canvas, id: Int, x: Float, y: Float, size: Float, color: Int, a: Float) {
        val d = icon(id)
        d.setBounds(x.toInt(), y.toInt(), (x + size).toInt(), (y + size).toInt())
        d.setTint(color)
        d.alpha = (255 * a).toInt()
        d.draw(canvas)
    }

    private fun drawChevron(canvas: Canvas, x: Float, cy: Float, a: Float) {
        linePaint.color = Color.rgb(88, 88, 92)
        linePaint.alpha = (255 * a).toInt()
        canvas.drawPath(Path().apply { moveTo(x - dp(6f), cy - dp(6f)); lineTo(x, cy); lineTo(x - dp(6f), cy + dp(6f)) }, linePaint)
        linePaint.color = TEXT
    }

    private fun drawCheck(canvas: Canvas, x: Float, cy: Float, a: Float) {
        linePaint.alpha = (255 * a).toInt()
        canvas.drawPath(Path().apply {
            moveTo(x - dp(14f), cy); lineTo(x - dp(9f), cy + dp(5f)); lineTo(x, cy - dp(6f))
        }, linePaint)
    }

    private fun drawSwitch(canvas: Canvas, x: Float, cy: Float, on: Boolean, a: Float) {
        val r = switchH / 2
        fillPaint.color = if (on) TEXT else Color.rgb(58, 58, 61)
        fillPaint.alpha = (255 * a).toInt()
        canvas.drawRoundRect(x, cy - r, x + switchW, cy + r, r, r, fillPaint)
        fillPaint.color = if (on) panelPaint.color else SECONDARY
        fillPaint.alpha = (255 * a).toInt()
        canvas.drawCircle(if (on) x + switchW - r else x + r, cy, r - dp(2.5f), fillPaint)
    }

    private fun drawDot(canvas: Canvas, x: Float, cy: Float, r: Float, colors: IntArray, alpha: Int) {
        if (colors.size == 1) { swatchPaint.color = colors[0] }
        else swatchPaint.shader = LinearGradient(x - r, cy + r, x + r, cy - r, colors, null, Shader.TileMode.CLAMP)
        swatchPaint.alpha = alpha
        canvas.drawCircle(x, cy, r, swatchPaint)
        swatchPaint.shader = null
    }

    private fun sliderTrack() = (left + pad + dp(92f)) to (right - pad - dp(4f))

    private fun drawSlider(canvas: Canvas, s: Slider, cy: Float, a: Float) {
        textPaint.alpha = (255 * a).toInt()
        canvas.drawText(s.label, left + pad, baseline(textPaint, cy), textPaint)
        val (l, r) = sliderTrack()
        val t = s.get()
        val th = dp(2f)
        val tx = l + (r - l) * t
        fillPaint.color = TEXT
        fillPaint.alpha = (60 * a).toInt()
        canvas.drawRoundRect(l, cy - th, r, cy + th, th, th, fillPaint)
        // Standard-Markierung
        val dx = l + (r - l) * s.default
        fillPaint.alpha = (140 * a).toInt()
        canvas.drawRoundRect(dx - dp(1f), cy - dp(7f), dx + dp(1f), cy + dp(7f), dp(1f), dp(1f), fillPaint)
        fillPaint.alpha = (255 * a).toInt()
        canvas.drawRoundRect(l, cy - th, tx, cy + th, th, th, fillPaint)
        if (t > 0f) canvas.drawCircle(tx, cy, dp(10f), fillPaint)
        else {
            fillPaint.color = groupPaint.color
            canvas.drawCircle(tx, cy, dp(10f), fillPaint)
            linePaint.alpha = (255 * a).toInt()
            canvas.drawCircle(tx, cy, dp(9f), linePaint)
        }
    }

    /** Farbrad mit Markierung der gewählten Farbe ([selected] null = keine). */
    private fun drawWheel(canvas: Canvas, x: Float, y: Float, radius: Float, selected: Int?, alpha: Int) {
        wheelPaint.alpha = alpha
        canvas.save()
        canvas.translate(x, y)
        val s = radius / wheelRadius
        canvas.scale(s, s)
        canvas.drawCircle(0f, 0f, wheelRadius, wheelPaint)
        canvas.restore()
        if (selected == null) return
        val hsv = FloatArray(3).also { Color.colorToHSV(selected, it) }
        val angle = Math.toRadians(hsv[0].toDouble())
        val r = hsv[1] * radius
        val mx = x + (cos(angle) * r).toFloat()
        val my = y + (sin(angle) * r).toFloat()
        fillPaint.color = selected
        fillPaint.alpha = alpha
        canvas.drawCircle(mx, my, dp(9f), fillPaint)
        linePaint.alpha = alpha
        canvas.drawCircle(mx, my, dp(9f), linePaint)
    }

    private fun dualWheelX(rightSide: Boolean) = cx + (if (rightSide) 1 else -1) * dp(90f)

    private fun swatchCenter(i: Int, top: Float): Pair<Float, Float> {
        val w = (right - left) / swatchCols
        return (left + w * (i % swatchCols) + w / 2) to (top + dp(8f) + (i / swatchCols) * swatchLineH + dp(18f))
    }

    private fun drawSwatches(canvas: Canvas, s: Swatches, top: Float, a: Float) {
        val alpha = (255 * a).toInt()
        for (i in SpectrumPreset.ALL.indices) {
            val (x, y) = swatchCenter(i, top)
            drawDot(canvas, x, y, dp(15f), SpectrumPreset.previewColors(context, i), alpha)
            if (i == s.selected) {
                linePaint.alpha = alpha
                canvas.drawCircle(x, y, dp(19f), linePaint)
            }
            smallPaint.color = if (i == s.selected) TEXT else Color.rgb(207, 207, 207)
            smallPaint.alpha = alpha
            smallPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(SpectrumPreset.ALL[i].name, x, y + dp(30f), smallPaint)
            smallPaint.textAlign = Paint.Align.LEFT
            smallPaint.color = SECONDARY
        }
    }

    // --- Berührung ---

    /** *_PENDING: Finger auf Regler bzw. Farbrad, aber noch unklar, ob gewählt oder zugeklappt wird. */
    private enum class Mode { NONE, DRAG, SLIDER_PENDING, SLIDER, WHEEL_PENDING, WHEEL, OUTSIDE, SCROLL }
    private var mode = Mode.NONE
    private val dragging get() = mode == Mode.DRAG
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var downProgress = 0f
    private var moved = false
    private var velocity: VelocityTracker? = null
    /** Zeile unter dem Finger bei Regler/Farbrad, beim Doppel-Farbrad die Seite. */
    private var active: Placed? = null
    private var activeRight = false

    private fun onGrab(x: Float, y: Float) = abs(x - cx) < dp(100f) && y > panelTop - dp(8f) && y < panelTop + grabHeight + dp(4f)
    private val isOpen get() = progress == 1f
    private val isHalf get() = abs(progress - half) < 0.001f

    private fun rowAt(x: Float, y: Float): Placed? =
        if (x < left || x > right || y < contentTop) null else layout(page, pageTop).rows.firstOrNull { y >= it.top && y < it.bottom }

    /** Farbrad unter dem Finger: Zeile und (beim Doppel-Farbrad) Seite. */
    private fun wheelAt(x: Float, y: Float): Boolean {
        val p = rowAt(x, y) ?: return false
        return when (val r = p.row) {
            is Wheel -> hypot(x - cx, y - (p.top + p.bottom) / 2) < dp(76f)
            is DualWheel -> listOf(false, true).firstOrNull {
                hypot(x - dualWheelX(it), y - p.top - dp(54f)) < (DUAL_R + 8f) * density
            }?.let { activeRight = it; true } ?: false
            else -> false
        }.also { if (it) active = p }
    }

    private fun sliderAt(x: Float, y: Float): Boolean {
        val p = rowAt(x, y)?.takeIf { it.row is Slider } ?: return false
        val (l, _) = sliderTrack()
        if (x < l - dp(24f)) return false
        active = p
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (forwarding) {
            handOff?.dispatchTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) forwarding = false
            return true
        }
        val x = e.x
        val y = e.y
        when (e.actionMasked) {
            // Zweiter Finger: keine Schubladen-Geste – zurückfedern; war sie zu, übernimmt das Touchpad
            MotionEvent.ACTION_POINTER_DOWN -> if (mode != Mode.NONE) {
                velocity?.recycle()
                velocity = null
                mode = Mode.NONE
                active = null
                animateTo(downProgress)
                val target = handOff
                if (downProgress == 0f && target != null) {
                    forwarding = true
                    val down = MotionEvent.obtain(e.downTime, e.eventTime, MotionEvent.ACTION_DOWN, e.getX(0), e.getY(0), e.metaState)
                    target.dispatchTouchEvent(down)
                    down.recycle()
                    target.dispatchTouchEvent(e)
                }
            }
            MotionEvent.ACTION_DOWN -> {
                // Geschlossen: nur der Griff gehört der Schublade, der Rest dem Touchpad
                if (progress == 0f && !onGrab(x, y)) return false
                animator?.cancel()
                downX = x; downY = y
                downProgress = progress
                downScroll = pageScroll
                moved = false
                active = null
                velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                mode = when {
                    y < panelTop - dp(8f) -> Mode.OUTSIDE
                    isOpen && sliderAt(x, y) -> Mode.SLIDER_PENDING
                    isOpen && wheelAt(x, y) -> Mode.WHEEL_PENDING
                    else -> Mode.DRAG
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(e)
                if (abs(x - downX) > touchSlop || abs(y - downY) > touchSlop) moved = true
                // Erste Bewegung entscheidet: nach unten = zuklappen, sonst wählen
                if (moved && (mode == Mode.WHEEL_PENDING || mode == Mode.SLIDER_PENDING)) {
                    val closing = y - downY > abs(x - downX)
                    mode = when {
                        closing -> Mode.DRAG
                        mode == Mode.WHEEL_PENDING -> Mode.WHEEL.also { wheel(x, y, preview = true) }
                        else -> Mode.SLIDER
                    }
                }
                // Lange Seite: senkrecht im Inhalt scrollen; nach unten nur zuklappen, wenn schon ganz oben
                if (moved && mode == Mode.DRAG && isOpen && downY > contentTop && maxScroll() > 0f &&
                    abs(y - downY) > abs(x - downX) && (y < downY || pageScroll > 0f)) mode = Mode.SCROLL
                when (mode) {
                    Mode.SCROLL -> { pageScroll = (downScroll + downY - y).coerceIn(0f, maxScroll()); invalidate() }
                    Mode.DRAG -> if (moved) progress = (downProgress + (downY - y) / (panelHeight - grabHeight)).coerceIn(0f, 1f)
                    Mode.WHEEL -> wheel(x, y, preview = false)
                    Mode.SLIDER -> slide(x)
                    else -> {}
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val up = e.actionMasked == MotionEvent.ACTION_UP
                var vy = 0f
                velocity?.let {
                    it.addMovement(e)
                    it.computeCurrentVelocity(1000)
                    vy = it.yVelocity
                    it.recycle()
                }
                velocity = null
                val tap = !moved && up
                when (mode) {
                    Mode.OUTSIDE -> animateTo(0f)
                    Mode.SLIDER -> if (up) preview()
                    Mode.SLIDER_PENDING -> if (up) { slide(x); preview() }
                    Mode.WHEEL_PENDING -> if (up) wheel(x, y, preview = true)
                    Mode.DRAG -> when {
                        tap && onGrab(x, y) -> animateTo(when {
                            downProgress == 0f -> half
                            downProgress < 1f -> 1f
                            else -> 0f
                        })
                        tap && isOpen -> tapPage(x, y)
                        tap && isHalf -> tapQuick(x, y)
                        tap -> animateTo(downProgress)
                        else -> animateTo(snapTarget(vy))
                    }
                    else -> {}
                }
                mode = Mode.NONE
                active = null
                invalidate()
            }
        }
        return true
    }

    /** Nächste Raststufe (zu, halb, ganz); schneller Wisch geht eine Stufe weiter in seine Richtung. */
    private fun snapTarget(vy: Float): Float {
        val stops = listOf(0f, half, 1f)
        return when {
            vy < -dp(400f) -> stops.firstOrNull { it > progress + 0.01f } ?: 1f
            vy > dp(400f) -> stops.lastOrNull { it < progress - 0.01f } ?: 0f
            else -> stops.minBy { abs(it - progress) }
        }
    }

    private fun tapQuick(x: Float, y: Float) {
        val i = (0..2).firstOrNull { quickRect(it).contains(x, y) } ?: return
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        when (i) {
            0 -> { AppState.setParty(!AppState.partyMode); if (AppState.partyMode) ensureAudio() }
            1 -> AppState.setQuiet(!AppState.quietMode)
            2 -> { animateTo(0f); AppState.quitApp() }
        }
        invalidate()
    }

    private fun tapPage(x: Float, y: Float) {
        // Zurück: oben links in der Titelzeile
        if (stack.size > 1 && y >= navTop && y < navTop + navH && x < left + dp(140f)) return back()
        val p = rowAt(x, y) ?: return
        when (val r = p.row) {
            is Link -> { push(r.to()); return }
            is Toggle -> r.set(!r.get())
            is Choice -> r.pick()
            is Button -> r.action()
            is Swatches -> {
                val i = SpectrumPreset.ALL.indices.firstOrNull { i ->
                    val (sx, sy) = swatchCenter(i, p.top)
                    abs(x - sx) < (right - left) / swatchCols / 2 && abs(y - sy - dp(8f)) < swatchLineH / 2
                } ?: return
                r.pick(i)
            }
            else -> return
        }
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        invalidate()
    }

    /** Vorschau nach einer Änderung: Farbstoß auf dem Touchpad bzw. Blitz der Sticks. */
    private fun preview() {
        val r = active?.row
        val sticks = (r as? Slider)?.sticks ?: (r as? DualWheel)?.sticks ?: false
        if (sticks) StickLights.preview() else onPick?.invoke()
    }

    private fun slide(x: Float) {
        val s = active?.row as? Slider ?: return
        val (l, r) = sliderTrack()
        val dx = l + (r - l) * s.default
        var t = ((x - l) / (r - l)).coerceIn(0f, 1f)
        // Rastet beim Standard ein
        if (abs(x - dx) < dp(8f)) t = s.default
        if (t == s.get()) return
        // Einrasten bei „aus“ und beim Standard spürbar machen
        if (t == 0f || t == s.default) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        s.set(t)
        invalidate()
    }

    private fun wheel(x: Float, y: Float, preview: Boolean) {
        val p = active ?: return
        val (wx, wy, radius) = when (p.row) {
            is DualWheel -> Triple(dualWheelX(activeRight), p.top + dp(54f), DUAL_R * density)
            else -> Triple(cx, (p.top + p.bottom) / 2, dp(68f))
        }
        val dx = x - wx
        val dy = y - wy
        var hue = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
        if (hue < 0) hue += 360f
        val sat = min(hypot(dx, dy) / radius, 1f)
        val color = if (sat < 0.06f) Color.WHITE else Color.HSVToColor(floatArrayOf(hue, sat, 1f))
        when (val r = p.row) {
            is Wheel -> r.set(color)
            is DualWheel -> if (activeRight) r.setRight(color) else r.setLeft(color)
            else -> {}
        }
        invalidate()
        if (preview) preview()
    }

    /** Takt kommt aus dem Visualizer; der braucht die Mikrofon-Berechtigung (liest nur die eigene Wiedergabe). */
    private fun ensureAudio() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            (context as? Activity)?.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO)
        }
        StickLights.preview()
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        // Zugeklappt: beim nächsten Öffnen wieder auf der Startseite
        if (target == 0f && stack.size > 1) { stack.retainAll { it === rootPage }; resetArmed = false }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = (300 * abs(target - progress)).toLong().coerceAtLeast(120)
            interpolator = DecelerateInterpolator()
            addUpdateListener { progress = it.animatedValue as Float }
            start()
        }
    }

    /** Party per Wisch, Zurücksetzen usw.: neu zeichnen. */
    private val modeListener: () -> Unit = { postInvalidate() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        AppState.addModeListener(modeListener)
    }

    override fun onDetachedFromWindow() {
        AppState.removeModeListener(modeListener)
        super.onDetachedFromWindow()
    }

    private companion object {
        const val REQUEST_AUDIO = 41
        const val DUAL_R = 44f
        val TEXT = Color.rgb(242, 242, 242)
        val SECONDARY = Color.rgb(142, 142, 147)
        val DANGER = Color.rgb(255, 105, 97)
        val DEFAULT_OWN_COLOR = Color.rgb(60, 140, 255)
    }
}
