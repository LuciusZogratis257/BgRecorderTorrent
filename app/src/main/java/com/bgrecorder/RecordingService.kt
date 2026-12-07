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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request

class RecordingService : Service() {

    companion object {
        const val ACTION_START = "com.bgrecorder.START"
        const val ACTION_STOP = "com.bgrecorder.STOP"
        const val EXTRA_URL = "url"
        const val EXTRA_REFERER = "referer"
        const val EXTRA_USER_AGENT = "user_agent"
        const val EXTRA_ORIGIN = "origin"
        const val EXTRA_COOKIES = "cookies"
        const val EXTRA_DIRECT = "direct"

        private const val TAG = "RecordingService"
        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 1001
        private const val NOTIF_DONE_ID = 1002
        private const val NO_DATA_TIMEOUT_MS = 45_000L

        const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        /** True si el enlace ya apunta a un archivo/lista de video (no hace falta yt-dlp). */
        fun looksLikeMedia(url: String): Boolean {
            val p = url.substringBefore('?').substringBefore('#').lowercase()
            return p.endsWith(".m3u8") || p.endsWith(".mpd") || p.endsWith(".mp4") ||
                p.endsWith(".webm") || p.endsWith(".flv") || p.endsWith(".m4v") ||
                p.endsWith(".mov") || p.endsWith(".mkv") || p.endsWith(".ts")
        }
    }

    @Volatile private var session: FFmpegSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var outputFile: File? = null

    /** Servidor local que sirve la lista Mouflon ya reescrita, si hace falta. */
    @Volatile private var proxy: LivePlaylistProxy? = null

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    private val handler = Handler(Looper.getMainLooper())
    private val finalizing = AtomicBoolean(false)

    @Volatile private var stoppedByUser = false
    @Volatile private var noDataAbort = false
    @Volatile private var busy = false
    @Volatile private var gen = 0
    @Volatile private var currentText = "Iniciando..."
    @Volatile private var lastTimeMs = 0L
    private var recStart = 0L

    // Actualiza la notificación con tiempo y MB reales del archivo
    private val ticker = object : Runnable {
        override fun run() {
            if (!busy || session == null) return
            val len = outputFile?.length() ?: 0L
            val elapsed = SystemClock.elapsedRealtime() - recStart
            if (len == 0L && elapsed > NO_DATA_TIMEOUT_MS && !stoppedByUser) {
                noDataAbort = true
                stopRecording()
                return
            }
            val mb = len / 1048576.0
            val s = lastTimeMs / 1000
            val t = String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
            showText(String.format(Locale.US, "Grabando %s · %.1f MB", t, mb))
            handler.postDelayed(this, 3000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                // Siempre llamar startForeground enseguida, conservando el texto actual
                startForegroundCompat(buildNotification(currentText))
                val url = intent.getStringExtra(EXTRA_URL)
                if (url.isNullOrBlank()) {
                    if (!busy) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                    return START_NOT_STICKY
                }
                if (busy) {
                    Toast.makeText(
                        this, "Ya hay una grabación en curso. Toca Detener primero.",
                        Toast.LENGTH_LONG
                    ).show()
                    return START_NOT_STICKY
                }
                val referer = intent.getStringExtra(EXTRA_REFERER)
                val origin = intent.getStringExtra(EXTRA_ORIGIN)
                val cookies = intent.getStringExtra(EXTRA_COOKIES)
                val ua = intent.getStringExtra(EXTRA_USER_AGENT)?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_UA
                val direct = intent.getBooleanExtra(EXTRA_DIRECT, false) || looksLikeMedia(url)
                startRecording(url, referer, origin, cookies, ua, direct)
            }
            ACTION_STOP -> stopRecording()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------- Paso 1: obtener el enlace (directo, o con yt-dlp) ----------

    private fun startRecording(
        url: String, referer: String?, origin: String?,
        cookies: String?, ua: String, direct: Boolean
    ) {
        busy = true
        stoppedByUser = false
        noDataAbort = false
        finalizing.set(false)
        lastTimeMs = 0L
        val myGen = ++gen
        acquireLocks()
        showText(if (direct) "Conectando..." else "Buscando enlace con yt-dlp...")

        Thread {
            val inputs = if (direct) listOf(url) else resolveWithYtdlp(url, referer, cookies, ua)
            if (myGen != gen) return@Thread // esta grabación ya fue cancelada
            if (stoppedByUser) {
                finish("Grabación cancelada")
                return@Thread
            }
            if (inputs.isEmpty()) {
                finish("No se pudo obtener el enlace. Prueba con el navegador interno.")
                return@Thread
            }
            val ref = referer?.takeIf { it.isNotBlank() } ?: if (direct) null else url
            // Las listas Mouflon (doppiocdn y similares) se sirven reescritas desde aquí
            val reales = inputs.map { proxiarSiMouflon(it, ref, ua) }
            if (myGen != gen) return@Thread
            launchFfmpeg(reales, buildHeaders(ref, origin, cookies), ua)
        }.start()
    }

    /** Quita los parámetros de recarga bloqueante, que congelados dan 400. */
    private fun sinRecarga(url: String): String {
        val i = url.indexOf('?')
        if (i < 0) return url
        val quedan = url.substring(i + 1).split('&').filter { !it.startsWith("_HLS_") }
        return if (quedan.isEmpty()) url.substring(0, i)
        else url.substring(0, i) + "?" + quedan.joinToString("&")
    }

    private fun proxiarSiMouflon(u: String, referer: String?, ua: String): String {
        if (!u.contains(".m3u8", true)) return u
        val limpia = sinRecarga(u)
        var texto: String? = null
        var estado = -1
        try {
            val req = Request.Builder()
                .url(limpia)
                .header("User-Agent", ua)
                .header("Referer", referer ?: limpia)
                .header("Cache-Control", "no-cache")
                .build()
            http.newCall(req).execute().use { r ->
                estado = r.code
                if (r.isSuccessful) texto = r.body?.string()
            }
        } catch (e: Throwable) {
            CrashLogger.write(this, "Lista inaccesible: ${e.message}\n$limpia")
        }

        val t = texto
        // Lista normal: se deja como está
        if (t != null && !MouflonFix.esMouflon(t)) return limpia
        // Sin lectura y sin pinta de doppiocdn: no hay nada que reescribir
        if (t == null && !limpia.contains("doppiocdn")) return limpia

        CrashLogger.write(this, "Proxy de lista (HTTP $estado)\n$limpia")
        synchronized(this) {
            try { proxy?.parar() } catch (_: Throwable) {}
            val p = LivePlaylistProxy(limpia, referer)
            p.arrancar()
            proxy = p
            return p.urlLocal
        }
    }

    private fun resolveWithYtdlp(
        pageUrl: String, referer: String?, cookies: String?, ua: String
    ): List<String> {
        return try {
            Ytdl.init(applicationContext)
            val req = YoutubeDLRequest(pageUrl).apply {
                addOption("-g") // solo imprime el/los enlaces directos
                addOption("-f", "bv*+ba/b")
                addOption("--no-playlist")
                addOption("--user-agent", ua)
                if (!referer.isNullOrBlank()) addOption("--referer", referer)
                if (!cookies.isNullOrBlank()) addOption("--add-header", "Cookie:$cookies")
            }
            val out = YoutubeDL.getInstance().execute(req).out
            val urls = out.lines().map { it.trim() }.filter { it.startsWith("http") }
            if (urls.isEmpty()) {
                CrashLogger.write(this, "yt-dlp no devolvió enlaces. Salida:\n${out.takeLast(1500)}")
            }
            urls.take(2) // video + audio por separado, si aplica
        } catch (e: Throwable) {
            CrashLogger.write(this, "yt-dlp falló:\n${e.message}")
            emptyList()
        }
    }

    private fun buildHeaders(referer: String?, origin: String?, cookies: String?): String {
        val sb = StringBuilder()
        if (!referer.isNullOrBlank()) sb.append("Referer: ").append(referer).append("\r\n")
        if (!origin.isNullOrBlank()) sb.append("Origin: ").append(origin).append("\r\n")
        if (!cookies.isNullOrBlank()) sb.append("Cookie: ").append(cookies).append("\r\n")
        return sb.toString()
    }

    // ---------- Paso 2: grabar con FFmpeg a .ts (resistente a cortes) ----------

    private fun launchFfmpeg(inputs: List<String>, headers: String, ua: String) {
        showText("Conectando con el stream...")

        val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val out = File(dir, "rec_$stamp.ts")
        outputFile = out

        val args = mutableListOf("-y")
        inputs.forEach { u ->
            args += listOf("-user_agent", ua)
            if (headers.isNotEmpty()) args += listOf("-headers", headers)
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
            "-f", "mpegts",
            out.absolutePath
        )

        Log.d(TAG, "ffmpeg ${args.joinToString(" ")}")

        recStart = SystemClock.elapsedRealtime()
        session = FFmpegKit.executeWithArgumentsAsync(
            args.toTypedArray(),
            { s -> onFinished(s) },
            { log -> Log.d("FFmpeg", log.message) },
            { stats -> lastTimeMs = stats.time.toLong() }
        )
        handler.post(ticker)
    }

    private fun stopRecording() {
        stoppedByUser = true
        val s = session
        if (s != null) {
            showText("Deteniendo...")
            FFmpegKit.cancel(s.sessionId)
            // Si FFmpeg no responde en 6 s, se fuerza el cierre
            handler.postDelayed({ if (busy && session != null) forceStop() }, 6000)
        } else if (busy) {
            showText("Cancelando...")
            handler.postDelayed({
                if (busy && session == null) {
                    gen++
                    finish("Grabación cancelada")
                }
            }, 8000)
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun forceStop() {
        try { FFmpegKit.cancel() } catch (_: Throwable) {}
        if (!finalizing.compareAndSet(false, true)) return
        session = null
        val ts = outputFile
        Thread { postProcess(ts, true) }.start()
    }

    private fun onFinished(s: Session) {
        if (!finalizing.compareAndSet(false, true)) return
        val rc = s.returnCode
        val ok = stoppedByUser || ReturnCode.isSuccess(rc) || ReturnCode.isCancel(rc)

        if (!ok) {
            val tail = (s.allLogsAsString ?: "").takeLast(3000)
            CrashLogger.write(this, "FFmpeg terminó con error (rc=$rc):\n$tail")
        }
        session = null

        val ts = outputFile
        // La conversión se hace en otro hilo para no bloquear el callback
        Thread { postProcess(ts, ok) }.start()
    }

    // ---------- Paso 3: convertir .ts a MP4 normal y guardarlo en la galería ----------

    private fun remux(ts: File, mp4: File, withBsf: Boolean): Session {
        val a = mutableListOf("-y", "-i", ts.absolutePath, "-c", "copy")
        if (withBsf) a += listOf("-bsf:a", "aac_adtstoasc")
        a += listOf("-movflags", "+faststart", mp4.absolutePath)
        return FFmpegKit.executeWithArguments(a.toTypedArray())
    }

    private fun postProcess(ts: File?, ok: Boolean) {
        if (ts == null || !ts.exists() || ts.length() == 0L) {
            ts?.delete()
            finish(
                when {
                    noDataAbort -> "Ese enlace no envió datos en 45 s. Prueba con otro."
                    ok -> "Grabación detenida (no se guardaron datos)"
                    else -> "La grabación terminó con error (ver registro en la app)"
                }
            )
            return
        }

        showText("Convirtiendo a MP4...")
        val mp4 = File(ts.parentFile, ts.nameWithoutExtension + ".mp4")

        var res = remux(ts, mp4, withBsf = true)
        if (!ReturnCode.isSuccess(res.returnCode)) {
            mp4.delete()
            // Si el audio no es AAC, el filtro falla: se reintenta sin él
            res = remux(ts, mp4, withBsf = false)
        }
        val remuxOk = ReturnCode.isSuccess(res.returnCode) && mp4.exists() && mp4.length() > 0

        val saved: Boolean
        val formato: String
        if (remuxOk) {
            ts.delete()
            saved = exportToMovies(mp4, "video/mp4")
            formato = "MP4"
        } else {
            CrashLogger.write(
                this,
                "Falló la conversión a MP4 (guardo el .ts):\n" +
                    (res.allLogsAsString ?: "").takeLast(2000)
            )
            mp4.delete()
            saved = exportToMovies(ts, "video/MP2T")
            formato = "TS (ábrelo con VLC)"
        }

        finish(
            if (saved) "Grabación guardada en Películas/BgRecorder ($formato)"
            else "No se pudo guardar la grabación (ver registro en la app)"
        )
    }

    private fun finish(msg: String) {
        busy = false
        try { proxy?.parar() } catch (_: Throwable) {}
        proxy = null
        handler.removeCallbacks(ticker)
        releaseLocks()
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

    /** Copia el archivo a Películas/BgRecorder para verlo desde la galería. */
    private fun exportToMovies(src: File, mime: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, src.name)
                put(MediaStore.Video.Media.MIME_TYPE, mime)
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
    if (!busy) return // evita que reaparezca la notificación tras terminar
    currentText = text
     (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
        .notify(NOTIF_ID, buildNotification(text))
}

override fun onDestroy() {
    try { proxy?.parar() } catch (_: Throwable) {}
    proxy = null
    handler.removeCallbacksAndMessages(null)
    releaseLocks()
    super.onDestroy()
}
}
