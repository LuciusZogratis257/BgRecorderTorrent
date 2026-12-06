package com.bgrecorder

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.ServiceCompat
import java.io.File

class RecordingService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "projection_data"
        private const val CHANNEL_ID = "RecordingChannel"
        private const val NOTIF_ID = 1
    }

    private var projection: MediaProjection? = null
    private var mediaRecorder: MediaRecorder? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var archivoGrabacion: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        crearCanalDeNotificacion()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = intent?.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                it.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            else
                @Suppress("DEPRECATION") it.getParcelableExtra(EXTRA_DATA)
        }

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        // 1) Iniciar el servicio en primer plano
        val tipos = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        ServiceCompat.startForeground(this, NOTIF_ID, crearNotificacion(), tipos)

        // 2) Obtener la proyección y empezar a grabar de verdad
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(resultCode, data)
        
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, Handler(Looper.getMainLooper()))

        // 3) AQUÍ EMPIEZA LA MAGIA DE LA GRABACIÓN
        iniciarGrabacionReal()

        return START_NOT_STICKY
    }

    private fun iniciarGrabacionReal() {
        val projection = projection ?: return

        // Crear el archivo donde se guardará el video
        val nombreArchivo = "Grabacion_${System.currentTimeMillis()}.mp4"
        archivoGrabacion = File(getExternalFilesDir(null), nombreArchivo)

        // Configurar MediaRecorder
        mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }.apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(archivoGrabacion!!.absolutePath)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            
            // Obtener resolución de la pantalla
            val metrics = DisplayMetrics()
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                setVideoSize(bounds.width(), bounds.height())
            } else {
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getMetrics(metrics)
                setVideoSize(metrics.widthPixels, metrics.heightPixels)
            }
            
            setVideoFrameRate(30)
            setVideoEncodingBitRate(5 * 1024 * 1024) // 5 Mbps para buena calidad
            prepare()
        }

        // Crear la pantalla virtual y enlazarla al grabador
        virtualDisplay = projection.createVirtualDisplay(
            "GrabacionPantalla",
            mediaRecorder!!.surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            null,
            null
        )

        // ¡Arrancar!
        mediaRecorder?.start()
    }

    private fun crearNotificacion(): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Grabando Pantalla")
            .setContentText("La grabación en segundo plano está activa...")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

    private fun crearCanalDeNotificacion() {
        val canal = NotificationChannel(CHANNEL_ID, "Canal de Grabación", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(canal)
    }

    override fun onDestroy() {
        // Detener grabación al cerrar el servicio
        mediaRecorder?.stop()
        mediaRecorder?.release()
        mediaRecorder = null
        virtualDisplay?.release()
        virtualDisplay = null
        projection?.stop()
        projection = null
        super.onDestroy()
    }
}
