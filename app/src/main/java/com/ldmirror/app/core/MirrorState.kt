package com.ldmirror.app.core

import java.util.concurrent.atomic.AtomicLong

/** Estado compartilhado entre o serviço e a interface (sem alocações no caminho quente). */
object MirrorState {
    @Volatile var running = false
    /** Entre o toque em Iniciar e o primeiro quadro (o botão já mostra Parar). */
    @Volatile var starting = false
    /** Nome do dispositivo USB em uso (para ignorar periféricos que forem desconectados). */
    @Volatile var usbDeviceName = ""
    @Volatile var linkName = ""
    @Volatile var encoderName = ""
    @Volatile var size = ""
    @Volatile var currentBitrate = 0
    @Volatile var encodeLatencyUs = 0L
    /** Captura → entregue ao cabo (média móvel). */
    @Volatile var phoneLatencyUs = 0L
    @Volatile var thermal = 0
    /** Resolução de saída do cabo para a TV, informada pelo cabo (-1 = desconhecida). */
    @Volatile var tvResIndex = -1
    /** Aviso único para mostrar na tela inicial (ex.: ajuste automático de compatibilidade). */
    @Volatile var notice = ""
    /** Lista de resoluções aceitas pelo cabo/TV: [largura, altura, fps, índice]. */
    @Volatile var tvResList: List<IntArray> = emptyList()
    @Volatile var writeUs = 0L
    @Volatile var queue = 0
    @Volatile var perfHint = false
    @Volatile var lastError = ""
    @Volatile var rxHex = ""
    val rxBytes = AtomicLong()

    val frames = AtomicLong()
    val bytes = AtomicLong()
    val dropped = AtomicLong()
    val keyFrames = AtomicLong()

    fun reset() {
        frames.set(0); bytes.set(0); dropped.set(0); keyFrames.set(0); rxBytes.set(0)
        encodeLatencyUs = 0; writeUs = 0; phoneLatencyUs = 0; queue = 0; lastError = ""
    }
}
