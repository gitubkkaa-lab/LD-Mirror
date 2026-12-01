package com.ldmirror.app.core

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager

/**
 * Pede ao sistema (Android 12+) que mantenha as threads do espelhamento nos núcleos
 * rápidos e com clock adequado, informando o tempo real gasto por quadro.
 */
class PerfHint(ctx: Context, tids: IntArray, targetNs: Long) {
    private val session: Any? = if (Build.VERSION.SDK_INT >= 31) {
        try {
            ctx.getSystemService(PerformanceHintManager::class.java)?.createHintSession(tids, targetNs)
        } catch (t: Throwable) { null }
    } else null

    val active get() = session != null

    fun report(ns: Long) {
        if (Build.VERSION.SDK_INT >= 31) (session as? PerformanceHintManager.Session)?.reportActualWorkDuration(ns.coerceAtLeast(1))
    }

    fun close() {
        if (Build.VERSION.SDK_INT >= 31) (session as? PerformanceHintManager.Session)?.close()
    }
}
