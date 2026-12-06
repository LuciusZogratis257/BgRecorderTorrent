package com.bgrecorder

import android.app.Application
import android.content.Context
import java.io.File
import java.util.Date

object CrashLogger {

    private fun file(ctx: Context) = File(ctx.filesDir, "crash_log.txt")

    fun install(ctx: Context) {
        val appCtx = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            write(appCtx, "CRASH en hilo ${thread.name}:\n${error.stackTraceToString()}")
            previous?.uncaughtException(thread, error)
        }
    }

    fun write(ctx: Context, text: String) {
        try {
            file(ctx).appendText("=== ${Date()} ===\n$text\n\n")
        } catch (_: Throwable) {
        }
    }

    fun read(ctx: Context): String =
        try {
            file(ctx).takeIf { it.exists() }?.readText().orEmpty()
        } catch (_: Throwable) {
            ""
        }

    fun clear(ctx: Context) {
        try { file(ctx).delete() } catch (_: Throwable) {}
    }
}

class BgApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)
    }
}
