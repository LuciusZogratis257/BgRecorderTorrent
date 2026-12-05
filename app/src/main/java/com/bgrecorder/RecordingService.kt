package com.bgrecorder

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.widget.Toast

class RecordingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Toast.makeText(this, "Servicio de grabación activo", Toast.LENGTH_SHORT).show()
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        Toast.makeText(this, "Grabación detenida", Toast.LENGTH_SHORT).show()
    }
}
