package com.ldmirror.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.ldmirror.app.R
import com.ldmirror.app.core.Presets
import com.ldmirror.app.core.ProfileStore

/**
 * Configurações → Aba de modos.
 * 5 posições fixas; cada uma pode mostrar o seu modo padrão ou um perfil salvo.
 * Os modos padrão nunca somem: "Restaurar padrão" sempre volta para eles.
 */
class ModeSlotsActivity : Activity() {
    private lateinit var slotsBox: LinearLayout
    private lateinit var profilesBox: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        Themes.apply(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mode_slots)
        slotsBox = findViewById(R.id.slots_box)
        profilesBox = findViewById(R.id.profiles_box)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun nameOf(mode: String) = Presets.displayName(mode)

    private fun render() {
        Presets.refreshNames(this)
        slotsBox.removeAllViews()
        for (i in 0 until 5) {
            val v = layoutInflater.inflate(R.layout.item_slot, slotsBox, false)
            val cur = Presets.slotMode(this, i)
            val def = Presets.SLOT_DEFAULTS[i]
            v.findViewById<TextView>(R.id.slot_title).text = getString(R.string.slot_title, i + 1, nameOf(cur))
            v.findViewById<TextView>(R.id.slot_sub).text =
                if (cur == def) getString(R.string.slot_is_default) else getString(R.string.slot_default_saved, nameOf(def))
            v.findViewById<Button>(R.id.slot_change).setOnClickListener { choose(i) }
            v.findViewById<Button>(R.id.slot_restore).apply {
                visibility = if (cur == def) View.GONE else View.VISIBLE
                setOnClickListener {
                    Presets.setSlot(this@ModeSlotsActivity, i, null)
                    toast(getString(R.string.slot_restored, i + 1, nameOf(def))); render()
                }
            }
            slotsBox.addView(v)
        }

        profilesBox.removeAllViews()
        val profiles = ProfileStore.all(this)
        findViewById<TextView>(R.id.profiles_empty).visibility = if (profiles.isEmpty()) View.VISIBLE else View.GONE
        for (p in profiles) {
            val v = layoutInflater.inflate(R.layout.item_slot, profilesBox, false)
            v.findViewById<TextView>(R.id.slot_title).text = "⭐ " + p.name
            val usedIn = (0 until 5).filter { Presets.slotMode(this, it) == ProfileStore.PREFIX + p.id }.map { it + 1 }
            v.findViewById<TextView>(R.id.slot_sub).text =
                if (usedIn.isEmpty()) getString(R.string.profile_not_in_tab) else getString(R.string.profile_in_tab, usedIn.joinToString())
            v.findViewById<Button>(R.id.slot_change).apply { text = getString(R.string.pm_rename); setOnClickListener {
                askName(p.name) { n -> ProfileStore.rename(this@ModeSlotsActivity, p.id, n); render() } } }
            v.findViewById<Button>(R.id.slot_restore).apply { text = getString(R.string.pm_delete); setOnClickListener {
                AlertDialog.Builder(this@ModeSlotsActivity).setMessage(getString(R.string.pm_delete_confirm, p.name))
                    .setPositiveButton(R.string.pm_delete) { _, _ ->
                        ProfileStore.delete(this@ModeSlotsActivity, p.id)
                        // posições que usavam este perfil voltam ao padrão
                        for (i in 0 until 5) if (Presets.prefs(this@ModeSlotsActivity).getString("slot_$i", null) == ProfileStore.PREFIX + p.id)
                            Presets.setSlot(this@ModeSlotsActivity, i, null)
                        render()
                    }.setNegativeButton(android.R.string.cancel, null).show()
            } }
            profilesBox.addView(v)
        }
    }

    /** Escolher o que vai na posição [i]: o padrão dela, outro modo padrão ou um perfil salvo. */
    private fun choose(i: Int) {
        val modes = ArrayList<String>()
        val labels = ArrayList<String>()
        val def = Presets.SLOT_DEFAULTS[i]
        modes.add(def); labels.add(getString(R.string.slot_opt_default, nameOf(def)))
        ProfileStore.all(this).forEach { modes.add(ProfileStore.PREFIX + it.id); labels.add("⭐ " + it.name) }
        Presets.SLOT_DEFAULTS.filter { it != def }.forEach { modes.add(it); labels.add(nameOf(it)) }
        if (ProfileStore.all(this).isEmpty()) toast(getString(R.string.slot_no_profiles))
        AlertDialog.Builder(this).setTitle(getString(R.string.slot_choose_title, i + 1))
            .setItems(labels.toTypedArray()) { _, w ->
                Presets.setSlot(this, i, modes[w])
                toast(getString(R.string.slot_changed, i + 1, nameOf(modes[w]))); render()
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun askName(initial: String, done: (String) -> Unit) {
        val input = EditText(this).apply { setText(initial); setSelection(text.length); setSingleLine() }
        val box = FrameLayout(this).apply { setPadding(48, 16, 48, 0); addView(input) }
        AlertDialog.Builder(this).setTitle(R.string.pm_rename).setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(done) }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
