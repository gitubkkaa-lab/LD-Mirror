package com.ldmirror.app.core

import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue

/**
 * Buffers diretos pré-alocados e reutilizados: nenhuma alocação por quadro, então o
 * coletor de lixo (GC) não roda durante o jogo e não causa travadas.
 */
class Frame(capacity: Int, private val direct: Boolean = true) {
    var buf: ByteBuffer = alloc(capacity)
        private set
    var payloadEnd = 0
    var ptsUs = 0L
    var key = false
    var config = false
    /** Quando o quadro ficou pronto para envio (System.nanoTime). */
    var readyNs = 0L

    fun ensure(size: Int) {
        if (buf.capacity() < size) buf = alloc(Integer.highestOneBit(size) shl 1)
    }

    /**
     * Direto: para destinos que escrevem por FileChannel (sem cópia extra).
     * Heap (array): para destinos USB que enviam um byte[] (bulkTransfer / stream do cabo):
     * o cabo lê direto do array do quadro, sem uma segunda cópia por quadro.
     */
    private fun alloc(n: Int): ByteBuffer = if (direct) ByteBuffer.allocateDirect(n) else ByteBuffer.allocate(n)

    companion object { const val HEADER_RESERVE = 32 }
}

class FramePool(count: Int, capacity: Int, direct: Boolean = true) {
    val free = ArrayBlockingQueue<Frame>(count)
    val ready = ArrayBlockingQueue<Frame>(count)

    init { repeat(count) { free.add(Frame(capacity, direct)) } }
}
