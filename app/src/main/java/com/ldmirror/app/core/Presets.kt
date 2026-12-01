package com.ldmirror.app.core

import android.content.Context
import android.content.SharedPreferences
import android.preference.PreferenceManager

/** Modos prontos. Cada modo grava os valores nas preferências (a tela de configurações reflete). */
object Presets {
    const val GAME = "game"
    const val GAME_LITE = "game_lite"
    const val BALANCED = "balanced"
    const val CINEMA = "cinema"
    const val SAVER = "saver"
    const val CUSTOM = "custom"

    /** Chaves que fazem parte de um modo; mudar qualquer uma muda o modo para "Personalizado". */
    val STREAM_KEYS = setOf(
        "resolution", "fps", "bitrate", "bitrate_mode", "codec", "profile", "iframe",
        "intra_refresh", "low_latency", "realtime_priority", "max_clock", "queue_depth",
        "adaptive_bitrate", "repeat_ms", "orientation", "usb_chunk"
    )

    private val table: Map<String, Map<String, Any>> = mapOf(
        GAME to mapOf(
            "resolution" to "720", "fps" to "60", "bitrate" to "8000", "bitrate_mode" to "cbr",
            "codec" to "h264", "profile" to "baseline", "iframe" to "10", "intra_refresh" to true,
            "low_latency" to true, "realtime_priority" to true, "max_clock" to true,
            "queue_depth" to "1", "adaptive_bitrate" to true, "repeat_ms" to "50",
            "orientation" to "landscape", "usb_chunk" to "16"
        ),
        GAME_LITE to mapOf(
            "resolution" to "576", "fps" to "60", "bitrate" to "4000", "bitrate_mode" to "cbr",
            "codec" to "h264", "profile" to "baseline", "iframe" to "10", "intra_refresh" to true,
            "low_latency" to true, "realtime_priority" to true, "max_clock" to true,
            "queue_depth" to "1", "adaptive_bitrate" to true, "repeat_ms" to "50",
            "orientation" to "landscape", "usb_chunk" to "16"
        ),
        BALANCED to mapOf(
            "resolution" to "720", "fps" to "60", "bitrate" to "10000", "bitrate_mode" to "vbr",
            "codec" to "h264", "profile" to "main", "iframe" to "3", "intra_refresh" to false,
            "low_latency" to true, "realtime_priority" to true, "max_clock" to false,
            "queue_depth" to "2", "adaptive_bitrate" to true, "repeat_ms" to "100",
            "orientation" to "auto", "usb_chunk" to "64"
        ),
        CINEMA to mapOf(
            "resolution" to "1080", "fps" to "30", "bitrate" to "25000", "bitrate_mode" to "vbr",
            "codec" to "h264", "profile" to "high", "iframe" to "2", "intra_refresh" to false,
            "low_latency" to false, "realtime_priority" to false, "max_clock" to false,
            "queue_depth" to "4", "adaptive_bitrate" to false, "repeat_ms" to "200",
            "orientation" to "landscape", "usb_chunk" to "0"
        ),
        SAVER to mapOf(
            "resolution" to "576", "fps" to "30", "bitrate" to "3000", "bitrate_mode" to "vbr",
            "codec" to "h264", "profile" to "main", "iframe" to "3", "intra_refresh" to false,
            "low_latency" to false, "realtime_priority" to false, "max_clock" to false,
            "queue_depth" to "3", "adaptive_bitrate" to true, "repeat_ms" to "300",
            "orientation" to "auto", "usb_chunk" to "64"
        ),
    )

    // ---------- aba de modos: 5 posições fixas ----------
    /** Modo padrão de cada posição (nunca some: "Restaurar padrão" sempre volta para ele). */
    val SLOT_DEFAULTS = arrayOf(GAME, GAME_LITE, BALANCED, CINEMA, SAVER)

    /** Modo mostrado na posição [i] (padrão ou perfil salvo que a pessoa colocou ali). */
    fun slotMode(ctx: Context, i: Int): String {
        val m = prefs(ctx).getString("slot_$i", null) ?: return SLOT_DEFAULTS[i]
        // perfil apagado → a posição volta ao padrão
        if (m.startsWith(ProfileStore.PREFIX) && ProfileStore.get(ctx, m.removePrefix(ProfileStore.PREFIX)) == null) return SLOT_DEFAULTS[i]
        return m
    }

    fun setSlot(ctx: Context, i: Int, mode: String?) {
        val e = prefs(ctx).edit()
        if (mode == null || mode == SLOT_DEFAULTS[i]) e.remove("slot_$i") else e.putString("slot_$i", mode)
        e.apply()
    }

    /** Nome amigável do modo (para "Modo atual" e avisos). */
    fun displayName(mode: String?) = when (mode) {
        GAME -> "🎮 Jogo"
        GAME_LITE -> "⚡ Jogo leve"
        BALANCED -> "⚖️ Equilibrado"
        CINEMA -> "🎬 Cinema"
        SAVER -> "🔋 Economia"
        CUSTOM, null -> "🛠️ Personalizado"
        else -> lastNames[mode]?.let { "⭐ $it" } ?: "⭐ Perfil salvo"
    }

    /** Nomes dos perfis salvos (cache para displayName, que não recebe Context). */
    val lastNames = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun refreshNames(ctx: Context) {
        lastNames.clear()
        ProfileStore.all(ctx).forEach { lastNames[ProfileStore.PREFIX + it.id] = it.name }
    }

    @Volatile var applying = false
        private set

    fun prefs(ctx: Context): SharedPreferences = PreferenceManager.getDefaultSharedPreferences(ctx)

    fun ensureDefaults(ctx: Context) {
        val p = prefs(ctx)
        if (!p.contains("mode")) apply(ctx, GAME)
        // v1.3: protocolo do cabo LD39/LD29 descoberto; versões antigas gravaram "raw"
        // v1.6: modos reajustados para os níveis do cabo; reaplica o modo atual
        // v1.6.1: fluidez por intra-refresh; desfaz o "quadro completo a cada 1 s" (micro-travadas)
        if (!p.getBoolean("flow_v161", false)) {
            p.edit().putString("onebit_flow", "smooth").putString("onebit_gop", "2").putBoolean("flow_v161", true).apply()
        }
        if (!p.getBoolean("modes_v19", false)) {
            val m = p.getString("mode", GAME) ?: GAME
            p.edit().putBoolean("modes_v19", true).apply()
            if (m != CUSTOM) apply(ctx, m)
        }
        if (!p.getBoolean("proto_v14", false)) p.edit().putString("onebit_fps", "auto").putString("onebit_gop", "2").putBoolean("proto_v14", true).apply()
        if (!p.getBoolean("proto_v13", false)) p.edit().putString("protocol", "auto").putBoolean("proto_v13", true).apply()
    }

    fun apply(ctx: Context, mode: String) {
        val values = table[mode] ?: ProfileStore.valuesOf(ctx, mode)
        val e = prefs(ctx).edit()
        applying = true
        try {
            values?.forEach { (k, v) ->
                when (v) {
                    is Boolean -> e.putBoolean(k, v)
                    else -> e.putString(k, v.toString())
                }
            }
            e.putString("mode", mode)
            e.commit()
        } finally {
            applying = false
        }
    }
}
