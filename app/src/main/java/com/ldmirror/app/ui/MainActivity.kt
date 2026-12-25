package com.ldmirror.app.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.ldmirror.app.R
import com.ldmirror.app.core.CableDetector
import com.ldmirror.app.core.MirrorService
import com.ldmirror.app.core.MirrorState
import com.ldmirror.app.core.Presets

class MainActivity : Activity() {
    private lateinit var usb: UsbManager
    private lateinit var circle: View
    private lateinit var statusTitle: TextView
    private lateinit var statusSub: TextView
    private lateinit var statusExtra: TextView
    private lateinit var modeLabel: TextView
    private lateinit var tipText: TextView
    private lateinit var statsText: TextView
    private var cableKind = CableDetector.Kind.NONE
    private var cableName = ""
    private var tipIndex = 0
    private var lastTipNs = 0L
    private val ui = Handler(Looper.getMainLooper())
    private var testMode = false
    private var themeAtCreate: String? = null

    private var lastFrames = 0L
    private var lastBytes = 0L
    private var lastTick = 0L



    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                ACTION_USB_PERMISSION -> {
                    if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) requestCapture()
                    else toastStatus(getString(R.string.usb_denied))
                }
                else -> refreshCable()
            }
        }
    }

    private val ticker = object : Runnable {
        var n = 0
        override fun run() {
            updateStats()
            if (++n % 4 == 0 && !MirrorState.running) refreshCable()
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Themes.apply(this)
        themeAtCreate = Presets.prefs(this).getString("theme", "system")
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        usb = getSystemService(UsbManager::class.java)

        circle = findViewById(R.id.status_circle)
        statusTitle = findViewById(R.id.status_title)
        statusSub = findViewById(R.id.status_sub)
        statusExtra = findViewById(R.id.status_extra)
        modeLabel = findViewById(R.id.mode_label)
        tipText = findViewById(R.id.tip_text)
        statsText = findViewById(R.id.stats)

        // círculo: toque inicia/para
        circle.setOnClickListener { if (MirrorState.running || MirrorState.starting) stopMirror() else startFlow() }
        // modo: toque abre a escolha
        findViewById<View>(R.id.mode_box).setOnClickListener { showModePicker() }
        findViewById<View>(R.id.mode_box).setOnLongClickListener { startActivity(Intent(this, ModeSlotsActivity::class.java)); true }
        // dicas: toque mostra a próxima
        findViewById<View>(R.id.tip_card).setOnClickListener { tipIndex++; showTip(force = true) }
        findViewById<View>(R.id.btn_settings).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        val detailsToggle = findViewById<TextView>(R.id.details_toggle)
        detailsToggle.setOnClickListener {
            val show = statsText.visibility != View.VISIBLE
            statsText.visibility = if (show) View.VISIBLE else View.GONE
            detailsToggle.setText(if (show) R.string.hide_details else R.string.show_details)
        }

        val f = IntentFilter(ACTION_USB_PERMISSION).apply {
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        // sinal interno do app: sempre "não exportado" (a flag é aceita desde o Android 8)
        registerReceiver(usbReceiver, f, RECEIVER_NOT_EXPORTED)

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.action == UsbManager.ACTION_USB_ACCESSORY_ATTACHED || i?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            refreshCable()
            if (Presets.prefs(this).getBoolean("auto_start", true) && !MirrorState.running) startFlow()
        }
    }

    override fun onResume() {
        super.onResume()
        if (Presets.prefs(this).getString("theme", "system") != themeAtCreate) { recreate(); return }
        Presets.refreshNames(this)
        refreshCable()
        updateSummary()
        LatencyOverlay.sync(this)
        showTip(force = true)
        ui.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(ticker) // não gasta CPU com a interface enquanto você joga
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(usbReceiver) }
        super.onDestroy()
    }

    /** Escolha do modo: as 5 posições da aba de modos + Personalizado (com atalho para editar). */
    private fun showModePicker() {
        Presets.refreshNames(this)
        val current = Presets.prefs(this).getString("mode", Presets.GAME)
        val modes = ArrayList<String>()
        for (i in 0 until 5) modes.add(Presets.slotMode(this, i))
        modes.add(Presets.CUSTOM)
        val labels = modes.map { m -> (if (m == current) "✓  " else "     ") + Presets.displayName(m) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_mode)
            .setItems(labels) { _, w ->
                val m = modes[w]
                if (m == current) return@setItems
                if (m == Presets.CUSTOM) Presets.prefs(this).edit().putString("mode", Presets.CUSTOM).apply()
                else Presets.apply(this, m)
                modeChanged(m)
            }
            .setNeutralButton(R.string.edit_custom) { _, _ ->
                if (Presets.prefs(this).getString("mode", "") != Presets.CUSTOM) {
                    Presets.prefs(this).edit().putString("mode", Presets.CUSTOM).apply()
                    modeChanged(Presets.CUSTOM)
                }
                startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_CUSTOM, true))
            }
            .setNegativeButton(R.string.organize_modes) { _, _ -> startActivity(Intent(this, ModeSlotsActivity::class.java)) }
            .show()
    }

    /** Aplica na TV se estiver transmitindo e confirma com um aviso. */
    private fun modeChanged(mode: String) {
        val name = Presets.displayName(mode)
        val live = MirrorState.running
        if (live) startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_APPLY_MODE))
        android.widget.Toast.makeText(this,
            getString(if (live) R.string.mode_applied_live else R.string.mode_applied_idle, name),
            android.widget.Toast.LENGTH_SHORT).show()
        updateCurrentMode()
    }

    private fun updateCurrentMode() {
        modeLabel.text = getString(R.string.mode_label, Presets.displayName(Presets.prefs(this).getString("mode", Presets.GAME)))
    }

    private fun refreshCable() {
        val d = CableDetector.detect(this)
        cableKind = d.kind
        cableName = when (d.kind) {
            CableDetector.Kind.NETWORK -> "${d.iface} (${d.localIp})"
            else -> d.name
        }
        updateStatus()
    }

    private fun updateSummary() {
        updateCurrentMode()
    }

    private fun startFlow() {
        val d = CableDetector.detect(this)
        val host = Presets.prefs(this).getString("net_host", "").orEmpty().trim()
        testMode = false
        val pi = PendingIntent.getBroadcast(
            this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName),
            if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        )
        when (d.kind) {
            CableDetector.Kind.AOA -> {
                if (!usb.hasPermission(d.accessory)) { usb.requestPermission(d.accessory, pi); return }
            }
            CableDetector.Kind.USB_DEVICE -> {
                val list = CableDetector.candidates(usb)
                val chosen = Presets.prefs(this).getString("usb_device_id", "").orEmpty()
                if (list.size > 1 && list.none { CableDetector.deviceId(it) == chosen }) {
                    // Vários dispositivos no hub OTG: o usuário escolhe qual é o cabo (fica salvo)
                    AlertDialog.Builder(this)
                        .setTitle(R.string.choose_device)
                        .setItems(list.map { CableDetector.deviceLabel(it) }.toTypedArray()) { _, w ->
                            Presets.prefs(this).edit().putString("usb_device_id", CableDetector.deviceId(list[w])).apply()
                            startFlow()
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                    return
                }
                if (!usb.hasPermission(d.device)) { usb.requestPermission(d.device, pi); return }
            }
            CableDetector.Kind.NETWORK -> if (host.isEmpty()) {
                AlertDialog.Builder(this)
                    .setTitle(R.string.net_found_title)
                    .setMessage(getString(R.string.net_found_msg, d.iface, d.localIp))
                    .setPositiveButton(R.string.diagnostics) { _, _ -> startActivity(Intent(this, DiagnosticsActivity::class.java)) }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                return
            }
            // sem cabo: não faz nada (o círculo fica desativado até o cabo ser conectado)
            CableDetector.Kind.NONE -> if (host.isEmpty()) return
        }
        requestCapture()
    }

    private fun requestCapture() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34)
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else mpm.createScreenCaptureIntent()
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_CAPTURE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF) {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val intent = if (Build.VERSION.SDK_INT >= 34)
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else mpm.createScreenCaptureIntent()
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_CAPTURE)
        }
    }

    @Deprecated("Activity sem AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) { toastStatus(getString(R.string.capture_denied)); return }
        startForegroundService(
            Intent(this, MirrorService::class.java)
                .setAction(MirrorService.ACTION_START)
                .putExtra(MirrorService.EXTRA_CODE, resultCode)
                .putExtra(MirrorService.EXTRA_DATA, data)
                .putExtra(MirrorService.EXTRA_TEST, testMode)
        )
        MirrorState.starting = true
        MirrorState.lastError = ""
        updateStats()
    }

    private fun stopMirror() {
        MirrorState.starting = false
        startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
    }

    private fun toastStatus(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
    }

    /** Círculo de status: cor + textos conforme o estado. */
    private fun updateStatus() {
        val running = MirrorState.running
        val starting = MirrorState.starting && !running
        val reconnecting = running && MirrorState.linkName == "Reconectando…"
        when {
            reconnecting -> { circle.setBackgroundResource(R.drawable.ring_busy)
                statusTitle.setText(R.string.st_reconnecting); statusSub.setText(R.string.st_tap_stop) }
            running -> { circle.setBackgroundResource(R.drawable.ring_live)
                statusTitle.setText(R.string.st_live); statusSub.setText(R.string.st_tap_stop) }
            starting -> { circle.setBackgroundResource(R.drawable.ring_busy)
                statusTitle.setText(R.string.st_starting); statusSub.setText(R.string.st_tap_cancel) }
            cableKind != CableDetector.Kind.NONE -> { circle.setBackgroundResource(R.drawable.ring_ready)
                statusTitle.setText(R.string.st_connected); statusSub.setText(R.string.st_tap_start) }
            else -> { circle.setBackgroundResource(R.drawable.ring_idle)
                statusTitle.setText(R.string.st_disconnected); statusSub.setText(R.string.st_plug) }
        }
        if (!running) statusExtra.text = if (cableKind != CableDetector.Kind.NONE && !starting) cableName else ""
        // sem cabo e sem transmissão: o círculo fica apagado e não reage ao toque
        val canTap = running || starting || cableKind != CableDetector.Kind.NONE ||
            Presets.prefs(this).getString("net_host", "").orEmpty().isNotBlank()
        circle.isEnabled = canTap
        circle.isClickable = canTap
        circle.alpha = if (canTap) 1f else 0.5f
    }

    /** Dica em destaque (muda a cada ~12 s ou ao tocar). Avisos e erros aparecem no mesmo lugar. */
    private fun showTip(force: Boolean = false) {
        val now = System.nanoTime()
        if (!force && now - lastTipNs < 12_000_000_000L) return
        if (!force) tipIndex++
        lastTipNs = now
        val notice = MirrorState.notice
        if (notice.isNotEmpty()) {
            tipText.text = "✅ $notice"
            MirrorState.notice = ""   // mostra uma vez; a próxima dica volta ao normal
            return
        }
        val err = MirrorState.lastError
        if (!MirrorState.running && err.isNotEmpty()) {
            tipText.text = getString(R.string.tip_stopped, err); return
        }
        tipText.text = nextTip()
    }

    // ---------- baralho de dicas ----------
    private val tipBag = ArrayDeque<String>()
    private var tipContext = ""
    private var lastTip = ""

    /**
     * Próxima dica aleatória. Funciona como um baralho embaralhado: todas aparecem antes de
     * alguma repetir, e nunca a mesma duas vezes seguidas. O baralho muda com o momento
     * (modo, cabo conectado, transmitindo, hora do dia).
     */
    private fun nextTip(): String {
        val mode = Presets.prefs(this).getString("mode", Presets.GAME) ?: Presets.GAME
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val ctxKey = "$mode|$cableKind|${MirrorState.running}|${h / 6}"
        if (ctxKey != tipContext || tipBag.isEmpty()) {
            tipContext = ctxKey
            tipBag.clear()
            tipBag.addAll(buildTipPool(mode, h).shuffled())
        }
        var t = tipBag.removeFirstOrNull() ?: return lastTip
        if (t == lastTip && tipBag.isNotEmpty()) { tipBag.addLast(t); t = tipBag.removeFirst() }
        lastTip = t
        return t
    }

    /** Monta o baralho: dicas gerais + as que combinam com o modo e o estado (com mais peso). */
    private fun buildTipPool(mode: String, hour: Int): List<String> {
        fun a(id: Int) = resources.getStringArray(id).toList()
        val pool = ArrayList<String>()
        pool += a(R.array.tips_general); pool += a(R.array.tips_tv); pool += a(R.array.tips_features)
        pool += a(R.array.tips_fun); pool += a(R.array.tips_cable)
        val lowLatency = Presets.prefs(this).getBoolean("low_latency", true)
        when {
            mode == Presets.CINEMA || mode == Presets.SAVER -> repeat(2) { pool += a(R.array.tips_cinema) }
            lowLatency -> repeat(2) { pool += a(R.array.tips_game) }
            else -> { pool += a(R.array.tips_game); pool += a(R.array.tips_cinema) }
        }
        when {
            MirrorState.running -> repeat(2) { pool += a(R.array.tips_live) }
            cableKind == CableDetector.Kind.NONE -> repeat(3) { pool += a(R.array.tips_nocable) }
        }
        val greet = when (hour) {
            in 5..11 -> R.array.tips_morning
            in 12..17 -> R.array.tips_afternoon
            in 18..23 -> R.array.tips_evening
            else -> R.array.tips_night
        }
        repeat(2) { pool += a(greet) }
        return pool
    }

    private fun updateStats() {
        updateStatus()
        showTip()
        val running = MirrorState.running
        val now = System.nanoTime()
        val frames = MirrorState.frames.get()
        val bytes = MirrorState.bytes.get()
        if (!running) {
            statsText.text = getString(R.string.idle_hint)
            lastTick = 0
            return
        }
        if (lastTick != 0L) {
            val secs = (now - lastTick) / 1e9
            val fps = (frames - lastFrames) / secs
            val mbps = (bytes - lastBytes) * 8 / secs / 1e6
            statusExtra.text = getString(R.string.status_extra_fmt, MirrorState.size.substringBefore(" "), fps, MirrorState.phoneLatencyUs / 1000.0)
            if (statsText.visibility == View.VISIBLE) statsText.text = getString(
                R.string.stats_fmt,
                MirrorState.linkName, MirrorState.size, fps, mbps,
                MirrorState.currentBitrate / 1e6,
                MirrorState.phoneLatencyUs / 1000.0, MirrorState.writeUs / 1000.0,
                MirrorState.queue, MirrorState.dropped.get(), MirrorState.keyFrames.get(),
                MirrorState.encoderName, if (MirrorState.perfHint) "ativo" else "indisponível"
            )
        }
        lastTick = now; lastFrames = frames; lastBytes = bytes
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.ldmirror.USB_PERMISSION"
        private const val REQ_CAPTURE = 10
        private const val REQ_NOTIF = 11
    }
}
