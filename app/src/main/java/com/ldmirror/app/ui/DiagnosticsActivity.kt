package com.ldmirror.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import com.ldmirror.app.R
import com.ldmirror.app.core.AppLog
import com.ldmirror.app.core.CableDetector
import com.ldmirror.app.core.NetScanner
import com.ldmirror.app.core.Presets
import com.ldmirror.app.core.MirrorState
import com.ldmirror.app.core.VideoEncoder
import android.media.MediaFormat

/** Mostra tudo o que o app sabe sobre o cabo, o codificador e a última sessão. */
class DiagnosticsActivity : Activity() {
    private lateinit var text: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        Themes.apply(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diag)
        text = findViewById(R.id.diag_text)
        findViewById<Button>(R.id.diag_refresh).setOnClickListener { render() }
        findViewById<Button>(R.id.diag_copy).setOnClickListener {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("LD Mirror", text.text))
        }
        findViewById<Button>(R.id.diag_clear).setOnClickListener {
            AppLog.clear()
            java.io.File(filesDir, "crash.txt").delete()
            Presets.prefs(this).edit().remove("usb_device_id").apply()
            render()
        }
        findViewById<Button>(R.id.diag_scan).setOnClickListener { scan(it as Button) }
        render()
    }

    private fun scan(btn: Button) {
        val net = CableDetector.tetherInterface()
        if (net == null) {
            AppLog.i("Nenhuma rede USB ativa. Ative Configurações → Rede → Ancoragem USB com o cabo conectado.")
            render(); return
        }
        btn.isEnabled = false
        Thread {
            val found = NetScanner.scan(net.second) { AppLog.i(it); runOnUiThread { render() } }
            val pick = found.firstOrNull { it.second == 7236 } ?: found.firstOrNull()
            if (pick != null && Presets.prefs(this).getString("net_host", "").isNullOrBlank()) {
                Presets.prefs(this).edit().putString("net_host", pick.first).putString("net_port", pick.second.toString()).apply()
                AppLog.i("Endereço do cabo salvo: ${pick.first}:${pick.second}")
            }
            runOnUiThread { btn.isEnabled = true; render() }
        }.start()
    }

    private fun render() {
        val sb = StringBuilder()
        sb.append("== Aparelho ==\n${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
        sb.append("SoC: ${if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL else Build.HARDWARE}\n")
        sb.append("Núcleos: ${Runtime.getRuntime().availableProcessors()} · RAM máx. do app: ${Runtime.getRuntime().maxMemory() / 1048576} MB\n\n")

        sb.append("== Cabo ==\nDetectado: ${CableDetector.detect(this).kind}\n")
        sb.append(CableDetector.describeAll(this))
        sb.append("Recebido do cabo: ${MirrorState.rxBytes.get()} bytes\nÚltimo pacote: ${MirrorState.rxHex}\n\n")

        sb.append("== Codificadores ==\nH.264: ${VideoEncoder.describe(MediaFormat.MIMETYPE_VIDEO_AVC)}\n")
        sb.append("H.265: ${VideoEncoder.describe(MediaFormat.MIMETYPE_VIDEO_HEVC)}\n\n")

        sb.append("== Telas ==\n")
        getSystemService(DisplayManager::class.java).displays.forEach { d ->
            sb.append("#${d.displayId} ${d.name} ${d.mode.physicalWidth}x${d.mode.physicalHeight} @${"%.0f".format(d.refreshRate)}Hz\n")
        }
        sb.append("\n== Sessão ==\nAtivo: ${MirrorState.running} · ${MirrorState.size} · ${MirrorState.encoderName}\n")
        sb.append("Quadros: ${MirrorState.frames.get()} · descartados: ${MirrorState.dropped.get()} · chave: ${MirrorState.keyFrames.get()}\n")
        sb.append("Último erro: ${MirrorState.lastError}\n")
        sb.append("Dispositivo USB escolhido: ${Presets.prefs(this).getString("usb_device_id", "").orEmpty().ifEmpty { "automático" }}\n\n")
        val crash = java.io.File(filesDir, "crash.txt")
        if (crash.exists()) sb.append("== ÚLTIMO FECHAMENTO INESPERADO ==\n${crash.readText().take(4000)}\n\n")
        sb.append("== Log ==\n${AppLog.dump()}")
        text.text = sb
    }
}
