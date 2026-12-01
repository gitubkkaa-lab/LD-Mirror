package com.ldmirror.app.core

import android.content.SharedPreferences
import android.media.MediaFormat

enum class Codec(val mime: String) {
    H264(MediaFormat.MIMETYPE_VIDEO_AVC),
    HEVC(MediaFormat.MIMETYPE_VIDEO_HEVC)
}

/**
 * Formato do fluxo enviado pelo USB.
 * RAW_ANNEXB    -> H.264/H.265 puro com start codes (formato mais comum em receptores USB-HDMI)
 * LENGTH_PREFIX -> 4 bytes (big-endian) com o tamanho de cada quadro + quadro
 * FRAMED        -> cabeçalho de 16 bytes ("LDMV", flags, codec, pts, tamanho) + quadro
 * ONEBIT        -> protocolo dos cabos LD39/LD29 (acessório "onebit"), ver OneBit.kt
 * AUTO          -> ONEBIT se o cabo se identificar como onebit, senão RAW_ANNEXB
 */
enum class Protocol { AUTO, ONEBIT, RAW_ANNEXB, LENGTH_PREFIX, FRAMED }

data class MirrorConfig(
    val shortSide: Int,          // 0 = nativo
    val fps: Int,
    val bitrateKbps: Int,
    val bitrateMode: String,     // cbr | vbr | cq
    val codec: Codec,
    val profile: String,         // auto | baseline | main | high
    val iFrameIntervalSec: Int,
    val intraRefresh: Boolean,
    val lowLatency: Boolean,
    val realtimePriority: Boolean,
    val maxClock: Boolean,
    val queueDepth: Int,
    val adaptiveBitrate: Boolean,
    val repeatFrameMs: Int,
    val forceLandscape: Boolean,
    val protocol: Protocol,
    val usbChunkKb: Int,         // 0 = quadro inteiro em uma escrita
    val prependConfig: Boolean,
    val perfHint: Boolean,
    val dpiScale: Float,
    /** Vídeo sempre 16:9 (1280x720, 1920x1080…), como o app original dos cabos. */
    val aspect169: Boolean = false,
    /** Nível H.264 máximo declarado no SPS (decodificadores dos cabos aceitam até 4.1). */
    val maxAvcLevel: Int = android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel52,
    /** Limita o tamanho dos quadros-chave (QP mínimo maior no I-frame) para não criar picos. */
    val limitKeyFrames: Boolean = false,
    /** Cabo onebit: nível (0 SD, 1 HD, 2 FHD) e qualidade (0..3); -1 = não é cabo onebit. */
    val cableLevel: Int = -1,
    val cableQuality: Int = 0,
    /** Clock máximo do codificador agora (só com o celular frio). */
    val turbo: Boolean = false,
    /** Latência ultra: descarta quadro velho se já houver um mais novo (intra-refresh corrige). */
    val ultra: Boolean = false,
) {
    companion object {
        /** Índice da resolução da TV escolhida (Automática = 1080p 60 Hz, o padrão do app original). */
        fun tvResIndex(p: SharedPreferences): Int = p.getString("tv_output_res", "auto")?.toIntOrNull()?.coerceIn(0, 8) ?: 4
        fun tvHz(p: SharedPreferences) = OneBitLink.TV_RES_HZ[tvResIndex(p)]

        fun from(p: SharedPreferences): MirrorConfig {
            fun s(k: String, d: String) = p.getString(k, d) ?: d
            fun i(k: String, d: Int) = s(k, d.toString()).toIntOrNull() ?: d
            return MirrorConfig(
                shortSide = i("resolution", 720),
                fps = i("fps", 60),
                bitrateKbps = i("bitrate", 8000),
                bitrateMode = s("bitrate_mode", "cbr"),
                codec = if (s("codec", "h264") == "hevc") Codec.HEVC else Codec.H264,
                profile = s("profile", "baseline"),
                iFrameIntervalSec = i("iframe", 10),
                intraRefresh = p.getBoolean("intra_refresh", true),
                lowLatency = p.getBoolean("low_latency", true),
                realtimePriority = p.getBoolean("realtime_priority", true),
                maxClock = p.getBoolean("max_clock", true),
                queueDepth = i("queue_depth", 1).coerceIn(1, 6),
                adaptiveBitrate = p.getBoolean("adaptive_bitrate", true),
                repeatFrameMs = i("repeat_ms", 50),
                forceLandscape = s("orientation", "landscape") == "landscape",
                protocol = when (s("protocol", "auto")) {
                    "auto" -> Protocol.AUTO
                    "onebit" -> Protocol.ONEBIT
                    "len" -> Protocol.LENGTH_PREFIX
                    "framed" -> Protocol.FRAMED
                    else -> Protocol.RAW_ANNEXB
                },
                usbChunkKb = i("usb_chunk", 16),
                prependConfig = p.getBoolean("prepend_config", true),
                perfHint = p.getBoolean("perf_hint", true),
                dpiScale = (i("dpi_pct", 100) / 100f).coerceIn(0.5f, 1.5f),
                ultra = p.getBoolean("ultra_latency", false),
            )
        }
    }

    /** Ajustes de compatibilidade exigidos pelo decodificador dos cabos LD39/LD29 (onebit). */
    private fun smooth(p: SharedPreferences) = lowLatency && p.getString("onebit_flow", "smooth") == "smooth"

    fun forOneBit(p: SharedPreferences, req: OneBitLink.StartRequest?): MirrorConfig {
        // O fps pedido pelo cabo varia (35, 55, 60…) e não reflete o que ele aguenta: "auto" = o do modo.
        val devFps = 60
        val fpsCap = p.getString("onebit_fps", "auto")?.toIntOrNull() ?: 60
        val gop = p.getString("onebit_gop", "2")?.toIntOrNull() ?: 2
        // Nível do cabo conforme o modo: 0 = SD 1024x576, 1 = HD 1280x720, 2 = FHD 1920x1080.
        // O app manda esse nível + qualidade ao cabo (SetDefinition), como o app original.
        val level = when {
            shortSide in 1..576 -> 0
            shortSide in 577..720 -> 1
            else -> 2
        }
        val table = CableTable.CABLE_BITRATES[level]
        val quality = table.indexOfFirst { it / 1000 >= bitrateKbps }.let { if (it < 0) 3 else it }
        return copy(
            codec = Codec.H264,
            // A TV recebe 60 Hz do cabo: só 60 ou 30 fps dão movimento uniforme (45/50 causam
            // "trancos": quadros que ficam o dobro do tempo na tela). Arredonda para 60 ou 30.
            // A TV recebe do cabo na frequência da saída escolhida (60 Hz padrão; 50 Hz; 24/25/30 Hz em 4K):
            // o fps do vídeo vira essa frequência ou a metade dela → movimento uniforme, sem trancos.
            fps = minOf(fps, fpsCap, devFps.coerceAtLeast(30)).let { f ->
                val hz = tvHz(p)
                if (f >= hz * 2 / 3) hz else maxOf(24, hz / 2)
            },
            // nunca mais do que a tabela do cabo aceita para esse nível/qualidade
            bitrateKbps = minOf(bitrateKbps, table[quality] / 1000),
            // jogo: taxa constante (sem picos = sem atraso); cinema/economia: variável (mais qualidade)
            bitrateMode = if (lowLatency) "cbr" else bitrateMode,
            // quadro-chave mais leve só faz sentido onde latência importa; no cinema, qualidade total
            limitKeyFrames = lowLatency && p.getBoolean("onebit_smooth_key", true),
            cableLevel = level,
            cableQuality = quality,
            // igual ao app original: SPS/PPS só no início (repetir faz o decodificador do cabo reiniciar)
            prependConfig = false,
            // o chip do cabo decodifica Baseline com segurança; High (modo Cinema) gerava falhas
            profile = p.getString("onebit_profile", "baseline") ?: "baseline",
            // Fluidez: nos modos de jogo, intra-refresh (cada quadro renova uma faixa da imagem:
            // sem picos de dados e qualquer perda se corrige sozinha em 0,5 s, sem rastro).
            // Quadro-chave completo só quando há perda detectada (pedido na hora).
            // Cinema/Economia: quadro-chave periódico, como o app original (qualidade máxima).
            // rede de segurança: mesmo com intra-refresh, um quadro completo a cada 2 s. Se o
            // decodificador do cabo se perder (tela verde), ele volta em no máximo 2 s.
            iFrameIntervalSec = if (smooth(p)) 2 else minOf(iFrameIntervalSec, gop),
            intraRefresh = smooth(p),
            forceLandscape = false,
            aspect169 = true,
            maxAvcLevel = android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel41,
            usbChunkKb = 0,
            protocol = Protocol.ONEBIT,
        )
    }

    fun summary(): String {
        val res = if (shortSide == 0) "nativa" else "${shortSide}p"
        return "$res · ${fps}fps · ${bitrateKbps / 1000.0} Mbps ${bitrateMode.uppercase()} · ${codec.name} · fila $queueDepth"
    }
}

object CableTable {
    /** Tabela do app original: bitrate (bps) por nível e qualidade 0..3. */
    val CABLE_BITRATES = arrayOf(
        intArrayOf(3_000_000, 5_000_000, 7_000_000, 10_000_000),     // SD 1024x576
        intArrayOf(8_000_000, 15_000_000, 24_000_000, 30_000_000),   // HD 1280x720
        intArrayOf(25_000_000, 30_000_000, 35_000_000, 40_000_000),  // FHD 1920x1080
    )
    val CABLE_SIZES = arrayOf(intArrayOf(1024, 576), intArrayOf(1280, 720), intArrayOf(1920, 1080))
}
