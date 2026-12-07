package com.bgrecorder

import android.net.Uri

/**
 * Convierte una lista HLS de doppiocdn (LL-HLS con el marcador falso "media.mp4"
 * y las direcciones reales en #EXT-X-MOUFLON:URI) en una lista HLS normal.
 */
object MouflonFix {

    private const val TAG_URI = "#EXT-X-MOUFLON:URI:"

    fun esMouflon(texto: String) = texto.contains("#EXT-X-MOUFLON:")

    /**
     * @param original  lista tal cual llega del CDN
     * @param urlLista  URL de la lista (base para resolver rutas relativas)
     * @param urlLocal  URL del proxy, p. ej. http://127.0.0.1:1234/live.m3u8
     * @param proxiar   true = los segmentos también pasan por el proxy
     */
    fun reescribir(original: String, urlLista: String, urlLocal: String, proxiar: Boolean): String {
        val lineas = original.lines()
        val esMaster = original.contains("#EXT-X-STREAM-INF")

        // 1. Direcciones reales de segmentos COMPLETOS, en orden (las _part se descartan).
        val reales = ArrayList<String>()
        for (l in lineas) {
            val t = l.trim()
            if (!t.startsWith(TAG_URI)) continue
            val u = t.substring(TAG_URI.length).trim()
            if (u.isEmpty() || u.contains("_part")) continue
            val abs = absoluta(u, urlLista)
            reales.add(if (proxiar) aTravesDe(abs, urlLocal) else abs)
        }
        // NOTA: se ha eliminado el antiguo "if (reales.isEmpty()) return original"
        // porque impedía reescribir los masters, que no tienen segmentos.

        // 2. Reconstrucción, en dos fases para no desalinear nada.
        val salida = StringBuilder()
        var extinf: String? = null
        var esperandoVariante = false
        var idx = 0
        var variantes = 0

        for (l in lineas) {
            val t = l.trim()
            if (t.isEmpty()) continue
            when {
                t.startsWith("#EXT-X-MOUFLON:") -> {}
                t.startsWith("#EXT-X-PART:") -> {}
                t.startsWith("#EXT-X-PRELOAD-HINT") -> {}
                t.startsWith("#EXT-X-RENDITION-REPORT") -> {}
                t.startsWith("#EXT-X-SERVER-CONTROL") -> {}
                t.startsWith("#EXT-X-PART-INF") -> {}

                t.startsWith("#EXT-X-STREAM-INF") -> {
                    salida.append(t).append('\n')
                    esperandoVariante = true
                }
                t.startsWith("#EXTINF") -> extinf = t
                t.startsWith("#") -> salida.append(t).append('\n')

                esperandoVariante -> {
                    salida.append(urlLocal).append("?v=")
                        .append(Uri.encode(absoluta(t, urlLista))).append('\n')
                    esperandoVariante = false
                    variantes++
                }
                else -> {
                    if (idx < reales.size) {
                        extinf?.let { salida.append(it).append('\n') }
                        extinf = null
                        salida.append(reales[idx]).append('\n')
                        idx++
                    }
                }
            }
        }

        if (idx == 0 && variantes == 0) return original
        return salida.toString()
    }

    private fun aTravesDe(url: String, urlLocal: String) =
        urlLocal + "?s=" + Uri.encode(url)

    private fun absoluta(u: String, base: String): String =
        if (u.startsWith("http://") || u.startsWith("https://")) u
        else try { java.net.URI(base).resolve(u).toString() } catch (e: Exception) { u }
}
