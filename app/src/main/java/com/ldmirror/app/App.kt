package com.ldmirror.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentCallbacks2
import com.ldmirror.app.core.AppLog
import com.ldmirror.app.core.Presets

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        installCrashLog()
        Presets.ensureDefaults(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
        )
    }

    /** Salva o erro em arquivo antes de o app fechar; aparece na tela Diagnóstico. */
    private fun installCrashLog() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                java.io.File(filesDir, "crash.txt").writeText(
                    "${java.util.Date()} thread=${t.name}\n${android.util.Log.getStackTraceString(e)}\n\nLog:\n${AppLog.dump()}")
            }
            prev?.uncaughtException(t, e)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Libera o que não é essencial para o espelhamento.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) AppLog.trim()
    }

    companion object { const val CHANNEL = "mirror" }
}
