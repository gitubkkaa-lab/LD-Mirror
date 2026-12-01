package com.ldmirror.app.core

import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Destino do fluxo de vídeo. */
interface Link {
    @Throws(IOException::class)
    fun write(buf: ByteBuffer, chunk: Int)
    fun close()
    val name: String
}

/**
 * Conexão com o cabo LD39 / LD29 via Android Open Accessory (o cabo é o host USB).
 * Escrita: thread usb-tx (no pipeline). Leitura: thread própria usb-rx, que só registra
 * o que o cabo envia (útil para identificar o protocolo na tela de Diagnóstico).
 */
class UsbLink(
    private val pfd: ParcelFileDescriptor,
    override val name: String,
    private val onRx: (ByteArray, Int) -> Unit,
) : Link {
    private val out: FileChannel = FileOutputStream(pfd.fileDescriptor).channel
    private val input = FileInputStream(pfd.fileDescriptor)
    @Volatile private var open = true

    private val reader = Thread({
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        val b = ByteArray(16384) // AOA exige leituras de pelo menos 16 KB
        try {
            while (open) {
                val n = input.read(b)
                if (n < 0) break
                if (n > 0) onRx(b, n)
            }
        } catch (_: IOException) {
        }
    }, "usb-rx").apply { isDaemon = true }

    fun start() = reader.start()

    override fun write(buf: ByteBuffer, chunk: Int) {
        if (chunk <= 0) {
            while (buf.hasRemaining()) out.write(buf)
            return
        }
        val end = buf.limit()
        while (buf.position() < end) {
            buf.limit(minOf(end, buf.position() + chunk))
            while (buf.hasRemaining()) out.write(buf)
            buf.limit(end)
        }
    }

    override fun close() {
        open = false
        try { pfd.close() } catch (_: IOException) {}
    }
}

/** Modo de teste sem cabo: mede só captura + codificação. */
class NullLink : Link {
    override val name = "Teste (sem cabo)"
    override fun write(buf: ByteBuffer, chunk: Int) { buf.position(buf.limit()) }
    override fun close() {}
}
