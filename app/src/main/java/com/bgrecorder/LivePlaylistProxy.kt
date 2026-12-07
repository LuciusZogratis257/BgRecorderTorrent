package com.bgrecorder

import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Sirve la lista Mouflon ya reescrita a FFmpeg desde 127.0.0.1.
 * Solo escucha en loopback, puerto aleatorio, y se apaga con parar().
 */
class LivePlaylistProxy(
    private val lista: String,
    private val referer: String?
) {

    companion object {
        /** true = los segmentos también pasan por aquí (cookies y Referer garantizados). */
        const val PROXIAR_SEGMENTOS = false
    }

    private val cliente = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var servidor: ServerSocket? = null
    @Volatile private var puerto = 0

    val urlLocal: String get() = "http://127.0.0.1:$puerto/live.m3u8"

    fun arrancar() {
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        servidor = ss
        puerto = ss.localPort
        thread(name = "hls-proxy", isDaemon = true) {
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (e: Exception) { break }
                thread(isDaemon = true) { atender(s) }
            }
        }
    }

    fun parar() {
        try { servidor?.close() } catch (_: Exception) {}
        servidor = null
    }

    private fun atender(s: Socket) {
        try {
            s.use { sock ->
                sock.soTimeout = 25000
                val entrada = BufferedInputStream(sock.getInputStream())
                val peticion = leerLinea(entrada) ?: return
                while (true) {
                    val h = leerLinea(entrada) ?: break
                    if (h.isEmpty()) break
                }
                val ruta = peticion.split(' ').getOrNull(1) ?: return
                val salida = sock.getOutputStream()

                val destino = destinoDe(ruta)
                if (destino == null) {
                    responder(salida, 404, "text/plain", "no")
                    return
                }

                if (ruta.startsWith("/live.m3u8")) {
                    val cuerpo = try { obtener(destino) } catch (e: Exception) { null }
                    if (cuerpo == null) {
                        responder(salida, 502, "text/plain", "error")
                        return
                    }
                    val texto = if (MouflonFix.esMouflon(cuerpo))
                        MouflonFix.reescribir(cuerpo, destino, urlLocal, PROXIAR_SEGMENTOS)
                    else cuerpo
                    responder(salida, 200, "application/vnd.apple.mpegurl", texto)
                } else {
                    val bytes = try { obtenerBytes(destino) } catch (e: Exception) { null }
                    if (bytes == null) responder(salida, 502, "text/plain", "error")
                    else responderBytes(salida, 200, "video/mp4", bytes)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun destinoDe(ruta: String): String? {
        val q = ruta.substringAfter('?', "")
        if (q.isEmpty()) return lista
        for (par in q.split('&')) {
            if (par.startsWith("v=")) return Uri.decode(par.substring(2))
            if (par.startsWith("s=")) return Uri.decode(par.substring(2))
        }
        return lista
    }

    /** Quita los parámetros de recarga bloqueante, que aquí no usamos. */
    private fun limpiar(url: String): String {
        val i = url.indexOf('?')
        if (i < 0) return url
        val base = url.substring(0, i)
        val quedan = url.substring(i + 1).split('&')
            .filter { !it.startsWith("_HLS_") }
        return if (quedan.isEmpty()) base else base + "?" + quedan.joinToString("&")
    }

    private fun peticion(url: String): Request {
        val b = Request.Builder().url(limpiar(url))
            .header("User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Mobile Safari/537.36")
            .header("Accept", "*/*")
            .header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-cache")
        referer?.let {
            b.header("Referer", it)
            try {
                val o = java.net.URI(it)
                if (o.scheme != null && o.host != null) b.header("Origin", "${o.scheme}://${o.host}")
            } catch (_: Exception) {}
        }
        return b.build()
    }

    private fun obtener(url: String): String? =
        cliente.newCall(peticion(url)).execute().use { r ->
            if (!r.isSuccessful) null else r.body?.string()
        }

    private fun obtenerBytes(url: String): ByteArray? =
        cliente.newCall(peticion(url)).execute().use { r ->
            if (!r.isSuccessful) null else r.body?.bytes()
        }

    private fun responder(out: OutputStream, codigo: Int, tipo: String, cuerpo: String) =
        responderBytes(out, codigo, tipo, cuerpo.toByteArray())

    private fun responderBytes(out: OutputStream, codigo: Int, tipo: String, cuerpo: ByteArray) {
        val cab = "HTTP/1.1 $codigo ${if (codigo == 200) "OK" else "ERR"}\r\n" +
                "Content-Type: $tipo\r\n" +
                "Content-Length: ${cuerpo.size}\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n"
        out.write(cab.toByteArray())
        out.write(cuerpo)
        out.flush()
    }

    private fun leerLinea(entrada: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = entrada.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 2048) break
        }
        return sb.toString()
    }
}
