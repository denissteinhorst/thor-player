package dev.steinhorst.thorplayer

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Lokaler Durchreich-Proxy für Radiostreams: holt den Stream mit ICY-Metadaten, meldet den
 * Liedtitel ("StreamTitle") und reicht nur die Audiodaten an den MediaPlayer weiter.
 * So wird der Stream nur einmal geladen.
 */
class IcyProxy(private val onTitle: (String) -> Unit) {

    private var server: ServerSocket? = null
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var upstream: String? = null
    /** Jeder neue Stream bekommt eine neue Nummer; ältere Verbindungen beenden sich dann selbst. */
    @Volatile private var session = 0

    /** Lokale URL für den MediaPlayer, die [url] durchreicht. */
    fun wrap(url: String): String {
        val s = server ?: ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).also {
            server = it
            Thread({ acceptLoop(it) }, "icy-accept").apply { isDaemon = true }.start()
        }
        upstream = url
        session++
        return "http://127.0.0.1:${s.localPort}/$session"
    }

    /** Laufenden Stream beenden (Stopp, Pause, lokale Musik). */
    fun stop() {
        upstream = null
        session++
    }

    fun release() {
        stop()
        try { server?.close() } catch (_: Exception) {}
        server = null
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val client = try { s.accept() } catch (_: Exception) { break }
            Thread({ serve(client) }, "icy-stream").apply { isDaemon = true }.start()
        }
    }

    private fun serve(client: Socket) = client.use {
        // Anfrage des MediaPlayers lesen (nur der Pfad mit der Session-Nummer zählt)
        val input = client.getInputStream()
        val requestLine = readLine(input) ?: return
        while (readLine(input)?.isNotEmpty() == true) { /* Header überspringen */ }
        val mine = requestLine.split(" ").getOrNull(1)?.trimStart('/')?.toIntOrNull() ?: return
        val url = upstream
        if (mine != session || url == null) return
        var conn: HttpURLConnection? = null
        try {
            conn = open(url)
            Log.d(TAG, "icy: upstream ${conn.responseCode} ${conn.contentType} metaint=${conn.getHeaderField("icy-metaint")}")
            val metaInt = conn.getHeaderFieldInt("icy-metaint", 0)
            val type = conn.contentType ?: "audio/mpeg"
            val out = client.getOutputStream()
            out.write("HTTP/1.0 200 OK\r\nContent-Type: $type\r\nConnection: close\r\n\r\n".toByteArray())
            val src = conn.inputStream
            val buf = ByteArray(16 * 1024)
            var lastTitle: String? = null
            while (mine == session) {
                if (metaInt <= 0) {
                    val n = src.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    DebugTrace.stream(buf, 0, n)
                    continue
                }
                // metaInt Bytes Audio, dann 1 Längenbyte (x16) und der Metadaten-Block
                var left = metaInt
                while (left > 0 && mine == session) {
                    val n = src.read(buf, 0, minOf(left, buf.size))
                    if (n < 0) return
                    out.write(buf, 0, n)
                    DebugTrace.stream(buf, 0, n)
                    left -= n
                }
                val len = src.read()
                if (len < 0) break
                if (len == 0) continue
                val meta = ByteArray(len * 16)
                if (!readFully(src, meta)) break
                val title = parseTitle(meta) ?: continue
                if (title != lastTitle) {
                    lastTitle = title
                    Log.i(TAG, "icy: title \"$title\"")
                    main.post { if (mine == session) onTitle(title) }
                }
            }
        } catch (e: Exception) {
            // Abbruch durch den MediaPlayer (Stopp/Senderwechsel) ist normal
            if (mine == session) Log.w(TAG, "icy: stream ended", e)
        } finally {
            conn?.disconnect()
        }
    }

    /** Verbindung öffnen und Weiterleitungen selbst folgen (auch http -> https). */
    private fun open(start: String): HttpURLConnection {
        var url = URL(start)
        repeat(6) {
            val c = url.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 10_000
            c.readTimeout = 20_000
            c.setRequestProperty("Icy-MetaData", "1")
            c.setRequestProperty("User-Agent", "ThorPlayer")
            val code = c.responseCode
            if (code in 300..399) {
                val location = c.getHeaderField("Location") ?: return c
                c.disconnect()
                url = URL(url, location)
            } else {
                return c
            }
        }
        throw IllegalStateException("too many redirects")
    }

    /** StreamTitle='…'; aus dem Metadaten-Block, UTF-8 mit Rückfall auf Latin-1. Leer = null. */
    private fun parseTitle(meta: ByteArray): String? {
        val end = meta.indexOfFirst { it == 0.toByte() }.let { if (it < 0) meta.size else it }
        val bytes = meta.copyOf(end)
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            String(bytes, Charsets.ISO_8859_1)
        }
        val start = text.indexOf("StreamTitle='").takeIf { it >= 0 } ?: return null
        val from = start + "StreamTitle='".length
        val to = text.indexOf("';", from).let { if (it < 0) text.lastIndexOf('\'') else it }
        if (to <= from) return null
        return text.substring(from, to).trim().takeIf { it.isNotEmpty() }
    }

    private fun readFully(src: InputStream, into: ByteArray): Boolean {
        var off = 0
        while (off < into.size) {
            val n = src.read(into, off, into.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }
}
