package dev.steinhorst.thorplayer

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * Debug-Mitschnitt zum Abgleich von Ton und Bild (nur auf Anforderung per adb):
 *   adb shell am broadcast -a dev.steinhorst.thorplayer.TRACE --ei seconds 20
 * Schreibt nach getExternalFilesDir: trace.txt (Ereignisse mit Zeit in ms, System.nanoTime),
 * mic.pcm (Mikrofon, 44,1 kHz mono 16 bit) und stream.bin (roher Radiostream ab Start).
 */
object DebugTrace {

    @Volatile var on = false
        private set
    private var out: BufferedWriter? = null
    private var stream: FileOutputStream? = null
    private var streamBytes = 0L
    private val main = Handler(Looper.getMainLooper())
    private var receiver: BroadcastReceiver? = null

    fun now(): Double = System.nanoTime() / 1e6

    fun log(line: String) {
        if (!on) return
        val t = now()
        synchronized(this) { out?.apply { write(String.format(Locale.ROOT, "%.2f ", t)); write(line); write("\n") } }
    }

    fun stream(buf: ByteArray, off: Int, n: Int) {
        if (!on) return
        val t = now()
        synchronized(this) {
            val s = stream ?: return
            s.write(buf, off, n)
            streamBytes += n
            out?.write(String.format(Locale.ROOT, "%.2f S %d\n", t, streamBytes))
        }
    }

    fun register(context: Context) {
        if (!BuildConfig.DEBUG || receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = start(c.applicationContext, i.getIntExtra("seconds", 20))
        }
        receiver = r
        val filter = IntentFilter("dev.steinhorst.thorplayer.TRACE")
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
        else context.registerReceiver(r, filter)
    }

    fun unregister(context: Context) {
        receiver?.let { try { context.unregisterReceiver(it) } catch (_: Exception) {} }
        receiver = null
    }

    @SuppressLint("MissingPermission")
    private fun start(context: Context, seconds: Int) {
        if (on) return
        val dir = context.getExternalFilesDir(null) ?: return
        synchronized(this) {
            out = File(dir, "trace.txt").bufferedWriter()
            stream = FileOutputStream(File(dir, "stream.bin"))
            streamBytes = 0
        }
        on = true
        log("START")
        Log.i(TAG, "trace: started for ${seconds}s in $dir")
        Thread({ mic(File(dir, "mic.pcm"), seconds * 1000L) }, "trace-mic").start()
        main.postDelayed(::stop, seconds * 1000L)
    }

    private fun stop() {
        log("STOP")
        on = false
        synchronized(this) {
            out?.close(); out = null
            stream?.close(); stream = null
        }
        Log.i(TAG, "trace: done")
    }

    @SuppressLint("MissingPermission")
    private fun mic(file: File, ms: Long) {
        val rate = 44100
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate))
        } catch (e: Exception) {
            Log.e(TAG, "trace: mic failed", e); return
        }
        val buf = ShortArray(1024)
        val bytes = ByteArray(2048)
        val ts = AudioTimestamp()
        val end = System.currentTimeMillis() + ms
        FileOutputStream(file).use { f ->
            rec.startRecording()
            var frames = 0L
            while (System.currentTimeMillis() < end) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) break
                for (i in 0 until n) {
                    bytes[2 * i] = (buf[i].toInt() and 0xff).toByte()
                    bytes[2 * i + 1] = (buf[i].toInt() shr 8).toByte()
                }
                f.write(bytes, 0, 2 * n)
                frames += n
                if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                    log(String.format(Locale.ROOT, "A %d %d %.3f", frames, ts.framePosition, ts.nanoTime / 1e6))
                } else {
                    log("A $frames -1 -1")
                }
            }
            rec.stop()
            rec.release()
        }
    }
}
