package com.bgrecorder

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val btn = Button(this)
        btn.text = "Iniciar Grabación en Segundo Plano"
        
        btn.setOnClickListener {
            pedirPermisosEIniciar()
        }
        setContentView(btn)
    }

    private fun pedirPermisosEIniciar() {
        val permisos = mutableListOf<String>()
        
        // Pedir permiso de micrófono
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permisos.add(Manifest.permission.RECORD_AUDIO)
        }
        
        // Pedir permiso de notificaciones (obligatorio en Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permisos.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (permisos.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, permisos.toTypedArray(), 101)
        } else {
            iniciarServicio()
        }
    }

    // Si el usuario acepta los permisos, iniciamos el servicio
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                iniciarServicio()
            } else {
                Toast.makeText(this, "Necesitas dar los permisos para grabar", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun iniciarServicio() {
        val intent = Intent(this, RecordingService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent) // Obligatorio para Android 8+
        } else {
            startService(intent)
        }
        Toast.makeText(this, "Grabación iniciada", Toast.LENGTH_SHORT).show()
    }
}
