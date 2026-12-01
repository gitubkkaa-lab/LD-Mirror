package com.ldmirror.app.core

import android.content.Context

/**
 * Junta as medidas de latência:
 *  - Celular: medido AO VIVO (captura da tela → último byte entregue ao cabo)
 *  - Total ponta a ponta: medido na calibração com a câmera (tela piscando → aparece na TV)
 *  - TV: informada pela pessoa (opcional); Cabo = total − celular − TV
 * Sem a TV informada, cabo e TV aparecem juntos ("Cabo+TV").
 */
object LatencyStats {
    class Snapshot(val phoneMs: Int, val totalMs: Int?, val cableMs: Int?, val tvMs: Int?, val cableTvMs: Int?)

    fun phoneMs(): Int = (MirrorState.phoneLatencyUs / 1000).toInt()

    fun saveCalibration(ctx: Context, totalMs: Int, phoneMsAtCal: Int) {
        Presets.prefs(ctx).edit()
            .putInt("cal_total_ms", totalMs)
            .putInt("cal_rest_ms", (totalMs - phoneMsAtCal).coerceAtLeast(0))
            .putLong("cal_time", System.currentTimeMillis())
            .apply()
    }

    fun tvMs(ctx: Context): Int? = Presets.prefs(ctx).getString("tv_lag_ms", "")?.trim()?.toIntOrNull()?.takeIf { it in 0..500 }

    fun snapshot(ctx: Context): Snapshot {
        val p = Presets.prefs(ctx)
        val phone = phoneMs()
        val rest = if (p.contains("cal_rest_ms")) p.getInt("cal_rest_ms", 0) else null   // cabo + TV
        val tv = tvMs(ctx)
        val total = rest?.let { it + phone }
        val cable = if (rest != null && tv != null) (rest - tv).coerceAtLeast(0) else null
        return Snapshot(phone, total, cable, tv, rest)
    }
}
