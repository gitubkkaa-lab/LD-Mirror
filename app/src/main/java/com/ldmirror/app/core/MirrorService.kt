package com.ldmirror.app.core

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.ldmirror.app.App
import com.ldmirror.app.R
import com.ldmirror.app.ui.MainActivity

class MirrorService : Service() {
    private var pipeline: MirrorPipeline? = null
    private val main = Handler(Looper.getMainLooper())
    private var receiverOn = false
    @Volatile private var stopping = false

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> if (MirrorState.usbDeviceName.isEmpty() && pipeline != null) reconnect("cabo desconectado")
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    @Suppress("DEPRECATION")
                    val d: UsbDevice? = i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    if (d != null && d.deviceName == MirrorState.usbDeviceName) reconnect("cabo USB desconectado")
                    else AppLog.i("Periférico desconectado (${d?.let { CableDetector.deviceLabel(it) }}); espelhamento continua")
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    @Suppress("DEPRECATION")
                    val d: UsbDevice? = i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    AppLog.i("Periférico conectado (${d?.let { CableDetector.deviceLabel(it) }}); espelhamento continua")
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { shutdown(keepCable = true); return START_NOT_STICKY }
            ACTION_START -> start(intent)
            ACTION_FULLSCREEN -> pipeline?.setFullScreen(intent.getBooleanExtra(EXTRA_ON, false))
            ACTION_TV_RES -> pipeline?.let { p ->
                // nova saída pode mudar o fps ideal: reaplica o modo e manda a resolução ao cabo
                p.setTvResolution(MirrorConfig.tvResIndex(Presets.prefs(this)))
                startService(Intent(this, MirrorService::class.java).setAction(ACTION_APPLY_MODE))
            }
            ACTION_APPLY_MODE -> pipeline?.let { p ->
                val base = MirrorConfig.from(Presets.prefs(this))
                p.applyConfig(if (p.isOneBit) base.forOneBit(Presets.prefs(this), p.oneBitRequest) else base)
            }
        }
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        shutdownPipeline()
        stopping = false
        MirrorState.starting = true
        MirrorState.usbDeviceName = ""
        ScreenShareProtection.relax(this)
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(NOTIF_ID, notif)

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        @Suppress("DEPRECATION")
        val data: Intent? = intent.getParcelableExtra(EXTRA_DATA)
        val test = intent.getBooleanExtra(EXTRA_TEST, false)
        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val projection = mpm.getMediaProjection(code, data!!) ?: throw IllegalStateException("Permissão de captura negada")
            val cfg = MirrorConfig.from(Presets.prefs(this))
            // Abrir o cabo pode envolver rede (Ancoragem USB): nunca na thread principal.
            Thread({
                try {
                    val link = if (test) NullLink() else openLink()
                    val runCfg = if (link is OneBitLink) cfg.forOneBit(Presets.prefs(this), link.startRequest) else cfg
                    AppLog.i("Iniciando: ${runCfg.summary()} via ${link.name}")
                    val p = MirrorPipeline(this, runCfg, projection, link,
                        onFatal = { msg -> main.post { fail(msg) } },
                        onLinkLost = { msg -> main.post { reconnect(msg) } })
                    p.start()
                    main.post {
                        if (stopping || pipeline != null) p.stop()
                        else { pipeline = p; com.ldmirror.app.ui.LatencyOverlay.sync(this) }
                    }
                } catch (e: Throwable) {
                    runCatching { projection.stop() }
                    main.post { fail(e.message ?: e.toString()) }
                }
            }, "link-open").start()
            if (!receiverOn) {
                val f = IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED).apply {
                    addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                    addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                }
                // sinal interno do app: sempre "não exportado" (a flag é aceita desde o Android 8)
        registerReceiver(detachReceiver, f, RECEIVER_NOT_EXPORTED)
                receiverOn = true
            }
        } catch (e: Exception) {
            fail(e.message ?: e.toString())
        }
    }

    private fun openLink(): Link {
        CableSession.take()?.let { kept ->
            AppLog.i("Reaproveitando a conexão aberta com o cabo (início imediato)")
            MirrorState.usbDeviceName = CableSession.deviceName
            return kept
        }
        val usb = getSystemService(UsbManager::class.java)
        val prefs = Presets.prefs(this)
        val host = prefs.getString("net_host", "")?.trim().orEmpty()
        val port = prefs.getString("net_port", "7236")?.trim()?.toIntOrNull() ?: 7236
        val d = CableDetector.detect(this)
        AppLog.i("Detecção: ${d.kind} ${d.name}")
        return when (d.kind) {
            CableDetector.Kind.AOA -> openUsb()
            CableDetector.Kind.USB_DEVICE -> {
                var dev = d.device!!
                if (!usb.hasPermission(dev)) throw IllegalStateException("Sem permissão para o dispositivo USB")
                val proto = MirrorConfig.from(prefs).protocol
                if (HostTransport.isAppleMode(dev)) {
                    HostTransport.switchFromAppleMode(usb, dev)
                    throw IllegalStateException("O cabo foi trocado para o modo Android. Toque em Iniciar de novo em alguns segundos.")
                }
                if (proto == Protocol.ONEBIT || (proto == Protocol.AUTO && HostTransport.isOneBitDevice(dev))) {
                    MirrorState.usbDeviceName = dev.deviceName
                    awaitOneBit(OneBitLink(HostTransport(usb, dev), "${CableDetector.deviceLabel(dev)} (onebit host)") { screenInfo() })
                } else {
                    UsbDeviceLink(usb, dev, CableDetector.deviceLabel(dev)).also { MirrorState.usbDeviceName = it.deviceName }
                }
            }
            CableDetector.Kind.NETWORK, CableDetector.Kind.NONE -> {
                if (host.isEmpty()) throw IllegalStateException(
                    if (d.kind == CableDetector.Kind.NETWORK) "Rede USB detectada, mas o endereço do cabo não foi encontrado. Use Diagnóstico → Procurar cabo na rede USB."
                    else "Nenhum cabo LD39/LD29 detectado")
                TcpLink(host, port)
            }
        }
    }

    private fun openUsb(): Link {
        val usb = getSystemService(UsbManager::class.java)
        val acc = usb.accessoryList?.firstOrNull() ?: throw IllegalStateException("Nenhum cabo LD39/LD29 detectado")
        if (!usb.hasPermission(acc)) throw IllegalStateException("Sem permissão para o cabo USB")
        val pfd = usb.openAccessory(acc) ?: throw IllegalStateException("Não foi possível abrir o cabo")
        val name = listOfNotNull(acc.manufacturer, acc.model).joinToString(" ").ifBlank { "Cabo USB" }
        AppLog.i("Cabo aberto: $name v${acc.version} (${acc.description})")

        val proto = MirrorConfig.from(Presets.prefs(this)).protocol
        val isOneBit = (acc.manufacturer ?: "").contains("onebit", true) || (acc.model ?: "").contains("onebit", true)
        if (proto == Protocol.ONEBIT || (proto == Protocol.AUTO && isOneBit)) {
            return awaitOneBit(OneBitLink(AoaTransport(pfd), "$name (onebit)") { screenInfo() })
        }

        var logged = 0
        return UsbLink(pfd, name) { buf, n ->
            MirrorState.rxBytes.addAndGet(n.toLong())
            val hex = buildString { for (k in 0 until minOf(n, 48)) append(String.format("%02X ", buf[k])) }
            MirrorState.rxHex = hex
            if (logged++ < 10) AppLog.i("Cabo enviou $n bytes: $hex")
        }.also { it.start() }
    }

    private fun awaitOneBit(first: OneBitLink): Link {
        var link = first
        var attempt = 1
        while (true) {
            link.start()
            AppLog.i("onebit: aguardando o cabo pedir o espelhamento… (tentativa $attempt)")
            if (link.awaitStart(3_000) != null) return link
            if (link.heartbeatSeen) {
                // batimentos sem pedido de espelhamento = cabo preso na sessão anterior: retoma direto
                link.resumeWithoutHandshake()
                return link
            }
            if (link.awaitStart(3_000) != null) return link
            link.close()
            val heardSomething = MirrorState.rxBytes.get() > 0
            if (attempt >= 4) throw IllegalStateException(
                if (!heardSomething) "O cabo não respondeu. Desconecte e conecte de novo o cabo (e confira a energia USB)."
                else "O cabo respondeu mas não pediu o espelhamento. Desconecte e conecte o cabo.")
            // o cabo ainda está preso na sessão anterior: ficando 4 s sem resposta ele reinicia o protocolo
            AppLog.i("onebit: cabo não iniciou; deixando ele reiniciar a sessão e tentando de novo")
            Thread.sleep(4_000)
            attempt++
            MirrorState.rxBytes.set(0)
            link = reopenOneBit()
        }
    }

    /** Abre de novo o mesmo cabo (host ou acessório) para uma nova tentativa de handshake. */
    private fun reopenOneBit(): OneBitLink {
        val usb = getSystemService(UsbManager::class.java)
        usb.accessoryList?.firstOrNull()?.let { acc ->
            val pfd = usb.openAccessory(acc) ?: throw IllegalStateException("Não foi possível reabrir o cabo")
            return OneBitLink(AoaTransport(pfd), "${acc.manufacturer} ${acc.model} (onebit)") { screenInfo() }
        }
        // o cabo reinicia reconectando no USB: espera ele voltar (até 10 s)
        var dev: android.hardware.usb.UsbDevice? = null
        val deadline = System.currentTimeMillis() + 10_000
        while (dev == null && System.currentTimeMillis() < deadline) {
            dev = CableDetector.candidates(usb).firstOrNull { HostTransport.isOneBitDevice(it) && usb.hasPermission(it) }
            if (dev == null) Thread.sleep(300)
        }
        if (dev == null) throw IllegalStateException("O cabo não voltou após reiniciar. Desconecte e conecte de novo.")
        MirrorState.usbDeviceName = dev.deviceName
        return OneBitLink(HostTransport(usb, dev), "${CableDetector.deviceLabel(dev)} (onebit host)") { screenInfo() }
    }

    /** [larguraAtual, alturaAtual, ângulo, ladoMaior, ladoMenor] da tela do celular. */
    private fun screenInfo(): IntArray {
        val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
        val d = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") d.getRealMetrics(m)
        return intArrayOf(m.widthPixels, m.heightPixels, d.rotation * 90,
            maxOf(m.widthPixels, m.heightPixels), minOf(m.widthPixels, m.heightPixels))
    }

    @Volatile private var reconnecting = false

    /**
     * O cabo sumiu, reiniciou ou parou de responder: a captura de tela continua viva
     * (no Android 14+ ela não pode ser recriada sem pedir permissão de novo) e o app
     * procura o cabo por até 60 s, refaz o handshake e retoma o vídeo.
     */
    private fun reconnect(reason: String) {
        val p = pipeline ?: return
        if (reconnecting || stopping) return
        reconnecting = true
        AppLog.i("Reconectando ao cabo ($reason)…")
        MirrorState.linkName = "Reconectando…"
        Thread({
            p.releaseLink()
            val deadline = System.currentTimeMillis() + 60_000
            var asked = false
            var ok = false
            while (!stopping && pipeline === p && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(800) } catch (_: InterruptedException) { break }
                try {
                    val usb = getSystemService(UsbManager::class.java)
                    // cabo reenumerado perde a permissão: pede de novo uma vez
                    CableDetector.candidates(usb).firstOrNull()?.let { dev ->
                        if (!usb.hasPermission(dev) && !asked) {
                            asked = true
                            usb.requestPermission(dev, android.app.PendingIntent.getBroadcast(this, 3,
                                Intent("com.ldmirror.USB_PERMISSION").setPackage(packageName),
                                if (Build.VERSION.SDK_INT >= 31) android.app.PendingIntent.FLAG_MUTABLE else 0))
                        }
                    }
                    MirrorState.rxBytes.set(0)
                    val link = openLink()
                    p.attachLink(link)
                    ok = true
                    break
                } catch (e: Exception) {
                    // cabo ainda não voltou; tenta de novo
                }
            }
            reconnecting = false
            if (!ok && !stopping && pipeline === p) main.post { fail("Cabo não voltou depois de: $reason") }
        }, "reconnect").start()
    }

    private fun fail(msg: String) {
        MirrorState.starting = false
        AppLog.i("Parado: $msg")
        MirrorState.lastError = msg
        shutdown()
    }

    private fun shutdownPipeline(keepCable: Boolean = false) {
        runCatching { pipeline?.stop(keepCable) }
        pipeline = null
        MirrorState.running = false
    }

    private fun shutdown(keepCable: Boolean = false) {
        com.ldmirror.app.ui.LatencyOverlay.hide()
        ScreenShareProtection.restore(this)
        stopping = true
        MirrorState.starting = false
        shutdownPipeline(keepCable)
        if (receiverOn) { runCatching { unregisterReceiver(detachReceiver) }; receiverOn = false }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        ScreenShareProtection.restore(this)
        shutdownPipeline()
        if (receiverOn) runCatching { unregisterReceiver(detachReceiver) }
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, MirrorService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, App.CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(MirrorConfig.from(Presets.prefs(this)).summary())
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .build()
    }

    companion object {
        const val ACTION_START = "com.ldmirror.START"
        const val ACTION_STOP = "com.ldmirror.STOP"
        const val ACTION_FULLSCREEN = "com.ldmirror.FULLSCREEN"
        const val ACTION_APPLY_MODE = "com.ldmirror.APPLY_MODE"
        const val ACTION_TV_RES = "com.ldmirror.TV_RES"
        const val EXTRA_ON = "on"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_TEST = "test"
        private const val NOTIF_ID = 7
    }
}
