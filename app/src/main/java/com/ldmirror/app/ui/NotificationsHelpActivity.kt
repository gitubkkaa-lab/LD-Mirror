package com.ldmirror.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.Html
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.ldmirror.app.R
import com.ldmirror.app.core.ScreenShareProtection

/**
 * Notificações ocultas durante o espelhamento (Android 15+): resolve sozinho com root ou com a
 * permissão dada via ADB (USB ou Wi-Fi). Sem permissão, ensina a ligar a opção do sistema.
 */
class NotificationsHelpActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        Themes.apply(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_notif_help)
        status = findViewById(R.id.nh_status)

        val cmd = ScreenShareProtection.ADB_COMMAND
        html(R.id.nh_adb_usb, getString(R.string.nh_adb_usb, cmd))
        html(R.id.nh_adb_wifi, getString(R.string.nh_adb_wifi, cmd))
        html(R.id.nh_manual, getString(R.string.nh_manual))
        html(R.id.nh_root_text, getString(R.string.nh_root_text))

        val rootBtn = findViewById<Button>(R.id.nh_root_btn)
        // sempre ativo: o Magisk esconde o su, então a única forma confiável de saber é pedir
        rootBtn.text = getString(R.string.nh_root_btn)
        rootBtn.setOnClickListener {
            rootBtn.isEnabled = false
            status.text = getString(R.string.nh_root_wait)
            Thread {
                val ok = ScreenShareProtection.grantWithRoot(this)
                runOnUiThread {
                    rootBtn.isEnabled = true
                    Toast.makeText(this, if (ok) R.string.nh_root_ok else R.string.nh_root_fail, Toast.LENGTH_LONG).show()
                    refresh()
                    if (!ok) {
                        val r = ScreenShareProtection.lastRootResult
                        val why = when {
                            r.contains("não encontrado") && !r.contains("código") -> getString(R.string.nh_root_why_nosu)
                            r.contains("sem resposta") -> getString(R.string.nh_root_why_timeout)
                            else -> getString(R.string.nh_root_why_denied)
                        }
                        android.app.AlertDialog.Builder(this)
                            .setTitle(R.string.nh_root_fail_title)
                            .setMessage(why + "\n\n" + getString(R.string.nh_root_detail) + "\n" + r)
                            .setPositiveButton(android.R.string.ok, null)
                            .setNeutralButton(R.string.nh_open_magisk) { _, _ ->
                                packageManager.getLaunchIntentForPackage("com.topjohnwu.magisk")?.let { startActivity(it) }
                                    ?: Toast.makeText(this, R.string.nh_magisk_missing, Toast.LENGTH_LONG).show()
                            }
                            .show()
                    }
                }
            }.start()
        }
        for (id in intArrayOf(R.id.nh_copy1, R.id.nh_copy2)) findViewById<Button>(id).setOnClickListener {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("adb", cmd))
            Toast.makeText(this, R.string.command_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.nh_dev_btn).setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                .onFailure { startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) }
        }
        findViewById<Button>(R.id.nh_about_btn).setOnClickListener {
            startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
        }
        findViewById<Button>(R.id.nh_check).setOnClickListener { refresh() }
    }

    override fun onResume() {
        super.onResume()
        refresh() // ao voltar das configurações / do computador, já mostra se resolveu
    }

    private fun refresh() {
        status.text = getString(when {
            !ScreenShareProtection.applies() -> R.string.nh_state_na
            ScreenShareProtection.canToggle(this) -> R.string.nh_state_auto
            !ScreenShareProtection.hidesNotifications(this) -> R.string.nh_state_manual_ok
            else -> R.string.nh_state_hidden
        })
    }

    private fun html(id: Int, s: String) {
        findViewById<TextView>(id).text = Html.fromHtml(s, Html.FROM_HTML_MODE_COMPACT)
    }
}
