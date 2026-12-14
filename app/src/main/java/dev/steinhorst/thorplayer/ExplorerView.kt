package dev.steinhorst.thorplayer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Datei-Explorer unterhalb des gewählten Musik-Wurzelverzeichnisses.
 * Ordner doppelt antippen = öffnen,
 * Titel antippen = ab diesem Titel den Ordner abspielen. Kopfzeile antippen = eine Ebene hoch.
 * Stern links am Titel = Lieblingstitel; [setFavoritesMode] zeigt statt Ordnern die Liste aller Lieblingstitel.
 *
 * Der laufende Titel zeigt Position/Länge und einen Fortschrittsbalken hinter der Zeile.
 * Kurz halten und horizontal ziehen spult (Vorschau); gesprungen wird beim Loslassen.
 */
@SuppressLint("ViewConstructor")
class ExplorerView(
    context: Context,
    private val player: RadioPlayer,
) : LinearLayout(context) {

    private data class Level(val name: String, val docId: String)


    private val density = resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val io = Executors.newSingleThreadExecutor()
    /** Eigener Thread für Titellängen, damit Ordnerwechsel nicht warten müssen. */
    private val durationIo = Executors.newSingleThreadExecutor()
    private val durations = HashMap<Uri, Int>()
    private var durationToken = 0

    private var tree: Uri? = null
    private val stack = mutableListOf<Level>()
    private var entries = emptyList<MusicEntry>()
    private var loadToken = 0
    private var favoritesMode = false
    /** Beim Start einmal zum zuletzt gespielten Titel scrollen. */
    private var initialScrollUri: Uri? = AppState.lastTrackUri

    private var playingUri: Uri? = null
    private var playState = RadioPlayer.State.IDLE
    private var lastTouchX = 0f
    private var lastFolderTapPos = -1
    private var lastFolderTapAt = 0L

    // Spulen
    private var scrubRow: RowView? = null
    private var scrubbing = false
    private var scrubDownX = 0f
    private var scrubDownY = 0f
    private var scrubStartMs = 0
    private var scrubMs = 0
    private val scrubStart = Runnable {
        val row = scrubRow ?: return@Runnable
        scrubbing = true
        scrubStartMs = player.positionMs
        scrubMs = scrubStartMs
        parent?.requestDisallowInterceptTouchEvent(true)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        Log.i(TAG, "explorer: scrub start at ${scrubStartMs / 1000}s")
        row.invalidate()
    }

    /** Aktualisiert Zeit/Balken des laufenden Titels, solange etwas spielt. */
    private val ticker = object : Runnable {
        override fun run() {
            refreshPlayingRow()
            if (playingUri != null && playState != RadioPlayer.State.IDLE) postDelayed(this, 250)
        }
    }

    private val header = HeaderView(context).apply { setOnClickListener { up() } }
    private val empty = TextView(context).apply {
        setTextColor(Color.argb(150, 255, 255, 255))
        textSize = 15f
        gravity = android.view.Gravity.CENTER
    }
    private val adapter = object : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = (convertView as? RowView) ?: RowView(context).apply {
                layoutParams = AbsListView.LayoutParams(AbsListView.LayoutParams.MATCH_PARENT, dp(52))
            }
            val e = entries[position]
            row.entry = e
            row.favorite = !e.isDir && AppState.isTrackFavorite(e)
            bindProgress(row)
            return row
        }
    }
    private val list = ListView(context).apply {
        divider = null
        selector = ColorDrawable(Color.TRANSPARENT)
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        adapter = this@ExplorerView.adapter
        setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) lastTouchX = ev.x
            false
        }
        setOnItemClickListener { _, _, position, _ -> onEntryClick(position) }
    }

    /** Fokus-Markierung über der Liste (nur mit Touchpad sichtbar). Vor init deklariert, da dort hinzugefügt. */
    private val focusOverlay = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        override fun onDraw(canvas: Canvas) {
            if (entries.isEmpty()) return
            val top = focusPos * rowH - focusScrollY
            val inset = 2 * density
            paint.alpha = 150
            canvas.drawRoundRect(0f + inset, top + inset, width - inset, top + rowH - inset, 8 * density, 8 * density, paint)
        }
    }.apply { visibility = View.GONE }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.BLACK)
        setPadding(dp(24), 0, dp(24), 0)
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, dp(48)))
        addView(FrameLayout(context).apply {
            addView(list, FrameLayout.LayoutParams(-1, -1))
            addView(focusOverlay, FrameLayout.LayoutParams(-1, -1))
            addView(empty, FrameLayout.LayoutParams(-1, -1))
        }, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        list.emptyView = empty
        // Listenhöhe ändert sich beim Moduswechsel (Ränder für Icons/Steuerleiste): Markierung neu mittig setzen
        list.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top == oldBottom - oldTop) return@addOnLayoutChangeListener
            if (focusShown) applyFocus()
            if (centerPending) {
                centerPending = false
                list.post(::scrollPlayingToCenter)
            }
        }
    }

    /** Platz rechts in der Kopfzeile freihalten (für ein Icon darüber). */
    fun setHeaderEndInset(px: Int) {
        header.layoutParams = (header.layoutParams as LayoutParams).apply { marginEnd = px }
    }

    /** Neues Wurzelverzeichnis (oder keins). */
    fun setRoot(uri: Uri?) {
        tree = uri
        stack.clear()
        if (uri != null) {
            val rootId = MusicLibrary.rootDocId(uri)
            stack += Level(rootId.substringAfterLast(':').substringAfterLast('/').ifEmpty { "Musik" }, rootId)
            restorePath(AppState.playedPath ?: AppState.explorerPath)
        }
        load()
    }

    /** Lieblingstitel statt Dateiansicht (Ordner-Position bleibt erhalten). */
    fun setFavoritesMode(on: Boolean) {
        if (on == favoritesMode) return
        favoritesMode = on
        load()
    }

    /** Eine Ebene hoch (bzw. raus aus den Lieblingstiteln); false, wenn schon im Wurzelverzeichnis. */
    fun up(): Boolean {
        if (favoritesMode) {
            AppState.setExplorerFavorites(false)
            return true
        }
        if (stack.size <= 1) return false
        stack.removeAt(stack.lastIndex)
        load()
        return true
    }

    /**
     * Zum laufenden Titel springen: Ordnerkette aus der Dokument-ID ableiten
     * (z.B. "6AC7-8EC5:Music/Rock/x.mp3" -> Music, Music/Rock), Ordner öffnen, Titel fokussieren.
     */
    fun revealPlaying() {
        val track = player.currentTrack ?: return
        val t = tree ?: return
        val rootId = MusicLibrary.rootDocId(t)
        if (!track.docId.startsWith("$rootId/")) {
            Log.w(TAG, "explorer: cannot locate ${track.docId} below $rootId")
            return
        }
        val segments = track.docId.removePrefix("$rootId/").split("/").dropLast(1)
        val levels = mutableListOf(stack.firstOrNull() ?: return)
        var id = rootId
        for (seg in segments) {
            id = "$id/$seg"
            levels += Level(seg, id)
        }
        Log.i(TAG, "explorer: reveal ${track.name} in ${levels.joinToString("/") { it.name }}")
        stack.clear()
        stack += levels
        initialScrollUri = track.uri
        if (favoritesMode) AppState.setExplorerFavorites(false) // lädt neu
        else load()
        AppState.setExplorerOpen(true)
    }

    /** Titel des angezeigten Ordners bzw. der Lieblingstitel (für Shuffle). */
    fun visibleTracks(): List<MusicEntry> = entries.filter { !it.isDir }.also { if (it.isNotEmpty()) rememberPlayed(null) }

    fun setPlaying(uri: Uri?, state: RadioPlayer.State) {
        // Neuer Titel (z.B. Shuffle, Vor/Zurück): Liste zu ihm scrollen, falls er hier steht
        if (uri != null && uri != playingUri) scrollToEntry(uri)
        playingUri = uri
        playState = state
        adapter.notifyDataSetChanged()
        removeCallbacks(ticker)
        post(ticker)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    private fun scrollToCurrent() {
        val uri = playingUri ?: initialScrollUri
        initialScrollUri = null
        // Neuer Ordner: Fokus auf laufenden/zuletzt gespielten Titel, sonst erster Eintrag
        stopFocusMotion()
        focusPos = uri?.let { u -> entries.indexOfFirst { it.uri == u } }?.takeIf { it >= 0 }?.toFloat() ?: 0f
        if (focusByDefault) { focusShown = false; showFocusAt() ; return }
        if (focusShown) {
            list.post { applyFocus() }
            return
        }
        uri?.let(::scrollToEntry)
    }

    /** Merkt sich den aktuellen Ordner (bzw. die Lieblingstitel) als zuletzt gespielt. */
    private fun rememberPlayed(track: Uri?, folder: Level? = null) {
        val path = if (folder != null) savedPath() + "\n${folder.name}\u0001${folder.docId}" else savedPath()
        AppState.rememberPlayed(path, favoritesMode && folder == null, track)
    }

    private fun scrollToEntry(uri: Uri) {
        val pos = entries.indexOfFirst { it.uri == uri }
        if (pos < 0) return
        if (focusShown) {
            animateFocus(pos, 400)
            return
        }
        list.post { list.smoothScrollToPositionFromTop(pos, list.height / 3, 300) }
    }

    /** Ordnerpfad als "name\u0001docId" je Ebene, getrennt durch "\n" (zum Merken über Neustarts). */
    fun savedPath(): String = stack.joinToString("\n") { "${it.name}\u0001${it.docId}" }

    private fun restorePath(saved: String?) {
        val levels = saved.orEmpty().split("\n").mapNotNull {
            val parts = it.split("\u0001")
            if (parts.size == 2) Level(parts[0], parts[1]) else null
        }
        // Nur übernehmen, wenn der gespeicherte Pfad zum aktuellen Wurzelverzeichnis gehört
        if (levels.isNotEmpty() && levels.first().docId == stack.firstOrNull()?.docId) {
            stack.clear()
            stack += levels
        }
    }

    private fun bindProgress(row: RowView) {
        val e = row.entry
        val playing = e != null && !e.isDir && e.uri == playingUri && playState != RadioPlayer.State.IDLE
        row.playing = playing
        row.paused = playing && playState == RadioPlayer.State.PAUSED
        val known = e?.takeIf { !it.isDir }?.let { durations[it.uri] }?.takeIf { it > 0 }
        if (!playing) {
            row.progress = 0f
            row.time = known?.let(::formatTime)
            row.invalidate()
            return
        }
        val duration = player.durationMs.takeIf { it > 0 } ?: known ?: 0
        val pos = if (scrubbing) scrubMs else player.positionMs
        row.progress = if (duration > 0) pos.toFloat() / duration else 0f
        row.time = if (duration > 0) "${formatTime(pos)} / ${formatTime(duration)}" else null
        row.scrubbing = scrubbing
        row.invalidate()
    }

    private fun refreshRows() = refreshPlayingRow()

    private fun refreshPlayingRow() {
        for (i in 0 until list.childCount) (list.getChildAt(i) as? RowView)?.let(::bindProgress)
    }

    private fun formatTime(ms: Int): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val sec = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    // --- Spulen: Touch vor der ListView abfangen ---

    /** Zeile unter dem Finger, falls es der laufende Titel ist. */
    private fun playingRowAt(ev: MotionEvent): RowView? {
        val loc = IntArray(2)
        list.getLocationOnScreen(loc)
        val pos = list.pointToPosition((ev.rawX - loc[0]).toInt(), (ev.rawY - loc[1]).toInt())
        if (pos < 0) return null
        val row = list.getChildAt(pos - list.firstVisiblePosition) as? RowView ?: return null
        return row.takeIf { it.playing && player.durationMs > 0 }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scrubbing = false
                scrubRow = playingRowAt(ev)
                scrubDownX = ev.x
                scrubDownY = ev.y
                if (scrubRow != null) postDelayed(scrubStart, 250)
            }
            MotionEvent.ACTION_MOVE -> {
                if (scrubbing) return true
                if (abs(ev.x - scrubDownX) > touchSlop || abs(ev.y - scrubDownY) > touchSlop) removeCallbacks(scrubStart)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(scrubStart)
                // Gehalten, aber nicht bewegt: kein Klick auslösen, nur Spulen beenden
                if (scrubbing) {
                    finishScrub(commit = ev.actionMasked == MotionEvent.ACTION_UP)
                    return true
                }
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!scrubbing) return super.onTouchEvent(ev)
        val row = scrubRow ?: return true
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val duration = player.durationMs
                // Relativ: eine Zeilenbreite entspricht der ganzen Titellänge
                val delta = (ev.x - scrubDownX) / row.width * duration
                scrubMs = (scrubStartMs + delta).toInt().coerceIn(0, duration)
                bindProgress(row)
            }
            MotionEvent.ACTION_UP -> finishScrub(commit = true)
            MotionEvent.ACTION_CANCEL -> finishScrub(commit = false)
        }
        return true
    }

    private fun finishScrub(commit: Boolean) {
        if (commit) player.seekTo(scrubMs)
        scrubbing = false
        scrubRow = null
        refreshPlayingRow()
    }

    // --- Externe Steuerung (Touchpad auf dem unteren Bildschirm) ---

    /** Spulen des laufenden Titels starten; false, wenn nichts Lokales läuft. */
    fun externalScrubStart(): Boolean {
        if (!player.isLocal || player.durationMs <= 0) return false
        scrubbing = true
        scrubStartMs = player.positionMs
        scrubMs = scrubStartMs
        refreshPlayingRow()
        return true
    }

    /** [fraction] = seitlicher Fingerweg relativ zur Touchpad-Breite (1.0 = ganze Titellänge). */
    fun externalScrubMove(fraction: Float) {
        if (!scrubbing) return
        val duration = player.durationMs
        scrubMs = (scrubStartMs + fraction * duration).toInt().coerceIn(0, duration)
        refreshPlayingRow()
    }

    /** Spul-Position bzw. Länge des laufenden Titels (für die Anzeige in der Visualisierung). */
    val scrubPositionMs get() = scrubMs

    fun externalScrubEnd(commit: Boolean) {
        if (scrubbing) finishScrub(commit)
    }

    /** Steuerkreuz links/rechts gehalten: spulen, je länger gehalten desto schneller (Vorschau, Sprung beim Loslassen). */
    private var holdSeekDir = 0
    private var holdSeekStartedAt = 0L
    private var holdSeekLastFrame = 0L
    private val holdSeekFrame = object : Runnable {
        override fun run() {
            if (holdSeekDir == 0 || !scrubbing) return
            val now = android.os.SystemClock.uptimeMillis()
            val dt = (now - holdSeekLastFrame) / 1000f
            holdSeekLastFrame = now
            // 8 s Audio pro Sekunde, nach 2 s gehalten bis 60 s pro Sekunde
            val held = ((now - holdSeekStartedAt) / 2000f).coerceIn(0f, 1f)
            val speed = 8000f + 52000f * held
            scrubMs = (scrubMs + holdSeekDir * speed * dt).toInt().coerceIn(0, player.durationMs)
            refreshPlayingRow()
            postOnAnimation(this)
        }
    }

    fun holdSeekStart(dir: Int): Boolean {
        if (!externalScrubStart()) return false
        holdSeekDir = dir
        holdSeekStartedAt = android.os.SystemClock.uptimeMillis()
        holdSeekLastFrame = holdSeekStartedAt
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        Log.i(TAG, "explorer: hold seek ${if (dir > 0) "forward" else "back"}")
        postOnAnimation(holdSeekFrame)
        return true
    }

    fun holdSeekEnd() {
        if (holdSeekDir == 0) return
        holdSeekDir = 0
        removeCallbacks(holdSeekFrame)
        externalScrubEnd(commit = true)
    }

    // --- Fokus-Markierung: per Touchpad oder Gamepad gesteuert, verschwindet bei direktem Touch ---

    /** Markierung standardmäßig zeigen (Zwei-Bildschirm-Modus mit Touchpad); sonst erst bei Gamepad-Eingabe. */
    var focusByDefault = false
        set(value) {
            if (value == field) return
            field = value
            if (value) focusPlaying() else { hideFocus(); centerPlaying() }
        }
    /** Laufenden Titel nach der nächsten Größenänderung der Liste mittig zeigen. */
    private var centerPending = false
    private var focusShown = false
    private var focusPos = 0f
    private var focusAnim: android.animation.ValueAnimator? = null
    private val rowH get() = dp(52).toFloat()
    private var focusScrollY = 0f
    /** Schwung nach dem Loslassen (Scroller statt OverScroller, wegen setFinalY fürs Einrasten). */
    private val focusScroller = android.widget.Scroller(context)
    private val flingFrame = object : Runnable {
        override fun run() {
            if (!focusScroller.computeScrollOffset()) return
            focusPos = focusScroller.currY / rowH
            applyFocus()
            postOnAnimation(this)
        }
    }

    /** Direkter Touch auf der Liste: Markierung sofort ausblenden. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) hideFocus()
        return super.dispatchTouchEvent(ev)
    }

    /** Zeigt die Markierung an der bereits gesetzten [focusPos] (nach Ordnerwechsel). */
    private fun showFocusAt() {
        focusShown = true
        focusOverlay.visibility = View.VISIBLE
        list.post { applyFocus() }
    }

    private fun hideFocus() {
        if (!focusShown) return
        focusShown = false
        stopFocusMotion()
        focusOverlay.visibility = View.GONE
    }

    /** Laufenden Titel mittig in die Liste scrollen (beim Kombinieren, ohne Markierung). */
    private fun centerPlaying() {
        centerPending = true
        list.post(::scrollPlayingToCenter)
    }

    private fun scrollPlayingToCenter() {
        val pos = playingUri?.let { u -> entries.indexOfFirst { it.uri == u } } ?: -1
        if (pos < 0 || list.height == 0) return
        list.setSelectionFromTop(pos, ((list.height - rowH) / 2).toInt())
    }

    /** Markierung auf den laufenden Titel (z.B. zurück aus der kombinierten Ansicht); steht er nicht hier, wie [showFocus]. */
    private fun focusPlaying() {
        val pos = playingUri?.let { u -> entries.indexOfFirst { it.uri == u } } ?: -1
        if (pos < 0) return showFocus()
        stopFocusMotion()
        focusPos = pos.toFloat()
        showFocusAt()
    }

    /** Markierung (wieder) zeigen – auf dem Eintrag, der gerade in der Mitte sichtbar ist. */
    private fun showFocus() {
        if (focusShown) return
        focusShown = true
        focusOverlay.visibility = View.VISIBLE
        if (entries.isNotEmpty() && list.height > 0) {
            val mid = list.pointToPosition(list.width / 2, list.height / 2)
            focusPos = (if (mid >= 0) mid else list.firstVisiblePosition).toFloat()
        }
        applyFocus()
    }

    private fun stopFocusMotion() {
        focusAnim?.cancel()
        focusScroller.forceFinished(true)
        removeCallbacks(flingFrame)
    }

    /**
     * Markierung wandert bis zur Mitte, dann scrollt die Liste unter ihr (Markierung bleibt mittig),
     * am Listenende wandert sie weiter bis nach unten.
     */
    private fun applyFocus() {
        if (!focusShown || entries.isEmpty() || list.height == 0) {
            focusOverlay.invalidate()
            return
        }
        val viewport = list.height.toFloat()
        val maxScroll = (entries.size * rowH - viewport).coerceAtLeast(0f)
        focusScrollY = (focusPos * rowH + rowH / 2 - viewport / 2).coerceIn(0f, maxScroll)
        val top = (focusScrollY / rowH).toInt()
        list.setSelectionFromTop(top, -(focusScrollY - top * rowH).toInt())
        focusOverlay.invalidate()
    }

    private fun focusIndex() = focusPos.roundToInt().coerceIn(0, (entries.size - 1).coerceAtLeast(0))

    /** Fokus weich auf [index] gleiten lassen (Gamepad, Titelwechsel). */
    private fun animateFocus(index: Int, duration: Long = 200) {
        stopFocusMotion()
        val target = index.coerceIn(0, (entries.size - 1).coerceAtLeast(0)).toFloat()
        focusAnim = android.animation.ValueAnimator.ofFloat(focusPos, target).apply {
            this.duration = duration
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                focusPos = it.animatedValue as Float
                applyFocus()
            }
            start()
        }
    }

    fun focusDragStart() {
        showFocus()
        stopFocusMotion()
    }

    /** 1:1 – Finger nach oben (dy < 0) = Liste nach oben = Fokus weiter nach unten. */
    fun focusDrag(dy: Float) {
        if (entries.isEmpty()) return
        focusPos = (focusPos - dy / rowH).coerceIn(0f, (entries.size - 1).toFloat())
        applyFocus()
    }

    /**
     * Loslassen: natürlicher Schwung ohne Verstärkung; das Ziel des Auslaufens wird immer auf
     * den nächstgelegenen Eintrag gelegt (Einrasten als Teil derselben Bewegung).
     */
    fun focusRelease(vy: Float) {
        if (entries.isEmpty()) return
        val start = (focusPos * rowH).toInt()
        val max = ((entries.size - 1) * rowH).toInt()
        focusScroller.fling(0, start, 0, (-vy).toInt(), 0, 0, 0, max)
        val nearest = ((focusScroller.finalY / rowH).roundToInt() * rowH).toInt()
        Log.i(TAG, "explorer: focus release at ${"%.2f".format(focusPos)} v=${vy.toInt()} -> ${nearest / rowH.toInt()}")
        if (abs(focusScroller.finalY - start) < rowH / 2) {
            // Kaum Schwung: kurz auf den nächsten Eintrag gleiten
            focusScroller.forceFinished(true)
            animateFocus(focusPos.roundToInt(), 150)
            return
        }
        focusScroller.finalY = nearest
        removeCallbacks(flingFrame)
        postOnAnimation(flingFrame)
    }

    // --- Gamepad: Schnelldurchlauf (L1/R1 halten) mit Buchstaben-Overlay, Buchstabensprung (L2/R2) ---

    /** Anfangsbuchstabe zum Sortieren/Anzeigen: erstes Buchstaben-/Ziffernzeichen, Umlaute als Grundbuchstabe, Ziffern = #. */
    private fun letterOf(e: MusicEntry): Char {
        val c = e.name.firstOrNull { it.isLetterOrDigit() } ?: return '#'
        if (c.isDigit()) return '#'
        val base = java.text.Normalizer.normalize(c.toString(), java.text.Normalizer.Form.NFD).first()
        return base.uppercaseChar()
    }

    private var fastDir = 0
    private var fastStartedAt = 0L
    private var fastLastFrame = 0L
    private var overlayAlpha = 0f
    private var overlayAnim: android.animation.ValueAnimator? = null
    private val overlayDim = Paint().apply { color = Color.BLACK }
    private val overlayBox = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val overlayLetter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        textSize = 72 * resources.displayMetrics.density
    }

    private val fastFrame = object : Runnable {
        override fun run() {
            if (fastDir == 0 || entries.isEmpty()) return
            val now = android.os.SystemClock.uptimeMillis()
            val dt = (now - fastLastFrame) / 1000f
            fastLastFrame = now
            // Beschleunigt von 8 auf 40 Einträge/s innerhalb von 1,5 s
            val held = (now - fastStartedAt) / 1500f
            val speed = 8f + 32f * held.coerceIn(0f, 1f)
            focusPos = (focusPos + fastDir * speed * dt).coerceIn(0f, (entries.size - 1).toFloat())
            applyFocus()
            invalidate()
            postOnAnimation(this)
        }
    }

    /** L1 (-1) / R1 (+1) gehalten: schnell durch die Liste, mit Buchstaben-Overlay. */
    fun fastScrollStart(dir: Int) {
        if (entries.isEmpty() || fastDir != 0) return
        if (!focusShown) showFocus()
        stopFocusMotion()
        fastDir = dir
        fastStartedAt = android.os.SystemClock.uptimeMillis()
        fastLastFrame = fastStartedAt
        animateOverlay(1f)
        postOnAnimation(fastFrame)
        Log.i(TAG, "explorer: fast scroll ${if (dir > 0) "down" else "up"}")
    }

    fun fastScrollEnd() {
        if (fastDir == 0) return
        fastDir = 0
        removeCallbacks(fastFrame)
        animateOverlay(0f)
        animateFocus(focusIndex(), 150)
    }

    /** R2 (+1): erster Eintrag des nächsten Buchstabens; L2 (-1): Anfang des aktuellen bzw. vorigen Buchstabens. */
    fun jumpLetter(dir: Int) {
        if (entries.isEmpty()) return
        if (!focusShown) { showFocus(); return }
        val cur = focusIndex()
        val letter = letterOf(entries[cur])
        val target = if (dir > 0) {
            (cur + 1 until entries.size).firstOrNull { letterOf(entries[it]) != letter } ?: return
        } else {
            var start = cur
            while (start > 0 && letterOf(entries[start - 1]) == letter) start--
            if (start < cur) start
            else {
                if (start == 0) return
                // Anfang der vorigen Buchstabengruppe
                val prev = letterOf(entries[start - 1])
                var p = start - 1
                while (p > 0 && letterOf(entries[p - 1]) == prev) p--
                p
            }
        }
        Log.i(TAG, "explorer: jump to ${letterOf(entries[target])} (${entries[target].name})")
        animateFocus(target, 250)
    }

    private fun animateOverlay(target: Float) {
        overlayAnim?.cancel()
        overlayAnim = android.animation.ValueAnimator.ofFloat(overlayAlpha, target).apply {
            duration = if (target > 0f) 120 else 250
            addUpdateListener {
                overlayAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** Overlay über allem: leichte Abtönung, mittig ein dunkleres Quadrat mit dem aktuellen Buchstaben. */
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (overlayAlpha <= 0f || entries.isEmpty()) return
        overlayDim.alpha = (overlayAlpha * 90).toInt()
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), overlayDim)
        val size = 140 * resources.displayMetrics.density
        val cx = width / 2f
        val cy = height / 2f
        overlayBox.alpha = (overlayAlpha * 170).toInt()
        val r = 28 * resources.displayMetrics.density
        canvas.drawRoundRect(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2, r, r, overlayBox)
        overlayLetter.alpha = (overlayAlpha * 255).toInt()
        canvas.drawText(letterOf(entries[focusIndex()]).toString(), cx, cy + overlayLetter.textSize * 0.36f, overlayLetter)
    }

    /** Gamepad hoch/runter: einen Eintrag weiter. */
    fun focusStep(delta: Int) {
        if (!focusShown) { showFocus(); return }
        animateFocus(focusIndex() + delta)
    }

    /** Tippen/A: Ordner öffnen bzw. Titel abspielen; beim laufenden Titel Pause/Weiter. */
    fun activateFocused() {
        if (!focusShown) { showFocus(); return }
        val e = entries.getOrNull(focusIndex()) ?: return
        when {
            e.isDir -> openFolder(e)
            e.uri == playingUri -> player.playPause()
            else -> {
                val tracks = entries.filter { !it.isDir }
                Log.i(TAG, "explorer: play track ${e.name} (focus)")
                rememberPlayed(e.uri)
                player.playQueue(tracks, tracks.indexOf(e))
            }
        }
    }

    /** Markierter Eintrag ist ein Ordner (Touchpad: Ordner öffnen nur per Doppeltipp). */
    fun focusedIsFolder(): Boolean = focusShown && entries.getOrNull(focusIndex())?.isDir == true

    /** Markiert ist ein Titel, der gerade nicht läuft (Touchpad-Doppeltipp spielt ihn dann). */
    fun focusedIsOtherTrack(): Boolean =
        focusShown && entries.getOrNull(focusIndex())?.let { !it.isDir && it.uri != playingUri } == true

    /** Touchpad-Einzeltipp: Titel spielen/pausieren; auf einem Ordner nichts (öffnen per Doppeltipp). */
    fun tapFocused() {
        if (focusedIsFolder()) return
        activateFocused()
    }

    /** Vom linken Rand zur Mitte bzw. Gamepad rechts: markierten Ordner öffnen. */
    fun openFocused() {
        if (!focusShown) { showFocus(); return }
        entries.getOrNull(focusIndex())?.takeIf { it.isDir }?.let(::openFolder)
    }

    private fun openFolder(e: MusicEntry) {
        tree ?: return
        stack += Level(e.name, e.docId)
        load()
    }

    private fun load() {
        val t = tree
        AppState.explorerPath = savedPath()
        header.path = if (favoritesMode) "Lieblingstitel" else stack.joinToString("  /  ") { it.name }
        header.canGoUp = favoritesMode || stack.size > 1
        if (favoritesMode) {
            entries = AppState.trackFavorites()
            empty.text = "Noch keine Lieblingstitel – Stern an einem Titel antippen"
            adapter.notifyDataSetChanged()
            list.setSelection(0)
            scrollToCurrent()
            loadDurations(entries)
            return
        }
        if (t == null) {
            entries = emptyList()
            empty.text = "Kein Musikordner gewählt – Ordner-Icon antippen"
            adapter.notifyDataSetChanged()
            return
        }
        val docId = stack.last().docId
        val token = ++loadToken
        empty.text = "Lädt …"
        entries = emptyList()
        adapter.notifyDataSetChanged()
        io.execute {
            val result = MusicLibrary.list(context, t, docId)
            post {
                if (token != loadToken) return@post
                entries = result
                empty.text = "Keine Musik in diesem Ordner"
                adapter.notifyDataSetChanged()
                list.setSelection(0)
                scrollToCurrent()
                loadDurations(result)

                Log.i(TAG, "explorer: ${header.path} -> ${result.count { it.isDir }} folders, ${result.count { !it.isDir }} tracks")
            }
        }
    }

    /** Liest fehlende Titellängen im Hintergrund und zeigt sie nach und nach an. */
    private fun loadDurations(items: List<MusicEntry>) {
        val token = ++durationToken
        val missing = items.filter { !it.isDir && it.uri !in durations }
        if (missing.isEmpty()) return
        durationIo.execute {
            missing.chunked(8).forEach { chunk ->
                if (token != durationToken) return@execute
                val found = chunk.associate { it.uri to MusicLibrary.durationMs(context, it.uri) }
                post {
                    durations.putAll(found)
                    refreshRows()
                }
            }
        }
    }

    private fun onEntryClick(position: Int) {
        val e = entries.getOrNull(position) ?: return
        val t = tree
        when {
            // Ordner öffnen nur per Doppeltipp
            e.isDir -> {
                t ?: return
                val now = android.os.SystemClock.uptimeMillis()
                if (position == lastFolderTapPos && now - lastFolderTapAt < 350) {
                    lastFolderTapPos = -1
                    openFolder(e)
                } else {
                    lastFolderTapPos = position
                    lastFolderTapAt = now
                }
            }
            // Stern links (beim laufenden Titel eine Stelle weiter rechts): Lieblingstitel umschalten, nicht abspielen
            isStarTap(e) -> {
                AppState.toggleTrackFavorite(e)
                // In der Favoritenliste verschwindet ein entfernter Titel direkt
                if (favoritesMode) load() else adapter.notifyDataSetChanged()
            }
            else -> {
                val tracks = entries.filter { !it.isDir }
                Log.i(TAG, "explorer: play track ${e.name}")
                rememberPlayed(e.uri)
                player.playQueue(tracks, tracks.indexOf(e))
            }
        }
    }

    private fun isStarTap(e: MusicEntry): Boolean {
        val shifted = e.uri == playingUri && playState != RadioPlayer.State.IDLE
        return if (shifted) lastTouchX >= dp(12 + 32) && lastTouchX < dp(12 + 32 + 32) else lastTouchX < dp(12 + 32)
    }

    /** Kopfzeile: Zurück-Chevron + Pfad. */
    private class HeaderView(context: Context) : View(context) {
        var path = ""
            set(value) { field = value; invalidate() }
        var canGoUp = false
            set(value) { field = value; invalidate() }

        private val density = resources.displayMetrics.density
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 15 * density
            isFakeBoldText = true
        }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val chevron = Path()

        override fun onDraw(canvas: Canvas) {
            val cy = height / 2f
            var x = 0f
            if (canGoUp) {
                val c = 5 * density
                chevron.reset()
                chevron.moveTo(x + c, cy - c * 1.4f)
                chevron.lineTo(x, cy)
                chevron.lineTo(x + c, cy + c * 1.4f)
                canvas.drawPath(chevron, stroke)
                x += 18 * density
            }
            text.alpha = 200
            var p = path
            while (p.length > 1 && text.measureText(p) > width - x) p = "…" + p.drop(2)
            canvas.drawText(p, x, cy + text.textSize * 0.35f, text)
        }
    }

    /** Eine Zeile: Ordner mit Symbol und Play-Kreis, Titel mit Fortschrittsbalken und Zeit, wenn er läuft. */
    private class RowView(context: Context) : View(context) {
        var entry: MusicEntry? = null
        var favorite = false
        var playing = false
        var paused = false
        var progress = 0f
        var time: String? = null
        var scrubbing = false

        private val density = resources.displayMetrics.density
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 15 * density
        }
        private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 12 * density
            textAlign = Paint.Align.RIGHT
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = 2 * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val e = entry ?: return
            val cy = height / 2f
            val pad = 12 * density

            if (playing) {
                // Ladebalken hinter der Zeile
                val r = 8 * density
                val inset = 3 * density
                barPaint.alpha = 22
                canvas.drawRoundRect(0f, inset, width.toFloat(), height - inset, r, r, barPaint)
                barPaint.alpha = if (scrubbing) 80 else 50
                canvas.drawRoundRect(0f, inset, width * progress.coerceIn(0f, 1f), height - inset, r, r, barPaint)
            }

            var x = pad
            val s = 9 * density
            when {
                e.isDir -> { icon.alpha = 170; drawFolder(canvas, x + s, cy, s) }
                else -> {
                    if (playing) {
                        // Laufender Titel: Play- bzw. Pause-Symbol vorn, Stern rückt eine Stelle nach rechts
                        icon.alpha = 255
                        if (paused) drawPause(canvas, x + s, cy, s) else drawPlay(canvas, x + s, cy, s)
                        x += s * 2 + 14 * density
                    }
                    icon.alpha = if (favorite) 255 else 150
                    drawStar(canvas, x + s, cy, s * 1.1f, filled = favorite)
                }
            }
            x += s * 2 + 14 * density

            var right = width - pad
            time?.let {
                timePaint.alpha = if (scrubbing) 255 else 190
                timePaint.isFakeBoldText = scrubbing
                canvas.drawText(it, width - pad, cy + timePaint.textSize * 0.35f, timePaint)
                right -= timePaint.measureText(it) + 12 * density
            }

            text.alpha = if (playing) 255 else 215
            text.isFakeBoldText = playing
            val baseline = cy + text.textSize * 0.35f
            val available = right - x
            val fullW = text.measureText(e.name)
            if (playing && fullW > available) {
                drawMarquee(canvas, e, x, right, baseline, fullW)
            } else {
                var name = e.name
                while (name.length > 1 && text.measureText(name) > available) name = name.dropLast(2) + "…"
                canvas.drawText(name, x, baseline, text)
            }

        }

        private var marqueeUri: Uri? = null
        private var marqueeStart = 0L

        /**
         * Laufschrift wie ein altes Radio-Display: am Anfang warten, so weit nach links laufen,
         * bis das Ende lesbar ist, dort warten, zurück an den Anfang springen – und von vorn.
         */
        private fun drawMarquee(canvas: Canvas, e: MusicEntry, left: Float, right: Float, baseline: Float, textW: Float) {
            val now = SystemClock.uptimeMillis()
            if (marqueeUri != e.uri) {
                marqueeUri = e.uri
                marqueeStart = now
            }
            val overflow = textW - (right - left)
            val speed = 35 * density / 1000f // px pro ms
            val pause = 5000L
            val scroll = (overflow / speed).toLong()
            val t = (now - marqueeStart) % (pause + scroll + pause)
            val offset = when {
                t < pause -> 0f
                t < pause + scroll -> (t - pause) * speed
                else -> overflow
            }
            canvas.save()
            canvas.clipRect(left, 0f, right, height.toFloat())
            canvas.drawText(e.name, left - offset, baseline, text)
            canvas.restore()
            postInvalidateOnAnimation()
        }

        private fun drawFolder(canvas: Canvas, cx: Float, cy: Float, s: Float) {
            icon.style = Paint.Style.STROKE
            path.reset()
            path.moveTo(cx - s, cy - s * 0.6f)
            path.lineTo(cx - s * 0.2f, cy - s * 0.6f)
            path.lineTo(cx, cy - s * 0.35f)
            path.lineTo(cx + s, cy - s * 0.35f)
            path.lineTo(cx + s, cy + s * 0.7f)
            path.lineTo(cx - s, cy + s * 0.7f)
            path.close()
            canvas.drawPath(path, icon)
        }

        private fun drawPlay(canvas: Canvas, cx: Float, cy: Float, s: Float) {
            icon.style = Paint.Style.FILL
            path.reset()
            path.moveTo(cx - s * 0.6f, cy - s * 0.85f)
            path.lineTo(cx + s * 0.85f, cy)
            path.lineTo(cx - s * 0.6f, cy + s * 0.85f)
            path.close()
            canvas.drawPath(path, icon)
        }

        private fun drawPause(canvas: Canvas, cx: Float, cy: Float, s: Float) {
            icon.style = Paint.Style.FILL
            val w = s * 0.5f
            val h = s * 0.85f
            val gap = s * 0.25f
            canvas.drawRect(cx - gap - w, cy - h, cx - gap, cy + h, icon)
            canvas.drawRect(cx + gap, cy - h, cx + gap + w, cy + h, icon)
        }

        private fun drawStar(canvas: Canvas, cx: Float, cy: Float, r: Float, filled: Boolean) {
            path.reset()
            for (i in 0 until 10) {
                val radius = if (i % 2 == 0) r else r * 0.45f
                val a = Math.toRadians(-90.0 + i * 36.0)
                val px = cx + radius * Math.cos(a).toFloat()
                val py = cy + radius * Math.sin(a).toFloat()
                if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            path.close()
            icon.style = if (filled) Paint.Style.FILL else Paint.Style.STROKE
            canvas.drawPath(path, icon)
        }

    }
}
