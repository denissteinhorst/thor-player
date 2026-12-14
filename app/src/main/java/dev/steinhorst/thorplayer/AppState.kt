package dev.steinhorst.thorplayer

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log

/** Geteilter Zustand zwischen oberem und unterem Bildschirm (gleicher Prozess). */
object AppState {

    /** Der eine Player der App (gehört der TopActivity). */
    var player: RadioPlayer? = null

    /** Explorer zum Ordner des laufenden Titels führen (gesetzt von der TopActivity). */
    var revealPlaying: (() -> Unit)? = null

    /** Gamepad-Tasten, egal welcher Bildschirm fokussiert ist (die TopActivity). */
    var keyHandler: ((android.view.KeyEvent) -> Boolean)? = null

    /** Empfänger der Touchpad-Gesten vom unteren Bildschirm (die TopActivity). */
    var touchpadTarget: TouchpadTarget? = null

    // --- Favoriten-Grid offen/zu ---

    var gridOpen = false
        private set
    private val gridListeners = mutableListOf<(Boolean) -> Unit>()

    fun setGridOpen(open: Boolean) {
        if (open == gridOpen) return
        if (open) setExplorerOpen(false) // Grid und Explorer schließen sich gegenseitig
        gridOpen = open
        Log.i(TAG, "state: grid ${if (open) "open" else "closed"}")
        gridListeners.toList().forEach { it(open) }
    }

    fun addGridListener(l: (Boolean) -> Unit) { gridListeners += l }
    fun removeGridListener(l: (Boolean) -> Unit) { gridListeners -= l }

    // --- Musik-Explorer offen/zu und Wurzelverzeichnis ---

    var explorerOpen = false
        private set
    private val explorerListeners = mutableListOf<(Boolean) -> Unit>()

    fun setExplorerOpen(open: Boolean) {
        if (open == explorerOpen) return
        if (open) setGridOpen(false) else setExplorerFavorites(false)
        explorerOpen = open
        audioPrefs?.edit()?.putBoolean("explorer_open", open)?.apply()
        Log.i(TAG, "state: explorer ${if (open) "open" else "closed"}")
        explorerListeners.toList().forEach { it(open) }
    }

    /** Im Explorer: Liste der Lieblingstitel statt Dateiansicht. */
    var explorerFavorites = false
        private set

    fun setExplorerFavorites(show: Boolean) {
        if (show == explorerFavorites) return
        explorerFavorites = show
        audioPrefs?.edit()?.putBoolean("explorer_favorites", show)?.apply()
        Log.i(TAG, "state: explorer favorites $show")
        // Gleiche Listener: Icons und Explorer zeichnen sich neu
        explorerListeners.toList().forEach { it(explorerOpen) }
    }

    /** Zuletzt geöffneter Ordnerpfad im Explorer (siehe ExplorerView.savedPath). */
    var explorerPath: String?
        get() = audioPrefs?.getString("explorer_path", null)
        set(value) { audioPrefs?.edit()?.putString("explorer_path", value)?.apply() }

    /** Ordner (bzw. Lieblingstitel), aus dem zuletzt gespielt wurde, und der zuletzt gespielte Titel. */
    var playedPath: String?
        get() = audioPrefs?.getString("played_path", null)
        private set(value) { audioPrefs?.edit()?.putString("played_path", value)?.apply() }
    private val playedFavorites: Boolean get() = audioPrefs?.getBoolean("played_favorites", false) ?: false
    val lastTrackUri: Uri? get() = audioPrefs?.getString("last_track", null)?.let(Uri::parse)

    fun rememberPlayed(path: String, favorites: Boolean, track: Uri?) {
        audioPrefs?.edit()?.apply {
            putString("played_path", path)
            putBoolean("played_favorites", favorites)
            putString("last_track", track?.toString())
        }?.apply()
    }

    /** Fortsetzen nach Neustart: zuletzt gespielter lokaler Titel samt Position (bzw. "Radio lief zuletzt"). */
    fun saveResume(e: MusicEntry, positionMs: Int) {
        audioPrefs?.edit()
            ?.putString("resume_track", "${e.docId}\t${e.name}\t${e.uri}")
            ?.putInt("resume_pos", positionMs)
            ?.apply()
    }

    fun clearResume() {
        audioPrefs?.edit()?.remove("resume_track")?.remove("resume_pos")?.apply()
    }

    fun loadResume(): Pair<MusicEntry, Int>? {
        val parts = audioPrefs?.getString("resume_track", null)?.split("\t")?.takeIf { it.size == 3 } ?: return null
        return MusicEntry(parts[1], parts[0], false, Uri.parse(parts[2])) to (audioPrefs?.getInt("resume_pos", 0) ?: 0)
    }

    /** Wurde zuletzt aus den Lieblingstiteln gespielt? (für die Warteschlange beim Fortsetzen) */
    val resumeFromFavorites: Boolean get() = playedPath != null && playedFavorites

    fun rememberTrack(track: Uri) {
        audioPrefs?.edit()?.putString("last_track", track.toString())?.apply()
    }

    /** Stellt Datei- oder Radio-Modus vom letzten Mal wieder her; im Datei-Modus den zuletzt gespielten Ordner. */
    fun restoreExplorer() {
        if (audioPrefs?.getBoolean("explorer_open", false) == true && musicRoot != null) {
            setExplorerOpen(true)
            val favorites = if (playedPath != null) playedFavorites
                else audioPrefs?.getBoolean("explorer_favorites", false) == true
            if (favorites) setExplorerFavorites(true)
        }
    }

    /** Zuletzt aktiver Modus: Bildschirme getauscht (kombinierte Ansicht) oder nicht. */
    var lastSwapped: Boolean
        get() = audioPrefs?.getBoolean("swapped", false) ?: false
        set(value) { audioPrefs?.edit()?.putBoolean("swapped", value)?.apply() }

    /** Farbe des Flüssigkeits-Effekts: null = Regenbogen (zufällig wechselnd), sonst feste Farbe. */
    var fluidColor: Int?
        get() = audioPrefs?.takeIf { it.contains("fluid_color") }?.getInt("fluid_color", 0)
        set(value) {
            audioPrefs?.edit()?.apply { if (value == null) remove("fluid_color") else putInt("fluid_color", value) }?.apply()
        }

    /** Intensität des Flüssigkeits-Effekts (Slider-Stellung): 0 = aus, [DEFAULT_FLUID_INTENSITY] = normal, 1 = doppelt. */
    var fluidIntensity: Float
        get() = audioPrefs?.getFloat("fluid_level", DEFAULT_FLUID_INTENSITY) ?: DEFAULT_FLUID_INTENSITY
        set(value) { audioPrefs?.edit()?.putFloat("fluid_level", value)?.apply() }
    const val DEFAULT_FLUID_INTENSITY = 0.5f

    /** Farb-Preset des Spektrum-Analyzers (Index in [SpectrumPreset.ALL], gespeichert per Name). */
    var spectrumPreset: Int
        get() = audioPrefs?.getString("spectrum_preset_name", null)
            ?.let { name -> SpectrumPreset.ALL.indexOfFirst { it.name == name }.takeIf { it >= 0 } }
            ?: SpectrumPreset.DEFAULT
        set(value) { audioPrefs?.edit()?.putString("spectrum_preset_name", SpectrumPreset.ALL[value].name)?.apply() }

    // --- Stick-Beleuchtung im Takt der Musik (siehe [StickLights]) ---

    var stickLights: Boolean
        get() = audioPrefs?.getBoolean("stick_lights", false) ?: false
        set(value) { audioPrefs?.edit()?.putBoolean("stick_lights", value)?.apply() }
    /** Farben vom gewählten Visualisierungs-Preset übernehmen statt der eigenen. */
    var stickFollowEq: Boolean
        get() = audioPrefs?.getBoolean("stick_follow_eq", true) ?: true
        set(value) { audioPrefs?.edit()?.putBoolean("stick_follow_eq", value)?.apply() }
    /** Links die Tiefen (Bass), rechts die Höhen; sonst beide im Takt. */
    var stickSplit: Boolean
        get() = audioPrefs?.getBoolean("stick_split", true) ?: true
        set(value) { audioPrefs?.edit()?.putBoolean("stick_split", value)?.apply() }
    /** Bei jedem Ausschlag eine Welle vom jeweiligen Stick aus über das Touchpad schicken. */
    var stickTouchpad: Boolean
        get() = audioPrefs?.getBoolean("stick_touchpad", false) ?: false
        set(value) { audioPrefs?.edit()?.putBoolean("stick_touchpad", value)?.apply() }
    var stickColorLeft: Int
        get() = audioPrefs?.getInt("stick_color_left", 0xFF1E5AFF.toInt()) ?: 0xFF1E5AFF.toInt()
        set(value) { audioPrefs?.edit()?.putInt("stick_color_left", value)?.apply() }
    var stickColorRight: Int
        get() = audioPrefs?.getInt("stick_color_right", 0xFFFF2080.toInt()) ?: 0xFFFF2080.toInt()
        set(value) { audioPrefs?.edit()?.putInt("stick_color_right", value)?.apply() }
    /** 0 = aus, [DEFAULT_STICK_INTENSITY] = normal, 1 = kräftig. */
    var stickIntensity: Float
        get() = audioPrefs?.getFloat("stick_level", DEFAULT_STICK_INTENSITY) ?: DEFAULT_STICK_INTENSITY
        set(value) { audioPrefs?.edit()?.putFloat("stick_level", value)?.apply() }
    const val DEFAULT_STICK_INTENSITY = 0.5f

    // --- Ruhezustand (siehe [Idle]): Visualisierung automatisch zeigen, Bildschirme dimmen/ausschalten ---

    var eqAuto: Boolean
        get() = audioPrefs?.getBoolean("eq_auto", true) ?: true
        set(value) { audioPrefs?.edit()?.putBoolean("eq_auto", value)?.apply(); Idle.settingsChanged() }
    /** Sekunden ohne Bedienung bis zur Visualisierung. */
    var eqAutoDelay: Int
        get() = audioPrefs?.getInt("eq_auto_delay", 15) ?: 15
        set(value) { audioPrefs?.edit()?.putInt("eq_auto_delay", value)?.apply(); Idle.settingsChanged() }

    /** Oben mittig dauerhaft „Interpret - Titel“ in der Visualisierung zeigen. */
    var spectrumShowSong: Boolean
        get() = audioPrefs?.getBoolean("spectrum_show_song", true) ?: true
        set(value) { audioPrefs?.edit()?.putBoolean("spectrum_show_song", value)?.apply() }

    /** Visualisierung zoomt bei jedem Bass-Puls kurz heran. */
    var spectrumBassZoom: Boolean
        get() = audioPrefs?.getBoolean("spectrum_bass_zoom", true) ?: true
        set(value) { audioPrefs?.edit()?.putBoolean("spectrum_bass_zoom", value)?.apply() }

    /** Fluid unten zoomt bei jedem Bass-Puls kurz heran. */
    var fluidBassZoom: Boolean
        get() = audioPrefs?.getBoolean("fluid_bass_zoom", true) ?: true
        set(value) { audioPrefs?.edit()?.putBoolean("fluid_bass_zoom", value)?.apply() }

    /** Der untere Bildschirm reagiert auf die Musik (Wellen, Bass-Schlag bzw. [vizBottomStyle]); aus = er bleibt ruhig. */
    var vizBottom: Boolean
        get() = audioPrefs?.getBoolean("viz_bottom", true) ?: true
        set(value) { audioPrefs?.edit()?.putBoolean("viz_bottom", value)?.apply(); notifyViz() }

    /** Darstellung der Visualisierung oben. */
    var vizTopStyle: VizStyle
        get() = VizStyle.byName(audioPrefs?.getString("viz_top_style", null)) ?: VizStyle.BARS
        set(value) { audioPrefs?.edit()?.putString("viz_top_style", value.name)?.apply(); notifyViz() }
    /** Darstellung unten, solange oben die Visualisierung läuft; null = wie [VizStyle.FLUID]. */
    var vizBottomStyle: VizStyle?
        get() = VizStyle.byName(audioPrefs?.getString("viz_bottom_style", null))
        set(value) { audioPrefs?.edit()?.putString("viz_bottom_style", value?.name)?.apply(); notifyViz() }

    /** Audio-Session der laufenden Visualisierung oben (0 = keine, auch bei der Uhr); der untere Bildschirm folgt ihr. */
    var vizSession = 0
        private set
    fun setVizSession(session: Int) {
        if (vizSession == session) return
        vizSession = session
        notifyViz()
    }
    private val vizListeners = mutableListOf<() -> Unit>()
    fun addVizListener(l: () -> Unit) { vizListeners += l }
    fun removeVizListener(l: () -> Unit) { vizListeners -= l }
    private fun notifyViz() = vizListeners.toList().forEach { it() }

    /** Eigenes Farbprofil der Visualisierung: Farbe links und rechts (die Sticks übernehmen sie). */
    var customLeft: Int
        get() = audioPrefs?.getInt("custom_left", 0xFF00E5FF.toInt()) ?: 0xFF00E5FF.toInt()
        set(value) { audioPrefs?.edit()?.putInt("custom_left", value)?.apply() }
    var customRight: Int
        get() = audioPrefs?.getInt("custom_right", 0xFFFF3080.toInt()) ?: 0xFFFF3080.toInt()
        set(value) { audioPrefs?.edit()?.putInt("custom_right", value)?.apply() }

    // --- Unterer Bildschirm: Icons und Steuerleiste ---

    /** Icons und Steuerleiste unten nicht ausblenden, wenn oben die Visualisierung läuft. */
    var iconsAlways: Boolean
        get() = audioPrefs?.getBoolean("icons_always", false) ?: false
        set(value) { audioPrefs?.edit()?.putBoolean("icons_always", value)?.apply(); notifyMode() }
    /** … auch nicht im Party-Modus. */
    var iconsAlwaysParty: Boolean
        get() = audioPrefs?.getBoolean("icons_always_party", false) ?: false
        set(value) { audioPrefs?.edit()?.putBoolean("icons_always_party", value)?.apply(); notifyMode() }

    // --- Party- und Ruhe-Modus (schließen sich gegenseitig aus) ---

    /** Party-Modus: alle Effekte an. Der Drei-Finger-Wisch schaltet nur ihn (hoch = an, runter = aus). */
    val partyMode: Boolean get() = audioPrefs?.getBoolean("party_mode", false) ?: false

    fun setParty(on: Boolean) {
        if (on && quietMode) setQuiet(false)
        audioPrefs?.edit()?.putBoolean("party_mode", on)?.apply()
        spectrumBassZoom = on
        stickTouchpad = on
        fluidBassZoom = on
        stickLights = on
        Log.i(TAG, "state: party ${if (on) "on" else "off"}")
        notifyMode()
    }

    /** Ruhe-Modus: Uhr oben, eigenes Farbprofil, unten ruhig, früher dimmen. Der Wisch schaltet ihn nie. */
    val quietMode: Boolean get() = audioPrefs?.getBoolean("quiet_mode", false) ?: false

    fun setQuiet(on: Boolean) {
        if (on && partyMode) setParty(false)
        audioPrefs?.edit()?.putBoolean("quiet_mode", on)?.apply()
        Log.i(TAG, "state: quiet ${if (on) "on" else "off"}")
        Idle.settingsChanged()
        notifyMode()
    }

    /** Farbprofil im Ruhe-Modus (ab Werk „Nacht“, rot). */
    var quietPreset: Int
        get() = audioPrefs?.getString("quiet_preset_name", null)
            ?.let { name -> SpectrumPreset.ALL.indexOfFirst { it.name == name }.takeIf { it >= 0 } }
            ?: SpectrumPreset.NIGHT
        set(value) { audioPrefs?.edit()?.putString("quiet_preset_name", SpectrumPreset.ALL[value].name)?.apply() }
    /** Im Ruhe-Modus unten trotzdem den Touchpad-Effekt zeigen (ab Werk: nichts). */
    var quietBottomEffect: Boolean
        get() = audioPrefs?.getBoolean("quiet_bottom", false) ?: false
        set(value) { audioPrefs?.edit()?.putBoolean("quiet_bottom", value)?.apply(); notifyMode() }
    /** Sekunden bis Icons und Steuerleiste unten im Ruhe-Modus verschwinden; 0 = nie. */
    var quietControlsHide: Int
        get() = audioPrefs?.getInt("quiet_controls", 5) ?: 5
        set(value) { audioPrefs?.edit()?.putInt("quiet_controls", value)?.apply(); notifyMode() }
    /** Sekunden bis zum Dimmen im Ruhe-Modus; 0 = nie. */
    var quietDim: Int
        get() = audioPrefs?.getInt("quiet_dim", 10) ?: 10
        set(value) { audioPrefs?.edit()?.putInt("quiet_dim", value)?.apply(); Idle.settingsChanged() }

    /** Farbprofil, das gerade gilt (im Ruhe-Modus das eigene). */
    val activePreset: Int get() = if (quietMode) quietPreset else spectrumPreset

    private val modeListeners = mutableListOf<() -> Unit>()
    fun addModeListener(l: () -> Unit) { modeListeners += l }
    fun removeModeListener(l: () -> Unit) { modeListeners -= l }
    private fun notifyMode() = modeListeners.toList().forEach { it() }

    /** App beenden (Schnellwahl der Schublade): beide Bildschirme schließen sich. */
    fun quitApp() {
        Log.i(TAG, "state: quit")
        quitListeners.toList().forEach { it() }
    }
    private val quitListeners = mutableListOf<() -> Unit>()
    fun addQuitListener(l: () -> Unit) { quitListeners += l }
    fun removeQuitListener(l: () -> Unit) { quitListeners -= l }

    /** Alle Einstellungen der Schublade auf Werkseinstellungen (Favoriten, Lautstärke, Ordner bleiben). */
    fun resetSettings() {
        audioPrefs?.edit()?.apply { SETTING_KEYS.forEach(::remove) }?.apply()
        Log.i(TAG, "state: settings reset")
        Idle.settingsChanged()
        notifyMode()
    }

    private val SETTING_KEYS = listOf(
        "fluid_color", "fluid_level", "spectrum_preset_name", "stick_lights", "stick_follow_eq", "stick_split",
        "stick_touchpad", "stick_color_left", "stick_color_right", "stick_level", "eq_auto", "eq_auto_delay",
        "spectrum_show_song", "spectrum_bass_zoom", "fluid_bass_zoom", "viz_bottom", "custom_left", "custom_right",
        "icons_always", "icons_always_party", "party_mode", "quiet_mode", "quiet_preset_name", "quiet_bottom",
        "quiet_controls", "quiet_dim", "dim_enabled", "dim_delay", "off_enabled", "off_delay",
    )

    /**
     * Einmalig beim Umbau der Schublade (Einstellungen v2): Wer „Uhr statt Visualisierung“ an hatte, bekommt den
     * Ruhe-Modus mit seinen bisherigen Farben und Zeiten; „Höhen und Tiefen trennen“ bleibt bei Bestandsnutzern aus.
     */
    private fun migrateSettings(p: SharedPreferences) {
        if (p.getBoolean("settings_v2", false)) return
        val e = p.edit()
        val existing = p.all.isNotEmpty()
        if (existing && !p.contains("stick_split")) e.putBoolean("stick_split", false)
        if (p.getBoolean("clock_instead", false)) {
            e.putBoolean("quiet_mode", true)
            p.getString("spectrum_preset_name", null)?.let { e.putString("quiet_preset_name", it) }
            e.putBoolean("quiet_bottom", true)
            e.putInt("quiet_dim", if (p.getBoolean("dim_enabled", true)) p.getInt("dim_delay", 30) else 0)
        }
        listOf("clock_instead", "swipe_eq", "swipe_eq_bounce", "swipe_fluid", "swipe_fluid_bounce", "swipe_stick_glow")
            .forEach(e::remove)
        e.putBoolean("settings_v2", true).apply()
        Log.i(TAG, "state: settings migrated to v2 (existing=$existing)")
    }

    var dimEnabled: Boolean
        get() = audioPrefs?.getBoolean("dim_enabled", true) ?: true
        set(value) { audioPrefs?.edit()?.putBoolean("dim_enabled", value)?.apply(); Idle.settingsChanged() }
    var dimDelay: Int
        get() = audioPrefs?.getInt("dim_delay", 30) ?: 30
        set(value) { audioPrefs?.edit()?.putInt("dim_delay", value)?.apply(); Idle.settingsChanged() }

    var offEnabled: Boolean
        get() = audioPrefs?.getBoolean("off_enabled", false) ?: false
        set(value) { audioPrefs?.edit()?.putBoolean("off_enabled", value)?.apply(); Idle.settingsChanged() }
    var offDelay: Int
        get() = audioPrefs?.getInt("off_delay", 300) ?: 300
        set(value) { audioPrefs?.edit()?.putInt("off_delay", value)?.apply(); Idle.settingsChanged() }

    fun addExplorerListener(l: (Boolean) -> Unit) { explorerListeners += l }
    fun removeExplorerListener(l: (Boolean) -> Unit) { explorerListeners -= l }

    /** Gewählter Musikordner (SAF-Tree-URI, dauerhaft freigegeben). */
    val musicRoot: Uri? get() = audioPrefs?.getString("music_root", null)?.let(Uri::parse)
    private val rootListeners = mutableListOf<(Uri?) -> Unit>()

    fun setMusicRoot(uri: Uri) {
        audioPrefs?.edit()?.putString("music_root", uri.toString())?.apply()
        Log.i(TAG, "state: music root $uri")
        rootListeners.toList().forEach { it(uri) }
    }

    fun addRootListener(l: (Uri?) -> Unit) { rootListeners += l }
    fun removeRootListener(l: (Uri?) -> Unit) { rootListeners -= l }

    // --- Lieblingstitel (lokale Musik), in Reihenfolge des Hinzufügens ---

    private fun loadTrackFavorites(): MutableList<MusicEntry> =
        audioPrefs?.getString("track_favorites", "").orEmpty().split("\n").filter(String::isNotEmpty).mapNotNull {
            val (docId, name, uri) = it.split("\t").takeIf { p -> p.size == 3 } ?: return@mapNotNull null
            MusicEntry(name, docId, false, Uri.parse(uri))
        }.toMutableList()

    fun trackFavorites(): List<MusicEntry> = loadTrackFavorites()

    fun isTrackFavorite(e: MusicEntry) = loadTrackFavorites().any { it.uri == e.uri }

    fun toggleTrackFavorite(e: MusicEntry): Boolean {
        val list = loadTrackFavorites()
        val added = if (list.removeAll { it.uri == e.uri }) false else { list += e; true }
        audioPrefs?.edit()?.putString("track_favorites", list.joinToString("\n") { "${it.docId}\t${it.name}\t${it.uri}" })?.apply()
        Log.i(TAG, "state: track favorite ${e.name} ${if (added) "added" else "removed"} (${list.size})")
        return added
    }

    // --- Audio: Ausgabegerät sowie Lautstärke/Mute je Gerät ---
    //
    // Die System-Lautstärke (STREAM_MUSIC) gilt immer für das Gerät, auf das das
    // System routet; für ein per setPreferredDevice gewähltes anderes Gerät lässt sie
    // sich als normale App nicht setzen. Daher eigene Lautstärke/Mute je Gerät,
    // angewendet als Gain auf den Player.

    private var audio: AudioManager? = null
    private var audioPrefs: SharedPreferences? = null
    private val audioListeners = mutableListOf<() -> Unit>()

    /** Gewähltes Gerät; null = automatisch (System entscheidet). */
    var preferredOutput: AudioDeviceInfo? = null
        private set

    fun setPreferredOutput(device: AudioDeviceInfo?) {
        if (device?.id == preferredOutput?.id) return
        preferredOutput = device
        Log.i(TAG, "state: output ${device?.let { "${outputLabel(it)} (type ${it.type})" } ?: "auto"}")
        notifyAudio()
    }

    /** Alle als Musik-Ausgang brauchbaren Geräte. */
    fun outputs(): List<AudioDeviceInfo> =
        audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
            .filter { outputLabel(it) != null }
            .distinctBy(::deviceKey)

    /** Gerät, das "automatisch" vermutlich nutzt: Bluetooth > Kabel/USB > Lautsprecher. */
    fun autoOutput(): AudioDeviceInfo? {
        val all = outputs()
        return all.firstOrNull { outputKind(it) == OutputKind.BLUETOOTH }
            ?: all.firstOrNull { outputKind(it) == OutputKind.HEADPHONES }
            ?: all.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    /** Gerät, auf das sich Lautstärke und Mute gerade beziehen. */
    fun effectiveOutput(): AudioDeviceInfo? = preferredOutput ?: autoOutput()

    private fun deviceKey(d: AudioDeviceInfo) = "${d.type}/${d.address}"
    private fun effectiveKey() = effectiveOutput()?.let(::deviceKey) ?: "none"

    /** Lautstärke 0..100 des aktuellen Geräts. */
    val volume: Int get() = audioPrefs?.getInt("vol_${effectiveKey()}", 80) ?: 80
    val muted: Boolean get() = audioPrefs?.getBoolean("mute_${effectiveKey()}", false) ?: false

    fun setVolume(v: Int) {
        val key = effectiveKey()
        audioPrefs?.edit()?.let { e ->
            e.putInt("vol_$key", v.coerceIn(0, 100))
            if (v > 0) e.putBoolean("mute_$key", false) // Lauter stellen hebt Mute auf
            e.apply()
        }
        Log.i(TAG, "state: volume $v on $key")
        notifyAudio()
    }

    fun setMuted(m: Boolean) {
        val key = effectiveKey()
        audioPrefs?.edit()?.putBoolean("mute_$key", m)?.apply()
        Log.i(TAG, "state: mute $m on $key")
        notifyAudio()
    }

    /** Linearer Gain für den Player (quadratische Kurve, klingt gleichmäßiger). */
    fun gain(): Float = if (muted) 0f else (volume / 100f).let { it * it }

    /** Kreisgeste auf dem Touchpad regelt gerade die Lautstärke (true) bzw. ist vorbei (false). */
    fun volumeGesture(active: Boolean) = volumeGestureListeners.toList().forEach { it(active) }
    private val volumeGestureListeners = mutableListOf<(Boolean) -> Unit>()
    fun addVolumeGestureListener(l: (Boolean) -> Unit) { volumeGestureListeners += l }
    fun removeVolumeGestureListener(l: (Boolean) -> Unit) { volumeGestureListeners -= l }

    /** Oben ist gerade Visualisierung oder Uhr zu sehen (der untere Bildschirm blendet dann seine Icons aus). */
    var spectrumVisible = false
        private set
    fun setSpectrumVisible(visible: Boolean) {
        if (spectrumVisible == visible) return
        spectrumVisible = visible
        spectrumListeners.toList().forEach { it(visible) }
    }
    private val spectrumListeners = mutableListOf<(Boolean) -> Unit>()
    fun addSpectrumListener(l: (Boolean) -> Unit) { spectrumListeners += l }
    fun removeSpectrumListener(l: (Boolean) -> Unit) { spectrumListeners -= l }

    fun addAudioListener(l: () -> Unit) { audioListeners += l }
    fun removeAudioListener(l: () -> Unit) { audioListeners -= l }
    private fun notifyAudio() = audioListeners.toList().forEach { it() }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            Log.i(TAG, "state: outputs added ${added.mapNotNull(::outputLabel)}")
            notifyAudio()
        }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            Log.i(TAG, "state: outputs removed ${removed.mapNotNull(::outputLabel)}")
            // Gewähltes Gerät weg (z.B. BT getrennt) -> wieder automatisch
            if (removed.any { it.id == preferredOutput?.id }) preferredOutput = null
            notifyAudio()
        }
    }

    // --- Favoriten, in Reihenfolge des Hinzufügens ---

    private var prefs: SharedPreferences? = null
    private val favorites = mutableListOf<String>()

    fun init(context: Context) {
        if (prefs != null) return
        val app = context.applicationContext
        prefs = app.getSharedPreferences("favorites", Context.MODE_PRIVATE).also {
            favorites += it.getString("list", "")!!.split("\n").filter(String::isNotEmpty)
        }
        audioPrefs = app.getSharedPreferences("audio", Context.MODE_PRIVATE).also(::migrateSettings)
        audio = app.getSystemService(AudioManager::class.java).also {
            it.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
        }
    }

    private fun key(v: Variant) = "${v.station}\t${v.name}"

    fun isFavorite(v: Variant) = key(v) in favorites

    /** Fügt hinzu bzw. entfernt; gibt den neuen Zustand zurück. */
    fun toggleFavorite(v: Variant): Boolean {
        val k = key(v)
        val added = if (favorites.remove(k)) false else { favorites += k; true }
        prefs?.edit()?.putString("list", favorites.joinToString("\n"))?.apply()
        Log.i(TAG, "state: favorite ${v.station} / ${v.name} ${if (added) "added" else "removed"} (${favorites.size})")
        return added
    }

    /** Neue Reihenfolge; nicht aufgelöste Einträge (Sender nicht mehr in der Liste) bleiben hinten erhalten. */
    fun setFavoriteOrder(order: List<Variant>) {
        val keys = order.map(::key)
        val rest = favorites.filter { it !in keys }
        favorites.clear()
        favorites += keys + rest
        prefs?.edit()?.putString("list", favorites.joinToString("\n"))?.apply()
    }

    /** Favoriten als Varianten der aktuellen Senderliste (nicht mehr vorhandene fallen raus). */
    fun favoriteVariants(stations: List<Station>): List<Variant> {
        val all = stations.flatMap { it.variants }.associateBy(::key)
        return favorites.mapNotNull { all[it] }
    }
}
