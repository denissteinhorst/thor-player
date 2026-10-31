package dev.steinhorst.thorplayer

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.text.Collator
import java.util.Locale

/** Ordner oder Audiodatei unterhalb des gewählten Wurzelverzeichnisses (Storage Access Framework). */
data class MusicEntry(val name: String, val docId: String, val isDir: Boolean, val uri: Uri)

object MusicLibrary {

    private val audioExtensions = setOf("mp3", "flac", "m4a", "aac", "ogg", "oga", "opus", "wav", "wma", "mka")
    private val collator = Collator.getInstance(Locale.GERMAN).apply { strength = Collator.SECONDARY }

    fun rootDocId(tree: Uri): String = DocumentsContract.getTreeDocumentId(tree)

    /** Unterordner und Audiodateien eines Ordners: Ordner zuerst, jeweils alphabetisch. */
    fun list(context: Context, tree: Uri, docId: String): List<MusicEntry> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val result = mutableListOf<MusicEntry>()
        try {
            context.contentResolver.query(children, columns, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2).orEmpty()
                    if (name.startsWith(".")) continue
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    if (!isDir && !isAudio(mime, name)) continue
                    result += MusicEntry(name, id, isDir, DocumentsContract.buildDocumentUriUsingTree(tree, id))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "music: cannot list $docId", e)
        }
        return result.sortedWith(compareBy<MusicEntry> { !it.isDir }.thenBy(collator) { it.name })
    }

    /** Länge einer Audiodatei in ms (0, wenn unbekannt). Langsam – nur im Hintergrund aufrufen. */
    fun durationMs(context: Context, uri: Uri): Int {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            0
        } finally {
            r.release()
        }
    }

    /** Titel und Interpret aus den Tags (null, wenn nicht vorhanden). Langsam – nur im Hintergrund aufrufen. */
    fun tags(context: Context, uri: Uri): Pair<String?, String?> {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() } to
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null to null
        } finally {
            r.release()
        }
    }

    private fun isAudio(mime: String, name: String) =
        mime.startsWith("audio/") || name.substringAfterLast('.', "").lowercase() in audioExtensions
}
