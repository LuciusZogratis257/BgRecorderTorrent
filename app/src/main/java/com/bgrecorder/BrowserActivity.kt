package com.bgrecorder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class BrowserActivity : AppCompatActivity() {

    private class Found(
        val url: String,
        val pageUrl: String,
        val referer: String?,
        val origin: String?
    )

    private lateinit var webView: WebView
    private lateinit var campoDir: EditText
    private lateinit var btnEnlaces: Button

    private val encontrados = LinkedHashMap<String, Found>()
    @Volatile private var paginaActual: String = ""
    private var pendiente: Found? = null

    // Nombres que indican un trocito del stream, no el video completo
    private val regexFragmento =
        Regex("(^|[_\\-.])(part|seg|segment|chunk|frag|fragment|init)")

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        pendiente?.let { grabar(it) }
        pendiente = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (6 * resources.displayMetrics.density).toInt()

        campoDir = EditText(this).apply {
            hint = "Dirección o búsqueda"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    cargar(text.toString())
                    true
                } else false
            }
        }
        val btnIr = Button(this).apply {
            text = "Ir"
            setOnClickListener { cargar(campoDir.text.toString()) }
        }
        val barraSuperior = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(pad, pad, pad, pad)
            addView(
                campoDir,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(btnIr)
        }

        CookieManager.getInstance().setAcceptCookie(true)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.userAgentString = RecordingService.DEFAULT_UA
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?, request: WebResourceRequest?
                ): Boolean {
                    val s = request?.url?.scheme
                    return s != "http" && s != "https"
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    paginaActual = url.orEmpty()
                    campoDir.setText(url.orEmpty())
                }

                override fun shouldInterceptRequest(
                    view: WebView?, request: WebResourceRequest?
                ): WebResourceResponse? {
                    revisar(request)
                    return null // deja que la página cargue normal
                }
            }
        }

        btnEnlaces = Button(this).apply {
            text = "Enlaces (0)"
            setOnClickListener { mostrarEnlaces() }
        }
        val btnLimpiar = Button(this).apply {
            text = "Limpiar"
            setOnClickListener {
                synchronized(encontrados) { encontrados.clear() }
                actualizarContador()
            }
        }
        val btnDetener = Button(this).apply {
            text = "Detener"
            setOnClickListener {
                startService(
                    Intent(this@BrowserActivity, RecordingService::class.java)
                        .setAction(RecordingService.ACTION_STOP)
                )
            }
        }
        val barraInferior = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(pad, pad, pad, pad)
            addView(btnEnlaces, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(btnLimpiar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(btnDetener, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(barraSuperior)
            addView(
                webView,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            )
            addView(barraInferior)
        })

        onBackPressedDispatcher.addCallback(this) {
            if (webView.canGoBack()) webView.goBack() else this@BrowserActivity.finish()
        }

        val inicio = intent.getStringExtra("url")?.takeIf { it.isNotBlank() }
            ?: "https://www.google.com"
        cargar(inicio)
    }

    private fun cargar(entrada: String) {
        val t = entrada.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.contains(".") && !t.contains(" ") -> "https://$t"
            else -> "https://www.google.com/search?q=" + Uri.encode(t)
        }
        webView.loadUrl(url)
    }

    // ---------- Detección de enlaces de video ----------

    private fun rutaSinQuery(url: String): String =
        url.substringBefore('?').substringBefore('#').lowercase()

    /** Lista de reproducción (.m3u8 / .mpd): es lo que conviene grabar. */
    private fun esLista(url: String): Boolean {
        val p = rutaSinQuery(url)
        return p.endsWith(".m3u8") || p.endsWith(".mpd")
    }

    /** Trocito de un stream (part, seg, chunk...): no sirve solo. */
    private fun esFragmento(url: String): Boolean {
        val nombre = (Uri.parse(url).lastPathSegment ?: "").lowercase()
        return regexFragmento.containsMatchIn(nombre)
    }

    private fun pareceMedia(url: String): Boolean {
        if (!url.startsWith("http")) return false
        if (esLista(url)) return true
        val p = rutaSinQuery(url)
        val esArchivo = p.endsWith(".mp4") || p.endsWith(".webm") ||
            p.endsWith(".flv") || p.endsWith(".m4v")
        return esArchivo && !esFragmento(url)
    }

    // Se ejecuta en un hilo de fondo
    private fun revisar(request: WebResourceRequest?) {
        val r = request ?: return
        val url = r.url.toString()
        if (!pareceMedia(url)) return
        synchronized(encontrados) {
            // Las listas se identifican sin el token; se guarda la más reciente
            val clave = if (esLista(url)) url.substringBefore('?') else url
            if (!esLista(url) && encontrados.containsKey(clave)) return
            if (!encontrados.containsKey(clave) && encontrados.size >= 80) {
                val viejo = encontrados.entries
                    .firstOrNull { !esLista(it.value.url) }?.key ?: return
                encontrados.remove(viejo)
            }
            val h = r.requestHeaders ?: emptyMap()
            val pagina = paginaActual
            val ref = h["Referer"] ?: h["referer"] ?: pagina.ifBlank { null }
            val origin = h["Origin"] ?: h["origin"] ?: origenDe(pagina)
            encontrados.remove(clave) // lo mueve al final = más reciente
            encontrados[clave] = Found(url, pagina, ref, origin)
        }
        runOnUiThread { actualizarContador() }
    }

    private fun origenDe(pagina: String): String? =
        try {
            val u = Uri.parse(pagina)
            if (u.scheme != null && u.host != null) "${u.scheme}://${u.host}" else null
        } catch (_: Exception) {
            null
        }

    private fun actualizarContador() {
        val n = synchronized(encontrados) { encontrados.size }
        btnEnlaces.text = "Enlaces ($n)"
    }

    private fun etiqueta(url: String): String {
        val u = Uri.parse(url)
        val tipo = rutaSinQuery(url).substringAfterLast('.')
        val fin = (u.lastPathSegment ?: "").takeLast(40)
        val marca = if (esLista(url)) "[LISTA $tipo]" else "[$tipo]"
        return "$marca ${u.host.orEmpty()}\n…$fin"
    }

    private fun mostrarEnlaces() {
        val todos = synchronized(encontrados) { encontrados.values.toList() }.asReversed()
        if (todos.isEmpty()) {
            Toast.makeText(
                this,
                "Aún no se detectó ningún enlace. Reproduce el video en la página.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        // Primero las listas (.m3u8 / .mpd), luego el resto; lo más reciente arriba
        val lista = todos.filter { esLista(it.url) } + todos.filter { !esLista(it.url) }
        AlertDialog.Builder(this)
            .setTitle("Elige el enlace a grabar")
            .setItems(lista.map { etiqueta(it.url) }.toTypedArray()) { _, i ->
                pedirPermisoYGrabar(lista[i])
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    // ---------- Grabar ----------

    private fun pedirPermisoYGrabar(f: Found) {
        val falta = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (falta) {
            pendiente = f
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            grabar(f)
        }
    }

    private fun grabar(f: Found) {
        val cm = CookieManager.getInstance()
        val cookies = cm.getCookie(f.url)
            ?: if (f.pageUrl.isNotBlank()) cm.getCookie(f.pageUrl) else null
        val intent = Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_START
            putExtra(RecordingService.EXTRA_URL, f.url)
            putExtra(RecordingService.EXTRA_REFERER, f.referer ?: f.pageUrl)
            putExtra(RecordingService.EXTRA_ORIGIN, f.origin)
            putExtra(RecordingService.EXTRA_COOKIES, cookies)
            putExtra(RecordingService.EXTRA_DIRECT, true)
            putExtra(RecordingService.EXTRA_USER_AGENT, RecordingService.DEFAULT_UA)
        }
        ContextCompat.startForegroundService(this, intent)
        Toast.makeText(this, "Grabación iniciada", Toast.LENGTH_SHORT).show()
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
