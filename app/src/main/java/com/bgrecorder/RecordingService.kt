package com.bgrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.Session
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecordingService : Service() {

    companion object {
        const val ACTION_START = "com.bgrecorder.START"
        const val ACTION_STOP = "com.bgrecorder.STOP"
        const val EXTRA_URL = "url"
        const val EXTRA_REFERER = "referer"
        const val EXTRA_USER_AGENT = "user_agent"

        private const val TAG = "RecordingService"
        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 1001
        private const val NOTIF_DONE_ID = 1002

        const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }

    private var session: FFmpegSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var outputFile: File? = null

    @Volatile private var stoppedByUser = false
    @Volatile private var busy = false
    private var lastNotifUpdate = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                // Siempre llamar startForeground enseguida
                startForegroundCompat(buildNotification("Iniciando..."))
                val url = intent.getStringExtra(EXTRA_URL)
                if (url.isNullOrBlank()) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (busy) return START_NOT_STICKY // ya hay una grabación en curso
                val referer = intent.getStringExtra(EXTRA_REFERER)
                val ua = intent.getStringExtra(EXTRA_USER_AGENT)?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_UA
                startRecording(url, referer, ua)
            }
            ACTION_STOP -> stopRecording()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------- Paso 1: resolver el enlace con yt-dlp (en segundo hilo) ----------

    private fun startRecording(pageUrl: String, referer: String?, ua: String) {
        busy = true
        stoppedByUser = false
        acquireLocks()
        showText("Buscando enlace con yt-dlp...")

        Thread {
            val inputs = resolveWithYtdlp(pageUrl, referer, ua)
            if (stoppedByUser) {
                finish("Grabación cancelada")
                return@Thread
            }
            launchFfmpeg(inputs, referer?.takeIf { it.isNotBlank() } ?: pageUrl, ua)
        }.start()
    }

    private fun resolveWithYtdlp(pageUrl: String, referer: String?, ua: String): List<String> {
        return try {
            Ytdl.init(applicationContext)
            val req = YoutubeDLRequest(pageUrl).apply {
                addOption("-g") // solo imprime el/los enlaces directos
                addOption("-f", "bv*+ba/b")
                addOption("--no-playlist")
                addOption("--user-agent", ua)
                if (!referer.isNullOrBlank()) addOption("--referer", referer)
            }
            val out = YoutubeDL.getInstance().execute(req).out
            val urls = out.lines().map { it.trim() }.filter { it.startsWith("http") }
            if (urls.isEmpty()) {
                CrashLogger.write(this, "yt-dlp no devolvió enlaces. Salida:\n${out.takeLast(1500)}")
                listOf(pageUrl)
            } else {
                Log.d(TAG, "yt-dlp devolvió ${urls.size} enlace(s)")
                urls.take(2) // video + audio por separado, si aplica
            }
        } catch (e: Throwable) {
            CrashLogger.write(this, "yt-dlp falló, uso la URL tal cual:\n${e.message}")
            listOf(pageUrl)
        }
    }

    // ---------- Paso 2: grabar con FFmpeg ----------

    private fun launchFfmpeg(inputs: List<String>, referer: String?, ua: String) {
        showText("Grabando...")

        val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val out = File(dir, "rec_$stamp.mp4")
        outputFile = out

        val args = mutableListOf("-y")
        inputs.forEach { u ->
            args += listOf("-user_agent", ua)
            if (!referer.isNullOrBlank()) args += listOf("-headers", "Referer: $referer\r\n")
            args += listOf(
                "-reconnect", "1",
                "-reconnect_streamed", "1",
                "-reconnect_delay_max", "5",
                "-rw_timeout", "15000000",
                "-i", u
            )
        }
        if (inputs.size == 2) {
            args += listOf("-map", "0:v:0", "-map", "1:a:0")
        }
        args += listOf(
            "-c", "copy",
            // Corrige el audio AAC (ADTS) del stream para que MP4 lo acepte
            "-bsf:a", "aac_adtstoasc",
            // MP4 fragmentado: si matan la app, el archivo sigue siendo reproducible
            "-movflags", "+frag_keyframe+empty_moov+default_base_moof",
            out.absolutePath
        )

        Log.d(TAG, "ffmpeg ${args.joinToString(" ")}")

        session = FFmpegKit.executeWithArgumentsAsync(
            args.toTypedArray(),
            { s -> onFinished(s) },
            { log -> Log.d("FFmpeg", log.message) },
            { stats -> updateNotification(stats.time.toLong()) }
        )
    }

    private fun stopRecording() {
        stoppedByUser = true
        val s = session
        if (s != null) {
            FFmpegKit.cancel(s.sessionId) // cierre limpio; onFinished hace el resto
        } else if (!busy) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        // Si está buscando el enlace, el hilo detecta stoppedByUser y cancela solo
    }

    private fun onFinished(s: Session) {
        val rc = s.returnCode
        val ok = stoppedByUser || ReturnCode.isSuccess(rc) || ReturnCode.isCancel(rc)

        if (!ok) {
            val tail = (s.allLogsAsString ?: "").takeLast(3000)
            CrashLogger.write(this, "FFmpeg falló (rc=$rc):\n$tail")
        }

        val f = outputFile
        var saved = false
        if (f != null && f.exists() && f.length() > 0) {
            saved = exportToMovies(f)
        }
        session = null
        finish(
            when {
                ok && saved -> "Grabación guardada en Películas/BgRecorder"
                ok -> "Grabación detenida"
                else -> "La grabación terminó con error (ver registro en la app)"
            }
        )
    }

    private fun finish(msg: String) {
        releaseLocks()
        busy = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("BgRecorderTorrent")
            .setContentText(msg)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_DONE_ID, n)
        stopSelf()
    }

    /** Copia el MP4 a Películas/BgRecorder para verlo desde la galería. */
    private fun exportToMovies(src: File): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, src.name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES + "/BgRecorder"
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return false
            resolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            src.delete()
            true
        } catch (e: Exception) {
            CrashLogger.write(this, "exportToMovies: ${e.stackTraceToString()}")
            false
        }
    }

    // ---------- Bloqueos para que no se duerma la CPU ni el Wi-Fi ----------

    private fun acquireLocks() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BgRecorder::rec").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)
        }
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else
            @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "BgRecorder::wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Throwable) {}
        try { wifiLock?.takeIf { it.isHeld }?.release() } catch (_: Throwable) {}
        wakeLock = null
        wifiLock = null
    }

    // ---------- Notificación ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "Grabación", NotificationManager.IMPORTANCE_LOW
            )
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopPi = PendingIntent.getService(
            this, 0,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openPi = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 1, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Grabando...")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Detener", stopPi)
            .build()
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun showText(text: String) {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIF_ID, buildNotification(text))
    }

    private fun updateNotification(timeMs: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotifUpdate < 3000) return
        lastNotifUpdate = now
        val s = timeMs / 1000
        val t = String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
        showText("Tiempo grabado: $t")
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
    }
}
