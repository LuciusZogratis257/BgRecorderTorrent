package com.bgrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.widget.Toast

class RecordingService : Service() {
    private val CHANNEL_ID = "RecordingChannel"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        crearCanalDeNotificacion()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // ESTO ES LO QUE FALTABA: Mostrar la notificación obligatoria
        val notificacion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Grabadora en Segundo Plano")
                .setContentText("La grabación está activa...")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .build()
        } else {
            Notification.Builder(this)
                .setContentTitle("Grabadora en Segundo Plano")
                .setContentText("La grabación está activa...")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .build()
        }
        
        startForeground(1, notificacion) // Esta línea evita que la app se cierre

        Toast.makeText(this, "Servicio de grabación activo", Toast.LENGTH_SHORT).show()
        return START_STICKY
    }

    private fun crearCanalDeNotificacion() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val canal = NotificationChannel(
                CHANNEL_ID,
                "Canal de Grabación",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(canal)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Toast.makeText(this, "Grabación detenida", Toast.LENGTH_SHORT).show()
    }
}
