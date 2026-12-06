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
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.text.format.Formatter
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.libtorrent4j.AlertListener
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.alerts.TorrentErrorAlert
import org.libtorrent4j.alerts.TorrentFinishedAlert
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class TorrentService : Service() {

    companion object {
        const val ACTION_START = "com.bgrecorder.torrent.action.START"
        const val ACTION_STOP_ALL = "com.bgrecorder.torrent.action.STOP_ALL"
        const val EXTRA_MAGNET = "extra_magnet"
        const val EXTRA_TORRENT_FILE_PATH = "extra_torrent_file_path"
        private const val CHANNEL_ID = "TorrentChannel"
        private const val NOTIF_ID = 10
        private const val TIMEOUT_MAGNET_SEGUNDOS = 30
    }

    private lateinit var session: SessionManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    // Registro propio de torrents activos: infohash (texto) -> handle y nombre visible
    private val handlesActivos = ConcurrentHashMap<String, TorrentHandle>()
    private val nombresPorHash = ConcurrentHashMap<String, String>()
    private var ultimaActualizacion = 0L

    private val listener = object : AlertListener {
        override fun types(): IntArray? = null // escuchar todas las alertas

        override fun alert(a: Alert<*>) {
            // Registra cualquier torrent del que recibamos una alerta propia
            if (a is TorrentAlert<*>) {
                val h = a.handle()
                val hash = h.infoHash().toString()
                handlesActivos.putIfAbsent(hash, h)
            }

            when (a.type()) {
                AlertType.TORRENT_FINISHED -> {
                    val h = (a as TorrentFinishedAlert).handle()
                    onTorrentTerminado(h)
                }
                AlertType.TORRENT_ERROR -> {
                    val ta = a as TorrentErrorAlert
                    actualizarNotificacion("Error en torrent: ${ta.error().message}")
                }
                AlertType.STATE_UPDATE, AlertType.BLOCK_FINISHED -> {
                    val ahora = SystemClock.elapsedRealtime()
                    if (ahora - ultimaActualizacion > 2000) {
                        ultimaActualizacion = ahora
                        actualizarProgreso()
                    }
                }
                else -> {}
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val canal = NotificationChannel(CHANNEL_ID, "Torrents", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(canal)

        session = SessionManager()
        session.addListener(listener)

        val settings = SettingsPack().apply {
            downloadRateLimit(0) // sin límite; cambia a bytes/seg si quieres topar
            uploadRateLimit(256 * 1024)
            activeDownloads(4)
            activeSeeds(4)
        }
        session.start(SessionParams(settings))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_ALL) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START) {
            return START_NOT_STICKY
        }

        ServiceCompat.startForeground(
            this, NOTIF_ID, notificacion("Preparando torrent..."),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        adquirirLocks()

        val dirDescarga = dirTorrents()
        dirDescarga.mkdirs()

        val magnet = intent.getStringExtra(EXTRA_MAGNET)?.trim()
        val rutaTorrent = intent.getStringExtra(EXTRA_TORRENT_FILE_PATH)?.trim()

        scope.launch {
            try {
                when {
                    !magnet.isNullOrBlank() -> agregarMagnet(magnet, dirDescarga)
                    !rutaTorrent.isNullOrBlank() -> agregarArchivo(rutaTorrent, dirDescarga)
                    else -> throw IllegalArgumentException("Falta el magnet o el archivo .torrent")
                }
            } catch (e: Exception) {
                avisoFinal("Error: ${e.message ?: e.javaClass.simpleName}")
                if (handlesActivos.isEmpty()) stopSelf()
            }
        }

        return START_STICKY
    }

    // ---------- Agregar torrents ----------

    private fun agregarMagnet(magnet: String, dirDescarga: File) {
        require(magnet.startsWith("magnet:?")) { "No es un enlace magnet válido" }
        actualizarNotificacion("Resolviendo magnet...")

        val datos = session.fetchMagnet(magnet, TIMEOUT_MAGNET_SEGUNDOS, null)
            ?: throw IllegalStateException("No se pudo resolver el magnet (sin peers o expiró el tiempo de espera)")

        val ti = TorrentInfo(datos)
        nombresPorHash[ti.infoHash().toString()] = ti.name()
        session.download(ti, dirDescarga)
    }

    private fun agregarArchivo(rutaTorrent: String, dirDescarga: File) {
        val ti = TorrentInfo(File(rutaTorrent))
        nombresPorHash[ti.infoHash().toString()] = ti.name()
        session.download(ti, dirDescarga)
    }

    private fun dirTorrents(): File =
        File(getExternalFilesDir(null), "torrents_tmp")

    // ---------- Progreso y finalización ----------

    private fun actualizarProgreso() {
        val torrents = handlesActivos.values
        if (torrents.isEmpty()) return

        val activo = torrents.firstOrNull { !it.status().isFinished }
        if (activo == null) {
            actualizarNotificacion("Sembrando / completado")
            return
        }
        val s = activo.status()
        val pct = (s.progress() * 100).toInt()
        val bajada = Formatter.formatShortFileSize(this, s.downloadRate().toLong()) + "/s"
        val restantes = torrents.count { !it.status().isFinished }
        actualizarNotificacion("$pct% · $bajada · $restantes pendiente(s)")
    }

    private fun onTorrentTerminado(h: TorrentHandle) {
        val hash = h.infoHash().toString()
        val nombre = nombresPorHash[hash] ?: h.name.ifBlank { "torrent" }
        copiarAPublico(h)
        avisoFinal("Completado: $nombre")
        session.remove(h) // ya no hace falta seguir compartiéndolo; quita esta línea si quieres seguir sembrando
        handlesActivos.remove(hash)
        nombresPorHash.remove(hash)
        if (handlesActivos.isEmpty()) stopSelf()
    }

    // Copia los archivos ya completos del torrent a Descargas/BgRecorderTorrent (visible fuera de la app)
    private fun copiarAPublico(h: TorrentHandle) {
        val ti = h.torrentFile() ?: return
        val base = dirTorrents()
        for (i in 0 until ti.numFiles()) {
            val rel = ti.files().filePath(i, 0) 
            val origen = File(base, rel)
            if (!origen.exists()) continue
            try {
                origen.inputStream().use { input ->
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, origen.name)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/BgRecorderTorrent")
                        }
                    }
                    val uri: Uri? = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                    )
                    uri?.let { contentResolver.openOutputStream(it)?.use { out -> input.copyTo(out) } }
                }
            } catch (e: Exception) {
                // No interrumpir el resto de archivos por un fallo en uno
            }
        }
    }

    // ---------- Notificaciones y locks ----------

    private fun actualizarNotificacion(texto: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notificacion(texto))
    }

    private fun notificacion(texto: String): Notification {
        val detener = PendingIntent.getService(
            this, 0,
            Intent(this, TorrentService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Torrents en segundo plano")
            .setContentText(texto)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Detener todo", detener)
            .build()
    }

    private fun avisoFinal(texto: String) {
        val n = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("BgRecorderTorrent")
            .setContentText(texto)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID + 1, n)
    }

    @Suppress("DEPRECATION")
    private fun adquirirLocks() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BgRecorder::Torrent")
            .apply { acquire(12 * 60 * 60 * 1000L) }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "BgRecorder::TorrentWifi")
            .apply { acquire() }
    }

    private fun liberarLocks() {
        if (wakeLock?.isHeld == true) wakeLock?.release()
        if (wifiLock?.isHeld == true) wifiLock?.release()
        wakeLock = null
        wifiLock = null
    }

    override fun onDestroy() {
        session.removeListener(listener)
        session.stop()
        scope.cancel()
        liberarLocks()
        super.onDestroy()
    }
}
