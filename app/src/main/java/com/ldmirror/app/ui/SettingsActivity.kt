package com.ldmirror.app.ui

import android.app.Activity
import android.content.SharedPreferences
import android.os.Bundle
import android.preference.ListPreference
import android.preference.PreferenceFragment
import com.ldmirror.app.R
import com.ldmirror.app.core.Presets

@Suppress("DEPRECATION")
class SettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        Themes.apply(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        val custom = intent.getBooleanExtra(EXTRA_CUSTOM, false)
        if (custom) {
            findViewById<android.widget.TextView>(R.id.settings_title).text = getString(R.string.customize)
            findViewById<android.widget.TextView>(R.id.settings_hint).apply {
                text = getString(R.string.customize_hint); visibility = android.view.View.VISIBLE
            }
        }
        if (savedInstanceState == null) {
            fragmentManager.beginTransaction().replace(R.id.settings_container,
                SettingsFragment().apply { arguments = Bundle().apply { putBoolean(EXTRA_CUSTOM, custom) } }).commit()
        }
    }

    override fun onPause() {
        super.onPause()
        // ao sair da tela Personalizar: aplica na TV (se transmitindo) e confirma
        if (isFinishing && intent.getBooleanExtra(EXTRA_CUSTOM, false)) {
            val live = com.ldmirror.app.core.MirrorState.running
            if (live) startService(android.content.Intent(this, com.ldmirror.app.core.MirrorService::class.java)
                .setAction(com.ldmirror.app.core.MirrorService.ACTION_APPLY_MODE))
            android.widget.Toast.makeText(applicationContext,
                if (live) R.string.custom_applied_live else R.string.custom_applied_idle,
                android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    companion object { const val EXTRA_CUSTOM = "custom" }

    class SettingsFragment : PreferenceFragment(), SharedPreferences.OnSharedPreferenceChangeListener {
        private val xml get() = if (arguments?.getBoolean(EXTRA_CUSTOM) == true) R.xml.preferences_custom else R.xml.preferences

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            addPreferencesFromResource(xml)
            wireCustom()
            wireShortcuts()
        }

        /** Atalhos da tela de Configurações (o que saiu da tela inicial). */
        private fun wireShortcuts() {
            val ctx = activity ?: return
            findPreference("go_custom")?.setOnPreferenceClickListener {
                if (Presets.prefs(ctx).getString("mode", "") != Presets.CUSTOM)
                    Presets.prefs(ctx).edit().putString("mode", Presets.CUSTOM).apply()
                startActivity(android.content.Intent(ctx, SettingsActivity::class.java).putExtra(EXTRA_CUSTOM, true)); true
            }
            findPreference("go_calibrate")?.setOnPreferenceClickListener {
                startActivity(android.content.Intent(ctx, CalibrationActivity::class.java)); true
            }
            findPreference("go_diag")?.setOnPreferenceClickListener {
                startActivity(android.content.Intent(ctx, DiagnosticsActivity::class.java)); true
            }
            findPreference("latency_overlay")?.setOnPreferenceChangeListener { _, v ->
                if (v == true && !LatencyOverlay.canShow(ctx)) {
                    android.widget.Toast.makeText(ctx, R.string.lat_need_overlay, android.widget.Toast.LENGTH_LONG).show()
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + ctx.packageName)))
                    false
                } else true
            }
        }

        /** Personalizar: "começar a partir de" (modos padrão + perfis salvos) e "salvar personalização". */
        private fun wireCustom() {
            val ctx = activity ?: return
            (findPreference("custom_base") as? ListPreference)?.let { base ->
                val profiles = com.ldmirror.app.core.ProfileStore.all(ctx)
                base.entries = resources.getStringArray(R.array.base_names) + profiles.map { "⭐ " + it.name }
                base.entryValues = resources.getStringArray(R.array.base_values) + profiles.map { com.ldmirror.app.core.ProfileStore.PREFIX + it.id }
                base.setOnPreferenceChangeListener { _, v ->
                    Presets.apply(ctx, v as String)
                    Presets.prefs(ctx).edit().putString("mode", Presets.CUSTOM).apply()
                    reload()
                    false
                }
            }
            findPreference("save_profile")?.setOnPreferenceClickListener {
                val input = android.widget.EditText(ctx).apply { setSingleLine(); hint = getString(R.string.save_profile_hint) }
                val box = android.widget.FrameLayout(ctx).apply { setPadding(48, 16, 48, 0); addView(input) }
                android.app.AlertDialog.Builder(ctx).setTitle(R.string.save_profile_title).setView(box)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val name = input.text.toString().trim()
                        if (name.isEmpty()) return@setPositiveButton
                        val store = com.ldmirror.app.core.ProfileStore
                        fun doSave() {
                            val id = store.saveCurrent(ctx, name)
                            // passa a usar o perfil salvo como modo atual
                            Presets.prefs(ctx).edit().putString("mode", store.PREFIX + id).apply()
                            android.widget.Toast.makeText(ctx, getString(R.string.profile_saved, name), android.widget.Toast.LENGTH_SHORT).show()
                            reload()
                        }
                        if (store.byName(ctx, name) != null)
                            android.app.AlertDialog.Builder(ctx).setMessage(getString(R.string.profile_overwrite, name))
                                .setPositiveButton(android.R.string.ok) { _, _ -> doSave() }
                                .setNegativeButton(android.R.string.cancel, null).show()
                        else doSave()
                    }
                    .setNegativeButton(android.R.string.cancel, null).show()
                true
            }
        }

        override fun onResume() {
            super.onResume()
            preferenceScreen.sharedPreferences.registerOnSharedPreferenceChangeListener(this)
        }

        override fun onPause() {
            preferenceScreen.sharedPreferences.unregisterOnSharedPreferenceChangeListener(this)
            super.onPause()
        }

        override fun onSharedPreferenceChanged(p: SharedPreferences, key: String?) {
            val ctx = activity
            val live = com.ldmirror.app.core.MirrorState.running
            when {
                key == "theme" -> activity?.recreate()
                key == "latency_overlay" && ctx != null -> LatencyOverlay.sync(ctx)
                key == "tv_fullscreen" && live && ctx != null -> ctx.startService(android.content.Intent(ctx, com.ldmirror.app.core.MirrorService::class.java)
                    .setAction(com.ldmirror.app.core.MirrorService.ACTION_FULLSCREEN).putExtra(com.ldmirror.app.core.MirrorService.EXTRA_ON, p.getBoolean("tv_fullscreen", false)))
                key == "tv_output_res" && live && ctx != null -> ctx.startService(android.content.Intent(ctx, com.ldmirror.app.core.MirrorService::class.java)
                    .setAction(com.ldmirror.app.core.MirrorService.ACTION_TV_RES))
                key == "mode" -> {
                    val mode = p.getString("mode", Presets.CUSTOM) ?: Presets.CUSTOM
                    if (mode != Presets.CUSTOM && !Presets.applying) {
                        Presets.apply(activity, mode)
                        reload()
                    }
                }
                key in Presets.STREAM_KEYS && !Presets.applying -> {
                    if (p.getString("mode", "") != Presets.CUSTOM) {
                        p.edit().putString("mode", Presets.CUSTOM).apply()
                        (findPreference("mode") as? ListPreference)?.value = Presets.CUSTOM
                    }
                }
            }
        }

        private fun reload() {
            preferenceScreen.removeAll()
            addPreferencesFromResource(xml)
            wireCustom()
            wireShortcuts()
        }

    }
}
