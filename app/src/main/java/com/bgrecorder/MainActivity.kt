package com.bgrecorder

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL

class MainActivity : AppCompatActivity() {

    private lateinit var campoUrl: EditText
    private lateinit var campoReferer: EditText

    // Si deniega notificaciones, la grabación igual funciona (solo no verá la notificación)
    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { iniciarDescarga() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (16 * resources.displayMetrics.density).toInt()

        campoUrl = EditText(this).apply {
    hint = "URL del stream, video o página (http/https)"
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
}

campoReferer = EditText(this).apply {
    hint = "Referer: página principal del sitio (opcional)"
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
}
        val btnIniciar = Button(this).apply {
            text = "Iniciar grabación en segundo plano"
            setOnClickListener { alPulsarIniciar() }
        }
        val btnDetener = Button(this).apply {
            text = "Detener y guardar"
            setOnClickListener {
                startService(
                    Intent(this@MainActivity, RecordingService::class.java)
                        .setAction(RecordingService.ACTION_STOP)
                )
            }
        }
        val btnActualizar = Button(this).apply {
            text = "Actualizar yt-dlp"
            setOnClickListener { actualizarYtdlp() }
        }
        val ayuda = TextView(this).apply {
            text = "Los archivos se guardan en Descargas/BgRecorder.\n" +
                    "Si una plataforma deja de funcionar, actualiza yt-dlp."
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(campoUrl)
            addView(campoReferer)
            addView(btnIniciar)
            addView(btnDetener)
            addView(btnActualizar)
            addView(ayuda)
        })

        // Enlace compartido desde otra app (navegador, etc.)
        if (intent?.action == Intent.ACTION_SEND) {
            val texto = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            Regex("https?://\\S+").find(texto)?.let { campoUrl.setText(it.value) }
        }
    }

    private fun alPulsarIniciar() {
        val necesitaPermiso = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        if (necesitaPermiso) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        else iniciarDescarga()
    }

    private fun iniciarDescarga() {
        val url = campoUrl.text.toString().trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "Ingresa un enlace que empiece con http:// o https://", Toast.LENGTH_LONG).show()
            return
        }
        val intent = Intent(this, RecordingService::class.java).apply {
    action = RecordingService.ACTION_START
    putExtra(RecordingService.EXTRA_URL, url)
    putExtra(RecordingService.EXTRA_REFERER, campoReferer.text.toString().trim())
        }
        }
        ContextCompat.startForegroundService(this, intent)
        Toast.makeText(this, "Grabación iniciada", Toast.LENGTH_SHORT).show()
    }

    private fun actualizarYtdlp() {
        Toast.makeText(this, "Actualizando yt-dlp...", Toast.LENGTH_SHORT).show()
        Thread {
            val mensaje = try {
                Ytdl.init(applicationContext)
                YoutubeDL.getInstance().updateYoutubeDL(applicationContext)
                "yt-dlp actualizado"
            } catch (e: Exception) {
                "No se pudo actualizar: ${e.message}"
            }
            runOnUiThread { Toast.makeText(this, mensaje, Toast.LENGTH_LONG).show() }
        }.start()
    }
}
