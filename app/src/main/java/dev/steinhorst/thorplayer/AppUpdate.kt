package dev.steinhorst.thorplayer

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.HttpURLConnection.HTTP_FORBIDDEN
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import java.net.HttpURLConnection.HTTP_OK
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

internal object AppUpdate {
    const val REPOSITORY = "https://github.com/denissteinhorst/thor-player"
    private const val API = "https://api.github.com/repos/denissteinhorst/thor-player/releases/latest"
    private const val APK = "thor-player.apk"
    private const val MAX_APK_BYTES = 100L * 1024 * 1024
    private val releaseTag = Regex("""v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)""")
    private val sha256 = Regex("sha256:[0-9a-f]{64}")

    internal data class Release(val tag: String, val size: Long, val digest: String?) {
        val notesUrl = "$REPOSITORY/releases/tag/$tag"
        val downloadUrl = "$REPOSITORY/releases/download/$tag/$APK"
        val installable = size in 1..MAX_APK_BYTES && digest != null
    }

    private class ReleaseUnavailable : IOException()
    private class RateLimited(val minutes: Long?) : IOException()
    private class InvalidDownload : IOException()
    private var downloading = false
    private const val CHANNEL = "update_available"
    private const val NOTIFICATION = 1001

    /** Prüfung beim App-Start: meldet nur ein neueres Release als Benachrichtigung, Fehler bleiben still. */
    fun checkInBackground(context: Context) {
        val app = context.applicationContext
        Thread {
            val release = runCatching { latestRelease() }.getOrNull() ?: return@Thread
            if (isNewer(release.tag, BuildConfig.VERSION_NAME)) notify(app, release)
        }.start()
    }

    private fun notify(context: Context, release: Release) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "App-Updates", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val openRelease = PendingIntent.getActivity(
            context, 0, Intent(Intent.ACTION_VIEW, Uri.parse(release.notesUrl)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(NOTIFICATION, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_set_help)
            .setContentTitle("Thor Player: Update verfügbar")
            .setContentText("Version ${release.tag.removePrefix("v")} ist da. Antippen öffnet das Release.")
            .setContentIntent(openRelease)
            .setAutoCancel(true)
            .build())
    }

    fun check(activity: Activity) {
        val progress = progressDialog(activity, "Suche nach Updates …")
        Thread {
            val result = runCatching { latestRelease() }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                progress.dismiss()
                result.fold(
                    onSuccess = { release ->
                        if (isNewer(release.tag, BuildConfig.VERSION_NAME)) offer(activity, release)
                        else show(activity, "Thor Player ist auf dem neuesten Stand.")
                    },
                    onFailure = { error ->
                        show(activity, when (error) {
                            is ReleaseUnavailable -> "Auf GitHub ist noch kein öffentliches Release verfügbar."
                            is RateLimited -> "GitHub hat zu viele Anfragen erhalten. " +
                                (error.minutes?.let { "Versuche es in etwa $it min erneut." } ?: "Versuche es später erneut.")
                            is IOException -> "GitHub ist gerade nicht erreichbar. Prüfe deine Internetverbindung."
                            else -> "GitHub hat eine unerwartete Antwort geliefert."
                        })
                    },
                )
            }
        }.start()
    }

    private fun latestRelease() = connection(API).useConnection {
        setRequestProperty("Accept", "application/vnd.github+json")
        when (val status = responseCode) {
            HTTP_OK -> parse(inputStream.bufferedReader().use { it.readText() })
            HTTP_NOT_FOUND -> throw ReleaseUnavailable()
            429, HTTP_FORBIDDEN -> {
                val retryAfter = getHeaderField("Retry-After")
                if (status == 429 || retryAfter != null || getHeaderField("X-RateLimit-Remaining") == "0") {
                    throw RateLimited(retryMinutes(
                        retryAfter, getHeaderField("X-RateLimit-Reset"), System.currentTimeMillis() / 1000,
                    ))
                }
                error("Unexpected GitHub response: $status")
            }
            else -> error("Unexpected GitHub response: $status")
        }
    }

    /** Wartezeit bis zur nächsten erlaubten Anfrage, aufgerundet; null, wenn GitHub keine nennt. */
    internal fun retryMinutes(retryAfter: String?, reset: String?, nowSeconds: Long): Long? {
        val seconds = retryAfter?.toLongOrNull() ?: reset?.toLongOrNull()?.minus(nowSeconds) ?: return null
        return ((seconds + 59) / 60).coerceIn(1, 60)
    }

    internal fun parse(body: String): Release {
        val json = JSONObject(body)
        val tag = json.getString("tag_name")
        check(version(tag) != null && !json.optBoolean("draft") && !json.optBoolean("prerelease"))
        val assets = json.optJSONArray("assets")
        for (i in 0 until (assets?.length() ?: 0)) {
            val asset = assets?.optJSONObject(i) ?: continue
            if (asset.optString("name") != APK ||
                asset.optString("browser_download_url") != Release(tag, 0, null).downloadUrl) continue
            val digest = asset.optString("digest").takeIf(sha256::matches)?.removePrefix("sha256:")
            return Release(tag, asset.optLong("size"), digest)
        }
        return Release(tag, 0, null)
    }

    internal fun isNewer(tag: String, installed: String): Boolean {
        val latest = version(tag) ?: return false
        val current = version("v$installed") ?: return false
        return latest.zip(current).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a > b } ?: false
    }

    private fun version(tag: String): List<Int>? {
        val match = releaseTag.matchEntire(tag) ?: return null
        return match.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
    }

    private fun offer(activity: Activity, release: Release) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Thor Player ${release.tag.removePrefix("v")} ist verfügbar")
            .setMessage("Installierte Version: ${BuildConfig.VERSION_NAME}" + when {
                !release.installable -> ""
                BuildConfig.DEBUG -> "\n\nDies ist ein Entwickler-Build mit anderem Schlüssel. Android würde das Update ablehnen."
                else -> "\n\nAndroid fragt vor der Installation nach einer Bestätigung."
            })
            .setNegativeButton("Schließen", null)
            .setNeutralButton("GitHub-Release") { _, _ -> open(activity, release.notesUrl) }
        if (release.installable && !BuildConfig.DEBUG) {
            dialog.setPositiveButton("Installieren") { _, _ ->
                if (activity.packageManager.canRequestPackageInstalls()) download(activity, release)
                else AlertDialog.Builder(activity)
                    .setTitle("Installation erlauben")
                    .setMessage("Erlaube Thor Player in Android, Apps aus dieser Quelle zu installieren. Kehre danach zurück und suche erneut nach Updates.")
                    .setNegativeButton("Abbrechen", null)
                    .setPositiveButton("Android-Einstellungen") { _, _ ->
                        runCatching {
                            activity.startActivity(Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", activity.packageName, null),
                            ))
                        }.onFailure { show(activity, "Die Android-Einstellungen konnten nicht geöffnet werden.") }
                    }.show()
            }
        }
        dialog.show()
    }

    private fun download(activity: Activity, release: Release) {
        if (downloading) return
        downloading = true
        val cancelled = AtomicBoolean(false)
        val density = activity.resources.displayMetrics.density
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val label = TextView(activity).apply { text = "0 %"; gravity = Gravity.END }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val side = (24 * density).toInt()
            setPadding(side, side / 2, side, 0)
            addView(bar)
            addView(label)
        }
        val progress = AlertDialog.Builder(activity)
            .setTitle("Update wird heruntergeladen")
            .setView(content)
            .setCancelable(false)
            .setNegativeButton("Abbrechen") { _, _ -> cancelled.set(true) }
            .show()
        val app = activity.applicationContext
        val main = Handler(Looper.getMainLooper())
        Thread {
            val result = runCatching {
                stageUpdate(app, release, cancelled) { percent ->
                    main.post { bar.progress = percent; label.text = "$percent %" }
                }
            }
            main.post {
                downloading = false
                if (activity.isFinishing || activity.isDestroyed) return@post
                progress.dismiss()
                if (cancelled.get()) return@post
                result.exceptionOrNull()?.let { error ->
                    show(activity, when (error) {
                        is InvalidDownload -> "Die heruntergeladene Datei ist unvollständig oder ihre Prüfsumme stimmt nicht."
                        is IOException -> "Der Download ist fehlgeschlagen. Prüfe deine Internetverbindung."
                        else -> "Das Update konnte nicht an Android übergeben werden."
                    })
                }
            }
        }.start()
    }

    private fun stageUpdate(context: Context, release: Release, cancelled: AtomicBoolean, onPercent: (Int) -> Unit) {
        check(release.installable)
        val installer = context.packageManager.packageInstaller
        // Eine liegen gebliebene Sitzung eines früheren Versuchs belegt nur Speicher.
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(release.size)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                connection(release.downloadUrl).useConnection {
                    if (responseCode != HTTP_OK) throw IOException("Update download: HTTP $responseCode")
                    val digest = MessageDigest.getInstance("SHA-256")
                    var total = 0L
                    inputStream.use { input ->
                        session.openWrite(APK, 0, release.size).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var percent = 0
                            while (true) {
                                if (cancelled.get()) throw IOException("Cancelled")
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                if (total > release.size) throw InvalidDownload()
                                output.write(buffer, 0, count)
                                digest.update(buffer, 0, count)
                                val step = (total * 100 / release.size).toInt()
                                if (step != percent) { percent = step; onPercent(step) }
                            }
                            if (total != release.size || digest.digest().joinToString("") { "%02x".format(it) } != release.digest) {
                                throw InvalidDownload()
                            }
                            session.fsync(output)
                        }
                    }
                }
                if (cancelled.get()) throw IOException("Cancelled")
                val status = PendingIntent.getBroadcast(
                    context, id, Intent(context, AppUpdateReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(status.intentSender)
            }
        } catch (error: Exception) {
            runCatching { installer.abandonSession(id) }
            throw error
        }
    }

    private fun connection(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 15_000
    }

    private inline fun <T> HttpURLConnection.useConnection(action: HttpURLConnection.() -> T): T =
        try { action() } finally { disconnect() }

    private fun progressDialog(activity: Activity, text: String) = AlertDialog.Builder(activity)
        .setMessage(text).setCancelable(false).show()

    private fun show(activity: Activity, text: String) {
        AlertDialog.Builder(activity).setTitle("App-Updates").setMessage(text)
            .setPositiveButton("OK", null).show()
    }

    fun open(activity: Activity, url: String) {
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { show(activity, "Der Link konnte nicht geöffnet werden.") }
    }
}

class AppUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val message = when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm != null && runCatching {
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.isSuccess) return
                "Android konnte den Installationsdialog nicht öffnen. Du kannst das APK auch von GitHub installieren."
            }
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> return
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                "Das Update passt nicht zur installierten App. Prüfe Version und Signatur."
            PackageInstaller.STATUS_FAILURE_STORAGE -> "Für das Update ist nicht genug Speicher frei."
            else -> "Android hat das Update nicht installiert."
        }
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }
}
