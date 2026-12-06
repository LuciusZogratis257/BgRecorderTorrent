package com.bgrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.text.format.Formatter
import androidx.core.app.ServiceCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class RecordingService : Service() {

    companion object {
        const val ACTION_START = "com.bgrecorder.action.START"
        const val ACTION_STOP = "com.bgrecorder.action.STOP"
        const val EXTRA_URL = "extra_url"
        private const val CHANNEL_ID = "DownloadChannel"
        private const val NOTIF_ID = 1
        private const val NOTIF_RESULT_ID = 2
        private const val YTDL_PROCESS_ID = "bgrec-extract"
        private val EXTENSIONES_DIRECTAS = listOf(
            ".m3u8", ".mp4", ".ts", ".webm", ".mkv", ".mp3", ".m4a", ".aac", ".ogg"
        )
        const val EXTRA_REFERER = "extra_referer"
private const val CHROME_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    private class Salida(val stream: OutputStream, val nombre: String, val uri: Uri?)

    private class PlaylistMedia(
        val secuenciaInicial: Long,
        val segmentos: List<String>,
        val duracionObjetivo: Int,
        val terminado: Boolean
    )

    @Volatile private var referer: String? = null

private val client = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .addInterceptor { chain ->
        val original = chain.request()
        val b = original.newBuilder()
        // Solo rellena lo que falte: si yt-dlp ya trajo sus cabeceras, se respetan
        if (original.header("User-Agent") == null) b.header("User-Agent", CHROME_UA)
        referer?.let { r ->
            if (original.header("Referer") == null) b.header("Referer", r)
            if (original.header("Origin") == null) {
                r.toHttpUrlOrNull()?.let { b.header("Origin", "${it.scheme}://${it.host}") }
            }
        }
        chain.proceed(b.build())
    }
    .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var bytesTotales = 0L
    private var ultimaActualizacion = 0L

    // Datos de la grabación actual (se rellenan al extraer con yt-dlp)
    @Volatile private var cabeceras: Map<String, String> = emptyMap()
    @Volatile private var titulo: String? = null
    @Volatile private var extExtraida: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val canal = NotificationChannel(CHANNEL_ID, "Descargas", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(canal)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Siempre llamar a startForeground primero (Android 14 exige el tipo declarado)
        ServiceCompat.startForeground(
            this, NOTIF_ID, notificacion("Preparando..."),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        val url = intent.getStringExtra(EXTRA_URL)?.trim().orEmpty()
        referer = intent.getStringExtra(EXTRA_REFERER)?.trim()?.takeIf { it.startsWith("http") }
        if (job?.isActive == true) return START_NOT_STICKY // ya hay una grabación en curso
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            stopSelf()
            return START_NOT_STICKY
        }

        bytesTotales = 0L
        adquirirLocks()

        job = scope.launch {
            try {
                val nombre = descargar(url)
                avisoFinal("Guardado en Descargas/BgRecorder: $nombre")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive) avisoFinal("Error: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    // ---------- Extracción con yt-dlp ----------

    private fun esEnlaceDirecto(url: String): Boolean {
        val ruta = url.substringBefore('?').lowercase(Locale.US)
        return EXTENSIONES_DIRECTAS.any { ruta.endsWith(it) }
    }

    // Devuelve la URL directa del stream y guarda cabeceras, título y extensión
    private fun resolverConYtdlp(pagina: String): String {
        actualizarNotificacionTexto("Extrayendo enlace...")
        Ytdl.init(applicationContext)

        val req = YoutubeDLRequest(pagina).apply {
            addOption("-j")
            addOption("--no-playlist")
            addOption("--no-warnings")
            // Un solo flujo con audio+video: HLS primero (directos), luego progresivo
            addOption("-f", "best[protocol^=m3u8]/best[protocol=https]/best[protocol=http]/best")
        }
        val resp = YoutubeDL.getInstance().execute(req, YTDL_PROCESS_ID, null)

        val linea = resp.out.lineSequence().firstOrNull { it.trimStart().startsWith("{") }
            ?: throw IOException("yt-dlp no devolvió datos")
        val json = JSONObject(linea)

        val directa = json.optString("url")
        if (directa.isBlank()) {
            throw IOException("El sitio solo ofrece audio y video por separado; formato no soportado")
        }

        titulo = json.optString("title").takeIf { it.isNotBlank() }
        extExtraida = json.optString("ext").takeIf { it.length in 2..4 }

        val mapa = mutableMapOf<String, String>()
        json.optJSONObject("http_headers")?.let { hs ->
            hs.keys().forEach { k -> mapa[k] = hs.optString(k) }
        }
        cabeceras = mapa
        return directa
    }

    // ---------- Descarga ----------

    private suspend fun descargar(entrada: String): String {
        cabeceras = emptyMap()
        titulo = null
        extExtraida = null

        val objetivo = if (esEnlaceDirecto(entrada)) entrada else resolverConYtdlp(entrada)
        currentCoroutineContext().ensureActive()
        actualizarNotificacionTexto("Conectando...")

        client.newCall(peticion(objetivo)).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val tipo = resp.header("Content-Type").orEmpty().lowercase(Locale.US).substringBefore(';').trim()
            val urlFinal = resp.request.url.toString()
            val esHls = urlFinal.substringBefore('?').endsWith(".m3u8", ignoreCase = true) ||
                    "mpegurl" in tipo
            return if (esHls) {
                grabarHls(urlFinal, resp.body?.string().orEmpty())
            } else {
                copiarDirecto(urlFinal, resp, tipo)
            }
        }
    }

    private suspend fun copiarDirecto(url: String, resp: Response, tipo: String): String {
        val body = resp.body ?: throw IOException("Respuesta vacía")
        val base = url.substringBefore('?').substringAfterLast('/')
        val extUrl = base.substringAfterLast('.', "")
        val ext = extExtraida ?: if (extUrl.length in 2..4) extUrl else extensionPorTipo(tipo)
        val nombreBase = titulo ?: base.substringBeforeLast('.', base).ifBlank { "descarga" }
        val salida = abrirSalida(
            nombreArchivo(nombreBase, ext),
            tipo.ifBlank { "application/octet-stream" }
        )
        try {
            val buf = ByteArray(64 * 1024)
            var ultimoFlush = SystemClock.elapsedRealtime()
            body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    salida.stream.write(buf, 0, n)
                    contar(n)
                    val ahora = SystemClock.elapsedRealtime()
                    if (ahora - ultimoFlush > 2000) {
                        salida.stream.flush()
                        ultimoFlush = ahora
                    }
                    currentCoroutineContext().ensureActive()
                }
            }
        } finally {
            cerrar(salida)
        }
        return salida.nombre
    }

    // ---------- HLS (VOD y directo, sin cifrado) ----------

    private suspend fun grabarHls(playlistUrl: String, textoInicial: String): String {
        var mediaUrl = playlistUrl
        var texto = textoInicial

        if (texto.contains("#EXT-X-STREAM-INF")) {
            mediaUrl = mejorVariante(playlistUrl, texto)
            texto = descargarTexto(mediaUrl)
        }
        if (texto.lineSequence().any { it.startsWith("#EXT-X-KEY") && !it.contains("METHOD=NONE") }) {
            throw IOException("El stream está cifrado; no está soportado")
        }

        val usaFmp4 = texto.contains("#EXT-X-MAP")
        val salida = abrirSalida(
            nombreArchivo(titulo ?: "stream", if (usaFmp4) "mp4" else "ts"),
            if (usaFmp4) "video/mp4" else "video/mp2t"
        )
        try {
            if (usaFmp4) {
                Regex("""#EXT-X-MAP:.*URI="([^"]+)"""").find(texto)?.let {
                    val init = descargarBytes(resolver(mediaUrl, it.groupValues[1]))
                    salida.stream.write(init)
                    contar(init.size)
                }
            }

            var ultimaSeq = -1L
            var fallos = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val pl = parsearMedia(texto)
                for ((i, uri) in pl.segmentos.withIndex()) {
                    val seq = pl.secuenciaInicial + i
                    if (seq > ultimaSeq) {
                        val datos = descargarBytes(resolver(mediaUrl, uri))
                        salida.stream.write(datos)
                        salida.stream.flush() // lo grabado queda en disco tras cada segmento
                        contar(datos.size)
                        ultimaSeq = seq
                    }
                }
                if (pl.terminado) break

                // Directo: esperar y recargar la lista
                var recargado = false
                while (!recargado) {
                    delay((pl.duracionObjetivo * 500L).coerceIn(1000L, 10000L))
                    try {
                        texto = descargarTexto(mediaUrl)
                        recargado = true
                        fallos = 0
                    } catch (e: IOException) {
                        currentCoroutineContext().ensureActive()
                        if (++fallos >= 5) throw e
                    }
                }
            }
        } finally {
            cerrar(salida)
        }
        return salida.nombre
    }

    private fun parsearMedia(texto: String): PlaylistMedia {
        var seq = 0L
        var dur = 6
        var fin = false
        val segs = mutableListOf<String>()
        for (linea in texto.lineSequence()) {
            val l = linea.trim()
            when {
                l.isEmpty() -> {}
                l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> seq = l.substringAfter(':').trim().toLongOrNull() ?: 0L
                l.startsWith("#EXT-X-TARGETDURATION:") -> dur = l.substringAfter(':').trim().toIntOrNull() ?: 6
                l.startsWith("#EXT-X-ENDLIST") -> fin = true
                l.startsWith("#") -> {}
                else -> segs.add(l)
            }
        }
        return PlaylistMedia(seq, segs, dur, fin)
    }

    private fun mejorVariante(base: String, texto: String): String {
        val lineas = texto.lines().map { it.trim() }
        var mejorBw = -1L
        var mejorUri: String? = null
        for (i in lineas.indices) {
            if (lineas[i].startsWith("#EXT-X-STREAM-INF")) {
                val bw = Regex("BANDWIDTH=(\\d+)").find(lineas[i])?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val uri = lineas.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                if (uri != null && bw > mejorBw) {
                    mejorBw = bw
                    mejorUri = uri
                }
            }
        }
        return resolver(base, mejorUri ?: throw IOException("No se encontraron variantes de calidad"))
    }

    // ---------- Red ----------

    private fun peticion(url: String): Request {
        val b = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) BgRecorder/1.0")
        for ((k, v) in cabeceras) {
            // Si se fija Accept-Encoding a mano, OkHttp deja de descomprimir gzip solo
            if (!k.equals("Accept-Encoding", ignoreCase = true)) b.header(k, v)
        }
        return b.build()
    }

    private fun resolver(base: String, ref: String): String =
        base.toHttpUrl().resolve(ref)?.toString() ?: throw IOException("URL inválida: $ref")

    private fun descargarTexto(url: String): String =
        client.newCall(peticion(url)).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            r.body?.string().orEmpty()
        }

    private suspend fun descargarBytes(url: String): ByteArray {
        var ultimo: IOException? = null
        repeat(3) {
            currentCoroutineContext().ensureActive()
            try {
                client.newCall(peticion(url)).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                    return r.body?.bytes() ?: ByteArray(0)
                }
            } catch (e: IOException) {
                ultimo = e
                delay(1000)
            }
        }
        throw ultimo ?: IOException("Fallo de descarga")
    }

    // ---------- Archivos ----------

    private fun nombreArchivo(base: String, ext: String): String {
        val limpio = base.take(60).replace(' ', '_').replace(Regex("[^\\p{L}\\p{N}._-]"), "_")
        val sello = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "${limpio}_$sello.$ext"
    }

    private fun extensionPorTipo(tipo: String) = when (tipo) {
        "video/mp4" -> "mp4"
        "video/mp2t" -> "ts"
        "video/webm" -> "webm"
        "audio/mpeg" -> "mp3"
        "audio/aac" -> "aac"
        "audio/mp4" -> "m4a"
        "audio/ogg" -> "ogg"
        else -> "bin"
    }

    private fun abrirSalida(nombre: String, mime: String): Salida {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, nombre)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/BgRecorder")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("No se pudo crear el archivo")
            val os = contentResolver.openOutputStream(uri)
                ?: throw IOException("No se pudo abrir el archivo")
            Salida(BufferedOutputStream(os, 256 * 1024), nombre, uri)
        } else {
            val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
            dir.mkdirs()
            Salida(BufferedOutputStream(FileOutputStream(File(dir, nombre)), 256 * 1024), nombre, null)
        }
    }

    private fun cerrar(s: Salida) {
        try { s.stream.flush() } catch (e: Exception) { }
        try { s.stream.close() } catch (e: Exception) { }
        s.uri?.let {
            val v = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            try { contentResolver.update(it, v, null, null) } catch (e: Exception) { }
        }
    }

    // ---------- Notificaciones y locks ----------

    private fun contar(n: Int) {
        bytesTotales += n
        val ahora = SystemClock.elapsedRealtime()
        if (ahora - ultimaActualizacion > 2000) {
            ultimaActualizacion = ahora
            actualizarNotificacionTexto(
                "Grabado: ${Formatter.formatShortFileSize(this, bytesTotales)}"
            )
        }
    }

    private fun actualizarNotificacionTexto(texto: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notificacion(texto))
    }

    private fun notificacion(texto: String): Notification {
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val abrir = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Grabando stream")
            .setContentText(texto)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setContentIntent(abrir)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Detener y guardar", stop)
            .build()
    }

    private fun avisoFinal(texto: String) {
        val n = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("BgRecorder")
            .setContentText(texto)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_RESULT_ID, n)
    }

    @Suppress("DEPRECATION")
    private fun adquirirLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BgRecorder::Descarga")
            .apply { acquire(6 * 60 * 60 * 1000L) }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "BgRecorder::Wifi")
            .apply { acquire() }
    }

    private fun liberarLocks() {
        if (wakeLock?.isHeld == true) wakeLock?.release()
        if (wifiLock?.isHeld == true) wifiLock?.release()
        wakeLock = null
        wifiLock = null
    }

    override fun onDestroy() {
        // Corta la extracción de yt-dlp si seguía en curso y las conexiones abiertas
        try { YoutubeDL.getInstance().destroyProcessById(YTDL_PROCESS_ID) } catch (e: Exception) { }
        client.dispatcher.cancelAll()
        // Espera breve para que el archivo se cierre y se guarde bien
        runBlocking { withTimeoutOrNull(3000) { job?.cancelAndJoin() } }
        scope.cancel()
        liberarLocks()
        super.onDestroy()
    }
                      }
