package dev.steinhorst.thorplayer

import android.app.Activity
import android.app.ActivityOptions
import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout

class TopActivity : Activity(), TouchpadTarget {

    private val displayManager by lazy { getSystemService(DisplayManager::class.java) }
    private val player by lazy { RadioPlayer(this) }
    private lateinit var carousel: BoxCarousel
    private lateinit var grid: FavoritesGrid
    private lateinit var root: FrameLayout
    private lateinit var explorer: ExplorerView
    private lateinit var folderIcon: FolderIconView
    private lateinit var gridIcon: GridIconView
    private lateinit var controls: ControlsBar
    private lateinit var transport: TransportBar
    private lateinit var spectrum: SpectrumView
    /** „Flüssigkeit“ als Darstellung oben: liegt unter der (dann durchsichtigen) Visualisierung. */
    private lateinit var fluid: FluidView
    private lateinit var quickMenu: VizQuickMenu
    /** Langer Druck auf Visualisierung oder Uhr: Schnellmenü (Startpunkt des Fingers). */
    private var pressX = 0f
    private var pressY = 0f
    private val longPress = Runnable {
        if (spectrum.visibility == View.VISIBLE && !quickMenu.isOpen) quickMenu.open()
    }
    /** Karussell, Raster und Explorer; ausgeblendet, solange das Fluid läuft (es liegt hinter dem Fenster). */
    private lateinit var content: FrameLayout
    @Volatile private var fluidOn = false
    private val vizListener: () -> Unit = { updateFluid() }
    private val fluidTarget = object : StickLights.FluidTarget {
        override fun waves() = fluidOn
        override fun bass() = fluidOn && AppState.spectrumBassZoom
        override fun wave(left: Boolean, color: Int, power: Float, bass: Boolean, width: Float, punch: Float) =
            fluid.wave(left, if (left) 0.42f else 0.58f, color, power, bass, width, punch)
        override fun flow(left: Boolean, color: Int, amount: Float) = fluid.flow(left, if (left) 0.42f else 0.58f, color, amount)
        override fun levels(treble: Float) = fluid.levels(treble)
        override fun bassKick(power: Float, punch: Float) = fluid.bassKick(power, punch)
    }
    private lateinit var spectrumIcon: SpectrumIconView
    private lateinit var clockIcon: ClockIconView
    /** Die Visualisierung zeigt gerade die Uhr statt der Balken. */
    private var spectrumClock = false
    private lateinit var idleShade: IdleShade
    /** Visualisierung wurde vom Ruhezustand eingeblendet (nicht per Icon). */
    private var spectrumAuto = false
    private val idleListener: () -> Unit = {
        if (Idle.eqDue && spectrum.visibility != View.VISIBLE) {
            showSpectrum(true, AppState.quietMode)
            spectrumAuto = true
        } else if (!Idle.eqDue && spectrumAuto) {
            showSpectrum(false)
        }
    }
    private val displayLogListener by lazy { displayChangeListener { Log.i(TAG, "top: $it") } }

    /** Party-Modus zeigt die Visualisierung, Ruhe-Modus die Uhr (jeweils nur beim Umschalten). */
    private var lastParty = false
    private var lastQuiet = false
    private val modeListener: () -> Unit = {
        if (AppState.partyMode != lastParty) {
            lastParty = AppState.partyMode
            padVisualizer(lastParty)
        }
        if (AppState.quietMode != lastQuiet) {
            lastQuiet = AppState.quietMode
            if (lastQuiet) showSpectrum(true, clock = true)
            else if (spectrum.visibility == View.VISIBLE && spectrumClock) showSpectrum(false)
        }
    }
    private val quitListener: () -> Unit = { finishAndRemoveTask() }

    /** Explorer anstelle des Karussells ein-/ausblenden. */
    private val explorerListener: (Boolean) -> Unit = { open ->
        explorer.setFavoritesMode(AppState.explorerFavorites)
        if (open != (explorer.visibility == View.VISIBLE)) fade(explorer, open)
    }
    private val rootListener: (Uri?) -> Unit = { explorer.setRoot(it) }

    /** Favoriten-Grid über dem Karussell ein-/ausblenden. */
    private val gridListener: (Boolean) -> Unit = { open ->
        if (open) grid.reload()
        fade(grid, open)
    }

    private fun fade(view: View, show: Boolean) {
        view.animate().cancel()
        if (show) {
            view.alpha = 0f
            view.visibility = View.VISIBLE
            view.animate().alpha(1f).setDuration(200).start()
        } else {
            view.animate().alpha(0f).setDuration(200).withEndAction { view.visibility = View.GONE }.start()
            carousel.requestFocus()
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            Log.i(TAG, "top: display added $displayId")
            if (!isSwapped(true)) launchBottom()
        }
        override fun onDisplayRemoved(displayId: Int) = Log.i(TAG, "top: display removed $displayId").let {}
        override fun onDisplayChanged(displayId: Int) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "top: onCreate on display ${display?.displayId}")
        AppState.init(this)
        AppState.player = player
        StickLights.start(this, player)
        StickLights.onBass = { power, punch -> if (::spectrum.isInitialized) spectrum.bassKick(power, punch) }
        AppState.touchpadTarget = this
        AppState.keyHandler = ::handleKey
        AppState.revealPlaying = { explorer.revealPlaying() }
        val stations = loadStations(this)
        carousel = BoxCarousel(this, stations).apply { setBackgroundColor(Color.BLACK) }
        carousel.onTileTap = { player.toggle(it) }
        grid = FavoritesGrid(this, stations).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        grid.onSelect = { variant ->
            player.play(variant)
            AppState.setGridOpen(false)
            carousel.scrollTo(variant)
        }
        explorer = ExplorerView(this, player).apply {
            visibility = View.GONE
            setRoot(AppState.musicRoot)
        }
        player.listener = { variant, state ->
            carousel.setPlayback(variant, state)
            grid.setPlayback(variant, state)
            if (variant != null && variant != shownStation) { announced = null; spectrum.setSong(null) }
            shownStation = variant
        }
        player.trackListener = { track, state ->
            explorer.setPlaying(track?.uri, state)
            if (track != null && state == RadioPlayer.State.BUFFERING) AppState.rememberTrack(track.uri)
            if (track != null && state == RadioPlayer.State.BUFFERING) announceTrack(track)
        }
        player.streamTitleListener = { variant, title ->
            // "Interpret - Titel"; der Sendername allein ist kein Lied
            val song = !title.equals(variant.station, ignoreCase = true) && !title.equals(variant.name, ignoreCase = true)
            carousel.setStreamTitle(title.takeIf { song })
            spectrum.setSong(title.takeIf { song })
            if (song) {
                val parts = title.split(" - ", limit = 2)
                if (parts.size == 2) spectrum.showTitle(parts[1].trim(), parts[0].trim())
                else spectrum.showTitle(title, variant.station)
            }
        }
        player.onRadioStep = { delta -> carousel.step(delta)?.let(player::play) }
        player.visibleTracks = { explorer.visibleTracks() }
        transport = TransportBar(this)
        folderIcon = FolderIconView(this)
        gridIcon = GridIconView(this)
        controls = ControlsBar(this)
        // Solange Visualisierung/Uhr zu sehen ist, kommt keine Berührung bei Karussell/Explorer darunter an
        spectrum = SpectrumView(this).apply { visibility = View.GONE; setOnTouchListener { _, _ -> true } }
        spectrumIcon = SpectrumIconView(this).apply { setOnClickListener { toggleSpectrum(clock = false) } }
        clockIcon = ClockIconView(this).apply { setOnClickListener { toggleSpectrum(clock = true) } }
        fluid = FluidView(this).apply { visibility = View.GONE }
        content = FrameLayout(this).apply {
            addView(carousel, FrameLayout.LayoutParams(-1, -1))
            addView(grid, FrameLayout.LayoutParams(-1, -1))
            addView(explorer, FrameLayout.LayoutParams(-1, -1))
        }
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(fluid, FrameLayout.LayoutParams(-1, -1))
            addView(content, FrameLayout.LayoutParams(-1, -1))
            addView(spectrum, FrameLayout.LayoutParams(-1, -1))
        }
        quickMenu = VizQuickMenu(this, bottom = false).apply {
            // Von der Uhr auf die gewählte Darstellung wechseln
            onStylePicked = { if (spectrum.visibility == View.VISIBLE && spectrumClock) toggleSpectrum(clock = false) }
        }
        root.addView(quickMenu, FrameLayout.LayoutParams(-1, -1))
        StickLights.fluids += fluidTarget
        AppState.addVizListener(vizListener)
        setContentView(root)
        // Die Visualisierung füllt root; ihre Lage braucht StickLights auch, solange sie ausgeblendet ist
        root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            SpectrumPreset.measure(v.width, v.height, resources.displayMetrics.density)
        }
        applyLayout()
        idleShade = IdleShade(this, root)
        Idle.eqAvailable = {
            !isSwapped(true) && (spectrum.visibility != View.VISIBLE || spectrumAuto) && (AppState.quietMode ||
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        }
        Idle.addListener(idleListener)
        lastParty = AppState.partyMode
        lastQuiet = AppState.quietMode
        AppState.addModeListener(modeListener)
        AppState.addQuitListener(quitListener)
        displayManager.registerDisplayListener(displayLogListener, null)
        AppState.addExplorerListener(explorerListener)
        AppState.addRootListener(rootListener)
        AppState.restoreExplorer()
        restoreLastTrack()
        AppState.addGridListener(gridListener)
        goFullscreen()
        displayManager.registerDisplayListener(displayListener, null)
        if (savedInstanceState == null) {
            // Wie bei Back Button Hero: beim Start still nach Updates sehen und per Benachrichtigung melden
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            }
            AppUpdate.checkInBackground(this)
        }
    }

    override fun onResume() {
        super.onResume()
        Log.i(TAG, "top: onResume ${screenInfo()}")
        idleShade.resume()
        fluid.onResume()
        if (!isSwapped(true)) launchBottom()
    }

    override fun onPause() {
        super.onPause()
        player.saveResume()
        showSpectrum(false)
        quickMenu.close()
        fluid.onPause()
        Log.i(TAG, "top: onPause")
    }

    override fun onDestroy() {
        displayManager.unregisterDisplayListener(displayListener)
        displayManager.unregisterDisplayListener(displayLogListener)
        Idle.removeListener(idleListener)
        AppState.removeModeListener(modeListener)
        AppState.removeQuitListener(quitListener)
        Idle.eqAvailable = { false }
        AppState.setSpectrumVisible(false)
        AppState.setVizSession(0)
        StickLights.fluids -= fluidTarget
        AppState.removeVizListener(vizListener)
        idleShade.release()
        AppState.removeGridListener(gridListener)
        AppState.removeExplorerListener(explorerListener)
        AppState.removeRootListener(rootListener)
        AppState.setGridOpen(false)
        StickLights.onBass = null
        StickLights.stop()
        player.release()
        AppState.player = null
        if (AppState.touchpadTarget === this) AppState.touchpadTarget = null
        AppState.keyHandler = null
        AppState.revealPlaying = null
        Log.i(TAG, "top: onDestroy")
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val swapped = isSwapped(true)
        Log.i(TAG, "top: config changed -> ${screenInfo()} swapped=$swapped")
        applyLayout()
        // Zurückgetauscht: Steuerung wieder auf den zweiten Bildschirm
        if (!swapped) launchBottom()
    }

    /**
     * Getauscht: Ein-Bildschirm-Modus, Grid-Icon und Steuerleiste kommen mit aufs Karussell
     * (die BottomActivity beendet sich selbst). Sonst liegen beide auf dem zweiten Bildschirm.
     */
    private fun applyLayout() {
        val combined = isSwapped(true)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        if (combined && gridIcon.parent == null) {
            root.addView(folderIcon, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(12); marginEnd = dp(20)
            })
            root.addView(gridIcon, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.TOP or Gravity.START).apply {
                topMargin = dp(12); marginStart = dp(20)
            })
            root.addView(transport, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(64), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(12)
            })
            root.addView(controls, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(96), Gravity.BOTTOM).apply {
                bottomMargin = dp(12)
            })
        } else if (!combined && gridIcon.parent != null) {
            root.removeView(folderIcon)
            root.removeView(gridIcon)
            root.removeView(transport)
            root.removeView(controls)
        }
        // Spektrum-Analyzer nur im Zwei-Bildschirm-Modus: Icon oben rechts (wo sonst das Ordner-Icon sitzt),
        // auf einer Linie mit der Kopfzeile des Explorers; deren Pfad endet vor dem Icon
        if (combined) {
            showSpectrum(false)
            root.removeView(spectrumIcon)
            root.removeView(clockIcon)
        } else if (spectrumIcon.parent == null) {
            root.addView(spectrumIcon, FrameLayout.LayoutParams(dp(64), dp(48), Gravity.TOP or Gravity.END).apply {
                marginEnd = dp(20)
            })
            // Uhr links daneben
            root.addView(clockIcon, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
                marginEnd = dp(84)
            })
        }
        explorer.setHeaderEndInset(if (combined) 0 else dp(112))
        // Sendername/Liedtitel ober- und unterhalb des Karussells, in der kombinierten Ansicht zwischen Icons und Steuerleiste
        carousel.insetTop = dp(if (combined) 88 else 0).toFloat()
        carousel.insetBottom = dp(if (combined) 120 else 0).toFloat()
        // Fokus-Markierung nur, wenn das Touchpad unten existiert
        explorer.focusByDefault = !combined
        grid.focusByDefault = !combined
        // Grid und Explorer lassen im kombinierten Modus Platz für Icons und Steuerleiste
        for (panel in listOf(grid, explorer)) {
            panel.layoutParams = (panel.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = if (combined) dp(88) else 0
                bottomMargin = if (combined) dp(120) else 0
            }
        }
        AppState.lastSwapped = combined
        Log.i(TAG, "top: layout ${if (combined) "combined (single screen)" else "dual screen"}")
    }

    /** Neuer lokaler Titel: Tags im Hintergrund lesen und in der Visualisierung einblenden (Dateiname als Rückfall). */
    private var announced: Uri? = null
    /** Sender, für den die Liedzeile zuletzt galt (Zustandswechsel desselben Senders löschen sie nicht). */
    private var shownStation: Variant? = null
    /** Titel/Interpret des laufenden lokalen Titels (aus den Tags). */
    private var nowPlaying: Pair<Uri, Pair<String, String?>>? = null

    private fun announceTrack(track: MusicEntry) {
        if (track.uri == announced) return
        announced = track.uri
        Thread {
            val (title, artist) = MusicLibrary.tags(this, track.uri)
            runOnUiThread {
                if (player.currentTrack?.uri == track.uri) {
                    val shown = title ?: displayName(track.name)
                    nowPlaying = track.uri to (shown to artist)
                    spectrum.showTitle(shown, artist)
                    spectrum.setSong(artist?.takeIf { it.isNotBlank() }?.let { "$it - $shown" } ?: shown)
                }
            }
        }.start()
    }

    /** Dateiname ohne Endung und ohne angehängte Video-ID wie " [qIlr0VvuRiM]". */
    private fun displayName(file: String) = file.substringBeforeLast('.').replace(Regex("""\s*\[[A-Za-z0-9_-]{11}]$"""), "")

    /** Icon: dieselbe Ansicht schließen, sonst Balken bzw. Uhr zeigen (auch umschalten). */
    private fun toggleSpectrum(clock: Boolean) {
        if (spectrum.visibility == View.VISIBLE && spectrumClock == clock) return showSpectrum(false)
        // Der Visualizer braucht die Mikrofon-Berechtigung, liest aber nur die eigene Wiedergabe
        if (clock || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) showSpectrum(true, clock)
        else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_SPECTRUM)
    }

    /** Fluid oben zeigen, solange die Visualisierung (nicht die Uhr) mit „Flüssigkeit“ läuft. */
    private fun updateFluid() {
        val on = AppState.vizSession != 0 && AppState.vizTopStyle == VizStyle.FLUID && !AppState.quietMode
        if (on == fluidOn) return
        Log.i(TAG, "top: fluid ${if (on) "on" else "off"}")
        fluidOn = on
        if (on) {
            fluid.clear()
            fluid.visibility = View.VISIBLE
            content.visibility = View.INVISIBLE
        } else {
            fluid.visibility = View.GONE
            content.visibility = View.VISIBLE
        }
    }

    private fun showSpectrum(show: Boolean, clock: Boolean = false) {
        val visible = spectrum.visibility == View.VISIBLE
        if (!show && !visible) return
        if (show && visible && clock == spectrumClock) return
        Log.i(TAG, "top: ${if (clock) "clock" else "spectrum"} ${if (show) "on" else "off"}")
        spectrumIcon.active = show && !clock
        clockIcon.active = show && clock
        if (!show) { spectrumAuto = false; quickMenu.close() }
        spectrum.stop()
        if (show) {
            spectrumClock = clock
            spectrum.start(player.audioSessionId, clock)
        }
        if (show != visible) fade(spectrum, show)
        AppState.setSpectrumVisible(show)
        AppState.setVizSession(if (show && !clock) player.audioSessionId else 0)
        updateFluid()
        // Icons bleiben erst stehen und verschwinden nach ein paar Sekunden; ein Tipp holt sie zurück
        root.removeCallbacks(hideOverlayIcons)
        showOverlayIcons(true)
        if (show) root.postDelayed(hideOverlayIcons, OVERLAY_ICONS_MS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_SPECTRUM && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) showSpectrum(true)
    }

    /** Zuletzt gespielten lokalen Titel pausiert bereitstellen, Warteschlange = sein Ordner bzw. die Lieblingstitel. */
    private fun restoreLastTrack() {
        val (track, pos) = AppState.loadResume() ?: return
        val tree = AppState.musicRoot ?: return
        Thread {
            val queue = if (AppState.resumeFromFavorites) AppState.trackFavorites()
                else MusicLibrary.list(this, tree, track.docId.substringBeforeLast('/')).filter { !it.isDir }
            runOnUiThread {
                if (player.current == null && player.currentTrack == null) player.restoreLocal(track, queue, pos)
            }
        }.start()
    }

    // --- Touchpad (unterer Bildschirm): steuert Explorer bzw. Karussell ---

    private val padExplorer get() = AppState.explorerOpen
    /** Während die Visualisierung sichtbar ist, scrollt das Touchpad nichts darunter. */
    private val padEq get() = spectrum.visibility == View.VISIBLE
    private val padGrid get() = AppState.gridOpen

    // Ein Finger: Karussell/Grid in alle Richtungen; im Explorer ohne Wirkung (dort zwei Finger)
    override fun padDragStart(horizontal: Boolean) = when {
        padEq || padExplorer -> Unit
        padGrid -> grid.focusDragStart()
        else -> carousel.extDragStart(horizontal)
    }

    override fun padDrag(dx: Float, dy: Float) = when {
        padEq || padExplorer -> Unit
        padGrid -> grid.focusDrag(dx, dy)
        else -> carousel.extDrag(dx, dy)
    }

    override fun padRelease(vx: Float, vy: Float) = when {
        padEq || padExplorer || padGrid -> Unit
        else -> carousel.extRelease(vx, vy)
    }

    // Zwei Finger hoch/runter: überall vertikal scrollen
    override fun padScrollStart() = when {
        padEq -> Unit
        padExplorer -> explorer.focusDragStart()
        padGrid -> grid.focusDragStart()
        else -> carousel.extDragStart(horizontal = false)
    }

    override fun padScroll(dy: Float) = when {
        padEq -> Unit
        padExplorer -> explorer.focusDrag(dy)
        padGrid -> grid.focusDrag(0f, dy)
        else -> carousel.extDrag(0f, dy)
    }

    override fun padScrollRelease(vy: Float) = when {
        padEq -> Unit
        padExplorer -> explorer.focusRelease(vy)
        padGrid -> Unit
        else -> carousel.extRelease(0f, vy)
    }

    override fun padTap() = when {
        // Visualisierung/Uhr: Tippen = Abspielen/Pause, mit Symbol in der Mitte
        padEq -> {
            player.playPause()
            spectrum.flash(if (player.isActive) SpectrumView.Flash.PLAY else SpectrumView.Flash.PAUSE)
        }
        padExplorer -> explorer.tapFocused()
        padGrid -> grid.activateFocused()
        else -> carousel.extTap()
    }

    override fun padSkip(forward: Boolean): Boolean {
        // Doppeltipp auf einem markierten Ordner öffnet ihn, auf einem anderen als dem
        // laufenden Titel/Sender spielt er diesen (statt in der alten Liste weiterzuspringen)
        if (padOpenFocused()) return false
        val p = player
        Log.i(TAG, "top: touchpad skip ${if (forward) "next" else "previous"}")
        if (forward) p.next() else p.previous()
        if (padEq) spectrum.flash(if (forward) SpectrumView.Flash.NEXT else SpectrumView.Flash.PREVIOUS)
        return true
    }

    /**
     * Gamepad (beide Bildschirme): Steuerkreuz navigiert, A öffnet/spielt, B zurück, X Shuffle,
     * Y Repeat, L1/R1 voriger/nächster Titel, L2/R2 leiser/lauter, Start Play/Pause,
     * Select Radio <-> Dateien. Gibt true zurück, wenn die Taste behandelt wurde.
     */
    private fun handleKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        val handled = when (code) {
            KeyEvent.KEYCODE_BUTTON_X -> { if (down && localModes()) player.toggleShuffle(); true }
            KeyEvent.KEYCODE_BUTTON_Y -> { if (down && localModes()) player.toggleRepeat(); true }
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1 -> { shoulder(event); true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (down) player.previous(); true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { if (down) player.next(); true }
            // Im Explorer: zum vorigen/nächsten Anfangsbuchstaben, sonst Lautstärke
            KeyEvent.KEYCODE_BUTTON_L2 -> { if (down) { if (padExplorer) explorer.jumpLetter(-1) else AppState.setVolume(AppState.volume - 5) }; true }
            KeyEvent.KEYCODE_BUTTON_R2 -> { if (down) { if (padExplorer) explorer.jumpLetter(1) else AppState.setVolume(AppState.volume + 5) }; true }
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                // Noch nichts gelaufen und Explorer offen: markierten Titel spielen statt Radio
                if (down) {
                    if (player.current == null && player.currentTrack == null && padExplorer) explorer.activateFocused()
                    else player.playPause()
                }
                true
            }
            KeyEvent.KEYCODE_BUTTON_SELECT -> { if (down) AppState.setExplorerOpen(!AppState.explorerOpen); true }
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> {
                // Nur wenn es etwas zu schließen gibt; sonst Standardverhalten
                if (!padExplorer && !padGrid) false
                else { if (down) goBack(); true }
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> { horizontalKey(event); true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_A -> {
                if (down) navigate(code, event)
                true
            }
            else -> false
        }
        if (handled && down) Log.i(TAG, "top: key ${keyName(code)}")
        return handled
    }

    private fun localModes() = player.isLocal || AppState.explorerOpen

    /**
     * Steuerkreuz/Analogstick links/rechts: kurz tippen = navigieren (beim Loslassen),
     * halten = laufenden Titel spulen. Erst kurz warten, ob nur getippt wird.
     */
    private var dpadDir = 0
    private var dpadSeeking = false
    private val dpadHold = Runnable { dpadSeeking = explorer.holdSeekStart(dpadDir) }

    private fun horizontalKey(event: KeyEvent) {
        val dir = if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
        Log.d(TAG, "top: dpad ${if (event.action == KeyEvent.ACTION_DOWN) "down" else "up"} repeat=${event.repeatCount}")
        when {
            event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 -> {
                dpadDir = dir
                dpadSeeking = false
                root.removeCallbacks(dpadHold)
                root.postDelayed(dpadHold, 350)
            }
            event.action == KeyEvent.ACTION_UP -> {
                root.removeCallbacks(dpadHold)
                if (dpadSeeking) explorer.holdSeekEnd() else navigate(event.keyCode, event)
                dpadSeeking = false
            }
        }
    }

    /** L1/R1: kurz = voriger/nächster Titel (beim Loslassen); im Explorer halten = Schnelldurchlauf. */
    private var shoulderFast = false

    private fun shoulder(event: KeyEvent) {
        val dir = if (event.keyCode == KeyEvent.KEYCODE_BUTTON_L1) -1 else 1
        when {
            event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 -> shoulderFast = false
            event.action == KeyEvent.ACTION_DOWN -> if (padExplorer && !shoulderFast) {
                // Taste wird gehalten (Auto-Repeat)
                shoulderFast = true
                explorer.fastScrollStart(dir)
            }
            event.action == KeyEvent.ACTION_UP -> {
                if (shoulderFast) explorer.fastScrollEnd()
                else if (dir < 0) player.previous() else player.next()
                shoulderFast = false
            }
        }
    }

    private fun navigate(code: Int, event: KeyEvent) {
        when {
            padExplorer -> when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> explorer.focusStep(-1)
                KeyEvent.KEYCODE_DPAD_DOWN -> explorer.focusStep(1)
                KeyEvent.KEYCODE_DPAD_LEFT -> explorer.up()
                KeyEvent.KEYCODE_DPAD_RIGHT -> explorer.openFocused()
                else -> explorer.activateFocused()
            }
            padGrid -> when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> grid.focusMove(0, -1)
                KeyEvent.KEYCODE_DPAD_DOWN -> grid.focusMove(0, 1)
                KeyEvent.KEYCODE_DPAD_LEFT -> grid.focusMove(-1, 0)
                KeyEvent.KEYCODE_DPAD_RIGHT -> grid.focusMove(1, 0)
                else -> grid.activateFocused()
            }
            else -> carousel.onKeyDown(if (code == KeyEvent.KEYCODE_BUTTON_A) KeyEvent.KEYCODE_DPAD_CENTER else code, event)
        }
    }

    private fun goBack() {
        when {
            AppState.explorerOpen -> if (!explorer.up()) AppState.setExplorerOpen(false)
            AppState.gridOpen -> AppState.setGridOpen(false)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        idleShade.onInput()
        return handleKey(event) || super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        idleShade.onInput()
        trackLongPress(ev)
        val handled = super.dispatchTouchEvent(ev)
        // Erst nach dem Zustellen einblenden, damit derselbe Tipp kein Icon auslöst
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && spectrum.visibility == View.VISIBLE) {
            showOverlayIcons(true)
            root.removeCallbacks(hideOverlayIcons)
            root.postDelayed(hideOverlayIcons, OVERLAY_ICONS_MS)
        }
        return handled
    }

    private fun trackLongPress(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                root.removeCallbacks(longPress)
                if (spectrum.visibility == View.VISIBLE && !quickMenu.isOpen) {
                    pressX = ev.x; pressY = ev.y
                    root.postDelayed(longPress, LONG_PRESS_MS)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
                if (Math.abs(ev.x - pressX) > slop || Math.abs(ev.y - pressY) > slop) root.removeCallbacks(longPress)
            }
            else -> root.removeCallbacks(longPress)
        }
    }

    private val hideOverlayIcons = Runnable { if (spectrum.visibility == View.VISIBLE) showOverlayIcons(false) }

    /** Uhr-/EQ-Icon weich ein- bzw. ausblenden. */
    private fun showOverlayIcons(show: Boolean) {
        for (icon in listOf(spectrumIcon, clockIcon)) {
            icon.animate().cancel()
            if (show) {
                icon.visibility = View.VISIBLE
                icon.animate().alpha(1f).setDuration(200).start()
            } else {
                icon.animate().alpha(0f).setDuration(300).withEndAction { icon.visibility = View.GONE }.start()
            }
        }
    }

    // Spulen gilt immer dem laufenden lokalen Titel
    // Bei sichtbarer Visualisierung erscheint dort die Titelanzeige mit Fortschritt
    override fun padHoldStart(): Boolean {
        if (!explorer.externalScrubStart()) return false
        if (padEq) showScrub()
        return true
    }

    override fun padHoldMove(fraction: Float) {
        explorer.externalScrubMove(fraction)
        if (padEq) showScrub()
    }

    override fun padHoldEnd(commit: Boolean) {
        explorer.externalScrubEnd(commit)
        spectrum.scrubEnd()
    }

    private fun showScrub() {
        val track = player.currentTrack ?: return
        val (title, artist) = nowPlaying?.takeIf { it.first == track.uri }?.second ?: (displayName(track.name) to null)
        spectrum.showScrub(title, artist, explorer.scrubPositionMs, player.durationMs)
    }

    override fun padVisualizer(show: Boolean) {
        if (!show) return showSpectrum(false)
        // Balken zeigen (auch statt der Uhr); wie über das Icon, also nicht automatisch wieder ausblenden
        if (spectrum.visibility == View.VISIBLE && !spectrumClock) { spectrumAuto = false; return }
        toggleSpectrum(clock = false)
    }

    /**
     * Doppeltipp (Mitte oder außen) auf einem markierten Ordner öffnet ihn, auf einem anderen als dem
     * laufenden Titel/Sender spielt er diesen. In Visualisierung/Uhr ist die Liste nicht zu sehen: nichts.
     */
    private fun padOpenFocused(): Boolean {
        when {
            padEq -> return false
            padExplorer && explorer.focusedIsFolder() -> explorer.openFocused()
            padExplorer && explorer.focusedIsOtherTrack() -> explorer.activateFocused()
            padGrid && grid.focusedIsOther() -> grid.activateFocused()
            !padExplorer && !padGrid && !player.isLocal && carousel.centerIsOther() -> carousel.extTap()
            else -> return false
        }
        return true
    }

    override fun padStop() {
        if (padOpenFocused()) return
        Log.i(TAG, "top: touchpad stop")
        player.stop()
        if (padEq) spectrum.flash(SpectrumView.Flash.STOP)
    }

    override fun padEdgeEnabled() = padExplorer

    override fun padEdge(fromLeft: Boolean) {
        Log.i(TAG, "top: touchpad edge ${if (fromLeft) "left -> open" else "right -> up"}")
        if (fromLeft) explorer.openFocused() else explorer.up()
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        Log.i(TAG, "top: key down ${keyName(keyCode)}")
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (AppState.explorerOpen || AppState.gridOpen) goBack() else super.onBackPressed()
    }

    private fun secondaryDisplay(): Display? {
        val own = display?.displayId ?: Display.DEFAULT_DISPLAY
        return displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .firstOrNull { it.displayId != own }
            ?: displayManager.displays.firstOrNull { it.displayId != own }
    }

    private fun launchBottom() {
        val target = secondaryDisplay()
        if (target == null) {
            Log.w(TAG, "top: no secondary display found")
            return
        }
        Log.i(TAG, "top: launching bottom on display ${target.displayId} (${target.name})")
        val intent = Intent(this, BottomActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(target.displayId)
        try {
            startActivity(intent, options.toBundle())
        } catch (e: Exception) {
            Log.e(TAG, "top: failed to launch bottom", e)
        }
    }
}

private const val REQUEST_SPECTRUM = 43
private const val REQUEST_NOTIFICATIONS = 44
/** So lange bleiben die Icons über Uhr/EQ nach einem Tipp sichtbar. */
private const val OVERLAY_ICONS_MS = 5000L
/** So lange drücken, bis das Schnellmenü der Visualisierung aufgeht. */
private const val LONG_PRESS_MS = 600L
