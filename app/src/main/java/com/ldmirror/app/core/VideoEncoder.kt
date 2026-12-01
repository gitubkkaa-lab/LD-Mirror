package com.ldmirror.app.core

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.view.Surface

/**
 * Codificador por hardware com entrada por Surface: o VirtualDisplay desenha direto no
 * codificador (cópia zero, a CPU não toca nos pixels).
 */
class VideoEncoder(
    private val cfg: MirrorConfig,
    private val handler: Handler,
    private val callback: MediaCodec.Callback,
) {
    lateinit var codec: MediaCodec
        private set
    lateinit var surface: Surface
        private set
    var width = 0
        private set
    var height = 0
        private set
    var name = ""
        private set
    var prependsHeaders = false
        private set
    private var vendorKeys = true

    fun start(reqW: Int, reqH: Int) {
        val info = findEncoder(cfg.codec.mime) ?: throw IllegalStateException("Sem codificador ${cfg.codec.mime}")
        val caps = info.getCapabilitiesForType(cfg.codec.mime)
        val (w, h) = fitSize(caps, reqW, reqH)
        width = w; height = h; name = info.name

        codec = MediaCodec.createByCodecName(info.name)
        codec.setCallback(callback, handler)
        try {
            try {
                codec.configure(fullFormat(caps), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                // tenta de novo só sem a chave específica do fabricante antes de cair no básico
                AppLog.i("Ajuste do fabricante recusado; tentando sem ele")
                codec.reset(); codec.setCallback(callback, handler)
                vendorKeys = false
                codec.configure(fullFormat(caps), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        } catch (e: Exception) {
            AppLog.i("Formato completo recusado (${e.message}); usando formato básico")
            codec.reset()
            codec.setCallback(callback, handler)
            prependsHeaders = false
            codec.configure(basicFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        surface = codec.createInputSurface()
        codec.start()
        AppLog.i("Codificador $name ${w}x$h @${cfg.fps}fps ${cfg.bitrateKbps}kbps ${cfg.bitrateMode}")
    }

    private fun basicFormat(): MediaFormat =
        MediaFormat.createVideoFormat(cfg.codec.mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrateKbps * 1000)
            setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, cfg.iFrameIntervalSec)
        }

    private fun fullFormat(caps: CodecCapabilities): MediaFormat = basicFormat().apply {
        val enc = caps.encoderCapabilities
        val mode = when (cfg.bitrateMode) {
            "vbr" -> EncoderCapabilities.BITRATE_MODE_VBR
            "cq" -> EncoderCapabilities.BITRATE_MODE_CQ
            else -> EncoderCapabilities.BITRATE_MODE_CBR
        }
        if (enc.isBitrateModeSupported(mode)) setInteger(MediaFormat.KEY_BITRATE_MODE, mode)

        pickProfile(caps)?.let { (profile, level) ->
            setInteger(MediaFormat.KEY_PROFILE, profile)
            setInteger(MediaFormat.KEY_LEVEL, level)
        }

        if (cfg.realtimePriority) setInteger(MediaFormat.KEY_PRIORITY, 0) // 0 = tempo real
        // folga de 2x no clock do codificador: codifica rápido sem rodar no máximo o tempo todo
        // (clock máximo esquenta o celular e o jogo perde desempenho por aquecimento)
        // turbo (celular frio, modo de jogo): codifica cada quadro no clock máximo = menos ms por quadro.
        // Esquentou: volta para 2x (o limite térmico do app reconfigura com turbo desligado).
        setInteger(MediaFormat.KEY_OPERATING_RATE, when {
            cfg.turbo -> Short.MAX_VALUE.toInt()
            cfg.maxClock -> cfg.fps * 2
            else -> cfg.fps
        })

        if (cfg.lowLatency) {
            setInteger(MediaFormat.KEY_LATENCY, 1) // no máximo 1 quadro retido dentro do codificador
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            // modo baixa latência do codificador Qualcomm (Snapdragon); ignorado por outros fabricantes
            if (vendorKeys && (name.startsWith("c2.qti") || name.startsWith("OMX.qcom"))) setInteger("vendor.qti-ext-enc-low-latency.enable", 1)
        }
        if (Build.VERSION.SDK_INT >= 29) {
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) // B-frames adicionam atraso de reordenação
            setFloat("max-fps-to-encoder", cfg.fps.toFloat())
            if (cfg.prependConfig) {
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                prependsHeaders = true
            }
        }
        if (cfg.limitKeyFrames && Build.VERSION.SDK_INT >= 31) {
            // quadro-chave um pouco menos detalhado (só por 1 quadro) = sem pico de dados a cada GOP
            // só deixa o quadro-chave um pouco mais leve; P-frames ficam livres para respeitar o
            // bitrate pedido pelo cabo (limitar o QP deles estoura o bitrate e o cabo atrasa)
            setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, 24)
        }
        if (cfg.repeatFrameMs > 0) setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, cfg.repeatFrameMs * 1000L)

        // Intra-refresh: em vez de um quadro-chave gigante (pico de dados = engasgo),
        // a atualização completa é espalhada por vários quadros pequenos.
        if (cfg.intraRefresh && caps.isFeatureSupported(CodecCapabilities.FEATURE_IntraRefresh)) {
            setInteger(MediaFormat.KEY_INTRA_REFRESH_PERIOD, (cfg.fps / 2).coerceAtLeast(10)) // ciclo de 0,5 s
        }
    }

    private fun pickProfile(caps: CodecCapabilities): Pair<Int, Int>? {
        val wanted = when (cfg.codec) {
            Codec.H264 -> when (cfg.profile) {
                "baseline" -> intArrayOf(CodecProfileLevel.AVCProfileConstrainedBaseline, CodecProfileLevel.AVCProfileBaseline)
                "main" -> intArrayOf(CodecProfileLevel.AVCProfileMain)
                "high" -> intArrayOf(CodecProfileLevel.AVCProfileHigh, CodecProfileLevel.AVCProfileMain)
                else -> return null
            }
            Codec.HEVC -> intArrayOf(CodecProfileLevel.HEVCProfileMain)
        }
        for (p in wanted) {
            val levels = caps.profileLevels.filter { it.profile == p }
            if (levels.isEmpty()) continue
            if (cfg.codec == Codec.H264) {
                // não declara nível acima do suportado pelo receptor
                val ok = levels.map { it.level }.filter { it <= cfg.maxAvcLevel }
                return p to (ok.maxOrNull() ?: cfg.maxAvcLevel)
            }
            return p to levels.maxOf { it.level }
        }
        return null
    }

    @Volatile private var lastKeyReqNs = 0L
    private val keyReq = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }

    /**
     * Pede um quadro-chave. No máximo 1 pedido a cada 300 ms: quadros-chave são grandes, e pedir
     * vários seguidos (ex.: várias perdas em sequência) geraria mais perdas — um ciclo vicioso.
     */
    fun requestKeyFrame() {
        val now = System.nanoTime()
        if (now - lastKeyReqNs < 300_000_000L) return
        lastKeyReqNs = now
        runCatching { codec.setParameters(keyReq) }
    }

    fun setBitrate(bps: Int) = runCatching {
        codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
    }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { surface.release() }
    }

    companion object {
        fun findEncoder(mime: String): MediaCodecInfo? {
            val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } }
            fun isHw(i: MediaCodecInfo) = if (Build.VERSION.SDK_INT >= 29) i.isHardwareAccelerated
            else !(i.name.startsWith("OMX.google.") || i.name.startsWith("c2.android."))
            return all.firstOrNull { isHw(it) } ?: all.firstOrNull()
        }

        /** Ajusta o tamanho ao alinhamento e limites do codificador. */
        fun fitSize(caps: CodecCapabilities, reqW: Int, reqH: Int): Pair<Int, Int> {
            val v = caps.videoCapabilities
            if (v.isSizeSupported(reqW, reqH)) return reqW to reqH  // ex.: 1920x1080 exato
            val aw = maxOf(v.widthAlignment, 16)
            val ah = maxOf(v.heightAlignment, 16)
            var scale = 1.0
            repeat(20) {
                val w = ((reqW * scale).toInt() / aw) * aw
                val h = ((reqH * scale).toInt() / ah) * ah
                if (w > 0 && h > 0 && v.isSizeSupported(w, h)) return w to h
                scale *= 0.9
            }
            return 1280 to 720
        }

        fun describe(mime: String): String {
            val i = findEncoder(mime) ?: return "não disponível"
            val c = i.getCapabilitiesForType(mime)
            val v = c.videoCapabilities
            val hw = if (Build.VERSION.SDK_INT >= 29) (if (i.isHardwareAccelerated) "hardware" else "software") else "?"
            return buildString {
                append("${i.name} ($hw)\n")
                append("  largura ${v.supportedWidths}, altura ${v.supportedHeights}\n")
                append("  fps @1080p: ${runCatching { v.getSupportedFrameRatesFor(1920, 1080) }.getOrNull() ?: "-"}\n")
                append("  intra-refresh: ${c.isFeatureSupported(CodecCapabilities.FEATURE_IntraRefresh)}")
                if (Build.VERSION.SDK_INT >= 30) append(", low-latency: ${c.isFeatureSupported(CodecCapabilities.FEATURE_LowLatency)}")
                val e = c.encoderCapabilities
                append("\n  CBR ${e.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CBR)}, VBR ${e.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_VBR)}")
            }
        }
    }
}
