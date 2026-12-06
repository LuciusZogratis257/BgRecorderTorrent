package com.bgrecorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private val permisosLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { resultados ->
        // Las notificaciones NO son obligatorias para arrancar; el micrófono sí
        if (resultados[Manifest.permission.RECORD_AUDIO] == true ||
            tienePermiso(Manifest.permission.RECORD_AUDIO)
        ) {
            pedirCapturaDePantalla()
        } else {
            Toast.makeText(this, "Necesitas dar permiso de micrófono", Toast.LENGTH_LONG).show()
        }
    }

    private val proyeccionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            iniciarServicio(result.resultCode, result.data!!)
        } else {
            Toast.makeText(this, "Permiso de captura de pantalla denegado", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val btn = Button(this).apply {
            text = "Iniciar Grabación en Segundo Plano"
            setOnClickListener { pedirPermisos() }
        }
        setContentView(btn)
    }

    private fun tienePermiso(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun pedirPermisos() {
        val faltan = mutableListOf<String>()
        if (!tienePermiso(Manifest.permission.RECORD_AUDIO)) {
            faltan.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !tienePermiso(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            faltan.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (faltan.isEmpty()) pedirCapturaDePantalla()
        else permisosLauncher.launch(faltan.toTypedArray())
    }

    private fun pedirCapturaDePantalla() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        proyeccionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun iniciarServicio(resultCode: Int, data: Intent) {
        val intent = Intent(this, RecordingService::class.java).apply {
            putExtra(RecordingService.EXTRA_RESULT_CODE, resultCode)
            putExtra(RecordingService.EXTRA_DATA, data)
        }
        ContextCompat.startForegroundService(this, intent)
        Toast.makeText(this, "Grabación iniciada", Toast.LENGTH_SHORT).show()
    }
}
