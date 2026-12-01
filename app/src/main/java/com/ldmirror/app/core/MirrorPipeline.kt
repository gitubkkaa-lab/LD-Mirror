package com.ldmirror.app.core

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Núcleo do espelhamento. Cada etapa roda na sua própria thread, para que uma etapa
 * lenta nunca segure as outras:
 *
 *   [GPU/SurfaceFlinger] -> VirtualDisplay -> Surface -> [codificador HW]
 *        thread "enc"   (prioridade de display): recebe quadros codificados, copia p/ buffer do pool
 *        thread "usb-tx"(prioridade de display): envia ao cabo, mede tempo, ajusta bitrate
 *        thread "usb-rx"(baixa prioridade):     lê o que o cabo responde
 *
 * Latência: fila curta (1 quadro no modo Jogo). Se o cabo/USB atrasar, quadros são
 * DESCARTADOS e um quadro-chave é pedido; o atraso nunca se acumula.
 */
class MirrorPipeline(
    private val ctx: Context,
    initialCfg: MirrorConfig,
    private val projection: MediaProjection,
    initialLink: Link,
    private val onFatal: (String) -> Unit,
    /** O cabo sumiu/travou: a captura continua e o serviço tenta reconectar. */
    private val onLinkLost: (String) -> Unit = onFatal,
) {
    /** Configuração em uso; muda quando o modo é trocado durante a transmissão. */
    @Volatile private var cfg: MirrorConfig = initialCfg

    private val encThread = HandlerThread("enc",
        if (cfg.realtimePriority) Process.THREAD_PRIORITY_URGENT_DISPLAY else Process.THREAD_PRIORITY_DISPLAY)
    private lateinit var encHandler: Handler
    @Volatile private var link: Link = initialLink
    @Volatile private var onebit: OneBitLink? = initialLink as? OneBitLink
    private val deviceReq = (initialLink as? OneBitLink)?.startRequest
    /** true enquanto não há cabo: os quadros são descartados em vez de enfileirar. */
    @Volatile private var linkDown = false
    // ---------- tela cheia pela GPU ----------
    private var stretch = false
    private var vdW = 0
    private var vdH = 0
    /** false se a GPU falhou uma vez: volta para o modo com faixas pretas (nada quebra). */
    @Volatile private var glOk = true
    private var gl: GlScaler? = null
    private var glThread: HandlerThread? = null

    /** Superfície onde a tela é desenhada: o codificador direto, ou a GPU (tela cheia). */
    private fun surfaceFor(enc: VideoEncoder): Surface {
        runCatching { gl?.release() }; gl = null
        if (stretch && vdW > 0) {
            try {
                val t = glThread ?: HandlerThread("gl", Process.THREAD_PRIORITY_URGENT_DISPLAY).also { it.start(); glThread = it }
                val g = GlScaler(enc.surface, vdW, vdH, t.looper)
                g.start()
                gl = g
                return g.inputSurface
            } catch (e: Throwable) {
                AppLog.i("Tela cheia pela GPU indisponível ($e); usando faixas pretas")
                glOk = false; stretch = false
            }
        }
        return enc.surface
    }
    private fun vdWidth(enc: VideoEncoder) = if (gl != null) vdW else enc.width
    private fun vdHeight(enc: VideoEncoder) = if (gl != null) vdH else enc.height

    /** Tela cheia na TV (pode mudar durante a transmissão). */
    @Volatile private var fullScreen = Presets.prefs(ctx).getBoolean("tv_fullscreen", false)
    private var lastReqW = 0
    private var lastReqH = 0
    /** Relógio de parede − relógio monotônico (o codificador usa o monotônico). */
    private val wallMinusMonoMs = System.currentTimeMillis() - System.nanoTime() / 1_000_000
    /** Um quadro se perdeu no envio: os próximos P-frames dependeriam dele (= rastro). Espera o quadro-chave. */
    @Volatile private var writerNeedsKey = false
    /** Último quadro-chave enviado ao cabo (para a rede de segurança contra tela verde). */
    private var lastKeySentNs = System.nanoTime()
    private var keySafetyNs = maxOf(1, cfg.iFrameIntervalSec) * 1_000_000_000L
    private var sendFailures = 0
    @Volatile private var angle = 0
    // +2: um quadro sendo enviado, até [queueDepth] esperando e 1 de folga para um quadro grande
    // não virar descarte (descarte = congelar até o próximo quadro-chave)
    // latência ultra: sem quadro de folga (o descarte de quadro velho cuida dos picos)
    private val pool = FramePool(cfg.queueDepth + if (initialCfg.ultra && initialCfg.lowLatency) 1 else 2, maxOf(256 * 1024, cfg.bitrateKbps * 1000 / 8 / cfg.fps * 6),
        direct = initialLink !is OneBitLink && initialLink !is UsbDeviceLink)

    @Volatile private var encoder: VideoEncoder? = null
    private var display: VirtualDisplay? = null
    private var csd: ByteArray? = null
    private var waitingKey = false
    private var waitingKeySinceNs = 0L
    @Volatile private var writerNeedsKeySinceNs = 0L
    /** Com intra-refresh, espera no máximo isto pelo quadro-chave; depois segue (a imagem se corrige em ~0,5 s). */
    private val maxKeyWaitNs = 120_000_000L
    private var restarts = 0
    @Volatile private var running = false

    private var writer: Thread? = null
    @Volatile private var writerTid = 0
    private var perf: PerfHint? = null

    // Bitrate adaptativo
    // no cabo onebit o bitrate já vem limitado pela tabela do nível escolhido pelo modo
    private fun computeTarget(c: MirrorConfig) = (c.bitrateKbps * 1000).let { b ->
        val r = deviceReq?.bitrate ?: -1
        if (r > 0 && c.cableLevel < 0) minOf(b, r) else b
    }
    private var targetBps = computeTarget(initialCfg)
    // modos de jogo: nunca cair abaixo de 50% (qualidade); o resto do alívio vem da resolução
    private fun floorOf(c: MirrorConfig, t: Int) = maxOf(1_000_000, if (c.lowLatency) t / 2 else t / 4)
    private var minBps = floorOf(initialCfg, targetBps)
    /** Resolução dinâmica: nível usado agora (pode ficar 1 abaixo do modo enquanto o cabo não acompanha). */
    /**
     * Escada automática de carga (modos de jogo):
     *   0 = resolução e fps do modo
     *   1 = um degrau de resolução abaixo (ex.: 720p→576p, 576p→480p)
     *   2 = degrau 1 + metade do fps (60→30): metade do trabalho de captura/codificação
     */
    @Volatile private var dynStep = 0
    /**
     * Exibição imediata: reescreve o SPS para o decodificador do cabo não segurar quadros.
     * Só é correto sem B-frames: garantido no Android 10+ (KEY_MAX_B_FRAMES=0) ou perfil Baseline.
     */
    private val fastDecode = Presets.prefs(ctx).getBoolean("fast_decode", true) &&
        (android.os.Build.VERSION.SDK_INT >= 29 || initialCfg.profile == "baseline") && initialCfg.codec == Codec.H264
    private var spsLogged = false
    private var heavySinceNs = 0L
    private var calmSinceNs = 0L
    private var lastStepNs = 0L
    private var encLatEmaUs = 0L

    /** fps efetivo no degrau atual. */
    private fun effFps() = if (dynStep >= 3) maxOf(30, cfg.fps / 2) else cfg.fps
    /** Configuração usada para criar o codificador no degrau atual. */
    private fun effCfg() = cfg.copy(fps = effFps(), turbo = cfg.maxClock && cfg.lowLatency && thermalFactor >= 1.0,
        bitrateKbps = if (dynStep > 0) maxOf(minBps, targetBps * 6 / 10) / 1000 else cfg.bitrateKbps)

    /** Resolução (índice na escada) e fps que um degrau produziria — para pular degraus que não mudam nada. */
    private fun stepSignature(step: Int): Pair<Int, Int> {
        val res = if (onebit != null && cfg.cableLevel >= 0) (cfg.cableLevel + 1 - minOf(step, 2)).coerceAtLeast(0)
                  else -minOf(step, 2)
        val fps = if (step >= 3) maxOf(30, cfg.fps / 2) else cfg.fps
        return res to fps
    }

    /** Próximo degrau acima/abaixo que realmente muda algo (ou null se não há). */
    private fun nextStep(dir: Int): Int? {
        val cur = stepSignature(dynStep)
        var s = dynStep + dir
        while (s in 0..3) {
            if (stepSignature(s) != cur) return s
            s += dir
        }
        return null
    }
    private var bigStreak = 0
    private var curBps = targetBps
    private var congest = 0
    private var lastChangeNs = 0L
    private val dropSignal = AtomicInteger()
    private var frameBudgetNs = 1_000_000_000L / initialCfg.fps

    private val dm = ctx.getSystemService(DisplayManager::class.java)

    private val codecCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}
        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            AppLog.i("Formato de saída: $format")
        }
        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (codec !== encoder?.codec) return
            onEncoded(codec, index, info)
        }
        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (codec !== encoder?.codec) return
            AppLog.i("Erro no codificador: ${e.diagnosticInfo}")
            if (++restarts > 3) { onFatal("Codificador falhou repetidamente"); return }
            encHandler.post { reconfigure(force = true) }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (id != Display.DEFAULT_DISPLAY) return
            // O Android troca 60/120 Hz o tempo todo e cada troca gera este evento: agrupa
            // e só recalcula 250 ms depois do último (rotação continua instantânea na prática).
            encHandler.removeCallbacks(displayCheck)
            encHandler.postDelayed(displayCheck, 250)
        }
    }

    private val displayCheck = Runnable {
        try { reconfigure(force = false) } catch (t: Throwable) { onFatal("Erro ao girar a tela: $t") }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() { onFatal("Compartilhamento de tela encerrado") }
    }

    fun start() {
        running = true
        MirrorState.reset()
        encThread.start()
        encHandler = Handler(encThread.looper)
        projection.registerCallback(projectionCallback, encHandler)

        val (w, h, dpi) = targetGeometry()
        lastReqW = w; lastReqH = h
        val enc = VideoEncoder(effCfg(), encHandler, codecCallback)
        enc.start(w, h)
        encoder = enc
        // o cabo precisa saber a resolução real antes do primeiro quadro
        onebit?.sendStartResponse(enc.width, enc.height, curBps)
        watchLink(onebit)
        val target = surfaceFor(enc)
        display = projection.createVirtualDisplay(
            "LDMirror", vdWidth(enc), vdHeight(enc), dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, target, null, encHandler
        )
        dm.registerDisplayListener(displayListener, encHandler)
        watchThermal()
        publish(enc)

        if (onebit != null && cfg.profile != "baseline") {
            profileGuardFromNs = System.nanoTime() + 3_000_000_000L
            profileGuardUntilNs = System.nanoTime() + 20_000_000_000L
        }
        writer = Thread({ writeLoop() }, "usb-tx").also { it.start() }
        if (cfg.perfHint) encHandler.post {
            // espera a thread usb-tx publicar seu id
            val deadline = System.nanoTime() + 200_000_000
            while (writerTid == 0 && System.nanoTime() < deadline) Thread.yield()
            val tids = if (writerTid != 0) intArrayOf(encThread.threadId, writerTid) else intArrayOf(encThread.threadId)
            perf = runCatching { PerfHint(ctx, tids, frameBudgetNs / 2) }.getOrNull()
            MirrorState.perfHint = perf?.active == true
        }
    }

    /** Perfil Main/High: se o cabo reiniciar/cair logo no começo, ele não aceita → volta para Baseline sozinho. */
    private var profileGuardUntilNs = 0L
    private var profileGuardFromNs = 0L

    private fun profileRejected(why: String) {
        val now = System.nanoTime()
        // os primeiros 3 s ficam de fora: no início o cabo às vezes pede o vídeo 2x (normal)
        if (onebit == null || cfg.profile == "baseline" || now < profileGuardFromNs || now > profileGuardUntilNs) return
        profileGuardUntilNs = 0L
        Presets.prefs(ctx).edit().putString("onebit_profile", "baseline").apply()
        val msg = "Seu cabo não aceitou o perfil ${cfg.profile.replaceFirstChar { it.uppercase() }} ($why). Voltei para Baseline automaticamente."
        AppLog.i(msg)
        MirrorState.notice = msg
        applyConfig(cfg.copy(profile = "baseline"))
    }

    private fun watchLink(ob: OneBitLink?) {
        ob ?: return
        ob.desiredTvRes = MirrorConfig.tvResIndex(Presets.prefs(ctx))
        ob.desiredLevel = cfg.cableLevel
        ob.desiredQuality = cfg.cableQuality
        ob.onRestartRequested = { encHandler.post { profileRejected("o cabo reiniciou o vídeo"); runCatching { reconfigure(force = true) } } }
        ob.onLost = { reason -> linkLost(reason) }
    }

    private fun linkLost(reason: String) {
        if (!running || linkDown) return
        if (::encHandler.isInitialized) encHandler.post { profileRejected("a conexão caiu") }
        linkDown = true
        MirrorState.linkName = "Reconectando…"
        onLinkLost(reason)
    }

    /** Libera o cabo atual (ex.: travado) para que a reconexão consiga abri-lo de novo. */
    fun releaseLink() {
        linkDown = true
        runCatching { link.close() }
    }

    /** Liga um novo cabo (ou o mesmo, após reiniciar) sem parar a captura de tela. */
    fun attachLink(newLink: Link) {
        encHandler.post {
            if (!running) { newLink.close(); return@post }
            val old = link
            link = newLink
            onebit = newLink as? OneBitLink
            watchLink(onebit)
            sendFailures = 0
            runCatching { if (old !== newLink) old.close() }
            AppLog.i("Cabo reconectado: ${newLink.name}")
            linkDown = false
            // recomeça o fluxo: resposta STAR + SPS/PPS + quadro-chave
            runCatching { reconfigure(force = true) }
            MirrorState.linkName = newLink.name
        }
    }

    /** [keepCable]: em "Parar", mantém a conexão com o cabo viva para o próximo Iniciar. */
    fun stop(keepCable: Boolean = false) {
        if (!running) return
        running = false
        writer?.interrupt()
        runCatching { dm.unregisterDisplayListener(displayListener) }
        encHandler.removeCallbacks(displayCheck)
        unwatchThermal()
        val done = Object()
        encHandler.post {
            runCatching { display?.release() }
            display = null
            runCatching { gl?.release() }; gl = null
            encoder?.release()
            encoder = null
            perf?.close()
            synchronized(done) { done.notifyAll() }
        }
        synchronized(done) { runCatching { done.wait(1000) } }
        runCatching { projection.unregisterCallback(projectionCallback) }
        runCatching { projection.stop() }
        val ob = onebit
        if (keepCable && ob != null && ob.isAlive && !linkDown) CableSession.park(ob, MirrorState.usbDeviceName)
        else link.close()
        runCatching { writer?.join(500) }
        encThread.quitSafely()
        glThread?.quitSafely(); glThread = null
        MirrorState.running = false
    }

    /**
     * Troca de modo durante a transmissão: aplica a nova configuração sem pedir de novo a
     * permissão de captura (reinicia só o codificador; na TV é uma piscada).
     */
    fun applyConfig(newCfg: MirrorConfig) {
        encHandler.post {
            if (!running) return@post
            cfg = newCfg
            targetBps = computeTarget(newCfg)
            minBps = floorOf(newCfg, targetBps)
            dynStep = 0
            curBps = targetBps
            frameBudgetNs = 1_000_000_000L / newCfg.fps
            keySafetyNs = maxOf(1, newCfg.iFrameIntervalSec) * 1_000_000_000L
            onebit?.let { it.setDefinition(newCfg.cableLevel, newCfg.cableQuality) }
            AppLog.i("Modo aplicado durante a transmissão: ${newCfg.summary()}")
            runCatching { reconfigure(force = true) }
        }
    }

    /** O cabo em uso é onebit? (a configuração precisa dos ajustes de compatibilidade) */
    val oneBitRequest: OneBitLink.StartRequest? get() = onebit?.startRequest
    val isOneBit: Boolean get() = onebit != null

    fun setTvResolution(index: Int) { onebit?.desiredTvRes = index }

    /** Liga/desliga a tela cheia sem parar a transmissão. */
    fun setFullScreen(on: Boolean) {
        fullScreen = on
        encHandler.post { runCatching { reconfigure(force = true) } }
    }

    /** Calcula resolução de saída mantendo a proporção da tela do celular. */
    private fun targetGeometry(): Triple<Int, Int, Int> {
        stretch = false; vdW = 0; vdH = 0
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
        val realShort = minOf(m.widthPixels, m.heightPixels)
        val realLong = maxOf(m.widthPixels, m.heightPixels)
        angle = dm.getDisplay(Display.DEFAULT_DISPLAY).rotation * 90
        var s = if (cfg.shortSide == 0) realShort else minOf(cfg.shortSide, realShort)
        var l = (s.toLong() * realLong / realShort).toInt()
        val phoneLandscape = m.widthPixels > m.heightPixels
        val landscape: Boolean
        if (onebit != null && cfg.cableLevel >= 0) {
            // Resolução do nível que o modo escolheu (o cabo foi avisado via SetDefinition)
            // escada de resolução: 480p, 576p, 720p, 1080p (o fps só cai no último degrau)
            val ladder = arrayOf(intArrayOf(854, 480), intArrayOf(1024, 576), intArrayOf(1280, 720), intArrayOf(1920, 1080))
            val idx = (cfg.cableLevel + 1 - minOf(dynStep, 2)).coerceAtLeast(0)
            l = ladder[idx][0]; s = ladder[idx][1]
            if (phoneLandscape) {
                landscape = true
                if (fullScreen && glOk) {
                    // Tela cheia: a tela do celular (ex.: 20:9) é capturada inteira e ESTICADA na GPU
                    // para o vídeo 16:9 → preenche a TV sem cortar nada (o cabo não corta mais o lado).
                    stretch = true
                    vdW = ((s.toLong() * realLong / realShort).toInt() + 1) / 2 * 2
                    vdH = s
                }
            } else {
                // Em pé: vídeo em pé com a resolução inteira do nível (720x1280, 1080x1920…),
                // como o app original, e o cabo SEM esticar (ele coloca faixas nas laterais).
                landscape = false
            }
            // a tela cheia do próprio cabo corta a imagem: fica sempre desligada (quem estica é a GPU)
            onebit?.fullScreen = false
        } else {
            if (cfg.aspect169) {
                s = when {
                    cfg.shortSide in 1..480 -> 480
                    cfg.shortSide in 481..540 -> 540
                    cfg.shortSide in 541..576 -> 576
                    cfg.shortSide in 577..720 -> 720
                    cfg.shortSide in 721..900 -> 900
                    else -> 1080
                }
                l = when (s) { 480 -> 854; 540 -> 960; 576 -> 1024; 720 -> 1280; 900 -> 1600; else -> 1920 }
            }
            landscape = cfg.forceLandscape || phoneLandscape
            repeat(minOf(dynStep, 2)) { s = (s * 3 / 4) / 16 * 16; l = (l * 3 / 4) / 16 * 16 }
        }
        val dpi = (m.densityDpi * s.toFloat() / realShort * cfg.dpiScale).toInt().coerceAtLeast(120)
        return if (landscape) Triple(l, s, dpi) else Triple(s, l, dpi)
    }

    /** Recria o codificador (rotação ou erro) reutilizando o mesmo VirtualDisplay. */
    private fun reconfigure(force: Boolean) {
        if (!running) return
        val (w, h, dpi) = targetGeometry()
        val cur = encoder ?: return
        if (!force && w == lastReqW && h == lastReqH) return   // nada mudou: não reinicia o vídeo
        AppLog.i("Reconfigurando para ${w}x$h")
        lastReqW = w; lastReqH = h
        display?.surface = null
        runCatching { gl?.release() }; gl = null   // a GPU solta a superfície antes do codificador sair
        cur.release()
        // quadros do codificador antigo não podem chegar depois do novo SPS/PPS
        while (true) { val old = pool.ready.poll() ?: break; pool.free.offer(old) }
        writerNeedsKey = true
        val enc = VideoEncoder(effCfg(), encHandler, codecCallback)
        frameBudgetNs = 1_000_000_000L / effFps()
        try {
            enc.start(w, h)
        } catch (e: Exception) {
            onFatal("Falha ao reiniciar codificador: ${e.message}"); return
        }
        encoder = enc
        curBps = effCfg().bitrateKbps * 1000
        try { onebit?.sendStartResponse(enc.width, enc.height, curBps) } catch (e: Exception) { linkLost("resposta STAR falhou (${e.message})") }
        val target = surfaceFor(enc)
        display?.resize(vdWidth(enc), vdHeight(enc), dpi)
        display?.surface = target
        waitingKey = false
        publish(enc)
    }

    private fun publish(enc: VideoEncoder) {
        MirrorState.encoderName = enc.name
        MirrorState.size = "${enc.width}x${enc.height} @${effFps()}fps" + if (dynStep > 0) " (ajuste automático)" else ""
        MirrorState.currentBitrate = curBps
        MirrorState.linkName = link.name
        MirrorState.running = true
        MirrorState.starting = false
    }

    // ---------- thread "enc" ----------
    private fun onEncoded(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        val t0 = System.nanoTime()
        try {
            if (info.size <= 0 || (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
            val out = codec.getOutputBuffer(index) ?: return
            out.position(info.offset).limit(info.offset + info.size)
            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

            if (isConfig) {
                var c = ByteArray(info.size).also { out.get(it) }
                out.position(info.offset)
                if (fastDecode) SpsFixer.fixAnnexB(c)?.let { fixed ->
                    if (!spsLogged) { spsLogged = true; AppLog.i("SPS ajustado para exibição imediata no cabo (sem reordenação)") }
                    c = fixed
                }
                csd = c
            } else {
                MirrorState.encodeLatencyUs = t0 / 1000 - info.presentationTimeUs
            }

            if (waitingKey && !isKey && !isConfig) {
                if (cfg.intraRefresh && t0 - waitingKeySinceNs > maxKeyWaitNs) {
                    waitingKey = false   // não congela: o intra-refresh repara a imagem sozinho
                } else { MirrorState.dropped.incrementAndGet(); return }
            }

            var f = pool.free.poll()
            if (f == null && (isKey || isConfig)) f = pool.free.poll(8, TimeUnit.MILLISECONDS)
            if (f == null) {
                // O USB está atrasado: descarta em vez de enfileirar (o atraso não cresce)
                MirrorState.dropped.incrementAndGet()
                dropSignal.incrementAndGet()
                if (cfg.intraRefresh) {
                    // perde só ESTE quadro: o intra-refresh repara a imagem e o quadro-chave pedido chega logo
                    encoder?.requestKeyFrame()
                } else if (!waitingKey) { waitingKey = true; waitingKeySinceNs = t0; encoder?.requestKeyFrame() }
                return
            }
            if (isKey) { waitingKey = false; MirrorState.keyFrames.incrementAndGet() }

            val extra = csd
            val prepend = isKey && cfg.prependConfig && extra != null && encoder?.prependsHeaders == false
            f.ensure(Frame.HEADER_RESERVE + info.size + if (prepend) extra!!.size else 0)
            val b = f.buf
            b.clear()
            b.position(Frame.HEADER_RESERVE)
            if (prepend) b.put(extra!!)
            when {
                // configuração (SPS/PPS): manda a versão ajustada
                isConfig -> { f.ensure(Frame.HEADER_RESERVE + extra!!.size); f.buf.clear(); f.buf.position(Frame.HEADER_RESERVE); f.buf.put(extra) }
                // codificadores que repetem SPS dentro do quadro-chave: ajusta ali também
                isKey && fastDecode && encoder?.prependsHeaders == true -> {
                    val raw = ByteArray(out.remaining()).also { out.get(it) }
                    val fixed = SpsFixer.fixAnnexB(raw) ?: raw
                    f.ensure(Frame.HEADER_RESERVE + fixed.size); f.buf.clear(); f.buf.position(Frame.HEADER_RESERVE); f.buf.put(fixed)
                }
                else -> b.put(out)
            }
            f.payloadEnd = f.buf.position()
            f.ptsUs = info.presentationTimeUs
            f.key = isKey
            f.config = isConfig
            f.readyNs = System.nanoTime()
            pool.ready.offer(f)
        } catch (e: IllegalStateException) {
            // codec sendo liberado durante rotação
        } catch (t: Throwable) {
            AppLog.i("Erro na thread enc: $t")
        } finally {
            runCatching { codec.releaseOutputBuffer(index, false) }
        }
    }

    // ---------- thread "usb-tx" ----------
    private fun writeLoop() {
        try {
            writeLoopInner()
        } catch (t: Throwable) {
            if (running) onFatal("Erro no envio: $t")
        }
    }

    private fun writeLoopInner() {
        Process.setThreadPriority(
            if (cfg.realtimePriority) Process.THREAD_PRIORITY_URGENT_DISPLAY else Process.THREAD_PRIORITY_DISPLAY)
        writerTid = Process.myTid()
        val chunk = cfg.usbChunkKb * 1024
        while (running) {
            val f = try { pool.ready.poll(250, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { null } ?: continue
            if (linkDown) { pool.free.offer(f); writerNeedsKey = true; continue }   // sem cabo: descarta, não acumula
            // Latência ultra: este quadro já está velho e há um mais novo esperando → pula.
            // Com intra-refresh o pequeno defeito some em ~0,5 s; sem ele, pede quadro-chave.
            if (cfg.ultra && cfg.lowLatency && cfg.intraRefresh && !f.key && !f.config && pool.ready.isNotEmpty() &&
                System.nanoTime() / 1000 - f.ptsUs > 2 * frameBudgetNs / 1000) {
                pool.free.offer(f); MirrorState.dropped.incrementAndGet()
                continue
            }
            if (writerNeedsKey && writerNeedsKeySinceNs == 0L) writerNeedsKeySinceNs = System.nanoTime()
            if (writerNeedsKey && cfg.intraRefresh && System.nanoTime() - writerNeedsKeySinceNs > maxKeyWaitNs) {
                writerNeedsKey = false   // segue sem congelar; o intra-refresh corrige em ~0,5 s
            }
            if (!writerNeedsKey) writerNeedsKeySinceNs = 0L
            if (writerNeedsKey) {
                if (f.key || f.config) {
                    if (f.key) { writerNeedsKey = false; writerNeedsKeySinceNs = 0L }
                } else {
                    // P-frame cuja referência não chegou ao cabo: mandar = rastro na TV até o próximo quadro-chave
                    pool.free.offer(f); MirrorState.dropped.incrementAndGet(); continue
                }
            }
            pace(f)
            val t0 = System.nanoTime()
            try {
                val n = packetize(f)
                link.write(f.buf, chunk)
                MirrorState.bytes.addAndGet(n.toLong())
                MirrorState.frames.incrementAndGet()
                sendFailures = 0
                val now = System.nanoTime()
                if (f.key) lastKeySentNs = now
                else if (now - lastKeySentNs > keySafetyNs + 300_000_000L) {
                    // o codificador não mandou quadro-chave no prazo: pede um (evita tela verde longa)
                    lastKeySentNs = now
                    encoder?.requestKeyFrame()
                }
            } catch (e: Exception) {
                pool.free.offer(f)
                if (!running) return
                // falha momentânea: descarta este quadro e pede um quadro-chave (como o app original)
                MirrorState.dropped.incrementAndGet()
                if (!cfg.intraRefresh) writerNeedsKey = true
                encoder?.requestKeyFrame()
                if (++sendFailures >= 5) linkLost("envio USB falhou ${sendFailures}x (${e.message})")
                else AppLog.i("Envio falhou (${e.message}); quadro descartado")
                continue
            }
            val dt = System.nanoTime() - t0
            pool.free.offer(f)
            MirrorState.writeUs = dt / 1000
            MirrorState.queue = pool.ready.size
            perf?.report(dt)
            // atraso no celular: da captura da tela até o último byte entregar ao cabo
            if (f.ptsUs > 0) {
                val lat = System.nanoTime() / 1000 - f.ptsUs
                MirrorState.phoneLatencyUs = (MirrorState.phoneLatencyUs * 7 + lat) / 8
            }
            adapt(dt, pool.ready.size, f.payloadEnd - Frame.HEADER_RESERVE, f.key)
        }
    }

    // ---------- estabilizador de quadros ----------
    private val pacing = Presets.prefs(ctx).getBoolean("frame_pacing", true)
    private val latRing = LongArray(64)
    private var latCount = 0
    private var paceOffsetNs = 0L
    private val sortBuf = LongArray(64)

    /**
     * Envia cada quadro a um intervalo FIXO depois da captura, em vez de "assim que codificou".
     * O tempo de codificação varia de quadro para quadro (3–12 ms); sem isto, eles chegam ao cabo em
     * ritmo irregular (tranco). O intervalo é o p90 do último segundo, limitado a 1 quadro, e nunca
     * espera se já houver um quadro mais novo na fila (não acumula atraso).
     */
    private fun pace(f: Frame) {
        if (!pacing || !cfg.lowLatency || f.ptsUs <= 0) return
        val lat = f.readyNs - f.ptsUs * 1000
        if (lat in 0..200_000_000L) {
            latRing[latCount and 63] = lat; latCount++
            if (latCount and 15 == 0 && latCount >= 32) {
                val n = minOf(latCount, 64)
                System.arraycopy(latRing, 0, sortBuf, 0, n)
                java.util.Arrays.sort(sortBuf, 0, n)
                paceOffsetNs = minOf(sortBuf[n * 9 / 10], frameBudgetNs)
            }
        }
        if (paceOffsetNs <= 0 || pool.ready.isNotEmpty() || f.key || f.config) return
        val wait = f.ptsUs * 1000 + paceOffsetNs - System.nanoTime()
        if (wait in 200_000L..frameBudgetNs) java.util.concurrent.locks.LockSupport.parkNanos(wait)
    }

    /** Monta o cabeçalho (se houver) no espaço reservado antes do quadro. Retorna bytes a enviar. */
    private fun packetize(f: Frame): Int {
        val b = f.buf
        val payload = f.payloadEnd - Frame.HEADER_RESERVE
        var start = Frame.HEADER_RESERVE
        val ob = onebit
        if (ob != null) {
            // Horário do quadro: momento da CAPTURA + atraso médio do celular. Fica igual ao
            // "horário após codificar" do app original, mas sem a variação da fila → ritmo uniforme na TV.
            val ts = if (f.ptsUs > 0) f.ptsUs / 1000 + wallMinusMonoMs + MirrorState.phoneLatencyUs / 1000
                     else System.currentTimeMillis()
            start = OneBitLink.writeVideoHeader(b, Frame.HEADER_RESERVE, payload, ob.nextMagic(), angle, ts.toInt())
            b.limit(f.payloadEnd)
            b.position(start)
            return f.payloadEnd - start
        }
        when (cfg.protocol) {
            Protocol.RAW_ANNEXB, Protocol.AUTO, Protocol.ONEBIT -> {}
            Protocol.LENGTH_PREFIX -> { start -= 4; b.putInt(start, payload) }
            Protocol.FRAMED -> {
                start -= 16
                b.put(start, 'L'.code.toByte()); b.put(start + 1, 'D'.code.toByte())
                b.put(start + 2, 'M'.code.toByte()); b.put(start + 3, 'V'.code.toByte())
                val flags = (if (f.key) 1 else 0) or (if (f.config) 2 else 0)
                b.put(start + 4, flags.toByte())
                b.put(start + 5, (if (cfg.codec == Codec.HEVC) 1 else 0).toByte())
                b.putShort(start + 6, 0)
                b.putInt(start + 8, (f.ptsUs / 1000).toInt())
                b.putInt(start + 12, payload)
            }
        }
        b.limit(f.payloadEnd)
        b.position(start)
        return f.payloadEnd - start
    }

    /**
     * Controle de atraso independente do jogo. Mantém o tamanho de cada quadro perto do que o
     * cabo decodifica no tempo de 1 quadro, reagindo em até ~100 ms a:
     *  - quadros grandes demais (cena pesada / muito detalhe, ex.: Minecraft) → o cabo atrasaria
     *  - USB lento ou fila (o cabo segurando dados)
     *  - codificação lenta (jogo pesado disputando o processador/GPU)
     *  - celular esquentando (limite térmico)
     * e devolve a qualidade aos poucos quando tudo normaliza.
     */
    private fun adapt(writeNs: Long, backlog: Int, frameBytes: Int, key: Boolean) {
        if (!cfg.adaptiveBitrate) return
        val enc = encoder ?: return
        val now = System.nanoTime()
        val ceiling = (targetBps * thermalFactor).toInt().coerceAtLeast(minBps)
        val budgetBytes = curBps / 8 / effFps()
        bigStreak = if (!key && frameBytes > budgetBytes * 3) bigStreak + 1 else 0
        val bigFrame = bigStreak >= 2   // um quadro grande isolado é normal; dois seguidos = cena pesada
        val slowEncode = MirrorState.encodeLatencyUs * 1000 > frameBudgetNs * 2
        val drops = dropSignal.getAndSet(0)
        val pressure = drops > 0 || writeNs > frameBudgetNs * 9 / 10 || backlog > cfg.queueDepth || bigFrame || slowEncode
        if (curBps > ceiling) {
            curBps = ceiling; enc.setBitrate(curBps); lastChangeNs = now
            MirrorState.currentBitrate = curBps
            return
        }
        // Escada de carga (modos de jogo). O sinal principal é o atraso DENTRO do celular
        // (captura → codificado): quando o jogo ocupa GPU/CPU, ele sobe antes de tudo.
        // Desce 1 degrau após 0,6 s de sobrecarga; sobe de volta após 12 s tranquilo.
        if (cfg.lowLatency) {
            encLatEmaUs = (encLatEmaUs * 3 + MirrorState.encodeLatencyUs) / 4
            val budgetUs = 1_000_000L / effFps()
            val phoneSlow = encLatEmaUs > maxOf(35_000L, budgetUs * 5 / 2)
            // Só a sobrecarga do CELULAR mexe em resolução/fps (cada troca reinicia o vídeo = piscada).
            // Lentidão do lado do cabo é resolvida só com bitrate, sem reiniciar nada.
            val heavy = phoneSlow
            if (heavy) {
                calmSinceNs = 0L
                if (heavySinceNs == 0L) heavySinceNs = now
                val next = nextStep(+1)
                if (next != null && now - heavySinceNs > 600_000_000L && now - lastStepNs > 1_500_000_000L) {
                    val lat = encLatEmaUs / 1000
                    dynStep = next; heavySinceNs = 0; lastStepNs = now; encLatEmaUs = 0
                    AppLog.i("Celular sobrecarregado (atraso no celular $lat ms): degrau $dynStep — " +
                        if (dynStep <= 2) "menos resolução" else "metade do fps")
                    encHandler.post { runCatching { reconfigure(force = true) } }
                    return
                }
            } else {
                heavySinceNs = 0L
                if (dynStep > 0 && !pressure && curBps >= ceiling * 9 / 10) {
                    if (calmSinceNs == 0L) calmSinceNs = now
                    if (now - calmSinceNs > 12_000_000_000L && now - lastStepNs > 5_000_000_000L) {
                        dynStep = nextStep(-1) ?: 0; calmSinceNs = 0; lastStepNs = now; encLatEmaUs = 0
                        AppLog.i("Carga normalizou: voltando para o degrau $dynStep")
                        encHandler.post { runCatching { reconfigure(force = true) } }
                        return
                    }
                } else calmSinceNs = 0L
            }
        }
        if (pressure) {
            congest += 1 + drops + (if (bigFrame) 1 else 0)
            if (congest >= 3 && now - lastChangeNs > 120_000_000L && curBps > minBps) {
                curBps = maxOf(minBps, curBps * 3 / 4)
                enc.setBitrate(curBps)
                lastChangeNs = now; congest = 0
                MirrorState.currentBitrate = curBps
            }
        } else {
            if (congest > 0) congest--
            if (curBps < ceiling && now - lastChangeNs > (if (cfg.lowLatency) 800_000_000L else 1_500_000_000L)) {
                curBps = minOf(ceiling, curBps * 115 / 100)
                enc.setBitrate(curBps)
                lastChangeNs = now
                MirrorState.currentBitrate = curBps
            }
        }
    }

    // ---------- temperatura ----------
    @Volatile private var thermalFactor = 1.0
    private var thermalListener: Any? = null

    private fun watchThermal() {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        val pm = ctx.getSystemService(android.os.PowerManager::class.java) ?: return
        val l = android.os.PowerManager.OnThermalStatusChangedListener { st ->
            val wasCool = thermalFactor >= 1.0
            thermalFactor = when {
                st >= android.os.PowerManager.THERMAL_STATUS_SEVERE -> 0.5
                st >= android.os.PowerManager.THERMAL_STATUS_MODERATE -> 0.7
                else -> 1.0
            }
            // esquentou com o codificador no turbo: reconfigura sem turbo para não piorar o calor
            if (wasCool && thermalFactor < 1.0 && running && cfg.maxClock && cfg.lowLatency)
                encHandler.post { runCatching { reconfigure(force = true) } }
            MirrorState.thermal = st
            AppLog.i("Temperatura do celular: nível $st → bitrate máx. ${(thermalFactor * 100).toInt()}%")
        }
        runCatching { pm.addThermalStatusListener(ctx.mainExecutor, l); thermalListener = l }
    }

    private fun unwatchThermal() {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        val l = thermalListener as? android.os.PowerManager.OnThermalStatusChangedListener ?: return
        runCatching { ctx.getSystemService(android.os.PowerManager::class.java)?.removeThermalStatusListener(l) }
    }
}
