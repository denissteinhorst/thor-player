package dev.steinhorst.thorplayer

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.util.Log

/** Spielt genau eine Quelle gleichzeitig ab: einen Radiostream oder eine Warteschlange lokaler Titel. */
class RadioPlayer(context: Context) {

    enum class State { IDLE, BUFFERING, PLAYING, PAUSED, ERROR }

    /** Laufender Radiosender (null, wenn lokale Musik läuft). */
    var current: Variant? = null
        private set
    /** Laufender lokaler Titel (null, wenn Radio läuft). */
    @Volatile var currentTrack: MusicEntry? = null
        private set
    var state = State.IDLE
        private set
    var listener: ((Variant?, State) -> Unit)? = null
    var trackListener: ((MusicEntry?, State) -> Unit)? = null

    /** Zufallswiedergabe der Warteschlange (aktueller Ordner). */
    var shuffle = false
        private set
    /** Warteschlange (Ordner) in Endlosschleife. */
    var repeat = false
        private set

    /** Radio: zum vorigen (-1) / nächsten (+1) Sender wechseln bzw. aktuellen (0) abspielen. */
    var onRadioStep: ((Int) -> Unit)? = null
    /** Liedtitel aus dem laufenden Radiostream (ICY "StreamTitle", oft "Interpret - Titel"). */
    var streamTitleListener: ((Variant, String) -> Unit)? = null
    private val icy = IcyProxy { title -> current?.let { streamTitleListener?.invoke(it, title) } }

    /** Titel des gerade im Explorer angezeigten Ordners (für Shuffle ohne laufende Warteschlange). */
    var visibleTracks: (() -> List<MusicEntry>)? = null

    private val controlListeners = mutableListOf<() -> Unit>()
    fun addControlListener(l: () -> Unit) { controlListeners += l }
    fun removeControlListener(l: () -> Unit) { controlListeners -= l }

    private val appContext = context.applicationContext
    /** Warteschlange in Ordner-Reihenfolge und in tatsächlicher (ggf. gemischter) Reihenfolge. */
    private var original = emptyList<MusicEntry>()
    private var queue = emptyList<MusicEntry>()
    private var queueIndex = 0

    @Volatile private var player: MediaPlayer? = null
    @Volatile private var prepared = false
    /** Beim nächsten Start dieses Titels hierhin springen (Fortsetzen nach Neustart). */
    private var resumeAtMs = 0
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    /** Position des lokalen Titels regelmäßig merken. */
    private val saveTicker = object : Runnable {
        override fun run() {
            if (state == State.PLAYING) saveResume()
            handler.postDelayed(this, 5000)
        }
    }

    /** Position/Länge des lokalen Titels in ms (0, solange unbekannt oder Radio läuft). */
    val positionMs: Int get() = player?.takeIf { prepared }?.currentPosition ?: if (currentTrack != null) resumeAtMs else 0
    val durationMs: Int get() = if (currentTrack != null) player?.takeIf { prepared }?.duration?.coerceAtLeast(0) ?: 0 else 0

    /**
     * Gerade hörbare Stelle des lokalen Titels in µs, aus dem Audio-Zeitstempel des Players (berücksichtigt die
     * Ausgabelatenz, wackelt nicht wie [positionMs]). Null, solange unbekannt, pausiert oder Radio. Von jedem Thread.
     */
    fun audibleTimeUs(): Long? {
        if (currentTrack == null) return null
        val p = player?.takeIf { prepared } ?: return null
        val ts = try { p.timestamp } catch (_: Exception) { null } ?: return null
        if (ts.mediaClockRate <= 0f) return null
        return ts.anchorMediaTimeUs + ((System.nanoTime() - ts.anchorSystemNanoTime) / 1000 * ts.mediaClockRate).toLong()
    }

    val isLocal: Boolean get() = currentTrack != null
    val isActive: Boolean get() = state == State.PLAYING || state == State.BUFFERING

    fun seekTo(ms: Int) {
        val p = player?.takeIf { prepared } ?: return
        Log.i(TAG, "player: seek to ${ms / 1000}s")
        p.seekTo(ms.toLong(), MediaPlayer.SEEK_PREVIOUS_SYNC)
    }

    private val audioManager = context.getSystemService(AudioManager::class.java)
    /** Feste Audio-Session für alle Quellen, damit der Spektrum-Analyzer über Titelwechsel hinweg dranbleibt. */
    val audioSessionId = audioManager.generateAudioSessionId()
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS) {
                Log.i(TAG, "player: audio focus lost")
                pause()
            }
        }
        .build()
    /** Ausgabegerät und Lautstärke/Mute des Geräts auf den laufenden Player anwenden. */
    private val audioListener: () -> Unit = { player?.let(::applyAudio) }

    init {
        AppState.addAudioListener(audioListener)
        handler.postDelayed(saveTicker, 5000)
    }

    /** Aktuellen lokalen Titel samt Position merken (Radio: nichts fortzusetzen). */
    fun saveResume() {
        val track = currentTrack
        if (track != null) AppState.saveResume(track, positionMs) else if (current != null) AppState.clearResume()
    }

    /** Nach Neustart: Titel pausiert bereitstellen; Play setzt bei [positionMs] fort. */
    fun restoreLocal(track: MusicEntry, tracks: List<MusicEntry>, positionMs: Int) {
        original = tracks.ifEmpty { listOf(track) }
        queue = original
        queueIndex = queue.indexOfFirst { it.uri == track.uri }.coerceAtLeast(0)
        current = null
        currentTrack = queue[queueIndex]
        resumeAtMs = positionMs
        Log.i(TAG, "player: restored ${track.name} at ${positionMs / 1000}s")
        setState(State.PAUSED, force = true)
    }

    private fun applyAudio(p: MediaPlayer) {
        p.setPreferredDevice(AppState.preferredOutput)
        val g = AppState.gain()
        p.setVolume(g, g)
    }

    /** Gleiche Variante: stoppen. Andere Variante: umschalten. */
    fun toggle(variant: Variant) {
        if (variant == current && isActive) stop() else play(variant)
    }

    fun play(variant: Variant) {
        AppState.clearResume()
        original = emptyList()
        queue = emptyList()
        current = variant
        currentTrack = null
        Log.i(TAG, "player: play ${variant.station} / ${variant.name} ${variant.url}")
        start { setDataSource(icy.wrap(variant.url)) }
    }

    /** Spielt [tracks] ab [index] nacheinander ab (bei Shuffle gemischt, Start-Titel zuerst). */
    fun playQueue(tracks: List<MusicEntry>, index: Int) {
        if (tracks.isEmpty()) return
        original = tracks
        val first = tracks[index.coerceIn(0, tracks.lastIndex)]
        queue = if (shuffle) listOf(first) + (tracks - first).shuffled() else tracks
        playQueueAt(queue.indexOf(first))
    }

    private fun playQueueAt(index: Int, startAtMs: Int = 0) {
        queueIndex = index
        val track = queue[index]
        current = null
        currentTrack = track
        resumeAtMs = startAtMs
        AppState.saveResume(track, startAtMs)
        Log.i(TAG, "player: play track ${index + 1}/${queue.size} ${track.name}")
        start { setDataSource(appContext, track.uri) }
    }

    // --- Transport-Buttons ---

    fun playPause() {
        when {
            isActive -> pause()
            state == State.PAUSED || state == State.ERROR -> resume()
            currentTrack != null -> playQueueAt(queueIndex)
            current != null -> play(current!!)
            else -> onRadioStep?.invoke(0) // Noch nichts gelaufen: Sender in der Mitte
        }
    }

    fun pause() {
        if (!isActive) return
        if (isLocal && prepared) {
            player?.pause()
        } else {
            // Radio: Stream beenden, Sender für "weiter" behalten
            releasePlayer()
        }
        Log.i(TAG, "player: pause")
        saveResume()
        setState(State.PAUSED)
    }

    private fun resume() {
        val p = player
        when {
            isLocal && p != null && prepared -> {
                audioManager.requestAudioFocus(focusRequest)
                p.start()
                Log.i(TAG, "player: resume")
                setState(State.PLAYING)
            }
            isLocal -> playQueueAt(queueIndex, resumeAtMs)
            current != null -> play(current!!)
        }
    }

    fun next() {
        when {
            isLocal && queueIndex < queue.lastIndex -> playQueueAt(queueIndex + 1)
            isLocal && repeat -> playQueueAt(0)
            isLocal -> Unit
            // Sender nur wechseln, wenn auch Radio die aktive Quelle ist
            current != null -> onRadioStep?.invoke(1)
        }
    }

    fun previous() {
        when {
            isLocal && positionMs > 3000 -> seekTo(0)
            isLocal && queueIndex > 0 -> playQueueAt(queueIndex - 1)
            isLocal && repeat -> playQueueAt(queue.lastIndex)
            isLocal -> seekTo(0)
            current != null -> onRadioStep?.invoke(-1)
        }
    }

    /**
     * Zufallswiedergabe an/aus. Läuft ein Ordner: Rest mischen bzw. Ordner-Reihenfolge wiederherstellen.
     * Läuft nichts Lokales: angezeigten Ordner gemischt starten.
     */
    fun toggleShuffle() {
        shuffle = !shuffle
        Log.i(TAG, "player: shuffle $shuffle")
        val track = currentTrack
        if (track != null) {
            queue = if (shuffle) listOf(track) + (original - track).shuffled() else original
            queueIndex = queue.indexOf(track)
        } else if (shuffle) {
            visibleTracks?.invoke()?.takeIf { it.isNotEmpty() }?.let { tracks ->
                playQueue(tracks, tracks.indices.random())
            }
        }
        notifyControls()
    }

    fun toggleRepeat() {
        repeat = !repeat
        Log.i(TAG, "player: repeat $repeat")
        notifyControls()
    }

    private fun start(source: MediaPlayer.() -> Unit) {
        releasePlayer()
        audioManager.requestAudioFocus(focusRequest)
        setState(State.BUFFERING, force = true)
        player = MediaPlayer().apply {
            setAudioAttributes(attributes)
            audioSessionId = this@RadioPlayer.audioSessionId
            applyAudio(this)
            setOnPreparedListener {
                prepared = true
                if (resumeAtMs > 0) {
                    Log.i(TAG, "player: resume at ${resumeAtMs / 1000}s")
                    it.seekTo(resumeAtMs.toLong(), MediaPlayer.SEEK_PREVIOUS_SYNC)
                }
                resumeAtMs = 0
                it.start()
                setState(State.PLAYING)
            }
            setOnInfoListener { _, what, _ ->
                when (what) {
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> setState(State.BUFFERING)
                    MediaPlayer.MEDIA_INFO_BUFFERING_END -> setState(State.PLAYING)
                }
                false
            }
            setOnCompletionListener {
                // Lokale Titel: nächster, bei Repeat wieder von vorn, sonst am Ende stoppen
                when {
                    currentTrack != null && queueIndex < queue.lastIndex -> playQueueAt(queueIndex + 1)
                    currentTrack != null && repeat -> playQueueAt(0)
                    else -> stop()
                }
            }
            setOnErrorListener { _, what, extra ->
                Log.e(TAG, "player: error what=$what extra=$extra")
                releasePlayer()
                setState(State.ERROR)
                true
            }
            try {
                source()
                prepareAsync()
            } catch (e: Exception) {
                Log.e(TAG, "player: cannot open source", e)
                setState(State.ERROR)
            }
        }
    }

    fun stop() {
        releasePlayer()
        audioManager.abandonAudioFocusRequest(focusRequest)
        Log.i(TAG, "player: stop")
        setState(State.IDLE)
    }

    fun release() {
        saveResume()
        handler.removeCallbacks(saveTicker)
        stop()
        icy.release()
        AppState.removeAudioListener(audioListener)
        listener = null
        trackListener = null
        controlListeners.clear()
    }

    private fun releasePlayer() {
        icy.stop()
        prepared = false
        player?.release()
        player = null
    }

    private fun notifyControls() = controlListeners.toList().forEach { it() }

    /** [force]: auch bei gleichem Zustand melden (Quelle hat gewechselt). */
    private fun setState(new: State, force: Boolean = false) {
        if (new == state && !force) return
        state = new
        Log.i(TAG, "player: state $new")
        listener?.invoke(current, new)
        trackListener?.invoke(currentTrack, new)
        notifyControls()
    }
}
