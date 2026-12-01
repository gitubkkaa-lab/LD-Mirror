package com.ldmirror.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Perfis criados pela pessoa (personalizações salvas com nome).
 * Ficam ao lado dos modos padrão, que nunca são apagados nem alterados.
 * O modo de um perfil salvo é "user:<id>".
 */
object ProfileStore {
    const val PREFIX = "user:"
    private const val KEY = "user_profiles"

    /** Tudo o que define a transmissão (o que o Personalizar ajusta). */
    val SAVED_KEYS = Presets.STREAM_KEYS + setOf(
        "dpi_pct", "perf_hint", "onebit_fps", "onebit_gop", "onebit_smooth_key", "onebit_flow",
        "onebit_profile", "ultra_latency", "fast_decode", "frame_pacing"
    )

    class Profile(val id: String, val name: String, val values: JSONObject)

    fun all(ctx: Context): List<Profile> {
        val arr = runCatching { JSONArray(Presets.prefs(ctx).getString(KEY, "[]")) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Profile(o.optString("id"), o.optString("name"), o.optJSONObject("values") ?: JSONObject())
        }
    }

    fun get(ctx: Context, id: String) = all(ctx).firstOrNull { it.id == id }
    fun byName(ctx: Context, name: String) = all(ctx).firstOrNull { it.name.equals(name.trim(), true) }

    private fun store(ctx: Context, list: List<Profile>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("values", it.values)) }
        Presets.prefs(ctx).edit().putString(KEY, arr.toString()).apply()
    }

    /** Fotografa os ajustes atuais. */
    private fun snapshot(ctx: Context): JSONObject {
        val p = Presets.prefs(ctx); val o = JSONObject()
        for (k in SAVED_KEYS) {
            val v = p.all[k] ?: continue
            when (v) { is Boolean -> o.put(k, v); else -> o.put(k, v.toString()) }
        }
        return o
    }

    /** Salva os ajustes atuais com um nome (se o nome já existir, atualiza aquele perfil). Retorna o id. */
    fun saveCurrent(ctx: Context, name: String): String {
        val list = all(ctx).toMutableList()
        val existing = list.indexOfFirst { it.name.equals(name.trim(), true) }
        val id = if (existing >= 0) list[existing].id else System.currentTimeMillis().toString(36)
        val prof = Profile(id, name.trim(), snapshot(ctx))
        if (existing >= 0) list[existing] = prof else list.add(prof)
        store(ctx, list)
        return id
    }

    fun updateWithCurrent(ctx: Context, id: String) {
        store(ctx, all(ctx).map { if (it.id == id) Profile(it.id, it.name, snapshot(ctx)) else it })
    }

    fun rename(ctx: Context, id: String, newName: String) {
        store(ctx, all(ctx).map { if (it.id == id) Profile(it.id, newName.trim(), it.values) else it })
    }

    fun delete(ctx: Context, id: String) {
        store(ctx, all(ctx).filter { it.id != id })
        if (Presets.prefs(ctx).getString("mode", "") == PREFIX + id)
            Presets.prefs(ctx).edit().putString("mode", Presets.CUSTOM).apply()
    }

    /** Valores do perfil, no formato que o Presets grava. */
    fun valuesOf(ctx: Context, mode: String): Map<String, Any>? {
        if (!mode.startsWith(PREFIX)) return null
        val p = get(ctx, mode.removePrefix(PREFIX)) ?: return null
        val m = HashMap<String, Any>()
        p.values.keys().forEach { k -> m[k] = p.values.get(k) }
        return m
    }
}
