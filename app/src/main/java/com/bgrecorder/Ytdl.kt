package com.bgrecorder

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL

object Ytdl {
    @Volatile
    private var listo = false

    // Extrae Python + yt-dlp la primera vez (tarda unos segundos). Llamar fuera del hilo principal.
    @Synchronized
    fun init(context: Context) {
        if (!listo) {
            YoutubeDL.getInstance().init(context.applicationContext)
            listo = true
        }
    }
}
